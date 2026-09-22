package com.zhimei.camera.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * EXIF 方向映射（M7-03）单测。
 *
 * 这里的映射表**不能靠"看代码觉得对"**：EXIF 的 5/7 是两个"转置"，最容易写反。
 * 所以除了逐值断言，还用两套**独立手段**交叉验证：
 * 1. 用"点映射"的另写一套实现（不引用生产代码）逐个比对；
 * 2. 用 D4 群恒等式（`F ∘ R = R⁻¹ ∘ F`）检查值与值之间的关系。
 */
class ExifOrientationTest {

    // ===== 独立对照实现（刻意不复用生产代码）=====

    /** EXIF 值对单个点的映射（屏幕坐标：x 向右、y 向下）。 */
    private fun viaExif(exif: Int, x: Int, y: Int): Pair<Int, Int> = when (exif) {
        2 -> -x to y
        3 -> -x to -y
        4 -> x to -y
        5 -> y to x       // 主对角线转置
        6 -> -y to x      // 顺时针 90°
        7 -> -y to -x     // 副对角线转置
        8 -> y to -x      // 逆时针 90°
        else -> x to y
    }

    /** 方向账本对单个点的映射：状态语义是"**先镜像、后旋转**"。 */
    private fun viaOrientation(o: Orientation, x: Int, y: Int): Pair<Int, Int> {
        var px = if (o.mirrored) -x else x
        var py = y
        repeat(o.quarterTurns) {
            val nx = -py      // 顺时针 90°（y 向下的坐标系）
            val ny = px
            px = nx
            py = ny
        }
        return px to py
    }

    // ===== 逐值断言 =====

    @Test
    fun `映射表_八个取值逐个对应`() {
        val expected = mapOf(
            1 to Orientation(0, false),
            2 to Orientation(0, true),
            3 to Orientation(2, false),
            4 to Orientation(2, true),
            5 to Orientation(3, true),
            6 to Orientation(1, false),
            7 to Orientation(1, true),
            8 to Orientation(3, false)
        )
        for ((exif, want) in expected) {
            assertEquals("EXIF=$exif 映射错误", want, ExifOrientation.fromExif(exif))
        }
    }

    @Test
    fun `映射表_非法取值一律按正常处理`() {
        for (bad in listOf(0, 9, -1, 100)) {
            assertEquals("EXIF=$bad 应回落为恒等", Orientation.IDENTITY, ExifOrientation.fromExif(bad))
        }
    }

    @Test
    fun `是否需要变换`() {
        assertFalse("值 1 不需要动", ExifOrientation.needsTransform(1))
        assertFalse("非法值不需要动", ExifOrientation.needsTransform(0))
        for (exif in 2..8) {
            assertTrue("值 $exif 需要动", ExifOrientation.needsTransform(exif))
        }
    }

    @Test
    fun `换轴判定_只有需要转九十度的取值才交换宽高`() {
        for (exif in listOf(1, 2, 3, 4)) {
            assertFalse("EXIF=$exif 不应交换宽高", ExifOrientation.fromExif(exif).swapsAxes)
        }
        for (exif in listOf(5, 6, 7, 8)) {
            assertTrue("EXIF=$exif 应交换宽高", ExifOrientation.fromExif(exif).swapsAxes)
        }
    }

    @Test
    fun `映射是单射_八个取值互不相同`() {
        val mapped = (1..8).map { ExifOrientation.fromExif(it) }
        assertEquals("8 个 EXIF 值应映射到 8 个不同状态", 8, mapped.toSet().size)
    }

    // ===== 交叉验证 1：点映射对照 =====

    @Test
    fun `点映射对照_八种取值在每个测试点都一致`() {
        val points = listOf(1 to 0, 0 to 1, 3 to 5, -2 to 7, 4 to -4, -6 to -3)
        for (exif in 1..8) {
            val ledger = ExifOrientation.fromExif(exif)
            for ((x, y) in points) {
                val bySpec = viaExif(exif, x, y)
                val byLedger = viaOrientation(ledger, x, y)
                assertEquals(
                    "EXIF=$exif 在点($x,$y) 上映射不一致：规范=$bySpec 账本=$byLedger",
                    bySpec, byLedger
                )
            }
        }
    }

    // ===== 交叉验证 2：D4 群恒等式 =====

    @Test
    fun `群关系_值2等于值1再做水平翻转`() {
        assertEquals(
            "EXIF 2 应当就是'正常'再水平翻转",
            ExifOrientation.fromExif(2),
            ExifOrientation.fromExif(1).flippedHorizontal()
        )
    }

    @Test
    fun `群关系_值5等于值6再做水平翻转`() {
        // 这条专门盯住"转置"的两个取值：F∘R = R⁻¹∘F，最容易写反
        assertEquals(
            "EXIF 5 应当是 EXIF 6 再水平翻转（R⁻¹∘F）",
            ExifOrientation.fromExif(5),
            ExifOrientation.fromExif(6).flippedHorizontal()
        )
    }

    @Test
    fun `群关系_值7等于值8再做水平翻转`() {
        assertEquals(
            "EXIF 7 应当是 EXIF 8 再水平翻转",
            ExifOrientation.fromExif(7),
            ExifOrientation.fromExif(8).flippedHorizontal()
        )
    }

    @Test
    fun `群关系_转一百八十度再转一次回到原状态`() {
        val oneEighty = ExifOrientation.fromExif(3)
        assertEquals("转两次 180° 应回到恒等", Orientation.IDENTITY, oneEighty.rotatedCw().rotatedCw())
    }

    @Test
    fun `取值名称_非空且能区分`() {
        val names = (1..8).map { ExifOrientation.name(it) }
        assertEquals("8 个取值应有 8 个不同名称", 8, names.toSet().size)
        assertTrue("未知值也要给出可读名称", ExifOrientation.name(99).contains("未知"))
    }
}
