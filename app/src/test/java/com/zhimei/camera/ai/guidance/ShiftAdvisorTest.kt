package com.zhimei.camera.ai.guidance

import com.zhimei.camera.ai.composition.GeometryRules
import com.zhimei.camera.ai.guidance.ShiftAdvisor.Direction
import com.zhimei.camera.ai.guidance.ShiftAdvisor.DistanceLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 位移方向映射器的单元测试（M3-02）。
 *
 * 覆盖方向 8 扇区、距离档位 4 档、advise 主入口、adviseToNearestThird 便捷入口，
 * 以及边界（已对齐、对角、画面宽高不同）。全部为纯函数，不依赖 Android。
 *
 * 屏幕坐标 y 向下：dy>0 目标在下 → 向下移；dy<0 目标在上 → 向上移。
 */
class ShiftAdvisorTest {

    // ===== 方向 8 扇区 =====

    @Test
    fun `方向_正右_向右移`() {
        assertEquals(Direction.RIGHT, ShiftAdvisor.directionOf(10f, 0f))
    }

    @Test
    fun `方向_正左_向左移`() {
        assertEquals(Direction.LEFT, ShiftAdvisor.directionOf(-10f, 0f))
    }

    @Test
    fun `方向_正下_向下移`() {
        // 屏幕坐标 y 向下：dy>0 目标在下方
        assertEquals(Direction.DOWN, ShiftAdvisor.directionOf(0f, 10f))
    }

    @Test
    fun `方向_正上_向上移`() {
        assertEquals(Direction.UP, ShiftAdvisor.directionOf(0f, -10f))
    }

    @Test
    fun `方向_右下_向下右移`() {
        assertEquals(Direction.DOWN_RIGHT, ShiftAdvisor.directionOf(10f, 10f))
    }

    @Test
    fun `方向_左上_向上左移`() {
        assertEquals(Direction.UP_LEFT, ShiftAdvisor.directionOf(-10f, -10f))
    }

    @Test
    fun `方向_右上_向上右移`() {
        assertEquals(Direction.UP_RIGHT, ShiftAdvisor.directionOf(10f, -10f))
    }

    @Test
    fun `方向_左下_向下左移`() {
        assertEquals(Direction.DOWN_LEFT, ShiftAdvisor.directionOf(-10f, 10f))
    }

    @Test
    fun `方向_零向量_无方向`() {
        assertEquals(Direction.NONE, ShiftAdvisor.directionOf(0f, 0f))
    }

    // ===== 距离档位 =====

    @Test
    fun `距离_同宽高_归一化正确`() {
        // dx=30,dy=40，width=height=100 → hypot(0.3, 0.4)=0.5
        assertEquals(0.5f, ShiftAdvisor.normalizedDistance(30f, 40f, 100f, 100f), 1e-5f)
    }

    @Test
    fun `距离_宽高不同_各自归一化`() {
        // dx=200 在宽 1000（0.2），dy=30 在高 100（0.3）→ hypot(0.2,0.3)=0.3606
        assertEquals(0.3606f, ShiftAdvisor.normalizedDistance(200f, 30f, 1000f, 100f), 1e-3f)
    }

    // ===== advise 主入口 =====

    @Test
    fun `advise_已对齐_方向NONE档位ALIGNED`() {
        val subject = GeometryRules.SubjectBox(25f, 25f, 35f, 35f) // 中心 (30, 30)
        val target = GeometryRules.Point(30f, 30f) // 与中心重合
        val shift = ShiftAdvisor.advise(subject, target, 100f, 100f)
        assertEquals(DistanceLevel.ALIGNED, shift.level)
        assertEquals(Direction.NONE, shift.direction)
        assertTrue(shift.isAligned)
    }

    @Test
    fun `advise_目标在右_向右移`() {
        val subject = GeometryRules.SubjectBox(10f, 40f, 20f, 60f) // 中心 (15, 50)
        val target = GeometryRules.Point(50f, 50f) // 在右
        val shift = ShiftAdvisor.advise(subject, target, 100f, 100f)
        assertEquals(Direction.RIGHT, shift.direction)
        assertFalse(shift.isAligned)
    }

    @Test
    fun `advise_目标在左上_向上左移`() {
        val subject = GeometryRules.SubjectBox(50f, 50f, 60f, 60f) // 中心 (55, 55)
        val target = GeometryRules.Point(20f, 20f) // 在左上
        val shift = ShiftAdvisor.advise(subject, target, 100f, 100f)
        assertEquals(Direction.UP_LEFT, shift.direction)
    }

    @Test
    fun `advise_远距离_档位FAR`() {
        val subject = GeometryRules.SubjectBox(45f, 45f, 55f, 55f) // 中心 (50, 50)
        val target = GeometryRules.Point(50f, 50f) // 重合 → ALIGNED
        val near = ShiftAdvisor.advise(subject, target, 100f, 100f)
        assertEquals(DistanceLevel.ALIGNED, near.level)

        // 目标挪到左上角 (5, 5)，中心到角落归一化距离 ≈ hypot(0.45,0.45)≈0.636 > 0.30
        val far = ShiftAdvisor.advise(subject, GeometryRules.Point(5f, 5f), 100f, 100f)
        assertEquals(DistanceLevel.FAR, far.level)
        assertEquals(Direction.UP_LEFT, far.direction)
    }

    @Test
    fun `advise_近中远三档边界`() {
        val subject = GeometryRules.SubjectBox(50f, 50f, 50f, 50f) // 中心 (50, 50)，退化框
        val w = 100f
        val h = 100f
        // 近档：距离 0.06（< 0.12，> 0.03）
        assertEquals(DistanceLevel.NEAR, ShiftAdvisor.advise(subject, GeometryRules.Point(56f, 50f), w, h).level)
        // 中档：距离 0.2（< 0.30，> 0.12）
        assertEquals(DistanceLevel.MEDIUM, ShiftAdvisor.advise(subject, GeometryRules.Point(70f, 50f), w, h).level)
        // 远档：距离 0.4（> 0.30）
        assertEquals(DistanceLevel.FAR, ShiftAdvisor.advise(subject, GeometryRules.Point(90f, 50f), w, h).level)
    }

    // ===== adviseToNearestThird 便捷入口 =====

    @Test
    fun `adviseToNearestThird_主体在左上_目标指向最近三分点`() {
        // 三分交点：宽高 300 时，x=100/200，y=100/200
        // 主体中心在 (30, 30)，最近交点是 (100, 100)（左上），方向应向右下
        val subject = GeometryRules.SubjectBox(10f, 10f, 50f, 50f) // 中心 (30, 30)
        val shift = ShiftAdvisor.adviseToNearestThird(subject, 300f, 300f)
        assertEquals(Direction.DOWN_RIGHT, shift.direction)
    }

    @Test
    fun `adviseToNearestThird_主体已落在交点_对齐`() {
        // 主体中心正好在左上交点 (100, 100)
        val subject = GeometryRules.SubjectBox(90f, 90f, 110f, 110f) // 中心 (100, 100)
        val shift = ShiftAdvisor.adviseToNearestThird(subject, 300f, 300f)
        assertTrue(shift.isAligned)
        assertEquals(Direction.NONE, shift.direction)
    }

    @Test
    fun `adviseToNearestThird_宽高不同的画面_归一化不受影响`() {
        // 主体中心在 (100, 100)，画面 600×300，三分交点 x=200/400，y=100/200
        // 最近交点是 (200, 100)，主体在其左侧 → 向右移
        val subject = GeometryRules.SubjectBox(90f, 90f, 110f, 110f) // 中心 (100, 100)
        val shift = ShiftAdvisor.adviseToNearestThird(subject, 600f, 300f)
        assertEquals(Direction.RIGHT, shift.direction)
    }
}
