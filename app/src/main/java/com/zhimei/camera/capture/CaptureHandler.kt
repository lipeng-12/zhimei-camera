package com.zhimei.camera.capture

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.core.content.ContextCompat
import com.zhimei.camera.beauty.BeautyProcessor
import com.zhimei.camera.beauty.FaceGeometry
import com.zhimei.camera.camera.FrameConverter
import com.zhimei.camera.editor.ImageOps
import com.zhimei.camera.filter.FilterProcessor
import com.zhimei.camera.filter.LutApplier
import com.zhimei.camera.filter.LutSampler
import com.zhimei.camera.image.ImageIo
import com.zhimei.camera.params.AutoEnhance
import com.zhimei.camera.params.ImageAdjuster
import com.zhimei.camera.params.ParameterManager
import com.zhimei.camera.timer.TimerManager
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

        /**
         * 一键轻修做画面统计时，先把成片缩到的最长边（M6-08）。
         *
         * 160 足够看清"整体偏不偏色、亮不亮、灰不灰"；再大只是白费时间与内存。
         */
        private const val ENHANCE_SAMPLE_SIZE = 160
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
                            // ⓪ 一键轻修（M6-08）：按画面统计推导一套**保守**参数，供 ①② 两步使用。
                            //    放在最前面是因为它只"决定参数"、不碰像素；真正生效在下面两步。
                            val enhance = if (snapshot.autoEnhanceEnabled) {
                                deriveEnhancePlan(source)
                            } else {
                                null
                            }

                            // ① 应用美颜（轻修开启时用"用户档位 ⊔ 轻修兜底档"的结果）
                            val beautyToApply = if (enhance != null) {
                                AutoEnhance.mergeBeauty(snapshot.beautySettings, enhance)
                            } else {
                                snapshot.beautySettings
                            }
                            // ★ 轻修开启时**即使美颜开关没开也做** —— 它就是"懒人直出"的入口，
                            //   否则用户开了轻修却发现"美颜没生效"，会以为功能坏了
                            val beautyOn =
                                (snapshot.beautyEnabled || enhance != null) && beautyToApply.isEnabled
                            if (beautyOn) {
                                val beautyStartedAt = SystemClock.elapsedRealtime()
                                bitmap = bitmap.transform {
                                    beautyProcessor.applyBeauty(it, beautyToApply, snapshot.face)
                                }
                                Log.d(
                                    TAG,
                                    "① 美颜完成: ${beautyProcessor.getSettingsDescription(beautyToApply)}" +
                                            if (enhance != null && !snapshot.beautyEnabled) {
                                                "（一键轻修兜底档）"
                                            } else {
                                                ""
                                            } +
                                            ", 耗时=${SystemClock.elapsedRealtime() - beautyStartedAt}ms"
                                )
                            } else {
                                Log.d(
                                    TAG,
                                    "① 美颜跳过: beautyEnabled=${snapshot.beautyEnabled}, 档位=" +
                                            "${snapshot.beautySettings.smoothLevel}/${snapshot.beautySettings.whitenLevel}/" +
                                            "${snapshot.beautySettings.slimLevel}"
                                )
                            }

                            // ② 应用亮度/饱和度/对比度/白平衡/锐度
                            //    轻修开启时：档位 = 用户值 + 轻修增量（收敛到 ±20）；
                            //    白平衡改用**从画面算出来的通道增益**（ImageAdjuster 会优先用它）
                            val effSaturation =
                                enhance?.let { AutoEnhance.mergeLevel(snapshot.saturation, it.saturation) }
                                    ?: snapshot.saturation
                            val effContrast =
                                enhance?.let { AutoEnhance.mergeLevel(snapshot.contrast, it.contrast) }
                                    ?: snapshot.contrast
                            val effBrightness = enhance?.brightness ?: 0
                            val effSharpness =
                                enhance?.let { AutoEnhance.mergeLevel(snapshot.sharpness, it.sharpness) }
                                    ?: snapshot.sharpness
                            // ★ 用户手动选过白平衡（非 AUTO）时**尊重用户**，不用自动增益 —— 手动意图优先于自动判断
                            val customGains =
                                if (enhance != null && enhance.whiteBalanceActive &&
                                    snapshot.whiteBalance == ParameterManager.WhiteBalance.AUTO
                                ) {
                                    enhance.gains()
                                } else {
                                    null
                                }

                            if (ImageAdjuster.hasVisibleEffect(
                                    effSaturation, effContrast, snapshot.whiteBalance, effSharpness,
                                    effBrightness, customGains
                                )
                            ) {
                                val adjustStartedAt = SystemClock.elapsedRealtime()
                                bitmap = bitmap.transform {
                                    ImageAdjuster.apply(
                                        it, effSaturation, effContrast,
                                        snapshot.whiteBalance, effSharpness,
                                        effBrightness, customGains
                                    )
                                }
                                Log.d(
                                    TAG,
                                    "② 参数调节完成: 亮度=$effBrightness 饱和度=$effSaturation " +
                                            "对比度=$effContrast 白平衡=${snapshot.whiteBalance.displayName}" +
                                            if (customGains != null) {
                                                "(自动增益)"
                                            } else {
                                                ""
                                            } +
                                            " 锐度=$effSharpness, " +
                                            "耗时=${SystemClock.elapsedRealtime() - adjustStartedAt}ms"
                                )
                            } else {
                                Log.d(TAG, "② 参数调节跳过: 全部为默认值")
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

                            // ④ 水印（M7-02，规格 D3）：画在**最上层**（滤镜之后），
                            //    否则滤镜会把水印一起调色，字会跟着变暗或偏色。
                            //    这里是**原地绘制**（成片是本次拍照独有的副本），所以不走 transform、也不产生新位图。
                            if (snapshot.watermarkText.isNotEmpty()) {
                                val watermarkStartedAt = SystemClock.elapsedRealtime()
                                val drawn = WatermarkRenderer.draw(bitmap, snapshot.watermarkText)
                                if (drawn) {
                                    Log.d(
                                        TAG,
                                        "④ 水印完成: 「${snapshot.watermarkText}」, " +
                                                "耗时=${SystemClock.elapsedRealtime() - watermarkStartedAt}ms"
                                    )
                                } else {
                                    Log.w(TAG, "④ 水印未画上（不影响保存）: 「${snapshot.watermarkText}」")
                                }
                            } else {
                                Log.d(TAG, "④ 水印跳过: 文字为空（开关关闭或未设置）")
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

    /**
     * 为一键轻修推导执行计划（M6-08）：把成片缩成小图做统计，交给纯函数 [AutoEnhance.planFrom]。
     *
     * ## 为什么要先缩图
     * 统计只关心"整体偏不偏色、亮不亮、灰不灰"，用 12MP 原图逐像素扫一遍纯属浪费
     * （还要多占一份整图 IntArray）。缩到 [ENHANCE_SAMPLE_SIZE] 后成本可忽略。
     *
     * ## 失败一律降级
     * 轻修是**锦上添花**：统计失败、内存不足都只记一条 `w` 日志并"不做轻修"，
     * 照片照常保存。★ 兜底用 `Throwable` —— `OutOfMemoryError` 这类 `Error` 不在 `Exception` 体系里。
     */
    private fun deriveEnhancePlan(source: Bitmap): AutoEnhance.Plan? {
        val startedAt = SystemClock.elapsedRealtime()
        var thumb: Bitmap? = null
        return try {
            thumb = ImageOps.scaleTo(source, ENHANCE_SAMPLE_SIZE)
            val w = thumb.width
            val h = thumb.height
            val pixels = IntArray(w * h)
            thumb.getPixels(pixels, 0, w, 0, 0, w, h)
            val stats = AutoEnhance.analyze(pixels, w, h)
            val plan = AutoEnhance.planFrom(stats)
            Log.i(
                TAG,
                "⓪ 一键轻修: 采样 ${w}x$h, 均值 RGB=${"%.0f".format(stats.avgR)}/" +
                        "${"%.0f".format(stats.avgG)}/${"%.0f".format(stats.avgB)}, " +
                        "亮度=${"%.0f".format(stats.avgLuma)}, " +
                        "动态范围=${"%.2f".format(stats.dynamicRange)}, " +
                        "饱和度=${"%.3f".format(stats.avgSaturation)} → ${plan.describe()}, " +
                        "耗时=${SystemClock.elapsedRealtime() - startedAt}ms"
            )
            plan
        } catch (e: Throwable) {
            Log.w(TAG, "⓪ 一键轻修统计失败，本次不做轻修: ${e.message}")
            null
        } finally {
            // 缩略图是"我们新建的"才回收：图本来就小的时候 scaleTo 会原样返回入参
            val t = thumb
            if (t != null && t !== source && !t.isRecycled) t.recycle()
        }
    }

    /**
     * 把成片保存到相册。
     *
     * M6-01 起改为调用 `image/ImageIo` 的**全项目唯一实现** —— 编辑页"另存为新图"也用同一套，
     * 避免 MediaStore 的 `IS_PENDING` / 相对路径等细节两处分叉（分叉的典型后果：
     * 一处忘了清 IS_PENDING，保存的图在别的 App 里永远读不到）。
     */
    private fun saveBitmapToGallery(bitmap: Bitmap) {
        val uri = ImageIo.saveToGallery(context, bitmap, ImageIo.PREFIX_CAPTURE)
        if (uri != null) {
            // 回报已保存照片的 URI（供相册"查看最近一张"使用），主线程派发
            postToMain { onPhotoSaved(uri) }
            postToMain { onToast("照片已保存到相册") }
        } else {
            postToMain { onToast("保存失败") }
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
    /**
     * 拍照时刻的面部几何（M6-05 大眼用），眼位为**归一化**坐标。
     * 主线程从最近一次帧分析结果取，并做过时效检查（太旧视为无）——
     * 否则人已经走开了，变形还会落回原来的位置。
     */
    val face: FaceGeometry?,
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
    /**
     * 一键轻修开关（M6-08，规格 B3）。
     *
     * 这里只带"要不要做"——**具体参数必须等照片拍出来才能统计推导**（要看画面的
     * 亮度/偏色/饱和度分布），所以推导发生在拍照线程拿到位图之后，见 [AutoEnhance]。
     */
    val autoEnhanceEnabled: Boolean = false,
    /**
     * 水印文字（M7-02，规格 D3）：**已解析好的最终文字**，空串表示这次不画水印。
     *
     * 为什么在快照里就给"最终文字"、而不是"开关 + 自定义文本"两个字段：
     * 默认文字要用 `Build.MODEL`（设备型号），这属于"主线程读环境信息"；
     * 拍照线程只负责画像素，不应该再去查设备信息 —— 于是它对这个决定**零判断**。
     */
    val watermarkText: String = ""
)
