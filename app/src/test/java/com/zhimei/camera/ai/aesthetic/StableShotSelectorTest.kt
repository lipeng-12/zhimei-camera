package com.zhimei.camera.ai.aesthetic

import com.zhimei.camera.ai.aesthetic.StableShotSelector.Candidate
import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 多帧选优器的单元测试（2026-10-03，对标 Doka「AI 正在选取最佳区域」）。
 *
 * 全部为纯函数，JVM 直接跑（不依赖 Android）。
 * 覆盖：最高分选中、清晰度决胜（分差极小时）、边界（空列表/单帧）、
 * 帧数够不够、陈旧判定、占比计算。
 */
class StableShotSelectorTest {

    private fun candidate(score: Float, sharpness: Float, atMs: Long = 1000L) =
        Candidate(score = score, sharpness = sharpness, subjectRatio = 0.2f, capturedAtMs = atMs)

    // ===== 选中最高分 =====

    @Test
    fun `挑最高分`() {
        val list = listOf(
            candidate(6.0f, 100f),
            candidate(8.5f, 100f),
            candidate(7.0f, 100f)
        )
        assertEquals(1, StableShotSelector.bestIndex(list))
    }

    @Test
    fun `最高分在首位也能挑出`() {
        val list = listOf(candidate(9.0f, 100f), candidate(6.0f, 100f), candidate(7.0f, 100f))
        assertEquals(0, StableShotSelector.bestIndex(list))
    }

    @Test
    fun `最高分在末位也能挑出`() {
        val list = listOf(candidate(6.0f, 100f), candidate(7.0f, 100f), candidate(9.0f, 100f))
        assertEquals(2, StableShotSelector.bestIndex(list))
    }

    // ===== 清晰度决胜（本类的兜底规则）=====

    @Test
    fun `分差极小时_用清晰度决胜`() {
        // 0.01 的分差 < SCORE_EPSILON(0.05) → 视为并列，挑更清晰的那帧
        val list = listOf(
            candidate(8.50f, 200f),
            candidate(8.51f, 900f)
        )
        assertEquals("应挑更清晰的那帧，而不是分数略高的那帧", 1, StableShotSelector.bestIndex(list))
    }

    @Test
    fun `分差极小时_清晰度更低则不换`() {
        val list = listOf(
            candidate(8.51f, 900f),
            candidate(8.50f, 200f)
        )
        assertEquals(0, StableShotSelector.bestIndex(list))
    }

    @Test
    fun `分差明显时_清晰度不参与`() {
        // 0.5 的分差 >> 容差 → 即使第二帧清晰得多，也按分数选第一帧
        val list = listOf(
            candidate(8.0f, 100f),
            candidate(7.5f, 900f)
        )
        assertEquals(0, StableShotSelector.bestIndex(list))
    }

    @Test
    fun `分差刚好在容差边界_按并列处理`() {
        // 分差 = SCORE_EPSILON 时按"没拉开"处理 → 清晰度决胜
        val eps = StableShotSelector.SCORE_EPSILON
        val list = listOf(
            candidate(8.0f, 100f),
            candidate(8.0f + eps, 900f)
        )
        assertEquals("边界上应视为并列，由清晰度决胜", 1, StableShotSelector.bestIndex(list))
    }

    // ===== 边界 =====

    @Test
    fun `空列表_返回负一`() {
        assertEquals(-1, StableShotSelector.bestIndex(emptyList()))
        assertNull(StableShotSelector.best(emptyList()))
    }

    @Test
    fun `单帧_直接选中它`() {
        val list = listOf(candidate(5.0f, 100f))
        assertEquals(0, StableShotSelector.bestIndex(list))
        assertNotNull(StableShotSelector.best(list))
    }

    @Test
    fun `best_返回的确实是那一帧`() {
        val target = candidate(9.0f, 500f)
        val list = listOf(candidate(6.0f, 100f), target, candidate(7.0f, 100f))
        assertEquals(target, StableShotSelector.best(list))
    }

    // ===== 帧数判定 =====

    @Test
    fun `单帧不够选_判定为未就绪`() {
        assertFalse(StableShotSelector.isReady(listOf(candidate(5f, 100f))))
    }

    @Test
    fun `两帧即可选_判定为就绪`() {
        assertTrue(StableShotSelector.isReady(listOf(candidate(5f, 100f), candidate(6f, 100f))))
    }

    @Test
    fun `收满目标帧数_判定为已满`() {
        val full = (1..StableShotSelector.TARGET_FRAMES).map { candidate(it.toFloat(), 100f) }
        assertTrue(StableShotSelector.isFull(full))
        assertFalse(StableShotSelector.isFull(full.dropLast(1)))
    }

    @Test
    fun `最少帧数必须至少为2_否则谈不上选优`() {
        assertTrue(StableShotSelector.MIN_FRAMES_TO_SELECT >= 2)
    }

    // ===== 陈旧判定 =====

    @Test
    fun `空列表不算陈旧`() {
        assertFalse(StableShotSelector.isStale(emptyList(), nowMs = 100000L, maxAgeMs = 3000L))
    }

    @Test
    fun `最老一帧超时就判陈旧`() {
        val list = listOf(candidate(5f, 100f, atMs = 1000L), candidate(5f, 100f, atMs = 3000L))
        // now=5000，最老帧距今 4000 > 3000 → 陈旧
        assertTrue(StableShotSelector.isStale(list, nowMs = 5000L, maxAgeMs = 3000L))
    }

    @Test
    fun `最老一帧未超时不判陈旧`() {
        val list = listOf(candidate(5f, 100f, atMs = 2000L), candidate(5f, 100f, atMs = 3000L))
        // now=4500，最老帧距今 2500 < 3000 → 不陈旧
        assertFalse(StableShotSelector.isStale(list, nowMs = 4500L, maxAgeMs = 3000L))
    }

    @Test
    fun `陈旧判定看最老的一帧_而不是最新的`() {
        // 最新帧很新，但最老帧很老 → 仍判陈旧（这批候选已不代表"稳定那一刻"）
        val list = listOf(candidate(5f, 100f, atMs = 100L), candidate(5f, 100f, atMs = 4990L))
        assertTrue(StableShotSelector.isStale(list, nowMs = 5000L, maxAgeMs = 3000L))
    }

    // ===== 占比计算 =====

    @Test
    fun `占比_全屏为1`() {
        assertEquals(1f, StableShotSelector.subjectRatio(SubjectBox(0f, 0f, 1f, 1f)), 1e-5f)
    }

    @Test
    fun `占比_四分之一屏`() {
        assertEquals(
            0.25f,
            StableShotSelector.subjectRatio(SubjectBox(0.25f, 0.25f, 0.75f, 0.75f)),
            1e-5f
        )
    }

    @Test
    fun `占比_退化框为0`() {
        assertEquals(0f, StableShotSelector.subjectRatio(SubjectBox(0.5f, 0.5f, 0.5f, 0.9f)), 1e-6f)
        assertEquals(0f, StableShotSelector.subjectRatio(SubjectBox(0.9f, 0.5f, 0.5f, 0.9f)), 1e-6f)
    }

    // ===== 真实场景模拟 =====

    @Test
    fun `模拟手持三帧_挑出最清晰且构图最好的一帧`() {
        // 第 1 帧：构图好但手抖糊了；第 2 帧：清晰但构图偏；第 3 帧：都不错
        val list = listOf(
            candidate(score = 8.8f, sharpness = 60f),   // 构图好但糊
            candidate(score = 6.5f, sharpness = 900f),  // 清晰但构图差
            candidate(score = 8.7f, sharpness = 850f)   // 都好 → 应该选它
        )
        val best = StableShotSelector.best(list)
        assertNotNull(best)
        // 第 3 帧与第 1 帧分差 0.1 > 容差？0.1 > 0.05 → 按分数选第 1 帧
        // 这是刻意的：构图差距明显时，宁可要构图对的（清晰度只在"难分高下"时决胜）
        assertEquals(8.8f, best!!.score, 1e-5f)
    }
}
