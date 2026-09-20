package com.zhimei.camera.camera

import android.content.Context
import android.util.Log
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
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
    fun start(onResult: (Boolean) -> Unit = {}) {
        Log.i(TAG, "请求相机（$lensDesc），准备绑定 Preview / ImageCapture / ImageAnalysis ($ASPECT_DESC)")

        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            try {
                cameraProvider = providerFuture.get()
                Log.d(TAG, "CameraProvider 就绪")

                // 兼容模式：部分机型在默认模式下预览画面异常
                previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE

                // ★ 16:9 分辨率策略。
                // `setTargetAspectRatio` 自 CameraX 1.3 起已弃用，改用 ResolutionSelector。
                val resolutionSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                    .build()

                val preview = Preview.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .build()
                    .also { it.setSurfaceProvider(previewView.surfaceProvider) }

                // 用局部变量承接：下面要放进 UseCaseGroup，而 `imageCapture` 是可变属性，
                // 直接引用会因"可能已被改动"而无法智能转换（编译期报错）。
                val capture = ImageCapture.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .build()
                imageCapture = capture

                // ★ 分析输出格式设为 RGBA_8888（M1-04 体检雷 1 的配套修复）：
                // 旧实现让 CameraX 输出 YUV_420_888，再由 App 手写 YUV→NV21 转换，
                // 那份转换既没处理 stride 又搞错了色度顺序，导致偏色/错位且机型间表现不一。
                // 交给 CameraX 直接输出 RGBA 后，FrameConverter 走"一次内存拷贝"的快速路径，
                // 既绕开易错的转换逻辑，也省掉 YUV→JPEG→Bitmap 的编解码开销。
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

                val selector = CameraSelector.Builder()
                    .requireLensFacing(lensFacing)
                    .build()

                // ★ M5-01：把 GPU 滤镜 effect 挂到预览，实现「切滤镜预览立刻变色」。
                // 用 UseCaseGroup 一次性绑定（CameraX 1.3 起 effect 通过 UseCaseGroup 挂载）。
                val glEffect = GlFilterPipeline.createEffect(
                    ContextCompat.getMainExecutor(context)
                ) { err -> Log.e(TAG, "GPU 滤镜渲染错误（预览可能无滤镜）", err) }

                val useCaseGroup = UseCaseGroup.Builder()
                    .addUseCase(preview)
                    .addUseCase(capture)
                    .addUseCase(imageAnalysis)
                    .addEffect(glEffect)
                    .build()

                cameraProvider?.unbindAll()
                camera = cameraProvider?.bindToLifecycle(lifecycleOwner, selector, useCaseGroup)
                Log.i(
                    TAG,
                    "相机启动成功（$lensDesc）：曝光补偿范围=" +
                            "${camera?.cameraInfo?.exposureState?.exposureCompensationRange}"
                )
                onResult(true)
            } catch (e: Exception) {
                // 失败时把字段复位，避免上层拿到"看似就绪实则绑定失败"的半成品状态
                camera = null
                imageCapture = null
                Log.e(TAG, "相机启动失败（$lensDesc）", e)
                onResult(false)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    /**
     * 切换前后置镜头并重新绑定。
     *
     * @param onResult 同 [start]
     */
    fun switchLens(onResult: (Boolean) -> Unit = {}) {
        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
        Log.i(TAG, "切换摄像头 → $lensDesc")
        start(onResult)
    }

    /**
     * 解绑全部用例（释放相机前调用）。
     *
     * 幂等：重复调用或相机未启动时调用都不会抛异常。
     */
    fun unbind() {
        try {
            cameraProvider?.unbindAll()
            Log.d(TAG, "已解绑全部相机用例")
        } catch (e: Exception) {
            Log.e(TAG, "解绑相机用例失败", e)
        }
        camera = null
        imageCapture = null
    }

    /** 状态摘要，用于启动日志 */
    fun summary(): String =
        // 注意：这里必须写成 ${lensDesc}，不能写 $lensDesc。
        // Kotlin 的字符串模板中，$变量 后若紧跟中文（属 Unicode 字母类）会被当作
        // 标识符的一部分，"$lensDesc镜头" 会被解析成变量 `lensDesc镜头` 而编译失败。
        "${lensDesc}镜头, " +
                "ImageCapture=${if (imageCapture != null) "就绪" else "未就绪"}, " +
                "Camera=${if (camera != null) "已绑定" else "未绑定"}"
}
