package com.zhimei.camera.editor

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 智能裁剪建议框测试（M6-06）。
 *
 * 这里刻意只用**纯函数**：`SmartCrop` 不碰 `android.graphics.Rect`/`Bitmap` 等 Android 类，
 * 所以能在 JVM 上直接跑（Android 类在单测里是 stub，会报 "not implemented"）。
 *
 * 断言的写法统一用 `assertTrue(容差比较)` 而不是精确相等 ——
 * 归一化坐标要经历"像素往返换算"，浮点误差是必然的（本项目已有先例：
 * `0.5f + 0.08f` 减回 `0.5f` 会比 `0.08f` 小 1.5e-8，精确比较会给出几乎看不懂的失败）。
 */
class SmartCropTest {

    private val imgW = 4000
    private val imgH = 3000

    // ---------------------------------------------------------------- 工具

    private fun assertNear(msg: String, expected: Float, actual: Float, eps: Float = 1e-3f) {
        assertTrue("$msg：期望 $expected，实际 $actual（差 ${abs(expected - actual)}）", abs(expected - actual) <= eps)
    }

    private fun assertBox(msg: String, expected: CropBox, actual: CropBox?, eps: Float = 1e-3f) {
        assertNotNull("$msg：期望非空，实际为 null", actual)
        val a = actual!!
        assertNear("$msg left", expected.left, a.left, eps)
        assertNear("$msg top", expected.top, a.top, eps)
        assertNear("$msg right", expected.right, a.right, eps)
        assertNear("$msg bottom", expected.bottom, a.bottom, eps)
    }

    /** 断言框合法：落在 0..1 内、边长不小于最小边长。 */
    private fun assertLegal(msg: String, box: CropBox) {
        assertTrue("$msg：left=${box.left} 越界", box.left >= -1e-5f)
        assertTrue("$msg：top=${box.top} 越界", box.top >= -1e-5f)
        assertTrue("$msg：right=${box.right} 越界", box.right <= 1f + 1e-5f)
        assertTrue("$msg：bottom=${box.bottom} 越界", box.bottom <= 1f + 1e-5f)
        assertTrue("$msg：宽 ${box.width} 小于最小边", box.width >= EditorGeometry.MIN_SIZE - 1e-5f)
        assertTrue("$msg：高 ${box.height} 小于最小边", box.height >= EditorGeometry.MIN_SIZE - 1e-5f)
    }

    // ---------------------------------------------------------------- 比例吸附

    @Test
    fun `吸附_接近标准比例就吸过去`() {
        assertNear("1.03 → 1:1", 1f, SmartCrop.snapRatio(1.03f))
        assertNear("1.35 → 4:3", 4f / 3f, SmartCrop.snapRatio(1.35f))
        assertNear("0.74 → 3:4", 3f / 4f, SmartCrop.snapRatio(0.74f))
        assertNear("1.72 → 16:9", 16f / 9f, SmartCrop.snapRatio(1.72f))
        assertNear("0.57 → 9:16", 9f / 16f, SmartCrop.snapRatio(0.57f))
    }

    @Test
    fun `吸附_不接近时夹到合理范围`() {
        assertNear("2.5 夹到上限 2", SmartCrop.MAX_FREE_RATIO, SmartCrop.snapRatio(2.5f))
        assertNear("0.1 夹到下限 0.5", SmartCrop.MIN_FREE_RATIO, SmartCrop.snapRatio(0.1f))
        // 1.5 离 4:3(1.333) 差 12.5%、离 16:9(1.778) 差 15.6%，都超出容差 → 原样保留
        assertNear("1.5 保持原值", 1.5f, SmartCrop.snapRatio(1.5f))
    }

    @Test
    fun `吸附_非法输入回退到1比1`() {
        assertNear("0", 1f, SmartCrop.snapRatio(0f))
        assertNear("负数", 1f, SmartCrop.snapRatio(-3f))
        assertNear("NaN", 1f, SmartCrop.snapRatio(Float.NaN))
    }

    // ---------------------------------------------------------------- 居中主体

    @Test
    fun `主体居中_建议框居中且框住主体`() {
        val subject = CropBox(0.4f, 0.4f, 0.6f, 0.6f)   // 居中，20%×20%
        val box = SmartCrop.suggest(subject, null, imgW, imgH)
        assertBox("居中主体", CropBox(0.35294f, 0.35294f, 0.64706f, 0.64706f), box)
        assertTrue("建议框必须框住主体", SmartCrop.covers(box!!, subject))
        assertLegal("居中主体", box)
        // 主体形状接近 1:1.33 → 吸附到 4:3
        assertNear("宽高比 = 4:3", 4f / 3f, box.width * imgW / (box.height * imgH), 0.01f)
    }

    @Test
    fun `主体居中_框也确实居中`() {
        val box = SmartCrop.suggest(CropBox(0.4f, 0.4f, 0.6f, 0.6f), null, imgW, imgH)!!
        assertNear("左右对称", box.left, 1f - box.right, 1e-3f)
        assertNear("上下对称", box.top, 1f - box.bottom, 1e-3f)
    }

    // ---------------------------------------------------------------- 主体偏边

    @Test
    fun `主体偏左上_框贴左上角并完整包含主体`() {
        val subject = CropBox(0.02f, 0.05f, 0.32f, 0.55f)
        val box = SmartCrop.suggest(subject, null, imgW, imgH)
        assertBox("偏左上", CropBox(0f, 0f, 0.44118f, 0.78431f), box)
        assertTrue("必须框住主体", SmartCrop.covers(box!!, subject))
        assertLegal("偏左上", box)
    }

    @Test
    fun `主体偏右下_框贴右下角并完整包含主体`() {
        val subject = CropBox(0.68f, 0.45f, 0.98f, 0.95f)
        val box = SmartCrop.suggest(subject, null, imgW, imgH)!!
        assertNear("right 贴到 1", 1f, box.right, 1e-3f)
        assertNear("bottom 贴到 1", 1f, box.bottom, 1e-3f)
        assertTrue("必须框住主体", SmartCrop.covers(box, subject))
        assertLegal("偏右下", box)
    }

    @Test
    fun `主体贴边_不会把框推出画布`() {
        // 主体左上角正好在 (0,0)
        val subject = CropBox(0f, 0f, 0.25f, 0.4f)
        val box = SmartCrop.suggest(subject, null, imgW, imgH)!!
        assertLegal("贴边主体", box)
        assertTrue("必须框住主体", SmartCrop.covers(box, subject))
    }

    // ---------------------------------------------------------------- 比例锁定

    @Test
    fun `锁定1比1_输出像素比例为1`() {
        val box = SmartCrop.suggest(CropBox(0.3f, 0.4f, 0.7f, 0.8f), 1f, imgW, imgH)!!
        assertNear("像素宽高比 = 1", 1f, box.width * imgW / (box.height * imgH), 0.01f)
        assertBox("1:1 取框", CropBox(0.20588f, 0.20784f, 0.79412f, 0.99216f), box)
        assertLegal("1:1", box)
    }

    @Test
    fun `锁定16比9_输出比例正确且不越界`() {
        val subject = CropBox(0.3f, 0.4f, 0.7f, 0.8f)
        val box = SmartCrop.suggest(subject, 16f / 9f, imgW, imgH)!!
        assertNear("像素宽高比 = 16:9", 16f / 9f, box.width * imgW / (box.height * imgH), 0.01f)
        assertTrue("必须框住主体", SmartCrop.covers(box, subject))
        assertLegal("16:9", box)
    }

    @Test
    fun `锁定3比4_竖构图按主体取框`() {
        val subject = CropBox(0.35f, 0.3f, 0.65f, 0.7f)
        val box = SmartCrop.suggest(subject, 3f / 4f, imgW, imgH)!!
        assertNear("像素宽高比 = 3:4", 3f / 4f, box.width * imgW / (box.height * imgH), 0.01f)
        assertTrue("必须框住主体", SmartCrop.covers(box, subject))
        assertLegal("3:4", box)
    }

    // ---------------------------------------------------------------- 自由模式

    @Test
    fun `自由模式_竖长主体得到竖构图`() {
        // 人像分割出来的主体通常是"整个人"，形状竖长 → 应该给出竖构图（而不是硬套原图 4:3）
        val subject = CropBox(0.4f, 0.1f, 0.6f, 0.9f)
        val box = SmartCrop.suggest(subject, null, imgW, imgH)!!
        assertTrue("应为竖构图（高 > 宽）", box.height > box.width)
        assertBox("竖长主体", CropBox(0.3125f, 0f, 0.6875f, 1f), box)
        assertTrue("必须框住主体", SmartCrop.covers(box, subject))
    }

    @Test
    fun `自由模式_横长主体得到横构图`() {
        val subject = CropBox(0.1f, 0.4f, 0.9f, 0.6f)
        val box = SmartCrop.suggest(subject, null, imgW, imgH)!!
        assertTrue("应为横构图（宽 > 高）", box.width > box.height)
        assertTrue("必须框住主体", SmartCrop.covers(box, subject))
    }

    // ---------------------------------------------------------------- 留白

    @Test
    fun `留白_主体占裁剪框比例等于1减两倍margin`() {
        val margin = 0.2f
        val subject = CropBox(0.45f, 0.45f, 0.55f, 0.55f)
        val box = SmartCrop.suggest(subject, null, imgW, imgH, margin)!!
        // 比例锁定到 4:3，所以只有"受限的那一边"严格等于 1-2m；这里主体形状本就是 4:3，两边都成立
        val ratioW = subject.width / box.width
        val ratioH = subject.height / box.height
        assertNear("主体占框宽", 1f - 2f * margin, ratioW, 0.01f)
        assertNear("主体占框高", 1f - 2f * margin, ratioH, 0.01f)
    }

    @Test
    fun `留白_默认值下主体不被裁掉`() {
        val subject = CropBox(0.3f, 0.3f, 0.6f, 0.7f)
        val box = SmartCrop.suggest(subject, null, imgW, imgH)!!
        // 主体四周都应留出空隙（不是贴着框边）
        assertTrue("左侧应留白", box.left < subject.left)
        assertTrue("上方应留白", box.top < subject.top)
        assertTrue("右侧应留白", box.right > subject.right)
        assertTrue("下方应留白", box.bottom > subject.bottom)
    }

    // ---------------------------------------------------------------- 拒绝建议

    @Test
    fun `主体过小_不给建议`() {
        assertNull("面积 0.25% < 0.5%", SmartCrop.suggest(CropBox(0.5f, 0.5f, 0.55f, 0.55f), null, imgW, imgH))
    }

    @Test
    fun `主体几乎整图_判为分割失效_不给建议`() {
        assertNull("面积 96% > 92%", SmartCrop.suggest(CropBox(0.01f, 0.01f, 0.99f, 0.99f), null, imgW, imgH))
    }

    @Test
    fun `图像尺寸非法_不给建议`() {
        val subject = CropBox(0.4f, 0.4f, 0.6f, 0.6f)
        assertNull("宽为 0", SmartCrop.suggest(subject, null, 0, imgH))
        assertNull("高为 0", SmartCrop.suggest(subject, null, imgW, 0))
        assertNull("负尺寸", SmartCrop.suggest(subject, null, -10, -10))
    }

    @Test
    fun `主体框为空_不给建议`() {
        assertNull("零面积", SmartCrop.suggest(CropBox(0.5f, 0.5f, 0.5f, 0.5f), null, imgW, imgH))
        assertNull("反向框", SmartCrop.suggest(CropBox(0.6f, 0.6f, 0.4f, 0.4f), null, imgW, imgH))
    }

    @Test
    fun `主体框越界_先夹回图内再处理`() {
        // 上游若给来越界框（例如坐标系换算写错），也不应该产出越界结果
        val box = SmartCrop.suggest(CropBox(-0.1f, -0.1f, 0.3f, 0.3f), null, imgW, imgH)
        assertNotNull("夹回后仍应给出建议", box)
        assertLegal("越界主体", box!!)
    }

    @Test
    fun `锁定比例装不下主体_不给建议`() {
        // 横长条主体（占满整宽）+ 9:16 竖构图：竖框的宽度根本容不下这个主体
        val wideSubject = CropBox(0.02f, 0.45f, 0.98f, 0.55f)
        assertNull(
            "横长主体配竖构图应拒绝（否则会给出一个没框住主体的框）",
            SmartCrop.suggest(wideSubject, 9f / 16f, imgW, imgH)
        )
        // 同一个主体换横构图就能装下
        assertNotNull(
            "同一主体配 16:9 应给出建议",
            SmartCrop.suggest(wideSubject, 16f / 9f, imgW, imgH)
        )
    }

    // ---------------------------------------------------------------- 性质测试

    @Test
    fun `任意合法输入_结果始终在界内且框住主体`() {
        val subjects = listOf(
            CropBox(0f, 0f, 1f, 1f) to "整图（应被拒）",
            CropBox(0.02f, 0.02f, 0.3f, 0.3f) to "左上",
            CropBox(0.7f, 0.7f, 0.95f, 0.95f) to "右下",
            CropBox(0.4f, 0.05f, 0.6f, 0.95f) to "竖长条",
            CropBox(0.05f, 0.4f, 0.95f, 0.6f) to "横长条",
            CropBox(0.25f, 0.35f, 0.75f, 0.65f) to "居中偏大",
            CropBox(0.45f, 0.45f, 0.55f, 0.55f) to "居中小块"
        )
        val ratios = listOf<Float?>(null, 1f, 4f / 3f, 3f / 4f, 16f / 9f, 9f / 16f)
        var produced = 0
        for ((subject, label) in subjects) {
            for (ratio in ratios) {
                val box = SmartCrop.suggest(subject, ratio, imgW, imgH) ?: continue
                produced++
                val tag = "$label / 比例=${ratio ?: "自由"}"
                assertLegal(tag, box)
                assertTrue("$tag：建议框必须框住主体 box=$box subject=$subject", SmartCrop.covers(box, subject))
                if (ratio != null) {
                    assertNear(
                        "$tag：应保持锁定比例",
                        ratio,
                        box.width * imgW / (box.height * imgH),
                        0.02f
                    )
                }
            }
        }
        assertTrue("至少应有一半组合给出建议（否则算法等于不干活）", produced >= 20)
    }

    @Test
    fun `covers_边界判定与容差`() {
        assertTrue("完全包含", SmartCrop.covers(CropBox(0.1f, 0.1f, 0.9f, 0.9f), CropBox(0.2f, 0.2f, 0.8f, 0.8f)))
        assertTrue("刚好贴边", SmartCrop.covers(CropBox(0.2f, 0.2f, 0.8f, 0.8f), CropBox(0.2f, 0.2f, 0.8f, 0.8f)))
        assertTrue(
            "浮点误差内仍算包含",
            SmartCrop.covers(CropBox(0.2f, 0.2f, 0.8f, 0.8f), CropBox(0.2f - 1e-6f, 0.2f, 0.8f + 1e-6f, 0.8f))
        )
        assertTrue("右边没包住", !SmartCrop.covers(CropBox(0.1f, 0.1f, 0.5f, 0.5f), CropBox(0.2f, 0.2f, 0.8f, 0.8f)))
        assertTrue("上边没包住", !SmartCrop.covers(CropBox(0.3f, 0.3f, 0.9f, 0.9f), CropBox(0.2f, 0.2f, 0.8f, 0.8f)))
    }
}
