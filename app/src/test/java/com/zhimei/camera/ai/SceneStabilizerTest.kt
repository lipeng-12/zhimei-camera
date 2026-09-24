package com.zhimei.camera.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 场景切换防抖的单元测试（2026-09-24 真机检测 R-1 修复）。
 *
 * 全部为纯函数，JVM 直接跑（不依赖 Android）。
 * 覆盖：首帧采纳、各类振荡序列的过滤、真实切换的确认、候选被打断后的计数复位。
 *
 * ★ 这些用例的**背景是真机实测数据**：4 秒内场景切换 8 次
 * （美食→风景→美食→夜景→未知→美食…），每次都触发一次参数下发，
 * 导致取景画面的白平衡/对焦/饱和度横跳。下面的"抖动序列"用例就是照着实测序列写的。
 */
class SceneStabilizerTest {

    /** 依次喂入若干帧，返回最终**生效**的场景。 */
    private fun stableAfter(vararg candidates: SceneType): SceneType? {
        var state = SceneStabilizer.INITIAL
        candidates.forEach { state = SceneStabilizer.step(state, it) }
        return state.stable
    }

    // ===== 首帧 =====

    @Test
    fun `首帧立即采纳_不让用户白等`() {
        assertEquals(SceneType.FOOD, stableAfter(SceneType.FOOD))
    }

    @Test
    fun `初始状态_stable 为空`() {
        assertNull(SceneStabilizer.INITIAL.stable)
    }

    // ===== 振荡过滤（本次修复的核心）=====

    @Test
    fun `真机实测序列_美食风景美食夜景未知_不会被采纳`() {
        // 照抄真机日志：00:12:08 ~ 00:12:13 那段
        val stable = stableAfter(
            SceneType.FOOD,
            SceneType.LANDSCAPE,
            SceneType.FOOD,
            SceneType.NIGHT,
            SceneType.UNKNOWN,
            SceneType.FOOD,
            SceneType.LANDSCAPE,
            SceneType.UNKNOWN
        )
        assertEquals("振荡期间必须一直保持首帧确认的场景", SceneType.FOOD, stable)
    }

    @Test
    fun `每帧都变_永不切换`() {
        val stable = stableAfter(
            SceneType.LANDSCAPE,
            SceneType.FOOD, SceneType.NIGHT, SceneType.FOOD, SceneType.UNKNOWN
        )
        assertEquals(SceneType.LANDSCAPE, stable)
    }

    @Test
    fun `两帧一周期_永不切换`() {
        // A A B B A A B B …：B 每次只连续出现 2 帧，达不到 CONFIRM_FRAMES
        val stable = stableAfter(
            SceneType.LANDSCAPE, SceneType.LANDSCAPE,
            SceneType.FOOD, SceneType.FOOD,
            SceneType.LANDSCAPE, SceneType.LANDSCAPE,
            SceneType.FOOD, SceneType.FOOD,
            SceneType.LANDSCAPE, SceneType.LANDSCAPE
        )
        assertEquals(SceneType.LANDSCAPE, stable)
    }

    // ===== 真实切换 =====

    @Test
    fun `连续3帧一致_才确认切换`() {
        var state = SceneStabilizer.INITIAL
        state = SceneStabilizer.step(state, SceneType.LANDSCAPE)
        assertEquals(SceneType.LANDSCAPE, state.stable)

        // 第 1 帧候选：还不该切
        state = SceneStabilizer.step(state, SceneType.FOOD)
        assertEquals("只出现 1 帧不能切", SceneType.LANDSCAPE, state.stable)

        // 第 2 帧候选：仍不该切
        state = SceneStabilizer.step(state, SceneType.FOOD)
        assertEquals("只出现 2 帧不能切", SceneType.LANDSCAPE, state.stable)

        // 第 3 帧候选：确认
        state = SceneStabilizer.step(state, SceneType.FOOD)
        assertEquals("连续 3 帧应确认切换", SceneType.FOOD, state.stable)
    }

    @Test
    fun `确认切换后_pending 已清空`() {
        var state = SceneStabilizer.INITIAL
        repeat(SceneStabilizer.CONFIRM_FRAMES) { state = SceneStabilizer.step(state, SceneType.NIGHT) }
        assertEquals(SceneType.NIGHT, state.stable)
        assertNull("确认后不应留下候选", state.pending)
        assertEquals(0, state.pendingCount)
    }

    // ===== 候选被打断 =====

    @Test
    fun `候选被别的场景打断_计数清零`() {
        var state = SceneStabilizer.INITIAL
        state = SceneStabilizer.step(state, SceneType.LANDSCAPE)

        state = SceneStabilizer.step(state, SceneType.FOOD)      // 候选 FOOD（1）
        assertEquals(1, state.pendingCount)
        state = SceneStabilizer.step(state, SceneType.FOOD)      // 候选 FOOD（2）
        assertEquals(2, state.pendingCount)

        state = SceneStabilizer.step(state, SceneType.NIGHT)     // 换人了 → 从 1 重新开始
        assertEquals("候选换人必须重新计数", 1, state.pendingCount)
        assertEquals(SceneType.NIGHT, state.pending)
        assertEquals("稳定场景不受候选影响", SceneType.LANDSCAPE, state.stable)
    }

    @Test
    fun `中途回到稳定场景_撤销候选`() {
        var state = SceneStabilizer.INITIAL
        state = SceneStabilizer.step(state, SceneType.LANDSCAPE)
        state = SceneStabilizer.step(state, SceneType.FOOD)
        state = SceneStabilizer.step(state, SceneType.FOOD)

        state = SceneStabilizer.step(state, SceneType.LANDSCAPE)  // 变回来了
        assertNull("回到稳定场景应撤销候选", state.pending)
        assertEquals(0, state.pendingCount)
        assertEquals(SceneType.LANDSCAPE, state.stable)
    }

    // ===== UNKNOWN 一视同仁 =====

    @Test
    fun `UNKNOWN 也参与防抖_不会一闪而过`() {
        var state = SceneStabilizer.INITIAL
        state = SceneStabilizer.step(state, SceneType.FOOD)

        state = SceneStabilizer.step(state, SceneType.UNKNOWN)
        assertEquals("未知只出现 1 帧不能切", SceneType.FOOD, state.stable)

        state = SceneStabilizer.step(state, SceneType.UNKNOWN)
        state = SceneStabilizer.step(state, SceneType.UNKNOWN)
        assertEquals("未知连续 3 帧应确认", SceneType.UNKNOWN, state.stable)
    }

    @Test
    fun `确认帧数常量符合预期`() {
        // 3 帧 × 500ms 分析间隔 ≈ 1.5s。改动前请同步更新文档里的"1.5 秒"说明。
        assertEquals(3, SceneStabilizer.CONFIRM_FRAMES)
    }

    // ===== 稳定场景的置信度（供 UI 展示，避免标签与置信度错位）=====

    @Test
    fun `稳定场景置信度_首帧记录`() {
        val state = SceneStabilizer.step(SceneStabilizer.INITIAL, SceneType.LANDSCAPE, 0.6f)
        assertEquals(0.6f, state.stableConfidence, 1e-5f)
    }

    @Test
    fun `稳定场景置信度_抖动期间不被候选改写`() {
        var state = SceneStabilizer.step(SceneStabilizer.INITIAL, SceneType.LANDSCAPE, 0.6f)
        state = SceneStabilizer.step(state, SceneType.FOOD, 0.9f)
        assertEquals(
            "候选未确认时，稳定场景的置信度不该被换成候选那一帧的",
            0.6f, state.stableConfidence, 1e-5f
        )
    }

    @Test
    fun `稳定场景置信度_确认切换后才更新`() {
        var state = SceneStabilizer.step(SceneStabilizer.INITIAL, SceneType.LANDSCAPE, 0.6f)
        repeat(SceneStabilizer.CONFIRM_FRAMES) {
            state = SceneStabilizer.step(state, SceneType.FOOD, 0.9f)
        }
        assertEquals(SceneType.FOOD, state.stable)
        assertEquals(0.9f, state.stableConfidence, 1e-5f)
    }
}
