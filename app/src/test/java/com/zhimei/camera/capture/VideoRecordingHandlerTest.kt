package com.zhimei.camera.capture

import androidx.camera.video.VideoRecordEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [VideoRecordingHandler] 的纯函数单测（M8-01）。
 *
 * 只测**不碰 Android 类**的静态函数（companion 里刻意不放任何 Android 类，见该文件注释），
 * 因此无需 Robolectric 之类的重量级依赖。
 *
 * 三组断言对应三个真会出错的地方：
 * 1. 时长显示 —— 少一位数、进位时机不对，用户一眼就能看出"计时器坏了"；
 * 2. 文件名 —— 前缀与拍照（`ZM_`）/ 编辑（`ZM_edit_`）混在一起就分不清来源；
 * 3. 结束码归类 —— 把"到上限"误判成失败，用户会以为录满那一段白录了（真丢数据的是这一类误判）。
 */
class VideoRecordingHandlerTest {

    // ===== formatDuration =====

    @Test
    fun `时长_零与不足一秒都显示为零`() {
        assertEquals("00:00", VideoRecordingHandler.formatDuration(0L))
        assertEquals("00:00", VideoRecordingHandler.formatDuration(1L))
        assertEquals("00:00", VideoRecordingHandler.formatDuration(999L))
    }

    @Test
    fun `时长_满一秒才进位`() {
        assertEquals("00:01", VideoRecordingHandler.formatDuration(1000L))
        assertEquals("00:01", VideoRecordingHandler.formatDuration(1999L))
        assertEquals("00:02", VideoRecordingHandler.formatDuration(2000L))
    }

    @Test
    fun `时长_59秒不跳成01分`() {
        // 向下取整的边界：59.999 秒仍应显示 00:59，早跳一分钟会被用户当成"计时不准"
        assertEquals("00:59", VideoRecordingHandler.formatDuration(59_999L))
        assertEquals("01:00", VideoRecordingHandler.formatDuration(60_000L))
    }

    @Test
    fun `时长_分钟两位补零`() {
        assertEquals("05:00", VideoRecordingHandler.formatDuration(5 * 60 * 1000L))
        assertEquals("10:00", VideoRecordingHandler.formatDuration(10 * 60 * 1000L))
    }

    @Test
    fun `时长_负数按零处理`() {
        // 外来输入不信任：CameraX 的计时理论上非负，但一旦为负就显示 "-1:-1" 会很扎眼
        assertEquals("00:00", VideoRecordingHandler.formatDuration(-1L))
        assertEquals("00:00", VideoRecordingHandler.formatDuration(-99999L))
    }

    @Test
    fun `时长_超过一小时不退化成两段`() {
        // 上限虽是 5 分钟，但纯函数不该在假设之外崩坏：75 分 30 秒仍按 mm:ss 表达
        val millis = (75L * 60L + 30L) * 1000L
        assertEquals("75:30", VideoRecordingHandler.formatDuration(millis))
    }

    // ===== videoFileName =====

    @Test
    fun `文件名_带视频前缀与扩展名`() {
        assertEquals(
            "ZM_VID_20260923_101530.mp4",
            VideoRecordingHandler.videoFileName("20260923_101530")
        )
    }

    @Test
    fun `文件名_与拍照和编辑稿前缀互不混淆`() {
        val video = VideoRecordingHandler.videoFileName("20260923_101530")
        assertTrue("应以 ZM_VID 开头: $video", video.startsWith(VideoRecordingHandler.PREFIX_VIDEO))
        // 照片是 ZM_20260923_101530.jpg、编辑稿是 ZM_edit_...jpg —— 三者两两不为前缀关系
        assertFalse("不能与编辑稿前缀一样", VideoRecordingHandler.PREFIX_VIDEO == "ZM_edit")
        assertFalse("不能与拍照前缀一样", VideoRecordingHandler.PREFIX_VIDEO == "ZM")
    }

    // ===== isBenignEnd（★ 最要紧的一组）=====

    @Test
    fun `结束码_正常结束算良性`() {
        assertTrue(VideoRecordingHandler.isBenignEnd(VideoRecordEvent.Finalize.ERROR_NONE))
    }

    @Test
    fun `结束码_到达上限也算良性并保存`() {
        // ★ 这两个是 CameraX 正常收尾的信号，内容有效。当成失败提示 = 告诉用户"录满白录了"
        assertTrue(
            "到达时长上限应视为正常结束",
            VideoRecordingHandler.isBenignEnd(VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED)
        )
        assertTrue(
            "到达文件体积上限应视为正常结束",
            VideoRecordingHandler.isBenignEnd(VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED)
        )
    }

    @Test
    fun `结束码_真正的失败不算良性`() {
        val failures = listOf(
            VideoRecordEvent.Finalize.ERROR_UNKNOWN,
            VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE,
            VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE,
            VideoRecordEvent.Finalize.ERROR_INVALID_OUTPUT_OPTIONS,
            VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED,
            VideoRecordEvent.Finalize.ERROR_RECORDER_ERROR,
            VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA,
            VideoRecordEvent.Finalize.ERROR_RECORDING_GARBAGE_COLLECTED
        )
        for (code in failures) {
            assertFalse(
                "${VideoRecordingHandler.errorName(code)} 不该被当成正常结束",
                VideoRecordingHandler.isBenignEnd(code)
            )
        }
    }

    // ===== errorName =====

    @Test
    fun `结束码名称_每个已知码都有可读名字`() {
        val expected = mapOf(
            VideoRecordEvent.Finalize.ERROR_NONE to "ERROR_NONE",
            VideoRecordEvent.Finalize.ERROR_UNKNOWN to "ERROR_UNKNOWN",
            VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED to "ERROR_FILE_SIZE_LIMIT_REACHED",
            VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE to "ERROR_INSUFFICIENT_STORAGE",
            VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE to "ERROR_SOURCE_INACTIVE",
            VideoRecordEvent.Finalize.ERROR_INVALID_OUTPUT_OPTIONS to "ERROR_INVALID_OUTPUT_OPTIONS",
            VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED to "ERROR_ENCODING_FAILED",
            VideoRecordEvent.Finalize.ERROR_RECORDER_ERROR to "ERROR_RECORDER_ERROR",
            VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA to "ERROR_NO_VALID_DATA",
            VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED to "ERROR_DURATION_LIMIT_REACHED",
            VideoRecordEvent.Finalize.ERROR_RECORDING_GARBAGE_COLLECTED to "ERROR_RECORDING_GARBAGE_COLLECTED"
        )
        for ((code, name) in expected) {
            assertEquals(name, VideoRecordingHandler.errorName(code))
        }
    }

    @Test
    fun `结束码名称_未知码不会抛异常`() {
        // 日志路径不该因为"相机库新加了个错误码"而崩
        val text = VideoRecordingHandler.errorName(9999)
        assertTrue("未知码应带上原值便于排查: $text", text.contains("9999"))
    }

    // ===== bitrateKbps（M8-02）=====

    @Test
    fun `码率_按字节乘八除以毫秒`() {
        // 12,706,816 字节（约 12.1MB）/ 4000ms ⇒ 25413 kbps ≈ 25Mbps
        assertEquals(25_413L, VideoRecordingHandler.bitrateKbps(12_706_816L, 4000L))
    }

    @Test
    fun `码率_能区分1080p与4K量级`() {
        // ★ 这是 M8-02 判断「4K 到底有没有生效」的依据：同样 5 秒，4K 的码率应显著更高
        val fhd = VideoRecordingHandler.bitrateKbps(6_000_000L, 5000L)
        val uhd = VideoRecordingHandler.bitrateKbps(40_000_000L, 5000L)
        assertTrue("4K 码率($uhd kbps) 应明显高于 1080p($fhd kbps)", uhd > fhd * 4)
    }

    @Test
    fun `码率_零时长与零字节都返回零`() {
        // "按下就立刻停"会产生 0 时长，不能除零崩掉
        assertEquals(0L, VideoRecordingHandler.bitrateKbps(1_000_000L, 0L))
        assertEquals(0L, VideoRecordingHandler.bitrateKbps(0L, 1000L))
        assertEquals(0L, VideoRecordingHandler.bitrateKbps(-1L, -1L))
    }

    // ===== 上限常量 =====

    @Test
    fun `时长上限是五分钟`() {
        assertEquals(5L * 60L * 1000L, VideoRecordingHandler.MAX_DURATION_MS)
    }
}
