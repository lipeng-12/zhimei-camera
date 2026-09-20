package com.zhimei.camera.ai.composition

import com.zhimei.camera.ai.composition.AlignmentStateMachine.State
import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对齐判定状态机的单元测试（M2-07）。
 *
 * 重点覆盖滞回（防抖）：进入锁定与退出锁定用不同阈值，模糊区内的状态取决于来源。
 */
class AlignmentStateMachineTest {

    // ===== 距离计算 =====

    @Test
    fun `对齐距离_主体与推荐框中心重合_为0`() {
        val subject = SubjectBox(0.2f, 0.2f, 0.4f, 0.4f)
        val guide = SubjectBox(0.2f, 0.2f, 0.4f, 0.4f)
        assertEquals(0f, AlignmentStateMachine.alignmentDistance(subject, guide), 1e-6f)
    }

    @Test
    fun `对齐距离_水平偏移_正确`() {
        val subject = SubjectBox(0.2f, 0.2f, 0.4f, 0.4f)   // 中心 (0.3, 0.3)
        val guide = SubjectBox(0.5f, 0.2f, 0.7f, 0.4f)     // 中心 (0.6, 0.3)
        assertEquals(0.3f, AlignmentStateMachine.alignmentDistance(subject, guide), 1e-5f)
    }

    // ===== 状态转换 =====

    @Test
    fun `未对齐_距离仍大_保持未对齐`() {
        val s = AlignmentStateMachine.next(State.NOT_ALIGNED, 0.5f)
        assertEquals(State.NOT_ALIGNED, s)
    }

    @Test
    fun `未对齐_距离进入就绪范围_变就绪`() {
        val s = AlignmentStateMachine.next(State.NOT_ALIGNED, 0.10f)
        assertEquals(State.READY, s)
    }

    @Test
    fun `就绪_距离达到锁定阈值_变锁定`() {
        val s = AlignmentStateMachine.next(State.READY, AlignmentStateMachine.LOCK_THRESHOLD)
        assertEquals(State.LOCKED, s)
    }

    @Test
    fun `就绪_距离在模糊区_保持就绪`() {
        // 0.04 在 (LOCK=0.03, UNLOCK=0.05] 之间，从就绪来 → 保持就绪（尚未锁定）
        val s = AlignmentStateMachine.next(State.READY, 0.04f)
        assertEquals(State.READY, s)
    }

    @Test
    fun `就绪_距离超出就绪范围_回未对齐`() {
        val s = AlignmentStateMachine.next(State.READY, 0.3f)
        assertEquals(State.NOT_ALIGNED, s)
    }

    @Test
    fun `锁定_距离在滞回区内_保持锁定`() {
        // 0.04 在 (0.03, 0.05] 之间，从锁定来 → 保持锁定（滞回，不闪）
        val s = AlignmentStateMachine.next(State.LOCKED, 0.04f)
        assertEquals(State.LOCKED, s)
    }

    @Test
    fun `锁定_距离超出退出阈值_退到就绪`() {
        val s = AlignmentStateMachine.next(State.LOCKED, 0.08f)
        assertEquals(State.READY, s)
    }

    // ===== 滞回核心验证 =====

    @Test
    fun `滞回_同样距离状态取决于来源`() {
        val d = 0.04f // 落在模糊区 (0.03, 0.05]
        // 从锁定来 → 保持锁定
        assertEquals(State.LOCKED, AlignmentStateMachine.next(State.LOCKED, d))
        // 从就绪来 → 保持就绪
        assertEquals(State.READY, AlignmentStateMachine.next(State.READY, d))
    }

    @Test
    fun `滞回_完整周期_锁定退出再进入`() {
        // 未对齐 → 就绪 → 锁定 →（轻微抖动，保持锁定）→ 大幅偏移退到就绪 → 未对齐
        var s = AlignmentStateMachine.next(State.NOT_ALIGNED, 0.10f)
        assertEquals(State.READY, s)
        s = AlignmentStateMachine.next(s, 0.02f)
        assertEquals(State.LOCKED, s)
        s = AlignmentStateMachine.next(s, 0.04f) // 抖动，仍在滞回区
        assertEquals(State.LOCKED, s)
        s = AlignmentStateMachine.next(s, 0.3f) // 大幅偏移
        assertEquals(State.READY, s)
        s = AlignmentStateMachine.next(s, 0.3f) // 继续偏移
        assertEquals(State.NOT_ALIGNED, s)
    }

    // ===== isLocked =====

    @Test
    fun `是否锁定_仅锁定态为true`() {
        assertTrue(AlignmentStateMachine.isLocked(State.LOCKED))
        assertFalse(AlignmentStateMachine.isLocked(State.READY))
        assertFalse(AlignmentStateMachine.isLocked(State.NOT_ALIGNED))
    }
}
