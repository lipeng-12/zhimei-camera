package com.zhimei.camera.capture

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.core.content.ContextCompat
import com.zhimei.camera.beauty.BeautyProcessor
import com.zhimei.camera.camera.FrameConverter
import com.zhimei.camera.filter.FilterProcessor
import com.zhimei.camera.filter.LutApplier
import com.zhimei.camera.filter.LutSampler
import com.zhimei.camera.params.ImageAdjuster
import com.zhimei.camera.params.ParameterManager
import com.zhimei.camera.timer.TimerManager
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 拍照管线（M1-07 第 2 步：从 [com.zhimei.camera.MainActivity] 拆出）。
 *
 * ## 职责边界（刻意划清，避免拆出一个新上帝类）
 * **只管"按下快门到照片落进相册"这条链路的编排**：
 * 取图 → 美颜 → 参数调节 → 滤镜 → JPEG 压缩 → 写入 MediaStore。
 *
 * **不管**：
 * - 相机绑定（通过 [getImageCapture] 只读地取拍照用例，不碰 Provider / 绑定）
 * - 美颜 / 滤镜 / 参数的具体算法（交给 BeautyProcessor / FilterProcessor / ImageAdjuster）
 * - 设置持久化、UI 布局（按钮可用态、倒计时数字、Toast、已存 URI 都经回调上报，
 *   由 Activity 决定怎么呈现，本类不直接碰任何 View）
 *
 * ## 独立线程（修复体检问题 15）
 * 拍照链路此前与帧分析**共用同一个单线程 executor**：按下快门时美颜 + 滤镜会
 * 占用该线程几十到几百毫秒，期间预览帧无法投递，表现为"拍照瞬间预览卡一下"。
 * 现给拍照单独一个 executor，与分析帧互不干扰。
 *
 * ## 线程约定
 * - [capture] 必须在主线程调用（快门点击 / 倒计时结束回调都在主线程）
 * - 拍照参数在**主线程**读成一次一致快照（[CaptureSnapshot]）再交给拍照线程，
 *   避免"拍照线程读、主线程写"的跨线程竞态（这也是第 3 步收口并发的前置准备）
 * - 所有 UI 回调（按钮可用态、倒计时数字、Toast、已存 URI）统一经主线程派发，
 *   调用方实现回调时无需再关心线程
 *
 * ## 日志级别
 * - `i`：开始拍照、链路完成、照片已存（关键流程节点）
 * - `d`：点击快门、倒计时起止、各处理步骤耗时
 * - `v`：倒计时 tick、位图逐级回收
 * - `w`：未就绪 / 解码失败（可继续或降级）
 * - `e`：处理失败、保存失败（异常）
 */
class CaptureHandler(
    private val context: Context,
    private val getImageCapture: () -> ImageCapture?,
    private val snapshotProvider: () -> CaptureSnapshot,
    private val timerManager: TimerManager,
    private val beautyProcessor: BeautyProcessor,
    private val filterProcessor: FilterProcessor,
    private val onCaptureButtonEnabled: (Boolean) -> Unit,
    private val onPhotoSaved: (Uri) -> Unit,
    private val onToast: (String) -> Unit,
    private val onCountdownTick: (Int) -> Unit,
    private val onCountdownVisibility: (Boolean) -> Unit,
) {

    companion object {
        private const val TAG = "CaptureHandler"

        /** 等待拍照线程池终止的最长时间（毫秒） */
        private const val EXECUTOR_SHUTDOWN_TIMEOUT_MS = 500L
    }

    /** 拍照专用线程池，与分析帧线程（[com.zhimei.camera.camera.CameraController] 的 analysisExecutor）隔离。 */
    private val captureExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    /** 主线程派发器：所有 UI 回调经它投递，保证回调实现里能安全地碰 View。 */
    private val mainExecutor = ContextCompat.getMainExecutor(context)

    /**
     * 快门点击入口（原 `MainActivity.onCaptureClick`）。
     *
     * 倒计时关闭时直接拍；否则先倒计时，结束后再拍。
     * 必须在主线程调用。
     */
    fun capture() {
        val duration = timerManager.getCurrentDuration()
        Log.d(TAG, "点击快门: 倒计时=${timerManager.getDisplayText()}")
        if (duration == TimerManager.TIMER_OFF) {
            capturePhoto()
        } else {
            startCountdown()
        }
    }

    /**
     * 立即拍照，**跳过用户设置的倒计时**（M5-05 构图就绪自动拍摄用）。
     *
     * 为什么跳过：自动拍摄已经自己等了"稳定 3 秒"，若再叠加用户的 5/10 秒倒计时，
     * 用户会看到"明明稳了还要再等 10 秒"的怪现象。两条等待是独立语义，只应生效一条。
     *
     * 必须在主线程调用。
     */
    fun captureNow() {
        Log.i(TAG, "立即拍照（构图就绪自动拍摄；跳过用户倒计时=${timerManager.getDisplayText()}）")
        capturePhoto()
    }

    /**
     * 释放拍照线程池。
     *
     * 幂等：重复调用安全。拍照线程内的任务耗时通常在百毫秒级，
     * [EXECUTOR_SHUTDOWN_TIMEOUT_MS] 足够其收尾；超时也继续，只记录警告。
     */
    fun release() {
        Log.i(TAG, "释放拍照线程池")
        captureExecutor.shutdownNow()
        val terminated = try {
            captureExecutor.awaitTermination(EXECUTOR_SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(TAG, "等待拍照线程终止时被中断")
            false
        }
        if (terminated) {
            Log.d(TAG, "拍照线程池已终止")
        } else {
            Log.w(TAG, "拍照线程池在 ${EXECUTOR_SHUTDOWN_TIMEOUT_MS}ms 内未终止")
        }
    }

    private fun startCountdown() {
        Log.d(TAG, "启动倒计时: ${timerManager.getCurrentDuration()} 秒")
        postToMain { onCountdownVisibility(true) }
        timerManager.start(object : TimerManager.TimerCallback {
            override fun onTick(secondsRemaining: Int) {
                Log.v(TAG, "倒计时剩余 $secondsRemaining 秒")
                postToMain { onCountdownTick(secondsRemaining) }
            }
            override fun onFinish() {
                Log.d(TAG, "倒计时结束，触发拍照")
                postToMain {
                    onCountdownVisibility(false)
                    capturePhoto()
                }
            }
            override fun onCancel() {
                Log.d(TAG, "倒计时被取消，不触发拍照")
                postToMain { onCountdownVisibility(false) }
            }
        })
    }

    private fun capturePhoto() {
        val imageCapture = getImageCapture() ?: run {
            Log.w(TAG, "拍照被忽略: imageCapture 尚未就绪（相机可能未成功启动）")
            return
        }
        // ★ 在主线程一次性读齐所有拍照参数，形成一致快照，避免拍照线程去读主线程字段
        val snapshot = snapshotProvider()
        postToMain { onCaptureButtonEnabled(false) }
        Log.i(
            TAG,
            "开始拍照: 美颜=" +
                    "${if (snapshot.beautyEnabled && snapshot.beautySettings.isEnabled) beautyProcessor.getSettingsDescription(snapshot.beautySettings) else "关闭"}, " +
                    "滤镜=${snapshot.filter.displayName}, 饱和度=${snapshot.saturation}, " +
                    "对比度=${snapshot.contrast}, 白平衡=${snapshot.whiteBalance.displayName}, " +
                    "锐度=${snapshot.sharpness}"
        )

        imageCapture.takePicture(
            captureExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val pipelineStartedAt = SystemClock.elapsedRealtime()
                    try {
                        // 统一走 FrameConverter（全项目唯一图像转换实现）
                        val source = FrameConverter.imageProxyToBitmap(image)
                        if (source == null) {
                            Log.w(TAG, "拍照成功但位图解码失败，放弃后续处理")
                            return
                        }
                        Log.d(
                            TAG,
                            "拍照成功: 原始位图 ${source.width}x${source.height}, " +
                                    "format=${image.format}, rotation=${image.imageInfo.rotationDegrees}"
                        )

                        var bitmap = source
                        try {
                            // ① 应用美颜
                            if (snapshot.beautyEnabled && snapshot.beautySettings.isEnabled) {
                                val beautyStartedAt = SystemClock.elapsedRealtime()
                                bitmap = bitmap.transform {
                                    beautyProcessor.applyBeauty(it, snapshot.beautySettings, snapshot.lastFaceBounds)
                                }
                                Log.d(
                                    TAG,
                                    "① 美颜完成: ${beautyProcessor.getSettingsDescription(snapshot.beautySettings)}, " +
                                            "faceBounds=${snapshot.lastFaceBounds ?: "全图"}, " +
                                            "耗时=${SystemClock.elapsedRealtime() - beautyStartedAt}ms"
                                )
                            } else {
                                Log.d(
                                    TAG,
                                    "① 美颜跳过: beautyEnabled=${snapshot.beautyEnabled}, 档位=" +
                                            "${snapshot.beautySettings.smoothLevel}/${snapshot.beautySettings.whitenLevel}/" +
                                            "${snapshot.beautySettings.slimLevel}"
                                )
                            }

                            // ② 应用饱和度/对比度/白平衡/锐度
                            if (ImageAdjuster.hasVisibleEffect(
                                    snapshot.saturation, snapshot.contrast, snapshot.whiteBalance, snapshot.sharpness
                                )
                            ) {
                                val adjustStartedAt = SystemClock.elapsedRealtime()
                                bitmap = bitmap.transform {
                                    ImageAdjuster.apply(
                                        it, snapshot.saturation, snapshot.contrast,
                                        snapshot.whiteBalance, snapshot.sharpness
                                    )
                                }
                                Log.d(
                                    TAG,
                                    "② 参数调节完成: 饱和度=${snapshot.saturation} 对比度=${snapshot.contrast} " +
                                            "白平衡=${snapshot.whiteBalance.displayName} 锐度=${snapshot.sharpness}, " +
                                            "耗时=${SystemClock.elapsedRealtime() - adjustStartedAt}ms"
                                )
                            } else {
                                Log.d(TAG, "② 参数调节跳过: 四项均为默认值")
                            }

                            // ③ 应用滤镜：色彩矩阵（强度与预览一致）+ LUT 烘焙，保证"所见即所得"
                            if (snapshot.filter != FilterProcessor.FilterType.NONE) {
                                val filterStartedAt = SystemClock.elapsedRealtime()
                                bitmap = bitmap.transform {
                                    filterProcessor.applyFilter(it, snapshot.filter, snapshot.filterIntensity)
                                }
                                val matrixCost = SystemClock.elapsedRealtime() - filterStartedAt

                                // ③b LUT 烘焙（M5-04）：预览的 LUT 跑在 GPU 上，成片不经过 GL 管线，
                                //     必须在 CPU 上重做一遍 —— 否则"取景有电影感、拍出来只剩基础色调"
                                val lut = snapshot.filterLut
                                val lutCost = if (lut != null) {
                                    LutApplier.applyToBitmap(
                                        bitmap, lut, LutSampler.LUT_SIZE, snapshot.filterIntensity
                                    )
                                } else {
                                    0L
                                }

                                Log.i(
                                    TAG,
                                    "③ 滤镜烧入完成: ${snapshot.filter.displayName}" +
                                            "（强度=${(snapshot.filterIntensity * 100).toInt()}%，" +
                                            "${if (lut != null) "含 LUT" else "仅矩阵"}）, " +
                                            "矩阵=${matrixCost}ms, LUT=${lutCost}ms"
                                )
                            } else {
                                Log.d(TAG, "③ 滤镜跳过: 当前为原图")
                            }

                            saveBitmapToGallery(bitmap)
                            Log.i(
                                TAG,
                                "拍照链路完成: 输出 ${bitmap.width}x${bitmap.height}, " +
                                        "总耗时=${SystemClock.elapsedRealtime() - pipelineStartedAt}ms"
                            )
                        } finally {
                            // 中间位图已逐级回收，这里回收最后这张（已写入相册，不再需要）
                            val wasRecycled = bitmap.isRecycled
                            if (!wasRecycled) bitmap.recycle()
                            Log.v(TAG, "末位图已回收（此前已回收=$wasRecycled）")
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "处理拍照结果失败（已耗时=${SystemClock.elapsedRealtime() - pipelineStartedAt}ms）", e)
                        postToMain { onToast("拍照处理失败") }
                    } finally {
                        image.close()
                        postToMain { onCaptureButtonEnabled(true) }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    Log.e(TAG, "拍照失败: 错误码=${exception.imageCaptureError}", exception)
                    postToMain {
                        onCaptureButtonEnabled(true)
                        onToast("拍照失败")
                    }
                }
            }
        )
    }

    private fun saveBitmapToGallery(bitmap: Bitmap) {
        val saveStartedAt = SystemClock.elapsedRealtime()
        try {
            val fileName = "ZM_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())}.jpg"
            Log.d(
                TAG,
                "开始保存照片: $fileName (${bitmap.width}x${bitmap.height}, " +
                        "${bitmap.byteCount / 1024}KB, recycled=${bitmap.isRecycled})"
            )

            val contentValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/ZhimeiCamera")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }

            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
            Log.d(TAG, "MediaStore URI: $uri")

            if (uri != null) {
                // 回报已保存照片的 URI（供相册"查看最近一张"使用），主线程派发
                postToMain { onPhotoSaved(uri) }

                val outputStream: OutputStream? = resolver.openOutputStream(uri)
                if (outputStream == null) {
                    Log.e(TAG, "打开 MediaStore 输出流失败，照片未写入: $uri")
                } else {
                    outputStream.use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                    Log.d(
                        TAG,
                        "JPEG 压缩并写入成功: $fileName, " +
                                "耗时=${SystemClock.elapsedRealtime() - saveStartedAt}ms"
                    )
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    contentValues.clear()
                    contentValues.put(MediaStore.Images.Media.IS_PENDING, 0)
                    val updatedRows = resolver.update(uri, contentValues, null, null)
                    Log.d(TAG, "清除 IS_PENDING: 影响行数=$updatedRows")
                }
                Log.i(TAG, "照片已保存到相册: $uri (总耗时=${SystemClock.elapsedRealtime() - saveStartedAt}ms)")
                postToMain { onToast("照片已保存到相册") }
            } else {
                Log.e(TAG, "MediaStore URI 为空，无法创建照片文件")
                postToMain { onToast("保存失败：无法创建文件") }
            }
        } catch (e: Exception) {
            Log.e(TAG, "保存照片失败（已耗时=${SystemClock.elapsedRealtime() - saveStartedAt}ms）", e)
            postToMain { onToast("保存失败: ${e.message}") }
        }
    }

    /** 把 [block] 投递到主线程执行（幂等，供所有 UI 回调统一使用）。 */
    private fun postToMain(block: () -> Unit) {
        mainExecutor.execute(block)
    }

    /**
     * 用处理器生成新位图，并在替换后回收旧位图。
     *
     * 拍照链路中「美颜 → 参数调节 → 滤镜」每一步都会产生一张新位图，
     * 旧位图若不回收，连拍时多张大图同时驻留内存，低内存机型容易 OOM。
     * 若处理器返回的是同一对象（未实际处理），则跳过回收，避免误回收正在使用的位图。
     */
    private fun Bitmap.transform(block: (Bitmap) -> Bitmap): Bitmap {
        val stepStartedAt = SystemClock.elapsedRealtime()
        // 先取出宽高：位图回收后不宜再读取尺寸属性
        val inWidth = width
        val inHeight = height
        val result = try {
            block(this)
        } catch (e: Exception) {
            Log.e(TAG, "位图处理抛出异常，已回收入参位图 ($inWidth x $inHeight)", e)
            recycle()
            throw e
        }
        if (result !== this) {
            recycle()
            Log.v(
                TAG,
                "位图已替换: $inWidth x $inHeight → ${result.width}x${result.height}, " +
                        "旧位图已回收, 耗时=${SystemClock.elapsedRealtime() - stepStartedAt}ms"
            )
        } else {
            Log.v(
                TAG,
                "位图未发生替换（处理器返回原对象），跳过回收, " +
                        "耗时=${SystemClock.elapsedRealtime() - stepStartedAt}ms"
            )
        }
        return result
    }
}

/**
 * 拍照参数快照（M1-07 第 2 步引入）。
 *
 * 在**主线程**一次性读齐按下快门瞬间的所有可变参数，交给拍照线程使用。
 * 这样拍照线程不再去读"主线程写、无同步"的字段，从根上规避跨线程竞态；
 * 后续第 3 步收口并发时，字段同步策略也不会影响到这里。
 */
data class CaptureSnapshot(
    val beautyEnabled: Boolean,
    val beautySettings: BeautyProcessor.BeautySettings,
    val lastFaceBounds: Rect?,
    val filter: FilterProcessor.FilterType,
    /** 滤镜强度 0~1（M5-03）：与预览用同一个值，保证"所见即所得" */
    val filterIntensity: Float,
    /**
     * 该滤镜的 LUT 展开图（M5-04，可为 null 表示无 LUT）。
     *
     * 主线程从 [com.zhimei.camera.filter.LutPresets] 缓存取（已预热，取用时不会现算），
     * 拍照线程只读 —— 与"快照避竞态"的思路一致。
     */
    val filterLut: IntArray?,
    val saturation: Int,
    val contrast: Int,
    val whiteBalance: ParameterManager.WhiteBalance,
    val sharpness: Int,
)
