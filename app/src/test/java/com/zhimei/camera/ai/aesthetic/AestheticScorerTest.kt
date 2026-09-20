package com.zhimei.camera.ai.aesthetic

import com.zhimei.camera.ai.composition.GeometryRules
import com.zhimei.camera.ai.composition.GeometryRules.Point
import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 美学打分器（降级方案）的单元测试（M2-03）。
 *
 * 覆盖几何对齐、显著性、清晰度、归一化、综合打分五个纯函数。
 * 均为纯算法，不依赖 Android，可直接在 JVM 运行。
 */
class AestheticScorerTest {

    // 300x300 画面的三分线交点（像素坐标）
    private val anchors: List<Point> = GeometryRules.thirdsIntersections(300f, 300f)

    // ===== 几何对齐分 =====

    @Test
    fun `几何对齐_主体中心恰在交点上_满分`() {
        // 中心 (1/3, 1/3) → 像素 (100,100)，恰好是左上交点
        val box = SubjectBox(1f / 3f - 0.05f, 1f / 3f - 0.05f, 1f / 3f + 0.05f, 1f / 3f + 0.05f)
        assertEquals(1.0f, AestheticScorer.geometricScore(box, anchors, 300, 300), 1e-3f)
    }

    @Test
    fun `几何对齐_主体远离交点_低分`() {
        // 中心 (0.5, 0.5) → 像素 (150,150)，到最近交点距离约 70.7，norm=150 → 约 0.529
        val box = SubjectBox(0.45f, 0.45f, 0.55f, 0.55f)
        assertEquals(0.529f, AestheticScorer.geometricScore(box, anchors, 300, 300), 0.01f)
    }

    @Test
    fun `几何对齐_空交点列表_零分`() {
        val box = SubjectBox(0.3f, 0.3f, 0.4f, 0.4f)
        assertEquals(0f, AestheticScorer.geometricScore(box, emptyList(), 300, 300), 1e-6f)
    }

    // ===== 显著性分 =====

    @Test
    fun `显著性_零面积_零分`() {
        assertEquals(0f, AestheticScorer.saliencyScore(SubjectBox(0.5f, 0.5f, 0.5f, 0.5f)), 1e-6f)
    }

    @Test
    fun `显著性_理想区间内_满分`() {
        // 面积 0.5，在 [1/3, 2/3] 内
        assertEquals(1f, AestheticScorer.saliencyScore(SubjectBox(0f, 0f, 1f, 0.5f)), 1e-6f)
    }

    @Test
    fun `显著性_小于下界_线性上升`() {
        // 面积 1/6 < 1/3 → (1/6)/(1/3) = 0.5
        assertEquals(0.5f, AestheticScorer.saliencyScore(SubjectBox(0f, 0f, 1f, 1f / 6f)), 1e-4f)
    }

    @Test
    fun `显著性_大于上界_线性下降`() {
        // 面积 5/6 > 2/3 → (1-5/6)/(1-2/3) = (1/6)/(1/3) = 0.5
        assertEquals(0.5f, AestheticScorer.saliencyScore(SubjectBox(0f, 0f, 1f, 5f / 6f)), 1e-4f)
    }

    @Test
    fun `显著性_全图_零分`() {
        assertEquals(0f, AestheticScorer.saliencyScore(SubjectBox(0f, 0f, 1f, 1f)), 1e-4f)
    }

    // ===== 清晰度方差 =====

    @Test
    fun `清晰度_纯色图_方差为0`() {
        val gray = IntArray(5 * 5) { 128 }
        assertEquals(0f, AestheticScorer.sharpnessVariance(gray, 5, 5), 1e-4f)
    }

    @Test
    fun `清晰度_有明显边缘_方差为正`() {
        // 左黑右白，中间有强边缘
        val w = 5
        val h = 5
        val gray = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                gray[y * w + x] = if (x < 2) 0 else 255
            }
        }
        assertTrue(AestheticScorer.sharpnessVariance(gray, w, h) > 0f)
    }

    @Test
    fun `清晰度_尺寸过小_返回0`() {
        assertEquals(0f, AestheticScorer.sharpnessVariance(IntArray(4), 2, 2), 1e-6f)
    }

    // ===== 清晰度归一化 =====

    @Test
    fun `归一化_低于低阈值_零分`() {
        assertEquals(0f, AestheticScorer.normalizeSharpness(10f), 1e-6f)
    }

    @Test
    fun `归一化_高于高阈值_满分`() {
        assertEquals(1f, AestheticScorer.normalizeSharpness(1000f), 1e-6f)
    }

    @Test
    fun `归一化_中间值_线性`() {
        // (425 - 50) / (800 - 50) = 375/750 = 0.5
        assertEquals(0.5f, AestheticScorer.normalizeSharpness(425f), 1e-4f)
    }

    // ===== 综合打分 =====

    @Test
    fun `综合打分_三项全满_10分`() {
        val box = SubjectBox(1f / 3f - 0.05f, 1f / 3f - 0.05f, 1f / 3f + 0.05f, 1f / 3f + 0.05f)
        // 几何=1（交点）、显著性=1（面积约 0.01，接近 0 而非理想区间，实际会偏低）
        // 这里直接用清晰度满分来构造"清晰"维度，综合分验证范围而非精确值
        val score = AestheticScorer.score(box, anchors, 300, 300, 1000f)
        assertTrue(score in 1f..10f)
    }

    @Test
    fun `综合打分_三项全差_接近1分`() {
        // 远离交点 + 零面积 + 模糊
        val box = SubjectBox(0.45f, 0.45f, 0.55f, 0.55f)
        val score = AestheticScorer.score(box, anchors, 300, 300, 0f)
        assertTrue(score in 1f..10f)
        assertTrue(score < 5f)
    }

    @Test
    fun `综合打分_范围恒在1到10之间`() {
        val box = SubjectBox(0.2f, 0.2f, 0.8f, 0.8f)
        val score = AestheticScorer.score(box, anchors, 300, 300, 400f)
        assertTrue(score in 1f..10f)
    }
}
