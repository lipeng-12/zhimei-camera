package com.zhimei.camera.editor

import com.zhimei.camera.filter.FilterProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 调色账本与执行计划的纯函数单测（M6-03）。
 *
 * ## 这批测试守的是什么
 * 编辑页有两处渲染：**屏幕上的实时预览**（低分辨率、频繁）与
 * **保存时的原始分辨率重做**（一次）。两处如果各写一套"什么时候做哪一步"的判断，
 * 迟早会出现细微分叉 —— 用户看到的是"屏幕上是我调的样子，存下来却不一样"，
 * 而且他自己无法补救。
 *
 * 所以处理顺序只写在 [EditPlan.of] 一处（纯函数、这里锁死），
 * [EditPipeline.apply] 逐条照做、不写自己的 if。**"两处一致"于是成了结构上的事实。**
 */
class EditAdjustmentsTest {

    // ===================== 参数账本 =====================

    @Test
    fun `默认参数_什么都没调`() {
        val adj = EditAdjustments()
        assertTrue(adj.isDefault)
        assertFalse(adj.hasTone)
        assertFalse(adj.hasSharpen)
        assertTrue(EditFilter.NONE.isDefault)
    }

    @Test
    fun `亮度算色调段_锐度单独一段`() {
        assertTrue(EditAdjustments(brightness = 5).hasTone)
        assertTrue(EditAdjustments(contrast = 5).hasTone)
        assertTrue(EditAdjustments(saturation = -5).hasTone)
        // 锐度是卷积，做不进色彩矩阵，必须单独一趟
        assertTrue(EditAdjustments(sharpness = 5).hasSharpen)
        assertFalse(EditAdjustments(sharpness = 5).hasTone)
    }

    @Test
    fun `越界参数_夹回正负20`() {
        val adj = EditAdjustments(brightness = 999, contrast = -999, saturation = 21, sharpness = -21).clamped()
        assertEquals(EditAdjustments.MAX, adj.brightness)
        assertEquals(EditAdjustments.MIN, adj.contrast)
        assertEquals(EditAdjustments.MAX, adj.saturation)
        assertEquals(EditAdjustments.MIN, adj.sharpness)
    }

    @Test
    fun `边界值仍是有效调整`() {
        // 不能把 ±20 当成"默认"而跳过
        val adj = EditAdjustments(brightness = -20)
        assertFalse(adj.isDefault)
        assertTrue(adj.hasTone)
    }

    @Test
    fun `数值显示_正数带加号`() {
        assertEquals("+5", EditAdjustments.formatValue(5))
        assertEquals("0", EditAdjustments.formatValue(0))
        assertEquals("-5", EditAdjustments.formatValue(-5))
        assertEquals("+20", EditAdjustments.formatValue(20))
    }

    @Test
    fun `滤镜强度_夹到0到1`() {
        assertEquals(1f, EditFilter(FilterProcessor.FilterType.LEICA_NATURAL, 5f).clamped().intensity, 1e-6f)
        assertEquals(0f, EditFilter(FilterProcessor.FilterType.LEICA_NATURAL, -3f).clamped().intensity, 1e-6f)
    }

    @Test
    fun `滤镜为原图时等同不处理`() {
        assertTrue(EditFilter(FilterProcessor.FilterType.NONE, 1f).isDefault)
        // 强度 0 时即便选了风格也等于不处理（与拍照链路口径一致）
        assertTrue(EditFilter(FilterProcessor.FilterType.LEICA_CLASSIC, 0f).isDefault)
        assertFalse(EditFilter(FilterProcessor.FilterType.LEICA_CLASSIC, 0.5f).isDefault)
    }

    // ===================== 执行计划 =====================

    @Test
    fun `全默认_计划为空`() {
        assertTrue(EditPlan.of(EditAdjustments(), EditFilter.NONE).isEmpty())
    }

    @Test
    fun `只调色调_只有色调段`() {
        assertEquals(
            listOf(EditStep.TONE),
            EditPlan.of(EditAdjustments(saturation = 8), EditFilter.NONE)
        )
    }

    @Test
    fun `只调锐度_只有锐化段`() {
        assertEquals(
            listOf(EditStep.SHARPEN),
            EditPlan.of(EditAdjustments(sharpness = 8), EditFilter.NONE)
        )
    }

    @Test
    fun `既调色调又调锐度_色调在前`() {
        // 顺序重要：先锐化再调色调，会把边缘光晕一起放大
        assertEquals(
            listOf(EditStep.TONE, EditStep.SHARPEN),
            EditPlan.of(EditAdjustments(brightness = 3, sharpness = 9), EditFilter.NONE)
        )
    }

    @Test
    fun `选了滤镜_矩阵与LUT必须成对出现`() {
        // 只做矩阵会让风格"半生不熟"，只做 LUT 会丢掉矩阵带来的基调 —— 两处渲染都得成对做
        assertEquals(
            listOf(EditStep.FILTER_MATRIX, EditStep.FILTER_LUT),
            EditPlan.of(EditAdjustments(), EditFilter(FilterProcessor.FilterType.ORANGE_FILM, 1f))
        )
    }

    @Test
    fun `滤镜强度为0_完全不出现在计划里`() {
        assertEquals(
            emptyList<EditStep>(),
            EditPlan.of(EditAdjustments(), EditFilter(FilterProcessor.FilterType.LEICA_BW, 0f))
        )
    }

    @Test
    fun `全开_顺序固定为 色调 锐度 矩阵 LUT`() {
        assertEquals(
            listOf(EditStep.TONE, EditStep.SHARPEN, EditStep.FILTER_MATRIX, EditStep.FILTER_LUT),
            EditPlan.of(
                EditAdjustments(brightness = 5, contrast = 5, saturation = -5, sharpness = 5),
                EditFilter(FilterProcessor.FilterType.ORANGE_FILM, 0.7f)
            )
        )
    }

    @Test
    fun `任意组合下_步骤顺序恒定`() {
        // 预览与导出读同一份计划，所以顺序不能随参数变化而变
        val orders = mutableSetOf<List<EditStep>>()
        for (b in listOf(0, 5, -5)) {
            for (s in listOf(0, 5)) {
                for (sharp in listOf(0, 5)) {
                    for (f in listOf(0f, 1f)) {
                        orders.add(
                            EditPlan.of(
                                EditAdjustments(brightness = b, saturation = s, sharpness = sharp),
                                EditFilter(FilterProcessor.FilterType.LEICA_NATURAL, f)
                            )
                        )
                    }
                }
            }
        }
        // 每份计划都必须是"标准顺序"的子序列
        val canonical = listOf(
            EditStep.TONE, EditStep.SHARPEN, EditStep.FILTER_MATRIX, EditStep.FILTER_LUT
        )
        for (order in orders) {
            assertEquals("计划 $order 不是标准顺序的子序列", canonical.filter { it in order }, order)
        }
    }

    @Test
    fun `计划是纯函数_同输入同输出`() {
        val adj = EditAdjustments(brightness = 4, sharpness = 6)
        val filter = EditFilter(FilterProcessor.FilterType.LEICA_CLASSIC, 0.4f)
        assertEquals(EditPlan.of(adj, filter), EditPlan.of(adj, filter))
    }

    @Test
    fun `越界参数_先夹取再决定是否执行`() {
        // 亮度 0 与亮度 999 都不可信；夹取后 999 → 20，仍应执行
        assertEquals(
            listOf(EditStep.TONE),
            EditPlan.of(EditAdjustments(brightness = 999), EditFilter.NONE)
        )
    }

    @Test
    fun `每一步都有中文标签`() {
        // 日志与排查都要靠它，别退化成裸枚举名
        for (step in EditStep.entries) {
            assertTrue("${step.name} 缺少中文标签", step.label.isNotBlank())
        }
    }
}
