package com.zhimei.camera.ai.rules

import com.zhimei.camera.ai.SceneType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 场景识别规则引擎的单元测试（M4-01）。
 *
 * 覆盖特征提取（亮度/暗像素/色彩丰富度/暖色）、规则判定（人像/夜景/美食/风景/未知），
 * 以及边界（空数组、暖色、灰度）。全部为纯函数，不依赖 Android。
 */
class SceneRuleEngineTest {

    // ===== 特征提取 =====

    @Test
    fun `特征提取_空数组返回全零`() {
        val f = SceneRuleEngine.extractFeatures(IntArray(0), false)
        assertEquals(0f, f.avgBrightness, 1e-5f)
        assertEquals(0f, f.colorfulness, 1e-5f)
        assertTrue(!f.hasFace)
    }

    @Test
    fun `特征提取_纯黑_暗像素占比1`() {
        val pixels = IntArray(16) { 0xFF000000.toInt() } // 黑
        val f = SceneRuleEngine.extractFeatures(pixels, false)
        assertEquals(1f, f.darkRatio, 1e-5f)
        assertEquals(0f, f.avgBrightness, 1e-5f)
        assertEquals(0f, f.colorfulness, 1e-5f)
    }

    @Test
    fun `特征提取_纯白_高亮占比1`() {
        val pixels = IntArray(16) { 0xFFFFFFFF.toInt() } // 白
        val f = SceneRuleEngine.extractFeatures(pixels, false)
        assertEquals(1f, f.brightRatio, 1e-5f)
        assertEquals(1f, f.avgBrightness, 1e-5f)
    }

    @Test
    fun `特征提取_纯红_暖色占比1`() {
        val pixels = IntArray(16) { 0xFFFF0000.toInt() } // 红
        val f = SceneRuleEngine.extractFeatures(pixels, false)
        assertEquals(1f, f.warmRatio, 1e-5f)
        // 纯色（所有像素相同）三通道方差为 0 → 色彩丰富度 0（正确：纯色图确实不"丰富"）
        assertEquals(0f, f.colorfulness, 1e-4f)
    }

    @Test
    fun `特征提取_红蓝各半_色彩丰富度大于0`() {
        // 一半红一半蓝 → R/B 通道都有像素间方差 → 色彩丰富度 > 0
        val pixels = IntArray(16) { if (it < 8) 0xFFFF0000.toInt() else 0xFF0000FF.toInt() }
        val f = SceneRuleEngine.extractFeatures(pixels, false)
        assertTrue(f.colorfulness > 0f)
    }

    @Test
    fun `特征提取_纯蓝_暖色占比0`() {
        val pixels = IntArray(16) { 0xFF0000FF.toInt() } // 蓝
        val f = SceneRuleEngine.extractFeatures(pixels, false)
        assertEquals(0f, f.warmRatio, 1e-5f)
    }

    @Test
    fun `特征提取_灰度_色彩丰富度趋近0`() {
        // 灰色（RGB 相等）→ 三通道标准差都为 0 → colorfulness 0
        val pixels = IntArray(16) { 0xFF808080.toInt() }
        val f = SceneRuleEngine.extractFeatures(pixels, false)
        assertEquals(0f, f.colorfulness, 1e-4f)
    }

    @Test
    fun `特征提取_hasFace透传`() {
        val pixels = IntArray(4) { 0xFF808080.toInt() }
        assertTrue(SceneRuleEngine.extractFeatures(pixels, true).hasFace)
        assertTrue(!SceneRuleEngine.extractFeatures(pixels, false).hasFace)
    }

    // ===== 规则判定 =====

    private fun features(
        avg: Float = 0.5f,
        dark: Float = 0f,
        bright: Float = 0f,
        hasFace: Boolean = false,
        colorfulness: Float = 0f,
        warm: Float = 0f
    ) = SceneRuleEngine.Features(avg, dark, bright, hasFace, colorfulness, warm)

    @Test
    fun `判定_有人脸_人像`() {
        val r = SceneRuleEngine.classify(features(hasFace = true))
        assertEquals(SceneType.PORTRAIT, r.sceneType)
    }

    @Test
    fun `判定_暗像素占比高_夜景`() {
        val r = SceneRuleEngine.classify(features(dark = 0.8f))
        assertEquals(SceneType.NIGHT, r.sceneType)
    }

    @Test
    fun `判定_色彩丰富且暖_美食`() {
        val r = SceneRuleEngine.classify(features(colorfulness = 0.5f, warm = 0.7f))
        assertEquals(SceneType.FOOD, r.sceneType)
    }

    @Test
    fun `判定_色彩丰富偏冷_风景`() {
        val r = SceneRuleEngine.classify(features(colorfulness = 0.5f, warm = 0.1f))
        assertEquals(SceneType.LANDSCAPE, r.sceneType)
    }

    @Test
    fun `判定_无特征_未知`() {
        val r = SceneRuleEngine.classify(features())
        assertEquals(SceneType.UNKNOWN, r.sceneType)
    }

    @Test
    fun `判定_有人脸优先于夜景`() {
        // 有人脸 + 暗（夜景里拍人）→ 人像优先（人脸是最可靠信号）
        val r = SceneRuleEngine.classify(features(hasFace = true, dark = 0.8f))
        assertEquals(SceneType.PORTRAIT, r.sceneType)
    }

    @Test
    fun `判定_夜景优先于美食`() {
        // 暗 + 暖（可能夜间食物）→ 夜景优先（暗像素占比是更强信号）
        val r = SceneRuleEngine.classify(features(dark = 0.8f, colorfulness = 0.5f, warm = 0.7f))
        assertEquals(SceneType.NIGHT, r.sceneType)
    }
}
