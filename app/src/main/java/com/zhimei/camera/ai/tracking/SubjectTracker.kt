package com.zhimei.camera.ai.tracking

import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox

/**
 * 主体追踪器（M2-06，轻量跟踪 + 跟丢重检测）。
 *
 * ## 目标
 * 拍跑动的宠物/小孩时，引导框稳定跟随、不抖不丢。主体检测（M2-02）逐帧会因遮挡、
 * 出画、模型波动而偶发返回 `null`，若每次都立刻隐藏框，画面就会闪烁。
 * 本类用一个**三态状态机**做轻量跟踪：跟丢时短暂保持最后位置（容错），
 * 连续跟丢超时才隐藏；一旦重新检测到主体立即恢复跟踪。
 *
 * ## 状态机
 * - `TRACKING`：检测成功，正常跟踪（框 = 本帧主体框）
 * - `LOST`：暂时跟丢，保持最后位置（框不动，容错期间不闪）
 * - `HIDDEN`：连续跟丢超过容错帧数，隐藏框
 *
 * 转换（每帧一判）：
 * ```
 * 检测成功 ──────────────► TRACKING（更新框，清零跟丢计数）
 * 检测失败 + 计数 < 容错 ─► LOST（保持最后框）
 * 检测失败 + 计数 ≥ 容错 ─► HIDDEN（隐藏框）
 * HIDDEN/LOST + 检测成功 ─► TRACKING（恢复）
 * ```
 *
 * ## 为什么是轻量状态机而不是光流/卡尔曼
 * 开发计划提到"光流或卡尔曼滤波"，但本项目主体检测本身每 500ms 一帧、且已有
 * EMA 平滑（M2-02），跟丢通常只持续 1~2 帧。此时用"保持最后位置 + 超时隐藏"
 * 的轻量方案已足够稳定，避免引入光流/卡尔曼的复杂度。若真机验证发现跟丢后
 * 框明显滞后，再升级为卡尔曼预测（接口不变）。
 *
 * ## 纯函数与可测试性
 * 状态机是**纯函数**（[update] 不持任何可变状态，状态由调用方传入/返回），
 * 可直接 JVM 单测，与 M2-01~M2-04 一致。
 *
 * ## 日志约定
 * 纯函数不打日志（每帧调用）。状态迁移日志由上层调用方（集成层）记录。
 */
object SubjectTracker {

    /** 跟踪阶段 */
    enum class Phase {
        /** 跟踪中 */
        TRACKING,

        /** 暂时跟丢（保持最后位置） */
        LOST,

        /** 彻底丢失（隐藏） */
        HIDDEN
    }

    /** 跟踪状态（不可变，每帧返回新实例） */
    data class State(
        val phase: Phase,
        /** 当前应显示的主体框；`HIDDEN` 时为 null */
        val box: SubjectBox?,
        /** 连续跟丢帧数（★ 仅用于日志/诊断；判定用的是时长，见 [LOST_TIMEOUT_MS]） */
        val missFrames: Int,
        /**
         * 本段连续跟丢的**起始时刻**（毫秒，单调时钟）；0 = 当前没有在跟丢。
         *
         * ★ 2026-10-06 补上：原来"跟丢超时"是按**帧数**算的（6 帧 ≈ 3 秒 @500ms）。
         *   分析提速到 ~150ms 一帧之后，6 帧只有 0.9 秒 —— **容错窗口缩水到不足三分之一**，
         *   表现为"主体框比原来更容易突然消失"。帧率可变时，任何"N 帧"都必须换成"T 毫秒"。
         */
        val missSinceMs: Long = 0L
    ) {
        companion object {
            /** 初始状态：未见过任何主体，隐藏 */
            val INITIAL = State(Phase.HIDDEN, box = null, missFrames = 0)
        }
    }

    /**
     * 跟丢容错时长（毫秒）：连续跟丢超过该时长才隐藏。
     *
     * ★ 2026-10-06 由 `LOST_TIMEOUT_FRAMES = 6`（≈3 秒 @500ms/帧）改为等价的时长。
     *   为什么必须改：分析间隔是**自适应**的（引导中 ~150ms、空闲 500ms），
     *   按帧数算的话同一个常数在不同档位下代表的真实时长差 3 倍。
     */
    const val LOST_TIMEOUT_MS = 3000L

    /**
     * 更新跟踪状态（纯函数）。
     *
     * @param prev      上一帧状态
     * @param detection 本帧检测结果（主体框，null 表示跟丢）
     * @param nowMs     本帧的单调时间戳（毫秒）—— 用于按**时长**判定跟丢超时
     */
    fun update(prev: State, detection: SubjectBox?, nowMs: Long): State {
        if (detection != null) {
            // 检测成功：立即恢复跟踪，清零跟丢计数
            return State(Phase.TRACKING, box = detection, missFrames = 0, missSinceMs = 0L)
        }
        // 检测失败（跟丢）
        val miss = prev.missFrames + 1
        // 刚开始跟丢：记下起点（现在是 0 说明上一帧还是 TRACKING）
        val since = if (prev.missSinceMs == 0L) nowMs else prev.missSinceMs
        return if (nowMs - since >= LOST_TIMEOUT_MS) {
            // 连续跟丢超时：彻底隐藏
            State(Phase.HIDDEN, box = null, missFrames = miss, missSinceMs = since)
        } else {
            // 容错期内：保持最后位置，不闪
            State(Phase.LOST, box = prev.box, missFrames = miss, missSinceMs = since)
        }
    }
}
