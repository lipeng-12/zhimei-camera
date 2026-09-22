package com.zhimei.camera.params

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.os.SystemClock
import android.util.Log
import kotlin.math.abs

/**
 * 图像调节器
 *
 * 把 ParameterManager 中"手动/场景调节值"真正落到画面上。
 *
 * 背景：此前饱和度、对比度、锐度三个滑块只把值存进 ParameterManager 的字段，
 * 全项目没有任何消费方；白平衡更是只执行了一句 Log。
 * 结果是这些控件"看着能拖、画面毫无变化"。本类补上缺失的这一步。
 *
 * 取值口径（与 UI 滑块范围一致）：
 *  - saturation 饱和度：-20 ~ +20
 *  - contrast   对比度：-20 ~ +20
 *  - sharpness  锐度  ：-20 ~ +20
 *  - brightness 亮度  ：-20 ~ +20（M6-03 新增；拍照链路仅「一键轻修」会用到）
 *  - whiteBalance 白平衡：WhiteBalance 枚举 → 通道增益
 *  - customGains 自定义通道增益：长度 3（单位增益为 1），**优先于枚举白平衡**
 *    （一键轻修 M6-08 的自动白平衡用它；两者同时给出时不会叠加，避免双重校正）
 *
 * 实现说明：
 *  - 亮度/饱和度/对比度/白平衡都是逐像素线性变换，用 ColorMatrix 一次性合成后绘制，开销极低
 *  - 锐化在数学上是卷积，ColorMatrix 做不到，另用 3x3 拉普拉斯核实现
 *  - ★ 四项色调参数全为默认值时**不做色彩矩阵绘制**（少一次整图拷贝）；
 *    这既是省开销，也让"分步执行"（先色调、再锐化）与"一次调用"完全等价
 */
object ImageAdjuster {

    private const val TAG = "ImageAdjuster"

    /** 锐化强度上限系数（amount = ±20 时对应的权重） */
    private const val MAX_SHARPEN_WEIGHT = 0.6f

    /** 亮度偏移上限（brightness = ±20 时对应 ±51 灰阶，约 ±20%） */
    private const val MAX_BRIGHTNESS_OFFSET = 51f

    /** 通道增益视为"中性（= 1）"的容差：小于它就不做任何处理 */
    private const val NEUTRAL_GAIN_EPS = 0.004f

    /**
     * 判断这组参数是否会产生可见变化。
     * 全部为默认值时直接跳过处理，省掉一次整图拷贝。
     */
    fun hasVisibleEffect(
        saturation: Int,
        contrast: Int,
        whiteBalance: ParameterManager.WhiteBalance,
        sharpness: Int,
        brightness: Int = 0,
        customGains: FloatArray? = null
    ): Boolean {
        val customWbActive = customGains != null && customGains.size == 3 && !isNeutralGains(customGains)
        val visible = saturation != 0 ||
                contrast != 0 ||
                sharpness != 0 ||
                brightness != 0 ||
                customWbActive ||
                whiteBalance != ParameterManager.WhiteBalance.AUTO
        Log.v(TAG, "参数可见性判定: 亮度=$brightness 饱和度=$saturation 对比度=$contrast " +
                "白平衡=${whiteBalance.displayName} 锐度=$sharpness " +
                "自动白平衡=${if (customWbActive) "有" else "无"} → " +
                "${if (visible) "需要处理" else "全部默认，跳过"}")
        return visible
    }

    /**
     * 依次应用 白平衡 → 亮度 → 饱和度 → 对比度 → 锐度。
     *
     * @param brightness 亮度 -20~+20（默认 0 = 不调整；带默认值是为了不打扰既有调用方）
     * @return 处理后的新 Bitmap；无可见变化时**原样返回入参**，调用方需用同一性判断后再决定是否回收
     */
    fun apply(
        source: Bitmap,
        saturation: Int,
        contrast: Int,
        whiteBalance: ParameterManager.WhiteBalance,
        sharpness: Int,
        brightness: Int = 0,
        customGains: FloatArray? = null
    ): Bitmap {
        val startedAt = SystemClock.elapsedRealtime()
        val gainsText =
            if (customGains != null) ", 自定义增益=${customGains.contentToString()}" else ""
        Log.d(TAG, "开始图像调节: 输入 ${source.width}x${source.height}, 亮度=$brightness, " +
                "饱和度=$saturation, 对比度=$contrast, 白平衡=${whiteBalance.displayName}, " +
                "锐度=$sharpness$gainsText")

        // 白平衡 / 亮度 / 饱和度 / 对比度 合成一个 ColorMatrix，一次绘制完成
        val customWbActive = customGains != null && customGains.size == 3 && !isNeutralGains(customGains)
        val toneNeeded = saturation != 0 || contrast != 0 || brightness != 0 ||
                whiteBalance != ParameterManager.WhiteBalance.AUTO || customWbActive
        var bitmap = if (toneNeeded) {
            val matrixStartedAt = SystemClock.elapsedRealtime()
            val result = applyColorMatrix(
                source,
                buildColorMatrix(saturation, contrast, whiteBalance, brightness, customGains)
            )
            Log.d(TAG, "色彩矩阵应用完成: ${result.width}x${result.height}, " +
                    "耗时=${SystemClock.elapsedRealtime() - matrixStartedAt}ms")
            result
        } else {
            Log.d(TAG, "色彩矩阵跳过: 亮度/饱和度/对比度/白平衡均为默认值（省一次整图拷贝）")
            source
        }
        /** 当前 [bitmap] 是否是我们新分配的（否则就是调用方的入参，绝不能回收） */
        var owned = toneNeeded

        if (sharpness != 0) {
            val sharpenStartedAt = SystemClock.elapsedRealtime()
            val sharpened = applySharpen(bitmap, sharpness)
            if (sharpened !== bitmap) {
                // ★ 只在色调段确实新建过位图时才回收中间图 ——
                // 色调段被跳过时 bitmap 仍是**调用方的入参**，回收它会让调用方拿到已回收位图
                if (owned) bitmap.recycle()
                bitmap = sharpened
            }
            Log.d(TAG, "锐化完成: ${bitmap.width}x${bitmap.height}, " +
                    "耗时=${SystemClock.elapsedRealtime() - sharpenStartedAt}ms")
        } else {
            Log.d(TAG, "锐化跳过: 强度为 0")
        }

        Log.d(TAG, "图像调节结束: 总耗时=${SystemClock.elapsedRealtime() - startedAt}ms")
        return bitmap
    }

    // ===== 色彩三件套（ColorMatrix） =====

    private fun buildColorMatrix(
        saturation: Int,
        contrast: Int,
        whiteBalance: ParameterManager.WhiteBalance,
        brightness: Int = 0,
        customGains: FloatArray? = null
    ): ColorMatrix {
        val result = ColorMatrix() // 单位阵
        val applied = mutableListOf<String>()

        // ★ 自定义通道增益（一键轻修 M6-08 的自动白平衡）优先于枚举白平衡：
        //   两者同时存在时以自定义为准，避免"自动算出的校正"与"用户手选的校正"叠加成双重校正。
        val wb = channelGainsMatrix(customGains) ?: whiteBalanceMatrix(whiteBalance)
        if (wb != null) {
            result.postConcat(wb)
            applied.add(
                if (customGains != null && !isNeutralGains(customGains)) {
                    "自动白平衡(${"%.3f".format(customGains[0])}/" +
                            "${"%.3f".format(customGains[1])}/${"%.3f".format(customGains[2])})"
                } else {
                    "白平衡(${whiteBalance.displayName})"
                }
            )
        }

        if (brightness != 0) {
            // 纯偏移，放在饱和度之前：亮度先整体抬/压，再由对比度围绕中灰拉伸
            result.postConcat(brightnessMatrix(brightness))
            applied.add("亮度(${"%+d".format(brightness)} → ${"%.0f".format(brightness / 20f * MAX_BRIGHTNESS_OFFSET)})")
        }

        if (saturation != 0) {
            // -20 → 0.8（降饱和），+20 → 1.2（增饱和）
            val scale = 1f + saturation / 100f
            val satMatrix = ColorMatrix().apply { setSaturation(scale) }
            result.postConcat(satMatrix)
            applied.add("饱和度(x${"%.2f".format(scale)})")
        }

        if (contrast != 0) {
            val scale = 1f + contrast / 100f // -20 → 0.8，+20 → 1.2
            result.postConcat(contrastMatrix(contrast))
            applied.add("对比度(x${"%.2f".format(scale)})")
        }

        Log.v(TAG, "合成 ColorMatrix: ${if (applied.isEmpty()) "无（单位阵）" else applied.joinToString(" + ")}")
        return result
    }

    /**
     * 亮度矩阵：三通道同加一个偏移量
     * out = in + offset
     */
    private fun brightnessMatrix(brightness: Int): ColorMatrix {
        val offset = brightness / 20f * MAX_BRIGHTNESS_OFFSET
        return ColorMatrix(
            floatArrayOf(
                1f, 0f, 0f, 0f, offset,
                0f, 1f, 0f, 0f, offset,
                0f, 0f, 1f, 0f, offset,
                0f, 0f, 0f, 1f, 0f
            )
        )
    }

    /**
     * 对比度矩阵：以中灰(127.5)为轴心缩放
     * out = (in - 127.5) * c + 127.5
     */
    private fun contrastMatrix(contrast: Int): ColorMatrix {
        val c = 1f + contrast / 100f // -20 → 0.8，+20 → 1.2
        val t = (1f - c) * 127.5f
        return ColorMatrix(
            floatArrayOf(
                c, 0f, 0f, 0f, t,
                0f, c, 0f, 0f, t,
                0f, 0f, c, 0f, t,
                0f, 0f, 0f, 1f, 0f
            )
        )
    }

    /**
     * 白平衡矩阵：用 RGB 通道增益模拟色温偏移。
     *
     * 思路是"抵消环境光造成的偏色"：
     *  - 阴天/阴影的光偏冷 → 补暖（加红、减蓝）
     *  - 白炽灯的光偏暖 → 降温（减红、加蓝）
     *  - 荧光灯偏绿 → 轻微补品红
     *
     * AUTO 返回 null，表示不做任何改动。
     */
    private fun whiteBalanceMatrix(whiteBalance: ParameterManager.WhiteBalance): ColorMatrix? {
        val (r, g, b) = when (whiteBalance) {
            ParameterManager.WhiteBalance.AUTO -> return null
            ParameterManager.WhiteBalance.DAYLIGHT -> Triple(1.00f, 1.00f, 1.00f)
            ParameterManager.WhiteBalance.CLOUDY -> Triple(1.08f, 1.00f, 0.93f)
            ParameterManager.WhiteBalance.INCANDESCENT -> Triple(0.90f, 1.00f, 1.12f)
            ParameterManager.WhiteBalance.FLUORESCENT -> Triple(1.03f, 0.97f, 1.04f)
            ParameterManager.WhiteBalance.SHADE -> Triple(1.11f, 1.00f, 0.90f)
        }
        return ColorMatrix(
            floatArrayOf(
                r, 0f, 0f, 0f, 0f,
                0f, g, 0f, 0f, 0f,
                0f, 0f, b, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )
        )
    }

    /**
     * 通道增益矩阵（自定义 R/G/B 增益）。
     *
     * 与 [whiteBalanceMatrix] 的区别**只在来源**：那边是用户从固定选项里选的色温预设，
     * 这边是一键轻修（M6-08）**从画面统计里算出来的**增益。矩阵构造完全一样，
     * 所以共用同一个类 —— 全项目只允许存在一处"白平衡怎么变成矩阵"的实现。
     *
     * @param gains 长度 3、单位增益为 1；传入 null 或全为中性时返回 null，表示"不动手"
     */
    private fun channelGainsMatrix(gains: FloatArray?): ColorMatrix? {
        if (gains == null) return null
        if (gains.size != 3) {
            Log.w(TAG, "通道增益长度非法（${gains.size}），忽略这次白平衡")
            return null
        }
        if (isNeutralGains(gains)) return null
        return ColorMatrix(
            floatArrayOf(
                gains[0], 0f, 0f, 0f, 0f,
                0f, gains[1], 0f, 0f, 0f,
                0f, 0f, gains[2], 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )
        )
    }

    /** 三个通道增益是否都等于 1（容差 [NEUTRAL_GAIN_EPS]，避免浮点噪声触发整图处理）。 */
    private fun isNeutralGains(gains: FloatArray): Boolean =
        gains.size == 3 && gains.all { abs(it - 1f) <= NEUTRAL_GAIN_EPS }

    private fun applyColorMatrix(source: Bitmap, matrix: ColorMatrix): Bitmap {
        val result = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(matrix)
        }
        canvas.drawBitmap(source, 0f, 0f, paint)
        Log.v(TAG, "ColorMatrix 绘制到新位图: ${source.width}x${source.height}, " +
                "结果 ${result.byteCount / 1024}KB")
        return result
    }

    // ===== 锐化（3x3 卷积） =====

    /**
     * 锐化 / 柔化，等价于 Unsharp Mask 的简化形式：
     *
     *   out = center * (1 + 4k) - k * (上 + 下 + 左 + 右)
     *
     * k > 0 时增强边缘（锐化），k < 0 时平滑（柔化）。
     *
     * 内存策略：不一次性分配整图 IntArray
     * （4000x3000 的两份整图数组约 96MB，低端机上极易 OOM），
     * 改为滚动缓存 3 行 + 逐行写回。
     */
    private fun applySharpen(source: Bitmap, amount: Int): Bitmap {
        val w = source.width
        val h = source.height
        if (w < 3 || h < 3) {
            Log.w(TAG, "锐化跳过: 尺寸过小无法卷积 (${w}x$h)")
            return source
        }

        val k = amount / 20f * MAX_SHARPEN_WEIGHT // -0.6 ~ +0.6
        val centerWeight = 1f + 4f * k
        val sideWeight = -k

        // 内存说明：此处刻意不做整图 IntArray（4000x3000 的两份整图数组约 96MB），
        // 仅滚动缓存 3 行，实际峰值内存约 3 行 × 4 字节
        Log.d(TAG, "开始锐化: ${w}x$h, amount=$amount, k=${"%.3f".format(k)}, " +
                "滚动缓冲约 ${w * 4 * 4 / 1024}KB（未整图分配）")

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)

        // 滚动三行像素缓存
        var prev = IntArray(w)
        var cur = IntArray(w)
        var next = IntArray(w)
        val outRow = IntArray(w)

        source.getPixels(prev, 0, w, 0, 0, w, 1)
        source.getPixels(cur, 0, w, 0, 1, w, 1)
        if (h > 2) source.getPixels(next, 0, w, 0, 2, w, 1)

        // 首行无上一行，原样搬运
        result.setPixels(prev, 0, w, 0, 0, w, 1)

        for (y in 1 until h - 1) {
            // 左右边界列无法卷积，原样搬运
            outRow[0] = cur[0]
            outRow[w - 1] = cur[w - 1]

            for (x in 1 until w - 1) {
                val p = cur[x]
                val pr = (p shr 16) and 0xFF
                val pg = (p shr 8) and 0xFF
                val pb = p and 0xFF

                val nr = sharpenChannel(
                    pr, centerWeight, sideWeight,
                    (prev[x] shr 16) and 0xFF, (next[x] shr 16) and 0xFF,
                    (cur[x - 1] shr 16) and 0xFF, (cur[x + 1] shr 16) and 0xFF
                )
                val ng = sharpenChannel(
                    pg, centerWeight, sideWeight,
                    (prev[x] shr 8) and 0xFF, (next[x] shr 8) and 0xFF,
                    (cur[x - 1] shr 8) and 0xFF, (cur[x + 1] shr 8) and 0xFF
                )
                val nb = sharpenChannel(
                    pb, centerWeight, sideWeight,
                    prev[x] and 0xFF, next[x] and 0xFF,
                    cur[x - 1] and 0xFF, cur[x + 1] and 0xFF
                )

                outRow[x] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }

            result.setPixels(outRow, 0, w, 0, y, w, 1)

            // 向上滚动一行
            if (y + 2 < h) {
                val recycled = prev
                prev = cur
                cur = next
                next = recycled
                source.getPixels(next, 0, w, 0, y + 2, w, 1)
            }
        }

        // 末行同样无下一行，原样搬运
        source.getPixels(outRow, 0, w, 0, h - 1, w, 1)
        result.setPixels(outRow, 0, w, 0, h - 1, w, 1)

        Log.v(TAG, "锐化像素处理完成: 输出 ${result.width}x${result.height}")
        return result
    }

    private fun sharpenChannel(
        value: Int,
        centerWeight: Float,
        sideWeight: Float,
        up: Int,
        down: Int,
        left: Int,
        right: Int
    ): Int {
        val v = centerWeight * value + sideWeight * (up + down + left + right)
        return v.toInt().coerceIn(0, 255)
    }
}
