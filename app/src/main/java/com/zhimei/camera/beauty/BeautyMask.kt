package com.zhimei.camera.beauty

import kotlin.math.abs

/**
 * 美颜的**掩码与保护权重**（M6-04）：决定"这一像素该不该被美颜、该被美颜多少"。
 *
 * ## 为什么需要它（原先的问题）
 * 旧实现是"整张图按同一个强度混合"：背景、头发、眉毛、眼睛、衣服全都被一起模糊，
 * 美白则是在整张图上铺一层半透明白。结果就是**背景也糊、整张发白**——
 * 也就是验收标准里说的"糊成塑料 / 假白"。
 *
 * 真正的美颜必须**只作用于该动的地方**，而且要**软过渡**（硬阈值会留下肉眼可见的边）。
 * 所以这里全部返回 `0..1` 的**连续权重**，而不是布尔开关。
 *
 * ## 两个权重
 * | 权重 | 作用 | 不这么做会怎样 |
 * |---|---|---|
 * | [skinWeight] | 只动肤色像素 | 背景/头发/五官被一起模糊，整张图发灰 |
 * | [edgeGuard] | 模糊前后差异大的地方（边缘）少动 | 眼睛、唇线、发丝被抹平，人像变"塑料" |
 *
 * > "拒绝假白"由 [BeautyTone] 的提亮曲线负责（两端不动、中间提亮、亮部提得少），
 * > 所以这里不再单独做高光保护 —— 曲线本身就是最好的保护。
 *
 * ## 与 Android 无关
 * 全是整数/浮点运算，不碰 `Bitmap`/`Color` 等 Android 类 —— 因此每条规则都能被 JVM 单测直接钉死。
 * 权重函数是最容易"看起来对、实际偏"的地方（阈值差一点，效果就从"自然"变成"假"），
 * 靠肉眼在真机上试错代价太高。
 */
object BeautyMask {

    // ---- 肤色判定（YCbCr 色度平面）----
    // 经典的肤色范围：Cb 77~127、Cr 133~173。色度对亮度不敏感，
    // 所以同一张脸在亮处/暗处都能被认出来，比直接用 RGB 阈值稳。
    private const val CB_LO = 77f
    private const val CB_HI = 127f
    private const val CR_LO = 133f
    private const val CR_HI = 173f

    /** 色度边界的软过渡带宽：区间外再让 [SKIN_FEATHER] 的宽度线性衰减到 0。 */
    private const val SKIN_FEATHER = 18f

    /** 亮度下限保护：很暗的像素多半是头发/阴影，不该当皮肤处理。 */
    private const val LUMA_SKIN_LO = 45f
    private const val LUMA_SKIN_FEATHER = 35f

    // ---- 边缘保护 ----
    /** 模糊前后亮度差 ≤ 此值：认为平坦，正常磨皮 */
    private const val EDGE_FLAT_DIFF = 6f
    /** 亮度差 ≥ 此值：认为强边缘（眼睛/唇线/发丝），完全不动 */
    private const val EDGE_STRONG_DIFF = 42f

    /** 亮度（Rec.601，与项目其它处口径一致）。 */
    fun luma(r: Int, g: Int, b: Int): Float = 0.299f * r + 0.587f * g + 0.114f * b

    /**
     * 梯形权重：`[lo, hi]` 内为 1，向外各用一个 [margin] 宽的斜坡衰减到 0。
     *
     * ★ 用斜坡而不是"区间内 1、区间外 0"：硬跳变会在皮肤与背景交界处留下
     * 一圈可见的"美颜边界"，比不美颜更难看。所有软阈值都统一走这个函数。
     */
    fun rangeWeight(value: Float, lo: Float, hi: Float, margin: Float): Float {
        if (margin <= 0f) return if (value in lo..hi) 1f else 0f
        return when {
            value < lo - margin -> 0f
            value < lo -> (value - (lo - margin)) / margin
            value > hi + margin -> 0f
            value > hi -> ((hi + margin) - value) / margin
            else -> 1f
        }
    }

    /**
     * 肤色权重 `0..1`：色度落在肤色区间内 → 接近 1；越偏离越接近 0。
     *
     * 用 Cb、Cr 两个方向的权重相乘：任何一个方向明显不是肤色，整体就不算肤色。
     * 再乘一个亮度下限权重，把很暗的像素（头发/阴影）排除掉。
     */
    fun skinWeight(r: Int, g: Int, b: Int): Float {
        val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
        val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b
        val wCb = rangeWeight(cb, CB_LO, CB_HI, SKIN_FEATHER)
        val wCr = rangeWeight(cr, CR_LO, CR_HI, SKIN_FEATHER)
        val wLuma = rangeWeight(luma(r, g, b), LUMA_SKIN_LO, 255f, LUMA_SKIN_FEATHER)
        return wCb * wCr * wLuma
    }

    /**
     * 边缘保护权重 `0..1`：原图与模糊图的亮度差越大，越可能是五官/发丝这类边缘，
     * 越应该**少动**。
     *
     * @param centerLuma 原像素亮度
     * @param blurLuma   邻域模糊后的亮度
     */
    fun edgeGuard(centerLuma: Float, blurLuma: Float): Float {
        val diff = abs(centerLuma - blurLuma)
        // 差很小时返回 1（正常磨皮）；差很大时返回 0（完全保留原样）
        return rangeWeight(diff, 0f, EDGE_FLAT_DIFF, EDGE_STRONG_DIFF - EDGE_FLAT_DIFF)
    }
}
