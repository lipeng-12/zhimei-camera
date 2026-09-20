package com.zhimei.camera.ai.composition

import com.zhimei.camera.ai.composition.FrameRecommender.Anchor
import com.zhimei.camera.ai.composition.GeometryRules.Point
import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 取景框推荐器的单元测试（M2-04）。
 *
 * 覆盖候选锚点生成、最佳锚点选择、推荐框构造、时间平滑（含滞回）四个纯函数。
 */
class FrameRecommenderTest {

    // ===== 候选锚点 =====

    @Test
    fun `候选锚点_共8个_前4三分后4黄金`() {
        val anchors = FrameRecommender.candidateAnchors()
        assertEquals(8, anchors.size)
        // 前 4 个三分点（质量 0.9）
        assertEquals(1f / 3f, anchors[0].point.x, 1e-5f)
        assertEquals(1f / 3f, anchors[0].point.y, 1e-5f)
        assertEquals(FrameRecommender.QUALITY_THIRDS, anchors[0].quality, 1e-6f)
        assertEquals(FrameRecommender.QUALITY_THIRDS, anchors[3].quality, 1e-6f)
        // 后 4 个黄金点（质量 1.0）
        assertEquals(1f / GeometryRules.GOLDEN_RATIO, anchors[4].point.x, 1e-4f)
        assertEquals(1f / GeometryRules.GOLDEN_RATIO, anchors[4].point.y, 1e-4f)
        assertEquals(FrameRecommender.QUALITY_GOLDEN, anchors[4].quality, 1e-6f)
        assertEquals(FrameRecommender.QUALITY_GOLDEN, anchors[7].quality, 1e-6f)
    }

    // ===== 最佳锚点选择 =====

    @Test
    fun `最佳锚点_纯就近_选离主体最近的锚点`() {
        val anchors = FrameRecommender.candidateAnchors()
        // 主体中心恰在第一个三分点 (1/3, 1/3)
        val box = SubjectBox(1f / 3f - 0.05f, 1f / 3f - 0.05f, 1f / 3f + 0.05f, 1f / 3f + 0.05f)
        val best = FrameRecommender.bestAnchor(box, anchors, moveWeight = 1.0f)
        assertEquals(1f / 3f, best.point.x, 1e-4f)
        assertEquals(1f / 3f, best.point.y, 1e-4f)
    }

    @Test
    fun `最佳锚点_纯质量_选黄金点`() {
        val anchors = FrameRecommender.candidateAnchors()
        // moveWeight=0 时完全看构图质量，黄金点(1.0)优于三分点(0.9)
        val box = SubjectBox(0.4f, 0.4f, 0.6f, 0.6f)
        val best = FrameRecommender.bestAnchor(box, anchors, moveWeight = 0.0f)
        assertEquals(FrameRecommender.QUALITY_GOLDEN, best.quality, 1e-6f)
    }

    @Test
    fun `最佳锚点_主体在黄金点附近_选该黄金点`() {
        val anchors = FrameRecommender.candidateAnchors()
        val g = 1f / GeometryRules.GOLDEN_RATIO
        val box = SubjectBox(g - 0.03f, g - 0.03f, g + 0.03f, g + 0.03f)
        val best = FrameRecommender.bestAnchor(box, anchors, moveWeight = 1.0f)
        assertEquals(g, best.point.x, 1e-3f)
        assertEquals(g, best.point.y, 1e-3f)
    }

    @Test
    fun `最佳锚点_空列表抛异常`() {
        val box = SubjectBox(0.3f, 0.3f, 0.5f, 0.5f)
        try {
            FrameRecommender.bestAnchor(box, emptyList())
            org.junit.Assert.fail("空锚点列表应抛出 IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // 预期异常
        }
    }

    // ===== 推荐框构造 =====

    @Test
    fun `推荐框_主体平移到锚点_大小不变`() {
        // 主体框宽 0.2、高 0.2，中心 (0.4, 0.5)
        val box = SubjectBox(0.3f, 0.4f, 0.5f, 0.6f)
        val anchor = Point(1f / 3f, 1f / 3f)
        val frame = FrameRecommender.recommendFrame(box, anchor)
        assertEquals(0.2f, frame.width, 1e-6f)
        assertEquals(0.2f, frame.height, 1e-6f)
        assertEquals(1f / 3f, frame.centerX, 1e-5f)
        assertEquals(1f / 3f, frame.centerY, 1e-5f)
    }

    @Test
    fun `推荐框_锚点靠边_夹回画面内`() {
        val box = SubjectBox(0.3f, 0.3f, 0.5f, 0.5f) // 宽高 0.2
        val frame = FrameRecommender.recommendFrame(box, Point(0.05f, 0.05f))
        // left/top 会被 clamp 到 0，框完整留在 [0,1] 内
        assertTrue(frame.left >= 0f)
        assertTrue(frame.top >= 0f)
        assertTrue(frame.right <= 1f + 1e-6f)
        assertTrue(frame.bottom <= 1f + 1e-6f)
        assertEquals(0.2f, frame.width, 1e-6f)
    }

    // ===== 时间平滑 + 滞回 =====

    @Test
    fun `平滑_首次返回当前框副本`() {
        val current = SubjectBox(0.1f, 0.2f, 0.3f, 0.4f)
        assertEquals(current, FrameRecommender.smoothFrame(null, current))
    }

    @Test
    fun `平滑_变化小于滞回阈值_保持旧框`() {
        val prev = SubjectBox(0.1f, 0.1f, 0.3f, 0.3f)
        val current = SubjectBox(0.11f, 0.11f, 0.31f, 0.31f) // 中心移动约 0.014 < 0.02
        val result = FrameRecommender.smoothFrame(prev, current, alpha = 0.35f, hysteresis = 0.02f)
        assertEquals(prev, result)
    }

    @Test
    fun `平滑_变化大于滞回阈值_EMA插值`() {
        val prev = SubjectBox(0f, 0f, 0.2f, 0.2f)        // 中心 (0.1, 0.1)
        val current = SubjectBox(0.2f, 0.2f, 0.4f, 0.4f) // 中心 (0.3, 0.3)，移动约 0.28 > 0.02
        val result = FrameRecommender.smoothFrame(prev, current, alpha = 0.5f, hysteresis = 0.02f)
        // left = 0*0.5 + 0.2*0.5 = 0.1
        assertEquals(0.1f, result.left, 1e-6f)
        assertEquals(0.1f, result.top, 1e-6f)
        assertEquals(0.3f, result.right, 1e-6f)
    }

    @Test
    fun `平滑_滞回禁用_总是EMA插值`() {
        val prev = SubjectBox(0f, 0f, 0.2f, 0.2f)
        val current = SubjectBox(0.001f, 0.001f, 0.201f, 0.201f) // 极小移动
        val result = FrameRecommender.smoothFrame(prev, current, alpha = 1f, hysteresis = -1f)
        // 滞回禁用 + alpha=1 → 完全采用 current
        assertEquals(current, result)
    }

    @Test
    fun `平滑_alpha越界收敛到0`() {
        val prev = SubjectBox(0f, 0f, 0.2f, 0.2f)
        val current = SubjectBox(0.5f, 0.5f, 0.7f, 0.7f)
        val result = FrameRecommender.smoothFrame(prev, current, alpha = -1f, hysteresis = 0f)
        // alpha 收敛到 0 → 保持 prev（但滞回阈值 0，中心移动 > 0，进入 EMA，alpha=0 → prev）
        assertEquals(prev, result)
    }
}
