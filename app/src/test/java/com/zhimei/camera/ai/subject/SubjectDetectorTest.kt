package com.zhimei.camera.ai.subject

import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 主体检测器纯函数的单元测试（M2-02）。
 *
 * 只测 [SubjectDetector.maskToBox]（掩码→包围框）与 [SubjectDetector.smoothBox]
 * （指数平滑）这两个纯函数 —— 它们不依赖 Android，可在 JVM 直接跑。
 * 模型推理本身依赖真机，不在单测范围（由 M1-03 的启动自检覆盖）。
 */
class SubjectDetectorTest {

    // ===== 掩码 → 包围框 =====

    @Test
    fun `掩码全前景_框覆盖整个画面`() {
        val mask = FloatArray(16 * 16) { 1.0f }
        val box = SubjectDetector.maskToBox(mask, 16, 16, 1)
        assertNotNull(box)
        assertEquals(0f, box!!.left, 1e-6f)
        assertEquals(0f, box.top, 1e-6f)
        assertEquals(15f / 16f, box.right, 1e-6f)
        assertEquals(15f / 16f, box.bottom, 1e-6f)
    }

    @Test
    fun `掩码无前景_返回null`() {
        val mask = FloatArray(16 * 16) { 0.0f }
        assertNull(SubjectDetector.maskToBox(mask, 16, 16, 1))
    }

    @Test
    fun `掩码前景在中央_框正确`() {
        val w = 16
        val h = 16
        val mask = FloatArray(w * h) { 0.0f }
        // 前景填 x=4..11, y=4..11（8×8=64 像素）
        for (y in 4..11) {
            for (x in 4..11) {
                mask[y * w + x] = 1.0f
            }
        }
        val box = SubjectDetector.maskToBox(mask, w, h, 1)
        assertNotNull(box)
        assertEquals(4f / 16f, box!!.left, 1e-6f)
        assertEquals(4f / 16f, box.top, 1e-6f)
        assertEquals(11f / 16f, box.right, 1e-6f)
        assertEquals(11f / 16f, box.bottom, 1e-6f)
    }

    @Test
    fun `阈值边界_恰好等于阈值不算前景`() {
        val w = 16
        val h = 16
        val mask = FloatArray(w * h) { 0.5f } // 全部恰好等于阈值
        assertNull(SubjectDetector.maskToBox(mask, w, h, 1, threshold = 0.5f))
    }

    @Test
    fun `前景像素不足_返回null`() {
        val w = 16
        val h = 16
        val mask = FloatArray(w * h) { 0.0f }
        mask[0] = 1.0f // 仅 1 个前景像素，远小于 64
        assertNull(SubjectDetector.maskToBox(mask, w, h, 1))
    }

    @Test
    fun `多通道_取第0通道`() {
        val w = 16
        val h = 16
        val channels = 2
        val mask = FloatArray(w * h * channels) { 0.0f }
        // 第 0 通道填前景（x=4..11, y=4..11），第 1 通道全 0
        for (y in 4..11) {
            for (x in 4..11) {
                mask[(y * w + x) * channels] = 1.0f
            }
        }
        val box = SubjectDetector.maskToBox(mask, w, h, channels)
        assertNotNull(box)
        assertEquals(4f / 16f, box!!.left, 1e-6f)
        assertEquals(11f / 16f, box.right, 1e-6f)
    }

    @Test
    fun `非法入参_宽为0返回null`() {
        assertNull(SubjectDetector.maskToBox(FloatArray(16), 0, 16, 1))
    }

    @Test
    fun `非法入参_掩码长度不足返回null`() {
        assertNull(SubjectDetector.maskToBox(FloatArray(10), 16, 16, 1))
    }

    // ===== 指数平滑 =====

    @Test
    fun `平滑_首次返回当前框副本`() {
        val current = SubjectBox(0.1f, 0.2f, 0.8f, 0.9f)
        val result = SubjectDetector.smoothBox(null, current, 0.35f)
        assertEquals(current, result)
    }

    @Test
    fun `平滑_EMA插值正确`() {
        val prev = SubjectBox(0f, 0f, 1f, 1f)
        val current = SubjectBox(0.5f, 0.5f, 1f, 1f)
        // alpha=0.5：left = 0*0.5 + 0.5*0.5 = 0.25；right = 1*0.5 + 1*0.5 = 1.0
        val result = SubjectDetector.smoothBox(prev, current, 0.5f)
        assertEquals(0.25f, result.left, 1e-6f)
        assertEquals(0.25f, result.top, 1e-6f)
        assertEquals(1.0f, result.right, 1e-6f)
        assertEquals(1.0f, result.bottom, 1e-6f)
    }

    @Test
    fun `平滑_alpha为1直接采用当前框`() {
        val prev = SubjectBox(0f, 0f, 1f, 1f)
        val current = SubjectBox(0.3f, 0.3f, 0.7f, 0.7f)
        val result = SubjectDetector.smoothBox(prev, current, 1f)
        assertEquals(current, result)
    }

    @Test
    fun `平滑_alpha为0保持上一帧`() {
        val prev = SubjectBox(0f, 0f, 1f, 1f)
        val current = SubjectBox(0.3f, 0.3f, 0.7f, 0.7f)
        val result = SubjectDetector.smoothBox(prev, current, 0f)
        assertEquals(prev, result)
    }

    @Test
    fun `平滑_alpha越界收敛到1`() {
        val prev = SubjectBox(0f, 0f, 1f, 1f)
        val current = SubjectBox(0.3f, 0.3f, 0.7f, 0.7f)
        val result = SubjectDetector.smoothBox(prev, current, 5f) // 越界 → 收敛到 1
        assertEquals(current, result)
    }

    @Test
    fun `平滑_alpha越界收敛到0`() {
        val prev = SubjectBox(0f, 0f, 1f, 1f)
        val current = SubjectBox(0.3f, 0.3f, 0.7f, 0.7f)
        val result = SubjectDetector.smoothBox(prev, current, -1f) // 越界 → 收敛到 0
        assertEquals(prev, result)
    }

    // ===== 多类分割 → 前景掩码（M6-06 换模型新增） =====

    @Test
    fun `前景掩码_6类取背景的补`() {
        val w = 4
        val h = 4
        val ch = 6
        val mask = FloatArray(w * h * ch) { 0.0f }
        // 第 0 通道（背景）填 0.2 → 前景应为 1 - 0.2 = 0.8
        for (i in 0 until w * h) mask[i * ch] = 0.2f
        val fg = SubjectDetector.toForegroundMask(mask, w, h, ch)
        assertNotNull(fg)
        assertEquals(w * h, fg!!.size)
        for (v in fg) assertEquals(0.8f, v, 1e-6f)
    }

    @Test
    fun `前景掩码_背景概率为1则前景为0`() {
        val w = 2
        val h = 2
        val ch = 6
        val mask = FloatArray(w * h * ch) { 0.0f }
        for (i in 0 until w * h) mask[i * ch] = 1.0f // 全是背景
        val fg = SubjectDetector.toForegroundMask(mask, w, h, ch)!!
        for (v in fg) assertEquals(0.0f, v, 1e-6f)
    }

    @Test
    fun `前景掩码_单通道原样复用同一对象`() {
        val mask = FloatArray(16) { 0.5f }
        val fg = SubjectDetector.toForegroundMask(mask, 4, 4, 1)
        assertNotNull(fg)
        assertTrue("单通道应直接复用原数组，避免无谓分配", fg === mask)
    }

    @Test
    fun `前景掩码_非法入参返回null`() {
        assertNull(SubjectDetector.toForegroundMask(FloatArray(10), 4, 4, 6)) // 长度不足
        assertNull(SubjectDetector.toForegroundMask(FloatArray(16), 0, 4, 1)) // 宽为 0
        assertNull(SubjectDetector.toForegroundMask(FloatArray(16), 4, 4, 0)) // 通道为 0
    }
}
