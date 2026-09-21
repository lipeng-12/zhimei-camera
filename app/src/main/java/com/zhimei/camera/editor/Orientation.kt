package com.zhimei.camera.editor

/**
 * 编辑过程中累积的**方向状态**（M6-02）。
 *
 * ## 为什么单独记一个状态，而不是只把位图转来转去
 * 屏幕上的预览是降采样的，保存时却要在**原始分辨率**上重做一遍几何变换。
 * 只把预览位图转了，"转过什么"这件事就丢了，导出时不知道该按什么方向重做。
 * 所以方向状态必须独立留痕：预览靠它重建，导出也靠它重建。
 *
 * ## 为什么是 (quarterTurns, mirrored) 两个字段
 * "只允许 90° 的整数倍旋转 + 翻转"这套操作在数学上恰好构成 8 个状态（二面体群 D4），
 * 用「旋转了几刻（0~3 代表 0°/90°/180°/270°）+ 是否水平镜像」就能唯一表示。
 * 好处：不会像"累积角度"那样越转越大（转 4 次回到原点，而不是 360° 这种冗余状态），
 * 也就没有"角度取模忘了做"这类错误。
 *
 * ## 与 Android 无关
 * 这里只有整数运算，不碰 `android.graphics.Matrix` ——
 * 真正把状态翻译成矩阵、作用到位图上的事在 [ImageOps] 里。这样方向组合的规则可以被单测锁死。
 *
 * ## 组合顺序
 * 状态表示成"**先镜像、后旋转**"（`R^quarterTurns ∘ F^mirrored`）。
 * 新操作发生在**当前显示画面**之上，所以是"新操作 ∘ 旧状态"，
 * 由此推出下面几个组合公式（不是拍脑袋写的，用 D4 恒等式 `F·R = R⁻¹·F` 导出）。
 */
data class Orientation(
    /** 顺时针旋转的 90° 份数，取值 0..3 */
    val quarterTurns: Int,
    /** 是否水平镜像 */
    val mirrored: Boolean
) {
    init {
        require(quarterTurns in 0..3) { "quarterTurns 必须在 0..3，实际=$quarterTurns" }
    }

    /** 是否交换了宽高（奇数份 90° 旋转会）。 */
    val swapsAxes: Boolean get() = quarterTurns % 2 == 1

    val isIdentity: Boolean get() = quarterTurns == 0 && !mirrored

    /** 在当前画面上再右转 90°：`r+1`，镜像不变。 */
    fun rotatedCw(): Orientation = copy(quarterTurns = (quarterTurns + 1) and 3)

    /** 在当前画面上再左转 90°：`r+3`（等价 `r-1`），镜像不变。 */
    fun rotatedCcw(): Orientation = copy(quarterTurns = (quarterTurns + 3) and 3)

    /**
     * 在当前画面上水平翻转。
     *
     * `F ∘ (R^r ∘ F^m) = R^(-r) ∘ F^(m+1)` ——
     * 旋转份数要**反号**而不只是镜像位取反，否则"先转再翻"和"先翻再转"会得到不同结果。
     */
    fun flippedHorizontal(): Orientation = Orientation((4 - quarterTurns) and 3, !mirrored)

    override fun toString(): String = "旋转${quarterTurns * 90}°${if (mirrored) "+水平镜像" else ""}"

    companion object {
        val IDENTITY = Orientation(0, false)
    }
}
