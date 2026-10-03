package com.zhimei.camera.ai.zoom

import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox

/**
 * 「对准即自动拉近」控制器（2026-10-03，对标 Doka 的取景交互）。
 *
 * ## 它解决什么
 * Doka 的取景体验是两步：**① 把白点转进圆圈 → ② 相机自动把主体推近到合适大小**。
 * 第 ① 步由 [TargetAlignAdvisor] 判定；第 ② 步（本类）负责在**对准之后逐级推近**，
 * 直到主体在画面里达到"合适占比"（既不太小、也不撑满）。
 *
 * ## 为什么不用现成的 [FocalRecommender]
 * [FocalRecommender] 是**三档跳变**（0.6 / 1.0 / 2.0），而且**任何时刻都在决策** ——
 * 用户没对准、画面里主体在东在西，它也会自己切档，观感是"相机自己在乱动"。
 * 本类的语义完全不同：
 * - **只有对准之后才动手**（未对准时绝不改变焦，用户感觉"是我对准了，相机才帮我推近"）；
 * - **逐级推近**（1.0 → 1.3 → 1.6 → 2.0 → 2.5…），每级都有冷却，画面是"稳稳地推"而不是"跳"；
 * - **推到位就停**（主体占比进入理想区间即停手，不来回切）。
 *
 * ## 级进（step）设计
 * 乘性递增（每级 ×1.3），而不是加性 —— 这样低倍时步子细、高倍时步子也不会过大，
 * 且"拉近感"是等比的（1.0→1.3 与 2.0→2.6 的主观感受一致）。
 *
 * ## 停止条件（任一满足即不再推近）
 * 1. **占比达标**：主体面积占比 ≥ [TARGET_RATIO_LOW]（已经够大，再推就撑满了）；
 * 2. **到达上限**：[MAX_ZOOM]（4x，再往上画质崩得厉害，且远超"取景"所需）；
 * 3. **硬件上限**：由调用方传入的 `maxZoom` 裁剪（无长焦机型会是数码变焦）。
 *
 * ## 让位规则
 * 用户手动捏合变焦后必须**让位**（[respectManualZoom]）——否则"用户刚放大、相机立刻拽回去"，
 * 两股力量打架。判据由调用方给（时间戳比较），本类只记账。
 *
 * ## 纯函数与可测试性
 * [next] 是纯函数（不持状态），可直接 JVM 单测；[Plan] 是它的一次决策结果。
 *
 * ## 日志约定
 * 纯函数不打日志（帧循环调用）。实际下发变焦的日志由 [CameraZoomController] 记录。
 */
object AutoZoomController {

    /** 单次推近的倍率步长（乘性） */
    const val STEP_FACTOR = 1.3f

    /** 变焦倍数上限（超过这个倍数数码变焦画质崩坏明显，且取景不需要） */
    const val MAX_ZOOM = 4.0f

    /** 两次推近之间的冷却（毫秒）：给相机对焦/曝光稳定的时间，避免"一顿一顿" */
    const val STEP_COOLDOWN_MS = 1200L

    /**
     * 主体占比的**理想区间**。
     *
     * 占比 = 主体框面积 / 画面面积。低于 [TARGET_RATIO_LOW] 说明主体偏小 → 该拉近；
     * 达到即停止推近（[TARGET_RATIO_HIGH] 仅作参考，超了属于"用户自己怼太近"，本类不主动退）。
     */
    const val TARGET_RATIO_LOW = 0.18f

    /** 占比理想上界（超过视为"太近"，本类不做任何动作，把决定权留给用户） */
    const val TARGET_RATIO_HIGH = 0.55f

    /**
     * 一次推近决策的结果。
     *
     * @param targetRatio 建议下发的变焦倍数；null 表示本次不动
     * @param hint 给用户的提示文案（null = 不提示）
     * @param moved 是否真的推进了（调用方据此更新冷却时间戳）
     */
    data class Plan(
        val targetRatio: Float?,
        val hint: String?,
        val moved: Boolean
    ) {
        companion object {
            /** 什么都不做的计划（未对准 / 已达标 / 冷却中） */
            val IDLE = Plan(null, null, false)
        }
    }

    /** 主体框面积占比（纯函数，供单元测试直接调用）；框非法时返回 0 */
    fun subjectRatio(box: SubjectBox): Float {
        val w = box.right - box.left
        val h = box.bottom - box.top
        if (w <= 0f || h <= 0f) return 0f
        return (w * h).coerceIn(0f, 1f)
    }

    /**
     * 决策本次是否推近（纯函数，供单元测试直接调用）。
     *
     * @param aligned 当前是否已对准（来自 [TargetAlignAdvisor]）—— 未对准一律不动
     * @param subjectBox 当前主体框（归一化）；null 表示无主体
     * @param currentZoom 当前变焦倍数
     * @param maxZoom 硬件支持的最大变焦倍数
     * @param sinceLastStepMs 距上次推近的毫秒数（冷却判断）
     * @param manualZoomActive 用户是否正在手动变焦（true 时完全让位）
     * @return 决策结果（[Plan]）
     */
    fun next(
        aligned: Boolean,
        subjectBox: SubjectBox?,
        currentZoom: Float,
        maxZoom: Float,
        sinceLastStepMs: Long,
        manualZoomActive: Boolean = false
    ): Plan {
        // ① 用户手动变焦中 → 完全让位（"用户说了算"优先于一切自动行为）
        if (manualZoomActive) return Plan.IDLE

        // ② 未对准 → 不动。"对准之前相机不乱动"是本交互的灵魂：
        //    用户必须先完成"对准"这个动作，相机才开始帮忙。
        if (!aligned) return Plan.IDLE

        // ③ 无主体 → 不知道往哪推，不动
        val box = subjectBox ?: return Plan.IDLE

        // ④ 占比已达标 → 停手（推到位就停，不来回切）
        val ratio = subjectRatio(box)
        if (ratio >= TARGET_RATIO_LOW) {
            // 达标后给一句"就绪"，让用户知道可以按快门了
            return Plan(null, "构图就绪，可以拍摄", false)
        }

        // ⑤ 冷却中 → 等相机稳一稳再推下一级
        if (sinceLastStepMs < STEP_COOLDOWN_MS) return Plan.IDLE

        // ⑥ 到达上限 → 停手上限；提示"已到最大变焦"避免用户等不到动静
        val upper = minOf(MAX_ZOOM, if (maxZoom > 0f) maxZoom else MAX_ZOOM)
        if (currentZoom >= upper - 0.01f) {
            return Plan(null, "已到最大变焦，请靠近一点", false)
        }

        // ⑦ 推一级（乘性步进 + 夹到上限）
        val target = (currentZoom * STEP_FACTOR).coerceAtMost(upper)
        return Plan(target, "继续拉近", true)
    }
}
