package com.zhimei.camera.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 水印渲染（M7-02）纯函数单测。
 *
 * 重点守住两件事：
 * 1. **与分辨率无关** —— 换尺寸后水印的视觉大小不能变（比例恒定）；
 * 2. **绝不越界** —— 再长的自定义文字也不能把水印画出画面外。
 */
class WatermarkRendererTest {

    private fun assertNear(expected: Float, actual: Float, delta: Float = 1e-4f, msg: String = "") {
        assertTrue("$msg（期望 $expected，实际 $actual）", abs(expected - actual) <= delta)
    }

    // ===== 文字解析 =====

    @Test
    fun `文字_自定义优先于兜底`() {
        assertEquals("老表", WatermarkRenderer.resolveText("老表", "Redmi 22041211AC"))
    }

    @Test
    fun `文字_自定义为空_退回兜底`() {
        assertEquals("Redmi", WatermarkRenderer.resolveText("", "Redmi"))
        assertEquals("Redmi", WatermarkRenderer.resolveText(null, "Redmi"))
        assertEquals("Redmi", WatermarkRenderer.resolveText("   ", "Redmi"))
    }

    @Test
    fun `文字_自定义两端空白被裁掉`() {
        assertEquals("老表", WatermarkRenderer.resolveText("  老表  ", "Redmi"))
    }

    @Test
    fun `文字_两者都为空_返回空串`() {
        assertEquals("", WatermarkRenderer.resolveText(null, ""))
        assertEquals("", WatermarkRenderer.resolveText("  ", "   "))
    }

    // ===== 与分辨率无关 =====

    @Test
    fun `字号_与分辨率无关_短边比恒定`() {
        // 12MP（4000x3000，短边 3000）与 3MP（1000x750，短边 750）→ 短边差 4 倍
        val big = WatermarkRenderer.fontSizePx(4000, 3000)
        val small = WatermarkRenderer.fontSizePx(1000, 750)
        assertNear(4f, big / small, delta = 0.01f, msg = "字号应与短边成正比")
    }

    @Test
    fun `字号_横竖构图同短边应同字号`() {
        val landscape = WatermarkRenderer.fontSizePx(4000, 3000)
        val portrait = WatermarkRenderer.fontSizePx(3000, 4000)
        assertNear(landscape, portrait, delta = 0.01f, msg = "短边相同则字号应相同")
    }

    @Test
    fun `字号_极小图_不低于下限`() {
        val size = WatermarkRenderer.fontSizePx(100, 80)
        assertTrue("字号应不小于下限（实际 $size）", size >= WatermarkRenderer.MIN_FONT_PX)
    }

    @Test
    fun `边距_与短边成比例`() {
        val big = WatermarkRenderer.marginPx(4000, 3000)
        val small = WatermarkRenderer.marginPx(1000, 750)
        assertNear(4f, big / small, delta = 0.02f, msg = "边距应与短边成正比")
    }

    @Test
    fun `最大文字宽度_按图宽取比例`() {
        assertNear(2200f, WatermarkRenderer.maxTextWidthPx(4000), delta = 1f)
    }

    // ===== 超长文字处理 =====

    @Test
    fun `字号收缩_未超宽时原样返回`() {
        val base = 90f
        assertNear(base, WatermarkRenderer.fitFontSize(base, measuredWidth = 1000f, maxWidth = 2000f))
    }

    @Test
    fun `字号收缩_超宽时按比例缩小`() {
        val base = 90f
        // 实测 3000 宽、允许 2000 ⇒ 应缩到 90 × (2000/3000) = 60
        // （注意要避开 0.6 倍下限：90 × 0.6 = 54，本例 60 > 54，走的是"按比例缩"这条路）
        assertNear(60f, WatermarkRenderer.fitFontSize(base, measuredWidth = 3000f, maxWidth = 2000f), delta = 0.1f)
    }

    @Test
    fun `字号收缩_下限优先于按比例`() {
        val base = 90f
        // 按比例应缩到 45，但 45 < 下限 54 —— 两条规则冲突时**下限优先**（宁可截断也不让字小到看不见）
        val fitted = WatermarkRenderer.fitFontSize(base, measuredWidth = 4000f, maxWidth = 2000f)
        assertNear(54f, fitted, delta = 0.1f, msg = "应贴住 0.6 倍下限而非缩到 45")
    }

    @Test
    fun `字号收缩_不低于下限系数`() {
        val base = 90f
        // 极端超宽（实测 10 倍），也不该缩到看不见
        val fitted = WatermarkRenderer.fitFontSize(base, measuredWidth = 20000f, maxWidth = 2000f)
        assertTrue(
            "字号不应低于下限（实际 $fitted，下限 ${base * WatermarkRenderer.MIN_FONT_SCALE}）",
            fitted >= base * WatermarkRenderer.MIN_FONT_SCALE - 1e-3f
        )
    }

    @Test
    fun `字号收缩_零宽度输入不崩`() {
        assertNear(90f, WatermarkRenderer.fitFontSize(90f, measuredWidth = 0f, maxWidth = 2000f))
    }

    // ===== 位置 =====

    @Test
    fun `位置_右下角对齐`() {
        val pos = WatermarkRenderer.baselinePosition(
            width = 4000, height = 3000, textWidth = 500f, descent = 20f, margin = 100f
        )
        assertNear(3400f, pos[0], msg = "x 应为 宽 - 边距 - 文字宽")
        assertNear(2880f, pos[1], msg = "基线应为 高 - 边距 - descent")
    }

    @Test
    fun `位置_文字过宽时也不越出左边界`() {
        val pos = WatermarkRenderer.baselinePosition(
            width = 1000, height = 800, textWidth = 5000f, descent = 20f, margin = 40f
        )
        assertTrue("x 不应为负（实际 ${pos[0]}）", pos[0] >= 0f)
    }

    @Test
    fun `位置_始终落在画面内`() {
        val cases = listOf(
            Triple(4000, 3000, 500f),
            Triple(3000, 4000, 400f),
            Triple(800, 600, 100f),
            Triple(100, 80, 20f)
        )
        for ((w, h, textW) in cases) {
            val margin = WatermarkRenderer.marginPx(w, h)
            val pos = WatermarkRenderer.baselinePosition(w, h, textW, descent = 10f, margin = margin)
            assertTrue("x 越界: ${w}x$h → ${pos[0]}", pos[0] >= 0f && pos[0] <= w)
            assertTrue("y 越界: ${w}x$h → ${pos[1]}", pos[1] >= 0f && pos[1] <= h)
        }
    }
}
