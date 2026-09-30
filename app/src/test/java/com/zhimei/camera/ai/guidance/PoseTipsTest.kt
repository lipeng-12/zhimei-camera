package com.zhimei.camera.ai.guidance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 人像姿势小贴士库单元测试（2026-09-30）。
 */
class PoseTipsTest {

    @Test
    fun `pick按序号取且循环`() {
        assertEquals(PoseTips.TIPS[0], PoseTips.pick(0))
        assertEquals(PoseTips.TIPS[1], PoseTips.pick(1))
        assertEquals(PoseTips.TIPS[0], PoseTips.pick(PoseTips.TIPS.size))
    }

    @Test
    fun `负数序号安全_取最后一条`() {
        assertEquals(PoseTips.TIPS.last(), PoseTips.pick(-1))
    }

    @Test
    fun `isPoseTip能识别贴士文案`() {
        assertTrue(PoseTips.isPoseTip(PoseTips.TIPS[0]))
    }

    @Test
    fun `isPoseTip对非贴士与null返回false`() {
        assertFalse(PoseTips.isPoseTip("向右移一点"))
        assertFalse(PoseTips.isPoseTip(null))
    }

    @Test
    fun `贴士库非空且无重复`() {
        assertTrue(PoseTips.TIPS.isNotEmpty())
        assertEquals(PoseTips.TIPS.size, PoseTips.TIPS.toSet().size)
    }
}
