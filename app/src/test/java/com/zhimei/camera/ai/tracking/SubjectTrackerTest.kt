package com.zhimei.camera.ai.tracking

import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import com.zhimei.camera.ai.tracking.SubjectTracker.Phase
import com.zhimei.camera.ai.tracking.SubjectTracker.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 主体追踪状态机的单元测试（M2-06；2026-10-06 改为**按时长**判定跟丢超时）。
 *
 * 覆盖三态转换：跟踪 / 暂时跟丢（保持）/ 彻底丢失（隐藏），以及恢复跟踪。
 *
 * ## 2026-10-06 为什么改
 * 分析间隔变成**自适应**的（引导中 ~150ms、空闲 500ms）。原来的"连续 6 帧才隐藏"
 * 在不同档位下代表的真实时长差 3 倍 —— 提速档下容错窗口从 3 秒缩到 0.9 秒，
 * 表现为"主体框比原来更容易突然消失"。改成 [SubjectTracker.LOST_TIMEOUT_MS] 后与帧率无关。
 * ★ 新用例专门钉住"帧率不同、结果相同"这一点。
 */
class SubjectTrackerTest {

    private val box = SubjectBox(0.2f, 0.2f, 0.4f, 0.4f)

    /** 一个"刚检测到主体"的基准状态 */
    private fun tracking(t: Long) = SubjectTracker.update(State.INITIAL, box, t)

    @Test
    fun `初始状态_隐藏`() {
        assertEquals(Phase.HIDDEN, State.INITIAL.phase)
        assertNull(State.INITIAL.box)
        assertEquals(0, State.INITIAL.missFrames)
        assertEquals(0L, State.INITIAL.missSinceMs)
    }

    @Test
    fun `检测成功_进入跟踪并更新框`() {
        val state = tracking(1_000L)
        assertEquals(Phase.TRACKING, state.phase)
        assertEquals(box, state.box)
        assertEquals(0, state.missFrames)
        assertEquals(0L, state.missSinceMs)
    }

    @Test
    fun `跟丢一帧_进入暂时跟丢并保持最后框`() {
        val state = SubjectTracker.update(tracking(1_000L), null, 1_500L)
        assertEquals(Phase.LOST, state.phase)
        assertEquals(box, state.box) // 保持最后位置
        assertEquals(1, state.missFrames)
        assertEquals("跟丢起点应当是这一帧", 1_500L, state.missSinceMs)
    }

    @Test
    fun `跟丢未超时_保持最后框`() {
        var state = tracking(1_000L)
        // 每 200ms 一帧，共 10 帧 = 2 秒，仍在 3 秒容错期内
        repeat(10) { i -> state = SubjectTracker.update(state, null, 1_200L + i * 200L) }
        assertEquals(Phase.LOST, state.phase)
        assertEquals(box, state.box)
    }

    @Test
    fun `跟丢超时_隐藏`() {
        var state = tracking(1_000L)
        // 从 1.2s 起每 200ms 一帧，到 4.2s（已超 3 秒）
        var t = 1_200L
        while (t <= 4_200L) {
            state = SubjectTracker.update(state, null, t)
            t += 200L
        }
        assertEquals(Phase.HIDDEN, state.phase)
        assertNull(state.box)
    }

    @Test
    fun `跟丢超时只取决于时长_与帧率无关`() {
        // ★ 超时是从**第一次跟丢**起算 [LOST_TIMEOUT_MS]，所以两路必须用各自的起点来比。

        // 快档：每 100ms 一帧，起点 t=100
        var fast = tracking(0L)
        var t = 100L
        repeat(29) { fast = SubjectTracker.update(fast, null, t); t += 100L }   // 走到 2900
        assertEquals("2800ms < 3000ms，仍在容错期", Phase.LOST, fast.phase)
        fast = SubjectTracker.update(fast, null, 3_100L)
        assertEquals("3000ms 到点，应当隐藏", Phase.HIDDEN, fast.phase)

        // 慢档：每 500ms 一帧，起点 t=500 —— 同样走满 3 秒才隐藏
        var slow = tracking(0L)
        t = 500L
        repeat(5) { slow = SubjectTracker.update(slow, null, t); t += 500L }    // 走到 2500
        assertEquals("2000ms < 3000ms，仍在容错期", Phase.LOST, slow.phase)
        slow = SubjectTracker.update(slow, null, 3_400L)                        // 3400-500=2900
        assertEquals("还差一点，不该提前隐藏", Phase.LOST, slow.phase)
        slow = SubjectTracker.update(slow, null, 3_600L)                        // 3600-500=3100
        assertEquals("慢档也在 3 秒处隐藏 —— 与帧率无关", Phase.HIDDEN, slow.phase)
    }

    @Test
    fun `暂时跟丢后恢复_回到跟踪`() {
        val lost = SubjectTracker.update(tracking(1_000L), null, 1_500L)
        val newBox = SubjectBox(0.3f, 0.3f, 0.5f, 0.5f)
        val state = SubjectTracker.update(lost, newBox, 1_800L)
        assertEquals(Phase.TRACKING, state.phase)
        assertEquals(newBox, state.box)
        assertEquals(0, state.missFrames)
        assertEquals("恢复后跟丢起点必须清零，否则下次跟丢会立刻超时", 0L, state.missSinceMs)
    }

    @Test
    fun `彻底丢失后恢复_回到跟踪`() {
        var hidden = tracking(0L)
        hidden = SubjectTracker.update(hidden, null, 1_000L)   // 跟丢起点 = 1000
        hidden = SubjectTracker.update(hidden, null, 4_100L)   // 3100ms → HIDDEN
        assertEquals(Phase.HIDDEN, hidden.phase)
        val state = SubjectTracker.update(hidden, box, 5_000L)
        assertEquals(Phase.TRACKING, state.phase)
        assertEquals(box, state.box)
        assertEquals(0L, state.missSinceMs)
    }

    @Test
    fun `彻底丢失后继续跟丢_保持隐藏并累计计数`() {
        var state = tracking(0L)
        state = SubjectTracker.update(state, null, 1_000L)
        state = SubjectTracker.update(state, null, 4_100L)     // → HIDDEN
        assertEquals(Phase.HIDDEN, state.phase)
        val before = state.missFrames
        state = SubjectTracker.update(state, null, 4_500L)
        assertEquals(Phase.HIDDEN, state.phase)
        assertNull(state.box)
        assertEquals(before + 1, state.missFrames)
    }

    @Test
    fun `容错常量在秒级`() {
        assertTrue(
            "容错时长要够长（太短会闪、太长会留住错误位置）",
            SubjectTracker.LOST_TIMEOUT_MS in 1_000L..10_000L
        )
    }
}
