package com.zhimei.camera.ai.guidance

import com.zhimei.camera.ai.composition.GeometryRules
import com.zhimei.camera.ai.guidance.LightingAdvisor.Advice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 光线诊断器的单元测试（M3-04）。
 *
 * 覆盖平均亮度、高亮/暗像素占比、左右半脸亮度、cropGray 裁剪、diagnose 主入口，
 * 以及边界（空数组、无效框、退化框）。全部为纯函数，不依赖 Android。
 */
class LightingAdvisorTest {

    // ===== 平均亮度 =====

    @Test
    fun `平均亮度_空数组返回0`() {
        assertEquals(0f, LightingAdvisor.averageBrightness(IntArray(0)), 1e-5f)
    }

    @Test
    fun `平均亮度_全白为1`() {
        assertEquals(1f, LightingAdvisor.averageBrightness(IntArray(4) { 255 }), 1e-5f)
    }

    @Test
    fun `平均亮度_半灰约05`() {
        // 128/255 ≈ 0.502（灰度没有恰好 0.5 的整数）
        assertEquals(0.5f, LightingAdvisor.averageBrightness(IntArray(2) { 128 }), 0.01f)
    }

    // ===== 高亮 / 暗像素占比 =====

    @Test
    fun `高亮占比_一半超阈值`() {
        // 4 个像素：255,255,0,0，阈值 0.9 → 2 个高亮 → 0.5
        val gray = intArrayOf(255, 255, 0, 0)
        assertEquals(0.5f, LightingAdvisor.brightRatio(gray, 0.9f), 1e-5f)
    }

    @Test
    fun `暗占比_一半低于阈值`() {
        // 4 个像素：0,0,255,255，阈值 0.1 → 2 个暗 → 0.5
        val gray = intArrayOf(0, 0, 255, 255)
        assertEquals(0.5f, LightingAdvisor.darkRatio(gray, 0.1f), 1e-5f)
    }

    @Test
    fun `高亮占比_空数组返回0`() {
        assertEquals(0f, LightingAdvisor.brightRatio(IntArray(0), 0.9f), 1e-5f)
    }

    // ===== 左右半脸亮度 =====

    @Test
    fun `左右亮度_左暗右亮`() {
        // 4×4 图，人脸框占满全图。左半(0,1列)全黑，右半(2,3列)全白
        val w = 4
        val h = 4
        val gray = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                gray[y * w + x] = if (x < 2) 0 else 255
            }
        }
        val box = GeometryRules.SubjectBox(0f, 0f, 1f, 1f)
        val (left, right) = LightingAdvisor.leftRightBrightness(gray, w, h, box)
        assertEquals(0f, left, 1e-5f)
        assertEquals(1f, right, 1e-5f)
    }

    @Test
    fun `左右亮度_退化框返回0`() {
        val gray = IntArray(16) { 128 }
        val box = GeometryRules.SubjectBox(0.5f, 0.5f, 0.5f, 0.5f) // 宽高为 0
        val (left, right) = LightingAdvisor.leftRightBrightness(gray, 4, 4, box)
        assertEquals(0f, left, 1e-5f)
        assertEquals(0f, right, 1e-5f)
    }

    // ===== cropGray 裁剪 =====

    @Test
    fun `裁剪_左上半_取对应像素`() {
        // 4×4 图，逐行递增：gray[y*4+x] = y*4+x
        val w = 4
        val h = 4
        val gray = IntArray(w * h) { it }
        // 框 = 左上 2×2（归一化 0~0.5）
        val box = GeometryRules.SubjectBox(0f, 0f, 0.5f, 0.5f)
        val crop = LightingAdvisor.cropGray(gray, w, h, box)
        // 应为 [0,1,4,5]
        assertTrue(intArrayOf(0, 1, 4, 5).contentEquals(crop))
    }

    @Test
    fun `裁剪_无效框返回空`() {
        val gray = IntArray(16) { 128 }
        val box = GeometryRules.SubjectBox(0.5f, 0.5f, 0.5f, 0.5f)
        assertEquals(0, LightingAdvisor.cropGray(gray, 4, 4, box).size)
    }

    // ===== diagnose 主入口 =====

    @Test
    fun `诊断_光线正常_空建议`() {
        // 全图中等亮度 128（0.5），脸部框占满
        val w = 4
        val h = 4
        val gray = IntArray(w * h) { 128 }
        val box = GeometryRules.SubjectBox(0f, 0f, 1f, 1f)
        val d = LightingAdvisor.diagnose(gray, w, h, box)
        assertTrue(d.advices.isEmpty())
        assertEquals(0.5f, d.overallBrightness, 0.01f)
    }

    @Test
    fun `诊断_左暗右亮_阴阳脸`() {
        // 4×4，左半(0,1列)黑、右半(2,3列)白 → 左右亮度差 1.0 > 0.15
        val w = 4
        val h = 4
        val gray = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                gray[y * w + x] = if (x < 2) 0 else 255
            }
        }
        val box = GeometryRules.SubjectBox(0f, 0f, 1f, 1f)
        val d = LightingAdvisor.diagnose(gray, w, h, box)
        assertTrue(d.advices.contains(Advice.UNEVEN_FACE))
    }

    @Test
    fun `诊断_全白_过曝`() {
        val w = 4
        val h = 4
        val gray = IntArray(w * h) { 255 }
        val box = GeometryRules.SubjectBox(0f, 0f, 1f, 1f)
        val d = LightingAdvisor.diagnose(gray, w, h, box)
        assertTrue(d.advices.contains(Advice.OVEREXPOSED))
    }

    @Test
    fun `诊断_全黑_欠曝且偏暗`() {
        val w = 4
        val h = 4
        val gray = IntArray(w * h) { 0 }
        val box = GeometryRules.SubjectBox(0f, 0f, 1f, 1f)
        val d = LightingAdvisor.diagnose(gray, w, h, box)
        assertTrue(d.advices.contains(Advice.UNDEREXPOSED))
        assertTrue(d.advices.contains(Advice.TOO_DARK))
    }

    @Test
    fun `诊断_整体偏暗但不欠曝_仅建议补光`() {
        // 亮度 40（0.157）：< 0.25 偏暗；但 40/255≈0.157 > 0.1 不算欠曝像素；暗占比 0
        val w = 4
        val h = 4
        val gray = IntArray(w * h) { 40 }
        val box = GeometryRules.SubjectBox(0f, 0f, 1f, 1f)
        val d = LightingAdvisor.diagnose(gray, w, h, box)
        assertTrue(d.advices.contains(Advice.TOO_DARK))
        assertFalse(d.advices.contains(Advice.UNDEREXPOSED))
    }
}
