package com.zhimei.camera.ai.composition

import com.zhimei.camera.ai.composition.HoldSteadyTrigger.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「举稳即自动选优」触发器的单元测试（2026-10-03，对标 Doka「请保持手机不动」）。
 *
 * 纯状态机，JVM 直接跑（不依赖 Android）。
 * 覆盖：必须"持续"稳定、同一轮只触发一次、失稳复位、剩余时间、显式复位。
 */
class HoldSteadyTriggerTest {

    private val hold = 1500L

    private fun trigger() = HoldSteadyTrigger(hold)

    // ===== 基本推进 =====

    @Test
    fun `刚开始对准_进入计时`() {
        val t = trigger()
        assertEquals(Action.COUNTING, t.update(aligned = true, nowMs = 0L))
        assertTrue(t.isCounting())
    }

    @Test
    fun `对准未满时长_继续计时`() {
        val t = trigger()
        t.update(aligned = true, nowMs = 0L)
        assertEquals(Action.COUNTING, t.update(aligned = true, nowMs = 1000L))
        assertTrue(t.isCounting())
    }

    @Test
    fun `对准满时长_触发`() {
        val t = trigger()
        t.update(aligned = true, nowMs = 0L)
        assertEquals(Action.TRIGGERED, t.update(aligned = true, nowMs = hold))
        assertFalse("触发后不再计时", t.isCounting())
    }

    @Test
    fun `刚好差一毫秒_不触发`() {
        val t = trigger()
        t.update(aligned = true, nowMs = 0L)
        assertEquals(Action.COUNTING, t.update(aligned = true, nowMs = hold - 1))
    }

    @Test
    fun `未对准_无事发生`() {
        val t = trigger()
        assertEquals(Action.IDLE, t.update(aligned = false, nowMs = 0L))
        assertFalse(t.isCounting())
    }

    // ===== 规则①：必须"持续"稳定 =====

    @Test
    fun `中途失稳_计时清零重来`() {
        val t = trigger()
        t.update(aligned = true, nowMs = 0L)
        t.update(aligned = true, nowMs = 1000L)
        // 用户动了一下 → 脱离对准
        assertEquals(Action.ABORTED, t.update(aligned = false, nowMs = 1100L))
        // 重新对准，计时从这一刻算起（而不是接着之前的 1000ms）
        assertEquals(Action.COUNTING, t.update(aligned = true, nowMs = 1200L))
        // 从 1200 起算，到 2400 才满 1500ms
        assertEquals(Action.COUNTING, t.update(aligned = true, nowMs = 2400L))
        assertEquals(Action.TRIGGERED, t.update(aligned = true, nowMs = 2700L))
    }

    @Test
    fun `中途失稳后_按原起点算也不会误触发`() {
        val t = trigger()
        t.update(aligned = true, nowMs = 0L)
        t.update(aligned = false, nowMs = 500L)
        t.update(aligned = true, nowMs = 1000L)
        // 若错误地沿用 0 起点，此时 1600 > 1500 会误触发；正确应是 COUNTING
        assertEquals(Action.COUNTING, t.update(aligned = true, nowMs = 1600L))
    }

    // ===== 规则②：同一轮只触发一次 =====

    @Test
    fun `触发后保持对准_不再重复触发`() {
        val t = trigger()
        t.update(aligned = true, nowMs = 0L)
        assertEquals(Action.TRIGGERED, t.update(aligned = true, nowMs = hold))
        // 继续对准：不应再触发（否则就是连环出片）
        assertEquals(Action.IDLE, t.update(aligned = true, nowMs = hold + 5000L))
        assertEquals(Action.IDLE, t.update(aligned = true, nowMs = hold + 10000L))
    }

    @Test
    fun `触发后必须先失稳_才能再次触发`() {
        val t = trigger()
        t.update(aligned = true, nowMs = 0L)
        assertEquals(Action.TRIGGERED, t.update(aligned = true, nowMs = hold))
        // 失稳复位
        t.update(aligned = false, nowMs = hold + 100L)
        // 重新对准并稳住 → 可以再次触发
        assertEquals(Action.COUNTING, t.update(aligned = true, nowMs = hold + 200L))
        assertEquals(Action.TRIGGERED, t.update(aligned = true, nowMs = hold + 200L + hold))
    }

    // ===== 剩余时间 =====

    @Test
    fun `未计时时剩余为负一`() {
        assertEquals(-1L, trigger().remainingMs(nowMs = 0L))
    }

    @Test
    fun `计时中剩余时间递减`() {
        val t = trigger()
        t.update(aligned = true, nowMs = 0L)
        assertEquals(hold, t.remainingMs(nowMs = 0L))
        assertEquals(hold - 500L, t.remainingMs(nowMs = 500L))
    }

    @Test
    fun `已触发后剩余为负一`() {
        val t = trigger()
        t.update(aligned = true, nowMs = 0L)
        t.update(aligned = true, nowMs = hold)
        assertEquals(-1L, t.remainingMs(nowMs = hold + 100L))
    }

    @Test
    fun `剩余时间不会为负`() {
        val t = trigger()
        t.update(aligned = true, nowMs = 0L)
        // 超时但尚未调用 update 推进（调用方可能先读剩余再推进）
        assertEquals(0L, t.remainingMs(nowMs = hold + 10000L))
    }

    // ===== 显式复位 =====

    @Test
    fun `reset_清空全部状态`() {
        val t = trigger()
        t.update(aligned = true, nowMs = 0L)
        t.update(aligned = true, nowMs = hold)
        t.reset()
        assertFalse(t.isCounting())
        // 复位后即使还没失稳，也能重新走一轮（这是"关闭开关"路径需要的语义）
        assertEquals(Action.COUNTING, t.update(aligned = true, nowMs = hold + 200L))
    }

    // ===== 单位语义 =====

    @Test
    fun `默认时长约15秒_与收三帧的节奏匹配`() {
        // 目标 3 帧、分析间隔 500ms ≈ 1.5 秒；触发器默认值应与此一致
        assertEquals(1500L, HoldSteadyTrigger.DEFAULT_HOLD_MS)
    }
}
