package com.zhimei.camera.params

import com.zhimei.camera.beauty.BeautyProcessor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 一键轻修（M6-08，规格 **B3**）—— 「懒人直出」用的一步式画质兜底。
 *
 * ## 定位
 * 规格的要求是「**手动为主 + 可选轻修，绝不强制自动修图**」，所以：
 * - 这是一个**独立开关，默认关闭**，打开才生效；
 * - 打开后只做**保守**的一点点改善：轻微的自动白平衡 + 对比度/亮度/饱和度微调 +
 *   美颜的**最低档兜底**（磨皮 1 档、美白 1 档，大眼与瘦脸**不自动开**）。
 *
 * ## 为什么单独一个模块（而不是塞进 ImageAdjuster）
 * 本类做的是「**从图像统计推导出一套保守参数**」，与「把参数应用到像素」是两件事。
 * 拆开之后，推导部分全是纯函数（不碰任何 Android 类），可以被单测完整覆盖 ——
 * 而这类"自动判断"最容易出的问题（判断反了、校正过猛、把好图也硬修一遍）
 * 恰恰是**只能靠单测发现**的。
 *
 * ## 设计红线
 * | 红线 | 原因 |
 * |---|---|
 * | 白平衡增益钳制在 ±7% | 灰世界假设在**大面积单色**画面（晚霞、绿草地）上会明显失准，钳制是安全网 |
 * | 偏色小于 2% 视为已平衡，**一个像素都不动** | 否则会把本来就正常的照片越修越偏，且白白多跑一遍整图处理 |
 * | 对比度/亮度/饱和度只做**小幅**（≤6 档） | 保守优先：轻修"看不出来"才算成功 |
 * | 美颜只做**兜底**（取较大档），绝不削减用户已调高的档位 | 用户的手动设置永远优先 |
 *
 * ## 日志
 * 本类自身不打日志（纯计算，由调用方汇总打印），[Plan.describe] 提供人类可读摘要。
 */
object AutoEnhance {

    // ===== 保守边界（改这些值等于改观感，务必同步跑单测）=====

    /** 白平衡增益下限（0.93 = 最多减 7%） */
    const val WB_GAIN_MIN = 0.93f

    /** 白平衡增益上限（1.07 = 最多加 7%） */
    const val WB_GAIN_MAX = 1.07f

    /** 偏色死区：增益偏离 1 不超过这个量就认为"已经平衡"，完全不动 */
    const val WB_DEADZONE = 0.02f

    /** 亮度微调上限（绝对值） */
    const val MAX_BRIGHTNESS = 4

    /** 饱和度微调上限 */
    const val MAX_SATURATION = 6

    /** 对比度微调上限 */
    const val MAX_CONTRAST = 6

    /** 锐度固定微调量（轻修的核心收益之一：照片"更实"） */
    const val SHARPNESS = 3

    /** 一键轻修给的美颜兜底档（用户档位更高时保留用户的） */
    const val BEAUTY_SMOOTH_FLOOR = 1
    const val BEAUTY_WHITEN_FLOOR = 1

    /** 调节项的取值范围，与相机页/编辑页滑块口径一致 */
    const val LEVEL_MIN = -20
    const val LEVEL_MAX = 20

    // 判定阈值（0..255 亮度 / 0..1 比例）
    private const val LUMA_VERY_DARK = 68f
    private const val LUMA_DARK = 88f
    private const val LUMA_BRIGHT = 186f
    private const val RANGE_NARROW = 0.50f
    private const val RANGE_MEDIUM = 0.66f
    private const val SAT_LOW = 0.18f
    private const val SAT_MEDIUM = 0.28f

    /** 增益视为"中性"的容差（用于判断是否需要走色彩矩阵） */
    private const val NEUTRAL_EPS = 0.004f

    /**
     * 图像统计结果（纯数据，无 Android 类型）。
     *
     * 只取**推导参数真正需要**的几项：三通道均值（白平衡）、亮度均值（曝光）、
     * 5%/95% 分位亮度（动态范围）、平均饱和度（灰蒙感）。
     */
    data class Stats(
        val avgR: Float,
        val avgG: Float,
        val avgB: Float,
        /** 平均亮度，0..255 */
        val avgLuma: Float,
        /** 亮度 5% 分位（暗部代表值） */
        val lowLuma: Float,
        /** 亮度 95% 分位（亮部代表值） */
        val highLuma: Float,
        /** 平均饱和度，0..1（(max-min)/max） */
        val avgSaturation: Float,
        /** 参与统计的像素数（0 表示输入非法，后续一律不动手） */
        val sampleCount: Int
    ) {
        /** 动态范围 0..1：5%~95% 分位跨度，越小说明画面越"灰平" */
        val dynamicRange: Float get() = ((highLuma - lowLuma) / 255f).coerceIn(0f, 1f)
    }

    /**
     * 一键轻修的执行计划（推导结果）。
     *
     * 分三个通道增益（而不是 FloatArray）是为了让 `data class` 的相等性与单测断言都干净。
     */
    data class Plan(
        val gainR: Float,
        val gainG: Float,
        val gainB: Float,
        val brightness: Int,
        val saturation: Int,
        val contrast: Int,
        val sharpness: Int,
        val beautySmooth: Int,
        val beautyWhiten: Int,
        /** 白平衡是否真的需要动手 */
        val whiteBalanceActive: Boolean
    ) {
        /** 是否需要走色彩矩阵（白平衡或某项色调非默认） */
        val toneActive: Boolean
            get() = whiteBalanceActive || brightness != 0 || saturation != 0 ||
                    contrast != 0 || sharpness != 0

        fun gains(): FloatArray = floatArrayOf(gainR, gainG, gainB)

        /** 人类可读摘要（供调用方打日志）。 */
        fun describe(): String = if (!toneActive) {
            "无需轻修（画面已达标）"
        } else {
            "白平衡=${if (whiteBalanceActive) "%.3f/%.3f/%.3f".format(gainR, gainG, gainB) else "不动"}、" +
                    "亮度=${signed(brightness)} 对比度=${signed(contrast)} " +
                    "饱和度=${signed(saturation)} 锐度=${signed(sharpness)}"
        }

        private fun signed(v: Int) = if (v > 0) "+$v" else "$v"
    }

    /** 无操作计划（用于"输入非法/统计失败"时的安全降级）。 */
    val NO_OP: Plan = Plan(
        gainR = 1f, gainG = 1f, gainB = 1f,
        brightness = 0, saturation = 0, contrast = 0, sharpness = 0,
        beautySmooth = 0, beautyWhiten = 0,
        whiteBalanceActive = false
    )

    /**
     * 统计一帧像素（纯函数）。
     *
     * @param pixels ARGB_8888 打包整数数组（Bitmap.getPixels 的格式）
     * @param width  宽（像素）
     * @param height 高（像素）
     */
    fun analyze(pixels: IntArray, width: Int, height: Int): Stats {
        require(width > 0 && height > 0) { "尺寸非法: ${width}x$height" }
        val n = width * height
        require(pixels.size >= n) { "像素数不足: 数组=${pixels.size}, 需要=$n" }

        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var sumLuma = 0.0
        var sumSat = 0.0
        val histogram = IntArray(256)

        for (i in 0 until n) {
            val c = pixels[i]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            sumR += r
            sumG += g
            sumB += b

            // 亮度用 Rec.601（与项目其它处口径一致）
            val luma = 0.299f * r + 0.587f * g + 0.114f * b
            sumLuma += luma
            histogram[luma.toInt().coerceIn(0, 255)]++

            // 饱和度：(max-min)/max，比 HSV 的完整换算便宜，且足够描述"灰不灰"
            val mx = max(r, max(g, b))
            if (mx > 0) {
                val mn = min(r, min(g, b))
                sumSat += (mx - mn).toFloat() / mx
            }
        }

        return Stats(
            avgR = sumR.toFloat() / n,
            avgG = sumG.toFloat() / n,
            avgB = sumB.toFloat() / n,
            avgLuma = (sumLuma / n).toFloat(),
            lowLuma = percentile(histogram, 0.05f, n),
            highLuma = percentile(histogram, 0.95f, n),
            avgSaturation = (sumSat / n).toFloat(),
            sampleCount = n
        )
    }

    /**
     * 从统计结果推导保守的执行计划（纯函数）。
     *
     * 每一条判断都刻意写成"**只有明显有问题才动**"：宁可不修，也不要把好照片修坏。
     */
    fun planFrom(stats: Stats): Plan {
        if (stats.sampleCount <= 0) return NO_OP

        val (gainR, gainG, gainB, wbActive) = whiteBalance(stats.avgR, stats.avgG, stats.avgB)

        val brightness = when {
            stats.avgLuma < LUMA_VERY_DARK -> MAX_BRIGHTNESS
            stats.avgLuma < LUMA_DARK -> 2
            stats.avgLuma > LUMA_BRIGHT -> -2
            else -> 0
        }

        val contrast = when {
            stats.dynamicRange < RANGE_NARROW -> MAX_CONTRAST
            stats.dynamicRange < RANGE_MEDIUM -> 3
            else -> 0
        }

        val saturation = when {
            stats.avgSaturation < SAT_LOW -> MAX_SATURATION - 1
            stats.avgSaturation < SAT_MEDIUM -> 2
            else -> 0
        }

        return Plan(
            gainR = gainR,
            gainG = gainG,
            gainB = gainB,
            brightness = brightness,
            saturation = saturation,
            contrast = contrast,
            sharpness = SHARPNESS,
            beautySmooth = BEAUTY_SMOOTH_FLOOR,
            beautyWhiten = BEAUTY_WHITEN_FLOOR,
            whiteBalanceActive = wbActive
        )
    }

    /**
     * 灰世界白平衡（纯函数）。
     *
     * 假设"整幅画面的平均色应该是中性灰"，于是把 G 通道当作基准（G 不动 ⇒ 整体亮度基本不变），
     * 用 `avgG / avgR`、`avgG / avgB` 作为红、蓝增益。
     *
     * ★ 两道安全网：
     * 1. **死区**：增益与 1 的差距 ≤ [WB_DEADZONE] 时直接返回 1（不动手）；
     * 2. **钳制**：增益被限制在 [WB_GAIN_MIN] ~ [WB_GAIN_MAX]，避免场面单色（晚霞/草地）被"矫枉过正"。
     */
    fun whiteBalance(avgR: Float, avgG: Float, avgB: Float): WbResult {
        if (avgR <= 0f || avgG <= 0f || avgB <= 0f) return WbResult(1f, 1f, 1f, false)
        val r = clampGain(avgG / avgR)
        val b = clampGain(avgG / avgB)
        // 是否真需要动手：以**死区**为准（clampGain 已把死区内的偏差压回 1，这里再判定一次更直观）
        val active = abs(r - 1f) > WB_DEADZONE || abs(b - 1f) > WB_DEADZONE
        return WbResult(r, 1f, b, active)
    }

    /** 白平衡推导结果（自带"是否需要动手"标记）。 */
    data class WbResult(val gainR: Float, val gainG: Float, val gainB: Float, val active: Boolean)

    /** 把用户当前值与轻修增量相加，并收敛到 UI 口径。 */
    fun mergeLevel(userValue: Int, extra: Int): Int =
        (userValue + extra).coerceIn(LEVEL_MIN, LEVEL_MAX)

    /**
     * 美颜档位合并：**取较大者**。
     *
     * 轻修扮演"兜底"角色 —— 用户已经手动调高的档位不能被它降低（那等于替用户改设置）；
     * 大眼/瘦脸不在轻修范围内，原样保留。
     */
    fun mergeBeauty(
        user: BeautyProcessor.BeautySettings,
        plan: Plan
    ): BeautyProcessor.BeautySettings = user.copy(
        smoothLevel = max(user.smoothLevel, plan.beautySmooth),
        whitenLevel = max(user.whitenLevel, plan.beautyWhiten)
    )

    /**
     * 通道增益是否可视为"不动"（容差 [NEUTRAL_EPS]，即 0.4%）。
     *
     * 这是**执行阶段**的判定 —— `ImageAdjuster` 用它决定"这个增益值不值得跑一遍整图色彩矩阵"。
     * 与**推导阶段**的 [WB_DEADZONE]（2%，决定"算不算偏色"）不是一回事，别混用。
     */
    fun isNeutralGain(gain: Float): Boolean = abs(gain - 1f) <= NEUTRAL_EPS

    /** 三个增益是否全为中性。 */
    fun isNeutralGains(gains: FloatArray): Boolean =
        gains.size == 3 && gains.all { isNeutralGain(it) }

    // ===== 内部 =====

    /**
     * 把原始增益收敛到安全区间。
     *
     * ★ 注意这里用的是**推导阶段的死区** [WB_DEADZONE]（2%），而不是执行阶段的
     * [isNeutralGain]（0.4%）：两者用途不同 —— 死区决定"这算不算偏色"，
     * 而 0.4% 只是 `ImageAdjuster` 在应用时用来跳过无意义的整图处理。
     * （单测 `白平衡_微偏在死区内_不动手` 专门守这条：偏 0.8% 必须一个像素都不动。）
     */
    private fun clampGain(raw: Float): Float {
        if (raw.isNaN() || raw.isInfinite()) return 1f
        if (abs(raw - 1f) <= WB_DEADZONE) return 1f
        return raw.coerceIn(WB_GAIN_MIN, WB_GAIN_MAX)
    }

    /** 从直方图取分位值（0..255）。不排序，O(256)。 */
    private fun percentile(histogram: IntArray, fraction: Float, total: Int): Float {
        if (total <= 0) return 0f
        val target = (total * fraction).toInt()
        var acc = 0
        for (v in 0..255) {
            acc += histogram[v]
            if (acc >= target) return v.toFloat()
        }
        return 255f
    }
}
