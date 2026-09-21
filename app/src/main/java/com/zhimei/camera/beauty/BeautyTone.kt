package com.zhimei.camera.beauty

import kotlin.math.pow

/**
 * 美颜的**强度映射与色调曲线**（M6-04）—— 纯函数，可直接单测。
 *
 * ## 为什么单独抽出来
 * "档位 → 半径/混合系数/提亮曲线"这类映射，是**最容易"看着对、实际偏"**的地方：
 * 数值差一点点，观感就从"自然"跳到"假"。放在 `BeautyProcessor`（依赖 Android、进不了单测）
 * 里就只能靠真机反复试；抽出来之后，每条性质都能用断言钉死。
 *
 * ## 美白为什么不直接加白
 * 旧实现是在整张图上铺一层半透明白（`drawColor(白)` 再叠加）。
 * 它的后果就是验收标准里点名的"**假白**"：
 * - 所有像素被同等抬高 → 亮部撞到 255 被截断，高光变成一片无层次的死白；
 * - 暗部也被抬 → 黑色浮成灰，整张图发闷、像蒙了雾。
 *
 * 现在改用**幂律提亮曲线**（gamma）：`out = 255 · (in/255)^(1/γ)`，`γ > 1` 时提亮。
 * 这条曲线天然满足三个"自然"的性质：
 * | 性质 | 含义 |
 * |---|---|
 * | `lut[0] == 0` | 纯黑仍然纯黑，不把暗部抬成灰雾 |
 * | `lut[255] == 255` | 纯白仍然纯白，**不会把高光推爆**（这就是"拒绝假白"） |
 * | 亮部提亮量随亮度递减 | 亮部少提、中间调多提，保住高光层次 |
 *
 * ★ 曲线是逐像素的 `pow`，但输入亮度已被量化到 0~255，
 * 所以**预计算成 256 项查表**即可（每张图只算 256 次 `pow`，不是 1200 万次）。
 */
object BeautyTone {

    /** 磨皮档位对应的模糊半径与基础混合系数。 */
    data class Smoothing(val radius: Int, val blend: Float)

    /** 提亮曲线强度上限：γ = 1 → 1.35（档位 2 时） */
    private const val MAX_GAMMA_SHIFT = 0.35f

    /** 保色比例下限（档位 2 时保留 84% 的色度，轻微去红让肤色更均匀） */
    private const val MAX_CHROMA_REDUCTION = 0.16f

    /**
     * 磨皮档位 → (半径, 混合系数)。
     *
     * 保留原有数值（1 档 r=2/0.3，2 档 r=4/0.6）——它们只决定"**在皮肤上**有多强"，
     * 是否落到皮肤上由 [BeautyMask] 判定。这样改动不会让老用户觉得"档位变轻了"。
     */
    fun smoothing(level: Int): Smoothing = when (level) {
        1 -> Smoothing(radius = 2, blend = 0.30f)
        2 -> Smoothing(radius = 4, blend = 0.60f)
        else -> Smoothing(radius = 0, blend = 0f)
    }

    /** 美白档位 → 强度 0~1。 */
    fun whitenStrength(level: Int): Float = when (level) {
        1 -> 0.5f
        2 -> 1f
        else -> 0f
    }

    /** 强度 → 提亮曲线的 γ（>1 提亮；≤0 强度返回 1 表示不提亮）。 */
    fun whitenGamma(strength: Float): Float {
        val s = strength.coerceIn(0f, 1f)
        return 1f + MAX_GAMMA_SHIFT * s
    }

    /** 强度 → 保色比例（提亮的同时把色度往灰度收一点，肤色更均匀）。 */
    fun chromaKeep(strength: Float): Float {
        val s = strength.coerceIn(0f, 1f)
        return 1f - MAX_CHROMA_REDUCTION * s
    }

    /**
     * 预计算 256 项亮度映射：`lut[in] = out`。
     *
     * γ ≤ 1 时返回恒等表（避免"强度为 0 却仍有微小变化"）。
     */
    fun whitenLut(gamma: Float): IntArray {
        val lut = IntArray(256)
        if (gamma <= 1f) {
            for (v in 0 until 256) lut[v] = v
            return lut
        }
        val invGamma = 1f / gamma
        for (v in 0 until 256) {
            val t = (v / 255f).coerceIn(0f, 1f).pow(invGamma)
            lut[v] = clamp255(t * 255f)
        }
        return lut
    }

    /**
     * 就地把一个像素提亮（纯函数，返回新的 ARGB）。
     *
     * 做法：**只替换亮度、保留色差**。
     * `out = 新亮度 + (原通道 − 原亮度) × 保色比例`
     * 于是"提亮"与"改色相"被分开控制 —— 直接给每个通道加同一个数会同时改变饱和观感，
     * 肤色容易发灰或发红。
     *
     * @param lut 由 [whitenLut] 预计算的映射表（长度须为 256）
     * @param chromaKeep 由 [chromaKeep] 得到
     */
    fun whitenPixel(argb: Int, lut: IntArray, chromaKeep: Float): Int {
        val alpha = (argb ushr 24) and 0xFF
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF

        val luma = BeautyMask.luma(r, g, b)
        val target = lut[luma.toInt().coerceIn(0, 255)].toFloat()

        val keep = chromaKeep.coerceIn(0f, 1f)
        val nr = clamp255(target + (r - luma) * keep)
        val ng = clamp255(target + (g - luma) * keep)
        val nb = clamp255(target + (b - luma) * keep)
        return (alpha shl 24) or (nr shl 16) or (ng shl 8) or nb
    }

    /** 夹到 0~255（四舍五入）。越界值直接截断，避免 `toInt()` 的负向截断错位。 */
    fun clamp255(v: Float): Int = when {
        v <= 0f -> 0
        v >= 255f -> 255
        else -> (v + 0.5f).toInt()
    }
}
