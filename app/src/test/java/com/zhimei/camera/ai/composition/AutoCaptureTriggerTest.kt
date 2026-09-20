package com.zhimei.camera.ai.composition

import com.zhimei.camera.ai.composition.AutoCaptureTrigger.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 构图就绪自动拍摄触发器单测（M5-05）。
 *
 * 这类"跟时间有关"的逻辑最容易出两类问题：**误触发**（没稳就拍 / 连拍）与
 * **漏触发**（明明稳了却不拍）。所以断言集中于：持续时间、中途中断、以及"每轮只拍一次"。
 */
class AutoCaptureTriggerTest {

    private val hold = 3000L

    private fun trigger() = AutoCaptureTrigger(hold)

    // ===== 基本流程 =====

    @Test
    fun `未锁定_无动作`() {
        val t = trigger()
        assertEquals(Action.IDLE, t.update(locked = false, nowMs = 1000L))
        assertEquals(-1L, t.remainingMs(1000L))
        assertFalse(t.isCounting())
    }

    @Test
    fun `刚锁定_进入计时且剩余为满时长`() {
        val t = trigger()
        assertEquals(Action.COUNTING, t.update(locked = true, nowMs = 1000L))
        assertTrue(t.isCounting())
        assertEquals(hold, t.remainingMs(1000L))
    }

    @Test
    fun `未满时长_持续计时`() {
        val t = trigger()
        t.update(locked = true, nowMs = 1000L)
        assertEquals(Action.COUNTING, t.update(locked = true, nowMs = 2500L))
        assertEquals(1500L, t.remainingMs(2500L))
    }

    @Test
    fun `正好满时长_触发一次`() {
        val t = trigger()
        t.update(locked = true, nowMs = 1000L)
        assertEquals(Action.TRIGGERED, t.update(locked = true, nowMs = 1000L + hold))
    }

    @Test
    fun `超过时长_仍按触发处理`() {
        val t = trigger()
        t.update(locked = true, nowMs = 1000L)
        assertEquals(Action.TRIGGERED, t.update(locked = true, nowMs = 1000L + hold + 5000L))
    }

    @Test
    fun `触发后继续锁定_不再重复触发（防连拍）`() {
        val t = trigger()
        t.update(locked = true, nowMs = 0L)
        assertEquals(Action.TRIGGERED, t.update(locked = true, nowMs = hold))
        // 之后每帧都还锁定 —— 必须一直是 IDLE，否则会连拍
        for (step in 1..10) {
            assertEquals(
                "第 $step 帧不应再次触发",
                Action.IDLE,
                t.update(locked = true, nowMs = hold + step * 500L)
            )
        }
    }

    @Test
    fun `触发后解锁_可再次触发`() {
        val t = trigger()
        t.update(locked = true, nowMs = 0L)
        assertEquals(Action.TRIGGERED, t.update(locked = true, nowMs = hold))
        // 解锁
        assertEquals(Action.IDLE, t.update(locked = false, nowMs = hold + 500L))
        // 重新锁定 → 重新计时 → 再次触发
        assertEquals(Action.COUNTING, t.update(locked = true, nowMs = hold + 1000L))
        assertEquals(Action.TRIGGERED, t.update(locked = true, nowMs = hold + 1000L + hold))
    }

    // ===== 中断 =====

    @Test
    fun `计时中解锁_返回ABORTED并复位`() {
        val t = trigger()
        t.update(locked = true, nowMs = 1000L)
        assertEquals(Action.ABORTED, t.update(locked = false, nowMs = 2000L))
        assertFalse(t.isCounting())
        assertEquals(-1L, t.remainingMs(2000L))
    }

    @Test
    fun `中途解锁_重新锁定后需重新等满`() {
        val t = trigger()
        t.update(locked = true, nowMs = 0L)
        // 快到 3 秒时脱锁（模拟手晃了一下）
        assertEquals(Action.ABORTED, t.update(locked = false, nowMs = 2900L))
        // 重新锁定：从零开始
        assertEquals(Action.COUNTING, t.update(locked = true, nowMs = 3000L))
        assertEquals(hold, t.remainingMs(3000L))
        // 若按"累计"算，此刻本该触发；按"连续"算则不该
        assertEquals(Action.COUNTING, t.update(locked = true, nowMs = 5900L))
        assertEquals(Action.TRIGGERED, t.update(locked = true, nowMs = 6000L))
    }

    @Test
    fun `未计时时解锁_返回IDLE而非ABORTED`() {
        val t = trigger()
        assertEquals(Action.IDLE, t.update(locked = false, nowMs = 100L))
    }

    // ===== 复位 =====

    @Test
    fun `reset_清空计时与已发状态`() {
        val t = trigger()
        t.update(locked = true, nowMs = 0L)
        t.update(locked = true, nowMs = hold)
        t.reset()
        assertFalse(t.isCounting())
        // 复位后重新锁定应能正常计时
        assertEquals(Action.COUNTING, t.update(locked = true, nowMs = 10000L))
        assertEquals(Action.TRIGGERED, t.update(locked = true, nowMs = 10000L + hold))
    }

    // ===== 可配置时长 =====

    @Test
    fun `自定义时长_按传入值判定`() {
        val t = AutoCaptureTrigger(holdMs = 500L)
        t.update(locked = true, nowMs = 0L)
        assertEquals(Action.COUNTING, t.update(locked = true, nowMs = 400L))
        assertEquals(Action.TRIGGERED, t.update(locked = true, nowMs = 500L))
    }

    @Test
    fun `默认时长为3秒`() {
        assertEquals(3000L, AutoCaptureTrigger.DEFAULT_HOLD_MS)
    }

    // ===== 剩余时间显示 =====

    @Test
    fun `剩余时间_不为负`() {
        val t = trigger()
        t.update(locked = true, nowMs = 1000L)
        // 已超时但尚未判定触发时，剩余不应为负
        assertEquals(0L, t.remainingMs(1000L + hold + 1000L))
    }

    @Test
    fun `已触发时_剩余为-1`() {
        val t = trigger()
        t.update(locked = true, nowMs = 0L)
        t.update(locked = true, nowMs = hold)
        assertEquals(-1L, t.remainingMs(hold + 100L))
    }
}
