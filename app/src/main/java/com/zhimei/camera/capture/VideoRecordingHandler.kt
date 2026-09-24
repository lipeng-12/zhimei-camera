package com.zhimei.camera.capture

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import com.zhimei.camera.image.ImageIo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 视频录制编排（M8-01 视频录制管线）。
 *
 * ## 职责边界
 * **只管"这一次录制"**：开始、停止、把时长报给 UI、结束时把结果说清楚。
 * 相机怎么绑（绑几路流）、录制按钮长什么样、模式怎么切，全都不属于本类。
 *
 * ## 时长从哪来（★ 刻意不自己计时）
 * 用 CameraX 的 [VideoRecordEvent.Status] 回执里的 `recordedDurationNanos` ——
 * 它是**编码器实际写入的时长**，而不是"从按下按钮到现在过了多久"：
 * - 编码器启动有一小段延迟，自带计时器会把这一两百毫秒也算进去；
 * - 将来若加上暂停/恢复，自带计时器必然算错，而回执天然正确。
 *
 * Status 事件回调**很频繁**，所以只在"整秒发生变化"时才上报 UI ——
 * 既避免每秒几十次 UI 刷新，也避免把日志刷屏（项目日志规约明确禁止这类高频输出）。
 *
 * ## 无声录制（降级而非失败）
 * 没有录音权限时**不拒绝录制**，改为 [PendingRecording.withAudioEnabled] 不调用，
 * 录一段无声视频并提示用户 —— 一个可选权限不该把主功能拦死。
 *
 * ## 时长上限
 * 5 分钟（[MAX_DURATION_MS]）。本 App 以拍照为主，录制定位为"随手拍一段"；
 * 设上限是为了避免误触后长时间占用存储与电量。到达上限时 CameraX 会正常结束并**保存已录内容**，
 * 这时 [VideoRecordEvent.Finalize.error] 是 `ERROR_DURATION_LIMIT_REACHED` 而非 `ERROR_NONE` ——
 * ★ 它**不是失败**（见 [isBenignEnd]），若把它当失败提示，用户会以为 5 分钟白录了。
 *
 * ## 线程
 * [start] 内部把事件回调派发到主线程（[ContextCompat.getMainExecutor]），所以所有回调都在主线程；
 * [start] / [stop] / [release] 本身也应在主线程调用。
 *
 * ## 日志级别
 * - `i`：开始录制、录制完成/自动保存（里程碑，含时长与体积）
 * - `d`：忽略的重复操作、停止请求
 * - `v`：录制中每秒一次（时长、已写字节）
 * - `w`：无录音权限、录制被中途打断
 * - `e`：开始失败、录制失败
 */
class VideoRecordingHandler(
    private val context: Context,
    private val getVideoCapture: () -> VideoCapture<Recorder>?,
    private val hasAudioPermission: () -> Boolean,
    private val onRecordingStarted: () -> Unit = {},
    private val onRecordingFinished: () -> Unit = {},
    private val onDurationChanged: (String) -> Unit = {},
    private val onSaved: (Uri) -> Unit = {},
    private val onToast: (String) -> Unit = {}
) {

    companion object {
        private const val TAG = "VideoRecordingHandler"

        /** 文件名前缀（与 `ImageIo.PREFIX_CAPTURE` / `PREFIX_EDIT` 同一套命名约定，一眼能分清来源） */
        const val PREFIX_VIDEO = "ZM_VID"

        /** 单段录制时长上限（见类注释） */
        const val MAX_DURATION_MS = 5 * 60 * 1000L

        /**
         * 毫秒 → `mm:ss`。
         *
         * 纯函数（不碰 Android 类），由单测锁死：负数按 0 处理、59.9 秒显示 `00:59`（向下取整，
         * 不能在 59 秒时就跳到 01:00）、超过一小时也不会退化成两段（`75:30`）。
         */
        fun formatDuration(millis: Long): String {
            val safe = if (millis < 0L) 0L else millis
            val totalSeconds = safe / 1000L
            val minutes = totalSeconds / 60L
            val seconds = totalSeconds % 60L
            return String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
        }

        /** 录制文件名，如 `ZM_VID_20260923_101530.mp4`。 */
        fun videoFileName(timestamp: String): String = "${PREFIX_VIDEO}_$timestamp.mp4"

        /**
         * CameraX 结束码 → 可读名字（日志用）。纯函数，单测覆盖到每个分支。
         */
        fun errorName(code: Int): String = when (code) {
            VideoRecordEvent.Finalize.ERROR_NONE -> "ERROR_NONE"
            VideoRecordEvent.Finalize.ERROR_UNKNOWN -> "ERROR_UNKNOWN"
            VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED -> "ERROR_FILE_SIZE_LIMIT_REACHED"
            VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE -> "ERROR_INSUFFICIENT_STORAGE"
            VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE -> "ERROR_SOURCE_INACTIVE"
            VideoRecordEvent.Finalize.ERROR_INVALID_OUTPUT_OPTIONS -> "ERROR_INVALID_OUTPUT_OPTIONS"
            VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED -> "ERROR_ENCODING_FAILED"
            VideoRecordEvent.Finalize.ERROR_RECORDER_ERROR -> "ERROR_RECORDER_ERROR"
            VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA -> "ERROR_NO_VALID_DATA"
            VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED -> "ERROR_DURATION_LIMIT_REACHED"
            VideoRecordEvent.Finalize.ERROR_RECORDING_GARBAGE_COLLECTED -> "ERROR_RECORDING_GARBAGE_COLLECTED"
            else -> "ERROR_未知($code)"
        }

        /**
         * 平均码率（kbps）= 字节数 × 8 ÷ 时长(ms)。
         *
         * 用途：CameraX **不回报最终生效的画质档位**（我们只请求 UHD，实际可能是 FHD），
         * 而码率是可靠旁证 —— 4K 约 30~50Mbps、1080p 约 10~20Mbps，
         * 真机跑一次看日志就能判断"4K 到底生效没有"。
         *
         * 时长为 0（按下就立刻停）时返回 0，避免除零。
         */
        fun bitrateKbps(bytes: Long, durationMs: Long): Long {
            if (bytes <= 0L || durationMs <= 0L) return 0L
            return bytes * 8L / durationMs
        }

        /**
         * 结束码是否是"**正常结束**"（内容有效、应当保存）。
         *
         * ★ 这两个上限错误码**不是失败**：CameraX 到达上限时会正常收尾并写出文件。
         * 把它们当失败提示，用户会以为录到上限那一段白录了。
         */
        fun isBenignEnd(code: Int): Boolean =
            code == VideoRecordEvent.Finalize.ERROR_NONE ||
                    code == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED ||
                    code == VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED

        /** 上一条 Toast 的用时上限（避免同类提示刷屏）。 */
        private const val TOAST_THROTTLE_MS = 1500L
    }

    private val mainExecutor = ContextCompat.getMainExecutor(context)

    /**
     * 视频存放目录：`Movies/ZhimeiCamera`（目录名与 `ImageIo.ALBUM_SUBDIR` 一致）。
     *
     * ★ 刻意放**实例字段**而不是 companion：`Environment` 是 Android 类，
     * 一旦放进 companion，单测里访问**任意**静态纯函数也会触发 companion 初始化，
     * 于是 `Environment.DIRECTORY_MOVIES` 在 JVM 上取不到值（"not mocked" 或 null）。
     */
    private val videoSubdir = "${Environment.DIRECTORY_MOVIES}/${ImageIo.ALBUM_SUBDIR}"

    /** 本次录制的文件名（日志与提示用）。 */
    private var pendingFileName = ""

    /** 当前录制会话。非 null 即"正在录制（含按下到编码器就绪之间的那一小段）"。 */
    private var recording: Recording? = null

    /** 已上报过的整秒数（-1 表示还没报过）。用于"只在秒变化时刷新 UI"。 */
    private var lastReportedSeconds = -1L

    /** 已释放标志：释放后 [VideoRecordEvent.Finalize] 仍可能到达，此时不能再回调 UI。 */
    @Volatile
    private var released = false

    private var lastToastAt = 0L

    /** 是否正在录制（含"刚按下、编码器还在启动"的短暂窗口）。 */
    fun isRecording(): Boolean = recording != null

    /**
     * 开始录制。
     *
     * 失败时不会留下半成品状态（[recording] 保持 null），调用方据 [onToast] 提示即可。
     */
    fun start() {
        if (released) {
            Log.w(TAG, "忽略开始录制：控制器已释放")
            return
        }
        if (recording != null) {
            Log.d(TAG, "忽略开始录制：已在录制中")
            return
        }

        val videoCapture = getVideoCapture()
        if (videoCapture == null) {
            // 相机可能仍在绑定（切到录像模式的重绑是异步的），这属于"稍后再试"而不是崩溃
            Log.w(TAG, "开始录制失败：VideoCapture 未就绪（相机可能仍在绑定录像用例）")
            toast("相机尚未就绪，请稍候再试")
            return
        }

        val startedAt = SystemClock.elapsedRealtime()
        try {
            val options = buildOutputOptions()
            var audio = hasAudioPermission()
            var pending = videoCapture.output.prepareRecording(context, options)
            if (audio) {
                // ★ 单独 try/catch(SecurityException)（2026-09-23 体检 🟠-9）：
                //   权限可能在"刚检查完"到"真正使用"之间被用户撤销（Android 允许随时在设置里收回）。
                //   此时 withAudioEnabled() 抛 SecurityException，若被外层 catch 兜住，
                //   结果是**整个录制启动失败** —— 而设计意图是"降级成无声录制"。
                //   这也正是 lint MissingPermission 要求的"显式处理潜在 SecurityException"形态。
                pending = try {
                    pending.withAudioEnabled()
                } catch (se: SecurityException) {
                    audio = false
                    Log.w(TAG, "录音权限在启动录制前失效，降级为无声视频：${se.message}")
                    pending
                }
            } else {
                Log.w(TAG, "无录音权限：录制无声视频（可在系统设置中授权麦克风后重录）")
            }

            lastReportedSeconds = -1L
            recording = pending.start(mainExecutor) { event -> onEvent(event) }

            Log.i(
                TAG,
                "开始录制: 文件=$pendingFileName, 目标质量=${Quality.FHD}, " +
                        "音频=${if (audio) "开" else "关（无权限）"}, " +
                        "时长上限=${MAX_DURATION_MS / 1000}s, " +
                        "准备耗时=${SystemClock.elapsedRealtime() - startedAt}ms"
            )
            if (!audio) {
                toast("未授权麦克风，将录制无声视频")
            }
        } catch (e: Throwable) {
            // ★ 录制涉及编码器与 native 层：NoClassDefFoundError / UnsatisfiedLinkError / 编码器
            //   不可用等都是 Error 而不是 Exception，catch(Exception) 接不住（M6-06 已踩过同一个坑）。
            recording = null
            Log.e(TAG, "开始录制失败（已耗时=${SystemClock.elapsedRealtime() - startedAt}ms）", e)
            toast("无法开始录制：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * 停止录制。停止结果**不在这里返回** —— 真正的结果（文件是否写成功）由
     * [VideoRecordEvent.Finalize] 异步给出，避免调用方"以为停了就好了"。
     */
    fun stop() {
        val current = recording
        if (current == null) {
            Log.d(TAG, "忽略停止录制：当前未在录制")
            return
        }
        Log.i(TAG, "请求停止录制（已录 ${formatDuration(lastReportedSeconds.coerceAtLeast(0L) * 1000L)}）")
        try {
            current.stop()
        } catch (e: Throwable) {
            // 停止失败也要把状态清掉，否则按钮会永远卡在"录制中"，用户点不动
            recording = null
            Log.e(TAG, "停止录制失败（已复位为未录制）", e)
            toast("停止录制失败，已保存目前内容")
            onRecordingFinished()
        }
    }

    /**
     * 释放（页面销毁时调用）。若仍在录制，先停止 —— CameraX 会把已录内容写完再收尾，
     * 但此后的回调不再上报 UI（页面已走）。
     */
    fun release() {
        if (recording != null) {
            Log.i(TAG, "释放时仍在录制：先请求停止（CameraX 会写完已录内容）")
            try {
                recording?.stop()
            } catch (e: Throwable) {
                Log.w(TAG, "释放时停止录制失败", e)
            }
        }
        released = true
        recording = null
        lastReportedSeconds = -1L
        Log.d(TAG, "录制控制器已释放")
    }

    // ===== 内部实现 =====

    private fun buildOutputOptions(): MediaStoreOutputOptions {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
        pendingFileName = videoFileName(timestamp)

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, pendingFileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            // API 29+（项目 minSdk=29）支持分区存储，直接写相对路径，不需要额外权限
            put(MediaStore.Video.Media.RELATIVE_PATH, videoSubdir)
        }

        // 分步设置而不链式：链式调用里 setDurationLimitMillis 的泛型返回类型在本类中不够直观，
        // 分步写一眼能看出"设了哪几项"。
        val builder = MediaStoreOutputOptions.Builder(
            context.contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        )
        builder.setContentValues(values)
        builder.setDurationLimitMillis(MAX_DURATION_MS)
        Log.d(TAG, "输出配置: 目录=$videoSubdir, 上限=${MAX_DURATION_MS}ms")
        return builder.build()
    }

    private fun onEvent(event: VideoRecordEvent) {
        when (event) {
            is VideoRecordEvent.Start -> {
                if (released) return
                Log.i(TAG, "录制已开始（编码器就绪，开始写入）")
                onRecordingStarted()
            }

            is VideoRecordEvent.Status -> {
                if (released) return
                val stats = event.recordingStats
                val seconds = stats.recordedDurationNanos / 1_000_000_000L
                if (seconds == lastReportedSeconds) return
                lastReportedSeconds = seconds
                onDurationChanged(formatDuration(seconds * 1000L))
                Log.v(TAG, "录制中: 时长=${seconds}s, 已写=${stats.numBytesRecorded / 1024}KB")
            }

            is VideoRecordEvent.Finalize -> onFinalize(event)

            else -> Log.v(TAG, "其它录制事件: ${event.javaClass.simpleName}")
        }
    }

    private fun onFinalize(event: VideoRecordEvent.Finalize) {
        val wasReleased = released
        recording = null
        lastReportedSeconds = -1L

        val stats = event.recordingStats
        val durationText = formatDuration(stats.recordedDurationNanos / 1_000_000L)
        val bytes = stats.numBytesRecorded
        val uri = event.outputResults.outputUri
        val code = event.error

        // ★ 有内容 = 真的写出了文件。用它而不是"错误码是否为 NONE"来判断"要不要说已保存"，
        //   因为到达时长/体积上限时错误码非 NONE，但文件是好的。
        val hasContent = bytes > 0L && uri != Uri.EMPTY

        val durationMs = stats.recordedDurationNanos / 1_000_000L
        Log.i(
            TAG,
            "录制结束: 文件=$pendingFileName, 时长=$durationText, 大小=${bytes / 1024}KB, " +
                    "平均码率=${bitrateKbps(bytes, durationMs)}kbps, " +
                    "结束码=${errorName(code)}, error=${event.hasError()}, uri=$uri"
        )

        if (wasReleased) {
            Log.d(TAG, "页面已释放，不再上报录制结果（文件仍已写入相册）")
            return
        }

        when {
            hasContent && isBenignEnd(code) -> {
                val hitLimit = code == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED ||
                        code == VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED
                Log.i(
                    TAG,
                    if (hitLimit) "到达上限自动保存: $uri（时长=$durationText）"
                    else "视频已保存: $uri（时长=$durationText）"
                )
                toast(if (hitLimit) "已录满 ${MAX_DURATION_MS / 60000} 分钟，已自动保存" else "视频已保存到相册")
                onSaved(uri)
            }

            hasContent -> {
                // 有文件但结束码异常（例如切到后台导致源失效）：内容有效，如实说明
                Log.w(TAG, "录制被中断但已保存部分内容: 结束码=${errorName(code)}, uri=$uri", event.cause)
                toast("录制被中断，已保存已录部分")
                onSaved(uri)
            }

            else -> {
                if (code == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA) {
                    Log.w(TAG, "录制时间过短，未生成有效视频: 时长=$durationText")
                    toast("录制时间太短，未生成视频")
                } else {
                    Log.e(TAG, "录制失败: 结束码=${errorName(code)}, 时长=$durationText", event.cause)
                    toast(if (code == VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE)
                        "存储空间不足，录制失败" else "录制失败（${errorName(code)}）")
                }
            }
        }

        onRecordingFinished()
    }

    /** 提示（带节流：一段时间内同一类提示只出一条，避免刷屏）。 */
    private fun toast(text: String) {
        if (released) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastToastAt < TOAST_THROTTLE_MS) {
            Log.d(TAG, "提示被节流: $text")
            return
        }
        lastToastAt = now
        onToast(text)
    }
}
