package com.zhimei.camera.filter

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log

/**
 * LUT 的 **CPU 应用**（M5-04：把风格烘焙进成片）。
 *
 * ## 为什么需要它
 * 预览的 LUT 是 GPU 上跑的（`filter/gl/GlFilterProcessor`），但**成片**是相机输出的 JPEG，
 * 不经过我们的 GL 管线。若只让预览有 LUT，就会出现"取景很好看、拍出来没那个味道" ——
 * 正是"所见即所得"最忌讳的情况。故这里提供同一套 LUT 的 CPU 实现，拍照时把它烧进像素。
 *
 * ## 与 GPU 的一致性
 * 采样坐标映射（瓦片定位 + 三线性插值）与 [LutSampler.sample] **完全一致**，
 * 与 GLSL 着色器里的 `applyLut` 也是同一套规则。单测用"恒等 LUT"与
 * "强度 0"两侧夹住：前者要求逐像素还原原色，后者要求像素完全不动。
 * 另有一条 `分块结果 == 整块结果` 的断言，专门守 [applyToBitmap] 的条带切分逻辑。
 *
 * ## 内存：按行条带处理
 * 一张 4000×3000 的成片有 1200 万像素，一次性 `getPixels` 需要约 **48MB** 的 IntArray ——
 * 在拍照这种本就吃内存的时刻（原图 + 中间位图同时在内存）很容易 OOM。
 * 因此按「条带」处理：每次只取若干行（默认 128 行 ≈ 4000×128×4 ≈ 2MB），
 * 处理完写回再取下一段。峰值内存从 48MB 降到 2MB 量级 —— 与 M1-04 修 T11 时用的
 * 「滚动行缓冲」是同一个思路。
 *
 * ## 日志级别
 * - `i`：烘焙完成（含尺寸、强度、条带、耗时；真机调优靠它）
 * - `d`：跳过烘焙（强度 0）
 * - `w`：LUT 数据不合法（跳过，不崩）
 */
object LutApplier {

    private const val TAG = "LutApplier"

    /** 默认条带行数。128 行在 4000 宽的图上约 2MB 缓冲，兼顾内存与调用次数。 */
    const val DEFAULT_BAND_ROWS = 128

    /**
     * 对 ARGB 像素数组就地应用 LUT（纯计算，供单元测试直接调用）。
     *
     * @param pixels ARGB 数组（**就地修改**）
     * @param lut    LUT 展开图（ARGB，行主序）
     * @param lutSize 每通道级数（如 64）
     * @param intensity 强度 0~1（与预览同一口径：`out = 原色 + (lut色 − 原色) × 强度`）
     * @param count 只处理前 [count] 个像素（条带缓冲尾部可能未填满）
     */
    fun applyInPlace(
        pixels: IntArray,
        lut: IntArray,
        lutSize: Int,
        intensity: Float,
        count: Int = pixels.size
    ) {
        val t = intensity.coerceIn(0f, 1f)
        if (t <= 0f) return

        val imageSize = LutSampler.imageSizeFor(lutSize)
        val needed = imageSize * imageSize
        if (lutSize < 2 || lut.size < needed) {
            Log.w(TAG, "LUT 数据不合法：级数=$lutSize，像素数=${lut.size}（需要 $needed），已跳过")
            return
        }

        val last = (lutSize - 1).toFloat()
        val tileCount = LutSampler.TILE_COUNT
        val n = count.coerceIn(0, pixels.size)

        // ---- 预计算（把每像素的除法/取模降到 0 次）----
        // ① 每个蓝层的瓦片左上角偏移：只有 lutSize 种
        val tileBase = IntArray(lutSize) { b ->
            val tileX = b % tileCount
            val tileY = b / tileCount
            tileY * lutSize * imageSize + tileX * lutSize
        }
        // ② 256 级输入值的插值参数：低位下标与小数部分
        val lo = IntArray(256)
        val frac = FloatArray(256)
        for (v in 0 until 256) {
            val f = (v / 255f) * last
            // 端点收敛到 lutSize-2，保证 lo+1 始终在界内；此时 frac 恰为 1，插值到端点
            val i0 = if (f >= last) lutSize - 2 else f.toInt()
            lo[v] = i0
            frac[v] = f - i0
        }

        val alphaMask = 0xFF shl 24

        for (i in 0 until n) {
            val p = pixels[i]
            val rv = (p shr 16) and 0xFF
            val gv = (p shr 8) and 0xFF
            val bv = p and 0xFF

            val x0 = lo[rv]
            val y0 = lo[gv]
            val b0 = lo[bv]
            val tx = frac[rv]
            val ty = frac[gv]
            val tb = frac[bv]

            val inTile = y0 * imageSize + x0
            val base0 = tileBase[b0]
            val base1 = tileBase[b0 + 1]

            // 下层（蓝 = b0）与上层（蓝 = b0+1）各取瓦片内 4 个角点
            val p00 = lut[base0 + inTile]
            val p10 = lut[base0 + inTile + 1]
            val p01 = lut[base0 + inTile + imageSize]
            val p11 = lut[base0 + inTile + imageSize + 1]
            val q00 = lut[base1 + inTile]
            val q10 = lut[base1 + inTile + 1]
            val q01 = lut[base1 + inTile + imageSize]
            val q11 = lut[base1 + inTile + imageSize + 1]

            var outR = tri(p00, p10, p01, p11, q00, q10, q01, q11, tx, ty, tb, 16)
            var outG = tri(p00, p10, p01, p11, q00, q10, q01, q11, tx, ty, tb, 8)
            var outB = tri(p00, p10, p01, p11, q00, q10, q01, q11, tx, ty, tb, 0)

            // 强度混合（与 GLSL 的 mix(原色, lut色, intensity) 同一口径）
            if (t < 1f) {
                outR = rv + (outR - rv) * t
                outG = gv + (outG - gv) * t
                outB = bv + (outB - bv) * t
            }

            val ri = (outR + 0.5f).toInt().coerceIn(0, 255)
            val gi = (outG + 0.5f).toInt().coerceIn(0, 255)
            val bi = (outB + 0.5f).toInt().coerceIn(0, 255)
            pixels[i] = (p and alphaMask) or (ri shl 16) or (gi shl 8) or bi
        }
    }

    /**
     * 把 LUT 烘焙进整张位图（就地修改）。按行条带处理以控内存峰值。
     *
     * @return 耗时（毫秒）；跳过处理时返回 0
     */
    fun applyToBitmap(
        bitmap: Bitmap,
        lut: IntArray,
        lutSize: Int,
        intensity: Float,
        bandRows: Int = DEFAULT_BAND_ROWS
    ): Long {
        val t = intensity.coerceIn(0f, 1f)
        if (t <= 0f) {
            Log.d(TAG, "LUT 烘焙跳过：强度为 0")
            return 0L
        }
        val imageSize = LutSampler.imageSizeFor(lutSize)
        if (lutSize < 2 || lut.size < imageSize * imageSize) {
            Log.w(TAG, "LUT 数据不合法（级数=$lutSize，像素数=${lut.size}），跳过烘焙")
            return 0L
        }

        val startedAt = SystemClock.elapsedRealtime()
        val w = bitmap.width
        val h = bitmap.height
        val rows = bandRows.coerceIn(1, maxOf(h, 1))
        // 唯一的额外分配：一条行带的缓冲（4000×128 ≈ 2MB）
        val buffer = IntArray(w * rows)

        var y = 0
        var bands = 0
        while (y < h) {
            val n = minOf(rows, h - y)
            bitmap.getPixels(buffer, 0, w, 0, y, w, n)
            applyInPlace(buffer, lut, lutSize, t, w * n)
            bitmap.setPixels(buffer, 0, w, 0, y, w, n)
            y += n
            bands++
        }

        val cost = SystemClock.elapsedRealtime() - startedAt
        Log.i(
            TAG,
            "LUT 烘焙完成: ${w}x$h（${bands} 条带×${rows} 行，缓冲 ${buffer.size * 4 / 1024}KB）, " +
                    "强度=${(t * 100).toInt()}%, 耗时=${cost}ms"
        )
        return cost
    }

    /**
     * 三线性插值取一个通道。
     *
     * 先在下层（蓝=b0）与上层（蓝=b0+1）各做一次双线性，再按蓝方向线性混合。
     *
     * @param shift 通道位移（R=16, G=8, B=0）
     * @return 0~255 的浮点结果（调用方再截断）
     */
    private inline fun tri(
        p00: Int, p10: Int, p01: Int, p11: Int,
        q00: Int, q10: Int, q01: Int, q11: Int,
        tx: Float, ty: Float, tb: Float, shift: Int
    ): Float {
        val low = bilerp(p00, p10, p01, p11, tx, ty, shift)
        val high = bilerp(q00, q10, q01, q11, tx, ty, shift)
        return low + (high - low) * tb
    }

    /** 单层内的双线性插值。 */
    private inline fun bilerp(c00: Int, c10: Int, c01: Int, c11: Int, tx: Float, ty: Float, shift: Int): Float {
        val a = ((c00 shr shift) and 0xFF).toFloat()
        val b = ((c10 shr shift) and 0xFF).toFloat()
        val c = ((c01 shr shift) and 0xFF).toFloat()
        val d = ((c11 shr shift) and 0xFF).toFloat()
        val top = a + (b - a) * tx
        val bottom = c + (d - c) * tx
        return top + (bottom - top) * ty
    }
}
