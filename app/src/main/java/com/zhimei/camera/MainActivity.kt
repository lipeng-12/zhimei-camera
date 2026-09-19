package com.zhimei.camera

import android.Manifest
import android.content.ContentValues
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.zhimei.camera.ai.ModelAssets
import com.zhimei.camera.ai.ModelRunner
import com.zhimei.camera.ai.SceneClassifier
import com.zhimei.camera.ai.SceneCompositionRecommender
import com.zhimei.camera.ai.SceneResult
import com.zhimei.camera.ai.SceneType
import com.zhimei.camera.beauty.BeautyProcessor
import com.zhimei.camera.camera.DeviceCapability
import com.zhimei.camera.camera.FrameConverter
import com.zhimei.camera.databinding.ActivityMainBinding
import com.zhimei.camera.debug.PerfMonitor
import com.zhimei.camera.debug.PerfOverlay
import com.zhimei.camera.filter.FilterProcessor
import com.zhimei.camera.params.ImageAdjuster
import com.zhimei.camera.params.ParameterManager
import com.zhimei.camera.settings.Settings
import com.zhimei.camera.settings.SettingsStore
import com.zhimei.camera.timer.TimerManager
import com.zhimei.camera.ui.CompositionOverlay
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraExecutor: ExecutorService

    // 相机
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var lensFacing = CameraSelector.LENS_FACING_BACK

    /**
     * 本机相机硬件能力快照（启动时探测一次）。
     *
     * 供后续「M4-04 智能焦段推荐」「M7-04 长焦 / 长曝光 / 实况 / RAW」按能力启用或自动隐藏：
     * 有长焦才显示镜头切换、支持 RAW 才显示 RAW 开关、支持手动曝光才启用长曝光。
     * 这样无需为每台机型写死分支，用户换手机也不用改代码。
     */
    private var deviceCapabilities: DeviceCapability.Capabilities? = null

    /**
     * 性能仪表（M1-05）。
     *
     * 仅在**可调试包**中创建：正式发布不会显示，避免影响用户。
     * 用于实时查看 UI 帧率 / 分析耗时 / 推理耗时 / 内存，
     * 让每次代码改动都能立刻看出是变好还是变坏。
     */
    private var perfMonitor: PerfMonitor? = null

    /** 性能仪表是否已展开（默认隐藏，长按顶部信息栏切换）。 */
    private var perfOverlayVisible = false

    /**
     * 已放入 `assets/models/` 的模型清单（启动时自检一次）。
     *
     * 记录每个模型的名字、体积与输入/输出张量形状，
     * 供 M1-03 的通用推理封装决定输入尺寸与输出解析方式。
     */
    private var modelInfos: List<ModelAssets.ModelInfo> = emptyList()

    // AI模块
    private var sceneClassifier: SceneClassifier? = null
    private val compositionRecommender = SceneCompositionRecommender()
    private var lastSceneType: SceneType = SceneType.UNKNOWN

    // 参数管理
    private val parameterManager = ParameterManager()

    // 美颜
    private val beautyProcessor = BeautyProcessor()
    private var beautySettings = BeautyProcessor.BeautySettings()
    private var lastFaceBounds: Rect? = null
    private var isBeautyEnabled = false

    /**
     * 设置持久化（M1-06）。在 [onCreate] 中初始化并加载一次。
     *
     * 用法：读走 [SettingsStore.current]（同步、零阻塞）；写调用 `setXxx()`（内存立即生效、异步落盘）。
     */
    private lateinit var settingsStore: SettingsStore

    // 倒计时
    private val timerManager = TimerManager()

    // 滤镜
    private val filterProcessor = FilterProcessor()
    private var currentFilter = FilterProcessor.FilterType.NONE

    // 最后一张照片URI
    private var lastPhotoUri: android.net.Uri? = null

    // 构图 - 默认只显示九宫格
    private val compositionTypes = listOf(
        CompositionOverlay.CompositionType.GRID,
        CompositionOverlay.CompositionType.RULE_OF_THIRDS,
        CompositionOverlay.CompositionType.GOLDEN_RATIO,
        CompositionOverlay.CompositionType.CENTER,
        CompositionOverlay.CompositionType.NONE
    )
    private var currentCompositionIndex = 0

    companion object {
        private const val TAG = "MainActivity"
        private const val REQUEST_CODE_PERMISSIONS = 10
        private val REQUIRED_PERMISSIONS = arrayOf(Manifest.permission.CAMERA)

        /**
         * 图像分析的采样间隔（毫秒）。
         *
         * 借鉴 Shotune 的"采样 + 门控"思路：CameraX 预览约 30fps，
         * 逐帧做 YUV→JPEG→Bitmap→推理 会产生大量临时对象并高频触发 GC，
         * 同时让 runOnUiThread 每帧排队。实测每 500ms 取一帧已足够。
         */
        private const val ANALYSIS_INTERVAL_MS = 500L

        /**
         * 等待分析线程池终止的最长时间（毫秒）。
         *
         * 释放场景分类器（含 TFLite native Interpreter）前必须确认分析线程已停止，
         * 否则可能出现"分析线程正在推理、主线程已把 Interpreter 释放"的竞态。
         * 单帧分析通常在数十毫秒内完成，500ms 足够；超时也会继续释放，只是记录警告。
         */
        private const val EXECUTOR_SHUTDOWN_TIMEOUT_MS = 500L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(TAG, "onCreate: 智美相机启动 (SDK=${Build.VERSION.SDK_INT}, 采样间隔=${ANALYSIS_INTERVAL_MS}ms)")
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        cameraExecutor = Executors.newSingleThreadExecutor()

        // 场景分类器：assets 下无 .tflite 时会自动降级为"不识别"模式（返回 UNKNOWN）
        sceneClassifier = SceneClassifier(this)
        val classifierReady = sceneClassifier?.initialize() ?: false
        Log.i(TAG, "场景分类器初始化结果: ${if (classifierReady) "就绪" else "失败"}")

        // 硬件能力自动探测（M1-08）：长焦 / RAW / 手动曝光等能力因机型而异，
        // 运行时探测后即可让相关功能"有就启用、没有就隐藏"，不依赖用户上报机型。
        deviceCapabilities = DeviceCapability.detect(this)
        Log.i(TAG, "本机相机能力: ${deviceCapabilities?.summary()}")

        // 模型资源自检（M1-02）：确认 assets/models 下有哪些模型、体积多大、
        // 能否被 TFLite 加载、输入输出张量形状是什么。
        // 这既让"模型有没有打进包"变得可见，也为 M1-03 的推理封装提供尺寸依据。
        modelInfos = ModelAssets.scan(this)

        // 推理管线自检（M1-03 的验收手段）：对每个可加载的模型跑一次**真实推理**，
        // 验证「加载 → 预处理 → 推理 → 读输出」整条链路可用，并打印张量形状、耗时与取值范围。
        // 自检清单直接取自扫描结果（不硬编码文件名），新增模型会自动纳入。
        // 仅在可调试包执行：GPU 初始化有百毫秒级开销，不宜拖慢正式包启动。
        if (isDebuggable()) {
            ModelRunner.selfTest(this, modelInfos.filter { it.loadable }.map { it.name })
        }

        val permissionGranted = allPermissionsGranted()
        Log.d(TAG, "相机权限状态: ${if (permissionGranted) "已授权" else "未授权，发起申请"}")
        if (permissionGranted) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(this, REQUIRED_PERMISSIONS, REQUEST_CODE_PERMISSIONS)
        }

        // 设置持久化（M1-06）：读回上次的开关与选择并应用，重启后不丢。
        // 刻意放在 setupUI() 之前 —— 这样界面首次渲染就已经是"上次的样子"，
        // 不会先显示默认值再跳变。
        settingsStore = SettingsStore.get(this)
        applySavedSettings(settingsStore.loadBlocking())

        setupPerfMonitor()
        setupUI()
        Log.i(TAG, "onCreate 完成: 初始构图=${compositionTypes[currentCompositionIndex].displayName}, " +
                "初始滤镜=${currentFilter.displayName}, 倒计时=${timerManager.getDisplayText()}")
    }

    // ===== UI初始化 =====

    private fun setupUI() {
        // 性能仪表切换（M1-05）：长按顶部信息栏显隐。
        // 仅在可调试包中响应，正式包长按无反应。
        binding.topBar.setOnLongClickListener {
            if (perfMonitor == null) {
                Log.d(TAG, "长按顶部栏：当前为正式包，性能仪表不可用")
                return@setOnLongClickListener false
            }
            setPerfOverlayVisible(!perfOverlayVisible)
            true
        }

        // 拍照
        binding.btnCapture.setOnClickListener {
            onCaptureClick()
        }
        // 确保按钮可用
        binding.btnCapture.isEnabled = true
        binding.btnCapture.isClickable = true

        // 切换摄像头
        binding.btnSwitchCamera.setOnClickListener {
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK)
                CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
            Log.i(TAG, "切换摄像头 → ${if (lensFacing == CameraSelector.LENS_FACING_BACK) "后置" else "前置"}")
            startCamera()
        }

        // 构图切换 - 只在几种简单构图之间切换
        binding.btnComposition.setOnClickListener {
            currentCompositionIndex = (currentCompositionIndex + 1) % compositionTypes.size
            val type = compositionTypes[currentCompositionIndex]
            Log.d(TAG, "构图切换 → ${type.displayName} (索引 $currentCompositionIndex/${compositionTypes.size - 1})")
            binding.compositionOverlay.setCompositionType(type)
            binding.compositionOverlay.setGuideInfo(null, null)
            binding.compositionOverlay.hideGuideArrow()
            settingsStore.setCompositionType(type.name)  // 持久化（M1-06）
            Toast.makeText(this, type.displayName, Toast.LENGTH_SHORT).show()
        }

        // 定时器：短按循环，长按自定义
        binding.btnTimer.setOnClickListener {
            timerManager.cycleTimerMode()
            settingsStore.setTimerSeconds(timerManager.getCurrentDuration())  // 持久化（M1-06）
            binding.btnTimer.contentDescription = timerManager.getDisplayText()
            Toast.makeText(this, "倒计时: ${timerManager.getDisplayText()}", Toast.LENGTH_SHORT).show()
        }
        binding.btnTimer.setOnLongClickListener {
            showCustomTimerDialog()
            true
        }

        // 滤镜按钮
        binding.btnFilter.setOnClickListener { toggleFilterPanel() }

        // 白平衡按钮
        binding.btnWhiteBalance.setOnClickListener { showWhiteBalanceDialog() }

        // 曝光滑块
        binding.sliderExposure.addOnChangeListener { _, value, fromUser ->
            if (fromUser) parameterManager.setManualExposure(value.toInt(), camera)
        }

        // 饱和度滑块
        binding.sliderSaturation.addOnChangeListener { _, value, fromUser ->
            if (fromUser) parameterManager.setManualSaturation(value.toInt())
        }

        // 对比度滑块
        binding.sliderContrast.addOnChangeListener { _, value, fromUser ->
            if (fromUser) parameterManager.setManualContrast(value.toInt())
        }

        // 锐度滑块
        binding.sliderSharpness.addOnChangeListener { _, value, fromUser ->
            if (fromUser) parameterManager.setManualSharpness(value.toInt())
        }

        // 美颜
        binding.btnBeautyOn.setOnClickListener {
            isBeautyEnabled = true
            binding.beautyDialog.visibility = View.GONE
            binding.beautyControls.visibility = View.VISIBLE
            settingsStore.setBeautyEnabled(true)  // 持久化（M1-06）
            Log.i(TAG, "美颜开启: ${beautyProcessor.getSettingsDescription(beautySettings)}")
        }
        binding.btnBeautyOff.setOnClickListener {
            isBeautyEnabled = false
            binding.beautyDialog.visibility = View.GONE
            binding.beautyControls.visibility = View.GONE
            beautySettings = BeautyProcessor.BeautySettings()
            settingsStore.setBeautyEnabled(false)  // 持久化（M1-06）
            Log.i(TAG, "美颜关闭，参数已重置为默认值（磨皮/美白/瘦脸均归零）")
        }

        binding.seekSmooth.setOnSeekBarChangeListener(createBeautyListener {
            beautySettings = beautySettings.copy(smoothLevel = it)
            Log.d(TAG, "磨皮档位设为 $it → 当前美颜: ${beautyProcessor.getSettingsDescription(beautySettings)}")
        })
        binding.seekWhiten.setOnSeekBarChangeListener(createBeautyListener {
            beautySettings = beautySettings.copy(whitenLevel = it)
            Log.d(TAG, "美白档位设为 $it → 当前美颜: ${beautyProcessor.getSettingsDescription(beautySettings)}")
        })
        binding.seekSlim.setOnSeekBarChangeListener(createBeautyListener {
            beautySettings = beautySettings.copy(slimLevel = it)
            Log.d(TAG, "瘦脸档位设为 $it → 当前美颜: ${beautyProcessor.getSettingsDescription(beautySettings)}")
        })

        // 相册 - 查看最近拍摄的照片
        binding.btnGallery.setOnClickListener {
            openLastPhoto()
        }

        // 初始化滤镜选择面板
        setupFilterChips()

        Log.d(TAG, "UI 初始化完成: 滤镜 ${filterProcessor.getAllFilters().size} 项, " +
                "构图 ${compositionTypes.size} 种, 美颜面板隐藏=${binding.beautyDialog.visibility != View.VISIBLE}")
    }

    private fun createBeautyListener(onChange: (Int) -> Unit): SeekBar.OnSeekBarChangeListener {
        return object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onChange(progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }
    }

    // ===== 滤镜面板 =====

    private fun setupFilterChips() {
        val container = binding.filterChips
        container.removeAllViews()

        filterProcessor.getAllFilters().forEach { filterType ->
            val chip = MaterialButton(this).apply {
                text = "${filterType.iconRes} ${filterType.displayName}"
                textSize = 12f
                setTextColor(getColor(R.color.white))
                backgroundTintList = android.content.res.ColorStateList.valueOf(
                    if (filterType == currentFilter) getColor(R.color.white_70)
                    else getColor(R.color.white_30)
                )
                setPadding(16, 8, 16, 8)
                setOnClickListener {
                    currentFilter = filterType
                    Log.i(TAG, "选择滤镜: ${filterType.iconRes} ${filterType.displayName}")
                    settingsStore.setFilter(filterType.name)  // 持久化（M1-06）
                    Toast.makeText(this@MainActivity, filterType.displayName, Toast.LENGTH_SHORT).show()
                    // 更新选中状态
                    updateFilterSelection()
                }
            }
            container.addView(chip)
        }
    }

    private fun updateFilterSelection() {
        val container = binding.filterChips
        for (i in 0 until container.childCount) {
            val chip = container.getChildAt(i) as? MaterialButton ?: continue
            val filterType = filterProcessor.getAllFilters()[i]
            chip.backgroundTintList = android.content.res.ColorStateList.valueOf(
                if (filterType == currentFilter) getColor(R.color.white_70)
                else getColor(R.color.white_30)
            )
        }
    }

    private fun toggleFilterPanel() {
        binding.filterPanel.visibility =
            if (binding.filterPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    // ===== 白平衡选择 =====

    private fun showWhiteBalanceDialog() {
        val wbOptions = ParameterManager.WhiteBalance.values()
        val names = wbOptions.map { it.displayName }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("白平衡")
            .setSingleChoiceItems(names, wbOptions.indexOf(parameterManager.getCurrentWhiteBalance())) { dialog, which ->
                parameterManager.setManualWhiteBalance(wbOptions[which], camera)
                binding.btnWhiteBalance.text = wbOptions[which].displayName
                dialog.dismiss()
            }
            .show()
    }

    // ===== 自定义倒计时 =====

    private fun showCustomTimerDialog() {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "输入秒数 (1-60)"
            setText(timerManager.getCurrentDuration().toString())
        }

        AlertDialog.Builder(this)
            .setTitle("自定义倒计时")
            .setView(input)
            .setPositiveButton("确定") { _, _ ->
                val seconds = input.text.toString().toIntOrNull() ?: 0
                timerManager.setDuration(seconds)
                settingsStore.setTimerSeconds(timerManager.getCurrentDuration())  // 持久化（M1-06）
                binding.btnTimer.contentDescription = timerManager.getDisplayText()
                Toast.makeText(this, "倒计时: ${timerManager.getDisplayText()}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ===== 相机启动 =====

    private fun startCamera() {
        Log.i(TAG, "startCamera: 请求相机 (lensFacing=${if (lensFacing == CameraSelector.LENS_FACING_BACK) "后置" else "前置"})")
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            cameraProvider = cameraProviderFuture.get()
            Log.d(TAG, "CameraProvider 就绪，准备绑定 Preview / ImageCapture / ImageAnalysis (16:9)")

            // 设置PreviewView的实现模式 - 使用兼容模式确保画面正常
            binding.previewView.implementationMode = androidx.camera.view.PreviewView.ImplementationMode.COMPATIBLE

            // 16:9 分辨率策略
            // setTargetAspectRatio 自 CameraX 1.3 起已弃用，改用 ResolutionSelector
            val resolutionSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .build()

            // 设置预览 - 16:9比例
            val preview = Preview.Builder()
                .setResolutionSelector(resolutionSelector)
                .build()
                .also {
                    it.setSurfaceProvider(binding.previewView.surfaceProvider)
                }

            // 设置拍照 - 16:9比例
            imageCapture = ImageCapture.Builder()
                .setResolutionSelector(resolutionSelector)
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .build()

            // 设置图像分析
            // ★ 输出格式设为 RGBA_8888（2026-09-19 体检雷 1 修复配套）：
            // 旧实现让 CameraX 输出 YUV_420_888，再由 App 自己手写 YUV→NV21 转换，
            // 那份转换既没处理 stride 又搞错了色度顺序，导致偏色/错位且机型间表现不一。
            // 现在交给 CameraX 直接输出 RGBA，FrameConverter 走"一次内存拷贝"的快速路径，
            // 既绕开了易错的转换逻辑，也省掉了 YUV→JPEG→Bitmap 的编码解码开销。
            // 若机型不支持该格式，CameraX 会自动代为转换，不会失败。
            val imageAnalysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
                .also { it.setAnalyzer(cameraExecutor, SceneAnalyzer()) }
            Log.i(TAG, "图像分析器已配置: 输出格式=RGBA_8888, 节流=${ANALYSIS_INTERVAL_MS}ms")

            // 设置相机选择器
            val cameraSelector = CameraSelector.Builder()
                .requireLensFacing(lensFacing)
                .build()

            try {
                cameraProvider?.unbindAll()
                camera = cameraProvider?.bindToLifecycle(
                    this, cameraSelector, preview, imageCapture, imageAnalysis
                )
                Log.i(TAG, "相机启动成功: 曝光补偿范围=" +
                        "${camera?.cameraInfo?.exposureState?.exposureCompensationRange}, " +
                        "分析节流=${ANALYSIS_INTERVAL_MS}ms")
            } catch (e: Exception) {
                Log.e(TAG, "相机启动失败 (lensFacing=$lensFacing)", e)
                Toast.makeText(this, "相机启动失败", Toast.LENGTH_SHORT).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    // ===== 场景分析 =====

    private inner class SceneAnalyzer : ImageAnalysis.Analyzer {

        /** 上次执行分析的时间戳，用于节流 */
        private var lastAnalysisAt = 0L

        /** 已实际执行分析的帧数（被节流丢弃的不计入），用于日志定位 */
        private var analyzedFrames = 0

        /** 上次已下发参数的场景，用于避免重复下发 */
        private var lastAppliedScene: SceneType? = null

        override fun analyze(imageProxy: ImageProxy) {
            try {
                // ① 节流：未到采样间隔直接丢弃本帧
                val now = SystemClock.elapsedRealtime()
                val gap = now - lastAnalysisAt
                if (gap < ANALYSIS_INTERVAL_MS) {
                    // 最高频路径（约 30fps），仅在 verbose 级别记录，避免刷屏
                    Log.v(TAG, "丢弃帧: 距上次分析 ${gap}ms < ${ANALYSIS_INTERVAL_MS}ms")
                    return
                }
                lastAnalysisAt = now
                analyzedFrames++

                // ② 分析
                val startedAt = now
                val result = sceneClassifier?.analyzeImage(imageProxy)
                val costMs = SystemClock.elapsedRealtime() - startedAt

                // 上报性能仪表（M1-05）：成功与失败都记录，便于发现异常帧
                perfMonitor?.recordAnalysis(costMs, sceneClassifier?.lastInferenceMs ?: -1L)

                if (result == null) {
                    Log.w(TAG, "第 $analyzedFrames 帧分析返回空结果（图像转换失败或推理异常），耗时=${costMs}ms")
                    return
                }
                Log.v(TAG, "分析第 $analyzedFrames 帧: ${imageProxy.width}x${imageProxy.height} " +
                        "format=${imageProxy.format} rotation=${imageProxy.imageInfo.rotationDegrees} " +
                        "耗时=${costMs}ms → " +
                        "${result.sceneType.displayName}(${result.getConfidencePercent()}%)")

                updateSceneUI(result)
                updateCompositionForScene(result.sceneType)

                // ③ 只在场景真正变化时才下发参数
                //    此前每帧都调 applySceneParams()，配合"随机场景"的模拟模式，
                //    会导致曝光补偿每帧被改写成不同预设值，画面明显抖动
                if (result.sceneType != lastAppliedScene) {
                    Log.i(TAG, "场景变化: ${lastAppliedScene?.displayName ?: "(初始)"} → " +
                            "${result.sceneType.displayName}，置信度=${result.getConfidencePercent()}%")
                    lastAppliedScene = result.sceneType
                    parameterManager.applySceneParams(camera, result.sceneType)
                }

                // 人脸检测暂时禁用（ML Kit在某些设备上会崩溃）
                // TODO: 后续使用TensorFlow Lite替代ML Kit进行人脸检测
            } catch (e: Exception) {
                Log.e(TAG, "图像分析失败（第 $analyzedFrames 帧）", e)
            } finally {
                imageProxy.close()
            }
        }
    }

    private fun updateSceneUI(result: SceneResult) {
        Log.v(TAG, "刷新场景标签: ${result.getDisplayText()}")
        runOnUiThread { binding.chipScene.text = result.getDisplayText() }
    }

    private fun updateCompositionForScene(sceneType: SceneType) {
        // 场景切换时只更新提示文字，不改变构图类型
        if (sceneType != lastSceneType) {
            lastSceneType = sceneType
            val recommendation = compositionRecommender.recommend(sceneType)
            Log.d(TAG, "构图提示更新: 场景=${sceneType.displayName} 风格=${recommendation.styleName} " +
                    "引导=\"${recommendation.guideText}\"")

            runOnUiThread {
                // 只显示提示文字，不改变构图线
                binding.compositionOverlay.setGuideInfo(recommendation.guideText, recommendation.tip)
            }
        }
    }

    // ===== 拍照流程 =====

    private fun onCaptureClick() {
        // 去掉"正在拍照..."的提示：倒计时模式下这句话会误导用户以为已经拍了
        val duration = timerManager.getCurrentDuration()
        Log.d(TAG, "点击快门: 倒计时=${timerManager.getDisplayText()}")
        if (duration == TimerManager.TIMER_OFF) {
            capturePhoto()
        } else {
            startCountdown()
        }
    }

    private fun startCountdown() {
        Log.d(TAG, "启动倒计时: ${timerManager.getCurrentDuration()} 秒")
        binding.tvTimer.visibility = View.VISIBLE
        timerManager.start(object : TimerManager.TimerCallback {
            override fun onTick(secondsRemaining: Int) {
                Log.v(TAG, "倒计时剩余 $secondsRemaining 秒")
                runOnUiThread { binding.tvTimer.text = secondsRemaining.toString() }
            }
            override fun onFinish() {
                Log.d(TAG, "倒计时结束，触发拍照")
                runOnUiThread {
                    binding.tvTimer.visibility = View.GONE
                    capturePhoto()
                }
            }
            override fun onCancel() {
                Log.d(TAG, "倒计时被取消，不触发拍照")
                runOnUiThread { binding.tvTimer.visibility = View.GONE }
            }
        })
    }

    private fun capturePhoto() {
        val imageCapture = imageCapture ?: run {
            Log.w(TAG, "拍照被忽略: imageCapture 尚未就绪（相机可能未成功启动）")
            return
        }
        binding.btnCapture.isEnabled = false
        Log.i(TAG, "开始拍照: 美颜=" +
                "${if (isBeautyEnabled && beautySettings.isEnabled) beautyProcessor.getSettingsDescription(beautySettings) else "关闭"}, " +
                "滤镜=${currentFilter.displayName}, 饱和度=${parameterManager.getCurrentSaturation()}, " +
                "对比度=${parameterManager.getCurrentContrast()}, " +
                "白平衡=${parameterManager.getCurrentWhiteBalance().displayName}, " +
                "锐度=${parameterManager.getCurrentSharpness()}")

        imageCapture.takePicture(cameraExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val pipelineStartedAt = SystemClock.elapsedRealtime()
                    try {
                        // 统一走 FrameConverter（2026-09-19：原先本类与 SceneClassifier
                        // 各有一份已分叉的实现，是 T9 泄漏的根源，现收敛为全项目唯一实现）
                        val source = FrameConverter.imageProxyToBitmap(image)
                        if (source == null) {
                            Log.w(TAG, "拍照成功但位图解码失败，放弃后续处理")
                            return
                        }
                        Log.d(TAG, "拍照成功: 原始位图 ${source.width}x${source.height}, " +
                                "format=${image.format}, rotation=${image.imageInfo.rotationDegrees}")

                        var bitmap = source
                        try {
                            // 应用美颜
                            if (isBeautyEnabled && beautySettings.isEnabled) {
                                val beautyStartedAt = SystemClock.elapsedRealtime()
                                bitmap = bitmap.transform {
                                    beautyProcessor.applyBeauty(it, beautySettings, lastFaceBounds)
                                }
                                Log.d(TAG, "① 美颜完成: ${beautyProcessor.getSettingsDescription(beautySettings)}, " +
                                        "faceBounds=${lastFaceBounds ?: "全图"}, " +
                                        "耗时=${SystemClock.elapsedRealtime() - beautyStartedAt}ms")
                            } else {
                                Log.d(TAG, "① 美颜跳过: isBeautyEnabled=$isBeautyEnabled, 档位=${beautySettings.smoothLevel}/" +
                                        "${beautySettings.whitenLevel}/${beautySettings.slimLevel}")
                            }

                            // 应用饱和度/对比度/白平衡/锐度
                            // （此前这四个调节项只写进了 ParameterManager 的字段，从未落到画面上）
                            val saturation = parameterManager.getCurrentSaturation()
                            val contrast = parameterManager.getCurrentContrast()
                            val whiteBalance = parameterManager.getCurrentWhiteBalance()
                            val sharpness = parameterManager.getCurrentSharpness()
                            if (ImageAdjuster.hasVisibleEffect(saturation, contrast, whiteBalance, sharpness)) {
                                val adjustStartedAt = SystemClock.elapsedRealtime()
                                bitmap = bitmap.transform {
                                    ImageAdjuster.apply(it, saturation, contrast, whiteBalance, sharpness)
                                }
                                Log.d(TAG, "② 参数调节完成: 饱和度=$saturation 对比度=$contrast " +
                                        "白平衡=${whiteBalance.displayName} 锐度=$sharpness, " +
                                        "耗时=${SystemClock.elapsedRealtime() - adjustStartedAt}ms")
                            } else {
                                Log.d(TAG, "② 参数调节跳过: 四项均为默认值")
                            }

                            // 应用滤镜
                            if (currentFilter != FilterProcessor.FilterType.NONE) {
                                val filterStartedAt = SystemClock.elapsedRealtime()
                                bitmap = bitmap.transform {
                                    filterProcessor.applyFilter(it, currentFilter)
                                }
                                Log.d(TAG, "③ 滤镜完成: ${currentFilter.displayName}, " +
                                        "耗时=${SystemClock.elapsedRealtime() - filterStartedAt}ms")
                            } else {
                                Log.d(TAG, "③ 滤镜跳过: 当前为原图")
                            }

                            saveBitmapToGallery(bitmap)
                            Log.i(TAG, "拍照链路完成: 输出 ${bitmap.width}x${bitmap.height}, " +
                                    "总耗时=${SystemClock.elapsedRealtime() - pipelineStartedAt}ms")
                        } finally {
                            // 中间位图已逐级回收，这里回收最后这张（已写入相册，不再需要）
                            val wasRecycled = bitmap.isRecycled
                            if (!wasRecycled) bitmap.recycle()
                            Log.v(TAG, "末位图已回收（此前已回收=$wasRecycled）")
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "处理拍照结果失败（已耗时=${SystemClock.elapsedRealtime() - pipelineStartedAt}ms）", e)
                        runOnUiThread { Toast.makeText(this@MainActivity, "拍照处理失败", Toast.LENGTH_SHORT).show() }
                    } finally {
                        image.close()
                        runOnUiThread { binding.btnCapture.isEnabled = true }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    Log.e(TAG, "拍照失败: 错误码=${exception.imageCaptureError}", exception)
                    runOnUiThread {
                        binding.btnCapture.isEnabled = true
                        Toast.makeText(this@MainActivity, "拍照失败", Toast.LENGTH_SHORT).show()
                    }
                }
            })
    }

    private fun saveBitmapToGallery(bitmap: Bitmap) {
        val saveStartedAt = SystemClock.elapsedRealtime()
        try {
            val fileName = "ZM_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())}.jpg"
            Log.d(TAG, "开始保存照片: $fileName (${bitmap.width}x${bitmap.height}, " +
                    "${bitmap.byteCount / 1024}KB, recycled=${bitmap.isRecycled})")

            val contentValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/ZhimeiCamera")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }

            val resolver = contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
            Log.d(TAG, "MediaStore URI: $uri")

            if (uri != null) {
                // 保存最后一张照片的URI
                lastPhotoUri = uri

                val outputStream: OutputStream? = resolver.openOutputStream(uri)
                if (outputStream == null) {
                    Log.e(TAG, "打开 MediaStore 输出流失败，照片未写入: $uri")
                } else {
                    outputStream.use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                    Log.d(TAG, "JPEG 压缩并写入成功: $fileName, " +
                            "耗时=${SystemClock.elapsedRealtime() - saveStartedAt}ms")
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    contentValues.clear()
                    contentValues.put(MediaStore.Images.Media.IS_PENDING, 0)
                    val updatedRows = resolver.update(uri, contentValues, null, null)
                    Log.d(TAG, "清除 IS_PENDING: 影响行数=$updatedRows")
                }
                Log.i(TAG, "照片已保存到相册: $uri (总耗时=${SystemClock.elapsedRealtime() - saveStartedAt}ms)")
                runOnUiThread { Toast.makeText(this, "照片已保存到相册", Toast.LENGTH_SHORT).show() }
            } else {
                Log.e(TAG, "MediaStore URI 为空，无法创建照片文件")
                runOnUiThread { Toast.makeText(this, "保存失败：无法创建文件", Toast.LENGTH_SHORT).show() }
            }
        } catch (e: Exception) {
            Log.e(TAG, "保存照片失败（已耗时=${SystemClock.elapsedRealtime() - saveStartedAt}ms）", e)
            runOnUiThread { Toast.makeText(this, "保存失败: ${e.message}", Toast.LENGTH_SHORT).show() }
        }
    }

    // ===== 性能仪表（M1-05，仅调试包可见）=====

    /**
     * 把持久化的设置应用到运行时状态与界面（M1-06）。
     *
     * 恢复时全部采用「**按名字查找，找不到就退回默认值**」，而不是按枚举下标 ——
     * 下标会随枚举增删或调序而错位（体检问题 13 就是这类脆弱写法），存名字天然免疫。
     */
    private fun applySavedSettings(saved: Settings) {
        // ① 滤镜
        currentFilter = FilterProcessor.FilterType.values()
            .firstOrNull { it.name == saved.filterName }
            ?: FilterProcessor.FilterType.NONE

        // ② 构图辅助线
        val guideIndex = compositionTypes.indexOfFirst { it.name == saved.compositionType }
        currentCompositionIndex = if (guideIndex >= 0) guideIndex else 0
        binding.compositionOverlay.setCompositionType(compositionTypes[currentCompositionIndex])

        // ③ 倒计时时长
        timerManager.setDuration(saved.timerSeconds)
        binding.btnTimer.contentDescription = timerManager.getDisplayText()

        // ④ 美颜开关
        isBeautyEnabled = saved.beautyEnabled

        Log.i(
            TAG,
            "已恢复上次设置：滤镜=${currentFilter.displayName}，" +
                    "构图=${compositionTypes[currentCompositionIndex].displayName}，" +
                    "倒计时=${timerManager.getDisplayText()}，" +
                    "美颜=${if (isBeautyEnabled) "开" else "关"}"
        )
    }

    /**
     * 初始化性能仪表。
     *
     * 仅**可调试包**启用：正式发布不创建采集器，长按也不会显示，避免影响用户与耗电。
     */
    private fun setupPerfMonitor() {
        if (!isDebuggable()) {
            Log.i(TAG, "正式包：性能仪表不启用")
            return
        }
        perfMonitor = PerfMonitor(this) { snapshot -> renderPerfSnapshot(snapshot) }
        Log.i(TAG, "性能仪表已就绪（长按顶部信息栏显隐）")
    }

    /**
     * 是否可调试包。
     *
     * 用 `ApplicationInfo.FLAG_DEBUGGABLE` 判断，而不是 `BuildConfig.DEBUG`：
     * 本项目未开启 `buildFeatures.buildConfig`，用系统标志更省事且同样可靠。
     * 调试包专有的能力（性能仪表、模型管线自检）统一走此处判断，保证口径只有一处。
     */
    private fun isDebuggable(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /**
     * 切换性能仪表显隐。
     *
     * 展开时才启动采集、收起时立即停止——采集涉及 FrameMetrics 与每秒内存查询，
     * 不需要时应该完全停掉，避免"为了看性能反而把性能拖慢"。
     */
    private fun setPerfOverlayVisible(visible: Boolean) {
        perfOverlayVisible = visible
        binding.perfOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            binding.perfOverlay.setTitle("性能仪表 · 长按顶部收起")
            perfMonitor?.start()
        } else {
            perfMonitor?.stop()
        }
        Log.i(TAG, "性能仪表${if (visible) "已展开（开始采集）" else "已收起（停止采集）"}")
    }

    /** 把一次快照渲染成仪表上的若干行（每秒一次，不在 onDraw 中做任何格式化）。 */
    private fun renderPerfSnapshot(s: PerfMonitor.Snapshot) {
        if (!perfOverlayVisible) return
        val lines = listOf(
            PerfOverlay.Line(
                label = "主线程",
                value = if (s.uiFps < 0) "—" else String.format(Locale.US, "%.1f fps", s.uiFps),
                level = when {
                    s.uiFps < 0 -> PerfOverlay.Level.NORMAL
                    s.uiFps < 30 -> PerfOverlay.Level.BAD
                    s.uiFps < 45 -> PerfOverlay.Level.WARN
                    else -> PerfOverlay.Level.GOOD
                }
            ),
            PerfOverlay.Line(
                "卡顿帧", "${s.jankFrames}",
                if (s.jankFrames > 5) PerfOverlay.Level.WARN else PerfOverlay.Level.NORMAL
            ),
            PerfOverlay.Line(
                "分析", String.format(Locale.US, "%.1f 次/秒 · %d ms", s.analysisFps, s.analysisMs),
                if (s.analysisMs > 60) PerfOverlay.Level.WARN else PerfOverlay.Level.NORMAL
            ),
            PerfOverlay.Line(
                "推理",
                if (s.inferenceMs < 0) "未接入模型" else "${s.inferenceMs} ms",
                if (s.inferenceMs > 100) PerfOverlay.Level.WARN else PerfOverlay.Level.NORMAL
            ),
            PerfOverlay.Line("Java堆", String.format(Locale.US, "%.1f MB", s.javaHeapMb)),
            PerfOverlay.Line("Native堆", String.format(Locale.US, "%.1f MB", s.nativeHeapMb)),
            PerfOverlay.Line(
                "PSS", String.format(Locale.US, "%.1f MB", s.pssMb),
                when {
                    s.pssMb > 400 -> PerfOverlay.Level.BAD
                    s.pssMb > 300 -> PerfOverlay.Level.WARN
                    else -> PerfOverlay.Level.GOOD
                }
            )
        )
        binding.perfOverlay.update(lines)
    }

    // ===== 工具方法 =====

    // 2026-09-19：原 imageProxyToBitmap / rotateBitmap 两个方法已删除，
    // 统一改为调用 camera/FrameConverter.kt 中的唯一实现。
    // 删除原因：本类与 SceneClassifier 各存一份同名实现且已分叉（一处回收位图、一处不回收），
    // 既是 T9 位图泄漏的根源，也让 YUV 转换的错误写法被复制传播了两份。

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
            Log.v(TAG, "位图已替换: $inWidth x $inHeight → ${result.width}x${result.height}, " +
                    "旧位图已回收, 耗时=${SystemClock.elapsedRealtime() - stepStartedAt}ms")
        } else {
            Log.v(TAG, "位图未发生替换（处理器返回原对象），跳过回收, " +
                    "耗时=${SystemClock.elapsedRealtime() - stepStartedAt}ms")
        }
        return result
    }

    private fun openLastPhoto() {
        Log.d(TAG, "打开相册: lastPhotoUri=$lastPhotoUri")
        try {
            // 如果有最后一张照片的URI，直接打开
            if (lastPhotoUri != null) {
                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
                intent.setDataAndType(lastPhotoUri, "image/jpeg")
                intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(intent)
                Log.d(TAG, "直接打开本次会话最近拍摄的照片: $lastPhotoUri")
                return
            }

            // 如果没有保存的URI，查询最新的照片
            val projection = arrayOf(MediaStore.Images.Media._ID)
            val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"
            val cursor = contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?",
                arrayOf("%ZhimeiCamera%"),
                sortOrder
            )

            cursor?.use {
                if (it.moveToFirst()) {
                    val id = it.getLong(it.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
                    val uri = android.content.ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id
                    )
                    lastPhotoUri = uri
                    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
                    intent.setDataAndType(uri, "image/jpeg")
                    intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    startActivity(intent)
                    Log.d(TAG, "从 MediaStore 找回最近一张照片: $uri")
                } else {
                    Log.i(TAG, "相册查询无结果: ZhimeiCamera 目录下暂无照片 (cursor 为空或结果集为空)")
                    Toast.makeText(this, "还没有拍摄照片", Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "打开照片失败 (目标=$lastPhotoUri)", e)
            Toast.makeText(this, "无法打开照片", Toast.LENGTH_SHORT).show()
        }
    }

    private fun allPermissionsGranted() = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(baseContext, it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_PERMISSIONS) {
            val resultText = permissions.zip(grantResults.toTypedArray()).joinToString { (perm, result) ->
                "${perm.substringAfterLast('.')}=${if (result == PackageManager.PERMISSION_GRANTED) "授予" else "拒绝"}"
            }
            if (allPermissionsGranted()) {
                Log.i(TAG, "相机权限申请结果: $resultText")
                startCamera()
            } else {
                Log.w(TAG, "相机权限被拒绝: $resultText，再次发起申请")
                Toast.makeText(this, "需要相机权限才能使用，请在设置中授权", Toast.LENGTH_LONG).show()
                // 再次请求权限，而不是直接关闭
                ActivityCompat.requestPermissions(this, REQUIRED_PERMISSIONS, REQUEST_CODE_PERMISSIONS)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "onDestroy: 开始释放资源（分析线程池 / 场景分类器 / 倒计时）")
        val releaseStartedAt = SystemClock.elapsedRealtime()

        // ★ 修复体检雷 2（2026-09-19）：必须先让分析线程真正停下来，再释放它正在使用的资源。
        // 旧顺序是 shutdown()（仅拒绝新任务，不打断正在执行的任务）→ 立刻 close() 分类器。
        // 若此刻分析线程恰好正在执行 interpreter.run()，主线程就把 native Interpreter 释放了，
        // 分析线程随即访问已释放内存：轻则抛异常、重则 native 崩溃，
        // 表现为"App 偶发闪退且无法复现"，是极难排查的一类问题。
        // 正确顺序：shutdownNow（请求中断）→ awaitTermination（等线程真正结束）→ 再释放分类器。
        cameraExecutor.shutdownNow()
        val terminated = try {
            cameraExecutor.awaitTermination(EXECUTOR_SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(TAG, "等待分析线程终止时被中断")
            false
        }
        if (terminated) {
            Log.d(TAG, "分析线程池已终止，可安全释放场景分类器")
        } else {
            Log.w(TAG, "分析线程池在 ${EXECUTOR_SHUTDOWN_TIMEOUT_MS}ms 内未终止，仍继续释放资源")
        }

        sceneClassifier?.close()
        perfMonitor?.stop()
        timerManager.release()
        Log.i(TAG, "资源释放完成（耗时=${SystemClock.elapsedRealtime() - releaseStartedAt}ms）")
    }
}
