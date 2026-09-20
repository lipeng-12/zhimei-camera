package com.zhimei.camera.ai.composition

/**
 * 构图就绪自动拍摄触发器（M5-05，规格 A6）。
 *
 * ## 做什么
 * 对准并锁定（框变绿）后**持续**保持 [holdMs] 毫秒，就认为"用户已经端稳了"，
 * 自动释放快门 —— 相当于"你摆好，我来按"。手持拍照时最难的就是按快门那一瞬间的抖动，
 * 让机器在稳定之后自己按，成片更清晰。
 *
 * ## 三条防误触规则
 * 1. **必须"持续"锁定** —— 中途一旦脱离锁定，计时清零重来（手晃一下就重来）
 * 2. **同一轮只触发一次** —— 触发后进入"已发"状态，必须**先脱离锁定**才可能再次触发，
 *    否则会变成连拍（每帧都满足"锁定已超时"）
 * 3. **每帧只做纯判定** —— 不持有 Android 对象（Handler/Timer），由调用方按帧驱动，
 *    故可在 JVM 单测里完整覆盖
 *
 * ## 为什么不用 Handler/定时器
 * 取景引导管线本来就是按帧跑的（每帧更新对齐状态），在这里顺手判定即可。
 * 若另起定时器，就得在解锁时去 cancel、还要考虑线程切换 —— 徒增竞态面。
 * 帧间隔远小于 3 秒，判定精度足够。
 *
 * ## 日志
 * 本类**不打日志**（纯状态机，且每帧调用）。
 */
class AutoCaptureTrigger(val holdMs: Long = DEFAULT_HOLD_MS) {

    companion object {
        /** 默认稳定等待时长（毫秒）。规格 A6 写的是"对齐后自动 3 秒倒计时释放快门"。 */
        const val DEFAULT_HOLD_MS = 3000L
    }

    /** 本帧判定结果。 */
    enum class Action {
        /** 未锁定（或已发过），无动作 */
        IDLE,

        /** 锁定中，正在等够时长 */
        COUNTING,

        /** 等够了 —— 调用方应当释放快门 */
        TRIGGERED,

        /** 计时中途脱离锁定，已复位 */
        ABORTED
    }

    /**
     * 是否正在计时。
     *
     * ★ 用**独立布尔**而不是"时间戳是否为 0"来判断 —— 时间戳是外部传入的，
     * 完全可能为 0（例如用相对时间/测试时钟），拿它当"未计时"的哨兵会互相冲突。
     * 这个坑正是单测用 `nowMs = 0` 起手时抓出来的。
     */
    private var counting = false

    /** 本轮锁定的起始时刻（仅在 [counting] 为真时有意义） */
    private var lockedSinceMs = 0L

    /** 本轮是否已经触发过（必须先解锁才能复位） */
    private var fired = false

    /**
     * 按帧推进（调用方每帧调一次）。
     *
     * @param locked 当前是否处于"已锁定（对齐就绪）"
     * @param nowMs  单调时钟毫秒（`SystemClock.elapsedRealtime()`）
     */
    fun update(locked: Boolean, nowMs: Long): Action {
        if (!locked) {
            val wasCounting = counting
            counting = false
            lockedSinceMs = 0L
            fired = false
            return if (wasCounting) Action.ABORTED else Action.IDLE
        }

        // 已触发过：等解锁复位，期间不再动作（防连拍）
        if (fired) return Action.IDLE

        if (!counting) {
            counting = true
            lockedSinceMs = nowMs
            return Action.COUNTING
        }

        if (nowMs - lockedSinceMs >= holdMs) {
            fired = true
            counting = false
            return Action.TRIGGERED
        }
        return Action.COUNTING
    }

    /**
     * 距离触发还剩多少毫秒（用于显示倒计时）。
     *
     * @return 剩余毫秒；未在计时或已触发时返回 -1
     */
    fun remainingMs(nowMs: Long): Long {
        if (!counting || fired) return -1L
        val elapsed = nowMs - lockedSinceMs
        return (holdMs - elapsed).coerceAtLeast(0L)
    }

    /** 是否正在计时等待（UI 据此决定要不要显示提示）。 */
    fun isCounting(): Boolean = counting && !fired

    /** 强制复位（关闭开关、或退出时调用）。 */
    fun reset() {
        counting = false
        lockedSinceMs = 0L
        fired = false
    }
}
