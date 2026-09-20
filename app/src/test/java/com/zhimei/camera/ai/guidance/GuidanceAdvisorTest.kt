package com.zhimei.camera.ai.guidance

import com.zhimei.camera.ai.guidance.PortraitAdvisor.Advice as PortraitAdvice
import com.zhimei.camera.ai.guidance.LightingAdvisor.Advice as LightingAdvice
import com.zhimei.camera.ai.guidance.ShiftAdvisor.Direction
import com.zhimei.camera.ai.guidance.ShiftAdvisor.DistanceLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 指导文案合成器的单元测试（M3-05）。
 *
 * 覆盖文案映射、优先级合成（构图>光线>姿势）、时间防抖（3 秒），
 * 以及边界（无建议、方向 NONE、空列表、冷却边界）。全部为纯函数，不依赖 Android。
 */
class GuidanceAdvisorTest {

    // ===== 文案映射 =====

    @Test
    fun `位移文案_向右移一点`() {
        val shift = ShiftAdvisor.Shift(Direction.RIGHT, DistanceLevel.MEDIUM, 0.2f)
        assertEquals("向右移一点", GuidanceAdvisor.shiftText(shift))
    }

    @Test
    fun `位移文案_向左上微调`() {
        val shift = ShiftAdvisor.Shift(Direction.UP_LEFT, DistanceLevel.NEAR, 0.05f)
        assertEquals("向左上微调", GuidanceAdvisor.shiftText(shift))
    }

    @Test
    fun `位移文案_已对齐返回null`() {
        val shift = ShiftAdvisor.Shift(Direction.NONE, DistanceLevel.ALIGNED, 0.01f)
        assertNull(GuidanceAdvisor.shiftText(shift))
    }

    @Test
    fun `位移文案_远距离用一些`() {
        val shift = ShiftAdvisor.Shift(Direction.DOWN, DistanceLevel.FAR, 0.5f)
        assertEquals("向下移一些", GuidanceAdvisor.shiftText(shift))
    }

    @Test
    fun `姿势文案_头歪`() {
        assertEquals("头往左歪了", GuidanceAdvisor.portraitText(PortraitAdvice.HEAD_TILT_LEFT))
        assertEquals("头往右歪了", GuidanceAdvisor.portraitText(PortraitAdvice.HEAD_TILT_RIGHT))
    }

    @Test
    fun `光线文案_补光`() {
        assertEquals("光线偏暗，建议补光", GuidanceAdvisor.lightingText(LightingAdvice.TOO_DARK))
        assertEquals("脸上有阴影，换个角度", GuidanceAdvisor.lightingText(LightingAdvice.UNEVEN_FACE))
    }

    // ===== 优先级合成 =====

    @Test
    fun `合成_无建议_文案null`() {
        val m = GuidanceAdvisor.compose(null, emptyList(), emptyList())
        assertNull(m.text)
    }

    @Test
    fun `合成_构图优先于光线和姿势`() {
        val shift = ShiftAdvisor.Shift(Direction.RIGHT, DistanceLevel.MEDIUM, 0.2f)
        val m = GuidanceAdvisor.compose(
            shift,
            listOf(PortraitAdvice.HEAD_TILT_LEFT),
            listOf(LightingAdvice.TOO_DARK)
        )
        assertEquals("向右移一点", m.text)
        assertEquals(GuidanceAdvisor.PRIORITY_COMPOSITION, m.priority)
    }

    @Test
    fun `合成_光线优先于姿势`() {
        val m = GuidanceAdvisor.compose(
            null,
            listOf(PortraitAdvice.FACE_TOO_SMALL),
            listOf(LightingAdvice.TOO_DARK)
        )
        assertEquals("光线偏暗，建议补光", m.text)
        assertEquals(GuidanceAdvisor.PRIORITY_LIGHTING, m.priority)
    }

    @Test
    fun `合成_只有姿势`() {
        val m = GuidanceAdvisor.compose(
            null,
            listOf(PortraitAdvice.HEAD_TILT_RIGHT),
            emptyList()
        )
        assertEquals("头往右歪了", m.text)
        assertEquals(GuidanceAdvisor.PRIORITY_PORTRAIT, m.priority)
    }

    @Test
    fun `合成_位移已对齐_退到光线`() {
        val shift = ShiftAdvisor.Shift(Direction.NONE, DistanceLevel.ALIGNED, 0.01f)
        val m = GuidanceAdvisor.compose(
            shift,
            listOf(PortraitAdvice.FACE_TOO_LARGE),
            listOf(LightingAdvice.OVEREXPOSED)
        )
        assertEquals("画面过曝，降低曝光", m.text)
    }

    // ===== 防抖 =====

    @Test
    fun `防抖_无候选返回null`() {
        assertNull(GuidanceAdvisor.next(null, "向右移一点", 0L, 5000L))
    }

    @Test
    fun `防抖_首次有文案直接显示`() {
        assertEquals("向右移一点", GuidanceAdvisor.next("向右移一点", null, 0L, 1000L))
    }

    @Test
    fun `防抖_文案一致保持当前`() {
        // 即使过了很久，文案没变就不切换
        assertEquals(
            "向右移一点",
            GuidanceAdvisor.next("向右移一点", "向右移一点", 1000L, 10000L)
        )
    }

    @Test
    fun `防抖_文案变化但未过冷却_暂不切换`() {
        // 上次切换在 1000ms，现在 2000ms，间隔 1000 < 3000 → 保持当前
        assertEquals(
            "向右移一点",
            GuidanceAdvisor.next("向左移一点", "向右移一点", 1000L, 2000L)
        )
    }

    @Test
    fun `防抖_文案变化且过冷却_切换`() {
        // 间隔 3000 = 冷却，切换（>= 冷却即切换）
        assertEquals(
            "向左移一点",
            GuidanceAdvisor.next("向左移一点", "向右移一点", 1000L, 4000L)
        )
    }

    @Test
    fun `防抖_冷却边界_恰好3秒切换`() {
        assertEquals(
            "向左移一点",
            GuidanceAdvisor.next("向左移一点", "向右移一点", 1000L, 4000L)
        )
    }
}
