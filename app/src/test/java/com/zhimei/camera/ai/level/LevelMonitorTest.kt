package com.zhimei.camera.ai.level

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * 水平仪纯函数单元测试（2026-09-30）。
 */
class LevelMonitorTest {

    /** 由倾斜角构造重力向量（与 rollDegrees 互为逆运算，用于构造测试输入） */
    private fun gravityFor(rollDeg: Float, g: Float = 9.8f): Pair<Float, Float> {
        val rad = Math.toRadians(rollDeg.toDouble())
        return (g * sin(rad)).toFloat() to (-g * cos(rad)).toFloat()
    }

    @Test
    fun `正立时roll为0`() {
        assertEquals(0f, LevelMonitor.rollDegrees(0f, -9.8f), 0.01f)
    }

    @Test
    fun `倾斜10度_roll为10`() {
        val (gx, gy) = gravityFor(10f)
        assertEquals(10f, LevelMonitor.rollDegrees(gx, gy), 0.1f)
    }

    @Test
    fun `反向倾斜15度_roll为负`() {
        val (gx, gy) = gravityFor(-15f)
        assertEquals(-15f, LevelMonitor.rollDegrees(gx, gy), 0.1f)
    }

    @Test
    fun `零重力向量_roll为0`() {
        assertEquals(0f, LevelMonitor.rollDegrees(0f, 0f), 0.001f)
    }

    @Test
    fun `竖直持机_近垂直为true`() {
        assertTrue(LevelMonitor.isNearVertical(0f, -9.8f, 0f))
    }

    @Test
    fun `竖直且轻微倾斜_近垂直仍为true`() {
        val (gx, gy) = gravityFor(10f)
        assertTrue(LevelMonitor.isNearVertical(gx, gy, 0f))
    }

    @Test
    fun `俯拍_近垂直为false`() {
        // 手机平放俯拍：重力主要落在 z 轴，gy 很小
        assertFalse(LevelMonitor.isNearVertical(0f, -1.5f, -9.6f))
    }

    @Test
    fun `异常读数_近垂直为false`() {
        assertFalse(LevelMonitor.isNearVertical(0f, 0f, 0f))
    }

    @Test
    fun `容差内判为已水平`() {
        assertTrue(LevelMonitor.isLevel(0f))
        assertTrue(LevelMonitor.isLevel(1.0f))
        assertTrue(LevelMonitor.isLevel(-1.4f))
    }

    @Test
    fun `超容差判为未水平`() {
        assertFalse(LevelMonitor.isLevel(2.0f))
        assertFalse(LevelMonitor.isLevel(-3.5f))
    }
}
