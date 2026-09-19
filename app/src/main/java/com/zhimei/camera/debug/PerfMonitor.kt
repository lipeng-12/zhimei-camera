package com.zhimei.camera.debug

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import android.view.Display
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * 性能指标采集器（**调试用**）。
 *
 * ## 采集的指标
 * | 指标 | 来源 | 看什么 |
 * |---|---|---|
 * | 主线程帧率 / 卡顿帧 | `Choreographer` | **我们自己的代码有没有把主线程堵住** |
 * | 分析帧率 | 分析回调计数 | 节流是否生效（预期约 2 次/秒） |
 * | 分析耗时 | 每次分析的墙钟耗时 | 帧转换 + 处理的总开销（含图像解码） |
 * | 推理耗时 | TFLite `run()` 耗时 | 模型推理成本（接入模型后重点看这个） |
 * | Java 堆 / Native 堆 / PSS | Runtime + Debug | 是否泄漏（**看趋势，持续升高即异常**） |
 *
 * ## 为什么用 Choreographer 而不是 FrameMetrics
 * `PreviewView` 默认使用 `SurfaceView`，相机画面由系统直接合成，
 * **不经过 App 的 View 绘制流水线**，因此窗口级 `FrameMetrics` 测不到预览的真实帧率，
 * 给出的数字会偏低且无意义。
 * `Choreographer` 的回调随屏幕垂直同步触发，能如实反映**主线程是否被阻塞**——
 * 这正是我们改代码时最需要关注的（位图处理、推理都极易堵住主线程）。
 *
 * ## 线程说明
 * - 帧回调与每秒汇总都在**主线程**，相关字段仅主线程读写，无需加锁。
 * - 分析相关计数由**相机分析线程**写入 → 使用 [AtomicLong] 保证可见性。
 *
 * ## 日志约定
 * 不在每秒刷新里打日志（会刷屏）。只在**状态跨越阈值时**记录一次：
 * 由好变差记 `w`，由差恢复记 `i`。
 */
class PerfMonitor(
    context: Context,
    private val onSnapshot: (Snapshot) -> Unit
) {

    /** 一次汇总快照。 */
    data class Snapshot(
        val uiFps: Double,
        val jankFrames: Long,
        val analysisFps: Double,
        val analysisMs: Long,
        val inferenceMs: Long,
        val javaHeapMb: Double,
        val nativeHeapMb: Double,
        val pssMb: Double
    )

    companion object {
        private const val TAG = "PerfMonitor"

        /** 汇总刷新周期 */
        private const val TICK_INTERVAL_MS = 1000L

        /** 低于该主线程帧率视为卡顿（60Hz 下约掉到 2/3） */
        private const val FPS_WARN = 45.0

        /** 单次分析耗时超过该值视为偏慢 */
        private const val ANALYSIS_MS_WARN = 60L

        /** PSS 超过该值视为内存偏高（MB） */
        private const val PSS_WARN_MB = 300.0

        /** 帧间隔超过「预期帧长 × 该倍数」计为一次卡顿 */
        private const val JANK_MULTIPLIER = 2.0
    }

    /** 单帧预期时长（纳秒），按屏幕刷新率推算 */
    private val expectedFrameNs: Long = run {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val refreshRate = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.refreshRate ?: 60f
        val rate = if (refreshRate > 1f) refreshRate else 60f
        (1_000_000_000.0 / rate).toLong()
    }

    // ---- 主线程专用（帧回调 + 汇总都在主线程，无需加锁）----
    private var uiFrameCount = 0L
    private var uiIntervalSumNs = 0L
    private var jankFrames = 0L
    private var lastFrameNs = 0L

    // ---- 分析线程写入 ----
    private val analysisCount = AtomicLong()
    private val analysisTotalMs = AtomicLong()

    @Volatile
    private var lastAnalysisMs = 0L

    @Volatile
    private var lastInferenceMs = -1L

    private var tickerHandler: Handler? = null
    private var running = false

    /** 上次是否处于异常状态，用于只在"跨越阈值"时打日志，避免刷屏 */
    private var lastStateBad = false

    private val memoryInfo = Debug.MemoryInfo()

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            if (lastFrameNs != 0L) {
                val intervalNs = frameTimeNanos - lastFrameNs
                uiFrameCount++
                uiIntervalSumNs += intervalNs
                if (intervalNs > (expectedFrameNs * JANK_MULTIPLIER).toLong()) {
                    jankFrames++
                }
            }
            lastFrameNs = frameTimeNanos
            // 回调只对下一帧有效，必须重新注册
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            val snapshot = collect()
            onSnapshot(snapshot)
            logIfThresholdCrossed(snapshot)
            if (running) {
                tickerHandler?.postDelayed(this, TICK_INTERVAL_MS)
            }
        }
    }

    /** 开始采集。**必须在主线程调用**（Choreographer 需要主线程 Looper）。 */
    fun start() {
        if (running) {
            Log.w(TAG, "PerfMonitor 已在运行，忽略重复 start")
            return
        }
        running = true
        lastStateBad = false
        lastFrameNs = 0L

        Choreographer.getInstance().postFrameCallback(frameCallback)

        tickerHandler = Handler(Looper.getMainLooper())
        tickerHandler?.postDelayed(ticker, TICK_INTERVAL_MS)
        Log.i(TAG, "性能采集已启动（预期帧长=${expectedFrameNs / 1_000_000}ms，刷新周期=${TICK_INTERVAL_MS}ms）")
    }

    /** 停止采集。**必须在主线程调用**。 */
    fun stop() {
        if (!running) return
        running = false

        tickerHandler?.removeCallbacksAndMessages(null)
        tickerHandler = null
        try {
            Choreographer.getInstance().removeFrameCallback(frameCallback)
        } catch (e: Exception) {
            Log.w(TAG, "移除帧回调失败: ${e.message}")
        }

        Log.i(TAG, "性能采集已停止")
    }

    /**
     * 由分析线程在每帧分析完成后调用。
     *
     * @param costMs 该帧从开始转换到分析完成的总耗时
     * @param inferenceMs 其中推理耗时；未接入模型时传 -1
     */
    fun recordAnalysis(costMs: Long, inferenceMs: Long) {
        analysisCount.incrementAndGet()
        analysisTotalMs.addAndGet(costMs)
        lastAnalysisMs = costMs
        lastInferenceMs = inferenceMs
    }

    /** 采集并计算本周期快照，同时把周期计数清零。 */
    private fun collect(): Snapshot {
        val frames = uiFrameCount.also { uiFrameCount = 0L }
        val intervalSum = uiIntervalSumNs.also { uiIntervalSumNs = 0L }
        val janks = jankFrames.also { jankFrames = 0L }

        val analyses = analysisCount.getAndSet(0)
        val analysesMs = analysisTotalMs.getAndSet(0)

        val intervalSec = TICK_INTERVAL_MS / 1000.0

        // 主线程帧率：用实测帧间隔反推，比"回调次数/秒"更贴近真实流畅度
        val uiFps = if (frames > 0 && intervalSum > 0) {
            1_000_000_000.0 / (intervalSum.toDouble() / frames)
        } else {
            -1.0 // 本周期无帧数据
        }
        val analysisFps = analyses / intervalSec
        val avgAnalysisMs = if (analyses > 0) analysesMs / analyses else 0L

        // 内存：Java 堆 + Native 堆 + 进程 PSS
        val runtime = Runtime.getRuntime()
        val javaHeapMb = (runtime.totalMemory() - runtime.freeMemory()) / 1024.0 / 1024.0
        val nativeHeapMb = Debug.getNativeHeapAllocatedSize() / 1024.0 / 1024.0

        var pssMb = 0.0
        try {
            Debug.getMemoryInfo(memoryInfo)
            pssMb = memoryInfo.totalPss / 1024.0
        } catch (e: Exception) {
            Log.w(TAG, "读取 PSS 失败: ${e.message}")
        }

        return Snapshot(
            uiFps = uiFps,
            jankFrames = janks,
            analysisFps = analysisFps,
            analysisMs = avgAnalysisMs,
            inferenceMs = lastInferenceMs,
            javaHeapMb = javaHeapMb,
            nativeHeapMb = nativeHeapMb,
            pssMb = pssMb
        )
    }

    /** 只在状态**跨越**阈值时打一条日志，避免每秒刷屏。 */
    private fun logIfThresholdCrossed(s: Snapshot) {
        val bad = (s.uiFps in 0.0..FPS_WARN) ||
                s.analysisMs > ANALYSIS_MS_WARN ||
                s.pssMb > PSS_WARN_MB

        if (bad && !lastStateBad) {
            Log.w(
                TAG, String.format(
                    Locale.US,
                    "性能告警: 主线程帧率=%.1ffps 卡顿帧=%d 分析=%dms PSS=%.1fMB",
                    s.uiFps, s.jankFrames, s.analysisMs, s.pssMb
                )
            )
        } else if (!bad && lastStateBad) {
            Log.i(
                TAG,
                String.format(Locale.US, "性能已恢复: 主线程帧率=%.1ffps 分析=%dms", s.uiFps, s.analysisMs)
            )
        }
        lastStateBad = bad
    }
}
