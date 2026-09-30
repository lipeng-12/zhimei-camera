package com.zhimei.camera.filter

import com.zhimei.camera.filter.FilterProcessor.FilterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LUT 预设集单测（M5-02）。
 *
 * 验证「参数化生成的 LUT」确实产生了预期的色调走向，且生成与采样两侧的坐标映射自洽。
 * 全部用 [LutSampler.sample]（CPU 三线性采样）观察结果，不依赖 GPU。
 */
class LutPresetsTest {

    private val size = LutSampler.LUT_SIZE

    /** 用某个滤镜的 LUT 对颜色做一次采样，返回 RGB（0~1）。 */
    private fun sampleWith(type: FilterType, r: Float, g: Float, b: Float): FloatArray =
        LutSampler.sample(LutPresets.generate(type), size, r, g, b)

    // ===== 规格与数量 =====

    @Test
    fun `展开图尺寸为 512 乘 512`() {
        val lut = LutPresets.generate(FilterType.LEICA_BW)
        assertEquals(LutSampler.IMAGE_SIZE * LutSampler.IMAGE_SIZE, lut.size)
        assertEquals(512, LutSampler.IMAGE_SIZE)
    }

    @Test
    fun `非默认级数时尺寸随之变化`() {
        val lut = LutPresets.generate(FilterType.LEICA_BW, lutSize = 32)
        // 8 瓦片 × 32 = 256
        assertEquals(256 * 256, lut.size)
    }

    @Test
    fun `风格预设数量不少于 8 个（验收点）`() {
        val styled = LutPresets.styledFilters()
        assertTrue("预设数=${styled.size}，应 ≥8", styled.size >= 8)
    }

    // ===== 生成与采样自洽 =====

    @Test
    fun `恒等预设采样任意色应还原原色`() {
        val lut = LutPresets.generate(FilterType.NONE)
        // 恒等 LUT + 线性插值 → 应精确还原（仅 8bit 量化误差）
        val c1 = LutSampler.sample(lut, size, 0.3f, 0.6f, 0.9f)
        assertEquals(0.3f, c1[0], 1e-2f)
        assertEquals(0.6f, c1[1], 1e-2f)
        assertEquals(0.9f, c1[2], 1e-2f)

        val c2 = LutSampler.sample(lut, size, 0f, 0f, 0f)
        assertEquals(0f, c2[0], 1e-2f)
        val c3 = LutSampler.sample(lut, size, 1f, 1f, 1f)
        assertEquals(1f, c3[0], 1e-2f)
    }

    @Test
    fun `NONE 的参数全部为中性`() {
        val s = LutPresets.specFor(FilterType.NONE)
        assertEquals(1f, s.gainR, 1e-6f)
        assertEquals(1f, s.gainG, 1e-6f)
        assertEquals(1f, s.gainB, 1e-6f)
        assertEquals(0f, s.liftR, 1e-6f)
        assertEquals(1f, s.gammaR, 1e-6f)
        assertEquals(1f, s.contrast, 1e-6f)
        assertEquals(1f, s.saturation, 1e-6f)
        assertEquals(0f, s.crossTalk, 1e-6f)
    }

    // ===== 风格方向 =====

    @Test
    fun `暖调预设令中性灰偏红`() {
        // 中性灰输入
        val out = sampleWith(FilterType.ORANGE_FILM, 0.5f, 0.5f, 0.5f)
        assertTrue("暖调应 R>B，实际 R=${out[0]} B=${out[2]}", out[0] > out[2] + 0.03f)
    }

    @Test
    fun `冷白青调令暗部偏蓝`() {
        // 冷白青调：冷调滤镜，暗部抬蓝 → B 应高于 R
        val out = sampleWith(FilterType.COOL_CYAN, 0.15f, 0.15f, 0.15f)
        assertTrue("暗部应 B>R，实际 R=${out[0]} B=${out[2]}", out[2] > out[0] + 0.02f)
    }

    @Test
    fun `黑白预设输出三通道相等`() {
        val out = sampleWith(FilterType.LEICA_BW, 0.8f, 0.3f, 0.5f)
        assertEquals(out[0], out[1], 1e-3f)
        assertEquals(out[1], out[2], 1e-3f)
    }

    @Test
    fun `黑白预设提高对比`() {
        // 亮部更亮、暗部更暗
        val bright = sampleWith(FilterType.LEICA_BW, 0.8f, 0.8f, 0.8f)
        val dark = sampleWith(FilterType.LEICA_BW, 0.2f, 0.2f, 0.2f)
        assertTrue("亮部应 >0.8，实际 ${bright[0]}", bright[0] > 0.8f)
        assertTrue("暗部应 <0.2，实际 ${dark[0]}", dark[0] < 0.2f)
    }

    @Test
    fun `单色柔和提亮中间调`() {
        // 单色柔和：gamma 0.95（<1）→ 中间调提亮（暗光人像讨喜）
        val out = sampleWith(FilterType.MONO_SOFT, 0.5f, 0.5f, 0.5f)
        assertTrue("应提亮，实际 ${out[1]}", out[1] > 0.5f)
    }

    // ===== 风格区分度（验收点：差异肉眼可辨）=====

    @Test
    fun `各风格对同一颜色输出互不相同`() {
        val probe = floatArrayOf(0.6f, 0.45f, 0.35f)
        val outputs = LutPresets.styledFilters().map { type ->
            val o = sampleWith(type, probe[0], probe[1], probe[2])
            // 量化到 1/100 便于去重比较
            "${(o[0] * 100).toInt()},${(o[1] * 100).toInt()},${(o[2] * 100).toInt()}"
        }
        val distinct = outputs.toSet()
        assertEquals("各风格输出应有区分度", outputs.size, distinct.size)
    }

    @Test
    fun `暖调与冷调风格差异可辨`() {
        // 橘调胶片（暖）vs 冷白青调（冷）：暖调的 R-B 应明显大于冷调
        val warm = sampleWith(FilterType.ORANGE_FILM, 0.5f, 0.5f, 0.5f)
        val cool = sampleWith(FilterType.COOL_CYAN, 0.5f, 0.5f, 0.5f)
        assertTrue("暖调应比冷调更暖（R-B 更大）",
            (warm[0] - warm[2]) > (cool[0] - cool[2]))
    }

    // ===== 数值安全 =====

    @Test
    fun `所有风格在所有极端输入下输出均在 0 到 1 之间`() {
        val extremes = listOf(
            Triple(0f, 0f, 0f),
            Triple(1f, 1f, 1f),
            Triple(1f, 0f, 0f),
            Triple(0f, 1f, 0f),
            Triple(0f, 0f, 1f),
            Triple(0.5f, 0.5f, 0.5f)
        )
        for (type in LutPresets.styledFilters()) {
            val lut = LutPresets.generate(type)
            for ((r, g, b) in extremes) {
                val o = LutSampler.sample(lut, size, r, g, b)
                for (ch in o) {
                    assertTrue("${type.displayName} 输出越界: $ch", ch in -1e-4f..1.0001f)
                }
            }
        }
    }

    @Test
    fun `越界输入被安全截断`() {
        val lut = LutPresets.generate(FilterType.ORANGE_FILM)
        val o = LutSampler.sample(lut, size, -0.5f, 1.8f, 0.5f)
        for (ch in o) assertTrue(ch in 0f..1f)
    }

    // ===== 缓存接口 =====

    @Test
    fun `NONE 不提供 LUT`() {
        assertNull(LutPresets.get(FilterType.NONE))
    }

    @Test
    fun `缓存返回同一实例且内容正确`() {
        LutPresets.clearCache()
        val first = LutPresets.get(FilterType.LEICA_BW)
        assertNotNull(first)
        val second = LutPresets.get(FilterType.LEICA_BW)
        assertTrue("应命中缓存（同一实例）", first === second)
        LutPresets.clearCache()
    }
}
