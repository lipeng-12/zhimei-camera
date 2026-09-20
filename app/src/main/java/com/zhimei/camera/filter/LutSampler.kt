package com.zhimei.camera.filter

import kotlin.math.floor

/**
 * 3D LUT（查找表）的规格与采样（M5-01 第 2 步）。
 *
 * ## LUT 是什么
 * 色彩矩阵只能做**线性**变换（每通道独立按比例缩放+偏移），做不出胶片那种
 * 「暗部偏青、高光偏暖、中间调压低」的复杂色调。LUT 则是一张**颜色对照表**：
 * 把每个输入颜色 (R,G,B) 直接映射到一个输出颜色，可实现任意复杂调色。
 *
 * ## 3D LUT 怎么存成一张 2D 图
 * 完整 3D 查找表是 `N×N×N` 的三维数据，无法直接当纹理用，故**展开成一张 2D 图**：
 * - 把 N 个「蓝层」（B 固定）排成 `√N × √N` 的瓦片网格；
 * - 每个瓦片内：横轴 = R、纵轴 = G（各 N 级）；
 * - 例：N=64 时，为 `8×8` 个 `64×64` 瓦片，总图 **512×512**。
 *
 * 采样时：用 B 定位瓦片层 → 在瓦片内用 (R,G) 双线性取值 → 相邻两层间再线性插值
 * （即三线性插值）。GLSL 着色器实现同一套公式（见 `GlFilterProcessor`）。
 *
 * ## 为什么这里也有一份 CPU 实现
 * 采样公式容易写错（行列顺序、瓦片定位、归一化边界），而 GPU 结果又无法在编译期验证。
 * 把同一套公式写成 CPU 纯函数后，可用**恒等 LUT**（输入什么就输出什么）做单测：
 * 「恒等 LUT 采样任意颜色应还原原色」——这一条断言同时锁住了**生成**与**采样**两侧的
 * 坐标映射是否自洽。若两者不符，测试立刻失败，不必等真机。
 *
 * ## 说明
 * 本类**不打日志**（纯数据与纯函数）。
 */
object LutSampler {

    /** 瓦片网格边长（8×8 = 64 个蓝层，对应每通道 64 级） */
    const val TILE_COUNT = 8

    /** 默认 LUT 每通道级数（64 级 × 64 级 × 64 级） */
    const val LUT_SIZE = 64

    /** 默认 LUT 展开图边长（512×512） */
    const val IMAGE_SIZE = TILE_COUNT * LUT_SIZE

    /** 给定 LUT 级数时展开图的边长。 */
    fun imageSizeFor(lutSize: Int): Int = TILE_COUNT * lutSize

    /**
     * 生成**恒等 LUT**（纯函数，供单元测试直接调用）。
     *
     * 恒等 LUT 表示「不做任何改变」：某点颜色是什么，查表后还是什么。
     * 用途：① 作为中性基准验证采样公式；② 作为强度混合的起点。
     *
     * @return ARGB 像素数组，长度 = `(8×lutSize)²`，行主序
     */
    fun identityLut(lutSize: Int = LUT_SIZE): IntArray {
        val imageSize = TILE_COUNT * lutSize
        val pixels = IntArray(imageSize * imageSize)
        val last = (lutSize - 1).toFloat()

        for (tileY in 0 until TILE_COUNT) {
            for (tileX in 0 until TILE_COUNT) {
                val blueIndex = tileY * TILE_COUNT + tileX   // 0 .. lutSize-1
                val b = blueIndex / last
                for (y in 0 until lutSize) {
                    val g = y / last
                    for (x in 0 until lutSize) {
                        val r = x / last
                        val px = tileX * lutSize + x
                        val py = tileY * lutSize + y
                        pixels[py * imageSize + px] = pack(r, g, b)
                    }
                }
            }
        }
        return pixels
    }

    /**
     * 用 [lut] 对颜色 (r,g,b) 做三线性采样（纯函数，供单元测试直接调用）。
     *
     * 与 GLSL 着色器中的 `applyLut` 使用**同一套坐标映射规则**。
     *
     * @param lut ARGB 像素数组（行主序）
     * @param lutSize 每通道级数（如 64）
     * @param r/g/b 输入颜色（0~1）
     * @return 映射后颜色（0~1，长度 3）
     */
    fun sample(lut: IntArray, lutSize: Int, r: Float, g: Float, b: Float): FloatArray {
        val imageSize = imageSizeFor(lutSize)
        val last = (lutSize - 1).toFloat()

        // 蓝方向定位：b 落在哪两层之间
        val blue = b.coerceIn(0f, 1f) * last
        val b0 = floor(blue).toInt().coerceIn(0, lutSize - 1)
        val b1 = (b0 + 1).coerceAtMost(lutSize - 1)
        val bf = blue - b0

        val low = sampleTile(lut, imageSize, lutSize, b0, r, g)
        val high = sampleTile(lut, imageSize, lutSize, b1, r, g)

        return floatArrayOf(
            low[0] + (high[0] - low[0]) * bf,
            low[1] + (high[1] - low[1]) * bf,
            low[2] + (high[2] - low[2]) * bf
        )
    }

    /** 在单个瓦片（固定蓝层）内按 (r,g) 双线性取值。 */
    private fun sampleTile(
        lut: IntArray,
        imageSize: Int,
        lutSize: Int,
        blueIndex: Int,
        r: Float,
        g: Float
    ): FloatArray {
        val last = (lutSize - 1).toFloat()
        val tileX = blueIndex % TILE_COUNT
        val tileY = blueIndex / TILE_COUNT

        val fx = r.coerceIn(0f, 1f) * last
        val fy = g.coerceIn(0f, 1f) * last
        val x0 = floor(fx).toInt().coerceIn(0, lutSize - 1)
        val y0 = floor(fy).toInt().coerceIn(0, lutSize - 1)
        val x1 = (x0 + 1).coerceAtMost(lutSize - 1)
        val y1 = (y0 + 1).coerceAtMost(lutSize - 1)
        val tx = fx - x0
        val ty = fy - y0

        val c00 = getRgb(lut, imageSize, tileX * lutSize + x0, tileY * lutSize + y0)
        val c10 = getRgb(lut, imageSize, tileX * lutSize + x1, tileY * lutSize + y0)
        val c01 = getRgb(lut, imageSize, tileX * lutSize + x0, tileY * lutSize + y1)
        val c11 = getRgb(lut, imageSize, tileX * lutSize + x1, tileY * lutSize + y1)

        return floatArrayOf(
            bilinear(c00[0], c10[0], c01[0], c11[0], tx, ty),
            bilinear(c00[1], c10[1], c01[1], c11[1], tx, ty),
            bilinear(c00[2], c10[2], c01[2], c11[2], tx, ty)
        )
    }

    private fun bilinear(c00: Float, c10: Float, c01: Float, c11: Float, tx: Float, ty: Float): Float {
        val top = c00 + (c10 - c00) * tx
        val bottom = c01 + (c11 - c01) * tx
        return top + (bottom - top) * ty
    }

    private fun getRgb(lut: IntArray, imageSize: Int, x: Int, y: Int): FloatArray {
        val p = lut[y * imageSize + x]
        return floatArrayOf(
            ((p shr 16) and 0xFF) / 255f,
            ((p shr 8) and 0xFF) / 255f,
            (p and 0xFF) / 255f
        )
    }

    private fun pack(r: Float, g: Float, b: Float): Int {
        val ri = (r * 255f + 0.5f).toInt().coerceIn(0, 255)
        val gi = (g * 255f + 0.5f).toInt().coerceIn(0, 255)
        val bi = (b * 255f + 0.5f).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
    }
}
