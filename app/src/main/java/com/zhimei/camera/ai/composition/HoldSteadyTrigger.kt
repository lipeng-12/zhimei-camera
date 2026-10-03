package com.zhimei.camera.ai.composition

/**
 * 「举稳即自动选优」触发器（2026-10-03，对标 Doka「请保持手机不动」）。
 *
 * ## 做什么
 * 用户把白点套进圆圈（对准）之后，**继续保持不动** [holdMs] 毫秒，
 * 就认为"这一下有戏了" → 通知调用方开始收帧选优并自动出片。
 * 这正是 Doka 的节奏：对准 → 稳住 → 出片，用户全程不用按快门。
 *
 * ## 与 [AutoCaptureTrigger] 的区别（容易混淆，务必分清）
 * | | [AutoCaptureTrigger] | 本类 |
 * |---|---|---|
 * | 触发条件 | 构图对齐锁定（对齐判定 LOCKED） | 对准圆圈后的**稳定性** |
 * | 触发后 | 直接释放快门 | **先收 3 帧选优**，再出片 |
 * | 开关 | 「自动拍摄」（默认关） | 「稳定选优」（本次新增） |
 * 两者语义不同：一个是"对齐了就拍"，一个是"稳住了我帮你挑最好的一帧"。
 *
 * ## 三条防误触规则（与 AutoCaptureTrigger 同源，逐条都有单测）
 * 1. **必须"持续"稳定** —— 中途一旦不稳定（用户动了），计时清零重来；
 * 2. **同一轮只触发一次** —— 触发后必须**先失稳**才可能再次触发，否则会变成连环出片；
 * 3. **纯状态机按帧驱动** —— 不持 Handler/Timer，故可在 JVM 单测里完整覆盖。
 *
 * ## 为什么不用 Handler/定时器
 * 与 [AutoCaptureTrigger] 同一理由：取景引导管线本来就每帧跑（分析间隔 500ms），
 * 顺手判定即可。另起定时器就得考虑取消与线程切换，徒增竞态面。
 *
 * ## 日志
 * 本类**不打日志**（纯状态机，每帧调用）。
 */
class HoldSteadyTrigger(val holdMs: Long = DEFAULT_HOLD_MS) {

    companion object {
        /**
         * 默认稳定等待时长（毫秒）。
         *
         * 1.5 秒 ≈ 3 个分析帧（500ms/帧）。太短容易在用户还在微调时就触发，
         * 太长则用户举得手酸。真机若觉得慢/急，调这里。
         */
        const val DEFAULT_HOLD_MS = 1500L
    }

    /** 本帧判定结果。 */
    enum class Action {
        /** 未对准（或已触发过），无动作 */
        IDLE,

        /** 已对准，正在等稳住 */
        COUNTING,

        /** 稳够了 —— 调用方应当开始选优出片 */
        TRIGGERED,

        /** 计时中途失稳（用户动了），已复位 */
        ABORTED
    }

    /**
     * 是否正在计时。
     *
     * ★ 与 [AutoCaptureTrigger] 同样用**独立布尔**而非"时间戳==0"当哨兵：
     * 时间戳由外部传入，完全可能合法地为 0，拿它当"未计时"会互相冲突。
     */
    private var counting = false

    /** 本轮稳定的起始时刻（仅在 [counting] 为真时有意义） */
    private var steadySinceMs = 0L

    /** 本轮是否已触发过（必须先失稳才能复位） */
    private var fired = false

    /**
     * 按帧推进（调用方每帧调一次）。
     *
     * @param aligned 当前是否已对准圆圈（来自 [com.zhimei.camera.ai.zoom.TargetAlignAdvisor]）
     * @param nowMs   单调时钟毫秒（`SystemClock.elapsedRealtime()`）
     */
    fun update(aligned: Boolean, nowMs: Long): Action {
        if (!aligned) {
            val wasCounting = counting
            counting = false
            steadySinceMs = 0L
            fired = false
            return if (wasCounting) Action.ABORTED else Action.IDLE
        }

        // 已触发过：等失稳复位，期间不再动作（防连环出片）
        if (fired) return Action.IDLE

        if (!counting) {
            counting = true
            steadySinceMs = nowMs
            return Action.COUNTING
        }

        if (nowMs - steadySinceMs >= holdMs) {
            fired = true
            counting = false
            return Action.TRIGGERED
        }
        return Action.COUNTING
    }

    /**
     * 距离触发还剩多少毫秒（可用于显示"请保持不动"的进度）。
     *
     * @return 剩余毫秒；未在计时或已触发时返回 -1
     */
    fun remainingMs(nowMs: Long): Long {
        if (!counting || fired) return -1L
        val elapsed = nowMs - steadySinceMs
        return (holdMs - elapsed).coerceAtLeast(0L)
    }

    /** 是否正在计时等待（UI 据此决定要不要显示"保持不动"提示）。 */
    fun isCounting(): Boolean = counting && !fired

    /** 强制复位（关闭开关、切换模式、或退出时调用）。 */
    fun reset() {
        counting = false
        steadySinceMs = 0L
        fired = false
    }
}
