package com.zhimei.camera.ai.composition

import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * [GuideSmoother] 的单元测试（引导标记的时间驱动缓动）。
 *
 * 这个类是为老表的原话写的：
 * > "引导时的帧率还是不好，它引导时还是一卡一卡的，没有图片中丝滑"
 *
 * 要钉住的三条：
 * 1. **首帧直接对齐** —— 不能出现"白点从屏幕角落飘过来"的开场动画
 * 2. **帧率无关** —— 同样经过 100ms，无论是 3 帧还是 6 帧，推进的比例必须一样
 *    （这是它相对"每帧乘个系数"的唯一优势，也是最容易被写错的地方）
 * 3. **收敛且不越界** —— 反复推进必须收敛到目标，不能冲过头、也不能永远差一点
 */
class GuideSmootherTest {

    private fun box(l: Float, t: Float, r: Float, b: Float) = SubjectBox(l, t, r, b)

    private fun assertBoxEquals(msg: String, expected: SubjectBox, actual: SubjectBox) {
        val eps = 1e-4f
        assertEquals("$msg left", expected.left, actual.left, eps)
        assertEquals("$msg top", expected.top, actual.top, eps)
        assertEquals("$msg right", expected.right, actual.right, eps)
        assertEquals("$msg bottom", expected.bottom, actual.bottom, eps)
    }

    // ===== 首帧 =====

    @Test
    fun `第一帧直接对齐到目标_不飘`() {
        val target = box(0.4f, 0.4f, 0.6f, 0.6f)
        assertBoxEquals("无历史时应直接落到目标", target, GuideSmoother.step(null, target, dtMs = 0f))
        // 即便给了很大的 dt，也不该"从别处飘过来"（prev 为 null 就是没有历史）
        assertBoxEquals("无历史时 dt 不影响", target, GuideSmoother.step(null, target, dtMs = 999f))
    }

    @Test
    fun `dt 为 0 时原地不动`() {
        val prev = box(0f, 0f, 0.2f, 0.2f)
        val target = box(0.8f, 0.8f, 1f, 1f)
        assertBoxEquals("dt=0 不该推进", prev, GuideSmoother.step(prev, target, dtMs = 0f))
        assertBoxEquals("负 dt（时钟回拨）也不该推进", prev, GuideSmoother.step(prev, target, dtMs = -5f))
    }

    // ===== 帧率无关（★ 这个类存在的唯一理由）=====

    @Test
    fun `同样的时间_分成几帧推进结果一致`() {
        val start = box(0f, 0f, 0.1f, 0.1f)
        val target = box(0.9f, 0.9f, 1f, 1f)

        // 路线 A：一次推进 100ms
        val once = GuideSmoother.step(start, target, dtMs = 100f)

        // 路线 B：分 4 次、每次 25ms（模拟高帧率）
        var acc = start
        repeat(4) { acc = GuideSmoother.step(acc, target, dtMs = 25f) }

        // 路线 C：分 2 次、每次 50ms（模拟低帧率）
        var acc2 = start
        repeat(2) { acc2 = GuideSmoother.step(acc2, target, dtMs = 50f) }

        // 指数缓动在数学上是"可分的"：e^-(a+b) = e^-a * e^-b
        assertBoxEquals("4×25ms 应与 1×100ms 等价", once, acc)
        assertBoxEquals("2×50ms 应与 1×100ms 等价", once, acc2)
    }

    @Test
    fun `每帧固定系数的写法会随帧率漂移_本实现不会`() {
        // 反例演示：同样的 100ms，按"每帧乘 0.65"推进 6 帧（60fps）与 3 帧（30fps）差很多。
        // 这条不是测本类，而是把"为什么必须时间驱动"钉成可执行的说明。
        val start = box(0f, 0f, 0.1f, 0.1f)
        val target = box(1f, 1f, 1.1f, 1.1f)

        fun fixedStep(frameCount: Int): Float {
            var v = start.left
            repeat(frameCount) { v = v * 0.65f + target.left * 0.35f }
            return v
        }
        val sixFrames = fixedStep(6)
        val threeFrames = fixedStep(3)
        assertTrue(
            "固定系数写法下 6 帧与 3 帧差距明显（说明它确实依赖帧率）：$sixFrames vs $threeFrames",
            abs(sixFrames - threeFrames) > 0.1f
        )

        // 本实现：按时间推进，两者一致
        var a = start
        repeat(6) { a = GuideSmoother.step(a, target, dtMs = 100f / 6f) }
        var b = start
        repeat(3) { b = GuideSmoother.step(b, target, dtMs = 100f / 3f) }
        assertTrue(
            "本实现按时间推进，帧数不同结果应当一致：${a.left} vs ${b.left}",
            abs(a.left - b.left) < 1e-3f
        )
    }

    // ===== dt 上限 =====

    @Test
    fun `超长间隔被夹住_不会突然瞬移`() {
        val start = box(0f, 0f, 0.1f, 0.1f)
        val target = box(1f, 1f, 1.1f, 1.1f)

        val huge = GuideSmoother.step(start, target, dtMs = 10_000f)
        val capped = GuideSmoother.step(start, target, dtMs = GuideSmoother.MAX_STEP_MS)

        assertBoxEquals("超长 dt 应等同于被夹到上限", capped, huge)
        assertNotEquals("但仍不能一步到位（那就不叫平滑了）", target.left, huge.left)
    }

    // ===== 收敛 =====

    @Test
    fun `反复推进会收敛到目标`() {
        val target = box(0.8f, 0.8f, 0.9f, 0.9f)
        var cur = box(0f, 0f, 0.1f, 0.1f)
        // 60fps 推进 1 秒
        repeat(60) { cur = GuideSmoother.step(cur, target, dtMs = 16.7f) }
        assertBoxEquals("1 秒后应当基本贴合目标", target, cur)
    }

    @Test
    fun `单帧只走一小步_不会冲过头`() {
        val start = box(0f, 0f, 0.1f, 0.1f)
        val target = box(0.5f, 0.5f, 0.6f, 0.6f)
        val after = GuideSmoother.step(start, target, dtMs = 16f)
        assertTrue("必须朝目标走：${after.left} > ${start.left}", after.left > start.left)
        assertTrue("不能越过目标：${after.left} <= ${target.left}", after.left <= target.left)
    }

    @Test
    fun `tau 越大越慢`() {
        val start = box(0f, 0f, 0.1f, 0.1f)
        val target = box(1f, 1f, 1.1f, 1.1f)
        val fast = GuideSmoother.step(start, target, dtMs = 50f, tauMs = 40f)
        val slow = GuideSmoother.step(start, target, dtMs = 50f, tauMs = 250f)
        assertTrue("τ 小的应走得更远：${fast.left} vs ${slow.left}", fast.left > slow.left)
    }

    @Test
    fun `tau 非法时回落到默认值`() {
        val start = box(0f, 0f, 0.1f, 0.1f)
        val target = box(1f, 1f, 1.1f, 1.1f)
        val zero = GuideSmoother.step(start, target, dtMs = 50f, tauMs = 0f)
        val def = GuideSmoother.step(start, target, dtMs = 50f, tauMs = GuideSmoother.DEFAULT_TAU_MS)
        assertBoxEquals("tau=0 应回落默认（避免除零）", def, zero)
    }

    // ===== 常量自洽 =====

    @Test
    fun `常量自洽`() {
        assertTrue("τ 必须为正", GuideSmoother.DEFAULT_TAU_MS > 0f)
        assertTrue(
            "上限必须比一帧长（否则 dt 夹了等于没夹，30fps 的一帧就 33ms）",
            GuideSmoother.MAX_STEP_MS >= 33f
        )
        assertTrue(
            "上限也不能太大，否则等于没有限制",
            GuideSmoother.MAX_STEP_MS <= 200f
        )
    }
}
