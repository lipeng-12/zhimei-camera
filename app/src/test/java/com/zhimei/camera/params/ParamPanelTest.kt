package com.zhimei.camera.params

import com.zhimei.camera.params.ParamPanel.ParamKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ParamPanel] 的单元测试。
 *
 * 重点钉三件事（都是"错了会很难查"的）：
 * 1. **数值显示口径**（[formatValue]）：曝光有半档、其它是整数档；0 不带符号。UI 文案错了没人会崩，但用户会困惑。
 * 2. **滑杆越界防护**（[sliderPosition]）：曝光硬件范围可能超出 ±2，不夹回会让 Slider 抛
 *    `IllegalStateException`（value 超出 valueFrom..valueTo）—— **这是会崩溃的**。
 * 3. **量程契约**：枚举里的 from/to/step 必须自洽（from < to、step > 0、0 在区间内），
 *    否则滑杆一建就崩。
 */
class ParamPanelTest {

    // ===== 量程契约 =====

    @Test
    fun `每种参数的滑杆量程都自洽`() {
        for (kind in ParamKind.values()) {
            if (!kind.isSlider) continue
            assertTrue("${kind.label} 的 from 必须小于 to", kind.from < kind.to)
            assertTrue("${kind.label} 的 step 必须为正", kind.step > 0f)
            assertTrue(
                "${kind.label} 的区间必须含 0（切换参数时先置 0 再改量程）",
                0f >= kind.from && 0f <= kind.to
            )
            // step 必须能整除量程，否则 Material Slider 拒绝（(to-from) % step != 0 会崩）
            val span = kind.to - kind.from
            val steps = span / kind.step
            assertEquals(
                "${kind.label} 的量程必须能被步长整除（span=$span, step=${kind.step}）",
                0f, span - steps * kind.step, 1e-4f
            )
        }
    }

    @Test
    fun `只有白平衡不是滑杆参数`() {
        assertEquals(
            listOf(ParamKind.WHITE_BALANCE),
            ParamKind.values().filter { !it.isSlider }
        )
    }

    @Test
    fun `参数列表顺序即枚举顺序且非空`() {
        assertEquals(ParamKind.values().toList(), ParamPanel.kinds)
        assertTrue(ParamPanel.kinds.isNotEmpty())
    }

    // ===== formatValue =====

    @Test
    fun `零值统一显示为单个 0`() {
        for (kind in ParamKind.values()) {
            assertEquals("${kind.label} 的 0 应显示为 0", "0", ParamPanel.formatValue(kind, 0f))
        }
    }

    @Test
    fun `曝光半档带小数并带正负号`() {
        assertEquals("+0.5", ParamPanel.formatValue(ParamKind.EXPOSURE, 0.5f))
        assertEquals("-0.5", ParamPanel.formatValue(ParamKind.EXPOSURE, -0.5f))
        assertEquals("+1.5", ParamPanel.formatValue(ParamKind.EXPOSURE, 1.5f))
        assertEquals("-1.5", ParamPanel.formatValue(ParamKind.EXPOSURE, -1.5f))
    }

    @Test
    fun `曝光整数值不显示多余小数`() {
        assertEquals("+1", ParamPanel.formatValue(ParamKind.EXPOSURE, 1f))
        assertEquals("-2", ParamPanel.formatValue(ParamKind.EXPOSURE, -2f))
        assertEquals("+2", ParamPanel.formatValue(ParamKind.EXPOSURE, 2f))
    }

    @Test
    fun `饱和度对比度锐度按整数档显示`() {
        assertEquals("+15", ParamPanel.formatValue(ParamKind.SATURATION, 15f))
        assertEquals("-20", ParamPanel.formatValue(ParamKind.CONTRAST, -20f))
        assertEquals("+5", ParamPanel.formatValue(ParamKind.SHARPNESS, 5f))
        assertEquals("-10", ParamPanel.formatValue(ParamKind.SATURATION, -10f))
    }

    @Test
    fun `formatValue 对微小的浮点误差不敏感`() {
        // 5f 经过滑杆可能变成 4.999999，不能被显示成 +4
        assertEquals("+5", ParamPanel.formatValue(ParamKind.SATURATION, 4.999999f))
        assertEquals("+0.5", ParamPanel.formatValue(ParamKind.EXPOSURE, 0.5000001f))
    }

    // ===== sliderPosition（★ 越界会崩） =====

    @Test
    fun `滑杆位置在量程内时原样返回`() {
        // 入参是 Int 档位。曝光的半档在滑杆里仍以 0.5 的浮点步长表达，
        // 所以整数值 1 对应的滑杆位置就是 1（不是 1.5 —— 那是滑杆自己按 step 走出来的）。
        assertEquals(1f, ParamPanel.sliderPosition(ParamKind.EXPOSURE, 1), 1e-4f)
        assertEquals(2f, ParamPanel.sliderPosition(ParamKind.EXPOSURE, 2), 1e-4f)
        assertEquals(15f, ParamPanel.sliderPosition(ParamKind.SATURATION, 15), 1e-4f)
        assertEquals(-20f, ParamPanel.sliderPosition(ParamKind.CONTRAST, -20), 1e-4f)
    }

    @Test
    fun `曝光超出正负2时夹回量程内（防 Slider 抛异常）`() {
        // 硬件曝光范围可能到 ±3，滑杆只有 ±2
        assertEquals(2f, ParamPanel.sliderPosition(ParamKind.EXPOSURE, 3), 1e-4f)
        assertEquals(-2f, ParamPanel.sliderPosition(ParamKind.EXPOSURE, -3), 1e-4f)
    }

    @Test
    fun `饱和度超出正负20时夹回`() {
        assertEquals(20f, ParamPanel.sliderPosition(ParamKind.SATURATION, 25), 1e-4f)
        assertEquals(-20f, ParamPanel.sliderPosition(ParamKind.SATURATION, -25), 1e-4f)
    }

    @Test
    fun `任意参数任意值算出的滑杆位置都在量程内`() {
        val probe = listOf(-100, -25, -21, -20, -1, 0, 1, 19, 20, 21, 100)
        for (kind in ParamKind.values()) {
            if (!kind.isSlider) continue
            for (v in probe) {
                val pos = ParamPanel.sliderPosition(kind, v)
                assertTrue(
                    "${kind.label} 值 $v → 位置 $pos 越界（应由 ${kind.from}~${kind.to}）",
                    pos >= kind.from && pos <= kind.to
                )
            }
        }
    }

    // ===== toManagerValue =====

    @Test
    fun `滑杆值转整数按四舍五入`() {
        assertEquals(2, ParamPanel.toManagerValue(1.6f))
        assertEquals(1, ParamPanel.toManagerValue(1.4f))
        assertEquals(0, ParamPanel.toManagerValue(0.4f))
        assertEquals(-2, ParamPanel.toManagerValue(-1.6f))
    }

    // ===== 白平衡 =====

    @Test
    fun `白平衡档位列表覆盖全部枚举`() {
        assertEquals(ParameterManager.WhiteBalance.values().toList(), ParamPanel.whiteBalanceOptions())
        assertTrue(ParamPanel.whiteBalanceOptions().size >= 6)
    }

    @Test
    fun `白平衡简称取枚举显示名且不为空`() {
        for (wb in ParameterManager.WhiteBalance.values()) {
            val label = ParamPanel.whiteBalanceLabel(wb)
            assertFalse("${wb.name} 的显示名不能为空", label.isBlank())
            assertEquals(wb.displayName, label)
        }
    }
}
