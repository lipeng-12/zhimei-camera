package com.zhimei.camera

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Choreographer
import android.util.Log
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import android.content.res.ColorStateList
import androidx.core.content.ContextCompat
import com.google.android.material.slider.Slider
import com.zhimei.camera.ai.ModelAssets
import com.zhimei.camera.ai.ModelRunner
import com.zhimei.camera.ai.SceneClassifier
import com.zhimei.camera.ai.SceneCompositionRecommender
import com.zhimei.camera.ai.SceneResult
import com.zhimei.camera.ai.SceneStabilizer
import com.zhimei.camera.ai.SceneType
import com.zhimei.camera.ai.aesthetic.AestheticScorer
import com.zhimei.camera.ai.aesthetic.StableShotSelector
import com.zhimei.camera.ai.composition.AlignmentStateMachine
import com.zhimei.camera.ai.composition.AutoCaptureTrigger
import com.zhimei.camera.ai.composition.FrameRecommender
import com.zhimei.camera.ai.composition.GeometryRules
import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import com.zhimei.camera.ai.composition.HoldSteadyTrigger
import com.zhimei.camera.ai.composition.GuideSmoother
import com.zhimei.camera.ai.composition.ShootingMode
import com.zhimei.camera.ai.composition.SmartFramer
import com.zhimei.camera.ai.face.FaceDetector
import com.zhimei.camera.ai.guidance.ClutterAdvisor
import com.zhimei.camera.ai.guidance.GuidanceAdvisor
import com.zhimei.camera.ai.guidance.GuidanceCard
import com.zhimei.camera.ai.guidance.LightingAdvisor
import com.zhimei.camera.ai.guidance.PortraitAdvisor
import com.zhimei.camera.ai.guidance.PoseTips
import com.zhimei.camera.ai.guidance.ShiftAdvisor
import com.zhimei.camera.ai.level.LevelMonitor
import com.zhimei.camera.ai.pose.PoseAdvisor
import com.zhimei.camera.ai.pose.PoseDetector
import com.zhimei.camera.ai.rules.SceneRuleEngine
import com.zhimei.camera.ai.subject.InterestFinder
import com.zhimei.camera.ai.subject.SubjectDetector
import com.zhimei.camera.ai.tracking.SubjectTracker
import com.zhimei.camera.ai.zoom.AutoZoomController
import com.zhimei.camera.ai.zoom.FocalRecommender
import com.zhimei.camera.ai.zoom.TargetAlignAdvisor
import com.zhimei.camera.beauty.BeautyProcessor
import com.zhimei.camera.beauty.BigEyeWarp
import com.zhimei.camera.beauty.FaceGeometry
import com.zhimei.camera.camera.CameraController
import com.zhimei.camera.camera.CameraZoomController
import com.zhimei.camera.camera.DeviceCapability
import com.zhimei.camera.camera.FrameConverter
import com.zhimei.camera.capture.CaptureHandler
import com.zhimei.camera.capture.CaptureSnapshot
import com.zhimei.camera.capture.VideoRecordingHandler
import com.zhimei.camera.capture.WatermarkRenderer
import com.zhimei.camera.databinding.ActivityMainBinding
import com.zhimei.camera.debug.PerfMonitor
import com.zhimei.camera.debug.PerfOverlay
import com.zhimei.camera.editor.EditorActivity
import com.zhimei.camera.filter.FilterProcessor
import com.zhimei.camera.filter.LutPresets
import com.zhimei.camera.filter.gl.GlFilterPipeline
import com.zhimei.camera.image.ImageIo
import com.zhimei.camera.params.ParamPanel
import com.zhimei.camera.params.ParameterManager
import com.zhimei.camera.settings.Settings
import com.zhimei.camera.settings.SettingsStore
import com.zhimei.camera.timer.TimerManager
import com.zhimei.camera.ui.CompositionOverlay
import kotlin.math.abs
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraExecutor: ExecutorService

    /**
     * 相机控制（M1-07 第一步从本类拆出）。
     *
     * 相机自身的状态（Provider / Camera / ImageCapture / 镜头朝向）已全部收进它，
     * 本类只通过 [CameraController.camera] / [CameraController.imageCapture] 只读访问。
     */
    private lateinit var cameraController: CameraController

    /**
     * 相机权限申请（M1-07：从已弃用的 `onRequestPermissionsResult` 迁移到 Activity Result API）。
     *
     * 原实现把结果写在 `onRequestPermissionsResult(requestCode, permissions, grantResults)` 里，
     * 该 API 在 AppCompat 1.6+ 已弃用。新写法不再需要 requestCode，也不用自己拆 `grantResults` 数组，
     * 且**不可能出现 requestCode 撞号**。
     *
     * 行为差异（刻意的改进）：原实现在用户拒绝后会**立刻再次申请**，而按 Android 的机制，
     * 用户第二次拒绝后系统会静默忽略请求 —— 表现为"点了没反应"。
     * 现在改为明确提示去系统设置开启，不再无限重试。
     */
    private val requestCameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            Log.i(TAG, "相机权限已授予，启动相机")
            startCamera()
        } else {
            Log.w(TAG, "相机权限被拒绝：相机功能不可用")
            Toast.makeText(this, "需要相机权限才能使用，请在系统设置中开启", Toast.LENGTH_LONG).show()
            // 没有相机遇不到"相机就绪"回调，延后初始化要在这里兜底触发
            // （模型加载与预览无关；没有它的日志，后续排查会缺一大块信息）
            scheduleDeferredInit()
        }
    }

    /**
     * 从系统相册选图（M7-03，规格 D1）。
     *
     * ## 为什么用 Photo Picker 而不是 `ACTION_GET_CONTENT`
     * - 它是**系统级**选择器，**不需要任何存储权限**（连 Android 13 的 `READ_MEDIA_IMAGES` 都不要）——
     *   用户只把"这一张"授权给本 App，隐私上最干净，也省掉一轮权限申请；
     * - AndroidX Activity 对旧版本做了兼容，minSdk 29 上同样是系统风格的界面。
     *
     * ## 选完之后
     * 直接交给编辑页（M6 那套：裁剪 / 调色 / 滤镜都在），保存时**另存为新图**（前缀 `ZM_edit`），
     * 原照片一个字节都不动 —— 与"拍后编辑"共用同一条非破坏性保存路径。
     */
    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) {
            Log.d(TAG, "相册导入：用户未选择图片（取消或返回）")
            return@registerForActivityResult
        }
        Log.i(TAG, "相册导入：选中 $uri → 进入编辑页（保存时另存为新图，原图不动）")
        try {
            startActivity(EditorActivity.intent(this, uri))
        } catch (e: Throwable) {
            Log.e(TAG, "相册导入失败（无法打开编辑页）: $uri", e)
            Toast.makeText(this, R.string.import_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 录音权限（M8-01，录像带声音用）。
     *
     * ★ 刻意**不放进** [REQUIRED_PERMISSIONS]：那样用户拒绝麦克风就连相机都不给用（太粗暴）。
     *   相机是必需能力，麦克风是**可选**的 —— 拒绝就录无声视频（见 `VideoRecordingHandler`），
     *   想开声音随时可以去系统设置里授权。
     *
     * ★ 申请时机 = 首次进入录像模式：这是用户唯一会预期"这里需要麦克风"的时刻，
     *   比一开机就弹窗更能让人理解为什么要它。
     */
    private val requestAudioPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Log.i(TAG, "录音权限申请结果: ${if (granted) "已授权（录像将带声音）" else "被拒绝（录像将无声）"}")
        if (!granted) {
            Toast.makeText(this, getString(R.string.video_no_audio_hint), Toast.LENGTH_LONG).show()
        }
    }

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
    /**
     * ★ `@Volatile` 不可省：主线程在 [setupPerfMonitor] 里赋值，而**分析线程**在
     * [SceneAnalyzer.analyze] 里读取上报耗时。缺了它，JMM 不保证可见性，
     * 表现为调试仪表上「分析/推理」列长期为 0 或时有时无（2026-09-23 体检 🟠-6）。
     */
    @Volatile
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

    // ===== M7-01：启动即拍（规格 D4）=====
    // 目标：冷启动到"能按下第一张照片"≤ 1500ms，且全程无弹窗。

    /** 冷启动计时起点（onCreate 第一行记录）。所有打点与验收指标都相对它计算。 */
    private var launchStartedAt = 0L

    /** 延后初始化是否已启动（相机就绪与失败两条路径都会触发，用它保证只跑一次）。 */
    private var deferredInitStarted = false

    // AI模块
    // ★ sceneClassifier 加 @Volatile（M1-07 第 3 步）：主线程 onCreate 赋值一次，分析线程反复读取（推理）。
    // 虽然赋值早于 startCamera（分析线程才挂载），实际已有 happens-before 保证，
    // 但显式标注让"跨线程可见性"的意图一目了然，防止日后调整顺序引入隐患。
    @Volatile
    private var sceneClassifier: SceneClassifier? = null
    private val compositionRecommender = SceneCompositionRecommender()
    /** 上次已用于更新构图提示的场景（★ 主线程独占，M1-07 第 3 步收口） */
    private var lastSceneType: SceneType = SceneType.UNKNOWN
    /** 上次已下发相机参数的场景（★ 主线程独占，M1-07 第 3 步收口） */
    private var lastAppliedScene: SceneType? = null

    /**
     * 场景切换防抖状态（★ 主线程独占，2026-09-24 真机检测 R-1）。
     *
     * 规则引擎在判据边界会振荡（实测 4 秒切换 8 次），而每次切换都会重新下发
     * 白平衡/对焦/饱和度 → 取景画面的颜色与焦点不停跳。
     * 这里要求候选场景**连续 3 帧一致**（约 1.5 秒）才真正生效。
     */
    private var sceneStabilizerState = SceneStabilizer.INITIAL

    // ===== M2 集成：取景引导管线（主体检测 → 追踪 → 推荐框 → 对齐 → 绘制）=====
    // 线程分工：主体检测（推理）在分析线程；追踪/推荐/对齐/绘制（纯计算+UI）收口到主线程。

    /**
     * 主体检测器。模型加载失败为 null，此时取景引导自动降级（不显示推荐框）。
     * ★ M7-01 起改为延后初始化（后台线程加载、主线程赋值），而分析线程会读它 → 必须 `@Volatile`。
     */
    @Volatile
    private var subjectDetector: SubjectDetector? = null

    /**
     * 人脸检测器（M3-01）。模型加载失败为 null，此时拍人指导（姿势/光线）自动降级。
     * ★ 同 [subjectDetector]：M7-01 起跨线程赋值，需要 `@Volatile`。
     */
    @Volatile
    private var faceDetector: FaceDetector? = null

    /**
     * 人体姿态检测器（M8-03，BlazePose）。模型加载失败为 null，身体姿态引导自动降级。
     * ★ 同 [faceDetector]：跨线程赋值，`@Volatile`。
     */
    @Volatile
    private var poseDetector: PoseDetector? = null

    /** 主体追踪状态（★ 主线程独占） */
    private var trackState = SubjectTracker.State.INITIAL

    /** 对齐状态（★ 主线程独占） */
    private var alignState = AlignmentStateMachine.State.NOT_ALIGNED

    /** 平滑后的推荐框（★ 主线程独占，归一化 0~1） */
    private var guideFrame: SubjectBox? = null

    // ===== M5-05：构图就绪自动拍摄（规格 A6）=====
    // 对齐锁定后持续稳住 N 毫秒 → 自动释放快门。纯逻辑判定收在 AutoCaptureTrigger 里，
    // 本类只负责"按帧驱动 + 到点按快门"。

    /** 自动拍摄触发器（★ 主线程独占，纯状态机） */
    private val autoCaptureTrigger = AutoCaptureTrigger()

    /** 自动拍摄开关（★ 主线程独占；默认关，见 Settings 的说明） */
    private var autoCaptureEnabled = false

    // ===== M6-08：一键轻修（规格 B3）=====
    // 拍照时按画面统计自动做一次**保守**的白平衡/对比度微调 + 美颜兜底。
    // 推导逻辑全在纯函数 AutoEnhance 里，本类只持有开关状态（并在按快门时把开关交给拍照线程）。

    /** 一键轻修开关（★ 主线程独占；默认关 —— 规格要求「绝不强制自动修图」） */
    private var autoEnhanceEnabled = false

    // ===== M7-02：水印（规格 D3）=====
    // 「机身 / 自定义水印，默认可在设置关闭」：默认开，成片右下角标一行字（默认是设备型号）。

    /** 水印开关（★ 主线程独占；默认开，理由见 Settings 字段说明） */
    private var watermarkEnabled = true

    /** 自定义水印文字（★ 主线程独占；空串表示用设备型号） */
    private var watermarkText = ""

    // ===== M4-04：智能焦段推荐（主体占比 → 焦段档位）=====
    // 线程分工：占比计算与档位决策（纯函数）+ 变焦下发都收口到主线程。

    /** 当前焦段档位（★ 主线程独占），初始为主摄 */
    private var focalTier = FocalRecommender.INITIAL

    /** 上次焦段切换的单调时间戳（冷却判断用，★ 主线程独占） */
    private var focalSwitchAtMs = 0L

    // ===== M4-05：手动变焦（用户双指捏合，2026-09-25）=====

    /** 当前变焦倍数（★ 主线程独占），供手势按比例累乘与 UI 显示 */
    private var currentZoomRatio = 1f

    /** 本次捏合手势开始时的倍数（★ 主线程独占），避免逐帧累乘漂移 */
    private var scaleStartZoom = 1f

    /**
     * 手动变焦「AI 让位」截止时间戳（★ 主线程独占）。
     *
     * 用户捏合后的一段时间内，[updateFocalTier] 不下发自动焦段 ——
     * 否则用户刚放大，AI 立刻按主体占比把画面拽回去，体验像在「打架」。
     */
    private var manualZoomUntilMs = 0L

    // ===== 2026-10-03：Doka 式「对准圆圈 + 自动拉近」=====
    // 交互模型：用户只做一件事 —— 转动手机把白点（主体中心）套进圆圈（推荐锚点）。
    // 套准后相机自动逐级推近，直到主体占比合适为止。
    // 判定在 TargetAlignAdvisor（纯函数），级进决策在 AutoZoomController（纯函数），本类只做编排。

    /** 对准状态（★ 主线程独占） */
    private var targetAlignState = TargetAlignAdvisor.State.SEARCHING

    /** 上次自动拉近的时间戳（冷却判断用，★ 主线程独占） */
    private var autoZoomAtMs = 0L

    /** 对准成功的那一刻（用于只播一次脉冲反馈，★ 主线程独占） */
    private var lastAlignedAtMs = 0L

    /** 当前给用户的顶部对准提示（★ 主线程独占，避免重复下发同一文案） */
    private var currentTopHint: String? = null

    /** 顶部提示上次切换的时间戳（节流用，★ 主线程独占） */
    private var topHintAtMs = 0L

    // ===== 2026-10-03：稳定选优（对标 Doka「AI 正在选取最佳区域，请保持手机不动」）=====
    // 对准并举稳 1.5 秒 → 收 3 帧打分 → 挑最优的一帧参数出片，用户全程不用按快门。
    // 判定在 HoldSteadyTrigger（纯状态机），选优在 StableShotSelector（纯函数）。

    /** 举稳触发器（★ 主线程独占，纯状态机） */
    private val holdSteadyTrigger = HoldSteadyTrigger()

    /** 稳定选优开关（★ 主线程独占；默认关，与自动拍摄保持一致"绝不擅自出片"） */
    @Volatile
    private var stableShotEnabled = false

    /** 本轮已收集的候选帧（★ 主线程独占） */
    private val shotCandidates = mutableListOf<StableShotSelector.Candidate>()

    /** 是否正在收帧选优（★ 主线程独占；true 时快门与自动拍摄都要让位） */
    private var selectingShot = false

    /** 本轮收帧的起始时刻（★ 主线程独占，用于超时放弃） */
    private var selectingSinceMs = 0L

    // ===== 2026-10-04：智能自动取景（对标 Doka「AI 自动选取最佳区域」）=====
    // 与「对准圆圈 + 自动拉近」的区别：那条路要求**用户先把主体转进圆圈**，
    // 相机才帮忙推近；本项是**相机自己找** —— 在一幅画面里搜索最值得拍的那一块，
    // 并自动裁切 + 拉近（数码变焦）把它变成主体。用户什么都不用做。
    // 决策在 SmartFramer（纯函数），本类只做编排与下发。

    /**
     * 智能自动取景开关（★ 主线程独占；默认关）。
     *
     * ★ 默认关的理由：它会**改物理变焦**，属于"相机替用户动镜头"的强行为。
     *   与「自动拍摄」「稳定选优」一致 —— 一律用户主动开启才生效。
     */
    @Volatile
    private var smartFramerEnabled = false

    /** 上次自动取景动作的单调时间戳（★ 主线程独占）；同时作为冷却起点与提示展示起点 */
    private var smartFramerAtMs = 0L

    /** 当前生效的裁切窗（★ 主线程独占，归一化）；null = 无提示。供构图层画压暗框。 */
    private var smartFramerWindow: SmartFramer.Window? = null

    /**
     * 同一个裁切窗**持续**多久才采纳（★ 防抖，2026-10-06 由帧数改为时长）。
     *
     * 起始时间戳（单调毫秒）；0 表示"当前没有在计时的候选窗"。
     *
     * ★ 复用「连续确认才判定」的教训（易错点 6）：主体框逐帧会抖，
     *   单帧的"最佳窗"可能这次在左、下次在右 → 相机疯狂来回拉。
     *   要求持续 [SMART_FRAMER_CONFIRM_MS] 都指向同一个档位才真正下发。
     *   ★ 用时长而不是帧数：帧率一变（自适应快慢档），"N 帧"的物理时长就变了。
     */
    private var smartFramerStreakSinceMs = 0L

    /** 上一次决策的倍数（与本次比较，判断是否"同一个窗"） */
    private var smartFramerLastZoom = 0f

    /** 上一次自动取景的决策结论（★ 主线程独占）；只用于"结论变化时打一条日志"，避免每帧刷屏 */
    private var smartFramerVerdict = ""

    /** 「读不到变焦范围」只告警一次，避免每帧刷屏（★ 主线程独占） */
    private var smartFramerZoomUnavailableLogged = false

    // ===== 拍摄模式：自动 / 拍人 / 拍景（2026-10-05，老表要求）=====
    //
    // 老表原话："这 app 现在不是无法分清拍人还是拍景，可不可以设置个按钮，点一下就可以切换模式，
    // 拍人就以人为主角、景为承托，拍景则相反。"
    //
    // ★ 这条需求正好补上一个**真机验证暴露的硬伤**：在此之前模式是"推断"出来的
    //   （人像模型检出人 → 拍人，否则拍景），可那个模型**只认人**，画面里没人时必然返回 null
    //   → 它的"拍景"结论其实是"没检出人"，**不等于"这是个风景"**；
    //   再叠加偶发误检，模式会来回跳，用户看到的就是"相机一直在乱指挥"。
    //   → 给用户一个**明确的手动开关**，自动判断只在 AUTO 档兜底。

    /** 当前拍摄模式（★ 主线程独占，默认自动） */
    private var shootingMode = ShootingMode.DEFAULT


    /** 双指捏合手势检测器（★ 主线程独占），在 [setupUI] 中初始化 */
    private var scaleDetector: ScaleGestureDetector? = null

    /**
     * 本次触摸序列是否发生过捏合（★ 主线程独占）。
     *
     * 用于区分「单击收面板」与「捏合缩放」：捏合结束时也会来一个 ACTION_UP，
     * 若不加区分，用户刚缩放完画面就会顺带把滤镜面板收掉。
     */
    private var gestureWasPinch = false

    /** 「读不到变焦范围」只告警一次，避免每次捏合刷屏（★ 主线程独占） */
    private var zoomUnavailableLogged = false

    /**
     * 水平仪（2026-09-30，对齐 Doka/Mola 的水平校正条）。
     * 重力传感器 → 倾斜角 → 构图层画水平线。设备无传感器时为 null（静默降级）。
     */
    private var levelMonitor: LevelMonitor? = null

    // ===== 手动指定主体（2026-09-30，对齐 Mola「手动选主体」）=====

    /** 用户手动指定的主体框（★ 主线程独占）；null 表示使用自动检测 */
    private var manualSubject: SubjectBox? = null

    /** 手动主体的失效时间戳（★ 主线程独占），超时后回落到自动检测 */
    private var manualSubjectUntilMs = 0L

    // ===== 姿势小贴士轮换（2026-09-30，对齐 Doka「人像姿势库」）=====

    /** 当前贴士序号（★ 主线程独占），循环取自 [PoseTips] */
    private var poseTipIndex = 0

    /** 上次切换贴士的时间戳（★ 主线程独占） */
    private var lastPoseTipAtMs = 0L

    // ===== M3 集成：指导文案呈现（文案合成 + 防抖 + 淡入淡出）=====
    // 线程分工：文案合成（纯函数）与 UI 呈现都收口到主线程。

    /** 当前显示的指导文案（★ 主线程独占），null 表示当前无提示 */
    private var guideMessage: String? = null

    // ===== 景物构图提示（与人物提示互斥，2026-09-25 用户反馈）=====
    // 原先景物提示（场景构图建议）与人物提示（姿势/光线）会同时显示、叠在一起看不清。
    // 现在只保存文本，由 onFrameAnalyzed 按"画面里有没有人"统一下发 —— 有人时让位给人物指导。

    /** 当前场景的景物构图提示主文案（★ 主线程独占） */
    private var sceneGuideText: String? = null

    /** 当前场景的景物构图提示副文案（★ 主线程独占） */
    private var sceneGuideTip: String? = null

    /**
     * 本帧待显示的场景构图卡片（★ 主线程独占，2026-10-03）。
     *
     * ★ 为什么要单独存一张卡片、而不在 onFrameAnalyzed 里直接显示：
     * 帧内的显示优先级是 **AI 引导（构图/光线/姿势）> 场景构图建议**。
     * 而 [updateGuidanceMessage] 是在设置本字段**之后**才跑的，
     * 它若算出了 AI 建议就会覆盖显示；算不出（返回 null）时才轮到场景建议。
     * 把这个"谁优先"的判断留给显示层（[showGuideMessage]），
     * 而不是在两个方法之间来回判断 —— 避免又出现"两个地方各判一次、结论不一致"的老问题。
     */
    private var pendingSceneGuide: GuidanceCard.Card? = null

    /**
     * 最近一次"检测到人"的单调时间戳（★ 主线程独占）。
     * 配合 [PERSON_HOLD_MS] 做滞回，避免人脸检测抖动导致提示文案来回闪。
     */
    private var lastPersonSeenAtMs = 0L

    /**
     * 「连续检测到人」的**起始时间戳**（★ 主线程独占，2026-09-30 引入 / 2026-10-06 改为时长）。
     *
     * 单帧命中不足以判定画面里有人（真机实测人脸/人体检测会偶发单帧误检，
     * 约每 3 秒蹦一次 → 提示文字反复闪）。需**持续** [PERSON_CONFIRM_MS] 命中才算有人。
     *
     * ★ 原来是"连续 2 帧"，分析提速后帧间隔从 500ms 变成 ~150ms，
     *   2 帧的防抖窗口从 1 秒缩到 0.3 秒 —— 必须改成时长才不会被静默削弱。
     */
    private var personStreakSinceMs = 0L

    /**
     * 取景引导是否"正在被用户看着"（★ 跨线程：主线程写、分析线程读，故 `@Volatile`）。
     *
     * 分析线程据此选采样间隔（见 [ANALYSIS_INTERVAL_ACTIVE_MS]）：
     * 引导激活时提速让位置跟得上手，空闲时回落省电。
     * 默认 false —— 分析线程在没收到任何引导信号时按空闲档跑，不会因为读不到而乱提速。
     */
    @Volatile
    private var guideActive = false

    /** 上次文案切换的单调时间戳（用于 3 秒防抖，★ 主线程独占） */
    private var guideMessageSwitchAtMs = 0L

    // 参数管理
    private val parameterManager = ParameterManager()

    // 美颜
    private val beautyProcessor = BeautyProcessor()
    private var beautySettings = BeautyProcessor.BeautySettings()
    private var isBeautyEnabled = false

    /**
     * 最近一次帧分析得到的**面部几何**（归一化眼位，M6-05 大眼用）+ 取得它的时刻。
     *
     * ★ 只存**归一化**坐标：分析帧与成片尺寸差几十倍，存像素值就必须做换算，
     * 而换算一旦出错就是"变形落在错误位置"（上一轮 `lastFaceBounds` 就是这个问题，已删除）。
     * 画幅是否一致由 `BigEyeWarp.aspectMatches` 在应用前把关。
     */
    private var lastFaceGeometry: FaceGeometry? = null
    private var lastFaceGeometryAtMs = 0L

    /**
     * 设置持久化（M1-06）。在 [onCreate] 中初始化并加载一次。
     *
     * 用法：读走 [SettingsStore.current]（同步、零阻塞）；写调用 `setXxx()`（内存立即生效、异步落盘）。
     */
    private lateinit var settingsStore: SettingsStore

    // 倒计时
    private val timerManager = TimerManager()

    /**
     * 拍照管线（M1-07 第 2 步拆出）。
     *
     * 拍照链路（取图 → 美颜 → 参数调节 → 滤镜 → 保存）与倒计时编排已全部收进它，
     * 本类只保留「提供拍照用例 / 拍照参数快照 / UI 回调」三类职责。
     * 它在 [onCreate] 中构造，因为依赖 cameraController / timerManager 等成员。
     */
    private lateinit var captureHandler: CaptureHandler

    /**
     * 录像编排（M8-01）。与 [captureHandler] 并列：一个管“按下快门→成片”，一个管“这一段视频”。
     *
     * 不并入 CaptureHandler 的理由：两者产出物（JPEG 位图 vs MP4 文件）、依赖的用例
     * （ImageCapture vs VideoCapture）、失败面（内存不足 vs 编码器/存储）完全不同，
     * 混在一起只会让那个类长成“什么都管”的上帝类。
     */
    private lateinit var videoRecordingHandler: VideoRecordingHandler

    /** 当前是否录像模式（★ 主线程独占）。 */
    private var isVideoMode = false

    /** 是否正在录制（★ 主线程独占）。快门行为、按钮禁用、模式切换拦截都以它为准。 */
    private var isRecording = false

    /**
     * 底部参数条**当前选中的参数**（2026-10-04 改版，★ 主线程独占）。
     *
     * 默认曝光 —— 拉开参数条立刻有东西可调，不会给一个"空白滑杆"。
     */
    private var selectedParam = ParamPanel.ParamKind.EXPOSURE

    // 滤镜
    private val filterProcessor = FilterProcessor()
    private var currentFilter = FilterProcessor.FilterType.NONE

    /**
     * 滤镜强度 0~1（M5-03 调色盘滑杆）。
     *
     * ★ 主线程独占：滑杆回调写、`buildCaptureSnapshot()` 读。
     * 拍照线程拿到的是快照里的副本，不会读到"改了一半"的值。
     */
    private var currentFilterIntensity = 1f

    /**
     * 最近一次产出的媒体（照片或视频）+ 它是不是视频。
     *
     * ★ 为什么要连“类型”一起记（M8-01）：相册按钮的行为要跟着变 ——
     *   照片进编辑页、视频交系统播放器。只记 URI 不记类型的话，
     *   录完视频再点相册会把 mp4 塞给图片解码器，用户只会得到一个“打不开”。
     */
    private var lastMediaUri: android.net.Uri? = null
    private var lastMediaIsVideo = false

    /**
     * 相册入口显示的缩略图（2026-09-30，★ **只允许主线程读改**）。
     *
     * 相册按钮现在显示"最近一张照片"，像主流相机那样。
     * 回收责任在本类：换图时回收旧图（不复用会把连拍的内存慢慢吃掉）。
     */
    private var galleryThumb: android.graphics.Bitmap? = null

    /** 缩略图当前对应的 Uri：相同则跳过重复解码（★ 主线程独占）。 */
    private var galleryThumbUri: android.net.Uri? = null

    /** 缩略图解码线程（只在后台解码 + 查相册，不占用相机/分析线程）。 */
    private var thumbExecutor: java.util.concurrent.ExecutorService? = null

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

        /** 需要申请的权限。目前仅相机；后续 M8 加录音等再追加。 */
        private val REQUIRED_PERMISSIONS = arrayOf(Manifest.permission.CAMERA)

        /**
         * 图像分析的采样间隔（毫秒）—— **自适应两档**（2026-10-06）。
         *
         * ## 为什么不能再是固定 500ms
         * 老表反馈"引导时一卡一卡的，没有 Doka 丝滑"。真机日志实测到根因：
         * 节流固定在 500ms，而单帧分析本身要 ~385ms（场景分类 105ms + 主体/人脸/人体/灰度/看点 280ms）
         * → **实际分析帧率只有约 1.7 帧/秒**。
         * 白点/圆圈的位置只在分析出结果时才更新，1.7Hz 的位置更新在人眼里就是"一跳一跳"。
         *
         * ## 为什么要回落到 500ms
         * 帧分析是这条链路上最贵的一段（要跑 3 个 TFLite 模型 + 整帧灰度）。
         * 没人看引导的时候（没对准、没在自动取景）跑那么快纯属耗电发热，
         * 所以空闲时仍保持原来的 500ms；**只有引导真正需要跟手时才提速**。
         *
         * ★ 判据是 [guideActive]（主线程写、分析线程读，故为 `@Volatile`）。
         */
        private const val ANALYSIS_INTERVAL_IDLE_MS = 500L

        /** 引导激活时的采样间隔：让位置更新跟得上手（实际速率仍受单帧耗时限制）。 */
        private const val ANALYSIS_INTERVAL_ACTIVE_MS = 100L

        /**
         * 场景分类的独立节流（毫秒，2026-10-06）。
         *
         * 场景模型是**最贵的一步**（真机实测单帧 85~137ms，其中推理 50~97ms）。
         * 但它服务的只是"场景标签 + 场景参数下发"，而这些**本来就过防抖器**
         * （[com.zhimei.camera.ai.SceneStabilizer] 要求连续 3 次判定才切换），
         * 每帧重跑一遍纯属浪费 —— 省下来的 100ms 直接变成引导的跟手度。
         *
         * ★ 取 600ms：配合 3 次确认 ≈ 1.8 秒生效（原来 500ms × 3 = 1.5 秒，基本持平）。
         */
        private const val SCENE_CLASSIFY_INTERVAL_MS = 600L

        /**
         * 人体姿态检测的独立节流（毫秒，2026-10-06）。
         *
         * 它服务两件事：判断"画面里有没有人"（给 [PERSON_HOLD_MS] 那套防闪用）、
         * 以及姿势贴士。两者都不需要每帧——人不会 100ms 内进出画面。
         * 走 400ms 档，省下来的时间留给"主体/看点"这条真正影响跟手的链路。
         */
        private const val POSE_DETECT_INTERVAL_MS = 400L

        /**
         * 三个检测器共用的**方形预缩放位图**边长（像素，2026-10-06）。
         *
         * ## 为什么要有这张图
         * 三个检测器的模型输入分别是 256（主体）/ 128（人脸）/ 224（人体），
         * 而 `ModelRunner.fillImageInput` 会**各自**把整幅 720×1280 缩一遍
         * → 每帧三次大图降采样。改成先把整帧缩成一张方图、三个检测器都从它再缩，
         * 大图降采样就从 3 次变成 1 次（后面两次是 256→128/224，代价可忽略）。
         *
         * ## 为什么"方图"是等价的（不是近似）
         * `fillImageInput` 本来就无条件把输入**压成方形**（模型输入是正方形），
         * 所以"整帧 → 方图 → 模型"与"整帧 → 模型"在几何上完全一致，
         * 检测器输出的归一化框因此也完全一致。
         *
         * ## 为什么是 256
         * 取三个模型输入里的**最大值**（主体模型 [com.zhimei.camera.ai.subject.SubjectDetector]
         * 用的 `selfie_multiclass_256x256`）—— 这样主体检测连一次缩放都不用做。
         * ★ 若将来换更大的模型，这里要跟着调大，否则会从 256 放大、白白糊掉细节。
         */
        private const val DETECTOR_SQUARE_SIZE = 256

        /**
         * 看点框时间平滑的时间常数（毫秒，2026-10-06）。
         *
         * 比显示层（[com.zhimei.camera.ai.composition.GuideSmoother.DEFAULT_TAU_MS] = 80ms）大得多，
         * 因为两者治的是不同的病：
         * - 显示层治"台阶感"（两帧之间的跳跃）→ 小 τ，只要不黏手
         * - 这一层治"框在两个候选区域之间来回横跳"→ 大 τ，压住的是**目标本身**的噪声
         *
         * 250ms ≈ 1.5 个分析帧：既能明显压住横跳，又不会让"用户换了目标"之后反应迟钝。
         */
        private const val INTEREST_SMOOTH_TAU_MS = 250f

        /**
         * 看点框"位置跳变过大"的阈值（归一化，2026-10-06）。
         *
         * 超过它就不复现历史、直接对齐到新框 —— 依据是"这一定换了主体"。
         * 0.30 ≈ 画面短边的三成：白点在帧内横跳通常远小于它，
         * 而"从左边那丛树跳到右边那栋楼"会明显超过它。
         */
        private const val INTEREST_SNAP_DISTANCE = 0.30f

        /**
         * 判定「画面里确实有人」所需的**连续命中时长**（毫秒，2026-10-06 从帧数改为时长）。
         *
         * ## 为什么必须从"2 帧"改成"700 毫秒"
         * 原实现是"连续 2 帧命中"（写死按 500ms 一帧 ≈ 1 秒）。分析提速后帧间隔变成 ~150ms，
         * 2 帧只要 0.3 秒 —— **防抖窗口凭空缩水 3 倍**，真机实测那种"偶发单帧误检"
         * （约每 3 秒蹦一次）就会重新有机会攒够帧数，提示文字又开始闪。
         *
         * ★★ 这是一条通用教训：**任何"连续 N 帧"的防抖，一旦帧率会变，就必须换成"连续 T 毫秒"**。
         *   否则调快帧率会静默削弱所有防抖（单测还全绿 —— 因为单测也是按帧喂的）。
         */
        private const val PERSON_CONFIRM_MS = 700L

        /**
         * 手动变焦后 AI 让位时长（毫秒，2026-09-25）。
         *
         * 用户捏合变焦后这段时间内不下发自动焦段，避免「用户刚放大、AI 立刻拽回去」。
         * 5 秒既能覆盖一次连续调整，又不会让 AI 长时间「失联」。
         */
        private const val MANUAL_ZOOM_HOLD_MS = 5000L

        /**
         * 「检测到人」的保持时长（毫秒，2026-09-25）。
         *
         * 人脸/人体检测**逐帧并不稳定**（实测前置摄像头下会在"有/无"之间抖动），
         * 若直接按本帧结果切换景物/人物提示，两套文案会每 0.5 秒来回闪一次。
         * 检测到人后保持这段时间内都算「有人」，让提示稳定不闪。
         */
        private const val PERSON_HOLD_MS = 2500L

        /**
         * 相册入口缩略图的目标边长（像素，2026-09-30）。
         *
         * 按钮本身只有 48dp（约 130~150px），取 160 足够清晰又不浪费内存
         * （原图可能是 4000×3000 ≈ 48MB，直接读进来对小内存机型是灾难）。
         */
        private const val GALLERY_THUMB_PX = 160

        /**
         * 手动指定主体的保持时长（毫秒，2026-09-30）。
         *
         * 用户点一下画面指定主体后，这段时间内**优先于自动检测**（AI 选错时的人工纠正）。
         * 超时后自动回到自动检测，避免用户忘记取消、主体长期锁在错误位置。
         */
        private const val MANUAL_SUBJECT_HOLD_MS = 8000L

        /** 手动指定主体时构造的框边长（占画面比例） */
        private const val MANUAL_SUBJECT_SIZE = 0.30f

        /**
         * 顶部对准提示的文案（2026-10-03，对标 Doka）。
         *
         * 只有一句话：告诉用户"把白点转进圆圈"。用户不需要理解构图规则 ——
         * 这正是 Doka 那套交互最省心的地方。
         */
        private const val HINT_ALIGN_TARGET = "请对准彩色圆环"

        /**
         * 顶部提示的**最小切换间隔**（毫秒，2026-10-03）。
         *
         * 对准状态在白点掠过圆圈边缘时会反复翻转（即使有滞回也可能在极端抖动下翻转），
         * 提示文案若跟着逐帧切换就会闪。加一道节流：同一文案在此时长内不重复下发，
         * 状态确实稳定变化时才切换（与 PERSON_HOLD_MS 是同一类防抖思路）。
         */
        private const val TOP_HINT_THROTTLE_MS = 800L

        /**
         * 稳定选优的收帧超时（毫秒，2026-10-03）。
         *
         * 收满 [StableShotSelector.TARGET_FRAMES] 帧就出片，但若中途用户动了手机、
         * 帧迟迟收不齐，超过这个时长就**放弃本轮**（而不是拿陈旧帧出片）。
         * 3 秒 ≈ 目标帧数的两倍余量：正常收 3 帧约 1.5 秒，这里给一倍冗余。
         */
        private const val STABLE_SHOT_TIMEOUT_MS = 3000L

        /** 稳定选优的提示文案（顶部对准提示条复用同一处 UI） */
        private const val HINT_SELECTING = "AI 正在选取最佳区域，请保持手机不动"

        /**
         * 姿势小贴士轮换间隔（毫秒，2026-09-30，对齐 Doka「人像姿势库」）。
         *
         * 只在「画面里有主体 + 当前无更高优先级建议」时展示，按此间隔换下一条。
         * 12 秒既能让人读完，又不会频繁变动干扰取景。
         */
        private const val POSE_TIP_INTERVAL_MS = 12000L

        /**
         * 面部几何的最长可用时长（毫秒，M6-05 大眼）。
         *
         * 帧分析每 500ms 一次，所以 1500ms 相当于"最近 3 次分析里出现过人脸"。
         * 为什么允许"不是当前帧"：按下快门那一帧不一定检出人脸，
         * 用刚消失前的位置比"整段跳过"体验更好。
         * 但必须有上限 —— 否则人已经走开，变形还会落回原来的位置。
         */
        private const val FACE_GEOMETRY_MAX_AGE_MS = 1500L

        /**
         * 等待分析线程池终止的最长时间（毫秒）。
         *
         * 释放场景分类器（含 TFLite native Interpreter）前必须确认分析线程已停止，
         * 否则可能出现"分析线程正在推理、主线程已把 Interpreter 释放"的竞态。
         * 单帧分析通常在数十毫秒内完成，500ms 足够；超时也会继续释放，只是记录警告。
         */
        private const val EXECUTOR_SHUTDOWN_TIMEOUT_MS = 500L

        /**
         * 智能自动取景的确认时长（毫秒，2026-10-04；2026-10-06 从帧数改为时长）。
         *
         * 主体框逐帧会抖 → 单帧的"最佳窗"可能忽左忽右。要求**持续**这么久都指向
         * 同一个倍数档才采纳，误检攒不够时长（复用易错点 6 "连续确认"的教训）。
         *
         * ★ 原为"连续 4 帧 ≈ 2 秒 @500ms"。分析提速到 ~150ms 一帧后，
         *   4 帧只有 0.6 秒 → 防抖窗口缩水 3 倍。**帧率可变时"连续 N 帧"必须换成"连续 T 毫秒"**，
         *   否则提速会静默削弱防抖，而且单测（按帧喂）永远是绿的。
         */
        private const val SMART_FRAMER_CONFIRM_MS = 700L

        /**
         * 智能自动取景两次动作之间的冷却（毫秒，2026-10-04）。
         *
         * 下发变焦后要给相机对焦/曝光稳定的时间，否则画面会"一顿一顿"地推。
         * 与 [AutoZoomController.STEP_COOLDOWN_MS] 同量级（1.2s）刻意取更长一点：
         * 自动裁切的步子比"对准后推近"更大，更需要稳。
         */
        private const val SMART_FRAMER_COOLDOWN_MS = 1800L

        /**
         * 智能自动取景"提示框"的展示时长（毫秒，2026-10-04）。
         *
         * 提示框 = 裁切窗边框 + **窗外压暗**。它是"相机刚才做了什么"的一次性说明，
         * 不能常驻 —— 否则压暗会永久盖在取景画面上，用户看什么都暗一块。
         * 2.5 秒足够看清"相机取的是这一块"，又不会碍事。
         */
        private const val SMART_FRAMER_FEEDBACK_MS = 2500L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        launchStartedAt = SystemClock.elapsedRealtime()   // ★ M7-01 打点起点
        super.onCreate(savedInstanceState)
        Log.i(TAG, "onCreate: 智美相机启动 (SDK=${Build.VERSION.SDK_INT}, 分析间隔=空闲 ${ANALYSIS_INTERVAL_IDLE_MS}ms / 引导中 ${ANALYSIS_INTERVAL_ACTIVE_MS}ms, 场景 ${SCENE_CLASSIFY_INTERVAL_MS}ms, 人体 ${POSE_DETECT_INTERVAL_MS}ms)")
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        markLaunch("视图 inflate 完成")

        cameraExecutor = Executors.newSingleThreadExecutor()
        // 2026-09-30：相册缩略图解码专用线程 —— 不复用相机线程，
        // 免得解码一张图把相机回调/帧分析堵在后面
        thumbExecutor = Executors.newSingleThreadExecutor()

        // 相机控制（M1-07 第一步拆出）：把"相机硬件层"独立成类，本类只保留业务与 UI。
        // analyzer 传入本类的 SceneAnalyzer —— 帧分析的业务逻辑仍留在 Activity（第 3 步再收口）。
        cameraController = CameraController(
            context = this,
            lifecycleOwner = this,
            previewView = binding.previewView,
            analysisExecutor = cameraExecutor,
            analyzer = SceneAnalyzer()
        )

        // ★ M7-01：以下六件事（三个 AI 模型加载 / 硬件能力探测 / 模型清单扫描 / 推理自检）
        //   原先都排在 onCreate 里同步执行 —— 合计要读 33MB 模型再交给 TFLite + GPU，
        //   慢的机型可以吃掉一秒以上，而它们**与"按下第一张照片"毫无关系**。
        //   现在全部挪到 [runDeferredInit]（相机就绪之后触发，且重活在后台线程）。
        //   期间若有帧投递：三个检测器都是可空类型 → 自动降级为"不识别"，不崩不错。
        markLaunch("关键路径就绪（模型加载/硬件探测/自检已延后）")

        val permissionGranted = allPermissionsGranted()
        Log.d(TAG, "相机权限状态: ${if (permissionGranted) "已授权" else "未授权，发起申请"}")
        if (permissionGranted) {
            startCamera()
        } else {
            requestCameraPermission.launch(Manifest.permission.CAMERA)
        }

        // 设置持久化（M1-06）：读回上次的开关与选择并应用，重启后不丢。
        // 刻意放在 setupUI() 之前 —— 这样界面首次渲染就已经是"上次的样子"，
        // 不会先显示默认值再跳变。
        settingsStore = SettingsStore.get(this)
        applySavedSettings(settingsStore.loadBlocking())

        setupPerfMonitor()

        // 拍照管线（M1-07 第 2 步拆出）：构造时注入"取用例 / 读参数快照 / UI 回调"三种能力。
        // 所有回调都已由 CaptureHandler 内部派发到主线程，这里直接写 UI 操作即可。
        captureHandler = CaptureHandler(
            context = this,
            getImageCapture = { cameraController.imageCapture },
            snapshotProvider = { buildCaptureSnapshot() },
            timerManager = timerManager,
            beautyProcessor = beautyProcessor,
            filterProcessor = filterProcessor,
            onCaptureButtonEnabled = { enabled -> binding.btnCapture.isEnabled = enabled },
            onPhotoSaved = { uri ->
                lastMediaUri = uri
                lastMediaIsVideo = false
                // 2026-09-30：拍完立刻把相册入口的缩略图换成这张新照片
                refreshGalleryThumbnail()
            },
            onToast = { msg -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() },
            onCountdownTick = { seconds -> binding.tvTimer.text = seconds.toString() },
            onCountdownVisibility = { visible ->
                binding.tvTimer.visibility = if (visible) View.VISIBLE else View.GONE
            },
        )

        // 录像编排（M8-01）：与拍照管线并列，各管各的产出物。
        // ★ 录音权限是“可选能力”：没有就录无声视频，而不是不让录（见 VideoRecordingHandler 类注释）。
        videoRecordingHandler = VideoRecordingHandler(
            context = this,
            getVideoCapture = { cameraController.videoCapture },
            hasAudioPermission = { hasAudioPermission() },
            onRecordingStarted = { updateRecordingUi(true) },
            onRecordingFinished = { updateRecordingUi(false) },
            onDurationChanged = { text -> binding.tvRecordingTime.text = text },
            onSaved = { uri ->
                lastMediaUri = uri
                lastMediaIsVideo = true
            },
            onToast = { msg -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() },
        )

        setupUI()

        // M5-02：后台预热 LUT 预设（每个风格生成一次 512×512 查表，合计约数百毫秒），
        // 避免用户首次切换滤镜时在主线程现算而顿挫。
        // 用一次性线程而非 cameraExecutor —— 后者被分析帧占用，预热会推迟分析。
        // 该线程只写 LutPresets 的并发缓存、不持有需回收的资源，故无需纳入 onDestroy 管理。
        Thread(Runnable { LutPresets.warmUp() }, "lut-warmup").apply { isDaemon = true }.start()

        markLaunch("onCreate 完成")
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

        // 快门（M8-01）：拍照模式走 CaptureHandler，录像模式在「开始/停止」之间切换。
        // 差异集中在 onShutterClicked 里，监听器本身保持一行。
        binding.btnCapture.setOnClickListener {
            onShutterClicked()
        }
        // 确保按钮可用
        binding.btnCapture.isEnabled = true
        binding.btnCapture.isClickable = true

        // ★ 手动变焦（M4-05，2026-09-25）：双指捏合缩放画面 + 倍数显示（点击复位 1x）
        setupZoomGesture()

        // ★ 水平校正条（2026-09-30）：重力传感器 → 构图层画水平线
        setupLevelIndicator()

        // 模式切换（M8-01；2026-09-30 改版为「拍照 / 录像」文字标签）：
        // 点哪个标签就切到哪个模式；已在目标模式则不做任何事（避免无谓的重绑相机）
        binding.btnModePhoto.setOnClickListener { switchCameraMode(toVideo = false) }
        binding.btnModeVideo.setOnClickListener { switchCameraMode(toVideo = true) }

        // ★ 拍摄模式切换（2026-10-05，老表要求）：点一下就在 自动 → 拍人 → 拍景 之间循环。
        //   放在顶部栏左侧 —— 右侧已被 滤镜/九宫格/更多 占满，左侧一直空着。
        binding.tvShootingMode.setOnClickListener { cycleShootingMode() }
        updateShootingModeLabel()

        // ★ 参数面板（2026-10-04 改版）：由「右侧竖排 4 条滑杆」改为
        //   「底部：点参数名 → 只出那一条横向滑杆」（见 ParamPanel）。
        binding.btnParamsHandle.setOnClickListener {
            val show = binding.paramsPanel.visibility != View.VISIBLE
            setParamsPanelVisible(show)
        }
        binding.btnParamClose.setOnClickListener {
            Log.d(TAG, "参数面板：用户点「完成」收起")
            setParamsPanelVisible(false)
        }
        // 复位：把当前参数拉回 0（滑杆拖过之后想精确回 0 很难，尤其曝光是 0.5 步长）。
        // ★ selectedParam 永远是"有滑杆"的那几个 —— selectParam 对白平衡是提前 return 的，
        //   所以这里不必再判白平衡。
        binding.btnParamReset.setOnClickListener {
            val kind = selectedParam
            binding.paramSlider.value = 0f          // 程序赋值不会触发 fromUser 回调
            onParamSliderChanged(0f)                // 所以显式下发一次
            Log.i(TAG, "参数复位: ${kind.label} → 0")
        }
        setupParamChips()
        binding.paramSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) onParamSliderChanged(value)
        }

        // 切换摄像头
        binding.btnSwitchCamera.setOnClickListener {
            // 切换逻辑（含朝向翻转与重新绑定）已收进 CameraController
            cameraController.switchLens { success ->
                if (!success) {
                    Toast.makeText(this, "相机启动失败", Toast.LENGTH_SHORT).show()
                } else {
                    // M4-04：切镜头后相机重新绑定、变焦重置为 1.0x，
                    // 同步复位焦段决策状态，避免「档位记录与实际变焦不符」
                    focalTier = FocalRecommender.INITIAL
                    focalSwitchAtMs = SystemClock.elapsedRealtime()
                    // M4-05：手动变焦状态同步复位（相机重新绑定后倍数回到 1.0x）
                    currentZoomRatio = 1f
                    updateZoomLabel()
                    Log.d(TAG, "切换镜头后复位焦段档位为 ${focalTier.displayName}")
                }
            }
        }

        // 构图切换 - 只在几种简单构图之间切换
        binding.btnComposition.setOnClickListener {
            currentCompositionIndex = (currentCompositionIndex + 1) % compositionTypes.size
            val type = compositionTypes[currentCompositionIndex]
            Log.d(TAG, "构图切换 → ${type.displayName} (索引 $currentCompositionIndex/${compositionTypes.size - 1})")
            binding.compositionOverlay.setCompositionType(type)
            // ★ setGuideInfo 自 2026-10-03 起已不在叠加层绘制（底部提示统一走卡片），
            //   保留调用只是明确"切构图时清掉上一次的场景建议文本"，避免旧文案残留在字段里。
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

        // 构图就绪自动拍摄开关（M5-05）：对齐稳住 3 秒后自动释放快门
        binding.btnAutoCapture.setOnClickListener {
            setAutoCaptureEnabled(!autoCaptureEnabled)
            Toast.makeText(
                this,
                if (autoCaptureEnabled) "自动拍摄已开启：构图对齐并稳住 3 秒后自动拍"
                else "自动拍摄已关闭",
                Toast.LENGTH_SHORT
            ).show()
        }
        updateAutoCaptureButton()

        // ★ 稳定选优开关（2026-10-03，对标 Doka）：对准并举稳后自动收帧挑最优的一帧出片。
        //   ★ 与「自动拍摄」互斥（两者都会自动出片，同时生效就是连拍）：
        //     开启本项时若自动拍摄开着，先把它关掉，并明确告诉用户为什么。
        binding.btnStableShot.setOnClickListener {
            val turningOn = !stableShotEnabled
            if (turningOn && autoCaptureEnabled) {
                setAutoCaptureEnabled(false)
                Toast.makeText(this, R.string.stable_shot_yield_to_auto, Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(
                    this,
                    getString(
                        if (turningOn) R.string.stable_shot_tip_on else R.string.stable_shot_tip_off
                    ),
                    Toast.LENGTH_SHORT
                ).show()
            }
            // ★ 同时与「智能自动取景」互斥（2026-10-04）：一个改变焦、一个自动出片，
            //   两者都在"相机自己动"，同时开用户根本分不清是谁在动镜头。
            if (turningOn && smartFramerEnabled) setSmartFramerEnabled(false)
            setStableShotEnabled(turningOn)
        }
        updateStableShotButton()

        // ★ 智能自动取景开关（2026-10-04，对标 Doka）：
        //   相机在画面里搜索最值得拍的一块，自动裁切 + 拉近。
        //   ★ 与「稳定选优」互斥：两者都会自动改变画面状态（一个改变焦、一个自动出片），
        //     同时开用户会搞不清"是谁在动我的镜头"，所以开启本项时先把稳定选优关掉。
        binding.btnSmartFramer.setOnClickListener {
            val turningOn = !smartFramerEnabled
            if (turningOn && stableShotEnabled) {
                setStableShotEnabled(false)
                Toast.makeText(this, R.string.smart_framer_yield_to_stable, Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(
                    this,
                    getString(
                        if (turningOn) R.string.smart_framer_tip_on else R.string.smart_framer_tip_off
                    ),
                    Toast.LENGTH_SHORT
                ).show()
            }
            setSmartFramerEnabled(turningOn)
        }
        updateSmartFramerButton()

        // 一键轻修开关（M6-08）：拍照时自动做一次保守的提亮与校正
        binding.btnAutoEnhance.setOnClickListener {
            setAutoEnhanceEnabled(!autoEnhanceEnabled)
            Toast.makeText(
                this,
                if (autoEnhanceEnabled) getString(R.string.auto_enhance_tip_on)
                else getString(R.string.auto_enhance_tip_off),
                Toast.LENGTH_SHORT
            ).show()
        }
        updateAutoEnhanceButton()

        // 水印开关（M7-02）：点击开/关，长按改自定义文字（与倒计时按钮同一套交互）
        binding.btnWatermark.setOnClickListener {
            setWatermarkEnabled(!watermarkEnabled)
            Toast.makeText(
                this,
                if (watermarkEnabled) {
                    getString(R.string.watermark_tip_on, currentWatermarkLabel())
                } else {
                    getString(R.string.watermark_tip_off)
                },
                Toast.LENGTH_SHORT
            ).show()
        }
        binding.btnWatermark.setOnLongClickListener {
            showCustomWatermarkDialog()
            true
        }
        updateWatermarkButton()

        // 滤镜按钮
        binding.btnFilter.setOnClickListener {
            // ★ 2026-09-30：两个面板互斥 —— 打开滤镜条时收起「更多」，
            //   否则两个面板叠在一起，用户会看花
            if (binding.morePanel.visibility == View.VISIBLE) toggleMorePanel()
            toggleFilterPanel()
        }

        // ★ 更多面板（2026-09-30）：顶部收纳后的入口（定时 / 自动拍摄 / 一键轻修 / 水印）
        binding.btnMore.setOnClickListener { toggleMorePanel() }

        // ★ 白平衡按钮已并入底部参数条（2026-10-04）：选中「白平衡」条目后弹列表，
        //   不再需要独立按钮（见 selectParam / showWhiteBalanceDialog）。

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
            Log.i(TAG, "美颜关闭，参数已重置为默认值（磨皮/美白/大眼/瘦脸均归零）")
        }

        binding.seekSmooth.setOnSeekBarChangeListener(createBeautyListener {
            beautySettings = beautySettings.copy(smoothLevel = it)
            Log.d(TAG, "磨皮档位设为 $it → 当前美颜: ${beautyProcessor.getSettingsDescription(beautySettings)}")
        })
        binding.seekWhiten.setOnSeekBarChangeListener(createBeautyListener {
            beautySettings = beautySettings.copy(whitenLevel = it)
            Log.d(TAG, "美白档位设为 $it → 当前美颜: ${beautyProcessor.getSettingsDescription(beautySettings)}")
        })
        // 大眼（M6-05）：档位 1 即验收标准里的"力度 50%"（中心放大约 1.18 倍）
        binding.seekEye.setOnSeekBarChangeListener(createBeautyListener {
            beautySettings = beautySettings.copy(eyeLevel = it)
            Log.d(
                TAG,
                "大眼档位设为 $it（力度=${BigEyeWarp.strengthFor(it)}）" +
                        " → 当前美颜: ${beautyProcessor.getSettingsDescription(beautySettings)}"
            )
        })
        binding.seekSlim.setOnSeekBarChangeListener(createBeautyListener {
            beautySettings = beautySettings.copy(slimLevel = it)
            Log.d(TAG, "瘦脸档位设为 $it → 当前美颜: ${beautyProcessor.getSettingsDescription(beautySettings)}")
        })

        // 相册入口（M6-01 / M7-03 / M8-01）：
        // 点击 = 看最近一次产出（照片进编辑页、视频交播放器）；**长按 = 从系统相册导入旧照片**（规格 D1）
        binding.btnGallery.setOnClickListener {
            openLastMedia()
        }
        binding.btnGallery.setOnLongClickListener {
            pickFromGallery()
            true
        }

        // 初始化滤镜选择面板
        setupFilterChips()

        // 调色盘强度滑杆（M5-03）
        setupFilterIntensity()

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

        // 条目间距（dp → px）
        val gap = (8 * resources.displayMetrics.density).toInt()
        val padH = (14 * resources.displayMetrics.density).toInt()
        val padV = (7 * resources.displayMetrics.density).toInt()

        filterProcessor.getAllFilters().forEach { filterType ->
            // ★ 用 TextView 而非 MaterialButton（2026-09-30 修正）：
            //   MaterialButton 自带最小宽度与 inset，滤镜名变长（「徕卡黑白双摄」）时会被压缩，
            //   与相邻条目文字重叠。TextView + wrap_content 才能保证名字完整显示（外层可横向滚动）。
            val chip = TextView(this).apply {
                // ★ 把滤镜类型绑定到 View（体检问题 13）：选中态更新时从 tag 读，
                // 不再靠"子 View 下标 == 滤镜列表下标"对齐，布局顺序变了也不会错位
                tag = filterType
                text = "${filterType.iconRes} ${filterType.displayName}"
                textSize = 12f
                setTextColor(getColor(R.color.white))
                // 单行、不换行、不加字间距 —— 名字必须完整显示
                maxLines = 1
                isSingleLine = true
                gravity = android.view.Gravity.CENTER
                setPadding(padH, padV, padH, padV)
                background = getDrawable(R.drawable.bg_filter_chip)
                // 可点击（TextView 默认不可聚焦，需显式开启才有点击反馈）
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = gap }
                setOnClickListener { applyFilter(filterType) }
            }
            updateChipSelectedState(chip, filterType)
            container.addView(chip)
        }
        Log.d(TAG, "滤镜条目已生成: ${container.childCount} 个")
    }

    /**
     * 应用滤镜（★ 主线程，2026-09-30 抽出，供「用户手动选」与「场景自动套用」共用）。
     */
    private fun applyFilter(filterType: FilterProcessor.FilterType) {
        currentFilter = filterType
        Log.i(TAG, "应用滤镜: ${filterType.iconRes} ${filterType.displayName}")
        settingsStore.setFilter(filterType.name)  // 持久化（M1-06）
        GlFilterPipeline.setFilter(filterType)    // M5-01：GPU 预览实时变色
        Toast.makeText(this, filterType.displayName, Toast.LENGTH_SHORT).show()
        updateFilterSelection()
        updateFilterIntensityRow()   // M5-03：原图隐藏强度行
    }

    private fun updateFilterSelection() {
        val container = binding.filterChips
        for (i in 0 until container.childCount) {
            val chip = container.getChildAt(i) as? TextView ?: continue
            val filterType = chip.tag as? FilterProcessor.FilterType ?: continue
            updateChipSelectedState(chip, filterType)
        }
    }

    /** 按"当前选中滤镜"刷新单个 chip 的背景色，选中与未选中用同一处逻辑，避免状态分叉。 */
    private fun updateChipSelectedState(chip: TextView, filterType: FilterProcessor.FilterType) {
        chip.backgroundTintList = android.content.res.ColorStateList.valueOf(
            if (filterType == currentFilter) getColor(R.color.white_70)
            else getColor(R.color.white_30)
        )
    }

    private fun toggleFilterPanel() {
        setFilterPanelVisible(binding.filterPanel.visibility != View.VISIBLE)
    }

    /**
     * 显式设置滤镜条显隐（2026-10-04 抽出）。
     *
     * ★ 抽出来的原因：底部参数条与滤镜条**占同一块位置**，展开一个必须收起另一个。
     *   若参数条那边自己写 `binding.filterPanel.visibility = GONE`，
     *   就会漏掉"收起时把构图提示文字移回去"这步（[CompositionOverlay.setBottomPanelOpen]），
     *   造成提示文字错位。**所有滤镜条显隐都必须走这里**，保证副作用齐全。
     */
    private fun setFilterPanelVisible(visible: Boolean) {
        // ★ 与底部参数条互斥（2026-10-04）：两者锚在同一块底部区域，同时展开会叠在一起。
        //   注意这里直接置 GONE 而**不**递归调 setParamsPanelVisible(false)，
        //   以免两者互相调用形成死循环（参数条那边同理，看到的是"对方已收起"就直接设 GONE）。
        if (visible && binding.paramsPanel.visibility == View.VISIBLE) {
            binding.paramsPanel.visibility = View.GONE
            Log.d(TAG, "展开滤镜面板：自动收起参数面板")
        }
        binding.filterPanel.visibility = if (visible) View.VISIBLE else View.GONE
        // M5-03：打开面板时按当前滤镜同步强度行显隐（原图不显示）
        if (visible) updateFilterIntensityRow()
        // ★ 2026-09-30：面板展开时让构图提示文字上移 —— 两者原先在同一横带会互相遮挡
        binding.compositionOverlay.setBottomPanelOpen(visible)
        Log.d(TAG, "滤镜面板${if (visible) "展开" else "收起"}")
    }

    /**
     * 更多面板（2026-09-30）：定时 / 自动拍摄 / 一键轻修 / 水印。
     *
     * 这些功能原先都挤在顶部那排图标里（共 6 个），小屏容易溢出、也不好认。
     * 现在顶部只留「滤镜 / 九宫格 / 更多」，其余收进本面板，每项都带文字名。
     */
    private fun toggleMorePanel() {
        val visible = binding.morePanel.visibility != View.VISIBLE
        binding.morePanel.visibility = if (visible) View.VISIBLE else View.GONE
        // 面板展开时同样把构图提示文字上移，避免与面板叠在一起
        binding.compositionOverlay.setBottomPanelOpen(visible)
        // ★ 变焦倍数标签在面板展开时让位：它与面板处在同一横带
        //   （真机 dump：面板 y=[1800,2019]，而 1x 在 y=[1910,1998]），
        //   不隐藏会正好压在「一键轻修 / 水印」的文字上。
        binding.tvZoom.visibility = if (visible) View.GONE else View.VISIBLE
        Log.d(TAG, "更多面板${if (visible) "展开" else "收起"}")
    }

    // ===== 调色盘：滤镜强度（M5-03）=====

    /**
     * 强度滑杆（0~100）。拖动时**实时**下发到 GPU 管线（只改 uniform，无资源重建，故跟手）。
     *
     * 只在**松手时**落盘：拖动过程每秒可能产生几十次回调，每次都写 DataStore
     * 既无必要，也会把日志刷屏。
     */
    private fun setupFilterIntensity() {
        val slider = binding.sliderFilterIntensity
        val initialPercent = settingsStore.current.filterIntensity
        slider.value = initialPercent.toFloat()
        applyFilterIntensity(initialPercent)

        slider.addOnChangeListener { _, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            applyFilterIntensity(value.toInt())   // 实时预览
        }
        slider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) = Unit
            override fun onStopTrackingTouch(slider: Slider) {
                val percent = slider.value.toInt()
                settingsStore.setFilterIntensity(percent)   // 松手才落盘
                Log.i(TAG, "滤镜强度设为 ${percent}%（滤镜=${currentFilter.displayName}）")
            }
        })
        updateFilterIntensityRow()
    }

    /**
     * 应用滤镜强度：更新主线程字段（供拍照快照读）+ 下发 GPU 管线（实时预览）+ 刷新数值文案。
     *
     * 抽成一处，避免"改了下发忘了改字段"导致**预览与成片强度不一致**。
     */
    private fun applyFilterIntensity(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        currentFilterIntensity = clamped / 100f
        GlFilterPipeline.setIntensity(currentFilterIntensity)
        binding.tvFilterIntensity.text = String.format(Locale.US, "%d%%", clamped)
    }

    /**
     * 选中「原图」时隐藏强度行 —— 原图没有可调强度，显示出来只会让用户困惑。
     */
    private fun updateFilterIntensityRow() {
        binding.filterIntensityRow.visibility =
            if (currentFilter == FilterProcessor.FilterType.NONE) View.GONE else View.VISIBLE
    }

    // ===== 底部参数条（2026-10-04 改版） =====

    /**
     * 展开/收起底部参数条。
     *
     * ★ 与滤镜条互斥：两者都占底部同一块位置（都锚在 bottomBar 之上）——
     *   同时展开会叠在一起看不清（易错点 18 同族：显示通道只能有一个主人）。
     *   展开参数条时自动收起滤镜条，反之亦然。
     */
    private fun setParamsPanelVisible(show: Boolean) {
        if (show && binding.filterPanel.visibility == View.VISIBLE) {
            // 直接置 GONE（不走 setFilterPanelVisible）避免互相调用 —— 但**必须**补上
            // 滤镜条收起时的那个副作用：把构图提示文字移回原位。
            binding.filterPanel.visibility = View.GONE
            binding.compositionOverlay.setBottomPanelOpen(false)
            Log.d(TAG, "展开参数面板：自动收起滤镜面板")
        }
        binding.paramsPanel.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            // 展开时把滑杆同步到当前生效值（可能被场景预设改过）
            syncParamSliderToCurrent()
        }
        Log.d(TAG, "参数面板${if (show) "展开" else "收起"}")
    }

    /** 参数条顶部的「参数名」条目：点哪个，下排滑杆就切到哪个。 */
    private fun setupParamChips() {
        binding.paramChips.removeAllViews()
        for (kind in ParamPanel.kinds) {
            val chip = TextView(this).apply {
                text = kind.label
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.white_70))
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_filter_chip)
                isClickable = true
                isFocusable = true
                tag = kind
                setOnClickListener { selectParam(kind) }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            binding.paramChips.addView(chip, lp)
        }
    }

    /** dp → px（就地小工具，避免为几个控件引额外的扩展函数） */
    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    /**
     * 选中某个参数：高亮它的名字、把滑杆切到它的量程与当前值。
     *
     * 白平衡是枚举值，不用滑杆 —— 直接弹列表（见 [showWhiteBalanceDialog]）。
     */
    private fun selectParam(kind: ParamPanel.ParamKind) {
        if (kind == ParamPanel.ParamKind.WHITE_BALANCE) {
            // 白平衡没有滑杆：选中即弹列表，不改变当前选中项（避免滑杆量程被置成 0,0）
            showWhiteBalanceDialog()
            return
        }
        selectedParam = kind
        // 高亮：选中项白色加粗，其余 70% 白
        for (i in 0 until binding.paramChips.childCount) {
            val chip = binding.paramChips.getChildAt(i) as TextView
            val isSelected = chip.tag == kind
            chip.setTextColor(
                ContextCompat.getColor(this, if (isSelected) R.color.white else R.color.white_70)
            )
            chip.setTypeface(null, if (isSelected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
        binding.tvParamName.text = kind.label
        applySliderRange(kind)
        syncParamSliderToCurrent()
        Log.d(TAG, "参数条选中: ${kind.label}（量程 ${kind.from}~${kind.to} 步长 ${kind.step}）")
    }

    /** 把滑杆的量程/步长切到 [kind] 的定义（★ 先清零，避免旧值超出新量程导致崩溃）。 */
    private fun applySliderRange(kind: ParamPanel.ParamKind) {
        val slider = binding.paramSlider
        // Slider 要求 valueFrom < valueTo 且当前 value 在区间内；
        // 换量程前后都可能越界，故先置正中的 0（所有参数量程都含 0），再改区间。
        slider.value = 0f
        slider.valueFrom = kind.from
        slider.valueTo = kind.to
        slider.stepSize = kind.step
    }

    /** 把滑杆位置同步为**当前生效值**（场景预设可能改过它）。 */
    private fun syncParamSliderToCurrent() {
        val kind = selectedParam
        val current = when (kind) {
            ParamPanel.ParamKind.EXPOSURE -> parameterManager.getCurrentExposure()
            ParamPanel.ParamKind.SATURATION -> parameterManager.getCurrentSaturation()
            ParamPanel.ParamKind.CONTRAST -> parameterManager.getCurrentContrast()
            ParamPanel.ParamKind.SHARPNESS -> parameterManager.getCurrentSharpness()
            ParamPanel.ParamKind.WHITE_BALANCE -> 0
        }
        val pos = ParamPanel.sliderPosition(kind, current)
        binding.paramSlider.value = pos
        binding.tvParamValue.text = ParamPanel.formatValue(kind, pos)
    }

    /** 滑杆拖动（仅用户操作时触发）：下发到 ParameterManager 并刷新数值显示。 */
    private fun onParamSliderChanged(value: Float) {
        val kind = selectedParam
        val intValue = ParamPanel.toManagerValue(value)
        when (kind) {
            ParamPanel.ParamKind.EXPOSURE ->
                parameterManager.setManualExposure(intValue, cameraController.camera)
            ParamPanel.ParamKind.SATURATION -> parameterManager.setManualSaturation(intValue)
            ParamPanel.ParamKind.CONTRAST -> parameterManager.setManualContrast(intValue)
            ParamPanel.ParamKind.SHARPNESS -> parameterManager.setManualSharpness(intValue)
            ParamPanel.ParamKind.WHITE_BALANCE -> Unit
        }
        binding.tvParamValue.text = ParamPanel.formatValue(kind, value)
    }

    // ===== 白平衡选择 =====

    private fun showWhiteBalanceDialog() {
        val wbOptions = ParamPanel.whiteBalanceOptions()
        val names = wbOptions.map { it.displayName }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("白平衡")
            .setSingleChoiceItems(names, wbOptions.indexOf(parameterManager.getCurrentWhiteBalance())) { dialog, which ->
                parameterManager.setManualWhiteBalance(wbOptions[which], cameraController.camera)
                // 白平衡不用滑杆：把当前值显示换成档位名，让用户看到选了什么
                binding.tvParamName.text = ParamPanel.ParamKind.WHITE_BALANCE.label
                binding.tvParamValue.text = ParamPanel.whiteBalanceLabel(wbOptions[which])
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

    /**
     * 启动相机（★ M7-01：这是"能拍"的终点，所有无关初始化都已为它让路）。
     *
     * M1-07 第一步：原先这里内联了约 60 行相机绑定代码（Provider 获取、三个用例的构建与绑定），
     * 现已整体搬进 [CameraController]；本方法只保留「失败时提示」与「M7-01 打点」两件 UI 层职责。
     *
     * 相机就绪时打 `i` 级里程碑日志 —— 它就是「冷启动到可拍」这一验收指标的数字来源；
     * 同时在这里启动延后初始化（模型加载等），保证它们不与关键路径抢 CPU。
     */
    private fun startCamera() {
        cameraController.start { success ->
            if (success) {
                Log.i(
                    TAG,
                    "★ 冷启动到可拍: ${SystemClock.elapsedRealtime() - launchStartedAt}ms" +
                            "（M7-01 目标 ≤1500ms）, 相机=${cameraController.summary()}"
                )
            } else {
                Toast.makeText(this, "相机启动失败", Toast.LENGTH_SHORT).show()
            }
            // 不论成功失败都要跑延后初始化：模型加载与预览无关，失败时反而更需要它们来诊断
            scheduleDeferredInit()
        }
    }

    // ===== M7-01：启动即拍 =====

    /** 启动打点（`d` 级）：只记录"相对 onCreate 起点"的耗时，便于对比优化前后。 */
    private fun markLaunch(label: String) {
        Log.d(TAG, "启动打点: $label → ${SystemClock.elapsedRealtime() - launchStartedAt}ms")
    }

    /**
     * 安排延后初始化：**在下一轮消息循环**里执行，确保不会挤在 onCreate / 首帧渲染之间。
     *
     * 用 `post` 而不是直接调用，是因为这两件事都要等"界面能画出来了"再让路：
     * 用户看到的第一帧越快越好，模型晚一两百毫秒加载完对体验毫无影响。
     */
    private fun scheduleDeferredInit() {
        if (deferredInitStarted) {
            Log.v(TAG, "延后初始化已启动过，跳过重复调度")
            return
        }
        deferredInitStarted = true
        binding.root.post { runDeferredInit() }
    }

    /**
     * 延后初始化（M7-01）：把"与能不能拍无关"的重活挪出冷启动关键路径。
     *
     * ## 挪走的是什么
     * 三个 AI 模型（selfie_segmenter 15.6MB + scene_model 17.7MB + blaze_face 224KB）的加载、
     * 相机硬件能力探测、模型清单扫描、推理自检 —— 合计几百毫秒到一秒以上。
     *
     * ## 为什么安全（期间功能会短暂降级，但不会错）
     * - 三个检测器字段都是**可空类型**，为 null 时各自的调用点已写好降级分支
     *   （场景→规则兜底 / 主体→不显示推荐框 / 人脸→不显示拍人指导）
     * - 重活在**后台线程**完成，主线程只做一次赋值（字段带 `@Volatile`，分析线程可见）
     * - 任何一步失败都只记日志：延后初始化**不允许影响主流程**（一律 `catch Throwable`）
     */
    private fun runDeferredInit() {
        markLaunch("延后初始化开始（相机已就绪）")
        Thread(
            Runnable {
                val startedAt = SystemClock.elapsedRealtime()

                // ① 场景分类器：assets 下无 .tflite 时会自动降级为"不识别"模式（返回 UNKNOWN）
                val classifier = try {
                    SceneClassifier(this).also { it.initialize() }
                } catch (e: Throwable) {
                    Log.e(TAG, "场景分类器加载失败（延后初始化）", e)
                    null
                }

                // ② 主体检测器（M2）：失败时取景引导自动降级（不显示推荐框）
                val subject = try {
                    SubjectDetector(this)
                } catch (e: Throwable) {
                    Log.e(TAG, "主体检测器加载失败（延后初始化）", e)
                    null
                }

                // ③ 人脸检测器（M3-01）：失败时拍人指导（姿势/光线）自动降级
                val face = try {
                    FaceDetector(this)
                } catch (e: Throwable) {
                    Log.e(TAG, "人脸检测器加载失败（延后初始化）", e)
                    null
                }

                // ③b 人体姿态检测器（M8-03，BlazePose）：失败时身体姿态引导自动降级
                val pose = try {
                    PoseDetector(this)
                } catch (e: Throwable) {
                    Log.e(TAG, "人体姿态检测器加载失败（延后初始化）", e)
                    null
                }

                // ④ 硬件能力探测（M1-08）：长焦 / RAW / 手动曝光等因机型而异，运行时探测后按能力启用
                val caps = try {
                    DeviceCapability.detect(this)
                } catch (e: Throwable) {
                    Log.e(TAG, "硬件能力探测失败（延后初始化）", e)
                    null
                }

                // ⑤ 模型清单扫描（M1-02）+ ⑥ 推理自检（M1-03，仅可调试包）
                var infos: List<ModelAssets.ModelInfo> = emptyList()
                try {
                    infos = ModelAssets.scan(this)
                    if (isDebuggable()) {
                        ModelRunner.selfTest(this, infos.filter { it.loadable }.map { it.name })
                    }
                } catch (e: Throwable) {
                    Log.e(TAG, "模型清单扫描/自检失败（延后初始化）", e)
                }

                val modelsMs = SystemClock.elapsedRealtime() - startedAt
                runOnUiThread {
                    if (isFinishing || isDestroyed) {
                        // ★ 必须显式释放（2026-09-23 体检 🔴-3）：这三个对象在后台线程里
                        //   **已经真实构造完成**（native Interpreter + mmap 的模型，合计约 33MB）。
                        //   直接 return 会让它们失去唯一引用，而 onDestroy 早已执行完、
                        //   再也 close 不到它们 → native 内存与 mmap 只能等进程结束才回收。
                        //   触发场景很常见：慢机型上模型要加载几百毫秒~数秒，
                        //   用户在这个窗口内按返回，就会命中这里。三者 close() 均幂等，重复调用安全。
                        Log.w(TAG, "页面已结束，释放本次已加载的检测器（避免 native 资源泄漏）")
                        classifier?.close()
                        subject?.close()
                        face?.close()
                        pose?.close()
                        return@runOnUiThread
                    }
                    sceneClassifier = classifier
                    subjectDetector = subject
                    faceDetector = face
                    poseDetector = pose
                    deviceCapabilities = caps
                    modelInfos = infos
                    Log.i(
                        TAG,
                        "延后初始化完成（耗时=${modelsMs}ms，启动打点 ${
                            SystemClock.elapsedRealtime() - launchStartedAt
                        }ms）: 场景=${if (classifier != null) "就绪" else "失败"}, " +
                                "主体=${if (subject?.isAvailable == true) "就绪" else "失败"}, " +
                                "人脸=${if (face?.isAvailable == true) "就绪" else "失败"}, " +
                                "相机能力=${caps?.summary() ?: "未知"}"
                    )
                }
            },
            "deferred-init"
        ).apply { isDaemon = true }.start()
    }

    // ===== 场景分析 =====

    private inner class SceneAnalyzer : ImageAnalysis.Analyzer {

        /** 上次执行分析的时间戳，用于节流 */
        private var lastAnalysisAt = 0L

        /** 已实际执行分析的帧数（被节流丢弃的不计入），用于日志定位 */
        private var analyzedFrames = 0

        /** 分类器未就绪的提示是否已打过（避免每帧重复记，2026-09-24 R-4） */
        private var notReadyLogged = false

        /** 上次**真正跑**场景分类的时间戳（2026-10-06：场景走独立慢档） */
        private var lastSceneAtMs = 0L

        /** 最近一次场景结果（慢档期间复用，避免"没重跑就等于没有结果"） */
        private var lastSceneResult: SceneResult? = null

        /** 上次**真正跑**人体姿态检测的时间戳（2026-10-06：人体走独立慢档） */
        private var lastPoseAtMs = 0L

        /** 最近一次人体检测结果（慢档期间复用） */
        private var lastPersons: List<PoseDetector.Person> = emptyList()

        /**
         * 三个检测器共用的**方形预缩放位图**（复用，见 [DETECTOR_SQUARE_SIZE] 的注释）。
         *
         * 必须 **mutable**：复用靠"把新帧画进去"，而 `Bitmap.createScaledBitmap` 等
         * 便捷方法返回的位图通常是不可写的（`isMutable == false`）→ 每帧还得新建一张。
         * 所以这里显式 `Bitmap.createBitmap(w, h, ARGB_8888)`（默认可写）后反复重画。
         */
        private var squareBitmap: Bitmap? = null

        /** 画方图用的 Canvas / Paint（复用；每帧新建会白白产生对象与 GC 压力） */
        private var squareCanvas: Canvas? = null
        private var squarePaint: Paint? = null

        /** 整帧取数缓冲（复用；见 [FrameConverter.grayAndArgb]） */
        private var pixelScratch: IntArray? = null

        /** 看点框的上一次平滑结果（★ 仅在分析线程访问） */
        private var smoothedInterest: SubjectBox? = null

        /** 上次看点框平滑的时刻（算 dt 用）；0 = 尚未跟过 */
        private var interestSmoothAtMs = 0L

        override fun analyze(imageProxy: ImageProxy) {
            try {
                // ① 节流：间隔**自适应**（引导激活 → 快速档，让位置跟得上手；空闲 → 省电档）
                val now = SystemClock.elapsedRealtime()
                val interval = if (guideActive) {
                    ANALYSIS_INTERVAL_ACTIVE_MS
                } else {
                    ANALYSIS_INTERVAL_IDLE_MS
                }
                if (now - lastAnalysisAt < interval) {
                    // ★ 这里刻意**不打日志**（2026-09-24 真机检测 R-5 修复）：
                    //   约 30fps 下每秒会打 30 条，真机实测把 logcat 刷满、有用的 W/E 全被冲掉；
                    //   而且 Kotlin 字符串模板**无论如何都会求值**，白白产生拼接开销。
                    //   这本就是"什么都没做"的一帧，本身没有信息量。
                    return
                }
                lastAnalysisAt = now
                analyzedFrames++

                // ② ★★ 整帧**只转一次**位图（2026-10-06 提速，这是最大的一处浪费）。
                //   原来场景分类自己在内部又转了一次、analyzeSubjects 再转一次 ——
                //   同一帧转两遍，每遍含 RGBA 拷贝 + 720×1280 软件旋转，真机实测合计 40~60ms。
                //   现在转换与回收都归这里，两个消费者共用。
                val bitmap = FrameConverter.imageProxyToBitmap(imageProxy)
                if (bitmap == null) {
                    Log.w(TAG, "第 $analyzedFrames 帧：帧转 bitmap 失败，跳过本帧")
                    return
                }
                try {
                    // ③ 场景分类（**独立慢档** [SCENE_CLASSIFY_INTERVAL_MS]）
                    //    返回的关键第二项：本帧是否真的重跑了分类 —— 上层据此决定要不要喂防抖器。
                    val sceneRun = runSceneClassificationIfDue(bitmap, now)

                    // ④ 主体 + 人脸 + 人体 + 灰度 + 看点（每个分析帧都做，它们才影响"跟手度"）
                    val frameResult = analyzeSubjects(bitmap, sceneRun.result, now)

                    // ⑤ 收口到主线程：场景处理 + 取景引导 + 拍人指导
                    val freshScene = sceneRun.ran
                    runOnUiThread { onFrameAnalyzed(sceneRun.result, frameResult, freshScene) }
                } finally {
                    // 位图由本方法统一回收（消费方都不再各自回收 —— 否则会双重回收崩溃）
                    if (!bitmap.isRecycled) bitmap.recycle()
                }
            } catch (e: Throwable) {
                // ★ 必须是 Throwable，不能是 Exception（2026-09-23 体检 🔴-1）：
                //   这里是整条分析链的**最后一环**。上游（ModelRunner 推理 / SceneClassifier）
                //   若漏出 OOM、NoClassDefFoundError、UnsatisfiedLinkError 这类 Error，
                //   `catch (Exception)` 接不住 → 异常抛到 Executor 裸线程 → **进程被杀（闪退）**。
                //   这一环装上正确的保险丝，整条链才真正兜住。
                Log.e(TAG, "图像分析失败（第 $analyzedFrames 帧）", e)
            } finally {
                imageProxy.close()
            }
        }

        /** 一次场景分类的调用结果（见 [runSceneClassificationIfDue]） */
        private inner class SceneRun(val result: SceneResult?, val ran: Boolean)

        /**
         * **按慢档**跑场景分类（2026-10-06）。
         *
         * ## 为什么要独立节流
         * 场景模型是全链路最贵的一步（真机实测 85~137ms，含 GPU 推理 50~97ms），
         * 但它只服务"场景标签 + 场景参数下发"，而这些本来就过 [SceneStabilizer] 防抖。
         * 每帧重跑等于把引导的跟手度白送给一个每秒变不了几次的标签。
         *
         * ## `ran` 为什么必须返回给上层
         * [SceneStabilizer] 是**按次数**计数的（连续 3 次判定同一场景才切换）。
         * 若慢档期间把"复用的旧结果"再喂给防抖器一次，防抖窗口就会被凭空缩短 ——
         * 上层必须知道"这一次是新测量还是复用"，只在新测量时推进防抖。
         *
         * @return [SceneRun]：`result` 是本帧应当采用的场景结果（可能是复用的旧值），
         *   `ran = true` 表示本帧真的跑了一次分类
         */
        private fun runSceneClassificationIfDue(bitmap: Bitmap, nowMs: Long): SceneRun {
            val due = nowMs - lastSceneAtMs >= SCENE_CLASSIFY_INTERVAL_MS
            if (!due && lastSceneResult != null) {
                return SceneRun(lastSceneResult, ran = false)
            }
            lastSceneAtMs = nowMs

            val classifier = sceneClassifier
            val startedAt = SystemClock.elapsedRealtime()
            val result = classifier?.analyze(bitmap)
            val costMs = SystemClock.elapsedRealtime() - startedAt

            // 上报性能仪表（M1-05）：成功与失败都记录，便于发现异常帧
            perfMonitor?.recordAnalysis(costMs, classifier?.lastInferenceMs ?: -1L)

            if (result == null) {
                // ★ 区分"分类器未就绪"与"真的失败"（2026-09-24 真机检测 R-4 修复）：
                //   延后初始化完成之前 sceneClassifier 为 null，这是**设计内的预期状态**
                //   （三个模型要 3~4 秒才加载完）。原先一律打 w 级
                //   "图像转换失败或推理异常"，真机实测每次冷启动连报 6~8 条，会把排查带偏
                //   —— `耗时=0ms` 本身就是"根本没执行"的线索。
                if (classifier == null) {
                    if (!notReadyLogged) {
                        notReadyLogged = true
                        Log.d(TAG, "场景分类器尚未就绪（延后初始化进行中），场景分析暂走规则引擎兜底")
                    }
                } else {
                    Log.w(TAG, "第 $analyzedFrames 帧场景分析返回空结果（推理异常），耗时=${costMs}ms")
                }
            } else {
                lastSceneResult = result
                Log.v(
                    TAG,
                    "场景分类第 $analyzedFrames 帧: ${bitmap.width}x${bitmap.height} " +
                            "耗时=${costMs}ms（含推理 ${classifier?.lastInferenceMs ?: -1}ms）→ " +
                            "${result.sceneType.displayName}(${result.getConfidencePercent()}%)"
                )
            }
            // 失败时沿用上一次成功的结果（比"这一帧没有场景"更有用；真的从没有过则为 null）
            return SceneRun(result ?: lastSceneResult, ran = true)
        }

        /**
         * 看点框的时间平滑（★ 只在分析线程调用）。
         *
         * 见调用点的长注释：看点框是**拍景模式下的主体**，它一跳，白点/圆圈就跳、
         * 对准判定就被抖得反复翻转 —— 用户看到的是"识别不出来"。
         *
         * 三条规则：
         * 1. 原始框消失 → 立刻清状态（别让旧框"赖"在画面上，也别在下一次出现时从旧位置飘过来）
         * 2. 位置**跳变过大**（> [INTEREST_SNAP_DISTANCE]）→ 当作换了主体，**直接对齐**，
         *    否则白点会慢悠悠地飘过整个画面（那比"跳一下"更让人困惑）
         * 3. 其余情况 → 按实际经过毫秒缓动（帧率无关，见 [GuideSmoother]）
         */
        private fun smoothInterestBox(raw: SubjectBox?, nowMs: Long): SubjectBox? {
            if (raw == null) {
                smoothedInterest = null
                interestSmoothAtMs = 0L
                return null
            }
            val prev = smoothedInterest
            val dt = if (interestSmoothAtMs == 0L) 0f else (nowMs - interestSmoothAtMs).toFloat()
            interestSmoothAtMs = nowMs

            val jump = prev?.let {
                val dx = it.centerX - raw.centerX
                val dy = it.centerY - raw.centerY
                kotlin.math.sqrt(dx * dx + dy * dy)
            } ?: Float.MAX_VALUE
            val seed = if (prev != null && jump <= INTEREST_SNAP_DISTANCE) prev else null

            val smoothed = GuideSmoother.step(seed, raw, dt, INTEREST_SMOOTH_TAU_MS)
            smoothedInterest = smoothed
            return smoothed
        }

        /**
         * 把整帧缩成一张**方形**小图，供三个检测器共用（2026-10-06 提速）。
         *
         * 见 [DETECTOR_SQUARE_SIZE]：原来是三个检测器各自把 720×1280 缩一遍（三次大图降采样），
         * 现在只缩一次。因为模型输入本来就是方形的、`fillImageInput` 也会压成方形，
         * 所以"整帧 → 方图 → 模型"与"整帧 → 模型"**几何等价**（不是近似）。
         *
         * 复用同一张可写位图（每帧只做一次绘制），避免每帧新建。
         */
        private fun detectorSquare(src: Bitmap): Bitmap? {
            return try {
                val size = DETECTOR_SQUARE_SIZE
                var target = squareBitmap
                if (target == null || target.isRecycled || target.width != size || target.height != size) {
                    target?.recycle()
                    target = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                    squareBitmap = target
                    squareCanvas = Canvas(target)
                    squarePaint = Paint(Paint.FILTER_BITMAP_FLAG)
                    Log.d(TAG, "检测器共用方图已建立：${size}x${size}")
                }
                val canvas = squareCanvas ?: return null
                val paint = squarePaint ?: return null
                // 把整帧绘制进方图（带滤波）—— 这一步就是"压成方形"，与模型预处理口径一致
                canvas.drawBitmap(
                    src, null,
                    Rect(0, 0, size, size),
                    paint
                )
                target
            } catch (e: Throwable) {
                // 拿不到方图不算致命：调用方会回落到直接用整帧（代价只是慢一点）
                Log.w(TAG, "构建检测器方图失败，本帧回落到整帧输入：${e.message}")
                null
            }
        }

        /**
         * 主体 + 人脸 + 灰度检测（★ **在分析线程调用**，M3 集成）。
         *
         * 整帧位图由调用方（[SceneAnalyzer.analyze]）转好并回收，本方法**不回收**。
         * 依次做主体检测、人脸检测、人体检测（慢档）、看点检测；
         * 灰度与 ARGB 由**一趟取数**同时产出（[FrameConverter.grayAndArgb]）。
         * 任一步失败都只是该项降级，不影响其余链路。
         *
         * @param bitmap 已转正的整帧位图（调用方持有并回收）
         * @param sceneResult 本帧的场景结果（用于判断要不要跑规则引擎兜底；可为 null）
         * @param nowMs 本帧的单调时间戳（给人体检测的慢档计时用）
         */
        private fun analyzeSubjects(
            bitmap: Bitmap,
            sceneResult: SceneResult?,
            nowMs: Long
        ): FrameAnalysisResult {
            val startedAt = SystemClock.elapsedRealtime()
            return try {
                // ★ 三个检测器共用一张方形预缩放图（2026-10-06 提速）。
                //   原来是各自把 720×1280 缩一遍（三次大图降采样）；几何等价，见 [DETECTOR_SQUARE_SIZE]。
                //   拿不到方图（极端情况下 OOM）就回落到整帧 —— 只是慢一点，结果一样。
                val square = detectorSquare(bitmap) ?: bitmap

                // 主体检测（M2）：模型不可用或掩码无主体时返回 null
                val t0 = SystemClock.elapsedRealtime()
                val subjectBox = subjectDetector?.detect(square)
                val subjectMs = SystemClock.elapsedRealtime() - t0

                // 人脸检测（M3-01）：模型不可用或无人脸时返回空列表
                val t1 = SystemClock.elapsedRealtime()
                val faces = faceDetector?.detect(square) ?: emptyList()
                val faceMs = SystemClock.elapsedRealtime() - t1

                // 人体姿态检测（M8-03）：走**独立慢档**（[POSE_DETECT_INTERVAL_MS]）。
                // ★ 为什么可以慢：它只服务"画面里有没有人"（那边还有 700ms 确认 + 2.5s 保持）
                //   和姿势贴士（本来就 12 秒才换一次）。而它每帧 ~50ms，是仅次于场景分类的开销。
                val t2 = SystemClock.elapsedRealtime()
                val poseDue = nowMs - lastPoseAtMs >= POSE_DETECT_INTERVAL_MS
                val persons = if (poseDue) {
                    lastPoseAtMs = nowMs
                    poseDetector?.detect(square)?.also { lastPersons = it } ?: emptyList()
                } else {
                    lastPersons
                }
                val poseMs = SystemClock.elapsedRealtime() - t2

                // ★ 灰度 +（按需）ARGB —— **一趟取数**（2026-10-06 提速）。
                //   原来 bitmapToGray 与 bitmapToArgb 各做一次全图 getPixels（各 3.7MB）。
                val t3 = SystemClock.elapsedRealtime()
                val ruleNeeded = sceneResult == null || sceneResult.sceneType == SceneType.UNKNOWN
                val ga = FrameConverter.grayAndArgb(bitmap, wantArgb = ruleNeeded, scratch = pixelScratch)
                pixelScratch = ga.scratch
                val gray = ga.gray
                val grayMs = SystemClock.elapsedRealtime() - t3

                // ★ 风景「看点」检测（2026-10-04）：用**边缘能量**找"最值得拍的那一块"。
                //
                // ★★ 2026-10-05 真机修正：**去掉**了原来 `subjectBox == null` 的前置条件。
                //   原写法"只在无人像主体时才算看点"看起来能避免两套主体打架，实际是错的：
                //   拍景档（SCENERY）的语义就是**忽略人脸/人体**，
                //   可一旦自拍模型**误判**出一个框（真机实测：对着一个白杯子也判"有主体"），
                //   看点检测就**整个不执行** → 拍景档等于失效（日志：`主体=有，风景看点=(无)`）。
                //   而"该用哪一路主体"本来就该由**主线程**按拍摄模式决定
                //   （见 updateGuideFrame 的 ShootingMode.resolve），
                //   分析线程只负责**把两个都算出来**，不该替主线程做取舍。
            val t4 = SystemClock.elapsedRealtime()
            val interest: InterestFinder.Interest? =
                InterestFinder.find(gray, bitmap.width, bitmap.height)
            // ★★ 看点框的**时间平滑**（2026-10-06，老表"拍景时还是无法自动识别好画面"）
            //   [InterestFinder] 每帧独立算一次峰值连通区域，**没有任何跨帧记忆** ——
            //   画面里细节分布稍有变化，峰值区域就会从这一块跳到那一块。
            //   而它在拍景模式下就是"主体"：框一跳，白点/圆圈就跟着跳、
            //   对准判定还会被抖得反复翻转 → 用户看到的就是"识别不出来 / 乱指挥"。
            //   → 按时间缓动（同 [GuideSmoother] 的口径，帧率无关），
            //     只在"框一下子挪了很远"时才当作换了主体、直接对齐（否则会飘过整个画面）。
            val rawInterestBox = interest?.box
            val interestBox: SubjectBox? = smoothInterestBox(rawInterestBox, nowMs)
            val interestMs = SystemClock.elapsedRealtime() - t4

                // ★ 诊断（2026-10-05）：看点强度统计。**判不出看点时也要有数** ——
                //   否则无法回答"这块风景是真没看点，还是门槛把它误拦了"。
                //   只在"没找到看点"时补算一次（找得到时直接复用 interest 里的值），
                //   避免每帧多跑一遍网格能量。
                val interestStats = interest?.let {
                    InterestFinder.Stats(it.peakEnergy, it.meanEnergy, it.confidence)
                } ?: InterestFinder.energyStats(gray, bitmap.width, bitmap.height)

                // ★ 选优用的清晰度（2026-10-03）：只有"稳定选优"开着、且检测到主体时才算。
                //   灰度图现在已无条件算出（见上），直接复用，不必再转换一次。
                val sharpness = if (stableShotEnabled && subjectBox != null) {
                    AestheticScorer.sharpnessVariance(gray, bitmap.width, bitmap.height)
                } else 0f

                // 场景规则识别（M4-01）：提取 ARGB 特征 → 规则判定。
                // 它**只在模型没结果 / 判为 UNKNOWN 时才被采用**（见 onFrameAnalyzed），
                // → 2026-10-06 起改为**按需计算**：模型正常工作时连 ARGB 都不取
                //   （省一次 3.7MB 数组分配 + 一趟特征遍历，约 20ms）。
                val ruleScene = ga.argb?.let { argb ->
                    SceneRuleEngine.classify(SceneRuleEngine.extractFeatures(argb, faces.isNotEmpty()))
                }

                Log.v(
                    TAG,
                    "分析第 $analyzedFrames 帧 总耗时=${SystemClock.elapsedRealtime() - startedAt}ms " +
                            "| 主体=${subjectMs}ms 人脸=${faceMs}ms " +
                            "人体=${poseMs}ms${if (poseDue) "" else "(复用)"} " +
                            "灰度=${grayMs}ms 看点=${interestMs}ms " +
                            "| 人脸数=${faces.size}，主体=${if (subjectBox != null) "有" else "无"}，" +
                            "风景看点=${box2(interestBox)}" +
                        (if (rawInterestBox != null && rawInterestBox != interestBox) {
                            "(原始 ${box2(rawInterestBox)})"
                        } else "") +
                            (interestStats?.let {
                                "[峰值=${String.format(Locale.US, "%.0f", it.peakEnergy)}" +
                                        " 均值=${String.format(Locale.US, "%.0f", it.meanEnergy)}" +
                                        " 比值=${String.format(Locale.US, "%.2f", it.confidence)}" +
                                        " 门槛=${InterestFinder.MIN_PEAK_ENERGY.toInt()}" +
                                        "/${String.format(Locale.US, "%.1f", InterestFinder.MIN_CONFIDENCE)}]"
                            } ?: "") + "，" +
                            "规则场景=${ruleScene?.sceneType?.displayName ?: "(未计算)"}"
                )
                FrameAnalysisResult(
                    subjectBox, faces, gray, bitmap.width, bitmap.height, ruleScene, persons, sharpness,
                    interestBox
                )
            } catch (e: Throwable) {
                // ★ Throwable：整帧里任何一步漏出 Error 都不能把分析线程打死（否则那一帧之后
                //   相机流就再无分析结果，表现为"引导整个不动了"）。降级为空结果，下一帧照常。
                Log.e(TAG, "主体/人脸/看点分析失败，本帧降级为空结果", e)
                FrameAnalysisResult(null, emptyList(), null, bitmap.width, bitmap.height, null, emptyList())
            }
        }
    }


    /**
     * 处理场景分析结果（★ **只在主线程调用**，M1-07 第 3 步收口）。
     *
     * 分析线程只负责"推理"，推理出 [SceneResult] 后，把「更新 UI / 构图提示 / 下发参数」
     * 这些需要读 `camera`、`parameterManager` 等字段的动作，全部收口到主线程。
     * 于是 `camera` / `parameterManager` / `lastSceneType` / `lastAppliedScene`
     * 都只在主线程读写，不再有"分析线程读、主线程写"的数据竞争（体检问题 6）。
     */
    private fun onSceneAnalyzed(result: SceneResult) {
        // ★ 先过场景防抖（2026-09-24 真机检测 R-1 修复）：
        //   规则引擎在判据边界会振荡（真机实测 4 秒内切换 8 次），而每一次切换都会重新下发
        //   白平衡/对焦/饱和度/曝光 → 取景画面的颜色、焦点、亮度不停跳。
        //   下面统一使用防抖后的 `stable`，让标签、构图提示、参数下发**三者保持一致**
        //   （否则会出现"标签显示美食、参数却按风景下发"的错位）。
        sceneStabilizerState = SceneStabilizer.step(sceneStabilizerState, result.sceneType, result.confidence)
        val stable = sceneStabilizerState.stable ?: result.sceneType
        val debouncing = stable != result.sceneType
        // 标签显示"**稳定**场景 + 它被确认那一刻的置信度"：
        // 若直接用本帧置信度，抖动期间会出现"标签写着美食、置信度却是风景那一帧的"错位
        val stableResult = SceneResult(stable, sceneStabilizerState.stableConfidence)

        // ① 更新场景标签（节流后的每一帧都刷）
        Log.v(
            TAG,
            "刷新场景标签: ${stableResult.getDisplayText()}" +
                    if (debouncing) "（本帧候选=${result.sceneType.displayName}，防抖计数中，暂不切换）" else ""
        )
        binding.chipScene.text = stableResult.getDisplayText()

        // ② 场景切换时才更新构图提示文字（不改变构图线）
        if (stable != lastSceneType) {
            lastSceneType = stable
            val recommendation = compositionRecommender.recommend(stable)
            Log.d(TAG, "构图提示更新: 场景=${stable.displayName} 风格=${recommendation.styleName} " +
                    "引导=\"${recommendation.guideText}\"")
            // ★ 只**记下**文案，不直接下发 —— 由 onFrameAnalyzed 按"画面里有没有人"统一下发
            //   （2026-09-25：有人时景物提示让位给人物指导，避免两套文案叠在一起）
            sceneGuideText = recommendation.guideText
            sceneGuideTip = recommendation.tip
        }

        // ③ 只在场景**被确认**变化时才下发参数
        //    此前每帧都调 applySceneParams()，会导致曝光补偿每帧被改写成不同预设值（已修）；
        //    后改成"变化才下发"，但挡不住场景自身的振荡 —— 故再叠加防抖（R-1）。
        if (stable != lastAppliedScene) {
            Log.i(
                TAG,
                "场景变化: ${lastAppliedScene?.displayName ?: "(初始)"} → ${stable.displayName}，" +
                        "置信度=${result.getConfidencePercent()}%" +
                        if (debouncing) "（同帧候选=${result.sceneType.displayName}，已连续 3 帧确认）" else ""
            )
            lastAppliedScene = stable
            parameterManager.applySceneParams(cameraController.camera, stable)
        }
    }

    // ===== M2 集成：取景引导管线 =====

    /**
     * 帧分析结果的统一收口（★ **只在主线程调用**，M2 集成）。
     *
     * 分析线程推理出「场景结果」与「主体框」后，这里统一编排两条链路：
     * ① 场景处理（标签/构图提示/下发参数，沿用 [onSceneAnalyzed]）
     * ② 取景引导管线（追踪 → 推荐框 → 对齐 → 绘制，见 [updateGuideFrame]）
     *
     * @param freshScene 本帧是否**真的重跑了**场景分类（2026-10-06）。
     *   ★ 为什么必须由调用方告知：场景分类走的是独立慢档（[SCENE_CLASSIFY_INTERVAL_MS]），
     *   慢档期间 `sceneResult` 是**上一次的复用值**。而 [onSceneAnalyzed] 内部会推进
     *   [SceneStabilizer]（按**次数**防抖，连续 3 次同一场景才切换）——
     *   若把复用值也喂进去，等于让同一个测量被数了 6 次，防抖窗口凭空缩短。
     *   → 只有新测量才推进防抖与参数下发。
     */
    private fun onFrameAnalyzed(
        sceneResult: SceneResult?,
        frame: FrameAnalysisResult,
        freshScene: Boolean
    ) {
        // ★ 销毁守卫（2026-09-23 体检 🟠-7）：分析线程投递的 runnable 可能在页面销毁**之后**
        //   才被主线程执行 —— onDestroy 里的 unbind() 只阻止"新帧投递"，拦不住已进队列的这一个。
        //   缺了它，下面的管线会在 CompositionOverlay 已 detach 之后重启一个 INFINITE 动画，
        //   而唯一的取消点（onDetachedFromWindow）早已执行过 → 动画永不停止 + 强引用持有 Activity。
        if (isFinishing || isDestroyed) return

        // ★ 录像模式：取景引导整条链路不参与（2026-10-03 真机实测发现的问题）。
        //   现象：切到录像模式后，卡片先被 updateModeUi 写成"点圆点开始录制"，
        //   紧接着**下一帧**本方法就把卡片又改回了场景构图建议（"地平线放在下方…"），
        //   用户看到的是"录像提示被风景建议顶掉了"。
        //   根因：合并底部提示后，场景建议改由本方法的链路下发，而它没考虑"录像模式"。
        //   → 录像时 AI 构图/姿势/光线建议**本来就无意义**（用户在录视频，不是拍照），
        //     故整条链路直接跳过，让 updateModeUi 独占提示位。
        //   ★ 顺带收益：录像时也省掉了每帧的引导计算开销。
        if (isVideoMode) {
            // ★ 录像时引导整条链路都不参与 → 60fps 显示层也必须停（2026-10-06）
            stopGuideTick("录像模式")
            return
        }

        // ★ M4-01：模型降级兜底。SceneClassifier 依赖的 scene_model.tflite 尚未下载，
        //   恒返回 UNKNOWN（或推理失败返回 null），此时改用规则引擎的结果，
        //   让人像/夜景/美食/风景能真正被识别出来，而不是一律 UNKNOWN。
        // ★ 2026-10-06：只在**新测量**那一帧才走这里（慢档复用值不重跑，见 freshScene 注释）——
        //   否则场景标签、构图提示、参数下发都会以 6 倍频率重复执行。
        val effective = when {
            sceneResult == null -> frame.ruleScene
            sceneResult.sceneType == SceneType.UNKNOWN -> frame.ruleScene
            else -> sceneResult
        }
        if (freshScene && effective != null) {
            onSceneAnalyzed(effective)
        }
        // ★ 两个主体一起传：有人像主体走拍人模式，只有风景看点走风景模式（见 updateGuideFrame）
        updateGuideFrame(frame.subjectBox, frame.interestBox)
        updateFaceGeometry(frame)

        // ★ 景物提示 vs 人物提示**互斥** + **滞回**（2026-09-25 用户反馈"两者重合看不清"）：
        //   画面里有人（人脸或人体）时，景物构图提示让位给人物指导；没人时恢复。
        //   ★ 滞回（2026-09-30 二修）：真机日志发现人脸/人体检测会**偶发单帧误检**
        //     （约每 3 秒蹦一次），而单帧命中就会把景物提示切走、2.5 秒后再切回来，
        //     表现为提示文字反复闪（08.8 显示→13.4 空→16.1 显示→16.5 空）。
        //     修法：**持续 [PERSON_CONFIRM_MS] 毫秒**都检测到人才算「有人」——
        //     偶发单帧误检永远攒不够时长；真人入镜则每帧都命中，很快生效。
        //   ★★ 2026-10-06：判据由"连续 2 帧"改为"连续 700ms"。
        //     分析提速后帧间隔从 500ms 变 ~150ms，按帧计数会让防抖窗口缩水 3 倍
        //     （详见 [PERSON_CONFIRM_MS] 的注释）。
        //   setGuideInfo 内部对相同值直接 return，故每帧调用无额外开销。
        val hasPerson = frame.faces.isNotEmpty() || frame.persons.isNotEmpty()
        val nowMs = SystemClock.elapsedRealtime()
        if (hasPerson) {
            if (personStreakSinceMs == 0L) personStreakSinceMs = nowMs
            lastPersonSeenAtMs = nowMs
        } else {
            personStreakSinceMs = 0L
        }
        val personMode = nowMs - personStreakSinceMs >= PERSON_CONFIRM_MS ||
                nowMs - lastPersonSeenAtMs < PERSON_HOLD_MS
        // ★ 场景构图建议（2026-10-03 改版）：原来喂给 compositionOverlay 由它画在底部，
        //   但底部已改由「两行卡片」统一承载（见 showGuideCard）—— 两套都画会重叠。
        //   → 这里改为喂给卡片：guideText 进动作行、tip 进说明行（结构天然同构）。
        //   ★ 人像模式（personMode）时让位：有真人时以姿势/光线建议为主，
        //     场景构图建议会与之抢位置（沿用原有策略，只是换了个显示通道）。
        val sceneAction = if (personMode) null else sceneGuideText
        val sceneDetail = if (personMode) null else sceneGuideTip
        pendingSceneGuide = if (sceneAction != null) {
            GuidanceCard.Card(
                action = sceneAction,
                detail = sceneDetail,
                icon = GuidanceCard.Icon.INFO
            )
        } else null

        updateGuidanceMessage(frame.faces, frame.gray, frame.grayWidth, frame.grayHeight, frame.persons)

        // ★ 稳定选优（2026-10-03）：若正在收帧，把本帧登记为候选。
        //   放在引导管线**之后** —— 候选打分要用追踪平滑后的框（更稳），
        //   而那个框正是在 updateGuideFrame 里算出来的。
        trackState.box?.let { collectShotCandidate(frame, it) }

        // ★ M5-05：自动拍摄判定必须放在**最后** —— 它的倒计时提示要盖住上面的构图/光线建议，
        //   顺序反了会被每帧覆盖，表现为提示疯狂闪烁。
        updateAutoCapture(AlignmentStateMachine.isLocked(alignState))
    }

    /**
     * 记下最近一次检测到的**眼位**（M6-05 大眼用）。
     *
     * 只在**检出人脸**时更新，并记录取得时刻 —— 按下快门那一帧不一定检出人脸，
     * 用"刚消失前"的位置比整段跳过体验更好；但超过 [FACE_GEOMETRY_MAX_AGE_MS] 即视为无效，
     * 否则人已经走开、变形还落回原来的位置。
     *
     * ★ 存的是**归一化**坐标（0~1），与分辨率无关 —— 分析帧与成片尺寸差几十倍，
     * 存像素值就必须做换算，而换算一旦出错就是"变形落在错误位置"。
     * 关键点顺序见 [FaceDetector]：0=右眼、1=左眼（变形对左右对称，先后不影响结果）。
     */
    private fun updateFaceGeometry(frame: FrameAnalysisResult) {
        val face = frame.faces.firstOrNull() ?: return
        if (face.keypoints.size < 2) {
            Log.d(TAG, "面部几何未更新: 关键点不足（${face.keypoints.size} < 2）")
            return
        }
        val a = face.keypoints[0]
        val b = face.keypoints[1]
        lastFaceGeometry = FaceGeometry(
            leftEyeX = a.x,
            leftEyeY = a.y,
            rightEyeX = b.x,
            rightEyeY = b.y,
            frameWidth = frame.grayWidth,
            frameHeight = frame.grayHeight
        )
        lastFaceGeometryAtMs = SystemClock.elapsedRealtime()
        Log.v(TAG, "面部几何已更新: 眼位=(${a.x},${a.y})/(${b.x},${b.y}), 帧=${frame.grayWidth}x${frame.grayHeight}")
    }

    /**
     * 一次帧分析的结果（分析线程产出，主线程消费）。
     *
     * 主体/人脸/灰度三项合并为**一次** bitmap 转换的产物，避免重复解码。
     * 全部是普通数据（不持 bitmap 引用），可安全跨线程传递。
     */
    private data class FrameAnalysisResult(
        /** 归一化主体框（0~1），无主体时为 null */
        val subjectBox: SubjectBox?,
        /** 检测到的人脸列表（已 NMS 去重、按分数降序），无人脸时为空 */
        val faces: List<FaceDetector.Face>,
        /** 全图灰度（供光线诊断），无人脸时为 null（省一次转换） */
        val gray: IntArray?,
        /** 分析帧宽（= 灰度图宽；即使无人脸也会填，供 M6-05 判定画幅一致性） */
        val grayWidth: Int,
        /** 分析帧高（同上） */
        val grayHeight: Int,
        /** 规则引擎识别出的场景（M4-01），模型降级时的兜底 */
        val ruleScene: SceneResult?,
        /** 检测到的人体列表（M8-03，已 NMS 去重），无人时为空 */
        val persons: List<PoseDetector.Person>,
        /**
         * 本帧清晰度（拉普拉斯方差，2026-10-03 稳定选优用）。
         *
         * 仅在「稳定选优」开启且检出主体时计算，其余情况为 0（表示"没有参考价值"）。
         * 转灰度是逐像素的活，所以刻意只在需要时做（关着开关时零开销）。
         */
        val sharpness: Float = 0f,
        /**
         * 风景「看点」框（2026-10-04，归一化），无人像主体时的替代主体。
         *
         * ★ 存在的理由：主体检测用的是 selfie 分割模型（**只认人**），画面里没有人时必然 null，
         *   导致整套取景引导不启动。老表的原话是"需要我手点一下画面中的某一个地方，他才提示"。
         *   本字段由 [InterestFinder] 在"无人脸/无人像主体"时算出，让拍风景也有主体可用。
         *   有人时恒为 null（**有主要人物就拍人**，两套主体不并存）。
         */
        val interestBox: SubjectBox? = null
    )

    /**
     * 取景引导管线（★ **只在主线程调用**，M2 集成）。
     *
     * ## 两种模式（2026-10-04，老表明确要求"没人的时候拍风景，有主要人物的时侯拍人"）
     * - **拍人模式**（有人像主体 / 人脸 / 人体，或用户手点选了主体）：
     *   「白点套圆圈 + 对准后自动拉近」—— 用户对准，相机帮忙推近（[updateTargetAlign]）。
     * - **拍风景模式**（画面里没有人但找到了看点）：
     *   「[InterestFinder] 找看点 → 相机自己拉近」—— **不需要用户对准**（[updateSmartFramer]）。
     *
     * ★★ 为什么必须补上风景模式（老表反馈的根因）：
     *   主体检测用的是 selfie 分割模型，**只认人**。画面里没有人时必然返回 null
     *   → 整套引导压根不启动。老表原话："我对准一个大的画面时，他没有任何反应，
     *   **需要我手点一下画面中的某一个地方，他才提示**"
     *   —— 那句"手点一下"就是走的手动圈选（[manualSubject]），不是自动能力。
     *
     * ★ 两种模式**各自只有一个"变焦的主人"**（项目铁律：输出通道只能有一个主人）：
     *   拍人模式归 [updateTargetAlign]，风景模式归 [updateSmartFramer]；
     *   且风景模式**跳过** [updateFocalTier]（M4-04 三档焦段），否则三方抢镜头。
     */
    private fun updateGuideFrame(subjectBox: SubjectBox?, interestBox: SubjectBox?) {
        // ★ 变焦范围在本层（测量层）读一次并缓存 —— 60fps 显示层每帧读是浪费（见字段注释）
        CameraZoomController.zoomBounds(cameraController.camera)?.let {
            cachedZoomCurrent = it.current
            cachedZoomMax = it.max
        }

        // ★ 手动指定主体优先（2026-09-30，对齐 Mola「手动选主体」）：
        //   用户点过目标时，用手动框覆盖自动检测；超时后自动回落，避免长期锁死在错误位置。
        val nowMs = SystemClock.elapsedRealtime()
        val manual = manualSubject?.takeIf { nowMs < manualSubjectUntilMs }

        // ★★ 主体框可信度守卫（2026-10-05 真机补上 —— 原来只守了一半）
        //   同一道 [FocalRecommender.isTrustworthySubject] 早在 [updateFocalTier] 里用了，
        //   但**引导/对准这条链路一直没用**。真机日志抓到了后果：
        //     引导目标更新: 当前=SubjectBox(top=0.96, bottom=0.97)   ← 占画面 1%、贴在底边的条带
        //     顶部对准提示: 请对准彩色圆环
        //   于是屏幕上一会儿冒出「请对准彩色圆环」催用户去对准一块**地面/桌面纹理**，
        //   下一帧那个框又没了、提示跟着消失 —— 而且它还会让"拍人模式/拍风景模式"来回跳
        //   （有框=拍人、无框=拍风景），两套引导在用户眼里就是"一直在乱指挥"。
        //   ★ 判据：守卫要挡在**所有消费者**前面，而不是"用在一个地方就算加过了"。
        val personBox = subjectBox?.takeIf { FocalRecommender.isTrustworthySubject(it) }

        // ★ 拍摄模式决定"这一帧到底按拍人还是拍景走"（2026-10-05，规则见 [ShootingMode]）：
        //   只有一个"用户选的档"，**不许跨档退化** ——
        //   拍人档没人时不许悄悄变拍景（用户会以为开关坏了），
        //   拍景档必须忽略人（"拍景则相反"，否则镜头里路过一个人就把主体抢走了）。
        //   （2026-10-06 去掉「自动」档后，这里不再有"相机自己挑"这一支。）
        val resolved = ShootingMode.resolve(
            mode = shootingMode,
            hasTrustedPerson = personBox != null,
            hasInterest = interestBox != null
        )
        //   ★ 但**用户手点选的主体优先**：他既然明确指了主体，就走「对准圆圈」那条路，
        //     与之前的行为保持一致（`manual == null` 这个条件不能省）。
        val sceneMode = resolved == ShootingMode.SCENERY && manual == null

        // ★ 自动主体的选择**只看结论，不做兜底猜测**：
        //   判不出来时（拍人档没人 / 拍景档没看点）**不给自动主体**，
        //   只认用户手点 —— 这比"随便挑一个先动着"可靠（铁律：什么都不做优于给个错的）。
        val autoBox: SubjectBox? = when (resolved) {
            ShootingMode.PORTRAIT -> personBox
            ShootingMode.SCENERY -> interestBox
            // resolved 只可能是上面两种或 null（判不出来）
            null -> null
        }
        val effective = manual ?: autoBox

        // ① 追踪（★ 传时间戳：跟丢超时按**时长**判定，见 [SubjectTracker.LOST_TIMEOUT_MS]）
        trackState = SubjectTracker.update(trackState, effective, nowMs)
        val tracked = trackState.box

        // ★ 分析档位由"眼前有没有引导"决定（2026-10-06）：
        //   有主体/看点 → 用户正看着引导，分析跑快档让位置跟得上手；
        //   什么都没有 → 没人需要快速反应，回落到省电档。
        //   ★ 与"显示层心跳"是两件事：风景自动取景时**不画圆圈**（心跳停），
        //     但相机仍在等"何时能自动拉近"，那个判断同样需要跟手（分析不停快）。
        guideActive = tracked != null

        if (tracked == null) {
            // 彻底丢失：隐藏推荐框并复位对齐状态
            if (guideFrame != null || alignState != AlignmentStateMachine.State.NOT_ALIGNED) {
                Log.d(TAG, "主体彻底丢失，隐藏推荐框")
                guideFrame = null
                alignState = AlignmentStateMachine.State.NOT_ALIGNED
                binding.compositionOverlay.setGuideTarget(null, null, false)
            }
            // ★★ 同时停掉 60fps 显示层（2026-10-06）：没有主体就没有可画的白点/圆圈，
            //   继续每帧 invalidate 只是白耗电。停掉之后分析也会自动回落到省电档
            //   （[guideActive] 置 false）。
            stopGuideTick("主体彻底丢失")
            // ★ 主体丢失时收起顶部对准提示（没目标可对准，催用户对准反而困惑）
            //   并复位对准状态，等主体回来重新开始
            if (targetAlignState != TargetAlignAdvisor.State.SEARCHING) {
                Log.d(TAG, "主体丢失，对准状态重置")
                targetAlignState = TargetAlignAdvisor.State.SEARCHING
            }
            // ★ 例外（2026-10-05）：**拍人档**下没找到人时，别让顶部一片空白 ——
            //   用户主动按了"拍人"，却看不到任何反馈会以为开关坏了。
            //   给他一条"下一步怎么做"，而不是"什么都不显示"。
            updateTopAlignHint(
                if (shootingMode == ShootingMode.PORTRAIT) {
                    getString(R.string.shooting_mode_no_person)
                } else {
                    null
                }
            )
            return
        }

        // ② 推荐框：候选锚点选最佳 + 时间平滑（滞回防抖在 smoothFrame 内部）
        val anchors = FrameRecommender.candidateAnchors()
        val bestAnchor = FrameRecommender.bestAnchor(tracked, anchors)
        val recommended = FrameRecommender.recommendFrame(tracked, bestAnchor.point)
        val smoothed = FrameRecommender.smoothFrame(guideFrame, recommended)
        guideFrame = smoothed

        // ===== 风景模式（2026-10-05 按老表选定的方案）=====
        //
        // 老表的选择："看点偏了就叫我对准" —— 也就是 Doka 的做法。分工：
        //   · **看点离画面中心够近、够小** → 居中放大能用上 → 相机**自己拉近**（用户不用动手）
        //   · **看点偏在边上（或太大）** → 任何居中可见窗都装不下它 → 拉近没有意义，
        //     于是**退回统一的「请对准圆圈」流程**，请用户把它转进圆圈
        //
        // ★ 两条路**同一帧只会走一条**（`canFrame` 就是那个分岔判据），
        //   保证"变焦只有一个主人"这条铁律不被破坏。
        val autoFramable = sceneMode && SmartFramer.canFrame(tracked)
        if (sceneMode && !autoFramable) {
            // 看点偏了：把上一轮自动取景留下的压暗框收掉，然后**落到下面的通用对准流程**。
            // ★ 不清圆圈相关的状态 —— 这里正要开始用它们。
            resetSmartFramerWindow("看点偏出中心，改为请用户对准")
        }
        if (autoFramable) {
            // ① 撤掉"对准圆圈"这一套 —— 看点已经在中间了，相机自己就能拉近，
            //    这时再催用户对准只是打扰。
            binding.compositionOverlay.setGuideTarget(null, null, false)

            // ② 复位两套对准状态，避免下次需要对准时带着旧的"已对准"残留
            if (alignState != AlignmentStateMachine.State.NOT_ALIGNED) {
                alignState = AlignmentStateMachine.State.NOT_ALIGNED
            }
            if (targetAlignState != TargetAlignAdvisor.State.SEARCHING) {
                targetAlignState = TargetAlignAdvisor.State.SEARCHING
            }

            // ③ 顶部提示：不需要用户做任何事，把上一帧的提示收掉
            updateTopAlignHint(null)

            // ③b ★ 本模式下**没有**白点/圆圈可画 → 停掉 60fps 显示层
            //    （相机自己拉近的提示框由 CompositionOverlay 单独绘制，不走这条心跳）
            //    ★ 但**不降分析档**（idleAnalysis=false）：相机正等着"主体什么时候
            //      变得可以被居中放大"，那一刻越早发现越好。
            stopGuideTick("风景自动取景中（无圆圈引导）", idleAnalysis = false)

            // ④ ★ 唯一的变焦主人 = 智能自动取景。
            //    刻意**不调** updateFocalTier（M4-04 三档焦段）—— 两套都在写 zoom 就会抢镜头。
            updateSmartFramer(tracked)
            return
        }

        // ★ 走到这里 = 需要用户对准（拍人模式，或风景模式但看点偏出了中心）。
        //   先撤掉"自动取景"的压暗提示框，避免两种提示同时出现在画面上。
        resetSmartFramerWindow("转入「请对准圆圈」流程")

        // ③ 智能焦段推荐（M4-04）：主体占比 → 焦段档位（滞回 + 冷却防抖）
        updateFocalTier(tracked)

        // ④ ★ 交给 60fps 显示层（2026-10-06，见 [stepGuideDisplay]）。
        //    本方法（测量层，~5 帧/秒）只负责"算出目标框"；
        //    白点怎么平滑地飘过去、以及"算不算对准"，都由显示层在**每个显示帧**推进 ——
        //    老表那句"一卡一卡的，没有 Doka 丝滑"就是被这一层治好的。
        //
        // ★★ 为什么要在这里 return、而不是就地调用 updateTargetAlign：
        //   判定"是否对准"必须用**画出来的那个位置**（缓动后的白点），
        //   否则又会出现"看着在圈外，系统却说对准了"（项目铁律：容差必须与看得见的反馈一致）。
        //   所以判定与绘制一起搬到显示层，两者永远用同一个框。
        latestMeasuredBox = tracked
        guideCircleBox = smoothed
        startGuideTick()

        // ⑤ 稳定选优（2026-10-03）留在**测量层**推进 —— 它是"连续收几帧挑最清晰的"，
        //   若放到 60fps 显示层，3 帧只要 50ms 就收满，等于当场失效（帧数语义被帧率吞掉）。
        updateStableShot(TargetAlignAdvisor.isAligned(targetAlignState), nowMs)
    }

    // ===== 取景引导的 60fps 平滑渲染（2026-10-06）=====

    /**
     * 缓动后的**显示用**主体框（白点）—— ★ 主线程独占。
     *
     * 判定"是否对准"与"画面画的什么"都读它，保证两者永远是同一个位置（见 [GuideSmoother] 的注释）。
     */
    private var displayBox: SubjectBox? = null

    /** 本帧测到的最新主体框（缓动的**目标**）；null = 当前没有引导 */
    private var latestMeasuredBox: SubjectBox? = null

    /** 目标圆圈框（推荐构图点）；null = 不画引导 */
    private var guideCircleBox: SubjectBox? = null

    /** 缓动后的显示用圆圈框（同样平滑，避免圆圈每次换锚点就"跳"一下） */
    private var displayCircleBox: SubjectBox? = null

    /**
     * 变焦范围的**缓存**（★ 主线程独占，2026-10-06）。
     *
     * 为什么要有缓存：`CameraZoomController.zoomBounds()` 每次都会新建一个 `ZoomBounds`
     * 并读一次相机状态。它原来一个分析帧只调一次，但自 2026-10-06 起"对准判定 + 自动拉近"
     * 跑在 **60fps 显示层**上 —— 每显示帧读一次就是每秒 60 次对象分配 + 60 次相机状态查询。
     * 变焦范围本身几乎不变（只在切镜头/切模式时变），**一个测量帧读一次已经完全够用**。
     */
    private var cachedZoomCurrent = 1f
    private var cachedZoomMax = AutoZoomController.MAX_ZOOM

    /** 显示层心跳是否在跑（★ 主线程独占；没在跑时必须不要重复 post） */
    private var guideTickRunning = false

    /** 上一显示帧的时间戳（算 dt 用） */
    private var lastGuideTickAtMs = 0L

    /**
     * 显示层心跳：每显示帧推进一次缓动 + 重绘（★ 主线程）。
     *
     * ★ 为什么用 [Choreographer] 而不是 `postDelayed(16)`：
     *   前者跟着屏幕的 vsync 走（60/90/120Hz 自适应、且和系统渲染合拍），
     *   后者是"尽力而为"的定时器，在掉帧时会排队堆积，反而更容易一顿一顿。
     */
    private val guideFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!guideTickRunning) return
            stepGuideDisplay(SystemClock.elapsedRealtime())
            // 继续下一帧（stopGuideTick 里会摘掉回调并置位，所以这里先判位再 post）
            if (guideTickRunning) {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    /** 启动显示层心跳（已在跑则什么都不做）。 */
    private fun startGuideTick() {
        guideActive = true
        if (guideTickRunning) return
        guideTickRunning = true
        lastGuideTickAtMs = 0L
        Choreographer.getInstance().postFrameCallback(guideFrameCallback)
        Log.d(TAG, "引导显示层启动（60fps 平滑）")
    }

    /**
     * 停止显示层心跳并清掉显示状态。
     *
     * ★ 为什么每个早退分支都必须调它：这是一个每显示帧都会 `invalidate()` 的循环，
     *   忘了停就是持续耗电 + 持着 Activity。
     *
     * @param idleAnalysis 是否**同时**把分析降回省电档（默认 true）。
     *   ★ 只有"用户眼前确实没有需要我们快速反应的引导"时才降档。
     *   反例：**风景自动取景**模式下没有白点/圆圈可画（所以要停绘制），
     *   但相机正等着"主体什么时候变得可以被居中放大"——那一刻越早发现越好，
     *   分析必须留在快档。所以那里传 `false`。
     */
    private fun stopGuideTick(reason: String, idleAnalysis: Boolean = true) {
        val wasRunning = guideTickRunning
        guideTickRunning = false
        if (wasRunning) {
            Choreographer.getInstance().removeFrameCallback(guideFrameCallback)
            Log.d(TAG, "引导显示层停止（$reason）")
        }
        displayBox = null
        displayCircleBox = null
        latestMeasuredBox = null
        guideCircleBox = null
        if (idleAnalysis) {
            guideActive = false
        }
    }

    /**
     * 推进一帧显示（★ 主线程，每个显示帧调用一次）。
     *
     * 做三件事，**顺序不能变**：
     * ① 把显示框朝最新测量值缓动一步；
     * ② 用**缓动后的框**判定对准并驱动自动拉近（[updateTargetAlign]）；
     * ③ 用同一个框重绘。
     *
     * ★ ① 必须在 ② 之前：否则判的是上一帧的位置、画的是这一帧的，白点会"先到圈里、
     *   判定却还没到"，用户看到自相矛盾的反馈。
     */
    private fun stepGuideDisplay(nowMs: Long) {
        val target = latestMeasuredBox
        val circle = guideCircleBox
        if (target == null || circle == null) {
            // 没有要画的引导了 → 收尾（这里立刻停，不再每帧空转）
            binding.compositionOverlay.setGuideTarget(null, null, false)
            stopGuideTick("无可绘制的引导目标")
            return
        }

        // ① 缓动一步。首个显示帧（lastGuideTickAtMs == 0）走 dt=0 分支 → 直接对齐，不飘
        val dt = if (lastGuideTickAtMs == 0L) 0f else (nowMs - lastGuideTickAtMs).toFloat()
        lastGuideTickAtMs = nowMs
        val easedDot = GuideSmoother.step(displayBox, target, dt)
        val easedCircle = GuideSmoother.step(displayCircleBox, circle, dt)
        displayBox = easedDot
        displayCircleBox = easedCircle

        // ② 对齐锁定状态（驱动"构图就绪自动拍摄"，M5-05）—— 与下面的判定同源同框
        val distance = AlignmentStateMachine.alignmentDistance(easedDot, easedCircle)
        alignState = AlignmentStateMachine.next(alignState, distance)

        // ③ 判定"是否套准" + 自动拉近（用缓动后的框，与下面画出来的完全一致）
        updateTargetAlign(easedDot, easedCircle)

        // ④ 绘制（Mola 式白点套圆圈）
        binding.compositionOverlay.setGuideTarget(
            easedDot,
            easedCircle,
            AlignmentStateMachine.isLocked(alignState)
        )
    }

    /**
     * ★ Doka 式「对准圆圈 + 自动拉近」编排（2026-10-03）。
     *
     * 三步：
     * ① [TargetAlignAdvisor.next] 判定「白点是否套进圆圈」（进入严格 / 退出宽容，带滞回）；
     * ② 状态**由未对准变已对准**的那一刻播一次脉冲 + 记时间戳（只在跳变时播，不每帧播）；
     * ③ [AutoZoomController.next] 决定是否推近一级并发下变焦，同时更新顶部提示文案。
     *
     * ★ 与 M4-04 焦段推荐的关系：两者都写变焦，但入口互斥 ——
     *   [AutoZoomController] 只在**已对准**时动手（用户完成动作后才帮忙），
     *   [updateFocalTier] 则要求「未在手动变焦让位期内」。
     *   为避免两股力量同时下发，对准成功后本方法会给 [manualZoomUntilMs] 续期，
     *   让 ④ 那条老路自然让位（用户看到的是"我在对准 → 相机稳稳推近"，而非两个系统抢镜头）。
     */
    private fun updateTargetAlign(tracked: SubjectBox, target: SubjectBox) {
        // ① 判定对准（用画面宽高比校正距离，避免竖屏下纵横向尺度不等价）
        val aspect = if (binding.previewView.height > 0) {
            binding.previewView.width.toFloat() / binding.previewView.height
        } else 1f
        val dist = TargetAlignAdvisor.alignDistance(tracked, target, aspect)
        val prevState = targetAlignState
        targetAlignState = TargetAlignAdvisor.next(targetAlignState, dist)
        val aligned = TargetAlignAdvisor.isAligned(targetAlignState)

        // ② 刚对准的那一帧：播脉冲 + 记录时间戳
        if (aligned && prevState != TargetAlignAdvisor.State.ALIGNED) {
            val nowMs = SystemClock.elapsedRealtime()
            lastAlignedAtMs = nowMs
            binding.compositionOverlay.playAlignPulse()
            Log.i(
                TAG,
                "★ 对准成功: 距离=${String.format(Locale.US, "%.3f", dist)}, " +
                        "主体占比=${String.format(Locale.US, "%.3f", AutoZoomController.subjectRatio(tracked))}"
            )
        }

        // ③ 自动拉近决策
        val now = SystemClock.elapsedRealtime()
        // ★ 用测量层缓存的范围（见 [cachedZoomCurrent] 的注释）——
        //   本方法跑在 60fps 显示层上，每帧读相机状态是纯浪费。
        val currentZoom = cachedZoomCurrent
        val maxZoom = cachedZoomMax
        val manualActive = now < manualZoomUntilMs

        val plan = AutoZoomController.next(
            aligned = aligned,
            subjectBox = tracked,
            currentZoom = currentZoom,
            maxZoom = maxZoom,
            sinceLastStepMs = now - autoZoomAtMs,
            manualZoomActive = manualActive
        )

        if (plan.moved && plan.targetRatio != null) {
            val applied = CameraZoomController.setZoomRatio(cameraController.camera, plan.targetRatio)
            if (applied != null) {
                autoZoomAtMs = now
                currentZoomRatio = applied
                // ★ 同步缓存：下一次决策必须看到"刚推到的倍数"，否则会在冷却结束后重复推同一级
                cachedZoomCurrent = applied
                // ★ 让老路（M4-04 三档焦段）在这段时间内消停，避免与自动拉近抢镜头
                manualZoomUntilMs = now + AutoZoomController.STEP_COOLDOWN_MS
                updateZoomLabel()
                Log.i(
                    TAG,
                    "★ 自动拉近: ${String.format(Locale.US, "%.2fx", applied)} " +
                            "(主体占比=${String.format(Locale.US, "%.3f", AutoZoomController.subjectRatio(tracked))})"
                )
            }
        }

        // ④ 顶部提示：**优先报进度**（"继续拉近 / 已到最大变焦"），这样用户能看到对准后的反应；
        //    没有进度提示时才显示"请对准圆环"（首次引导、对准后仍偏小但冷却中等）。
        //    ★ 顺序反了的话，"请对准圆环"会永远盖住进度提示 —— 用户以为对准没生效。
        //    ★ 本方法现在跑在 **60fps 显示层**上（2026-10-06），但 [updateTopAlignHint] 内部
        //      对"文案没变"直接 return，所以不会每帧刷 UI。
        val hint = plan.hint ?: if (!aligned) HINT_ALIGN_TARGET else null
        updateTopAlignHint(hint)

        // ★ 稳定选优（2026-10-03）**不在这里**调 —— 它由测量层推进（见 updateGuideFrame 第 ⑤ 步）。
        //   放在 60fps 层会让"连续收 3 帧"在 50ms 内收满，帧数语义被帧率吞掉、等于功能失效。
    }

    // ===== 拍摄模式：拍人 / 拍景（2026-10-05 老表要求；2026-10-06 去掉「自动」档）=====

    /**
     * 点一下切换拍摄模式：拍人 ⇄ 拍景（★ 主线程）。
     *
     * ★ 为什么用"点一下切换"而不是并列按钮：底部已有「拍照 / 录像」两个文字标签，
     *   再加两个会在小屏上挤成一排；而且模式只有一个"当前值"，就地切换最省地方。
     *   （老表原话就是"设置个按钮，点一下就可以切换模式"。）
     *
     * ★★ 2026-10-06 老表要求**去掉原来的「自动」档**（原为三档循环）。
     *   改成两档之后，"点一下必到另一档" —— 用户不用再数"要点几下才到我要的"。
     *   详见 [ShootingMode] 的类注释。
     */
    private fun cycleShootingMode() {
        setShootingMode(ShootingMode.next(shootingMode))
        Toast.makeText(this, shootingModeTipRes(shootingMode), Toast.LENGTH_SHORT).show()
    }

    /** 设置拍摄模式并刷新标签（★ 主线程）。 */
    private fun setShootingMode(mode: ShootingMode) {
        val changed = mode != shootingMode
        shootingMode = mode
        settingsStore.setShootingMode(mode)
        updateShootingModeLabel()
        if (changed) {
            // ★ 切模式要把**在途的界面状态收尾**：从拍人切到拍景时，屏幕上可能还挂着
            //   上一模式的白点/圆圈或压暗提示框（易错点 55 那族：开关/模式切换必须显式复位）。
            resetUiStateForModeSwitch()
            Log.i(TAG, "拍摄模式 → ${mode.name}")
        }
    }

    /**
     * 切模式时清掉"上一种模式留下的界面状态"（★ 主线程）。
     *
     * 不清的后果：从"拍人"切到"拍景"后，白点/圆圈还挂在屏幕上（要等下一帧才被风景分支撤掉，
     * 中间会闪一下）；反过来切时那个压暗框也会残留。一次清干净，切模式就是干净的起点。
     */
    private fun resetUiStateForModeSwitch() {
        alignState = AlignmentStateMachine.State.NOT_ALIGNED
        targetAlignState = TargetAlignAdvisor.State.SEARCHING
        // ★ 60fps 显示层一并收尾（2026-10-06）：否则上一模式的缓动框会继续画几帧，
        //   切模式时会看到白点"从旧位置飘过来"的残影。
        stopGuideTick("切换拍摄模式")
        binding.compositionOverlay.setGuideTarget(null, null, false)
        updateTopAlignHint(null)
        resetSmartFramerWindow("切换拍摄模式")
    }

    /** 刷新拍摄模式标签的文案（★ 主线程）。 */
    private fun updateShootingModeLabel() {
        binding.tvShootingMode.text = getString(shootingModeLabelRes(shootingMode))
        binding.tvShootingMode.contentDescription = getString(shootingModeTipRes(shootingMode))
        // ★ 两档都"全亮"：都是用户明确指定的一档，没有"默认态/非默认态"之分了
        //   （原先 AUTO 档用 0.75 透明度表达"这是默认"，档位删掉后这个区分也没意义了）
        binding.tvShootingMode.alpha = 1f
    }

    /** 模式 → 短标签文案（显示在标签上） */
    private fun shootingModeLabelRes(mode: ShootingMode): Int = when (mode) {
        ShootingMode.PORTRAIT -> R.string.shooting_mode_portrait
        ShootingMode.SCENERY -> R.string.shooting_mode_scenery
    }

    /** 模式 → 说明文案（Toast 与无障碍描述共用） */
    private fun shootingModeTipRes(mode: ShootingMode): Int = when (mode) {
        ShootingMode.PORTRAIT -> R.string.shooting_mode_tip_portrait
        ShootingMode.SCENERY -> R.string.shooting_mode_tip_scenery
    }

    /**
     * 把主体框格式化成日志用短串（归一化两位小数）；null 显示"(无)"。
     *
     * 抽出来是因为它现在有三处要用（帧分析日志、自动取景的决策日志、撤销日志），
     * 而"每次手写一遍 String.format"很容易在某处漏掉 Locale.US ——
     * 那样在小数点用逗号的语言下日志会变成 `0,42`，反而更难读。
     */
    private fun box2(b: SubjectBox?): String =
        b?.let {
            "[" + String.format(Locale.US, "%.2f", it.left) + "," +
                    String.format(Locale.US, "%.2f", it.top) + "," +
                    String.format(Locale.US, "%.2f", it.right) + "," +
                    String.format(Locale.US, "%.2f", it.bottom) + "]"
        } ?: "(无)"

    /**
     * ★ 智能自动取景编排（2026-10-04，对标 Doka「AI 自动选取最佳区域」）。
     *
     * 与 [updateTargetAlign] 的**本质区别**（两件事别混）：
     * - [updateTargetAlign]：**用户先对准**，相机再帮忙推近 —— 人是发起者；
     * - 本方法：**相机自己判断该推多近** —— 相机是发起者，用户什么都不用做。
     *
     * ★★ 为什么本类**只有变焦、没有位移**：本 App 唯一能驱动画面的手段是
     *   `setZoomRatio`，而相机变焦永远是"以画面中心为基准放大"，没有平移 API。
     *   所以"选最佳区域"= "选一个恰到好处的倍数"，且**绝不能把主体切掉**
     *   （放大是居中的，主体一旦超出可见窗就没了）—— 这条由 [SmartFramer] 的安全闸保证。
     *   主体"位置"偏了不归这里管，那是「请对准圆环 / 向左移动」那套引导的职责。
     *
     * ## 防抖与反馈（两件事，别混）
     * - **防抖**：主体框逐帧会抖 → 单帧的最佳档可能忽大忽小。要求**连续
     *   [SMART_FRAMER_STREAK] 帧**都指向同一个倍数档才采纳（复用易错点 6 的教训）。
     * - **反馈**：提示框（裁切窗 + 窗外压暗）是"相机刚才做了什么"的一次性说明，
     *   只在动作后 [SMART_FRAMER_FEEDBACK_MS] 内显示，之后自动撤掉 ——
     *   否则压暗会永久盖在取景画面上，用户看什么都暗一块。
     *
     * @param tracked 当前主体框（归一化，已追踪平滑）
     */
    private fun updateSmartFramer(tracked: SubjectBox?) {
        val now = SystemClock.elapsedRealtime()

        // ① 开关关着 → 复位一切在途状态（★ 关开关必须清状态，否则再开时残留）
        if (!smartFramerEnabled) {
            resetSmartFramerWindow("开关关闭")
            return
        }

        // ② 无主体 → 没有"该推多近"可言 → 撤掉提示框（保守：无信息时什么都不做）
        if (tracked == null) {
            resetSmartFramerWindow("主体丢失")
            return
        }

        // ③ 反馈到期 → 撤掉提示框（提示是"刚才做了什么"的说明，不是常驻 UI）
        //    ★ 必须放在"决策"之前、且**不能**用"本次决策为 IDLE"来撤销 ——
        //      因为动作生效后下一帧相机已在该倍数，决策必然变 IDLE，
        //      那样提示框会只闪一帧就消失（这个坑很隐蔽）。
        if (smartFramerWindow != null && now - smartFramerAtMs > SMART_FRAMER_FEEDBACK_MS) {
            Log.d(TAG, "自动取景：提示已展示 ${now - smartFramerAtMs}ms，撤销裁切提示")
            smartFramerWindow = null
            binding.compositionOverlay.setSmartFramerWindow(null)
        }

        // ④ 用户正在手动变焦 → 完全让位（用户说了算，优先于一切自动行为）
        if (now < manualZoomUntilMs) {
            smartFramerStreakSinceMs = 0L
            return
        }

        // ⑤ 决策（纯函数）。detailOf 传 null → 用中性值，不做局部清晰度计算
        //    （局部清晰度要遍历像素，成本高且与帧数据裁剪方式耦合；第一版宁可不做）
        val bounds = CameraZoomController.zoomBounds(cameraController.camera)
        val currentZoom = bounds?.current ?: currentZoomRatio
        val maxZoom = bounds?.max ?: AutoZoomController.MAX_ZOOM

        val plan = SmartFramer.plan(
            subject = tracked,
            detailOf = null,
            currentZoom = currentZoom,
            maxZoom = maxZoom
        )

        // ★ 决策日志（只在**结论变化**时打，避免每帧刷屏）。
        //   为什么需要它：不动作时原来是完全静默的，"为什么没自动拉近"无从判断 ——
        //   而这条路的失败模式（主体框太大 / 提升不够 / 会切到主体）都长得一样。
        val verdict = if (plan.shouldAct) {
            "可动 zoom=${String.format(Locale.US, "%.2f", plan.zoom)} " +
                    "分=${String.format(Locale.US, "%.3f", plan.score)}/" +
                    String.format(Locale.US, "%.3f", plan.baseline)
        } else {
            "不动 主体=${box2(tracked)} 当前=${String.format(Locale.US, "%.2f", currentZoom)}x"
        }
        if (verdict != smartFramerVerdict) {
            smartFramerVerdict = verdict
            Log.d(
                TAG,
                "自动取景决策：$verdict" +
                        "（同一档已持续 ${if (smartFramerStreakSinceMs == 0L) 0L else now - smartFramerStreakSinceMs}ms）"
            )
        }

        // ⑥ 没有更优的档 → 不动。★ 这里**不撤销已有提示框**（见第 ③ 步的说明）
        if (!plan.shouldAct || plan.window == null) {
            smartFramerStreakSinceMs = 0L
            smartFramerLastZoom = 0f
            return
        }

        // ⑦ 防抖：**持续** [SMART_FRAMER_CONFIRM_MS] 都指向同一倍数档才采纳。
        //    ★ 用时长而不是帧数：分析间隔是自适应的（引导中 ~150ms、空闲 500ms），
        //      "N 帧"在不同档位下代表的物理时长完全不同（见 [SMART_FRAMER_CONFIRM_MS]）。
        val sameAsBefore = abs(plan.zoom - smartFramerLastZoom) < 0.05f
        if (sameAsBefore && smartFramerStreakSinceMs != 0L) {
            // 延续计时
        } else {
            smartFramerStreakSinceMs = now
        }
        smartFramerLastZoom = plan.zoom
        if (smartFramerStreakSinceMs == 0L || now - smartFramerStreakSinceMs < SMART_FRAMER_CONFIRM_MS) return

        // ⑧ 冷却中 → 等相机对焦/曝光稳一稳再动（也顺带挡掉"下发后 current 还没更新"的抖动）
        if (now - smartFramerAtMs < SMART_FRAMER_COOLDOWN_MS) return

        // ⑨ 真正下发变焦
        val applied = CameraZoomController.setZoomRatio(cameraController.camera, plan.zoom)
        if (applied == null) {
            // 硬件不支持/读不到范围 → 静默降级（只在首次告警，避免每帧刷屏）
            if (!smartFramerZoomUnavailableLogged) {
                smartFramerZoomUnavailableLogged = true
                Log.w(TAG, "自动取景：本机无法下发变焦 ${plan.zoom}x，功能降级")
            }
            return
        }

        // ⑩ 成功：记时间戳（同时作为冷却起点与提示展示起点）+ 让位老路 + 上屏提示框
        smartFramerAtMs = now
        currentZoomRatio = applied
        manualZoomUntilMs = now + SMART_FRAMER_COOLDOWN_MS
        smartFramerWindow = plan.window
        binding.compositionOverlay.setSmartFramerWindow(plan.window)
        binding.previewView.post { updateZoomLabel() }
        Log.i(
            TAG,
            "★ 自动取景: 主体 ${String.format(Locale.US, "%.3f", AutoZoomController.subjectRatio(tracked))} " +
                    "→ ${String.format(Locale.US, "%.2fx", applied)} " +
                    "(得分 ${String.format(Locale.US, "%.3f", plan.score)} " +
                    "vs 基线 ${String.format(Locale.US, "%.3f", plan.baseline)})"
        )
    }

    /**
     * ★ 稳定选优编排（2026-10-03，对标 Doka）。
     *
     * 流水：**举稳 1.5s** →（[HoldSteadyTrigger] 触发）**收 3 帧** → 挑最优 → 按该帧参数出片。
     *
     * ★ 两条让位规则（否则会和已有的自动能力打架 —— 见易错点 50）：
     * 1. **自动拍摄开关开着时，稳定选优不介入**：两者都会自动出片，同时生效就是连拍；
     * 2. **收帧期间，快门与自动拍摄都要停**（由 [selectingShot] 表达，拍完才复位）。
     */
    private fun updateStableShot(aligned: Boolean, nowMs: Long) {
        if (!stableShotEnabled) {
            // 关掉开关时把在途状态一并复位，避免"下次打开就在收帧中"
            if (selectingShot || holdSteadyTrigger.isCounting()) {
                Log.d(TAG, "稳定选优已关闭，复位在途状态")
                abortStableShot("开关关闭")
            }
            holdSteadyTrigger.reset()
            return
        }

        // 让位①：自动拍摄开关开着时，稳定选优不介入（避免两个自动出片打架）
        if (autoCaptureEnabled) {
            if (holdSteadyTrigger.isCounting()) holdSteadyTrigger.reset()
            if (selectingShot) abortStableShot("自动拍摄开关已开，让位")
            return
        }

        // 收帧中：等候选凑齐或超时
        if (selectingShot) {
            if (shotCandidates.size >= StableShotSelector.TARGET_FRAMES) {
                finishStableShot()
            } else if (nowMs - selectingSinceMs > STABLE_SHOT_TIMEOUT_MS) {
                // 超时：宁可不拍，也不拿陈旧帧出片（"给不出靠谱结果时什么都不做"）
                abortStableShot("收帧超时（${shotCandidates.size}/${StableShotSelector.TARGET_FRAMES} 帧）")
            }
            return
        }

        // 未在对准状态时，触发器自己会复位；这里只需保证提示干净
        when (holdSteadyTrigger.update(aligned, nowMs)) {
            HoldSteadyTrigger.Action.TRIGGERED -> {
                selectingShot = true
                selectingSinceMs = nowMs
                shotCandidates.clear()
                Log.i(TAG, "★ 举稳达标，开始收帧选优（目标 ${StableShotSelector.TARGET_FRAMES} 帧）")
                updateTopAlignHint(HINT_SELECTING)
            }
            HoldSteadyTrigger.Action.ABORTED -> {
                Log.d(TAG, "举稳中断（脱离对准），计时复位")
            }
            HoldSteadyTrigger.Action.COUNTING, HoldSteadyTrigger.Action.IDLE -> Unit
        }
    }

    /**
     * 把本帧登记为选优候选（★ 主线程，在 [onFrameAnalyzed] 里调用）。
     *
     * 打分口径完全交给 [AestheticScorer]（构图 40% + 占比 30% + 清晰度 30%），
     * 本方法只负责"把数据凑齐喂进去"。
     */
    private fun collectShotCandidate(frame: FrameAnalysisResult, tracked: SubjectBox) {
        if (!selectingShot) return
        val anchors = FrameRecommender.candidateAnchors().map { it.point }
        val score = AestheticScorer.score(
            box = tracked,
            anchors = anchors,
            imageW = frame.grayWidth,
            imageH = frame.grayHeight,
            sharpness = frame.sharpness
        )
        val ratio = StableShotSelector.subjectRatio(tracked)
        shotCandidates.add(
            StableShotSelector.Candidate(
                score = score,
                sharpness = frame.sharpness,
                subjectRatio = ratio,
                capturedAtMs = SystemClock.elapsedRealtime()
            )
        )
        Log.d(
            TAG,
            "选优候选登记: 第 ${shotCandidates.size} 帧, 综合分=${String.format(Locale.US, "%.2f", score)}, " +
                    "清晰度=${String.format(Locale.US, "%.0f", frame.sharpness)}, " +
                    "占比=${String.format(Locale.US, "%.3f", ratio)}"
        )
    }

    /**
     * 收帧完成：挑最优帧并按该帧参数出片（★ 主线程）。
     *
     * ★ 关键取舍：**挑出来的是"哪一帧的构图/清晰度最好"，出片仍由 [CaptureHandler] 重新拍一张。**
     * 原因：真正的选优应当是"从这几帧里选一张存下来"，但分析帧是降采样的 YUV
     * （尺寸远小于成片），拿它当成品会**画质断崖**。
     * 工程上的正确做法是——**用"稳定那一刻"的构图与参数去按快门**：
     * 此时手机是稳的，拍出来的成片质量就是这批帧里最好的。这也是"给不出靠谱结果时
     * 宁可退一步"的体现：不拿低分辨率帧冒充成片。
     */
    private fun finishStableShot() {
        val best = StableShotSelector.best(shotCandidates)
        selectingShot = false
        if (best == null) {
            Log.w(TAG, "选优结束但没有可用候选（不应发生）")
            updateTopAlignHint(null)
            return
        }
        Log.i(
            TAG,
            "★ 选优完成: 共 ${shotCandidates.size} 帧, 选中综合分=${String.format(Locale.US, "%.2f", best.score)}, " +
                    "清晰度=${String.format(Locale.US, "%.0f", best.sharpness)}, " +
                    "占比=${String.format(Locale.US, "%.3f", best.subjectRatio)} —— 按此构图出片"
        )
        shotCandidates.clear()
        updateTopAlignHint(null)
        // 跳过用户设置的倒计时（与自动拍摄同理：选优自己已经等了"稳定 1.5 秒"）
        captureHandler.captureNow()
    }

    /**
     * 放弃本轮选优（★ 主线程）。
     *
     * ★ **绝不在放弃时出片**（"给不出靠谱结果时什么都不做优于给个错的"）：只清状态 + 提示。
     */
    private fun abortStableShot(reason: String) {
        Log.i(TAG, "放弃本轮选优: $reason")
        selectingShot = false
        shotCandidates.clear()
        holdSteadyTrigger.reset()
        updateTopAlignHint(null)
    }

    /**
     * 下发顶部对准提示（★ 主线程，带节流防闪，2026-10-03）。
     *
     * @param text null 表示隐藏提示
     */
    private fun updateTopAlignHint(text: String?) {
        if (currentTopHint == text) return
        val now = SystemClock.elapsedRealtime()
        // ★ 节流：同一文案在 TOP_HINT_THROTTLE_MS 内不重复下发；
        //   但"变 null（隐藏）"与"从隐藏变显示"必须立刻生效 —— 前者是主体丢了、
        //   后者是用户需要立刻看到指引，都不该等节流窗口。
        if (text != null && currentTopHint != null && now - topHintAtMs < TOP_HINT_THROTTLE_MS) {
            return
        }
        currentTopHint = text
        topHintAtMs = now
        binding.compositionOverlay.setTopHint(text)
    }


    // ===== M5-05：构图就绪自动拍摄（规格 A6）=====

    /**
     * 开关构图就绪自动拍摄（★ 主线程）。
     *
     * 关闭时**必须复位触发器** —— 否则下次开启可能残留"已计时/已触发"状态，
     * 表现为"刚打开开关就立刻拍一张"。
     */
    private fun setAutoCaptureEnabled(enabled: Boolean) {
        autoCaptureEnabled = enabled
        if (!enabled) {
            autoCaptureTrigger.reset()
        }
        settingsStore.setAutoCaptureEnabled(enabled)   // 持久化（第 6 项）
        updateAutoCaptureButton()
        Log.i(TAG, "构图就绪自动拍摄 → ${if (enabled) "开" else "关"}")
    }

    /** 刷新开关按钮的视觉状态（开启全亮、关闭半透明）。 */
    private fun updateAutoCaptureButton() {
        binding.btnAutoCapture.alpha = if (autoCaptureEnabled) 1f else 0.45f
        binding.btnAutoCapture.contentDescription = getString(
            if (autoCaptureEnabled) R.string.auto_capture_on else R.string.auto_capture_off
        )
    }

    // ===== 稳定选优（2026-10-03，对标 Doka）=====

    /**
     * 开关稳定选优（★ 主线程）。
     *
     * ★ 关闭时必须**复位全部在途状态**（触发器 + 收帧缓冲）——
     * 否则下次打开可能残留"正在收帧"，表现为"刚打开就立刻拍一张"（与 [setAutoCaptureEnabled] 同一个坑）。
     */
    private fun setStableShotEnabled(enabled: Boolean) {
        stableShotEnabled = enabled
        if (!enabled) {
            abortStableShot("开关关闭")
        }
        settingsStore.setStableShotEnabled(enabled)
        updateStableShotButton()
        Log.i(TAG, "稳定选优 → ${if (enabled) "开" else "关"}")
    }

    /** 刷新稳定选优按钮的视觉状态（开启全亮、关闭半透明）。 */
    private fun updateStableShotButton() {
        binding.btnStableShot.alpha = if (stableShotEnabled) 1f else 0.45f
        binding.btnStableShot.contentDescription = getString(
            if (stableShotEnabled) R.string.stable_shot_on else R.string.stable_shot_off
        )
    }

    // ===== 智能自动取景（2026-10-04，对标 Doka「AI 自动选取最佳区域」）=====

    /**
     * 撤掉风景取景的提示框与全部在途状态（★ 主线程）。
     *
     * ★ 抽成一处的原因：现在有**四个**入口都要收它（关开关 / 主体丢失 / 切回拍人模式 /
     *   提示到期）。四份拷贝迟早会漏一处 —— 而漏了的表现是"压暗框永远留在画面上"，
     *   属于典型"看得见但很难查"的问题。
     *
     * @param reason 日志用；只有确实收了东西才打，避免每帧刷屏
     */
    private fun resetSmartFramerWindow(reason: String) {
        if (smartFramerWindow == null && smartFramerStreakSinceMs == 0L) return
        Log.d(TAG, "自动取景：撤销提示（$reason）")
        smartFramerWindow = null
        smartFramerStreakSinceMs = 0L
        smartFramerLastZoom = 0f
        binding.compositionOverlay.setSmartFramerWindow(null)
    }

    /**
     * 开关智能自动取景（★ 主线程）。
     *
     * ★ 关闭时必须**复位全部在途状态**（裁切窗 + 连续帧计数 + 已下发倍数），
     *   并把构图层上的提示框撤掉 —— 否则下次打开会带着上次的残影（同 [setStableShotEnabled] 的坑）。
     */
    private fun setSmartFramerEnabled(enabled: Boolean) {
        smartFramerEnabled = enabled
        if (!enabled) {
            resetSmartFramerWindow("开关关闭")
            smartFramerZoomUnavailableLogged = false
        }
        settingsStore.setSmartFramerEnabled(enabled)
        updateSmartFramerButton()
        Log.i(TAG, "智能自动取景 → ${if (enabled) "开" else "关"}")
    }

    /** 刷新智能自动取景按钮的视觉状态（开启全亮、关闭半透明）。 */
    private fun updateSmartFramerButton() {
        binding.btnSmartFramer.alpha = if (smartFramerEnabled) 1f else 0.45f
        binding.btnSmartFramer.contentDescription = getString(
            if (smartFramerEnabled) R.string.smart_framer_on else R.string.smart_framer_off
        )
    }

    // ===== M6-08：一键轻修（规格 B3）=====

    /**
     * 开关一键轻修（★ 主线程）。
     *
     * 这里只记状态 + 落盘，**取景画面不做任何变化** —— 轻修作用在成片（按快门那一刻的原始数据），
     * 取景保持真实。否则用户会看到"预览和拍出来的不一样"，那是最难解释的一类问题。
     */
    private fun setAutoEnhanceEnabled(enabled: Boolean) {
        autoEnhanceEnabled = enabled
        settingsStore.setAutoEnhanceEnabled(enabled)   // 持久化（第 7 项）
        updateAutoEnhanceButton()
        Log.i(TAG, "一键轻修 → ${if (enabled) "开" else "关"}")
    }

    /** 刷新一键轻修按钮的视觉状态（开启全亮、关闭半透明）。 */
    private fun updateAutoEnhanceButton() {
        binding.btnAutoEnhance.alpha = if (autoEnhanceEnabled) 1f else 0.45f
        binding.btnAutoEnhance.contentDescription = getString(
            if (autoEnhanceEnabled) R.string.auto_enhance_on else R.string.auto_enhance_off
        )
    }

    // ===== M7-02：水印（规格 D3）=====

    /** 当前实际会印在成片上的文字（用于提示；空串表示取不到任何文字，此时不会画水印）。 */
    private fun currentWatermarkLabel(): String =
        WatermarkRenderer.resolveText(watermarkText, Build.MODEL ?: "")

    /**
     * 开/关水印（★ 主线程）。
     *
     * 与一键轻修一样：只记状态 + 落盘，**取景画面不做任何变化** ——
     * 水印只出现在成片上（预览里画水印会让人以为"屏幕所见即所得"，反而更困惑）。
     */
    private fun setWatermarkEnabled(enabled: Boolean) {
        watermarkEnabled = enabled
        settingsStore.setWatermarkEnabled(enabled)   // 持久化（第 8 项）
        updateWatermarkButton()
        Log.i(TAG, "水印 → ${if (enabled) "开" else "关"}（文字=「${currentWatermarkLabel()}」）")
    }

    /** 刷新水印按钮的视觉状态（开启全亮、关闭半透明）。 */
    private fun updateWatermarkButton() {
        binding.btnWatermark.alpha = if (watermarkEnabled) 1f else 0.45f
        binding.btnWatermark.contentDescription = getString(
            if (watermarkEnabled) R.string.watermark_on else R.string.watermark_off
        )
    }

    /**
     * 自定义水印文字（★ 主线程）。
     *
     * 复用「自定义倒计时」那套交互（顶部按钮长按弹输入框）。**留空即恢复设备型号** ——
     * 因此不需要额外的"恢复默认"按钮，清空后确定就是了。
     */
    private fun showCustomWatermarkDialog() {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            hint = Build.MODEL ?: getString(R.string.app_name)
            setText(watermarkText)
            setSelection(text.length)
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.watermark_custom_title)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val text = input.text.toString().trim()
                watermarkText = text
                settingsStore.setWatermarkText(text)
                Log.i(
                    TAG,
                    "水印文字设为「${currentWatermarkLabel()}」" +
                            "（输入=${if (text.isEmpty()) "空 → 用设备型号" else "自定义"}）"
                )
                // 设了文字但开关是关的：用户的意图显然是"我要水印"，顺手打开
                if (!watermarkEnabled) setWatermarkEnabled(true)
                Toast.makeText(
                    this,
                    getString(R.string.watermark_saved, currentWatermarkLabel()),
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * 按帧驱动自动拍摄判定（★ **只在主线程调用**，M5-05）。
     *
     * 调用点刻意放在 [onFrameAnalyzed] **最后**：倒计时提示要盖住构图建议文案，
     * 就得让 [updateGuidanceMessage] 先写完、再由这里接管（那边开头有"让位"判断配合）。
     */
    private fun updateAutoCapture(locked: Boolean) {
        if (!autoCaptureEnabled) return
        val now = SystemClock.elapsedRealtime()
        when (autoCaptureTrigger.update(locked, now)) {
            AutoCaptureTrigger.Action.TRIGGERED -> {
                Log.i(TAG, "构图就绪已稳住 ${AutoCaptureTrigger.DEFAULT_HOLD_MS}ms，自动释放快门")
                // 跳过用户倒计时：自动拍摄自己已经等了"稳定 3 秒"，再叠一层会莫名拖长
                captureHandler.captureNow()
            }

            AutoCaptureTrigger.Action.COUNTING -> {
                val remain = autoCaptureTrigger.remainingMs(now)
                val seconds = ((remain + 999L) / 1000L).toInt().coerceAtLeast(1)
                val action = getString(R.string.auto_capture_counting, seconds)
                // 只在秒数变化时重绘（每帧重设 text 会让 TextView 无谓重绘）
                if (binding.tvGuideAction.text != action || binding.tvGuide.visibility != View.VISIBLE) {
                    showGuideCard(
                        GuidanceCard.Card(
                            action = action,
                            detail = getString(R.string.auto_capture_counting_detail),
                            icon = GuidanceCard.Icon.INFO
                        )
                    )
                }
            }

            AutoCaptureTrigger.Action.ABORTED ->
                Log.d(TAG, "自动拍摄计时中断（脱离锁定），已复位重计时")

            AutoCaptureTrigger.Action.IDLE -> Unit
        }
    }

    // ===== M4-05：手动变焦（双指捏合，2026-09-25）=====

    /**
     * 初始化手动变焦手势（★ 主线程）。
     *
     * 用 [ScaleGestureDetector] 监听双指捏合，按比例调整 `cameraControl` 的变焦倍数 ——
     * 这是**真变焦**（而非缩放 View）：放大后画质不会像伪缩放那样糊，
     * 且在支持逻辑多摄的机型上会自动切到长焦物理镜头。
     */
    private fun setupZoomGesture() {
        val detector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {

            override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                // 以手势开始时的倍数为基准做累乘，避免逐帧累乘造成的漂移
                scaleStartZoom = currentZoomRatio
                gestureWasPinch = true
                Log.d(TAG, "捏合开始: 起始倍数=${String.format(Locale.US, "%.2f", scaleStartZoom)}")
                return true
            }

            override fun onScale(d: ScaleGestureDetector): Boolean {
                val camera = cameraController.camera
                val bounds = CameraZoomController.zoomBounds(camera)
                if (bounds == null) {
                    // 读不到变焦范围（相机未就绪 / ZoomState 无值）—— 记一次便于排查"捏合无反应"
                    if (!zoomUnavailableLogged) {
                        zoomUnavailableLogged = true
                        Log.w(TAG, "捏合忽略：读不到变焦范围（camera=${camera != null}）")
                    }
                    return true
                }
                // ★ 基于**当前倍数**累乘（2026-09-30 修「放大不了」，关键）：
                //   `d.scaleFactor` 是**相对上一次回调**的增量，**不是**相对手势开始的总比例。
                //   原先写成 `scaleStartZoom * scaleFactor`，等于每次只应用"最后一帧的增量"，
                //   放大幅度被严重低估（实测捏一大把只从 1.15x 走到 1.2x）。
                //   正确做法：每次用"当前倍数 × 本次增量"逐帧累积。
                val target = (currentZoomRatio * d.scaleFactor).coerceIn(bounds.min, bounds.max)
                val applied = CameraZoomController.setZoomRatio(camera, target) ?: return true
                currentZoomRatio = applied
                // 让 AI 自动焦段退让，避免「用户刚放大、AI 立刻拽回去」
                manualZoomUntilMs = SystemClock.elapsedRealtime() + MANUAL_ZOOM_HOLD_MS
                updateZoomLabel()
                return true
            }

            override fun onScaleEnd(d: ScaleGestureDetector) {
                Log.i(TAG, "手动变焦结束: ${String.format(Locale.US, "%.1f", currentZoomRatio)}x")
            }
        })
        scaleDetector = detector

        // ★ 手势挂到**构图层**而非 PreviewView（2026-09-25 修「双指捏合无反应」）：
        //   PreviewView 是 ViewGroup，其 onTouchListener 在内部子 View 消费事件时**不会触发** ——
        //   这正是捏合没反应的原因。构图层覆盖在预览之上、又在底部/顶部按钮之下（按钮 z-order 更高），
        //   既稳定拿得到触摸，也不会抢走按钮的事件。
        binding.compositionOverlay.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> gestureWasPinch = false
                MotionEvent.ACTION_UP ->
                    if (!gestureWasPinch) {
                        // 单击：面板开着 → 收起（用户诉求）；面板已收起 → 手动指定主体
                        // ★ 2026-09-30：面板有两个（滤镜条 / 更多），谁开着收谁；
                        //   都收起时才把手势让给"点画面指定主体"。
                        // ★ 2026-10-04：参数条也占底部，同样优先收起它。
                        if (binding.morePanel.visibility == View.VISIBLE) {
                            Log.d(TAG, "点击预览区：收起更多面板")
                            toggleMorePanel()
                        } else if (binding.paramsPanel.visibility == View.VISIBLE) {
                            Log.d(TAG, "点击预览区：收起参数面板")
                            setParamsPanelVisible(false)
                        } else if (binding.filterPanel.visibility == View.VISIBLE) {
                            Log.d(TAG, "点击预览区：收起滤镜面板")
                            toggleFilterPanel()
                        } else {
                            onPreviewTap(event.x, event.y)
                        }
                    }
            }
            detector.onTouchEvent(event)
            true
        }

        // 点击倍数显示即复位到 1x（对齐系统相机的「点 1x 还原」）
        binding.tvZoom.setOnClickListener {
            val applied = CameraZoomController.setZoomRatio(cameraController.camera, 1f)
                ?: return@setOnClickListener
            currentZoomRatio = applied
            manualZoomUntilMs = SystemClock.elapsedRealtime() + MANUAL_ZOOM_HOLD_MS
            updateZoomLabel()
            Log.i(TAG, "变焦复位到 1x")
        }

        Log.d(TAG, "手动变焦手势已就绪（双指捏合缩放，点击倍数复位）")
    }

    /**
     * 初始化水平校正条（★ 主线程，2026-09-30）。
     *
     * 重力传感器算手机倾斜角 → 构图层画水平线（摆正变绿）。设备无传感器时静默降级。
     */
    private fun setupLevelIndicator() {
        val monitor = LevelMonitor(this) { rollDeg, visible ->
            // 回调在主线程（注册线程即主线程），可直接刷 UI
            binding.compositionOverlay.setLevel(rollDeg, visible)
        }
        levelMonitor = monitor
        monitor.start()
        Log.d(TAG, "水平校正条初始化: 可用=${monitor.isAvailable}")
    }

    /** 更新变焦倍数显示（★ 主线程）：1x 显示整数，其余保留一位小数。 */
    private fun updateZoomLabel() {
        val ratio = currentZoomRatio
        binding.tvZoom.text =
            if (ratio < 1.05f) "1x" else String.format(Locale.US, "%.1fx", ratio)
    }

    /**
     * 预览区单击（★ 主线程，2026-09-30）。
     *
     * 「手动指定主体」：把点击位置当作用户想拍的目标，**优先于自动检测** ——
     * 对齐 Mola 的「AI 选的不合意可自己圈」。超时（[MANUAL_SUBJECT_HOLD_MS]）后自动失效。
     */
    private fun onPreviewTap(x: Float, y: Float) {
        val w = binding.compositionOverlay.width
        val h = binding.compositionOverlay.height
        if (w <= 0 || h <= 0) return
        val nx = (x / w).coerceIn(0f, 1f)
        val ny = (y / h).coerceIn(0f, 1f)
        val size = MANUAL_SUBJECT_SIZE
        val left = (nx - size / 2f).coerceIn(0f, 1f - size)
        val top = (ny - size / 2f).coerceIn(0f, 1f - size)
        manualSubject = SubjectBox(left, top, left + size, top + size)
        manualSubjectUntilMs = SystemClock.elapsedRealtime() + MANUAL_SUBJECT_HOLD_MS
        Log.i(
            TAG,
            "手动指定主体：点击=(${String.format(Locale.US, "%.2f", nx)}, " +
                    "${String.format(Locale.US, "%.2f", ny)})，保持 ${MANUAL_SUBJECT_HOLD_MS}ms"
        )
    }

    /**
     * 智能焦段推荐（★ **只在主线程调用**，M4-04）。
     *
     * ① 主体框面积占比 → 粗估距离；② [FocalRecommender.next] 决策档位（带滞回 + 冷却）；
     * ③ 档位变化时 [CameraZoomController.apply] 下发变焦（支持逻辑多摄的机型会自动切长焦物理镜头）。
     *
     * 主体丢失时**不改变焦段**（保持当前），避免画面无谓跳动。
     */
    private fun updateFocalTier(box: SubjectBox?) {
        if (box == null) return

        // ★ 手动变焦让位（M4-05，2026-09-25）：用户刚捏合过，这段时间内不下发自动焦段，
        //   否则「用户刚放大、AI 立刻按主体占比把画面拽回去」，两者像在打架。
        if (SystemClock.elapsedRealtime() < manualZoomUntilMs) return

        // ★ 主体框可信度守卫（2026-09-24 真机检测 R-2 修复）：
        //   实测误检命中过"画面最底部 top=0.92、仅占 1%"的条带（多半是地面/桌面纹理），
        //   而代码据此把画面切成了「长焦」—— 本机没有长焦镜头，于是降级为**数码变焦**，
        //   等于自动裁掉一圈再放大（画质变糊 + 画面突然跳变），而用户并没有要求。
        //   不可信的框一律**什么都不做**（宁可不动手，也不要给个错的）。
        if (!FocalRecommender.isTrustworthySubject(box)) {
            Log.d(
                TAG,
                "焦段不切换：主体框不可信（top=${box.top}, bottom=${box.bottom}, " +
                        "占比=${FocalRecommender.subjectRatio(box)}）"
            )
            return
        }

        val ratio = FocalRecommender.subjectRatio(box)
        val now = SystemClock.elapsedRealtime()
        val next = FocalRecommender.next(focalTier, ratio, now - focalSwitchAtMs)
        if (next == focalTier) return

        Log.i(TAG, "焦段切换: ${focalTier.displayName} → ${next.displayName} " +
                "(主体占比 ${String.format(Locale.US, "%.2f", ratio)})")
        focalTier = next
        focalSwitchAtMs = now
        CameraZoomController.apply(cameraController.camera, next)
    }

    /**
     * 拍人指导文案（★ **只在主线程调用**，M3 集成）。
     *
     * 把三类建议（构图位移 / 姿势 / 光线）统一合成一条最高优先级的文案：
     * ① 构图：**追踪平滑后**的主体框 vs 三分交点 → [ShiftAdvisor]
     * ② 姿势：人脸关键点 → [PortraitAdvisor]
     * ③ 光线：人脸框 + 灰度 → [LightingAdvisor]
     * 再经 [GuidanceAdvisor.compose] 合成 + [GuidanceAdvisor.next] 防抖 → [showGuideMessage] 显示。
     *
     * ★ 构图那一路读的是 [trackState] 里**追踪后**的框，而不是外面传进来的原始 `subjectBox`。
     *   原先这里收了一个 `subjectBox` 参数却从未使用（2026-09-23 体检 🟡-12，
     *   编译器警告 `Parameter 'subjectBox' is never used`）—— 典型的"声明≠生效"陷阱：
     *   改了它不会有任何反应。现已删除该参数，避免后来人再被误导。
     */
    private fun updateGuidanceMessage(
        faces: List<FaceDetector.Face>,
        gray: IntArray?,
        grayWidth: Int,
        grayHeight: Int,
        persons: List<PoseDetector.Person>
    ) {
        // ★ M5-05：自动拍摄倒计时期间把操作提示位让出去 —— 否则这一层每帧都会把
        //   tvGuide 改写成构图/光线建议，用户看不到倒计时，而且会疯狂闪烁。
        if (autoCaptureTrigger.isCounting()) return

        // ① 构图位移建议：用追踪后的主体框（主体在哪 vs 三分点在哪）
        val tracked = trackState.box
        val shift = if (tracked != null) ShiftAdvisor.adviseToNearestThird(tracked, 1f, 1f) else null

        // ② 姿势建议：用首张人脸（分数最高）
        val face = faces.firstOrNull()
        val portraitAdvices = if (face != null) PortraitAdvisor.analyze(face) else emptyList()

        // ②b 身体姿势建议（M8-03）：用首个人体（分数最高）
        val person = persons.firstOrNull()
        val poseAdvices = if (person != null) PoseAdvisor.analyze(person) else emptyList()

        // ③ 光线建议：用人脸框 + 灰度
        val lightingAdvices = if (face != null && gray != null && grayWidth > 0 && grayHeight > 0) {
            val box = GeometryRules.SubjectBox(face.box.left, face.box.top, face.box.right, face.box.bottom)
            LightingAdvisor.diagnose(gray, grayWidth, grayHeight, box).advices
        } else emptyList()

        // ③b 背景杂乱建议（2026-09-30，对齐 Mola）：灰度 + 追踪主体框；
        //     ★ 无主体时不诊断（见 ClutterAdvisor 的保守策略说明）
        val clutterAdvices = if (gray != null && grayWidth > 0 && grayHeight > 0) {
            ClutterAdvisor.diagnose(gray, grayWidth, grayHeight, tracked).advices
        } else emptyList()

        // ④ 合成
        val message = GuidanceAdvisor.compose(
            shift, portraitAdvices, lightingAdvices, poseAdvices, clutterAdvices
        )

        // ④b 姿势小贴士（2026-09-30，对齐 Doka「人像姿势库」）：
        //     仅当「画面里有主体 + 当前没有更高优先级的建议」时展示，按 [POSE_TIP_INTERVAL_MS] 轮换；
        //     未到间隔则**保持当前贴士**（不闪）。有构图/光线/杂乱/姿势建议时自动让位。
        //   ★ 与场景构图建议的关系（2026-10-03）：两者**天然互斥**，不会打架 ——
        //     场景建议只在"无人"时有值（见 pendingSceneGuide 的赋值处），
        //     而姿势贴士只在 hasSubject（有人/有人脸）时才可能被选中。
        val hasSubject = person != null || face != null
        var candidate = message.text
        if (candidate == null && hasSubject) {
            val nowTip = SystemClock.elapsedRealtime()
            if (nowTip - lastPoseTipAtMs >= POSE_TIP_INTERVAL_MS || !PoseTips.isPoseTip(guideMessage)) {
                lastPoseTipAtMs = nowTip
                poseTipIndex++
                candidate = PoseTips.pick(poseTipIndex)
                Log.i(TAG, "姿势小贴士: $candidate")
            } else {
                candidate = guideMessage
            }
        }

        // ⑤ 防抖 + 显示
        val now = SystemClock.elapsedRealtime()
        val shown = GuidanceAdvisor.next(candidate, guideMessage, guideMessageSwitchAtMs, now)
        if (shown != guideMessage) {
            guideMessageSwitchAtMs = now
            Log.i(TAG, "指导文案切换: ${guideMessage ?: "(无)"} → ${shown ?: "(无)"}")
        }
        guideMessage = shown
        showGuideMessage(shown)
    }

    /**
     * 把指导文案显示到指引卡片（2026-10-03 改版），带淡入淡出。
     *
     * ★ 改版要点：以前这里直接 `tvGuide.text = text`（单个 TextView 塞一整句）。
     * 现在 tvGuide 是**卡片容器**，内部两行：
     * - 主行 `tvGuideAction`：图标 + 动作短语
     * - 副行 `tvGuideDetail`：一行说明（无则隐藏，卡片自动变紧凑）
     *
     * 文案 → 卡片三要素的翻译**全部交给 [GuidanceCard]**（纯函数、有单测），
     * 本方法只管"画出来"—— 保持"逻辑与渲染分离"的老规矩。
     *
     * ★ 优先级（2026-10-03 合并底部提示时明确）：
     * **AI 引导（构图/光线/姿势）> 场景构图建议**。
     * 老表选的是"底部只留一处说话"，故 AI 引导算不出内容时才退回显示场景构图建议。
     *
     * @param text null 表示 AI 引导本帧无话可说 → 让位给场景构图建议
     */
    private fun showGuideMessage(text: String?) {
        if (text == null) {
            // AI 无建议 → 轮到场景构图建议（可能也为 null，那就什么都不显示）
            showGuideCard(pendingSceneGuide)
            return
        }
        showGuideCard(GuidanceCard.cardOf(text))
    }

    /**
     * 直接把一张卡片画出来（★ 主线程）。
     *
     * 拆出这一层是为了让 [updateAutoCapture] 的倒计时能绕过文案翻译、
     * 直接给出一张"自己造"的卡片（倒计时文案不在 [GuidanceCard] 的映射表里，
     * 走 [GuidanceCard.fallbackCard] 也能显示，但用专门构造的更贴切）。
     *
     * ★ 图标旋转：只有 [GuidanceCard.Icon.ARROW] 才应用 `rotation`；
     * 其余图标必须显式归零，否则会**继承上一次箭头留下的角度**
     * （ImageView 的 rotation 是控件属性，不随 drawable 变化复位）。
     * 这正是"两个东西叠在一起"类问题的变种，故在此显式处理。
     */
    private fun showGuideCard(card: GuidanceCard.Card?) {
        val container = binding.tvGuide
        if (card == null || card.action.isEmpty()) {
            if (container.visibility == View.VISIBLE) {
                container.animate().alpha(0f).setDuration(200).withEndAction {
                    container.visibility = View.GONE
                }.start()
            }
            return
        }

        // ① 主行：图标 + 动作
        binding.tvGuideAction.text = card.action
        binding.ivGuideIcon.setImageResource(iconResOf(card.icon))
        binding.ivGuideIcon.rotation =
            if (card.icon == GuidanceCard.Icon.ARROW) card.arrowDegrees else 0f

        // ② 副行：说明（为空则整行隐藏，卡片变紧凑）
        val detail = card.detail
        if (detail.isNullOrBlank()) {
            binding.tvGuideDetail.visibility = View.GONE
        } else {
            binding.tvGuideDetail.text = detail
            binding.tvGuideDetail.visibility = View.VISIBLE
        }

        // ③ 淡入
        if (container.visibility != View.VISIBLE) {
            container.alpha = 0f
            container.visibility = View.VISIBLE
            container.animate().alpha(1f).setDuration(200).start()
        }
    }

    /**
     * [GuidanceCard.Icon] → drawable 资源。
     *
     * ★ 这个映射放在 UI 层（而非 GuidanceCard 内）是刻意的：
     * 纯函数层不能依赖 Android 资源，否则 JVM 单测跑不起来。
     */
    private fun iconResOf(icon: GuidanceCard.Icon): Int = when (icon) {
        GuidanceCard.Icon.ARROW -> R.drawable.ic_guide_arrow
        GuidanceCard.Icon.ZOOM -> R.drawable.ic_guide_zoom
        GuidanceCard.Icon.POSE -> R.drawable.ic_guide_pose
        GuidanceCard.Icon.LIGHT -> R.drawable.ic_guide_light
        GuidanceCard.Icon.BACKGROUND -> R.drawable.ic_guide_background
        GuidanceCard.Icon.INFO -> R.drawable.ic_guide_info
    }

    // ===== 拍照快照（M1-07 第 2 步）=====

    /**
     * 构建拍照参数快照，供 [CaptureHandler] 在按下快门瞬间读取。
     *
     * 在**主线程**一次性读齐所有可变参数，再交给拍照线程使用，
     * 从根上避免"拍照线程读、主线程写"的跨线程竞态（第 3 步收口并发的前置准备）。
     */
    /**
     * 取"够新鲜"的面部几何（M6-05 大眼用）；过期或无则返回 null。
     *
     * 单独抽出来是为了让"过期"这件事只有一处判断：快照构造点不该再写一遍时间比较。
     */
    private fun freshFaceGeometry(): FaceGeometry? {
        val face = lastFaceGeometry ?: return null
        val age = SystemClock.elapsedRealtime() - lastFaceGeometryAtMs
        if (age > FACE_GEOMETRY_MAX_AGE_MS) {
            Log.d(TAG, "面部几何已过期（${age}ms > ${FACE_GEOMETRY_MAX_AGE_MS}ms），大眼将跳过")
            return null
        }
        Log.v(TAG, "面部几何可用: 年龄=${age}ms")
        return face
    }

    private fun buildCaptureSnapshot(): CaptureSnapshot {
        return CaptureSnapshot(
            beautyEnabled = isBeautyEnabled,
            beautySettings = beautySettings,
            face = freshFaceGeometry(),
            filter = currentFilter,
            filterIntensity = currentFilterIntensity,   // M5-03：与预览同一个强度，保证所见即所得
            // M5-04：把该风格的 LUT 带进快照，拍照线程据此把风格烘焙进成片。
            // 取用走 LutPresets 缓存（启动时已预热），不会在按快门这一刻现算。
            filterLut = LutPresets.get(currentFilter),
            saturation = parameterManager.getCurrentSaturation(),
            contrast = parameterManager.getCurrentContrast(),
            whiteBalance = parameterManager.getCurrentWhiteBalance(),
            sharpness = parameterManager.getCurrentSharpness(),
            // M6-08：一键轻修开关。参数本身要等照片拍出来才能统计推导，所以这里只带"要不要做"。
            autoEnhanceEnabled = autoEnhanceEnabled,
            // M7-02：水印文字（在此解析成"最终文字"，拍照线程只管画）。
            // 开关关闭时传空串 —— 拍照链的判断因此只剩"文字是不是空"这一条。
            watermarkText = if (watermarkEnabled) {
                WatermarkRenderer.resolveText(watermarkText, Build.MODEL ?: "")
            } else {
                ""
            }
        )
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
        GlFilterPipeline.setFilter(currentFilter)  // M5-01：恢复的滤镜同步到 GPU 预览

        // ② 构图辅助线
        val guideIndex = compositionTypes.indexOfFirst { it.name == saved.compositionType }
        currentCompositionIndex = if (guideIndex >= 0) guideIndex else 0
        binding.compositionOverlay.setCompositionType(compositionTypes[currentCompositionIndex])

        // ③ 倒计时时长
        timerManager.setDuration(saved.timerSeconds)
        binding.btnTimer.contentDescription = timerManager.getDisplayText()

        // ④ 构图就绪自动拍摄开关（M5-05）：这里只恢复状态，按钮视觉在 setupUI 里统一刷新
        autoCaptureEnabled = saved.autoCaptureEnabled

        // ⑤ 美颜开关
        isBeautyEnabled = saved.beautyEnabled

        // ⑥ 一键轻修开关（M6-08）：这里只恢复状态，按钮视觉在 setupUI 里统一刷新
        autoEnhanceEnabled = saved.autoEnhanceEnabled

        // ⑥b 稳定选优开关（2026-10-03）：只恢复状态，按钮视觉在 setupUI 里统一刷新
        stableShotEnabled = saved.stableShotEnabled

        // ⑥c 智能自动取景开关（2026-10-04）：同上，只恢复状态
        smartFramerEnabled = saved.smartFramerEnabled

        // ⑥d 拍摄模式（2026-10-05）：存的是枚举名，未知值自动回落 AUTO
        shootingMode = ShootingMode.fromName(saved.shootingMode)

        // ⑦ 水印（M7-02）：开关 + 自定义文字（空串表示用设备型号）
        watermarkEnabled = saved.watermarkEnabled
        watermarkText = saved.watermarkText

        Log.i(
            TAG,
            "已恢复上次设置：滤镜=${currentFilter.displayName}，" +
                    "构图=${compositionTypes[currentCompositionIndex].displayName}，" +
                    "倒计时=${timerManager.getDisplayText()}，" +
                    "美颜=${if (isBeautyEnabled) "开" else "关"}，" +
                    "一键轻修=${if (autoEnhanceEnabled) "开" else "关"}，" +
                    "水印=${if (watermarkEnabled) "开" else "关"}"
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

    // 2026-09-19：原 imageProxyToBitmap / rotateBitmap 两个方法已删除，统一走 FrameConverter；
    // 2026-09-20（M1-07 第 2 步）：Bitmap.transform 随拍照管线一并搬进 CaptureHandler。
    // 本类不再持有任何图像转换 / 位图处理的实现。

    // ===== 录像（M8-01） =====

    /**
     * 快门按下：拍照模式走拍照链路，录像模式在「开始 / 停止」之间切换。
     *
     * 抽成一个方法而不是在监听器里写 if —— 监听器保持一行，行为差异集中在此处，
     * 日志口径也统一。
     */
    private fun onShutterClicked() {
        if (!isVideoMode) {
            // ★ 稳定选优收帧期间不接受快门（2026-10-03）：
            //   此刻正在挑帧，用户再按一下会插进另一次拍照 → 相册里莫名多一张。
            //   这不是"功能坏了"，是刻意的让位；提示一句免得用户以为按不动。
            if (selectingShot) {
                Log.d(TAG, "快门被忽略：正在收帧选优")
                Toast.makeText(this, R.string.stable_shot_busy, Toast.LENGTH_SHORT).show()
                return
            }
            captureHandler.capture()
            return
        }
        if (isRecording) {
            videoRecordingHandler.stop()
        } else {
            videoRecordingHandler.start()
        }
    }

    /**
     * 切换拍照 / 录像模式（M8-01）。
     *
     * ★ 切换会**重新绑定相机**（理由见 `CameraController.CameraMode`）：四路流并发多数机型不支持，
     *   所以按用途分别绑定。重绑有几百毫秒停顿，期间禁用相关按钮并给出提示，避免连点触发多次重绑。
     *
     * ★ 录制中直接拒绝：重绑会打断录制（CameraX 报「源失效」），用户会白录一段。
     */
    private fun switchCameraMode(toVideo: Boolean = !isVideoMode) {
        // ★ 已在目标模式：直接返回。文字标签是"点哪个进哪个"，
        //   重复点当前模式不该再重绑一次相机（那会有几百毫秒的可见停顿）
        if (toVideo == isVideoMode) {
            Log.d(TAG, "模式切换被忽略：已处于${if (toVideo) "录像" else "拍照"}模式")
            return
        }
        if (isRecording) {
            Log.d(TAG, "模式切换被忽略：正在录制")
            return
        }
        val target = if (toVideo) {
            CameraController.CameraMode.VIDEO
        } else {
            CameraController.CameraMode.PHOTO
        }
        Log.i(TAG, "切换相机模式 → ${target.desc}")

        // ★ 首次进入录像模式时申请录音权限。★ 不阻断流程：权限回调是异步的，这里继续把模式切过去 ——
        //   没有麦克风权限也能录（无声），这是刻意的降级（见 VideoRecordingHandler 类注释）。
        if (target == CameraController.CameraMode.VIDEO && !hasAudioPermission()) {
            Log.i(TAG, "进入录像模式且尚无录音权限：发起申请（拒绝则录无声视频）")
            requestAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
        }

        setModeSwitchBusy(true)
        cameraController.start(target) { success ->
            setModeSwitchBusy(false)
            if (!success) {
                // 切失败就保持原模式：UI 与实际绑定的用例必须一致，
                // 否则界面显示"录像模式"但相机其实还绑着拍照用例，按下快门什么也不会发生
                Log.e(TAG, "切换相机模式失败，保持当前模式（录像=${isVideoMode}）")
                Toast.makeText(this, getString(R.string.video_switch_failed), Toast.LENGTH_SHORT).show()
                return@start
            }
            isVideoMode = target == CameraController.CameraMode.VIDEO
            // M4-05：模式切换会重新绑定相机，变焦回到 1.0x —— 同步复位显示与实际值
            currentZoomRatio = 1f
            updateZoomLabel()
            Log.i(TAG, "已进入${target.desc}模式: ${cameraController.summary()}")
            updateModeUi()
        }
    }

    /** 模式切换进行中：暂时关掉会触发重绑的入口，并给出提示（重绑有可见停顿）。 */
    private fun setModeSwitchBusy(busy: Boolean) {
        binding.btnModePhoto.isEnabled = !busy
        binding.btnModeVideo.isEnabled = !busy
        binding.btnCapture.isEnabled = !busy
        binding.btnSwitchCamera.isEnabled = !busy
        if (busy) {
            showGuideCard(
                GuidanceCard.Card(
                    action = getString(R.string.video_switching),
                    detail = getString(R.string.video_switching_detail),
                    icon = GuidanceCard.Icon.INFO
                )
            )
        }
    }

    /**
     * 把当前模式落到界面：快门外观、模式按钮、以及「拍照专属能力」的可用性。
     *
     * ★ 切回拍照时**不主动恢复**取景提示行 —— 帧分析会立刻恢复投递，
     *   AI 引导文案自己就会刷新（这里写死一句反而会和它抢着显示）。
     */
    private fun updateModeUi() {
        val video = isVideoMode

        // 模式标签高亮：当前模式白色加粗，另一个 70% 白（2026-09-30 改版）
        binding.btnModePhoto.setTextColor(
            ContextCompat.getColor(this, if (video) R.color.white_70 else R.color.white)
        )
        binding.btnModePhoto.setTypeface(null, if (video) android.graphics.Typeface.NORMAL else android.graphics.Typeface.BOLD)
        binding.btnModeVideo.setTextColor(
            ContextCompat.getColor(this, if (video) R.color.white else R.color.white_70)
        )
        binding.btnModeVideo.setTypeface(null, if (video) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)

        // 快门外观（2026-09-30 改版）：造型由背景 drawable 决定，不再切换图标
        //   拍照      = 白环 + 白实心圆（bg_shutter）
        //   录像待录  = 同上但整体变红（backgroundTint）
        //   录制中    = 红环 + 红圆角方块（bg_shutter_stop）
        // ★ 原先靠 setImageResource 换 ic_camera / ic_record / ic_stop 三个图标，
        //   圆形按钮里塞个小图标在真机上很小很难认；经典快门造型一眼就懂。
        binding.btnCapture.setBackgroundResource(
            if (video && isRecording) R.drawable.bg_shutter_stop else R.drawable.bg_shutter
        )
        binding.btnCapture.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (video) R.color.error else R.color.white)
        )
        binding.btnCapture.contentDescription = getString(
            when {
                !video -> R.string.take_photo
                isRecording -> R.string.stop_video
                else -> R.string.take_video
            }
        )

        // 拍照专属能力在录像模式下没有意义：它们都挂在 ImageCapture 或帧分析上，
        // 留着可点只会让用户疑惑「为什么点了没反应」。
        // ★ M8-02：`btnFilter` **不在此列** —— 录像的滤镜已在取流阶段由 GPU effect 生效
        //   （见 GlFilterEffect），所以录像时可以照常换风格、拖强度，而且是实时的。
        val photoOnly = listOf(
            binding.btnComposition, binding.btnTimer,
            binding.btnAutoCapture, binding.btnAutoEnhance, binding.btnWatermark,
            binding.btnStableShot
        )
        for (button in photoOnly) button.isEnabled = !video && !isRecording

        // ★ 切到录像时，把「稳定选优」的在途状态收尾（2026-10-03）：
        //   帧分析在录像模式下整条跳过（见 onFrameAnalyzed 的 isVideoMode 守卫），
        //   意味着 collectShotCandidate 不会再被调用 —— 若此刻正处在"收帧中"，
        //   选择流程会**永远等不到凑齐 3 帧**，卡在 selectingShot=true 且卡片停在
        //   "AI 正在选取最佳区域"上。切回来拍照时就会莫名立刻拍一张。
        //   （与易错点 55 同源：开关/模式切换必须显式复位在途状态，不能指望下一帧清理。）
        if (video && (selectingShot || holdSteadyTrigger.isCounting())) {
            abortStableShot("切换到录像模式")
        }

        // 取景遮罩与参数/美颜面板：录像时不绑帧分析（没有新数据），留着旧框只会误导。
        // 滤镜面板**刻意保留**：它就是「录制时实时套用调色盘」的入口。
        // ★ 2026-09-25：改用 setVisible（只停绘制、不改 View 可见性）—— 构图层承担着
        //   「双指捏合变焦 / 点画面收面板」的手势接收，置 GONE 会让录像模式下手势整体失效。
        binding.compositionOverlay.setVisible(!video)
        // ★ 顶部对准提示（2026-10-03）：录像模式不绑帧分析 → 对准判定没有数据源，
        //   必须连同提示一起清掉，否则会残留一句"请对准彩色圆环"而永远不更新。
        if (video) updateTopAlignHint(null)
        // ★ 参数面板（2026-09-30 改版）：录像模式下参数调节无意义（那些参数挂在
        //   ImageCapture 上），连把手一起藏掉，避免点开一个空壳面板。
        binding.btnParamsHandle.visibility = if (video) View.GONE else View.VISIBLE
        // ★ 更多面板（2026-09-30）：里面四项都是拍照专属，录像模式下连入口一起隐藏
        binding.btnMore.visibility = if (video) View.GONE else View.VISIBLE
        if (video) {
            binding.paramsPanel.visibility = View.GONE
            binding.morePanel.visibility = View.GONE
            // 变焦标签可能被「更多面板」隐藏过，这里恢复（录像模式本来就要显示倍数）
            binding.tvZoom.visibility = View.VISIBLE
            binding.beautyDialog.visibility = View.GONE
            binding.beautyControls.visibility = View.GONE
        }

        // 提示行：录像模式给专用文案；拍照模式交还给 AI 引导
        when {
            isRecording -> {
                showGuideCard(
                    GuidanceCard.Card(
                        action = getString(R.string.video_recording_hint),
                        detail = getString(R.string.video_recording_hint_detail),
                        icon = GuidanceCard.Icon.INFO
                    )
                )
            }
            video -> {
                showGuideCard(
                    GuidanceCard.Card(
                        // ★ 占位符 %d 已挪到副行（detail）—— 主行只留动作短语
                        action = getString(R.string.video_mode_hint),
                        detail = getString(
                            R.string.video_mode_hint_detail,
                            VideoRecordingHandler.MAX_DURATION_MS / 60_000L
                        ),
                        icon = GuidanceCard.Icon.INFO
                    )
                )
            }
            else -> Log.v(TAG, "已切回拍照模式：取景提示交还 AI 引导")
        }
    }

    /**
     * 录制状态变化（M8-01）。
     *
     * ★ 录制中为什么把其它入口全关掉：切模式 / 切镜头都会**重新绑定相机**（重绑直接打断录制），
     *   打开相册会让页面进入后台（同样中断）。与其让用户误触后丢掉一整段录像，
     *   不如录制期间就把这些入口关上 —— 快门本身保持可用，它就是「停止」。
     */
    private fun updateRecordingUi(recording: Boolean) {
        isRecording = recording
        binding.recordingIndicator.visibility = if (recording) View.VISIBLE else View.GONE
        if (!recording) {
            binding.tvRecordingTime.text = getString(R.string.video_time_placeholder)
        }
        Log.i(TAG, if (recording) "录制状态：进行中（已禁用其它入口）" else "录制状态：已结束")

        val others = listOf(
            binding.btnModePhoto, binding.btnModeVideo,
            binding.btnSwitchCamera, binding.btnGallery,
            binding.btnFilter, binding.btnComposition, binding.btnTimer,
            binding.btnAutoCapture, binding.btnAutoEnhance, binding.btnWatermark,
            binding.btnStableShot
        )
        for (button in others) button.isEnabled = !recording

        // ★ 录制中禁止改滤镜：滤镜现在**实时作用于录像**，中途换风格会让同一段视频
        //   出现前后不一致的画面 —— 用户按的是"录像"，不是"分段调色"。
        //   面板留着（看得见当前风格），但整体不可操作。
        binding.sliderFilterIntensity.isEnabled = !recording
        val chips = binding.filterChips
        for (i in 0 until chips.childCount) {
            chips.getChildAt(i).isEnabled = !recording
        }

        updateModeUi()
    }

    /**
     * 相册入口 → 打开**最近一次产出**（M8-01 起照片与视频都走这里）。
     *
     * 分流规则：
     * - **照片** → 进自己的拍后编辑页（M6 起）：可裁剪 / 调色 / 消除，保存时另存为新图、原片不动；
     * - **视频** → 交系统播放器。★ 编辑页是**位图**编辑器，把 mp4 塞进去只会得到一个「打不开」，
     *   所以按类型分流是必须的，不能一律进编辑页。
     *
     * 取图优先级：本次会话刚产出的 → 相册里最新的一张照片。
     */
    // ===== 相册入口缩略图（2026-09-30）=====

    /**
     * 刷新相册入口的缩略图（最近一张照片）。
     *
     * ★ 查相册 + 解码**全在 [thumbExecutor] 上做**，解完再切回主线程设图 ——
     *   主线程只负责 `setImageBitmap`，不会因为读一张 4000×3000 的原图卡顿。
     * ★ 按 [GALLERY_THUMB_PX] 采样解码：为一个 48dp 的小圆点整张读原图是纯浪费内存。
     * ★ 失败一律静默降级为默认图标：缩略图是锦上添花，不该影响拍照主流程。
     */
    private fun refreshGalleryThumbnail() {
        val executor = thumbExecutor ?: return
        val shownUri = galleryThumbUri                     // ★ 主线程读，避免跨线程读状态
        // 刚保存的照片直接用它的 Uri（省一次相册查询）；刚录完视频则回到"查最新照片"
        val knownUri = if (lastMediaIsVideo) null else lastMediaUri
        executor.execute {
            try {
                val uri = knownUri ?: ImageIo.queryLatestPhoto(this) ?: run {
                    Log.d(TAG, "相册缩略图：暂无照片，保持默认图标")
                    return@execute
                }
                if (uri == shownUri) {
                    Log.v(TAG, "相册缩略图已是最新，跳过解码: $uri")
                    return@execute
                }
                val bmp = decodeThumbnail(uri) ?: run {
                    Log.w(TAG, "相册缩略图解码失败，保持现状: $uri")
                    return@execute
                }
                runOnUiThread { applyGalleryThumbnail(uri, bmp) }
            } catch (e: Throwable) {
                Log.w(TAG, "相册缩略图刷新失败（忽略）", e)
            }
        }
    }

    /** 采样解码缩略图（后台线程调用）。返回 null 表示不可解码（文件没了/格式不支持）。 */
    private fun decodeThumbnail(uri: android.net.Uri): android.graphics.Bitmap? {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, bounds)
        }
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null
        var sample = 1
        while (width / (sample * 2) >= GALLERY_THUMB_PX && height / (sample * 2) >= GALLERY_THUMB_PX) {
            sample *= 2
        }
        val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = contentResolver.openInputStream(uri)?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, options)
        }
        Log.d(TAG, "缩略图解码: ${width}x$height → inSampleSize=$sample, 结果=${bitmap?.width}x${bitmap?.height}")
        return bitmap
    }

    /** 把缩略图设到相册按钮上（★ 主线程），并回收上一张（避免连拍时慢慢吃掉内存）。 */
    private fun applyGalleryThumbnail(uri: android.net.Uri, bitmap: android.graphics.Bitmap) {
        if (isFinishing || isDestroyed) {
            bitmap.recycle()
            return
        }
        val previous = galleryThumb
        galleryThumb = bitmap
        galleryThumbUri = uri
        binding.btnGallery.setImageBitmap(bitmap)
        if (previous != null && previous !== bitmap && !previous.isRecycled) previous.recycle()
        Log.d(TAG, "相册缩略图已更新: $uri (${bitmap.width}x${bitmap.height})")
    }

    private fun openLastMedia() {
        Log.d(TAG, "打开最近媒体: uri=$lastMediaUri, isVideo=$lastMediaIsVideo")
        try {
            val uri = lastMediaUri ?: ImageIo.queryLatestPhoto(this)?.also {
                lastMediaUri = it
                lastMediaIsVideo = false
                Log.d(TAG, "从 MediaStore 找回最近一张照片: $it")
            }
            if (uri == null) {
                Log.i(TAG, "相册无内容可打开（${ImageIo.ALBUM_SUBDIR} 目录为空）")
                // 顺带把「从相册导入」的入口告诉用户 —— 长按这种交互光看界面发现不了
                Toast.makeText(this, getString(R.string.import_hint_no_photo), Toast.LENGTH_LONG).show()
                return
            }
            if (lastMediaIsVideo) {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "video/mp4")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(intent)
                Log.d(TAG, "已交给系统播放器: $uri")
            } else {
                startActivity(EditorActivity.intent(this, uri))
                Log.d(TAG, "已进入编辑页: $uri")
            }
        } catch (e: Exception) {
            // 视频没有可用的播放器也会走到这里（ActivityNotFoundException），提示要按类型区分
            Log.e(TAG, "打开最近媒体失败 (目标=$lastMediaUri, isVideo=$lastMediaIsVideo)", e)
            val msg = if (lastMediaIsVideo) getString(R.string.video_play_failed) else "无法打开照片"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 打开系统相册选图（★ 主线程）。
     *
     * 只负责拉起选择器；选中之后的事都在 [pickImageLauncher] 的回调里。
     * 单独抽一个方法是为了让"长按按钮"这处接线保持一行，读起来更清楚。
     */
    private fun pickFromGallery() {
        Log.d(TAG, "相册导入：拉起系统图片选择器")
        pickImageLauncher.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
        )
    }

    /**
     * 是否已获得录音权限（★ 可选能力：没有它只影响"录像有没有声音"，不影响能不能录）。
     */
    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

    private fun allPermissionsGranted() = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(baseContext, it) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * 回前台时刷新相册缩略图（2026-09-30）。
     *
     * 编辑页「另存为新图」、从系统相册导入等操作都在别的界面完成，
     * 回到取景界面时缩略图应当反映最新一张 —— 这也是唯一需要刷新的时机
     * （拍照保存后由 [onPhotoSaved] 回调另行触发）。
     */
    override fun onResume() {
        super.onResume()
        refreshGalleryThumbnail()
    }

    override fun onPause() {
        super.onPause()
        // ★ 60fps 引导显示层必须随页面一起停（2026-10-06）：
        //   它是一个"每显示帧都 invalidate"的循环，页面不可见时继续跑 = 白耗电，
        //   而且会一直持着 Activity（同 CompositionOverlay 呼吸动画的坑，见易错点 55 那族）。
        //   回到前台后由下一帧分析结果自然重启（updateGuideFrame 会再调 startGuideTick）。
        stopGuideTick("页面不可见")
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "onDestroy: 开始释放资源（分析线程池 / 拍照线程池 / 场景分类器 / 倒计时）")
        val releaseStartedAt = SystemClock.elapsedRealtime()

        // ★ 录像控制器必须在解绑相机**之前**释放：它内部会先请求停止录制，
        //   让 CameraX 把已录内容正常收尾写盘；反过来先解绑只会得到一次“源失效”中断。
        if (::videoRecordingHandler.isInitialized) {
            videoRecordingHandler.release()
        }

        // 先解绑相机用例（M1-07 第一步拆出后交由 CameraController 负责）：
        // 停止向分析器投递新帧，再做下面「停线程 → 释放分类器」的收尾。
        if (::cameraController.isInitialized) {
            cameraController.unbind()
        }

        // ★ 修复体检雷 2（2026-09-19）：必须先让分析线程真正停下来，再释放它正在使用的资源。
        // 旧顺序是 shutdown()（仅拒绝新任务，不打断正在执行的任务）→ 立刻 close() 分类器。
        // 若此刻分析线程恰好正在执行 interpreter.run()，主线程就把 native Interpreter 释放了，
        // 分析线程随即访问已释放内存：轻则抛异常、重则 native 崩溃，
        // 表现为"App 偶发闪退且无法复现"，是极难排查的一类问题。
        // 正确顺序：shutdownNow（请求中断）→ awaitTermination（等线程真正结束）→ 再释放分类器。
        //
        // ★ 2026-09-23 体检 🔴-2 再补一刀：**超时未终止时不再继续释放**。
        //   上一轮只做到"先等 500ms"，但超时分支仍照常 close —— 那只是把「必然 use-after-free」
        //   改成了「超时才 use-after-free」。而 TFLite 的 `interpreter.run()` 与纯位图运算
        //   **都不响应中断信号**，慢机型上一帧（转位图 + 场景/主体/人脸三次推理）超过 500ms 很常见。
        //   取舍：**宁可不释放（进程退出时由系统回收），也不能访问已释放的 native 内存。**
        //
        // ★ 另补 lateinit 守卫（体检 🟡-16）：若 onCreate 在 inflate/绑定阶段就抛异常，
        //   框架仍会调用 onDestroy，此时直接访问 lateinit 会抛 UninitializedPropertyAccessException，
        //   把真正的错误掩盖掉。同文件其它 4 个 lateinit 都做了同样的守卫。
        val executorReady = ::cameraExecutor.isInitialized
        // 线程池没建起来也算"已停"（不可能有分析线程在用它，此时释放是安全的）
        var analyzerStopped = !executorReady
        if (executorReady) {
            cameraExecutor.shutdownNow()
            analyzerStopped = try {
                cameraExecutor.awaitTermination(EXECUTOR_SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                Log.w(TAG, "等待分析线程终止时被中断")
                false
            }
        } else {
            Log.w(TAG, "分析线程池未初始化（onCreate 早期即异常），跳过等待")
        }

        if (analyzerStopped) {
            Log.d(TAG, "分析线程已停止，可安全释放四个检测器")
            sceneClassifier?.close()
            // 主体检测器（M2 集成）：与分析线程同样在「线程终止后」释放，避免竞态
            subjectDetector?.close()
            // 人脸检测器（M3-01）：与分析线程同样在「线程终止后」释放，避免竞态
            faceDetector?.close()
            // 人体姿态检测器（M8-03）：同上
            poseDetector?.close()
        } else {
            Log.w(
                TAG,
                "分析线程池在 ${EXECUTOR_SHUTDOWN_TIMEOUT_MS}ms 内未终止，" +
                        "本次**跳过**四个检测器的释放（避免 use-after-free；进程退出时由系统回收）"
            )
        }
        // GPU 滤镜管线（M5-01）：停止渲染线程并释放 EGL/纹理等 GL 资源
        GlFilterPipeline.release()
        // 水平仪（2026-09-30）：注销传感器监听，避免页面销毁后仍回调刷 UI
        levelMonitor?.stop()
        levelMonitor = null
        // 拍照管线（M1-07 第 2 步拆出）：停止拍照线程。它与分析线程相互独立，
        // 各自 awaitTermination，互不阻塞。
        if (::captureHandler.isInitialized) {
            captureHandler.release()
        }
        perfMonitor?.stop()
        timerManager.release()
        // 相册缩略图（2026-09-30）：停掉解码线程并回收位图。
        // ★ 缩略图是"本类自己 new 出来的"，不回收就是一处稳定的内存泄漏。
        thumbExecutor?.shutdownNow()
        thumbExecutor = null
        galleryThumb?.let { if (!it.isRecycled) it.recycle() }
        galleryThumb = null
        galleryThumbUri = null
        Log.i(TAG, "资源释放完成（耗时=${SystemClock.elapsedRealtime() - releaseStartedAt}ms）")
    }
}
