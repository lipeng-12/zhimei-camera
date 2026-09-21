package com.zhimei.camera.beauty

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 美颜掩码权重的纯函数单测（M6-04）。
 *
 * ## 为什么这批测试重要
 * 美颜的观感全押在"权重"上：权重判宽了 → 背景/头发一起糊；判窄了 → 脸没被处理；
 * 用硬阈值 → 皮肤与背景之间出现一圈可见的"美颜边界"（比不美颜更难看）。
 * 这些都不是靠肉眼在真机上试能快速定位的，所以把每条性质都用断言钉住。
 */
class BeautyMaskTest {

    // ===================== 梯形权重 =====================

    @Test
    fun `区间内为满权重`() {
        assertEquals(1f, BeautyMask.rangeWeight(100f, 80f, 120f, 20f), 1e-6f)
        assertEquals(1f, BeautyMask.rangeWeight(80f, 80f, 120f, 20f), 1e-6f)
        assertEquals(1f, BeautyMask.rangeWeight(120f, 80f, 120f, 20f), 1e-6f)
    }

    @Test
    fun `斜坡中点约为一半_边界外为0`() {
        // lo=80, margin=20 → 60 处应为 0，70 处应为 0.5
        assertEquals(0f, BeautyMask.rangeWeight(60f, 80f, 120f, 20f), 1e-6f)
        assertEquals(0.5f, BeautyMask.rangeWeight(70f, 80f, 120f, 20f), 1e-6f)
        // hi=120, margin=20 → 140 处为 0，130 处为 0.5
        assertEquals(0.5f, BeautyMask.rangeWeight(130f, 80f, 120f, 20f), 1e-6f)
        assertEquals(0f, BeautyMask.rangeWeight(140f, 80f, 120f, 20f), 1e-6f)
        assertEquals(0f, BeautyMask.rangeWeight(-100f, 80f, 120f, 20f), 1e-6f)
    }

    @Test
    fun `margin为0时退化为硬阈值`() {
        assertEquals(1f, BeautyMask.rangeWeight(100f, 80f, 120f, 0f), 1e-6f)
        assertEquals(0f, BeautyMask.rangeWeight(79.9f, 80f, 120f, 0f), 1e-6f)
    }

    @Test
    fun `权重先升后降_峰值在区间内`() {
        // 梯形：左侧斜坡上升 → 区间内恒 1 → 右侧斜坡下降。
        // ★ 这条同时守住两件事：**上升段不会越过 1**、**区间内不会提前衰减**
        //   （后者若发生，等于把皮肤中心也当成"边缘"处理，磨皮会变得不均匀）
        var prev = -1f
        var v = 0f
        while (v <= 60f) {
            val w = BeautyMask.rangeWeight(v, 60f, 140f, 20f)
            assertTrue("上升段 v=$v 出现回退（$prev → $w）", w >= prev - 1e-6f)
            prev = w
            v += 1f
        }
        var peaked = 1f
        v = 140f
        while (v <= 200f) {
            val w = BeautyMask.rangeWeight(v, 60f, 140f, 20f)
            assertTrue("下降段 v=$v 出现回升（$peaked → $w）", w <= peaked + 1e-6f)
            peaked = w
            v += 1f
        }
        // 区间内部（去掉两侧斜坡）必须恒为满权重
        for (inside in 60..140) {
            assertEquals("区间内 v=$inside 被衰减", 1f, BeautyMask.rangeWeight(inside.toFloat(), 60f, 140f, 20f), 1e-6f)
        }
    }

    // ===================== 肤色判定 =====================

    @Test
    fun `典型肤色_满权重`() {
        // 常见东亚肤色（暖调中间调）
        assertEquals(1f, BeautyMask.skinWeight(200, 160, 140), 1e-3f)
    }

    @Test
    fun `蓝绿背景_零权重`() {
        // 天空/水（偏蓝）与草地（偏绿）都不该被美颜
        assertEquals(0f, BeautyMask.skinWeight(80, 120, 200), 1e-3f)
        assertEquals(0f, BeautyMask.skinWeight(80, 180, 80), 1e-3f)
    }

    @Test
    fun `纯黑像素_权重接近0`() {
        assertTrue("纯黑不应被当皮肤", BeautyMask.skinWeight(0, 0, 0) < 1e-3f)
    }

    @Test
    fun `很暗的棕黑_权重明显偏低`() {
        // 头发/阴影：色度可能落在肤色区间，但亮度门槛要把它压下去
        assertTrue(
            "暗部像素权重偏高: ${BeautyMask.skinWeight(20, 15, 12)}",
            BeautyMask.skinWeight(20, 15, 12) < 0.25f
        )
    }

    @Test
    fun `白与灰_只有中等权重`() {
        // ★ 记录一个已知特性：Cb/Cr 肤色判定的边界恰好贴着中性灰，
        //   所以白/灰会拿到中等权重（不是 0，也不该是 1）。
        //   这对磨皮无害（纯色区域模糊前后不变），对美白也无害
        //   —— 因为提亮曲线在亮部几乎不动作（见 BeautyToneTest 的"拒绝假白"断言）。
        val white = BeautyMask.skinWeight(255, 255, 255)
        assertTrue("白色权重应处于中等区间（实际 $white）", white in 0.4f..0.85f)
    }

    @Test
    fun `权重恒在0到1之间`() {
        val steps = listOf(0, 30, 60, 90, 120, 150, 180, 210, 240, 255)
        for (r in steps) for (g in steps) for (b in steps) {
            val w = BeautyMask.skinWeight(r, g, b)
            assertTrue("($r,$g,$b) → $w 越界", w in 0f..1f)
        }
    }

    @Test
    fun `肤色到非肤色是平滑过渡_没有硬边`() {
        // 固定 r,g，让 b 从 0 扫到 255：权重不能出现跳变，
        // 否则皮肤与背景交界处会留下一圈可见的"美颜边界"
        var prev = BeautyMask.skinWeight(200, 160, 0)
        var maxJump = 0f
        for (b in 1..255) {
            val w = BeautyMask.skinWeight(200, 160, b)
            maxJump = maxOf(maxJump, abs(w - prev))
            prev = w
        }
        assertTrue("相邻步进最大跳变 $maxJump 过大，说明是硬阈值", maxJump < 0.1f)
    }

    // ===================== 边缘保护 =====================

    @Test
    fun `平坦区域_满权重`() {
        assertEquals(1f, BeautyMask.edgeGuard(128f, 128f), 1e-6f)
        assertEquals(1f, BeautyMask.edgeGuard(128f, 134f), 1e-6f)
    }

    @Test
    fun `强边缘_零权重`() {
        // 眼睛/唇线/发丝：模糊前后差很大，必须完全保留原样
        assertEquals(0f, BeautyMask.edgeGuard(60f, 200f), 1e-6f)
        assertEquals(0f, BeautyMask.edgeGuard(200f, 100f), 1e-6f)
    }

    @Test
    fun `差异越大_权重越小`() {
        var prev = 2f
        for (diff in 0..60) {
            val w = BeautyMask.edgeGuard(100f, 100f + diff)
            assertTrue("diff=$diff 权重未随差异减小（$prev → $w）", w <= prev + 1e-6f)
            prev = w
        }
    }

    @Test
    fun `边缘权重与比较顺序无关`() {
        assertEquals(
            BeautyMask.edgeGuard(80f, 160f),
            BeautyMask.edgeGuard(160f, 80f),
            1e-6f
        )
    }

    // ===================== 亮度 =====================

    @Test
    fun `亮度按601加权`() {
        assertEquals(255f, BeautyMask.luma(255, 255, 255), 1e-3f)
        assertEquals(0f, BeautyMask.luma(0, 0, 0), 1e-3f)
        // 绿色的权重最高、蓝色最低（人眼特性）
        assertTrue(BeautyMask.luma(0, 255, 0) > BeautyMask.luma(255, 0, 0))
        assertTrue(BeautyMask.luma(255, 0, 0) > BeautyMask.luma(0, 0, 255))
    }
}
