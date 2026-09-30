package com.zhimei.camera.ai.guidance

import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 杂物诊断器单元测试（2026-09-30）。
 */
class ClutterAdvisorTest {

    private val w = 40
    private val h = 40

    /** 竖条纹图（每 8 像素一个明暗周期）—— 边缘密集的"杂乱"样本 */
    private fun stripedGray(): IntArray =
        IntArray(w * h) { i -> if ((i % w) % 8 < 4) 0 else 255 }

    @Test
    fun `全平滑图像_边缘密度为0`() {
        val gray = IntArray(w * h) { 128 }
        assertEquals(0f, ClutterAdvisor.backgroundEdgeRatio(gray, w, h, null), 0.001f)
    }

    @Test
    fun `竖条纹图像_边缘密度明显大于0`() {
        assertTrue(ClutterAdvisor.backgroundEdgeRatio(stripedGray(), w, h, null) > 0.1f)
    }

    @Test
    fun `主体框覆盖全图_边缘密度为0`() {
        val full = SubjectBox(0f, 0f, 1f, 1f)
        assertEquals(0f, ClutterAdvisor.backgroundEdgeRatio(stripedGray(), w, h, full), 0.001f)
    }

    @Test
    fun `无主体时不诊断`() {
        val d = ClutterAdvisor.diagnose(stripedGray(), w, h, null)
        assertTrue(d.advices.isEmpty())
    }

    @Test
    fun `背景很乱且有主体_给出建议`() {
        // 主体只占左上角一小块，其余是密集条纹背景
        val subject = SubjectBox(0f, 0f, 0.1f, 0.1f)
        val d = ClutterAdvisor.diagnose(stripedGray(), w, h, subject)
        assertTrue(d.advices.contains(ClutterAdvisor.Advice.BACKGROUND_CLUTTERED))
    }

    @Test
    fun `主体框很大_背景剩余平滑_不建议`() {
        val smooth = IntArray(w * h) { 100 }
        val subject = SubjectBox(0f, 0f, 0.5f, 0.5f)
        assertTrue(ClutterAdvisor.diagnose(smooth, w, h, subject).advices.isEmpty())
    }

    @Test
    fun `灰度数组过短_安全返回0`() {
        assertEquals(0f, ClutterAdvisor.backgroundEdgeRatio(IntArray(10), w, h, null), 0.001f)
    }

    @Test
    fun `尺寸非法_安全返回0`() {
        assertFalse(ClutterAdvisor.backgroundEdgeRatio(IntArray(0), 0, 0, null) > 0f)
    }
}
