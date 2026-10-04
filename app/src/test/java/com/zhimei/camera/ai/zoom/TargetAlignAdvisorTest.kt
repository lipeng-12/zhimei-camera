package com.zhimei.camera.ai.zoom

import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import com.zhimei.camera.ai.zoom.TargetAlignAdvisor.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「对准圆圈」判定器的单元测试（2026-10-03，对标 Doka 交互）。
 *
 * 全部为纯函数，JVM 直接跑（不依赖 Android）。
 * 覆盖：距离计算（含宽高比校正）、进入/退出滞回、边界值、与无滞回判定的一致性。
 */
class TargetAlignAdvisorTest {

    /** 构造一个以 (cx, cy) 为中心、边长 size 的框 */
    private fun box(cx: Float, cy: Float, size: Float = 0.1f) =
        SubjectBox(cx - size / 2f, cy - size / 2f, cx + size / 2f, cy + size / 2f)

    // ===== 距离计算 =====

    @Test
    fun `距离_完全重合_为0`() {
        val b = box(0.5f, 0.5f)
        assertEquals(0f, TargetAlignAdvisor.alignDistance(b, b), 1e-6f)
    }

    @Test
    fun `距离_纯横向偏移_等于偏移量`() {
        // 宽高比 1（不做校正）时，横向偏移 0.1 → 距离 0.1
        val cur = box(0.4f, 0.5f)
        val tgt = box(0.5f, 0.5f)
        assertEquals(0.1f, TargetAlignAdvisor.alignDistance(cur, tgt, 1f), 1e-5f)
    }

    @Test
    fun `距离_纵向偏移在竖屏下被放大`() {
        // 画面宽高比 0.5（典型竖屏 1:2）：纵向归一化 0.1 代表的实际长度是横向的 2 倍
        // → 校正后 dy/ar = 0.1/0.5 = 0.2
        val cur = box(0.5f, 0.4f)
        val tgt = box(0.5f, 0.5f)
        assertEquals(0.2f, TargetAlignAdvisor.alignDistance(cur, tgt, 0.5f), 1e-5f)
    }

    @Test
    fun `距离_宽高比非法_按1处理不崩`() {
        val cur = box(0.4f, 0.5f)
        val tgt = box(0.5f, 0.5f)
        // 0 与负数都该退化为 ar=1，而不是产生 NaN/Infinity
        assertEquals(0.1f, TargetAlignAdvisor.alignDistance(cur, tgt, 0f), 1e-5f)
        assertEquals(0.1f, TargetAlignAdvisor.alignDistance(cur, tgt, -3f), 1e-5f)
    }

    @Test
    fun `距离_斜向偏移_勾股关系`() {
        // dx=0.03, dy=0.04 → 0.05
        val cur = box(0.53f, 0.54f)
        val tgt = box(0.50f, 0.50f)
        assertEquals(0.05f, TargetAlignAdvisor.alignDistance(cur, tgt, 1f), 1e-5f)
    }

    // ===== 无滞回判定（stateFor）=====

    @Test
    fun `无滞回_阈值内为已对准_阈值外为未对准`() {
        assertEquals(State.ALIGNED, TargetAlignAdvisor.stateFor(TargetAlignAdvisor.ENTER_RADIUS - 0.001f))
        assertEquals(State.ALIGNED, TargetAlignAdvisor.stateFor(TargetAlignAdvisor.ENTER_RADIUS))
        assertEquals(State.SEARCHING, TargetAlignAdvisor.stateFor(TargetAlignAdvisor.ENTER_RADIUS + 0.001f))
    }

    // ===== 滞回（next）=====

    @Test
    fun `未对准时_进入需严格套准`() {
        // 刚好在进入阈值内 → 进入
        assertEquals(
            State.ALIGNED,
            TargetAlignAdvisor.next(State.SEARCHING, TargetAlignAdvisor.ENTER_RADIUS)
        )
        // 略超进入阈值（但在退出阈值内）→ 仍未对准（滞回：必须先真正套准）
        assertEquals(
            State.SEARCHING,
            TargetAlignAdvisor.next(State.SEARCHING, TargetAlignAdvisor.ENTER_RADIUS + 0.01f)
        )
    }

    @Test
    fun `已对准时_轻微偏出仍保持`() {
        // 偏出但未超退出阈值 → 保持已对准（这条就是"防手抖"的核心）
        assertEquals(
            State.ALIGNED,
            TargetAlignAdvisor.next(State.ALIGNED, TargetAlignAdvisor.EXIT_RADIUS - 0.001f)
        )
        assertEquals(
            State.ALIGNED,
            TargetAlignAdvisor.next(State.ALIGNED, TargetAlignAdvisor.EXIT_RADIUS)
        )
    }

    @Test
    fun `已对准时_明显偏出才脱离`() {
        assertEquals(
            State.SEARCHING,
            TargetAlignAdvisor.next(State.ALIGNED, TargetAlignAdvisor.EXIT_RADIUS + 0.001f)
        )
    }

    @Test
    fun `模糊区内_状态取决于从哪边来_不会抖`() {
        // 把同一个距离喂给两种起始状态，必须得到不同结果 —— 这正是滞回的定义
        val fuzzy = (TargetAlignAdvisor.ENTER_RADIUS + TargetAlignAdvisor.EXIT_RADIUS) / 2f
        assertEquals(State.ALIGNED, TargetAlignAdvisor.next(State.ALIGNED, fuzzy))
        assertEquals(State.SEARCHING, TargetAlignAdvisor.next(State.SEARCHING, fuzzy))
    }

    @Test
    fun `退出阈值必须大于进入阈值_滞回才成立`() {
        // 若两者相等就退化成无滞回；若退出小于进入则会出现"刚进入就被踢出"的振荡
        assertTrue(TargetAlignAdvisor.EXIT_RADIUS > TargetAlignAdvisor.ENTER_RADIUS)
    }

    @Test
    fun `isAligned_只对已对准为真`() {
        assertTrue(TargetAlignAdvisor.isAligned(State.ALIGNED))
        assertFalse(TargetAlignAdvisor.isAligned(State.SEARCHING))
    }

    // ===== 便捷入口一致性 =====

    @Test
    fun `alignDistanceBetween_与alignDistance结果一致`() {
        // 两个入口必须同源，否则调用方换一个入口就会出现"判定变了"
        val cur = box(0.42f, 0.58f)
        val tgt = box(0.50f, 0.50f)
        assertEquals(
            TargetAlignAdvisor.alignDistance(cur, tgt, 0.6f),
            TargetAlignAdvisor.alignDistanceBetween(cur, tgt, 0.6f),
            1e-6f
        )
    }

    // ===== 连续序列（模拟真实取景）=====

    @Test
    fun `由远及近再远离_状态迁移符合预期`() {
        var s = State.SEARCHING
        // 远离：保持未对准
        s = TargetAlignAdvisor.next(s, 0.5f)
        assertEquals(State.SEARCHING, s)
        // 靠近到套准范围内：进入
        s = TargetAlignAdvisor.next(s, 0.05f)
        assertEquals(State.ALIGNED, s)
        // 手抖一下（在退出阈值内）：保持
        s = TargetAlignAdvisor.next(s, 0.08f)
        assertEquals(State.ALIGNED, s)
        // 目标移开较远：脱离
        s = TargetAlignAdvisor.next(s, 0.3f)
        assertEquals(State.SEARCHING, s)
    }

    // ===== ★ 真机回归（2026-10-04）=====

    @Test
    fun `真机实测的那次偏移现在必须判为已对准`() {
        // 数据来源：老表 2026-10-04 录屏的其中一帧（576×1280）。
        // 白点（主体中心）在像素 (245,403)，圆圈（目标锚点）在像素 (185,425)。
        // 这是"自动拉近一次都没触发"的直接现场 —— 修复前它被判为 SEARCHING。
        val ar = 576f / 1280f                       // 竖屏宽高比 → 纵向要做校正
        val cur = box(245f / 576f, 403f / 1280f)     // ≈ (0.4253, 0.3148)
        val tgt = box(185f / 576f, 425f / 1280f)     // ≈ (0.3212, 0.3320)

        val d = TargetAlignAdvisor.alignDistance(cur, tgt, ar)
        assertEquals("复现实测距离应约为 0.111", 0.111f, d, 0.005f)

        assertEquals(
            "修复前测得的 0.111 > 旧 EXIT(0.10) → 永远 SEARCHING；" +
                    "现 ENTER(0.12) 必须把它判为 ALIGNED，否则等于没修",
            State.ALIGNED,
            TargetAlignAdvisor.next(State.SEARCHING, d)
        )
    }

    @Test
    fun `进入阈值必须明显宽于圆圈之外的正常手抖幅度`() {
        // 防回归：阈值不能再被调回"够不着"的水平。
        // 人的手臂持机稳定度大约在短边 3%~8% 之间，门槛若 ≤0.08 就等于要求超人级稳定。
        assertTrue(
            "ENTER_RADIUS=${TargetAlignAdvisor.ENTER_RADIUS} 太小，用户够不着（老表就卡在这）",
            TargetAlignAdvisor.ENTER_RADIUS >= 0.10f
        )
        assertTrue(
            "EXIT_RADIUS 必须明显宽于 ENTER_RADIUS 才有滞回意义",
            TargetAlignAdvisor.EXIT_RADIUS >= TargetAlignAdvisor.ENTER_RADIUS * 1.4f
        )
    }
}
