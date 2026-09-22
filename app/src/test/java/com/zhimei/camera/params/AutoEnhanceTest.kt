package com.zhimei.camera.params

import com.zhimei.camera.beauty.BeautyProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 一键轻修（M6-08）纯函数单测。
 *
 * 这一组用例的重点不是"能跑通"，而是**守住保守性**：
 * 自动判断最容易犯的错是"判断反了"和"校正过猛"，两者都只能在单测里发现。
 */
class AutoEnhanceTest {

    // ===== 工具 =====

    private fun argb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private fun gray(v: Int) = argb(v, v, v)

    /** 构造统计结果；默认值代表"一张曝光、色彩、饱和度都正常"的照片。 */
    private fun stats(
        avgR: Float = 128f,
        avgG: Float = 128f,
        avgB: Float = 128f,
        avgLuma: Float = 128f,
        lowLuma: Float = 20f,
        highLuma: Float = 235f,
        avgSaturation: Float = 0.35f,
        sampleCount: Int = 100
    ) = AutoEnhance.Stats(
        avgR = avgR, avgG = avgG, avgB = avgB,
        avgLuma = avgLuma, lowLuma = lowLuma, highLuma = highLuma,
        avgSaturation = avgSaturation, sampleCount = sampleCount
    )

    private fun assertNear(expected: Float, actual: Float, delta: Float = 1e-4f, msg: String = "") {
        assertTrue("$msg（期望 $expected，实际 $actual）", abs(expected - actual) <= delta)
    }

    // ===== analyze =====

    @Test
    fun `统计_中性灰图`() {
        val w = 8
        val h = 8
        val pixels = IntArray(w * h) { gray(128) }
        val s = AutoEnhance.analyze(pixels, w, h)

        assertEquals(64, s.sampleCount)
        assertNear(128f, s.avgR, msg = "R 均值")
        assertNear(128f, s.avgG, msg = "G 均值")
        assertNear(128f, s.avgB, msg = "B 均值")
        assertNear(128f, s.avgLuma, msg = "亮度均值")
        assertNear(0f, s.avgSaturation, msg = "中性灰饱和度为 0")
    }

    @Test
    fun `统计_偏红图_红通道均值更高`() {
        val w = 4
        val h = 4
        val pixels = IntArray(w * h) { argb(200, 100, 100) }
        val s = AutoEnhance.analyze(pixels, w, h)

        assertNear(200f, s.avgR, msg = "R 均值")
        assertNear(100f, s.avgG, msg = "G 均值")
        assertTrue("偏红图应 R > G", s.avgR > s.avgG)
    }

    @Test
    fun `统计_动态范围_取到分位而非极值`() {
        // 95% 的像素是中灰，5% 是纯黑 + 纯白（模拟少量噪点/极值）
        val w = 20
        val h = 10
        val pixels = IntArray(w * h) { gray(128) }
        pixels[0] = gray(0)
        pixels[1] = gray(255)
        val s = AutoEnhance.analyze(pixels, w, h)

        // 分位数应贴近中灰，而不是被两个极值拉成 0~255
        assertTrue("5% 分位应偏中性（实际 ${s.lowLuma}）", s.lowLuma > 100f)
        assertTrue("95% 分位应偏中性（实际 ${s.highLuma}）", s.highLuma < 160f)
        assertTrue("动态范围应很小（实际 ${s.dynamicRange}）", s.dynamicRange < 0.3f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `统计_尺寸非法_抛异常`() {
        AutoEnhance.analyze(IntArray(16), 0, 4)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `统计_像素数组不足_抛异常`() {
        AutoEnhance.analyze(IntArray(15), 4, 4)
    }

    // ===== 白平衡 =====

    @Test
    fun `白平衡_已平衡_完全不动`() {
        val r = AutoEnhance.whiteBalance(120f, 120f, 120f)
        assertNear(1f, r.gainR, msg = "R 增益")
        assertNear(1f, r.gainG, msg = "G 增益")
        assertNear(1f, r.gainB, msg = "B 增益")
        assertFalse("无偏色时不应标为需要动手", r.active)
    }

    @Test
    fun `白平衡_微偏在死区内_不动手`() {
        // 偏 0.8% < 2% 死区 —— 这种量级的"偏色"多数是画面本身的色彩，不该当成偏色去纠正
        val r = AutoEnhance.whiteBalance(120f, 121f, 120f)
        assertFalse("死区内应视为已平衡", r.active)
        assertNear(1f, r.gainR)
        assertNear(1f, r.gainB)
    }

    @Test
    fun `白平衡_偏红_减红并加蓝`() {
        // 红多蓝少（典型的白炽灯偏暖）→ 红增益 < 1、蓝增益 > 1
        val r = AutoEnhance.whiteBalance(140f, 120f, 110f)
        assertTrue("应判定为需要动手", r.active)
        assertTrue("红多的画面应减小红增益（实际 ${r.gainR}）", r.gainR < 1f)
        assertTrue("红多的画面应提高蓝增益（实际 ${r.gainB}）", r.gainB > 1f)
        assertNear(1f, r.gainG, msg = "G 通道是基准，不应变动")
    }

    @Test
    fun `白平衡_偏蓝_方向相反`() {
        val r = AutoEnhance.whiteBalance(110f, 120f, 140f)
        assertTrue("偏蓝应提高红增益（实际 ${r.gainR}）", r.gainR > 1f)
        assertTrue("偏蓝应减小蓝增益（实际 ${r.gainB}）", r.gainB < 1f)
    }

    @Test
    fun `白平衡_极端偏色_被钳制在保守范围`() {
        // 整幅强烈偏红且蓝极少的画面（灰世界假设在这里必然失准）—— 安全网必须拦住
        val r = AutoEnhance.whiteBalance(255f, 20f, 10f)
        assertNear(AutoEnhance.WB_GAIN_MIN, r.gainR, delta = 1e-5f, msg = "红增益应贴住下限")
        assertNear(AutoEnhance.WB_GAIN_MAX, r.gainB, delta = 1e-5f, msg = "蓝增益应贴住上限")
        assertTrue("钳制后仍应在保守区间内", r.gainR >= AutoEnhance.WB_GAIN_MIN - 1e-6f)
        assertTrue("钳制后仍应在保守区间内", r.gainB <= AutoEnhance.WB_GAIN_MAX + 1e-6f)
    }

    @Test
    fun `白平衡_全黑图_不动手`() {
        val r = AutoEnhance.whiteBalance(0f, 0f, 0f)
        assertFalse("无法计算的输入应安全不动手", r.active)
        assertNear(1f, r.gainR)
        assertNear(1f, r.gainB)
    }

    // ===== 计划推导 =====

    @Test
    fun `计划_正常画面_只做锐度微调`() {
        val plan = AutoEnhance.planFrom(stats())
        assertFalse("正常画面不应做白平衡", plan.whiteBalanceActive)
        assertEquals("正常亮度不应调亮度", 0, plan.brightness)
        assertEquals("高动态范围不应加对比度", 0, plan.contrast)
        assertEquals("饱和度正常不应加饱和", 0, plan.saturation)
        assertEquals("锐度应为固定保守值", AutoEnhance.SHARPNESS, plan.sharpness)
        assertTrue("有锐度微调 ⇒ 仍需处理", plan.toneActive)
    }

    @Test
    fun `计划_偏暗_提亮到上限`() {
        val plan = AutoEnhance.planFrom(stats(avgLuma = 55f))
        assertEquals(AutoEnhance.MAX_BRIGHTNESS, plan.brightness)
    }

    @Test
    fun `计划_略暗_小幅提亮`() {
        val plan = AutoEnhance.planFrom(stats(avgLuma = 80f))
        assertTrue("略暗应小幅提亮（实际 ${plan.brightness}）", plan.brightness in 1..AutoEnhance.MAX_BRIGHTNESS)
    }

    @Test
    fun `计划_过亮_小幅压暗`() {
        val plan = AutoEnhance.planFrom(stats(avgLuma = 205f))
        assertTrue("过亮应小幅压暗（实际 ${plan.brightness}）", plan.brightness < 0)
        assertTrue(
            "压暗幅度必须保守（实际 ${plan.brightness}）",
            -plan.brightness <= AutoEnhance.MAX_BRIGHTNESS
        )
    }

    @Test
    fun `计划_灰平画面_加对比度`() {
        // 动态范围只有 (140-120)/255 = 0.08，典型的"发灰"
        val plan = AutoEnhance.planFrom(stats(lowLuma = 120f, highLuma = 140f))
        assertEquals(AutoEnhance.MAX_CONTRAST, plan.contrast)
    }

    @Test
    fun `计划_动态范围充裕_不加对比度`() {
        val plan = AutoEnhance.planFrom(stats(lowLuma = 10f, highLuma = 245f))
        assertEquals("对比度已经足够时不该再拉", 0, plan.contrast)
    }

    @Test
    fun `计划_低饱和_增饱和但不超过上限`() {
        val plan = AutoEnhance.planFrom(stats(avgSaturation = 0.05f))
        assertTrue("低饱和应增饱和（实际 ${plan.saturation}）", plan.saturation > 0)
        assertTrue(
            "增饱和幅度必须保守（实际 ${plan.saturation}）",
            plan.saturation <= AutoEnhance.MAX_SATURATION
        )
    }

    @Test
    fun `计划_空统计_返回无操作`() {
        val plan = AutoEnhance.planFrom(stats(sampleCount = 0))
        assertEquals(AutoEnhance.NO_OP, plan)
        assertFalse("空输入不应触发任何处理", plan.toneActive)
    }

    @Test
    fun `计划_所有调节量都在保守范围内`() {
        // 扫一组极端组合，断言任何输入下都不会出现"猛修"
        val lumas = listOf(0f, 40f, 88f, 128f, 186f, 230f, 255f)
        val ranges = listOf(0f to 255f, 100f to 130f, 60f to 200f)
        val sats = listOf(0f, 0.1f, 0.3f, 0.9f)
        for (luma in lumas) {
            for ((low, high) in ranges) {
                for (sat in sats) {
                    val plan = AutoEnhance.planFrom(
                        stats(avgLuma = luma, lowLuma = low, highLuma = high, avgSaturation = sat)
                    )
                    assertTrue(
                        "亮度越界: luma=$luma → ${plan.brightness}",
                        abs(plan.brightness) <= AutoEnhance.MAX_BRIGHTNESS
                    )
                    assertTrue(
                        "对比度越界: ${plan.contrast}",
                        abs(plan.contrast) <= AutoEnhance.MAX_CONTRAST
                    )
                    assertTrue(
                        "饱和度越界: ${plan.saturation}",
                        abs(plan.saturation) <= AutoEnhance.MAX_SATURATION
                    )
                    assertTrue(
                        "白平衡增益越界: ${plan.gainR}/${plan.gainB}",
                        plan.gainR >= AutoEnhance.WB_GAIN_MIN - 1e-5f &&
                                plan.gainR <= AutoEnhance.WB_GAIN_MAX + 1e-5f &&
                                plan.gainB >= AutoEnhance.WB_GAIN_MIN - 1e-5f &&
                                plan.gainB <= AutoEnhance.WB_GAIN_MAX + 1e-5f
                    )
                    assertTrue(
                        "锐度越界: ${plan.sharpness}",
                        plan.sharpness in 0..AutoEnhance.SHARPNESS
                    )
                }
            }
        }
    }

    @Test
    fun `计划摘要_包含关键参数`() {
        val plan = AutoEnhance.planFrom(stats(avgR = 140f, avgG = 120f, avgB = 110f))
        val text = plan.describe()
        assertTrue("摘要应提到白平衡（实际：$text）", text.contains("白平衡"))
        assertTrue("摘要应提到锐度（实际：$text）", text.contains("锐度"))
    }

    // ===== 合并 =====

    @Test
    fun `合并_用户值与增量相加`() {
        assertEquals(5, AutoEnhance.mergeLevel(3, 2))
        assertEquals(-3, AutoEnhance.mergeLevel(-1, -2))
    }

    @Test
    fun `合并_越界收敛到UI口径`() {
        assertEquals(AutoEnhance.LEVEL_MAX, AutoEnhance.mergeLevel(18, 6))
        assertEquals(AutoEnhance.LEVEL_MIN, AutoEnhance.mergeLevel(-18, -6))
    }

    @Test
    fun `合并美颜_兜底档位生效`() {
        val plan = AutoEnhance.planFrom(stats())
        val merged = AutoEnhance.mergeBeauty(BeautyProcessor.BeautySettings(), plan)
        assertEquals("磨皮兜底档", AutoEnhance.BEAUTY_SMOOTH_FLOOR, merged.smoothLevel)
        assertEquals("美白兜底档", AutoEnhance.BEAUTY_WHITEN_FLOOR, merged.whitenLevel)
    }

    @Test
    fun `合并美颜_不削减用户已调高的档位`() {
        val plan = AutoEnhance.planFrom(stats())
        val user = BeautyProcessor.BeautySettings(smoothLevel = 2, whitenLevel = 2)
        val merged = AutoEnhance.mergeBeauty(user, plan)
        assertEquals("用户的磨皮档位不能被轻修降低", 2, merged.smoothLevel)
        assertEquals("用户的美白档位不能被轻修降低", 2, merged.whitenLevel)
    }

    @Test
    fun `合并美颜_大眼与瘦脸不受轻修影响`() {
        val plan = AutoEnhance.planFrom(stats())
        val user = BeautyProcessor.BeautySettings(eyeLevel = 2, slimLevel = 1)
        val merged = AutoEnhance.mergeBeauty(user, plan)
        assertEquals("轻修不该动大眼", 2, merged.eyeLevel)
        assertEquals("轻修不该动瘦脸", 1, merged.slimLevel)
    }

    // ===== 中性判定 =====

    @Test
    fun `中性增益判定_带容差`() {
        assertTrue(AutoEnhance.isNeutralGain(1f))
        assertTrue("千分级偏差视为中性", AutoEnhance.isNeutralGain(1.001f))
        assertFalse("5% 偏差不是中性", AutoEnhance.isNeutralGain(1.05f))
    }

    @Test
    fun `中性增益数组判定_长度必须为3`() {
        assertTrue(AutoEnhance.isNeutralGains(floatArrayOf(1f, 1f, 1f)))
        assertFalse(AutoEnhance.isNeutralGains(floatArrayOf(1f, 1f)))
        assertFalse(AutoEnhance.isNeutralGains(floatArrayOf(1f, 1.05f, 1f)))
    }
}
