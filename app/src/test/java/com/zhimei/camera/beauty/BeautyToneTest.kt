package com.zhimei.camera.beauty

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 美颜强度映射与提亮曲线的纯函数单测（M6-04）。
 *
 * ## 这批测试守的是验收标准的第二半："拒绝假白"
 * 旧实现是在整张图上铺一层半透明白，高光必然撞到 255 变成一片没有层次的死白。
 * 现在换成幂律曲线（gamma），而"自然"这件事可以被三条断言完整刻画：
 *
 * 1. **纯黑仍然是纯黑**（`lut[0] == 0`）—— 不把暗部抬成灰雾
 * 2. **纯白仍然是纯白**（`lut[255] == 255`）—— 不把高光推爆 ★ 这就是"拒绝假白"
 * 3. **亮部提亮量随亮度递减** —— 亮部少提、中间调多提，保住高光层次
 */
class BeautyToneTest {

    // ===================== 档位映射 =====================

    @Test
    fun `磨皮档位映射`() {
        assertEquals(0, BeautyTone.smoothing(0).radius)
        assertEquals(2, BeautyTone.smoothing(1).radius)
        assertEquals(4, BeautyTone.smoothing(2).radius)
        assertEquals(0.30f, BeautyTone.smoothing(1).blend, 1e-6f)
        assertEquals(0.60f, BeautyTone.smoothing(2).blend, 1e-6f)
    }

    @Test
    fun `越界档位等价于关闭`() {
        for (level in listOf(-3, 3, 99)) {
            assertEquals("档位 $level 应为关闭", 0, BeautyTone.smoothing(level).radius)
            assertEquals("档位 $level 应为关闭", 0f, BeautyTone.smoothing(level).blend, 1e-6f)
            assertEquals("档位 $level 应为关闭", 0f, BeautyTone.whitenStrength(level), 1e-6f)
        }
    }

    @Test
    fun `美白强度随档位递增`() {
        assertEquals(0f, BeautyTone.whitenStrength(0), 1e-6f)
        assertTrue(BeautyTone.whitenStrength(1) > 0f)
        assertTrue(BeautyTone.whitenStrength(2) > BeautyTone.whitenStrength(1))
        assertEquals(1f, BeautyTone.whitenStrength(2), 1e-6f)
    }

    @Test
    fun `gamma与保色比例都在合理区间`() {
        assertEquals("强度 0 时 gamma 必须是 1（否则会走样）", 1f, BeautyTone.whitenGamma(0f), 1e-6f)
        assertTrue(BeautyTone.whitenGamma(1f) > 1f)
        // 保色比例：强度 0 时完全不降色，全强度也不该低于 0.8（否则肤色会发灰）
        assertEquals(1f, BeautyTone.chromaKeep(0f), 1e-6f)
        assertTrue("保色比例过低会让肤色发灰: ${BeautyTone.chromaKeep(1f)}", BeautyTone.chromaKeep(1f) >= 0.8f)
        assertTrue(BeautyTone.chromaKeep(2f) <= BeautyTone.chromaKeep(0f))
    }

    // ===================== 提亮曲线 =====================

    @Test
    fun `gamma为1时是恒等表`() {
        val lut = BeautyTone.whitenLut(1f)
        assertEquals(256, lut.size)
        for (v in 0 until 256) {
            assertEquals("v=$v 不应被改变", v, lut[v])
        }
    }

    @Test
    fun `gamma小于1也退化为恒等`() {
        // 防御：γ ≤ 1 表示"不提亮"，不能变成压暗
        val lut = BeautyTone.whitenLut(0.7f)
        for (v in 0 until 256) assertEquals(v, lut[v])
    }

    @Test
    fun `最暗端不动_暗部不会浮灰`() {
        val lut = BeautyTone.whitenLut(BeautyTone.whitenGamma(1f))
        assertEquals("纯黑必须保持纯黑", 0, lut[0])
        assertTrue("很暗的像素提亮量应很小（避免暗部浮灰）", lut[20] - 20 <= 30)
    }

    @Test
    fun `最亮端不动_这就是拒绝假白`() {
        val gamma = BeautyTone.whitenGamma(1f)
        val lut = BeautyTone.whitenLut(gamma)
        assertEquals("★ 纯白必须保持纯白，否则高光会被推爆成死白", 255, lut[255])
    }

    @Test
    fun `提亮量随亮度在亮部递减`() {
        val lut = BeautyTone.whitenLut(BeautyTone.whitenGamma(1f))
        // 允许 1 个色阶的取整抖动；若换成"线性增益"实现，亮部提亮量会明显上升，立刻炸
        for (v in 128 until 255) {
            val lift = lut[v] - v
            val nextLift = lut[v + 1] - (v + 1)
            assertTrue(
                "v=$v 处亮部提亮量未递减: lift($v)=$lift, lift(${v + 1})=$nextLift",
                lift >= nextLift - 1
            )
        }
    }

    @Test
    fun `中间调提亮多于高光`() {
        val lut = BeautyTone.whitenLut(BeautyTone.whitenGamma(1f))
        assertTrue("中间调(${lut[100] - 100}) 应比高光(${lut[240] - 240}) 提得多", lut[100] - 100 > lut[240] - 240)
    }

    @Test
    fun `单调不减且不越界`() {
        for (strength in listOf(0.3f, 0.5f, 1f)) {
            val lut = BeautyTone.whitenLut(BeautyTone.whitenGamma(strength))
            for (v in 1 until 256) {
                assertTrue("强度 $strength: lut 在 v=$v 处回落", lut[v] >= lut[v - 1])
                assertTrue("强度 $strength: lut[$v]=${lut[v]} 越界", lut[v] in 0..255)
                assertTrue("强度 $strength: v=$v 被压暗了", lut[v] >= v)
            }
        }
    }

    // ===================== 逐像素提亮 =====================

    private fun argb(a: Int, r: Int, g: Int, b: Int) = (a shl 24) or (r shl 16) or (g shl 8) or b

    private fun redOf(p: Int) = (p shr 16) and 0xFF
    private fun greenOf(p: Int) = (p shr 8) and 0xFF
    private fun blueOf(p: Int) = p and 0xFF
    private fun alphaOf(p: Int) = (p ushr 24) and 0xFF

    @Test
    fun `alpha通道原样保留`() {
        val lut = BeautyTone.whitenLut(BeautyTone.whitenGamma(1f))
        val out = BeautyTone.whitenPixel(argb(80, 180, 140, 120), lut, BeautyTone.chromaKeep(1f))
        assertEquals(80, alphaOf(out))
    }

    @Test
    fun `纯白不变`() {
        val lut = BeautyTone.whitenLut(BeautyTone.whitenGamma(1f))
        val out = BeautyTone.whitenPixel(argb(255, 255, 255, 255), lut, BeautyTone.chromaKeep(1f))
        assertEquals(255, redOf(out))
        assertEquals(255, greenOf(out))
        assertEquals(255, blueOf(out))
    }

    @Test
    fun `纯黑不变`() {
        val lut = BeautyTone.whitenLut(BeautyTone.whitenGamma(1f))
        val out = BeautyTone.whitenPixel(argb(255, 0, 0, 0), lut, BeautyTone.chromaKeep(1f))
        assertEquals(0, redOf(out))
        assertEquals(0, greenOf(out))
        assertEquals(0, blueOf(out))
    }

    @Test
    fun `中间调skin被提亮_且各通道不越界`() {
        val strength = BeautyTone.whitenStrength(2)
        val lut = BeautyTone.whitenLut(BeautyTone.whitenGamma(strength))
        val keep = BeautyTone.chromaKeep(strength)
        val src = argb(255, 180, 140, 120)
        val out = BeautyTone.whitenPixel(src, lut, keep)
        assertTrue("肤色应被提亮", BeautyMask.luma(redOf(out), greenOf(out), blueOf(out)) >
                BeautyMask.luma(180, 140, 120))
        for (c in listOf(redOf(out), greenOf(out), blueOf(out))) {
            assertTrue("通道越界: $c", c in 0..255)
        }
    }

    @Test
    fun `提亮不改变通道次序_肤色不会突然变蓝`() {
        // 只换亮度、保留色差 → R>G>B 的顺序（暖调肤色）不该被破坏
        val lut = BeautyTone.whitenLut(BeautyTone.whitenGamma(1f))
        val out = BeautyTone.whitenPixel(argb(255, 200, 165, 145), lut, BeautyTone.chromaKeep(1f))
        assertTrue("通道次序被打乱: ${redOf(out)}/${greenOf(out)}/${blueOf(out)}",
            redOf(out) >= greenOf(out) && greenOf(out) >= blueOf(out))
    }

    @Test
    fun `白像素在部分强度下仍几乎不变`() {
        // 肤色权重是软的，白/灰会拿到中等权重（见 BeautyMaskTest）；
        // 而曲线在两端几乎不动作，所以它最多被抬高 1~2 个色阶 —— 这才是"拒绝假白"的底层保证
        val strength = BeautyTone.whitenStrength(1)
        val lut = BeautyTone.whitenLut(BeautyTone.whitenGamma(strength))
        val out = BeautyTone.whitenPixel(argb(255, 250, 250, 250), lut, BeautyTone.chromaKeep(strength))
        assertTrue("近白像素被抬得太多: ${redOf(out)}", redOf(out) - 250 in 0..5)
        assertTrue("近白像素被抬得太多: ${blueOf(out)}", blueOf(out) - 250 in 0..5)
        for (c in listOf(redOf(out), greenOf(out), blueOf(out))) {
            assertTrue("通道越界: $c", c in 0..255)
        }
    }

    @Test
    fun `clamp255四舍五入并截断`() {
        assertEquals(0, BeautyTone.clamp255(-10f))
        assertEquals(0, BeautyTone.clamp255(0f))
        assertEquals(1, BeautyTone.clamp255(0.6f))
        assertEquals(255, BeautyTone.clamp255(255f))
        assertEquals(255, BeautyTone.clamp255(999f))
    }
}
