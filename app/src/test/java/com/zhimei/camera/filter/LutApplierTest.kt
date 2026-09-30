package com.zhimei.camera.filter

import com.zhimei.camera.filter.FilterProcessor.FilterType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * LUT 的 CPU 应用单测（M5-04）。
 *
 * 守两类性质：
 * ① **正确性**：恒等 LUT 还原原色、强度 0 不动像素、与 [LutSampler] 的采样结果一致
 *   （CPU 烘焙与 GPU 预览必须走同一套坐标映射，否则"预览浓、成片淡"）；
 * ② **条带等价性**：分段处理与整块处理结果必须逐像素相同 —— 直接守 [LutApplier.applyToBitmap]
 *   的条带切分逻辑（索引/步长类改动靠"读代码觉得对"极易漏 bug）。
 */
class LutApplierTest {

    private val size = LutSampler.LUT_SIZE

    private fun argb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    /** 若干覆盖各亮度段的测试色 */
    private val testColors = intArrayOf(
        argb(0, 0, 0),
        argb(255, 255, 255),
        argb(60, 90, 120),
        argb(200, 30, 90),
        argb(17, 233, 8),
        argb(128, 128, 128)
    )

    // ===== 正确性 =====

    @Test
    fun `恒等LUT_逐像素还原原色`() {
        val identity = LutSampler.identityLut(size)
        val pixels = testColors.copyOf()
        LutApplier.applyInPlace(pixels, identity, size, 1f)
        for (i in testColors.indices) {
            val before = testColors[i]
            val after = pixels[i]
            for (shift in intArrayOf(16, 8, 0)) {
                val a = (before shr shift) and 0xFF
                val b = (after shr shift) and 0xFF
                assertTrue("颜色 #${Integer.toHexString(before)} 通道位移 $shift 偏差过大: $a → $b",
                    abs(a - b) <= 2)
            }
            // alpha 保持不变
            assertEquals(before and (0xFF shl 24), after and (0xFF shl 24))
        }
    }

    @Test
    fun `强度0_像素完全不变`() {
        val lut = LutPresets.generate(FilterType.LEICA_BW)
        val pixels = testColors.copyOf()
        LutApplier.applyInPlace(pixels, lut, size, 0f)
        assertArrayEquals(testColors, pixels)
    }

    @Test
    fun `黑白LUT_输出三通道相等`() {
        val lut = LutPresets.generate(FilterType.LEICA_BW)
        val pixels = testColors.copyOf()
        LutApplier.applyInPlace(pixels, lut, size, 1f)
        for (p in pixels) {
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            assertTrue("黑白结果应三通道相等，实际 $r/$g/$b", abs(r - g) <= 1 && abs(g - b) <= 1)
        }
    }

    @Test
    fun `与LutSampler采样结果一致`() {
        // 抽样若干滤镜，逐个颜色比对 CPU 烘焙与采样器的结果
        val types = listOf(
            FilterType.LEICA_CLASSIC, FilterType.LEICA_CLASSIC, FilterType.LEICA_NATURAL,
            FilterType.LEICA_VIBRANT, FilterType.ORANGE_FILM
        )
        for (type in types) {
            val lut = LutPresets.generate(type)
            val pixels = testColors.copyOf()
            LutApplier.applyInPlace(pixels, lut, size, 1f)
            for (i in testColors.indices) {
                val c = testColors[i]
                val expected = LutSampler.sample(
                    lut, size,
                    ((c shr 16) and 0xFF) / 255f,
                    ((c shr 8) and 0xFF) / 255f,
                    (c and 0xFF) / 255f
                )
                val actual = pixels[i]
                val er = (expected[0] * 255f + 0.5f).toInt()
                val eg = (expected[1] * 255f + 0.5f).toInt()
                val eg2 = (expected[2] * 255f + 0.5f).toInt()
                val ar = (actual shr 16) and 0xFF
                val ag = (actual shr 8) and 0xFF
                val ab = actual and 0xFF
                assertTrue(
                    "${type.displayName} 颜色 #${Integer.toHexString(c)} 不一致: " +
                            "期望($er,$eg,$eg2) 实际($ar,$ag,$ab)",
                    abs(er - ar) <= 2 && abs(eg - ag) <= 2 && abs(eg2 - ab) <= 2
                )
            }
        }
    }

    @Test
    fun `半强度_结果位于原色与全强度之间`() {
        val lut = LutPresets.generate(FilterType.LEICA_BW)
        val full = testColors.copyOf()
        val half = testColors.copyOf()
        LutApplier.applyInPlace(full, lut, size, 1f)
        LutApplier.applyInPlace(half, lut, size, 0.5f)
        for (i in testColors.indices) {
            val orig = (testColors[i] shr 16) and 0xFF
            val f = (full[i] shr 16) and 0xFF
            val h = (half[i] shr 16) and 0xFF
            // 半强度应落在两端之间（容许 1 的舍入）
            val lo = minOf(orig, f) - 1
            val hi = maxOf(orig, f) + 1
            assertTrue("半强度 $h 应落在 [$lo, $hi]（原色 $orig，全强度 $f）", h in lo..hi)
        }
    }

    // ===== 条带等价性（关键）=====

    @Test
    fun `分段处理与整块处理结果完全一致`() {
        val lut = LutPresets.generate(FilterType.LEICA_CLASSIC)
        // 造一段够长、且长度不被条带整除的数据，覆盖"最后一段不满"的情况
        val colors = IntArray(1000) { argb(it % 256, (it * 7) % 256, (it * 13) % 256) }

        val whole = colors.copyOf()
        LutApplier.applyInPlace(whole, lut, size, 1f)

        val banded = IntArray(colors.size)
        var pos = 0
        val bandSize = 7   // 刻意用不整除的条带长度
        while (pos < colors.size) {
            val n = minOf(bandSize, colors.size - pos)
            val buffer = colors.copyOfRange(pos, pos + n)
            LutApplier.applyInPlace(buffer, lut, size, 1f)   // count 默认取缓冲长度
            buffer.copyInto(banded, pos)
            pos += n
        }

        assertArrayEquals(whole, banded)
    }

    @Test
    fun `count参数_只处理前N个`() {
        val lut = LutPresets.generate(FilterType.LEICA_BW)
        val pixels = testColors.copyOf()
        // 只处理前 3 个。注意 testColors[2] 是彩色 (60,90,120)，
        // 黑白化后必然与原色不同 —— 故它是"是否被处理"的可靠判据
        //（前两个是纯黑/纯白，黑白滤镜下本来就不变色，拿它们断言会误判）
        LutApplier.applyInPlace(pixels, lut, size, 1f, count = 3)
        assertTrue("第 3 个彩色像素应被处理", pixels[2] != testColors[2])
        for (i in 3 until pixels.size) {
            assertEquals("第 $i 个不应被改动", testColors[i], pixels[i])
        }
    }

    @Test
    fun `count为0_不做任何事`() {
        val lut = LutPresets.generate(FilterType.LEICA_BW)
        val pixels = testColors.copyOf()
        LutApplier.applyInPlace(pixels, lut, size, 1f, count = 0)
        assertArrayEquals(testColors, pixels)
    }

    // ===== 数值安全 =====

    @Test
    fun `非法LUT参数_安全跳过不崩溃`() {
        val pixels = testColors.copyOf()
        // 级数太小
        LutApplier.applyInPlace(pixels, IntArray(4), 1, 1f)
        assertArrayEquals(testColors, pixels)
        // 像素数不足
        LutApplier.applyInPlace(pixels, IntArray(16), size, 1f)
        assertArrayEquals(testColors, pixels)
    }

    @Test
    fun `所有滤镜_全图范围内不产生越界值`() {
        // ARGB 打包时若越界会互相污染通道，这里用"极值色 + 各滤镜"踩一遍
        val extremes = intArrayOf(
            argb(255, 255, 255), argb(0, 0, 0),
            argb(255, 0, 0), argb(0, 255, 0), argb(0, 0, 255),
            argb(1, 254, 128)
        )
        for (type in LutPresets.styledFilters()) {
            val lut = LutPresets.generate(type)
            val pixels = extremes.copyOf()
            LutApplier.applyInPlace(pixels, lut, size, 1f)
            for (p in pixels) {
                // alpha 恒为 FF，且各通道在 0~255 内（int 打包天然保证，这里主要防"写错位移"）
                assertEquals(0xFF, (p ushr 24) and 0xFF)
            }
        }
    }

    @Test
    fun `强度越界_自动截断`() {
        val lut = LutPresets.generate(FilterType.LEICA_BW)
        val over = testColors.copyOf()
        val normal = testColors.copyOf()
        LutApplier.applyInPlace(over, lut, size, 5f)
        LutApplier.applyInPlace(normal, lut, size, 1f)
        assertArrayEquals(normal, over)

        val under = testColors.copyOf()
        LutApplier.applyInPlace(under, lut, size, -3f)
        assertArrayEquals(testColors, under)
    }
}
