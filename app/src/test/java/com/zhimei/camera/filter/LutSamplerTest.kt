package com.zhimei.camera.filter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M5-01 第 2 步 LUT 采样的单元测试。
 *
 * **核心断言：恒等 LUT 采样任意颜色应还原原色。**
 * 这条同时锁住「LUT 图生成」与「采样坐标映射」两侧是否自洽——
 * 若行列顺序、瓦片定位、归一化边界任一处写错，恒等 LUT 就还原不出原色，测试立刻失败。
 * 这样即使 GPU 结果无法在编译期验证，公式逻辑也已在此锁住。
 */
class LutSamplerTest {

    /** 量化误差容差（像素为 8 位，1/255≈0.004） */
    private val tol = 2f / 255f

    @Test
    fun `恒等LUT_尺寸为512乘512`() {
        val lut = LutSampler.identityLut(LutSampler.LUT_SIZE)
        assertEquals(LutSampler.IMAGE_SIZE * LutSampler.IMAGE_SIZE, lut.size)
    }

    @Test
    fun `imageSizeFor_级数64为512`() {
        assertEquals(512, LutSampler.imageSizeFor(64))
    }

    @Test
    fun `imageSizeFor_级数8为64`() {
        assertEquals(64, LutSampler.imageSizeFor(8))
    }

    @Test
    fun `恒等LUT_采样纯黑_还原黑`() {
        val lut = LutSampler.identityLut(64)
        val out = LutSampler.sample(lut, 64, 0f, 0f, 0f)
        assertEquals(0f, out[0], tol)
        assertEquals(0f, out[1], tol)
        assertEquals(0f, out[2], tol)
    }

    @Test
    fun `恒等LUT_采样纯白_还原白`() {
        val lut = LutSampler.identityLut(64)
        val out = LutSampler.sample(lut, 64, 1f, 1f, 1f)
        assertEquals(1f, out[0], tol)
        assertEquals(1f, out[1], tol)
        assertEquals(1f, out[2], tol)
    }

    @Test
    fun `恒等LUT_采样中灰_还原中灰`() {
        val lut = LutSampler.identityLut(64)
        val out = LutSampler.sample(lut, 64, 0.5f, 0.5f, 0.5f)
        assertEquals(0.5f, out[0], tol)
        assertEquals(0.5f, out[1], tol)
        assertEquals(0.5f, out[2], tol)
    }

    @Test
    fun `恒等LUT_采样任意色_还原原色`() {
        val lut = LutSampler.identityLut(64)
        val out = LutSampler.sample(lut, 64, 0.3f, 0.6f, 0.9f)
        assertEquals(0.3f, out[0], tol)
        assertEquals(0.6f, out[1], tol)
        assertEquals(0.9f, out[2], tol)
    }

    @Test
    fun `恒等LUT_多组颜色_全部还原`() {
        val lut = LutSampler.identityLut(64)
        val cases = listOf(
            Triple(0.1f, 0.2f, 0.3f),
            Triple(0.75f, 0.25f, 0.5f),
            Triple(0.99f, 0.01f, 0.5f),
            Triple(0.42f, 0.42f, 0.42f),
            Triple(0.05f, 0.95f, 0.5f)
        )
        for ((r, g, b) in cases) {
            val out = LutSampler.sample(lut, 64, r, g, b)
            assertEquals("R 还原失败 (${r},${g},${b})", r, out[0], tol)
            assertEquals("G 还原失败 (${r},${g},${b})", g, out[1], tol)
            assertEquals("B 还原失败 (${r},${g},${b})", b, out[2], tol)
        }
    }

    @Test
    fun `恒等LUT_小尺寸8级_也能还原`() {
        val lut = LutSampler.identityLut(8)
        assertEquals(64 * 64, lut.size)
        val out = LutSampler.sample(lut, 8, 0.4f, 0.7f, 0.2f)
        // 8 级量化较粗，容差放宽
        assertEquals(0.4f, out[0], 4f / 255f)
        assertEquals(0.7f, out[1], 4f / 255f)
        assertEquals(0.2f, out[2], 4f / 255f)
    }

    @Test
    fun `采样_超出范围的颜色被裁剪`() {
        val lut = LutSampler.identityLut(64)
        // 传 -0.5 / 1.5 应被 clamp 到 0 / 1，不应崩溃或返回异常值
        val out = LutSampler.sample(lut, 64, -0.5f, 1.5f, 0.5f)
        assertTrue("越界输入应被裁剪到 [0,1]，实际 ${out.toList()}", out.all { it in 0f..1f })
        assertEquals(0f, out[0], tol)
        assertEquals(1f, out[1], tol)
    }

    @Test
    fun `恒等LUT_图上某点像素值符合预期`() {
        // 第 0 号瓦片（蓝=0）内、(x=32,y=32) 处应为 (32/63, 32/63, 0)
        val lutSize = 64
        val imageSize = LutSampler.imageSizeFor(lutSize)
        val lut = LutSampler.identityLut(lutSize)
        val px = 32
        val py = 32
        val p = lut[py * imageSize + px]
        val r = ((p shr 16) and 0xFF) / 255f
        val g = ((p shr 8) and 0xFF) / 255f
        val b = (p and 0xFF) / 255f
        assertEquals(32f / 63f, r, tol)
        assertEquals(32f / 63f, g, tol)
        assertEquals(0f, b, tol)
    }
}
