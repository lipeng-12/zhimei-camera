package com.zhimei.camera.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 方向状态的纯函数单测（M6-02）。
 *
 * [Orientation] 只有两个字段，看起来"简单到不用测"，但它其实是**最容易写错**的一处：
 * "在当前画面上再翻转"并不是简单地把镜像位取反 —— 旋转份数也要反号
 * （数学上 `F·R = R⁻¹·F`）。写错的表现是"先转再翻"和"先翻再转"结果一样，
 * 用户会看到"翻转后画面转到了莫名其妙的方向"，而且因为预览和导出都读同一个状态，
 * 两边会**一起错**，很难从界面上发现。
 */
class OrientationTest {

    @Test
    fun `初始状态是恒等`() {
        assertTrue(Orientation.IDENTITY.isIdentity)
        assertTrue(!Orientation.IDENTITY.swapsAxes)
        assertEquals(0, Orientation.IDENTITY.quarterTurns)
        assertTrue(!Orientation.IDENTITY.mirrored)
    }

    @Test
    fun `右转四次回到原点`() {
        var o = Orientation.IDENTITY
        repeat(4) { o = o.rotatedCw() }
        assertEquals(Orientation.IDENTITY, o)
    }

    @Test
    fun `左转一次等于右转三次`() {
        assertEquals(
            Orientation.IDENTITY.rotatedCw().rotatedCw().rotatedCw(),
            Orientation.IDENTITY.rotatedCcw()
        )
    }

    @Test
    fun `旋转份数恒在0到3之间`() {
        // 防止"累积角度越转越大"（如 360°）这类冗余状态
        var o = Orientation.IDENTITY
        repeat(9) {
            o = if (it % 2 == 0) o.rotatedCw() else o.rotatedCcw()
            assertTrue("quarterTurns=${o.quarterTurns} 越界", o.quarterTurns in 0..3)
        }
    }

    @Test
    fun `翻转两次等于没翻`() {
        // 对**任意**旋转份数都应成立（含镜像位自身）
        for (r in 0..3) {
            for (m in listOf(false, true)) {
                val o = Orientation(r, m)
                assertEquals("r=$r, m=$m", o, o.flippedHorizontal().flippedHorizontal())
            }
        }
    }

    @Test
    fun `先转再翻_与先翻再转_结果不同`() {
        // ★ 本条是这个类存在的意义：若把"翻转"实现成"只取反镜像位"，
        // 这里两个值会相等，测试立刻炸
        val rotateThenFlip = Orientation.IDENTITY.rotatedCw().flippedHorizontal()
        val flipThenRotate = Orientation.IDENTITY.flippedHorizontal().rotatedCw()
        assertTrue(
            "先转再翻($rotateThenFlip) 不应等于 先翻再转($flipThenRotate)",
            rotateThenFlip != flipThenRotate
        )
        // 具体数值对照（由 F·R = R⁻¹·F 推出）
        assertEquals(Orientation(3, true), rotateThenFlip)
        assertEquals(Orientation(1, true), flipThenRotate)
    }

    @Test
    fun `八种状态全部可达且互不重复`() {
        val seen = mutableSetOf<Orientation>()
        val queue = ArrayDeque<Orientation>()
        queue.add(Orientation.IDENTITY)
        seen.add(Orientation.IDENTITY)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            for (next in listOf(cur.rotatedCw(), cur.rotatedCcw(), cur.flippedHorizontal())) {
                if (seen.add(next)) queue.add(next)
            }
        }
        assertEquals("90°旋转+翻转恰有 8 种组合", 8, seen.size)
    }

    @Test
    fun `交换宽高只在90与270度`() {
        for (m in listOf(false, true)) {
            assertTrue(!Orientation(0, m).swapsAxes)
            assertTrue(Orientation(1, m).swapsAxes)
            assertTrue(!Orientation(2, m).swapsAxes)
            assertTrue(Orientation(3, m).swapsAxes)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `非法旋转份数_直接抛异常`() {
        // 宁可启动即崩，也不要带着错误状态去转位图
        Orientation(4, false)
    }
}
