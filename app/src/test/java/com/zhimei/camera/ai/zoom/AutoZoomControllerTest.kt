package com.zhimei.camera.ai.zoom

import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「对准即自动拉近」控制器的单元测试（2026-10-03，对标 Doka 交互）。
 *
 * 全部为纯函数，JVM 直接跑（不依赖 Android）。
 * 覆盖：占比计算、六条拒绝路径（未对准/无主体/已达标/冷却中/到上限/手动让位）、
 * 步进倍数、上限夹取、提示文案。
 */
class AutoZoomControllerTest {

    /** 冷却已过用的时间 */
    private val afterCooldown = AutoZoomController.STEP_COOLDOWN_MS + 1

    /** 构造一个面积占比约等于 ratio 的正方形框（居中） */
    private fun boxOfRatio(ratio: Float): SubjectBox {
        val side = kotlin.math.sqrt(ratio)
        val l = (1f - side) / 2f
        return SubjectBox(l, l, l + side, l + side)
    }

    /** 常用的"主体偏小、需要拉近"的框（占比 0.05） */
    private val smallSubject = boxOfRatio(0.05f)

    /** 常用的"主体够大"的框（占比 0.30） */
    private val bigSubject = boxOfRatio(0.30f)

    private fun plan(
        aligned: Boolean = true,
        box: SubjectBox? = smallSubject,
        currentZoom: Float = 1f,
        maxZoom: Float = 4f,
        sinceLastStepMs: Long = afterCooldown,
        manualZoomActive: Boolean = false
    ) = AutoZoomController.next(aligned, box, currentZoom, maxZoom, sinceLastStepMs, manualZoomActive)

    // ===== 占比计算 =====

    @Test
    fun `占比_全屏为1`() {
        assertEquals(1f, AutoZoomController.subjectRatio(SubjectBox(0f, 0f, 1f, 1f)), 1e-5f)
    }

    @Test
    fun `占比_正方形框_等于边长平方`() {
        assertEquals(0.25f, AutoZoomController.subjectRatio(boxOfRatio(0.25f)), 1e-4f)
    }

    @Test
    fun `占比_退化框为0`() {
        assertEquals(0f, AutoZoomController.subjectRatio(SubjectBox(0.5f, 0.5f, 0.5f, 0.9f)), 1e-6f)
        assertEquals(0f, AutoZoomController.subjectRatio(SubjectBox(0.9f, 0.5f, 0.5f, 0.9f)), 1e-6f)
    }

    // ===== 六条拒绝路径（"什么都不做"必须被单测钉死）=====

    @Test
    fun `未对准_一律不动`() {
        // 这是本交互的灵魂：用户没对准之前，相机绝不能自己乱动
        val p = plan(aligned = false)
        assertNull(p.targetRatio)
        assertFalse(p.moved)
    }

    @Test
    fun `无主体_不动`() {
        val p = plan(box = null)
        assertNull(p.targetRatio)
        assertFalse(p.moved)
    }

    @Test
    fun `占比已达标_停手但有就绪提示`() {
        val p = plan(box = bigSubject)
        assertNull("已达标不该继续推近", p.targetRatio)
        assertFalse(p.moved)
        assertNotNull("应给出构图就绪提示", p.hint)
    }

    @Test
    fun `冷却期内_不动`() {
        val p = plan(sinceLastStepMs = AutoZoomController.STEP_COOLDOWN_MS - 1)
        assertNull(p.targetRatio)
        assertFalse(p.moved)
    }

    @Test
    fun `到达软件上限_不动且有提示`() {
        val p = plan(currentZoom = AutoZoomController.MAX_ZOOM)
        assertNull(p.targetRatio)
        assertFalse(p.moved)
        assertNotNull("到上限应提示用户靠近，而不是静默无反应", p.hint)
    }

    @Test
    fun `硬件上限低于软件上限时_按硬件上限停`() {
        // 无长焦/变焦能力弱的机型：maxZoom=2.0 → 到 2.0 就该停
        val p = plan(currentZoom = 2.0f, maxZoom = 2.0f)
        assertNull(p.targetRatio)
        assertFalse(p.moved)
    }

    @Test
    fun `手动变焦进行中_完全让位`() {
        // 即使用户已对准、主体偏小、冷却也过了，只要用户正在捏合就绝不下发
        val p = plan(manualZoomActive = true)
        assertNull(p.targetRatio)
        assertFalse(p.moved)
    }

    // ===== 正常推进 =====

    @Test
    fun `对准且主体偏小_推近一级`() {
        val p = plan(currentZoom = 1f)
        assertTrue("应推进", p.moved)
        assertEquals(1f * AutoZoomController.STEP_FACTOR, p.targetRatio!!, 1e-5f)
    }

    @Test
    fun `步进是乘性的_与当前倍数成正比`() {
        // 2.0x 时推一级应到 2.6x（而不是 1.0 + 0.3）
        val p = plan(currentZoom = 2f)
        assertEquals(2f * AutoZoomController.STEP_FACTOR, p.targetRatio!!, 1e-5f)
    }

    @Test
    fun `推进结果不超过上限`() {
        // 3.5x × 1.3 = 4.55 → 必须夹到 4.0
        val p = plan(currentZoom = 3.5f)
        assertEquals(AutoZoomController.MAX_ZOOM, p.targetRatio!!, 1e-5f)
        assertTrue(p.moved)
    }

    @Test
    fun `推进结果不超过硬件上限`() {
        // 硬件 maxZoom=1.8：1.5 × 1.3 = 1.95 → 夹到 1.8
        val p = plan(currentZoom = 1.5f, maxZoom = 1.8f)
        assertEquals(1.8f, p.targetRatio!!, 1e-5f)
    }

    @Test
    fun `推进时提示继续拉近`() {
        val p = plan(currentZoom = 1f)
        assertNotNull(p.hint)
        assertEquals("继续拉近", p.hint)
    }

    // ===== 达标的边界 =====

    @Test
    fun `占比刚好在理想下界_视为达标`() {
        val p = plan(box = boxOfRatio(AutoZoomController.TARGET_RATIO_LOW))
        assertFalse("已达下界应停手", p.moved)
    }

    @Test
    fun `占比略低于理想下界_继续推`() {
        val p = plan(box = boxOfRatio(AutoZoomController.TARGET_RATIO_LOW - 0.02f))
        assertTrue("未达下界应继续推", p.moved)
    }

    // ===== 理想区间常量自洽 =====

    @Test
    fun `理想区间下界必须小于上界`() {
        assertTrue(AutoZoomController.TARGET_RATIO_LOW < AutoZoomController.TARGET_RATIO_HIGH)
    }

    @Test
    fun `步长必须大于1_否则永远推不动`() {
        assertTrue(AutoZoomController.STEP_FACTOR > 1f)
    }

    // ===== 连续推进模拟（真实体验：一级一级推到停）=====

    @Test
    fun `连续推近_逐级增大且最终停在达标附近或上限`() {
        var zoom = 1f
        var steps = 0
        // 每次都用"主体仍偏小"的框（模拟主体在画面里一直偏小）
        while (steps < 20) {
            val p = plan(box = smallSubject, currentZoom = zoom)
            val target = p.targetRatio
            if (!p.moved || target == null) break
            zoom = target
            steps++
        }
        assertTrue("应不止推一级", steps > 1)
        assertTrue("不得越界到上限之上", zoom <= AutoZoomController.MAX_ZOOM + 1e-5f)
        assertEquals("必须正好停在上限", AutoZoomController.MAX_ZOOM, zoom, 1e-5f)
    }
}
