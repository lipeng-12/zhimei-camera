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
    fun `黑白_使用标准灰度系数`() {
        val m = FilterMatrices.matrixFor(FilterType.HEIBAI)
        // 标准灰度：0.3R + 0.59G + 0.11B
        assertEquals(0.3f, m[0], 1e-6f)
        assertEquals(0.59f, m[1], 1e-6f)
        assertEquals(0.11f, m[2], 1e-6f)
        // 三行相同（R/G/B 输出一致 → 灰度）：比较各行第 1、2 列
        assertEquals(m[0], m[5], 1e-6f)
        assertEquals(m[0], m[10], 1e-6f)
        assertEquals(m[1], m[6], 1e-6f)
        assertEquals(m[1], m[11], 1e-6f)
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
        val type = FilterType.FANHUA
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
        val type = FilterType.FANHUA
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
        val m = FilterMatrices.matrixFor(FilterType.NUANYANG)
        assertTrue("暖阳应偏暖（R 增益 ${m[0]} > B 增益 ${m[10]}）", m[0] > m[10])
    }
}
