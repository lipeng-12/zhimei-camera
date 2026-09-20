package com.zhimei.camera.filter

import android.util.Log
import com.zhimei.camera.filter.FilterProcessor.FilterType
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.pow

/**
 * 内置 LUT 预设集（M5-02）。
 *
 * ## 为什么是「程序化生成」而不是「下载现成 LUT」
 * LUT 文件受版权保护，商用必须用**自制**或**明确可商用**的素材。这里改用**参数化生成**：
 * 每个风格由一组色调参数（曲线 / 通道增益 / 阴影抬升 / 对比度 / 饱和度）描述，
 * 运行时算出真正的 LUT 贴图。好处：
 * - **零版权风险**（公式是自己写的，不复制任何第三方 LUT 数据）
 * - **零 assets 体积**（不往包里塞几百 KB 图片）
 * - **可单测**（生成是纯函数，能逐点验证）
 *
 * ## 生成出来的仍然是「真 LUT」
 * 最终产物是一张 512×512 的 LUT 展开图（见 [LutSampler] 的说明），GPU 用 LUT 采样着色器
 * 读取它。参数只是"生成手段"，运行期与下载来的 LUT 完全等价。
 *
 * ## 与色彩矩阵的关系
 * 色彩矩阵只能做线性变换；LUT 能做出「暗部偏青、高光偏暖、中间调压低」这类非线性色调。
 * 两者**叠加**：矩阵负责基础调节，LUT 负责风格。因此本类的参数刻意保持**温和**
 * （增益 0.90~1.12、对比度 0.90~1.15），避免叠加后过曝或过饱和。
 *
 * ## 日志级别
 * - `i`：首次生成某风格（一次性，含耗时）
 */
object LutPresets {

    private const val TAG = "LutPresets"

    /**
     * 色调参数。全部为「作用后仍应接近 1.0 / 0.0」的温和取值。
     *
     * @param series 系列与出处说明（用于文档与日志）
     * @param gainR/gainG/gainB 通道增益（决定整体色偏：暖调 R>B、冷调 B>R）
     * @param liftR/liftG/liftB 阴影抬升（`lift·(1-c)`，只作用在暗部 → 暗部染色）
     * @param gammaR/gammaG/gammaB 每通道 gamma（<1 提亮、>1 压暗，构成曲线）
     * @param contrast 对比度（绕 0.5 缩放）
     * @param saturation 饱和度（1=不变，0=灰度）
     * @param crossTalk 通道串扰（模拟胶片染料渗透，0=无）
     */
    data class LutSpec(
        val series: String,
        val gainR: Float = 1f,
        val gainG: Float = 1f,
        val gainB: Float = 1f,
        val liftR: Float = 0f,
        val liftG: Float = 0f,
        val liftB: Float = 0f,
        val gammaR: Float = 1f,
        val gammaG: Float = 1f,
        val gammaB: Float = 1f,
        val contrast: Float = 1f,
        val saturation: Float = 1f,
        val crossTalk: Float = 0f
    )

    /** 滤镜 → 色调参数。NONE 为恒等（不做任何改变）。 */
    fun specFor(type: FilterType): LutSpec = when (type) {
        FilterType.NONE -> LutSpec("原图（恒等）")

        // ===== 胶片系 =====
        // 柯达：暖黄浓郁，暗部微青（胶片染料特性）
        FilterType.SHIGUANG -> LutSpec(
            "胶片系·柯达", gainR = 1.08f, gainG = 1.02f, gainB = 0.93f,
            liftB = 0.03f, contrast = 1.08f, saturation = 1.12f, crossTalk = 0.05f
        )
        // 爱克发：偏红的复古暖调
        FilterType.JIAOPIAN -> LutSpec(
            "胶片系·爱克发", gainR = 1.10f, gainG = 0.99f, gainB = 0.90f,
            liftR = 0.03f, gammaG = 0.97f, contrast = 1.05f, saturation = 1.05f
        )
        // 富士：青绿通透，暗部带绿
        FilterType.QINGXIN -> LutSpec(
            "胶片系·富士", gainR = 0.96f, gainG = 1.05f, gainB = 1.02f,
            liftG = 0.02f, gammaG = 0.94f, contrast = 1.06f, saturation = 1.08f
        )

        // ===== 电影系 =====
        // 奶油：低对比、整体抬黑、暖而柔
        FilterType.FANHUA -> LutSpec(
            "电影系·奶油", gainR = 1.05f, gainG = 1.00f, gainB = 0.97f,
            liftR = 0.05f, liftG = 0.04f, liftB = 0.04f,
            gammaG = 0.98f, contrast = 0.90f, saturation = 0.92f
        )
        // 青蓝：阴影压青蓝、高光回橙（经典电影青橙）
        FilterType.GANGFENG -> LutSpec(
            "电影系·青蓝", gainR = 1.06f, gainG = 1.00f, gainB = 1.02f,
            liftB = 0.07f, liftG = 0.03f, contrast = 1.04f, saturation = 0.98f
        )
        // 日系：整体提亮、低饱和、微微偏青
        FilterType.RIXI -> LutSpec(
            "电影系·日系", gainR = 0.99f, gainG = 1.00f, gainB = 1.04f,
            gammaR = 0.90f, gammaG = 0.90f, gammaB = 0.90f,
            contrast = 0.95f, saturation = 0.85f
        )

        // ===== 其他 =====
        // 黑白：去色 + 提对比
        FilterType.HEIBAI -> LutSpec(
            "经典黑白", contrast = 1.15f, saturation = 0f
        )
        // 暖阳：暖调 + 略提亮
        FilterType.NUANYANG -> LutSpec(
            "暖阳", gainR = 1.08f, gainG = 1.03f, gainB = 0.92f,
            gammaR = 0.97f, gammaG = 0.97f, gammaB = 0.97f,
            saturation = 1.05f
        )
        // 森系：绿色调、通透
        FilterType.SENXI -> LutSpec(
            "森系", gainR = 0.98f, gainG = 1.06f, gainB = 0.96f,
            liftG = 0.02f, contrast = 1.03f, saturation = 1.02f
        )
    }

    /** 有独立风格的滤镜列表（不含 NONE），即 M5-02 交付的预设集。 */
    fun styledFilters(): List<FilterType> = FilterType.entries.filter { it != FilterType.NONE }

    // ===== 缓存 =====

    private val cache = ConcurrentHashMap<FilterType, IntArray>()

    /**
     * 取某滤镜的 LUT（带缓存）。首次调用会生成（约几十毫秒），建议在后台线程预热。
     *
     * @return LUT 像素数组；NONE 返回 null（表示不需要 LUT）
     */
    fun get(type: FilterType): IntArray? {
        if (type == FilterType.NONE) return null
        cache[type]?.let { return it }
        // 本类是纯工具类（会跑在 JVM 单测里），故用 System.nanoTime() 而非 SystemClock
        val startedAt = System.nanoTime()
        val lut = generate(type)
        cache[type] = lut
        Log.i(TAG, "生成 LUT: ${type.displayName}（${specFor(type).series}）, " +
                "尺寸=${LutSampler.IMAGE_SIZE}×${LutSampler.IMAGE_SIZE}, " +
                "耗时=${(System.nanoTime() - startedAt) / 1_000_000}ms")
        return lut
    }

    /** 预热全部预设（App 启动后在后台调用，避免首次切滤镜时卡顿）。 */
    fun warmUp() {
        val startedAt = System.nanoTime()
        FilterType.entries.forEach { if (it != FilterType.NONE) get(it) }
        Log.i(TAG, "LUT 预热完成：共 ${cache.size} 个，总耗时=" +
                "${(System.nanoTime() - startedAt) / 1_000_000}ms")
    }

    /** 清空缓存（测试用；运行时无需调用）。 */
    fun clearCache() = cache.clear()

    // ===== 生成（纯函数，供单元测试直接调用）=====

    /**
     * 生成某滤镜的 LUT 展开图（纯函数，**不写缓存**）。
     *
     * @param lutSize 每通道级数（默认 64）
     * @return ARGB 像素数组，长度 = `(8×lutSize)²`，行主序
     */
    fun generate(type: FilterType, lutSize: Int = LutSampler.LUT_SIZE): IntArray {
        val spec = specFor(type)
        val imageSize = LutSampler.imageSizeFor(lutSize)
        val last = (lutSize - 1).toFloat()

        // 性能优化：每通道的「曲线 + 增益 + 阴影抬升」只与单通道有关且输入已量化，
        // 预先算好 lutSize 项查表，把 26 万次 pow 降到 3×lutSize 次。
        val chanR = FloatArray(lutSize) { channelCurve(it / last, spec.gammaR, spec.gainR, spec.liftR) }
        val chanG = FloatArray(lutSize) { channelCurve(it / last, spec.gammaG, spec.gainG, spec.liftG) }
        val chanB = FloatArray(lutSize) { channelCurve(it / last, spec.gammaB, spec.gainB, spec.liftB) }

        val pixels = IntArray(imageSize * imageSize)
        for (tileY in 0 until LutSampler.TILE_COUNT) {
            for (tileX in 0 until LutSampler.TILE_COUNT) {
                val blueIndex = tileY * LutSampler.TILE_COUNT + tileX
                val b0 = chanB[blueIndex.coerceIn(0, lutSize - 1)]
                for (y in 0 until lutSize) {
                    val g0 = chanG[y]
                    val rowBase = (tileY * lutSize + y) * imageSize + tileX * lutSize
                    for (x in 0 until lutSize) {
                        val rgb = postProcess(chanR[x], g0, b0, spec)
                        pixels[rowBase + x] = pack(rgb[0], rgb[1], rgb[2])
                    }
                }
            }
        }
        return pixels
    }

    /** 单通道曲线：gamma 曲线 → 增益 → 阴影抬升（抬升量随亮度线性衰减，故只作用于暗部）。 */
    private fun channelCurve(v: Float, gamma: Float, gain: Float, lift: Float): Float {
        var c = v.coerceIn(0f, 1f)
        if (gamma != 1f) c = c.pow(gamma)
        c = c * gain + lift * (1f - c)
        return c
    }

    /** 跨通道处理：串扰 → 对比度 → 饱和度 → 截断。 */
    private fun postProcess(r0: Float, g0: Float, b0: Float, spec: LutSpec): FloatArray {
        var r = r0
        var g = g0
        var b = b0

        if (spec.crossTalk > 0f) {
            val avg = (r + g + b) / 3f
            r += (avg - r) * spec.crossTalk
            g += (avg - g) * spec.crossTalk
            b += (avg - b) * spec.crossTalk
        }

        if (spec.contrast != 1f) {
            r = (r - 0.5f) * spec.contrast + 0.5f
            g = (g - 0.5f) * spec.contrast + 0.5f
            b = (b - 0.5f) * spec.contrast + 0.5f
        }

        if (spec.saturation != 1f) {
            val lum = 0.299f * r + 0.587f * g + 0.114f * b
            r = lum + (r - lum) * spec.saturation
            g = lum + (g - lum) * spec.saturation
            b = lum + (b - lum) * spec.saturation
        }

        return floatArrayOf(clamp01(r), clamp01(g), clamp01(b))
    }

    private fun clamp01(v: Float): Float = if (v < 0f) 0f else if (v > 1f) 1f else v

    private fun pack(r: Float, g: Float, b: Float): Int {
        val ri = (r * 255f + 0.5f).toInt().coerceIn(0, 255)
        val gi = (g * 255f + 0.5f).toInt().coerceIn(0, 255)
        val bi = (b * 255f + 0.5f).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
    }
}
