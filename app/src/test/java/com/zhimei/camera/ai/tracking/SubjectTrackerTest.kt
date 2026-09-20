package com.zhimei.camera.ai.tracking

import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import com.zhimei.camera.ai.tracking.SubjectTracker.Phase
import com.zhimei.camera.ai.tracking.SubjectTracker.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 主体追踪状态机的单元测试（M2-06）。
 *
 * 覆盖三态转换：跟踪 / 暂时跟丢（保持）/ 彻底丢失（隐藏），以及恢复跟踪。
 */
class SubjectTrackerTest {

    private val box = SubjectBox(0.2f, 0.2f, 0.4f, 0.4f)

    @Test
    fun `初始状态_隐藏`() {
        assertEquals(Phase.HIDDEN, State.INITIAL.phase)
        assertNull(State.INITIAL.box)
        assertEquals(0, State.INITIAL.missFrames)
    }

    @Test
    fun `检测成功_进入跟踪并更新框`() {
        val state = SubjectTracker.update(State.INITIAL, box)
        assertEquals(Phase.TRACKING, state.phase)
        assertEquals(box, state.box)
        assertEquals(0, state.missFrames)
    }

    @Test
    fun `跟丢一帧_进入暂时跟丢并保持最后框`() {
        val tracking = State(Phase.TRACKING, box, 0)
        val state = SubjectTracker.update(tracking, null)
        assertEquals(Phase.LOST, state.phase)
        assertEquals(box, state.box) // 保持最后位置
        assertEquals(1, state.missFrames)
    }

    @Test
    fun `连续跟丢未超容错_保持最后框`() {
        var state = State(Phase.TRACKING, box, 0)
        repeat(5) { state = SubjectTracker.update(state, null) }
        assertEquals(Phase.LOST, state.phase)
        assertEquals(box, state.box)
        assertEquals(5, state.missFrames)
    }

    @Test
    fun `连续跟丢超容错_隐藏`() {
        var state = State(Phase.TRACKING, box, 0)
        repeat(SubjectTracker.LOST_TIMEOUT_FRAMES) { state = SubjectTracker.update(state, null) }
        assertEquals(Phase.HIDDEN, state.phase)
        assertNull(state.box)
        assertEquals(SubjectTracker.LOST_TIMEOUT_FRAMES, state.missFrames)
    }

    @Test
    fun `暂时跟丢后恢复_回到跟踪`() {
        val lost = State(Phase.LOST, box, 3)
        val newBox = SubjectBox(0.3f, 0.3f, 0.5f, 0.5f)
        val state = SubjectTracker.update(lost, newBox)
        assertEquals(Phase.TRACKING, state.phase)
        assertEquals(newBox, state.box)
        assertEquals(0, state.missFrames)
    }

    @Test
    fun `彻底丢失后恢复_回到跟踪`() {
        val hidden = State(Phase.HIDDEN, null, 10)
        val state = SubjectTracker.update(hidden, box)
        assertEquals(Phase.TRACKING, state.phase)
        assertEquals(box, state.box)
        assertEquals(0, state.missFrames)
    }

    @Test
    fun `彻底丢失后继续跟丢_保持隐藏并累计计数`() {
        val hidden = State(Phase.HIDDEN, null, 10)
        val state = SubjectTracker.update(hidden, null)
        assertEquals(Phase.HIDDEN, state.phase)
        assertNull(state.box)
        assertEquals(11, state.missFrames)
    }
}
