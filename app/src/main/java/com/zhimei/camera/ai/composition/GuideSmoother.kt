package com.zhimei.camera.ai.composition

import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import kotlin.math.exp

/**
 * 引导标记的**时间驱动缓动器**（2026-10-06）。
 *
 * ## 它解决什么（老表原话）
 * > "引导时的帧率还是不好，它引导时还是一卡一卡的，没有图片中丝滑"
 *
 * 根因不是"分析太慢"这一条 —— 而是**白点/圆圈的位置只在分析出结果时才更新**。
 * 真机实测分析帧率约 1.7 帧/秒（后来提速到 ~5 帧/秒），无论哪个数量级，
 * 对一个"要跟着手一起移动"的圆点来说都是"一跳一跳"的。
 *
 * → 把**绘制**从**测量**上拆开：
 * - 测量（慢，分析线程）：照旧产出主体框 / 看点框
 * - 绘制（快，主线程 60fps）：本类把显示位置**朝最新测量值缓动**，每显示帧推进一点
 *
 * ## 为什么是"时间驱动"的指数缓动，而不是"每帧乘个系数"
 * 每帧固定系数（`p = p*0.65 + t*0.35`）的效果**取决于帧率**：60fps 下 0.3 秒收敛，
 * 掉帧到 30fps 就变成 0.6 秒 —— 用户看到的是"有时候跟手、有时候发黏"。
 * 指数缓动按**实际经过的毫秒数**推进（`α = 1 - e^(-dt/τ)`），帧率变化时手感一致。
 *
 * ## 为什么不能只让"画"平滑、"判"还用原始值
 * 项目铁律：**容差必须与用户看得见的反馈一致**。
 * 若判定用原始测量值、显示用缓动值，就会出现"白点看着还在圈外，系统却说对准了"
 * （或反过来）—— 那正是 2026-10-04 那个"看不见的隐藏门槛"的同族问题。
 * → 调用方必须把**缓动后的框**同时用于绘制与对准判定。
 *
 * ## 纯函数与可测试性
 * [step] 不持状态（状态由调用方传入/返回），可直接 JVM 单测。
 *
 * ## 日志约定
 * 纯函数不打日志（按显示帧调用，60fps —— 在这里打日志会把 logcat 刷爆）。
 */
object GuideSmoother {

    /**
     * 缓动时间常数（毫秒）。
     *
     * 含义：目标突然移动后，约 τ 毫秒内走完 63%、3τ 内走完 95%。
     * - 取太大 → 白点跟不上手（"发黏"）
     * - 取太小 → 白点把测量噪声也照搬过来（"抖"）
     *
     * 80ms 是按"分析间隔 ~150~200ms"配的：既能把两帧之间的台阶抹平，
     * 又只引入约 80ms 的额外延迟（人眼在取景这种场景下基本察觉不到）。
     */
    const val DEFAULT_TAU_MS = 80f

    /**
     * 单次推进允许的最大时间步长（毫秒）。
     *
     * 页面切走再回来、或系统卡顿导致两个显示帧之间隔了很久时，
     * `dt` 会很大 → α 直接趋近 1，等于**瞬间跳过去**。
     * 那会让"平滑"在最需要它的时候失效，还会让画面突然一顿。
     * 夹到 100ms（约 6 帧）即可 —— 再长就当作"重新开始跟"（α≈0.71，仍然平滑）。
     */
    const val MAX_STEP_MS = 100f

    /**
     * 推进一帧缓动（纯函数）。
     *
     * @param prev 上一显示帧的框；null 表示"刚开始跟" → 直接对齐到 [target]（不复现历史）
     * @param target 最新测量到的目标框
     * @param dtMs 距上一显示帧经过的毫秒数
     * @param tauMs 时间常数（见 [DEFAULT_TAU_MS]）
     * @return 本显示帧应当绘制的框
     */
    fun step(
        prev: SubjectBox?,
        target: SubjectBox,
        dtMs: Float,
        tauMs: Float = DEFAULT_TAU_MS
    ): SubjectBox {
        // 第一帧：直接落到目标上（从"没有框"缓动过来没有视觉意义，只会看到一个点从角落飘过来）
        val p = prev ?: return target.copy()

        // dt 非法（时钟回拨 / 首个显示帧）→ 不动
        if (dtMs <= 0f) return p

        val tau = if (tauMs > 0f) tauMs else DEFAULT_TAU_MS
        val dt = dtMs.coerceAtMost(MAX_STEP_MS)
        val alpha = (1f - exp(-dt / tau)).coerceIn(0f, 1f)
        val b = 1f - alpha

        return SubjectBox(
            left = p.left * b + target.left * alpha,
            top = p.top * b + target.top * alpha,
            right = p.right * b + target.right * alpha,
            bottom = p.bottom * b + target.bottom * alpha
        )
    }
}
