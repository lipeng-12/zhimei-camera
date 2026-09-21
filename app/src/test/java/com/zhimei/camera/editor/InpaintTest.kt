package com.zhimei.camera.editor

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * inpainting 填充算法测试（M6-07）。
 *
 * 只用 IntArray（ARGB）+ BooleanArray（掩码），不碰 Android 类，JVM 直接可跑。
 * 断言口径：填充必须满足三条硬保证 —— ① 已知区域像素不变；② 掩码区域被填满（无残留）；
 * ③ 入参数组不被修改。
 */
class InpaintTest {

    private fun argb(a: Int, r: Int, g: Int, b: Int) = (a shl 24) or (r shl 16) or (g shl 8) or b

    private fun red(c: Int) = (c ushr 16) and 0xFF
    private fun green(c: Int) = (c ushr 8) and 0xFF
    private fun blue(c: Int) = c and 0xFF

    // ---------------------------------------------------------------- 硬保证

    @Test
    fun `空掩码_返回副本且完全相等`() {
        val w = 4
        val h = 4
        val src = IntArray(w * h) { argb(255, it, it * 2, it * 3) }
        val mask = BooleanArray(w * h) { false }
        val out = Inpaint.inpaint(src, mask, w, h)
        assertArrayEquals("空掩码应返回与原图相等的数组", src, out)
        assertNotSame("应返回新数组而非原数组", src, out)
    }

    @Test
    fun `已知区域像素保持不变`() {
        val w = 5
        val h = 5
        val src = IntArray(w * h) { argb(255, 10, 20, 30) }
        val mask = BooleanArray(w * h) { false }
        // 中心 3×3 为掩码（带刺眼的红色，确保与背景区分）
        for (y in 1..3) for (x in 1..3) {
            mask[y * w + x] = true
            src[y * w + x] = argb(255, 255, 0, 0)
        }
        val out = Inpaint.inpaint(src, mask, w, h)
        // 已知区域（外圈）必须逐像素不变
        for (y in 0 until h) for (x in 0 until w) {
            if (!mask[y * w + x]) {
                assertEquals("已知像素 ($x,$y) 不应改变", src[y * w + x], out[y * w + x])
            }
        }
    }

    @Test
    fun `掩码区域被填满_无原始内容残留`() {
        val w = 5
        val h = 5
        val src = IntArray(w * h) { argb(255, 0, 255, 0) } // 背景绿
        val mask = BooleanArray(w * h) { false }
        for (y in 1..3) for (x in 1..3) {
            mask[y * w + x] = true
            src[y * w + x] = argb(255, 255, 0, 0) // 待消除的红色块
        }
        val out = Inpaint.inpaint(src, mask, w, h)
        // 掩码区域不应再出现红色（被填充为绿色）
        for (y in 1..3) for (x in 1..3) {
            val c = out[y * w + x]
            assertTrue("掩码像素 ($x,$y) 仍残留红色: #${Integer.toHexString(c)}", red(c) < 200)
        }
    }

    @Test
    fun `不修改入参数组`() {
        val w = 4
        val h = 4
        val src = IntArray(w * h) { argb(255, it, it, it) }
        val before = src.copyOf()
        val mask = BooleanArray(w * h) { false }
        mask[5] = true
        mask[6] = true
        Inpaint.inpaint(src, mask, w, h)
        assertArrayEquals("入参 src 不应被修改", before, src)
    }

    // ---------------------------------------------------------------- 具体数值

    @Test
    fun `单像素掩码_取8邻域距离加权平均`() {
        // 3×3，中心 (1,1) 掩码，周围 8 个已知且统一为同色 → 填充值 = 该色（权重归一化后精确）
        val w = 3
        val h = 3
        val color = argb(255, 100, 150, 200)
        val src = IntArray(w * h) { color }
        val mask = BooleanArray(w * h) { false }
        mask[1 * w + 1] = true
        src[1 * w + 1] = argb(255, 0, 0, 0) // 中心黑点待填
        val out = Inpaint.inpaint(src, mask, w, h)
        assertEquals("中心应填为周围均值色", color, out[1 * w + 1])
    }

    @Test
    fun `纯色背景中心掩码_填充接近背景色`() {
        val w = 7
        val h = 7
        val bg = argb(255, 40, 120, 220)
        val src = IntArray(w * h) { bg }
        val mask = BooleanArray(w * h) { false }
        for (y in 2..4) for (x in 2..4) {
            mask[y * w + x] = true
            src[y * w + x] = argb(255, 200, 0, 0)
        }
        val out = Inpaint.inpaint(src, mask, w, h)
        // 中心像素（最后被填）应接近背景色（扩散中多层平均，允许少量偏差）
        val c = out[3 * w + 3]
        assertTrue("R 应接近背景: ${red(c)}", Math.abs(red(c) - 40) <= 40)
        assertTrue("G 应接近背景: ${green(c)}", Math.abs(green(c) - 120) <= 40)
        assertTrue("B 应接近背景: ${blue(c)}", Math.abs(blue(c) - 220) <= 40)
    }

    @Test
    fun `掩码延伸到图像边缘_仍能填满`() {
        val w = 5
        val h = 5
        val bg = argb(255, 10, 10, 10)
        val src = IntArray(w * h) { bg }
        val mask = BooleanArray(w * h) { false }
        // 左上角 2×2 掩码（含角 (0,0)）
        for (y in 0..1) for (x in 0..1) {
            mask[y * w + x] = true
            src[y * w + x] = argb(255, 255, 255, 255)
        }
        val out = Inpaint.inpaint(src, mask, w, h)
        // 四个掩码像素都不应残留白色
        for (y in 0..1) for (x in 0..1) {
            val c = out[y * w + x]
            assertTrue("边缘掩码 ($x,$y) 应被填充: #${Integer.toHexString(c)}", red(c) < 200)
        }
    }

    @Test
    fun `全图都是掩码_无已知参考_返回原样`() {
        val w = 3
        val h = 3
        val src = IntArray(w * h) { argb(255, 1, 2, 3) }
        val mask = BooleanArray(w * h) { true } // 全掩码
        val out = Inpaint.inpaint(src, mask, w, h)
        assertArrayEquals("无已知像素可参考时应保持原样", src, out)
    }

    // ---------------------------------------------------------------- 非法入参

    @Test(expected = IllegalArgumentException::class)
    fun `尺寸非法_宽为0抛异常`() {
        Inpaint.inpaint(IntArray(4), BooleanArray(4), 0, 4)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `长度不匹配_抛异常`() {
        Inpaint.inpaint(IntArray(16), BooleanArray(15), 4, 4)
    }

    // ---------------------------------------------------------------- 掩码变换（旋转/翻转/缩放）

    @Test
    fun `掩码右转90度_坐标正确且宽高互换`() {
        // 3×2，掩码只在 (0,0)
        val w = 3
        val h = 2
        val mask = BooleanArray(w * h) { false }
        mask[0] = true // (0,0)
        val out = Inpaint.rotateMaskCw(mask, w, h)
        // 右转后尺寸 h×w = 2×3；原 (0,0) → 新 (h-1, 0) = (1,0)，索引 = 0*2 + 1 = 1
        assertEquals(w * h, out.size)
        assertTrue("旋转后 (0,0) 应落到 (1,0)", out[1])
        assertTrue("其余应为 false", out.count { it } == 1)
    }

    @Test
    fun `掩码左转90度_坐标正确`() {
        val w = 3
        val h = 2
        val mask = BooleanArray(w * h) { false }
        mask[0] = true // (0,0)
        val out = Inpaint.rotateMaskCcw(mask, w, h)
        // 左转后尺寸 h×w = 2×3；原 (0,0) → 新 (0, w-1) = (0,2)，索引 = 2*2 + 0 = 4
        assertTrue("旋转后 (0,0) 应落到 (0,2)", out[4])
        assertTrue("其余应为 false", out.count { it } == 1)
    }

    @Test
    fun `掩码水平翻转_坐标正确尺寸不变`() {
        val w = 3
        val h = 2
        val mask = BooleanArray(w * h) { false }
        mask[0] = true // (0,0)
        val out = Inpaint.flipMaskHorizontal(mask, w, h)
        // 翻转后 (0,0) → (2,0)，索引 = 0*3 + 2 = 2
        assertTrue("翻转后 (0,0) 应落到 (2,0)", out[2])
        assertTrue("其余应为 false", out.count { it } == 1)
    }

    @Test
    fun `掩码缩放_最近邻放大`() {
        // 2×2：左上 true，其余 false → 放大到 4×4，左上 2×2 块应为 true
        val mask = booleanArrayOf(true, false, false, false)
        val out = Inpaint.scaleMask(mask, 2, 2, 4, 4)
        assertEquals(16, out.size)
        for (y in 0 until 4) for (x in 0 until 4) {
            val expect = (x < 2 && y < 2)
            assertEquals("($x,$y) 期望 $expect", expect, out[y * 4 + x])
        }
    }

    @Test
    fun `掩码缩放_缩小_最近邻采样`() {
        // 4×4 左上 2×2 true → 缩小到 2×2，最近邻采样源 (0,0),(2,0),(0,2),(2,2)
        // （实际场景是「显示图 → 原图」的放大，缩小只作算法正确性验证）
        val mask = BooleanArray(16) { false }
        for (y in 0 until 2) for (x in 0 until 2) mask[y * 4 + x] = true
        val out = Inpaint.scaleMask(mask, 4, 4, 2, 2)
        assertEquals(4, out.size)
        assertTrue("(0,0) 采样到源(0,0)=true", out[0])
        assertTrue("(1,0) 采样到源(2,0)=false", !out[1])
        assertTrue("(0,1) 采样到源(0,2)=false", !out[2])
        assertTrue("(1,1) 采样到源(2,2)=false", !out[3])
    }
}
