package com.zhimei.camera.camera

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.util.Range
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.zhimei.camera.filter.gl.GlFilterPipeline
import java.util.concurrent.Executor

/**
 * 相机控制（M1-07 第一步：从 `MainActivity` 拆出的"相机硬件层"）。
 *
 * ## 职责边界（刻意划清，避免又长成一个新上帝类）
 * **只管相机本身**：启动、绑定 Preview/ImageCapture/ImageAnalysis、前后置切换、解绑。
 *
 * **不管**：
 * - 帧分析的业务逻辑（由调用方传入 [ImageAnalysis.Analyzer]，本类只挂上去）
 * - UI 文案与提示（失败只通过回调上报，Toast 由调用方决定怎么说）
 * - 权限申请流程（需要 Activity 的 `registerForActivityResult`，留在 Activity 里）
 *
 * 这样后续「M4-03 Camera2 参数真正下发」「M4-04 智能焦段」等只需扩展本类，
 * 不必再往 Activity 里堆。
 *
 * ## 线程约定
 * [start] / [switchLens] 可在主线程调用；`ProcessCameraProvider` 的回调
 * 已被指定在主线程执行（[ContextCompat.getMainExecutor]），因此内部字段的读写都在主线程。
 *
 * ## 日志级别
 * - `i`：请求相机、绑定成功、切换镜头（关键流程节点）
 * - `d`：Provider 就绪、解绑
 * - `e`：启动失败、解绑失败
 */
class CameraController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val previewView: PreviewView,
    private val analysisExecutor: Executor,
    private val analyzer: ImageAnalysis.Analyzer
) {

    /**
     * 相机用途模式（M8-01 新增）。
     *
     * ## 为什么切模式要"重新绑定"，而不是"一次把四个用例绑好"
     * 一次绑定 Preview + ImageCapture + ImageAnalysis + VideoCapture 是**四路流**，
     * CameraX 1.3 的并发流组合并不保证所有机型都支持（多数设备的上限是三路），
     * 强行绑会在部分机型上直接失败。所以按用途分别绑定：
     * - [PHOTO]：Preview + ImageCapture + ImageAnalysis（保持 M1 起的既有行为）
     * - [VIDEO]：Preview + VideoCapture（**不带帧分析**）
     *
     * 录像时不绑 ImageAnalysis 是有意为之：录像期间不需要 AI 取景分析，
     * 少一路流能让更多机型绑得上，也顺带省电。
     * 代价是切模式有几百毫秒的重绑停顿 —— 用停顿换兼容性，值。
     */
    enum class CameraMode(val desc: String) {
        /** 拍照/取景：三路流（预览 + 拍照 + 帧分析） */
        PHOTO("拍照"),

        /** 录像：两路流（预览 + 录像），不挂帧分析 */
        VIDEO("录像")
    }

    companion object {
        private const val TAG = "CameraController"

        /** 目标画幅比例策略：16:9，机型不支持时自动回退 */
        private const val ASPECT_DESC = "16:9"
    }

    /** 当前镜头朝向（[CameraSelector.LENS_FACING_BACK] / [CameraSelector.LENS_FACING_FRONT]） */
    var lensFacing: Int = CameraSelector.LENS_FACING_BACK
        private set

    /** 拍照用例。**相机未就绪时为 null**，调用方必须先判空。 */
    var imageCapture: ImageCapture? = null
        private set

    /**
     * 录像用例（M8-01）。**仅 [CameraMode.VIDEO] 绑定期间非 null**。
     *
     * 刻意不在拍照模式下也绑着它：四路流并发很多机型不支持（见 [CameraMode] 的说明）。
     */
    var videoCapture: VideoCapture<Recorder>? = null
        private set

    /** 当前相机用途模式。切模式会重新绑定用例（约几百毫秒，UI 需给出"切换中"反馈）。 */
    var mode: CameraMode = CameraMode.PHOTO
        private set

    /**
     * 录像编码器。**跨模式切换、跨前后置切换复用同一个实例** ——
     * 每次 `Recorder.Builder().build()` 都会另起一套编码器线程与状态，
     * 切模式时重建纯属浪费，也更容易出问题。
     */
    private val recorder: Recorder by lazy {
        Recorder.Builder()
            .setQualitySelector(
                // ★ M8-02：优先 4K（UHD）。真机实测本机支持 [UHD, FHD, HD, SD]。
                //   取不到 UHD 的机型由 FallbackStrategy 自动退到最接近的更低画质 ——
                //   录像不像照片那样能"事后补救"，取不到 4K 也绝不能让功能失败。
                //   实际生效的画质由录制结束时打的「平均码率」反推（4K 约 30~50Mbps、1080p 约 10~20Mbps）。
                QualitySelector.from(
                    Quality.UHD,
                    FallbackStrategy.higherQualityOrLowerThan(Quality.UHD)
                )
            )
            .build()
    }

    /** 相机实例（用于下发 Camera2 参数）。**未就绪时为 null**。 */
    var camera: Camera? = null
        private set

    private var cameraProvider: ProcessCameraProvider? = null

    /** 当前是否前置镜头（日志与 UI 文案用） */
    val isFrontCamera: Boolean get() = lensFacing == CameraSelector.LENS_FACING_FRONT

    /** 镜头朝向的中文描述，统一日志口径 */
    private val lensDesc: String get() = if (isFrontCamera) "前置" else "后置"

    /**
     * 启动相机并绑定三个用例。
     *
     * @param onResult 绑定结果回调（主线程）：true 成功、false 失败。
     *   失败时本类内部字段已复位为 null，调用方据提示用户即可。
     */
    /**
     * 启动相机并绑定用例。
     *
     * @param targetMode 用途模式，默认 [CameraMode.PHOTO]（保持 M1 起 `start { }` 的调用方式不变）
     * @param onResult 绑定结果回调（主线程）：true 成功、false 失败。
     *   失败时内部字段已复位，调用方据提示用户即可。
     */
    fun start(targetMode: CameraMode = CameraMode.PHOTO, onResult: (Boolean) -> Unit = {}) {
        Log.i(TAG, "请求相机（${lensDesc}，模式=${targetMode.desc}，画幅=${ASPECT_DESC}）")

        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            val provider = try {
                providerFuture.get()
            } catch (e: Throwable) {
                Log.e(TAG, "获取 CameraProvider 失败", e)
                resetState()
                onResult(false)
                return@addListener
            }
            cameraProvider = provider
            Log.d(TAG, "CameraProvider 就绪")

            // 兼容模式：部分机型在默认模式下预览画面异常
            previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE

            // ★ 两级尝试：先带 GPU 滤镜（让预览与录像画面一致），失败再退到「不带滤镜」。
            //   录像模式尤其需要这层兜底 —— CameraEffect 与 VideoCapture 同组并非所有机型都支持，
            //   不兜底的话用户会遇到「一切到录像就打不开相机」，而其实只要不要滤镜就能录。
            val bound = bindOnce(provider, targetMode, withFilterEffect = true)
                ?: run {
                    Log.w(TAG, "首次绑定失败（模式=${targetMode.desc}），改用「不带 GPU 滤镜」重试")
                    bindOnce(provider, targetMode, withFilterEffect = false)
                }

            if (bound == null) {
                Log.e(TAG, "相机启动失败（${lensDesc}，模式=${targetMode.desc}）：两种绑定方式都未成功")
                resetState()
                onResult(false)
                return@addListener
            }

            mode = targetMode
            camera = bound
            logStartupSuccess(targetMode)
            onResult(true)
        }, ContextCompat.getMainExecutor(context))
    }

    /**
     * 尝试绑定一次，每次都使用**新建**的用例实例。
     *
     * 之所以每次新建：一次绑定失败后，把同一个 UseCase 实例再交给下一次绑定并不保证可用
     * （它可能已带着上次失败的会话状态）。重建成本远低于「偶发绑不上」的排查成本。
     *
     * @return 成功返回 [Camera]；失败返回 null 并把相机字段复位
     */
    private fun bindOnce(
        provider: ProcessCameraProvider,
        targetMode: CameraMode,
        withFilterEffect: Boolean
    ): Camera? {
        val startedAt = SystemClock.elapsedRealtime()
        return try {
            val resolutionSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .build()

            val preview = Preview.Builder()
                .setResolutionSelector(resolutionSelector)
                // ★ 明确请求 30fps（2026-09-25 修「预览不丝滑」）：
                //   不设置目标帧率时，AE 在室内暗光下会自行把帧率降到 ~24.7fps 以保证曝光，
                //   观感就是「画面一顿一顿的」；而系统相机通常固定 30fps、靠提高 ISO 补光。
                //   这里对齐系统相机的策略：优先保帧率（暗光下噪点略增，但画面顺滑）。
                .setTargetFrameRate(Range(30, 30))
                .build()
                .also { it.setSurfaceProvider(previewView.surfaceProvider) }

            val groupBuilder = UseCaseGroup.Builder().addUseCase(preview)

            if (withFilterEffect) {
                // ★ M8-02：录像模式必须把 effect 也挂到 VIDEO_CAPTURE —— 视频不像照片那样有
                //   "事后 CPU 烘焙"的机会（编码器直接编它看到的帧），滤镜必须在取流阶段生效。
                //   拍照模式**刻意只挂预览**：照片的滤镜由 CPU 路径烘焙，
                //   两处都挂会让照片被双重上色（详见 GlFilterEffect 类注释）。
                val glEffect = GlFilterPipeline.createEffect(
                    ContextCompat.getMainExecutor(context),
                    { err -> Log.e(TAG, "GPU 滤镜渲染错误（可能无滤镜）", err) },
                    includeVideoCapture = targetMode == CameraMode.VIDEO
                )
                groupBuilder.addEffect(glEffect)
            }

            when (targetMode) {
                CameraMode.PHOTO -> {
                    // 用局部变量承接：下面要放进 UseCaseGroup，而 `imageCapture` 是可变属性，
                    // 直接引用会因「可能已被改动」而无法智能转换（编译期报错）。
                    val capture = ImageCapture.Builder()
                        .setResolutionSelector(resolutionSelector)
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                        .build()
                    imageCapture = capture
                    groupBuilder.addUseCase(capture)

                    // ★ 分析输出格式设为 RGBA_8888（M1-04 体检雷 1 的配套修复）：
                    // 旧实现让 CameraX 输出 YUV_420_888，再由 App 手写 YUV→NV21 转换，
                    // 那份转换既没处理 stride 又搞错了色度顺序，导致偏色/错位且机型间表现不一。
                    // 交给 CameraX 直接输出 RGBA 后，FrameConverter 走「一次内存拷贝」的快速路径。
                    // 机型不支持该格式时 CameraX 会自动代为转换，不会失败。
                    val imageAnalysis = ImageAnalysis.Builder()
                        .setResolutionSelector(resolutionSelector)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                        .build()
                        .also {
                            it.setAnalyzer(analysisExecutor, analyzer)
                            Log.d(TAG, "图像分析器已配置：输出格式=RGBA_8888")
                        }
                    groupBuilder.addUseCase(imageAnalysis)
                }

                CameraMode.VIDEO -> {
                    // 录像时**不绑 ImageAnalysis**（见 [CameraMode] 说明）：
                    // 录像期间不需要 AI 取景分析，少一路流能显著提高「这台机器绑得上」的概率，也省电。
                    val video = VideoCapture.withOutput(recorder)
                    videoCapture = video
                    groupBuilder.addUseCase(video)
                }
            }

            val selector = CameraSelector.Builder()
                .requireLensFacing(lensFacing)
                .build()

            provider.unbindAll()
            val bound = provider.bindToLifecycle(lifecycleOwner, selector, groupBuilder.build())
            Log.d(
                TAG,
                "绑定成功（模式=${targetMode.desc}，滤镜=${withFilterEffect}），" +
                        "耗时=${SystemClock.elapsedRealtime() - startedAt}ms"
            )
            bound
        } catch (e: Throwable) {
            // ★ 用 Throwable 而不是 Exception：绑定失败也可能是 NoClassDefFoundError 这类 Error
            //   （M6-06 的 GPU 委托就是这么崩的），而「失败要能降级」正是这里要保证的事。
            Log.w(
                TAG,
                "绑定失败（模式=${targetMode.desc}，滤镜=${withFilterEffect}，" +
                        "耗时=${SystemClock.elapsedRealtime() - startedAt}ms）：${e.message}"
            )
            resetState()
            null
        }
    }

    /** 启动成功后的里程碑日志（录像模式额外打出本机支持的画质，供 M8-02 判断 4K 可行性）。 */
    private fun logStartupSuccess(targetMode: CameraMode) {
        val info = camera?.cameraInfo
        Log.i(
            TAG,
            "相机启动成功（${lensDesc}，${targetMode.desc}）：" +
                    "曝光补偿范围=${info?.exposureState?.exposureCompensationRange}"
        )
        if (targetMode == CameraMode.VIDEO && info != null) {
            try {
                val qualities = QualitySelector.getSupportedQualities(info)
                Log.i(TAG, "本机支持的录像质量=${qualities}（本次请求 FHD）")
            } catch (e: Throwable) {
                Log.w(TAG, "查询录像质量支持失败（不影响录制）", e)
            }
        }
    }

    /** 相机字段复位：不留「看似就绪实则绑定失败」的半成品状态。 */
    private fun resetState() {
        camera = null
        imageCapture = null
        videoCapture = null
    }

    /**
     * 切换前后置镜头并重新绑定。
     *
     * ★ 保持当前 [mode]：录像模式下切镜头仍是录像模式。
     *   录像过程中**不应**调用本方法（重绑会打断录制），由 UI 在录制期间禁用切换按钮。
     *
     * @param onResult 同 [start]
     */
    fun switchLens(onResult: (Boolean) -> Unit = {}) {
        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
        Log.i(TAG, "切换摄像头 → ${lensDesc}（模式=${mode.desc}）")
        start(mode, onResult)
    }

    /**
     * 解绑全部用例（释放相机前调用）。
     *
     * 幂等：重复调用或相机未启动时调用都不会抛异常。
     */
    fun unbind() {
        try {
            cameraProvider?.unbindAll()
            Log.d(TAG, "已解绑全部相机用例（模式=${mode.desc}）")
        } catch (e: Exception) {
            Log.e(TAG, "解绑相机用例失败", e)
        }
        resetState()
    }

    /** 状态摘要，用于启动日志 */
    fun summary(): String =
        // 注意：这里必须写成 ${lensDesc}，不能写 $lensDesc。
        // Kotlin 的字符串模板中，$变量 后若紧跟中文（属 Unicode 字母类）会被当作
        // 标识符的一部分，"$lensDesc镜头" 会被解析成变量 `lensDesc镜头` 而编译失败。
        "${lensDesc}镜头, 模式=${mode.desc}, " +
                "ImageCapture=${if (imageCapture != null) "就绪" else "未就绪"}, " +
                "VideoCapture=${if (videoCapture != null) "就绪" else "未就绪"}, " +
                "Camera=${if (camera != null) "已绑定" else "未绑定"}"
}
