package com.zhimei.camera.filter

import com.zhimei.camera.filter.FilterProcessor.FilterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M5-01 滤镜色彩矩阵的单元测试。
 *
 * 矩阵是 CPU（拍照）与 GPU（预览）**共用**的唯一数据源，必须锁住：
 * 一旦改动导致两路不一致，就会出现"预览是暖调、成片是冷调"。
 */
class FilterMatricesTest {

    @Test
    fun `NONE_是单位阵`() {
        val m = FilterMatrices.matrixFor(FilterType.NONE)
        assertEquals(20, m.size)
        // 对角线为 1
        assertEquals(1f, m[0], 1e-6f)
        assertEquals(1f, m[6], 1e-6f)
        assertEquals(1f, m[12], 1e-6f)
        assertEquals(1f, m[18], 1e-6f)
        // 非对角为 0（抽查）
        assertEquals(0f, m[1], 1e-6f)
        assertEquals(0f, m[4], 1e-6f)
        assertEquals(0f, m[5], 1e-6f)
    }

    @Test
    fun `全部滤镜矩阵长度均为20`() {
        for (type in FilterType.entries) {
            assertEquals("滤镜 ${type.displayName} 的矩阵长度应为 20", 20, FilterMatrices.matrixFor(type).size)
        }
    }

    @Test
    fun `黑白_三行相同且符合标准亮度权重`() {
        // 徕卡黑白双摄：灰阶滤镜 —— 三行系数相同（R/G/B 输出一致）
        val m = FilterMatrices.matrixFor(FilterType.LEICA_BW)
        assertEquals(m[0], m[5], 1e-6f)
        assertEquals(m[0], m[10], 1e-6f)
        assertEquals(m[1], m[6], 1e-6f)
        assertEquals(m[1], m[11], 1e-6f)
        assertEquals(m[4], m[9], 1e-6f)
        assertEquals(m[4], m[14], 1e-6f)
        // 系数比例应等于标准亮度权重 0.299 : 0.587 : 0.114
        // （本滤镜在此基础上叠加了对比度系数，故绝对值不等于 0.3/0.59/0.11，只校验比例）
        val sum = m[0] + m[1] + m[2]
        assertEquals("R 权重", 0.299f, m[0] / sum, 1e-3f)
        assertEquals("G 权重", 0.587f, m[1] / sum, 1e-3f)
        assertEquals("B 权重", 0.114f, m[2] / sum, 1e-3f)
    }

    @Test
    fun `glColorMatrix_长度9`() {
        for (type in FilterType.entries) {
            assertEquals(9, FilterMatrices.glColorMatrixFor(type).size)
        }
    }

    @Test
    fun `glColorOffset_长度3`() {
        for (type in FilterType.entries) {
            assertEquals(3, FilterMatrices.glColorOffsetFor(type).size)
        }
    }

    @Test
    fun `glColorMatrix_取4x5矩阵的前3列`() {
        val type = FilterType.LEICA_CLASSIC
        val m = FilterMatrices.matrixFor(type)
        val gl = FilterMatrices.glColorMatrixFor(type)
        // 第 0 行：m[0], m[1], m[2]
        assertEquals(m[0], gl[0], 1e-6f)
        assertEquals(m[1], gl[1], 1e-6f)
        assertEquals(m[2], gl[2], 1e-6f)
        // 第 1 行：m[5], m[6], m[7]
        assertEquals(m[5], gl[3], 1e-6f)
        assertEquals(m[6], gl[4], 1e-6f)
        assertEquals(m[7], gl[5], 1e-6f)
        // 第 2 行：m[10], m[11], m[12]
        assertEquals(m[10], gl[6], 1e-6f)
        assertEquals(m[11], gl[7], 1e-6f)
        assertEquals(m[12], gl[8], 1e-6f)
    }

    @Test
    fun `glColorOffset_为第5列除以255`() {
        val type = FilterType.LEICA_CLASSIC
        val m = FilterMatrices.matrixFor(type)
        val off = FilterMatrices.glColorOffsetFor(type)
        // 第 5 列：m[4], m[9], m[14] → 除以 255（0~255 → 0~1）
        assertEquals(m[4] / 255f, off[0], 1e-6f)
        assertEquals(m[9] / 255f, off[1], 1e-6f)
        assertEquals(m[14] / 255f, off[2], 1e-6f)
    }

    @Test
    fun `NONE_glColorMatrix为单位`() {
        val gl = FilterMatrices.glColorMatrixFor(FilterType.NONE)
        assertEquals(1f, gl[0], 1e-6f)
        assertEquals(1f, gl[4], 1e-6f)
        assertEquals(1f, gl[8], 1e-6f)
        assertEquals(0f, gl[1], 1e-6f)
    }

    @Test
    fun `NONE_glColorOffset为0`() {
        val off = FilterMatrices.glColorOffsetFor(FilterType.NONE)
        assertTrue(off.all { it == 0f })
    }

    @Test
    fun `暖阳_红通道增益大于蓝通道`() {
        // 「暖阳」应整体偏暖：R 增益 > B 增益
        val m = FilterMatrices.matrixFor(FilterType.ORANGE_FILM)
        assertTrue("暖阳应偏暖（R 增益 ${m[0]} > B 增益 ${m[10]}）", m[0] > m[10])
    }

    // ===== 强度（M5-03 调色盘滑杆）=====

    @Test
    fun `强度0_4x5矩阵等于单位阵`() {
        // 强度 0 必须严格还原原图（否则 UI 上拖到 0 还残留色调）
        val scaled = FilterMatrices.matrixFor(FilterType.ORANGE_FILM, 0f)
        val identity = FilterMatrices.matrixFor(FilterType.NONE)
        assertEquals(20, scaled.size)
        for (i in scaled.indices) {
            assertEquals("下标 $i", identity[i], scaled[i], 1e-6f)
        }
    }

    @Test
    fun `强度1_4x5矩阵与原矩阵一致`() {
        val scaled = FilterMatrices.matrixFor(FilterType.LEICA_CLASSIC, 1f)
        val base = FilterMatrices.matrixFor(FilterType.LEICA_CLASSIC)
        for (i in scaled.indices) {
            assertEquals("下标 $i", base[i], scaled[i], 1e-6f)
        }
    }

    @Test
    fun `强度0点5_为原矩阵与单位阵的中点`() {
        val base = FilterMatrices.matrixFor(FilterType.LEICA_CLASSIC)
        val identity = FilterMatrices.matrixFor(FilterType.NONE)
        val half = FilterMatrices.matrixFor(FilterType.LEICA_CLASSIC, 0.5f)
        for (i in half.indices) {
            val expected = identity[i] * 0.5f + base[i] * 0.5f
            assertEquals("下标 $i", expected, half[i], 1e-5f)
        }
    }

    @Test
    fun `强度0点5_偏移项减半`() {
        // FANHUA 第 0 行第 5 列是 +15 的偏移 → 半强度应为 7.5
        val base = FilterMatrices.matrixFor(FilterType.LEICA_CLASSIC)
        val half = FilterMatrices.matrixFor(FilterType.LEICA_CLASSIC, 0.5f)
        assertEquals(base[4] / 2f, half[4], 1e-4f)
    }

    @Test
    fun `强度越界_自动截断`() {
        val base = FilterMatrices.matrixFor(FilterType.LEICA_CLASSIC)
        val identity = FilterMatrices.matrixFor(FilterType.NONE)
        // >1 按 1 处理
        val over = FilterMatrices.matrixFor(FilterType.LEICA_CLASSIC, 3f)
        for (i in over.indices) assertEquals("上界 $i", base[i], over[i], 1e-6f)
        // <0 按 0 处理
        val under = FilterMatrices.matrixFor(FilterType.LEICA_CLASSIC, -1f)
        for (i in under.indices) assertEquals("下界 $i", identity[i], under[i], 1e-6f)
    }

    @Test
    fun `gl强度0_为单位3x3`() {
        val scaled = FilterMatrices.scaleGlMatrix(FilterMatrices.glColorMatrixFor(FilterType.LEICA_CLASSIC), 0f)
        assertEquals(9, scaled.size)
        assertEquals(1f, scaled[0], 1e-6f)
        assertEquals(1f, scaled[4], 1e-6f)
        assertEquals(1f, scaled[8], 1e-6f)
        assertEquals(0f, scaled[1], 1e-6f)
        assertEquals(0f, scaled[3], 1e-6f)
    }

    @Test
    fun `gl强度1_与原GL矩阵一致`() {
        val base = FilterMatrices.glColorMatrixFor(FilterType.LEICA_VIVID)
        val scaled = FilterMatrices.scaleGlMatrix(base, 1f)
        for (i in base.indices) assertEquals("下标 $i", base[i], scaled[i], 1e-6f)
    }

    @Test
    fun `gl强度0点5_插值正确`() {
        val base = FilterMatrices.glColorMatrixFor(FilterType.ORANGE_FILM)
        val half = FilterMatrices.scaleGlMatrix(base, 0.5f)
        // 恒等 3×3 的对角为 1
        val glIdentity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        for (i in base.indices) {
            assertEquals("下标 $i", glIdentity[i] * 0.5f + base[i] * 0.5f, half[i], 1e-5f)
        }
    }

    @Test
    fun `gl偏移_按强度线性缩放`() {
        val base = FilterMatrices.glColorOffsetFor(FilterType.LEICA_CLASSIC)
        val zero = FilterMatrices.scaleGlOffset(base, 0f)
        assertTrue(zero.all { it == 0f })
        val half = FilterMatrices.scaleGlOffset(base, 0.5f)
        for (i in base.indices) assertEquals(base[i] / 2f, half[i], 1e-6f)
    }
}
