package com.zhimei.camera.image

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 图片 IO 的纯函数单测（M6-01）。
 *
 * [ImageIo] 的主体（MediaStore 读写、解码）依赖 Android 框架，只能在真机验证；
 * 但其中两个**纯计算**最容易写错且影响面大，因此单独抽出来并锁死：
 * ① `computeInSampleSize` —— 算错会导致编辑页加载大图时 OOM（或图糊得没法看）
 * ② `buildFileName` —— 命名规则错了会让编辑另存的图与原片撞名/难辨识
 */
class ImageIoTest {

    // ===== 降采样倍数 =====

    @Test
    fun `小于目标尺寸_不降采样`() {
        assertEquals(1, ImageIo.computeInSampleSize(1000, 800, maxSize = 2048))
        assertEquals(1, ImageIo.computeInSampleSize(2048, 2048, maxSize = 2048))
    }

    @Test
    fun `刚好超过目标_降一倍`() {
        // 2049 宽的图要降到 2048 以内 → sample=2（1024）
        assertEquals(2, ImageIo.computeInSampleSize(2049, 1000, maxSize = 2048))
        assertEquals(2, ImageIo.computeInSampleSize(4096, 3072, maxSize = 2048))
    }

    @Test
    fun `典型手机照片_4000x3000降到2048`() {
        // 4000/2=2000 ≤2048 → sample 只需 2
        assertEquals(2, ImageIo.computeInSampleSize(4000, 3000, maxSize = 2048))
    }

    @Test
    fun `超长边_按最长边决定`() {
        // 高 6000 是瓶颈：6000→3000→1500，需 sample=4
        assertEquals(4, ImageIo.computeInSampleSize(2000, 6000, maxSize = 2048))
    }

    @Test
    fun `结果始终是2的幂`() {
        val cases = listOf(1 to 1, 3 to 5, 100 to 7000, 9999 to 12, 8192 to 8192)
        for ((w, h) in cases) {
            val s = ImageIo.computeInSampleSize(w, h, maxSize = 1024)
            assertTrue("sample=$s 不是 2 的幂（$w x $h）", s > 0 && (s and (s - 1)) == 0)
        }
    }

    @Test
    fun `降采样后最长边确实不超过目标`() {
        val cases = listOf(
            Triple(4000, 3000, 2048),
            Triple(12000, 9000, 1024),
            Triple(3000, 3000, 512),
            Triple(5000, 100, 2048)
        )
        for ((w, h, max) in cases) {
            val s = ImageIo.computeInSampleSize(w, h, max)
            val outW = w / s
            val outH = h / s
            assertTrue(
                "($w x $h)/$s = ($outW x $outH) 超过目标 $max",
                outW <= max && outH <= max
            )
        }
    }

    @Test
    fun `降采样倍数取最小可行值`() {
        // 再小一档就不满足约束 —— 防止"无脑取大"把图降得太糊
        val w = 4000
        val h = 3000
        val max = 2048
        val s = ImageIo.computeInSampleSize(w, h, max)
        assertTrue("存在更小的可行倍数 ${s / 2}", w / (s / 2) > max || h / (s / 2) > max)
    }

    @Test
    fun `非法参数_返回1`() {
        assertEquals(1, ImageIo.computeInSampleSize(0, 100, 1024))
        assertEquals(1, ImageIo.computeInSampleSize(100, 0, 1024))
        assertEquals(1, ImageIo.computeInSampleSize(100, 100, 0))
        assertEquals(1, ImageIo.computeInSampleSize(-5, 100, 1024))
    }

    // ===== 文件名 =====

    @Test
    fun `文件名_前缀加时间戳加jpg`() {
        assertEquals("ZM_20260921_110530.jpg", ImageIo.buildFileName("ZM", "20260921_110530"))
        assertEquals("ZM_edit_20260921_110530.jpg", ImageIo.buildFileName("ZM_edit", "20260921_110530"))
    }

    @Test
    fun `编辑另存与原片前缀不同`() {
        // 两者必须可区分：否则编辑稿与原片混在一起，用户无法分辨
        assertTrue(ImageIo.PREFIX_EDIT != ImageIo.PREFIX_CAPTURE)
        assertTrue(ImageIo.PREFIX_EDIT.startsWith(ImageIo.PREFIX_CAPTURE))
    }

    @Test
    fun `时间戳格式为14位数字与下划线`() {
        val stamp = ImageIo.timestamp()
        assertEquals("长度应为 15（yyyyMMdd_HHmmss）: $stamp", 15, stamp.length)
        assertEquals("第 9 位应是下划线: $stamp", '_', stamp[8])
        assertTrue(
            "除第 9 位外应全为数字: $stamp",
            stamp.withIndex().all { (i, c) -> if (i == 8) c == '_' else c.isDigit() }
        )
    }
}
