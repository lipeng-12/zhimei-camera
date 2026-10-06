package com.zhimei.camera.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.util.Log
import android.view.View
import android.view.animation.LinearInterpolator
import com.zhimei.camera.R
import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import com.zhimei.camera.ai.composition.SmartFramer
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class CompositionOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        private const val TAG = "CompositionOverlay"

        // AR 引导框颜色（M2-05）：琥珀黄（未对齐）/ 绿（对齐）/ 半透明绿（对齐填充）
        private val COLOR_FRAME_IDLE = 0xFFFFC107.toInt()
        private val COLOR_FRAME_ALIGNED = 0xFF4CAF50.toInt()
        private val COLOR_FRAME_ALIGNED_FILL = 0x2E4CAF50.toInt()

        /**
         * 智能自动取景裁切窗的边框色（2026-10-04）。
         *
         * 刻意用**亮青**而不是黄/绿：黄绿是"白点套圆圈"（用户主动对准）的语言，
         * 用户已经学会"看到黄圈就去套、套上变绿"。本功能是**相机自己动**，
         * 用同一套颜色会让人以为"又要我去对准" → 换色是最省心的区分方式。
         */
        private val COLOR_SMART_FRAMER = 0xFF00E5FF.toInt()

        /**
         * 对准圆圈半径（占画面短边的比例，2026-10-04）。
         *
         * ★★ 必须与 `TargetAlignAdvisor.ENTER_RADIUS`（0.12）保持一致 ——
         *   "点进了圆圈"和"判定已对准"要是同一件事，否则用户会觉得
         *   "我明明套进去了它却说没对准"（或反过来）。两处都是 0.12。
         */
        private const val ALIGN_RING_RATIO = 0.12f

        /**
         * 「引导目标更新」日志的最小间隔（毫秒，2026-10-06）。
         *
         * 调用方跑在 60fps 显示层上（白点位置每显示帧都会变一点），
         * 不节流会把 logcat 刷爆。800ms 既保留"能看到白点在跟随"的排查价值，
         * 又不至于挤掉真正有用的 W/E；对齐状态的**跳变**不受此限（永远立刻打）。
         */
        private const val GUIDE_LOG_THROTTLE_MS = 800L

        /**
         * 底部安全区比例（2026-09-24 真机反馈修复）：预览是全屏铺到底的，
         * 但屏幕底部约 1/4（滤镜选择条 + 相册缩略图 + 快门按钮 + 模式切换）是控制 UI，
         * AI 构图提示文字若按全 overlay 高度靠底排布会与快门按钮重叠。
         * 主/副提示统一锚定在 [h × 0.75] 附近（滤镜条上方），与具体机型像素解耦。
         */
        private const val BOTTOM_SAFE_RATIO = 0.75f

        /**
         * 底部面板（滤镜条）展开时的安全区比例：再上移一档，
         * 避免提示文字与滤镜条落在同一横带互相遮挡（2026-09-30 真机截图发现）。
         */
        private const val BOTTOM_SAFE_RATIO_PANEL = 0.58f

        /** 水平校正条的「已摆正」容差（度）：小于它判为平了（变绿） */
        private const val LEVEL_TOLERANCE_DEG = 1.5f

        /**
         * ★ 顶部对准提示条的锚定纵坐标比例（2026-10-03，对标 Doka）。
         *
         * Doka 把「请对准彩色圆环」固定在画面顶部约 1/8 处 —— 那里是视觉上最不干扰
         * 取景的位置，且离顶部的相机按钮有距离。用比例而非固定像素，与机型解耦。
         */
        private const val TOP_HINT_RATIO = 0.115f

        /** 对准成功后脉冲反馈的时长（毫秒） */
        private const val ALIGN_PULSE_DURATION_MS = 520L
    }

    /**
     * 构图类型枚举 - 共12种
     */
    enum class CompositionType(val displayName: String) {
        NONE("关闭"),
        RULE_OF_THIRDS("三分法"),
        GOLDEN_RATIO("黄金分割"),
        LEADING_LINES("引导线"),
        GRID("九宫格"),
        DIAGONAL("对角线"),
        SYMMETRY("对称"),
        FRAME_IN_FRAME("框架"),
        CENTER("中心"),
        S_CURVE("S曲线"),
        TRIANGLE("三角形"),
        NEGATIVE_SPACE("留白")
    }

    private var compositionType = CompositionType.GRID
    private var isVisible = true

    // 动态指引信息
    private var guideText: String? = null
    private var tipText: String? = null

    /**
     * 提示文字的底部锚定比例（★ 主线程独占）。
     * 默认 [BOTTOM_SAFE_RATIO]；滤镜面板展开时切到 [BOTTOM_SAFE_RATIO_PANEL]（上移）。
     */
    private var bottomSafeRatio = BOTTOM_SAFE_RATIO

    // 引导箭头
    private var arrowStartX = 0f
    private var arrowStartY = 0f
    private var arrowEndX = 0f
    private var arrowEndY = 0f
    private var showArrow = false

    // 对齐状态（未对齐黄 / 对齐绿 + 呼吸动画）
    private var guideFrameAligned = false
    private var breatheAnimator: ValueAnimator? = null

    // ★ Mola 式「白点套圆圈」引导（2026-09-25）：
    // 白点 = 当前主体中心（currentBox），圆圈 = 目标构图锚点（targetBox），
    // 中间连线；移动手机让白点套进圆圈即对齐变绿。
    private var currentBox: SubjectBox? = null
    private var targetBox: SubjectBox? = null

    /**
     * 「引导目标更新」日志的上次打印时刻（★ 节流，2026-10-06）。
     *
     * ★★ 为什么必须加：白点/圆圈的调用方自 2026-10-06 起跑在 **60fps 显示层**上
     *   （见 `MainActivity.stepGuideDisplay`）。原来这行 `Log.d` 是"每次变化就打一条"，
     *   在 60fps 下每秒能刷出几十条 —— 既把 logcat 冲掉（真机排查时最有用的 W/E 会被挤走），
     *   又白费 CPU（Kotlin 字符串模板无论如何都会求值）。
     *   这与项目自身「禁止在每帧回调里打日志」的规矩是同一件事。
     */
    private var lastGuideLogAtMs = 0L

    // ★ 水平校正条（2026-09-30，对齐 Doka/Mola）：
    // rollDeg = 手机绕镜头光轴的倾斜角（来自 LevelMonitor）；visible=false 时不画。
    private var levelRollDeg = 0f
    private var levelVisible = false

    // ★ 智能自动取景的裁切窗（2026-10-04，对标 Doka「AI 自动选取最佳区域」）：
    // 这是**相机打算把画面裁到哪一块**的可视化 —— 画成半透明"拍照框 + 框外压暗"，
    // 让用户明白"相机在帮我取这一块景"，而不是莫名其妙画面就拉近了。
    // 与 Mola 那个「白点套圆圈」（用户主动对准）是两种语义，所以用**不同的视觉语言**：
    // 这里用矩形窗 + 框外压暗，不用圆圈，避免用户误以为又要对准。
    private var smartFramerWindow: SubjectBox? = null

    // 画笔
    private val linePaint = Paint().apply {
        color = context.getColor(R.color.composition_line)
        strokeWidth = 2f
        style = Paint.Style.STROKE
        isAntiAlias = true
    }

    private val dashLinePaint = Paint().apply {
        color = context.getColor(R.color.composition_line)
        strokeWidth = 2f
        style = Paint.Style.STROKE
        isAntiAlias = true
        pathEffect = DashPathEffect(floatArrayOf(10f, 10f), 0f)
    }

    private val highlightPaint = Paint().apply {
        color = context.getColor(R.color.composition_highlight)
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private val guideTextPaint = Paint().apply {
        color = context.getColor(R.color.white)
        textSize = 40f
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
        setShadowLayer(4f, 2f, 2f, 0x80000000.toInt())
    }

    // ★ 预分配的绘制缓冲（2026-09-23 体检 🟠-10）：
    //   原先 onDraw 里**每帧**都 `RectF(...)` + `Paint()`，而 Paint 含 native 对象、创建代价高，
    //   每帧分配会加剧 GC 抖动，取景画面偶发掉帧（lint 的 DrawAllocation 也点名了这里）。
    //   改成字段复用 —— onDraw 里只 set 值，不再新建。
    private val guideTextBgRect = RectF()
    private val guideTextBgPaint = Paint().apply {
        color = 0x80000000.toInt()
        isAntiAlias = true
    }

    private val tipTextPaint = Paint().apply {
        color = context.getColor(R.color.white_70)
        textSize = 30f
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
        setShadowLayer(3f, 1f, 1f, 0x80000000.toInt())
    }

    private val arrowPaint = Paint().apply {
        color = context.getColor(R.color.composition_guide_arrow)
        strokeWidth = 3f
        style = Paint.Style.STROKE
        isAntiAlias = true
        strokeCap = Paint.Cap.ROUND
    }

    private val arrowHeadPaint = Paint().apply {
        color = context.getColor(R.color.composition_guide_arrow)
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    // ★ 白点（当前主体位置，Mola 式引导）
    private val currentDotPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        isAntiAlias = true
        setShadowLayer(8f, 0f, 0f, 0x80000000.toInt())
    }

    // ★ 目标圆圈（未对齐，琥珀黄）
    private val targetRingIdlePaint = Paint().apply {
        color = COLOR_FRAME_IDLE
        strokeWidth = 5f
        style = Paint.Style.STROKE
        isAntiAlias = true
    }

    // ★ 目标圆圈（对齐，绿色）
    private val targetRingAlignedPaint = Paint().apply {
        color = COLOR_FRAME_ALIGNED
        strokeWidth = 5f
        style = Paint.Style.STROKE
        isAntiAlias = true
    }

    // ★ 圆圈内半透明填充（对齐时，绿色）
    private val targetRingFillPaint = Paint().apply {
        color = COLOR_FRAME_ALIGNED_FILL
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    // ★ 白点→圆圈的引导连线（虚线，颜色随对齐切换）
    private val guideLinkPaint = Paint().apply {
        color = COLOR_FRAME_IDLE
        strokeWidth = 3f
        style = Paint.Style.STROKE
        isAntiAlias = true
        pathEffect = DashPathEffect(floatArrayOf(12f, 10f), 0f)
    }

    /** ★ 水平校正条（2026-09-30）：摆正变绿、歪了琥珀黄 */
    private val levelLinePaint = Paint().apply {
        color = COLOR_FRAME_IDLE
        strokeWidth = 3f
        style = Paint.Style.STROKE
        isAntiAlias = true
    }

    /**
     * ★ 推荐取景框（2026-09-30，对齐 Doka/Mola「圈出最好拍的那一块」）。
     * 比主体略大，表示"该拍的范围"；对齐后变绿。
     */
    private val framingBoxPaint = Paint().apply {
        color = COLOR_FRAME_IDLE
        strokeWidth = 4f
        style = Paint.Style.STROKE
        isAntiAlias = true
        pathEffect = DashPathEffect(floatArrayOf(18f, 12f), 0f)
    }

    // ===== ★ 顶部对准提示（2026-10-03，对标 Doka「请对准彩色圆环」）=====

    /** 顶部提示文案（null = 不显示）；由上层按对准状态设置 */
    private var topHintText: String? = null

    private val topHintTextPaint = Paint().apply {
        color = context.getColor(R.color.white)
        textSize = 38f
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }

    /** 顶部提示的胶囊底（深色半透明，保证亮背景下也读得清） */
    private val topHintBgPaint = Paint().apply {
        color = 0xB3000000.toInt()
        isAntiAlias = true
    }

    /** 顶部提示胶囊的复用矩形（onDraw 内不分配对象） */
    private val topHintRect = RectF()

    // ===== ★ 智能自动取景的裁切窗（2026-10-04）=====

    /** 裁切窗边框（亮青色虚线，与"白点圆圈"的黄色区分开，表达"相机选的"） */
    private val smartFramerStrokePaint = Paint().apply {
        color = COLOR_SMART_FRAMER
        strokeWidth = 5f
        style = Paint.Style.STROKE
        isAntiAlias = true
        pathEffect = DashPathEffect(floatArrayOf(22f, 14f), 0f)
    }

    /**
     * 窗**外**的压暗遮罩（★ 这是本功能的关键视觉：窗外压暗 = "相机只要这一块"）。
     *
     * 用"四条边"的方式压暗而不是"整屏铺一层再挖洞"：后者要用
     * [android.graphics.PorterDuff] 挖洞，多一次图层合成，且部分机型上挖洞效果不稳。
     * 四条矩形相加完全等价，且都是纯色填充 —— 最省。
     */
    private val smartFramerScrimPaint = Paint().apply {
        color = 0x8C000000.toInt()
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    /** 裁切窗与压暗条复用的矩形（onDraw 内不分配对象） */
    private val smartFramerRect = RectF()

    /**
     * ★ 对准成功脉冲（2026-10-03）：0~1 的进度，1 = 刚对准那一刻。
     *
     * 用一圈从圆圈边缘向外扩散的描边表达"锁定成功"，比单纯变色更有"咔嚓"的确认感
     * （Doka 在套准时也有一圈扫过的反馈）。
     */
    private var alignPulseProgress = 1f
    private var alignPulseAnimator: ValueAnimator? = null

    /** 脉冲描边的画笔（透明度随进度衰减） */
    private val alignPulsePaint = Paint().apply {
        color = COLOR_FRAME_ALIGNED
        strokeWidth = 5f
        style = Paint.Style.STROKE
        isAntiAlias = true
    }

    /** 推荐取景框的复用矩形（onDraw 内不分配对象，2026-09-30） */
    private val framingBoxRect = RectF()

    private val arrowPath = Path()

    /**
     * 尺寸变化时记录一次。
     * 注意：只在布局变化时记录，不在 onDraw 内打日志 —— onDraw 每帧都会被调用，
     * 在其中输出日志会严重刷屏并拖慢渲染。
     */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        Log.d(TAG, "构图层尺寸变化: ${oldw}x$oldh → ${w}x$h, 当前构图=${compositionType.displayName}")
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!isVisible) return

        val w = width.toFloat()
        val h = height.toFloat()

        when (compositionType) {
            CompositionType.RULE_OF_THIRDS -> drawRuleOfThirds(canvas, w, h)
            CompositionType.GOLDEN_RATIO -> drawGoldenRatio(canvas, w, h)
            CompositionType.LEADING_LINES -> drawLeadingLines(canvas, w, h)
            CompositionType.GRID -> drawGrid(canvas, w, h)
            CompositionType.DIAGONAL -> drawDiagonal(canvas, w, h)
            CompositionType.SYMMETRY -> drawSymmetry(canvas, w, h)
            CompositionType.FRAME_IN_FRAME -> drawFrameInFrame(canvas, w, h)
            CompositionType.CENTER -> drawCenter(canvas, w, h)
            CompositionType.S_CURVE -> drawSCurve(canvas, w, h)
            CompositionType.TRIANGLE -> drawTriangle(canvas, w, h)
            CompositionType.NEGATIVE_SPACE -> drawNegativeSpace(canvas, w, h)
            CompositionType.NONE -> {}
        }

        if (showArrow) {
            drawGuideArrow(canvas, arrowStartX, arrowStartY, arrowEndX, arrowEndY)
        }

        // ★ 智能自动取景的裁切窗（2026-10-04）：画在构图线之上、白点圆圈**之下** ——
        //   它是"背景信息"（相机打算怎么裁），不该盖住用户正在对准的圆圈。
        smartFramerWindow?.let { win ->
            drawSmartFramerWindow(canvas, win, w, h)
        }

        // ★ Mola 式「白点套圆圈」引导（2026-09-25）：在构图线之上绘制
        targetBox?.let { target ->
            drawGuideTarget(canvas, target, w, h)
        }

        // ★ 水平校正条（2026-09-30）：画在构图线之上、提示文字之下
        if (levelVisible) {
            drawLevelIndicator(canvas, w, h)
        }

        // ★ 顶部对准提示（2026-10-03，对标 Doka）：
        //   画在构图提示文字**之前**，固定在画面顶部 —— 它是一句"操作指令"（请对准圆环），
        //   不随底部安全区移动，位置稳定才容易被扫到。
        topHintText?.let { text ->
            val cx = w / 2f
            val cy = h * TOP_HINT_RATIO
            val half = topHintTextPaint.measureText(text) / 2 + 24f
            val halfH = 30f
            topHintRect.set(cx - half, cy - halfH, cx + half, cy + halfH)
            canvas.drawRoundRect(topHintRect, halfH, halfH, topHintBgPaint)
            canvas.drawText(text, cx, cy + 13f, topHintTextPaint)
        }

        // ★ 场景构图建议文字已移出本层（2026-10-03）：
        //   原来这里画两行（主提示 guideText + 副提示 tipText），锚在 h * bottomSafeRatio。
        //   但底部改版后新增了「两行卡片」（MainActivity.tvGuide），两者**位置重叠** ——
        //   真机实测卡片区间 y=[1710,1884]，而主提示画在 1748~1796、副提示 1836 附近，
        //   正好糊成一团（老表截图确认）。
        //   → 决策：**底部只留一处说话**。场景建议改由 MainActivity 走同一张卡片渲染
        //     （guideText→动作行、tip→说明行，结构天然同构）。
        //   ★ 保留 setGuideInfo 方法本身（外部调用点不必改），但本层不再绘制。
    }

    // ===== 12种构图绘制 =====

    /** 三分法/九宫格 */
    private fun drawRuleOfThirds(canvas: Canvas, w: Float, h: Float) {
        val tw = w / 3; val th = h / 3
        canvas.drawLine(tw, 0f, tw, h, linePaint)
        canvas.drawLine(tw * 2, 0f, tw * 2, h, linePaint)
        canvas.drawLine(0f, th, w, th, linePaint)
        canvas.drawLine(0f, th * 2, w, th * 2, linePaint)
        listOf(tw to th, tw * 2 to th, tw to th * 2, tw * 2 to th * 2).forEach { (x, y) ->
            canvas.drawCircle(x, y, 8f, highlightPaint)
        }
    }

    /** 黄金分割 */
    private fun drawGoldenRatio(canvas: Canvas, w: Float, h: Float) {
        val r = 1.618f; val gw = w / r; val gh = h / r
        canvas.drawLine(gw, 0f, gw, h, dashLinePaint)
        canvas.drawLine(w - gw, 0f, w - gw, h, dashLinePaint)
        canvas.drawLine(0f, gh, w, gh, dashLinePaint)
        canvas.drawLine(0f, h - gh, w, h - gh, dashLinePaint)
        listOf(gw to gh, w - gw to gh, gw to h - gh, w - gw to h - gh).forEach { (x, y) ->
            canvas.drawCircle(x, y, 10f, highlightPaint)
        }
    }

    /** 引导线（四角汇聚到中心） */
    private fun drawLeadingLines(canvas: Canvas, w: Float, h: Float) {
        val cx = w / 2; val cy = h / 2
        canvas.drawLine(0f, h, cx, cy, linePaint)
        canvas.drawLine(w, h, cx, cy, linePaint)
        canvas.drawLine(0f, 0f, cx, cy, linePaint)
        canvas.drawLine(w, 0f, cx, cy, linePaint)
        canvas.drawCircle(cx, cy, 12f, highlightPaint)
    }

    /** 九宫格（4x4网格） */
    private fun drawGrid(canvas: Canvas, w: Float, h: Float) {
        val n = 4; val cw = w / n; val ch = h / n
        for (i in 1 until n) {
            canvas.drawLine(cw * i, 0f, cw * i, h, linePaint)
            canvas.drawLine(0f, ch * i, w, ch * i, linePaint)
        }
    }

    /** 对角线构图 */
    private fun drawDiagonal(canvas: Canvas, w: Float, h: Float) {
        canvas.drawLine(0f, 0f, w, h, linePaint)
        canvas.drawLine(w, 0f, 0f, h, linePaint)
        // 交叉点
        canvas.drawCircle(w / 2, h / 2, 10f, highlightPaint)
        // 对角区域提示
        val zonePaint = Paint().apply { color = 0x20FFFFFF; isAntiAlias = true; style = Paint.Style.FILL }
        val path = Path()
        path.moveTo(0f, 0f); path.lineTo(w / 2, 0f); path.lineTo(0f, h / 2); path.close()
        canvas.drawPath(path, zonePaint)
        val path2 = Path()
        path2.moveTo(w, h); path2.lineTo(w / 2, h); path2.lineTo(w, h / 2); path2.close()
        canvas.drawPath(path2, zonePaint)
    }

    /** 对称构图 */
    private fun drawSymmetry(canvas: Canvas, w: Float, h: Float) {
        // 中轴线
        canvas.drawLine(w / 2, 0f, w / 2, h, linePaint)
        // 中横线
        canvas.drawLine(0f, h / 2, w, h / 2, linePaint)
        // 对称区域标记
        val symPaint = Paint().apply { color = 0x15FFFFFF; isAntiAlias = true; style = Paint.Style.FILL }
        canvas.drawRect(0f, 0f, w / 2, h, symPaint)
        // 对称箭头
        val arrowSize = 30f
        // 左箭头
        canvas.drawLine(w / 2 - arrowSize, h / 2, w / 2 - 8f, h / 2, arrowPaint)
        // 右箭头
        canvas.drawLine(w / 2 + arrowSize, h / 2, w / 2 + 8f, h / 2, arrowPaint)
    }

    /** 框架构图（内框） */
    private fun drawFrameInFrame(canvas: Canvas, w: Float, h: Float) {
        val margin = 0.12f
        val left = w * margin; val top = h * margin
        val right = w * (1 - margin); val bottom = h * (1 - margin)
        // 外框（虚线）
        canvas.drawRect(left, top, right, bottom, dashLinePaint)
        // 内框（实线）
        val innerMargin = 0.25f
        val il = w * innerMargin; val it = h * innerMargin
        val ir = w * (1 - innerMargin); val ib = h * (1 - innerMargin)
        canvas.drawRect(il, it, ir, ib, linePaint)
        // 连接角
        canvas.drawLine(left, top, il, it, linePaint)
        canvas.drawLine(right, top, ir, it, linePaint)
        canvas.drawLine(left, bottom, il, ib, linePaint)
        canvas.drawLine(right, bottom, ir, ib, linePaint)
    }

    /** 中心构图 */
    private fun drawCenter(canvas: Canvas, w: Float, h: Float) {
        val cx = w / 2; val cy = h / 2
        // 十字准星
        canvas.drawLine(cx - 40, cy, cx + 40, cy, linePaint)
        canvas.drawLine(cx, cy - 40, cx, cy + 40, linePaint)
        // 中心圆
        canvas.drawCircle(cx, cy, 30f, linePaint)
        canvas.drawCircle(cx, cy, 60f, dashLinePaint)
        // 中心点
        canvas.drawCircle(cx, cy, 6f, highlightPaint)
    }

    /** S曲线构图 */
    private fun drawSCurve(canvas: Canvas, w: Float, h: Float) {
        val path = Path()
        path.moveTo(0f, h * 0.8f)
        path.cubicTo(w * 0.3f, h * 0.6f, w * 0.7f, h * 0.4f, w, h * 0.2f)
        canvas.drawPath(path, linePaint)
        // 辅助虚线
        val dashPath = Path()
        dashPath.moveTo(0f, h * 0.85f)
        dashPath.cubicTo(w * 0.3f, h * 0.65f, w * 0.7f, h * 0.45f, w, h * 0.25f)
        canvas.drawPath(dashPath, dashLinePaint)
        // 起止点
        canvas.drawCircle(0f, h * 0.8f, 8f, highlightPaint)
        canvas.drawCircle(w, h * 0.2f, 8f, highlightPaint)
    }

    /** 三角形构图 */
    private fun drawTriangle(canvas: Canvas, w: Float, h: Float) {
        val path = Path()
        path.moveTo(w / 2, h * 0.15f)
        path.lineTo(w * 0.1f, h * 0.85f)
        path.lineTo(w * 0.9f, h * 0.85f)
        path.close()
        canvas.drawPath(path, linePaint)
        // 顶点高亮
        canvas.drawCircle(w / 2, h * 0.15f, 8f, highlightPaint)
        canvas.drawCircle(w * 0.1f, h * 0.85f, 8f, highlightPaint)
        canvas.drawCircle(w * 0.9f, h * 0.85f, 8f, highlightPaint)
    }

    /** 留白构图 */
    private fun drawNegativeSpace(canvas: Canvas, w: Float, h: Float) {
        // 主体区域（小矩形）
        val subjectArea = RectF(w * 0.6f, h * 0.55f, w * 0.9f, h * 0.85f)
        canvas.drawRect(subjectArea, linePaint)
        canvas.drawCircle(subjectArea.centerX(), subjectArea.centerY(), 8f, highlightPaint)
        // 留白区域标记
        val spacePaint = Paint().apply { color = 0x10FFFFFF; isAntiAlias = true; style = Paint.Style.FILL }
        val spacePath = Path()
        spacePath.addRect(RectF(0f, 0f, w, h), Path.Direction.CW)
        spacePath.addRect(subjectArea, Path.Direction.CCW)
        canvas.drawPath(spacePath, spacePaint)
        // 箭头指向主体
        drawGuideArrow(canvas, w * 0.2f, h * 0.3f, subjectArea.centerX(), subjectArea.centerY())
    }

    // ===== 辅助绘制 =====

    private fun drawGuideArrow(canvas: Canvas, sx: Float, sy: Float, ex: Float, ey: Float) {
        arrowPath.reset()
        arrowPath.moveTo(sx, sy)
        arrowPath.lineTo(ex, ey)
        canvas.drawPath(arrowPath, arrowPaint)

        val angle = Math.atan2((ey - sy).toDouble(), (ex - sx).toDouble())
        val arrowSize = 24f; val arrowAngle = Math.PI / 6
        val ax1 = ex - arrowSize * Math.cos(angle - arrowAngle).toFloat()
        val ay1 = ey - arrowSize * Math.sin(angle - arrowAngle).toFloat()
        val ax2 = ex - arrowSize * Math.cos(angle + arrowAngle).toFloat()
        val ay2 = ey - arrowSize * Math.sin(angle + arrowAngle).toFloat()

        val headPath = Path()
        headPath.moveTo(ex, ey); headPath.lineTo(ax1, ay1); headPath.lineTo(ax2, ay2); headPath.close()
        canvas.drawPath(headPath, arrowHeadPaint)
    }

    /**
     * 绘制 Mola 式「白点套圆圈」引导（2026-09-25）。
     *
     * [target] 是推荐目标框（归一化），其中心即目标圆圈；
     * [currentBox]（可为 null）是当前主体框，其中心即白点。
     * 白点与圆圈之间画一条虚线连线；对齐（[guideFrameAligned]）时连线/圆圈变绿。
     */
    private fun drawGuideTarget(canvas: Canvas, target: SubjectBox, w: Float, h: Float) {
        val tx = target.centerX * w
        val ty = target.centerY * h
        // ★★ 圆圈半径 = 短边的 10%，**与 TargetAlignAdvisor.ENTER_RADIUS 严格对应**（2026-10-04）。
        //   原来只有 5%，而"算对准"的门槛也是 5% —— 等于要求用户把点**精确**送进一个小圈里。
        //   真机录像实测：老表只差约 29px 就没够着，自动拉近一次都没触发。
        //   现在把圆圈放大到与判定门槛同值：**"点落进圆圈"就是"已对准"**，
        //   用户看到的就是判定本身，不再有"看不见的隐藏门槛"。
        val ringR = minOf(w, h) * ALIGN_RING_RATIO
        val dotR = minOf(w, h) * 0.018f

        // ★ 推荐取景框（2026-09-30）：圈出"该拍的那一块"。
        //   尺寸 = 主体框 × 1.5（留出呼吸空间），并夹到画面 90% 以内避免超出屏幕。
        val boxW = (target.width * w * 1.5f).coerceAtMost(w * 0.9f)
        val boxH = (target.height * h * 1.5f).coerceAtMost(h * 0.9f)
        framingBoxPaint.color = if (guideFrameAligned) COLOR_FRAME_ALIGNED else COLOR_FRAME_IDLE
        framingBoxRect.set(tx - boxW / 2f, ty - boxH / 2f, tx + boxW / 2f, ty + boxH / 2f)
        canvas.drawRect(framingBoxRect, framingBoxPaint)

        val cur = currentBox
        if (cur != null) {
            val cx = cur.centerX * w
            val cy = cur.centerY * h
            guideLinkPaint.color = if (guideFrameAligned) COLOR_FRAME_ALIGNED else COLOR_FRAME_IDLE
            canvas.drawLine(cx, cy, tx, ty, guideLinkPaint)
            canvas.drawCircle(cx, cy, dotR, currentDotPaint)
        }

        if (guideFrameAligned) {
            canvas.drawCircle(tx, ty, ringR, targetRingFillPaint)
            canvas.drawCircle(tx, ty, ringR, targetRingAlignedPaint)
        } else {
            canvas.drawCircle(tx, ty, ringR, targetRingIdlePaint)
        }

        // ★ 对准成功脉冲（2026-10-03）：一圈从圆圈边缘向外扩散并淡出的描边。
        //   alignPulseProgress 从 0 → 1；半径随之从 ringR 扩到 ringR × 1.9，透明度 255 → 0。
        if (alignPulseProgress < 1f) {
            val p = alignPulseProgress.coerceIn(0f, 1f)
            alignPulsePaint.alpha = ((1f - p) * 220f).toInt().coerceIn(0, 255)
            alignPulsePaint.strokeWidth = 5f * (1f - p * 0.5f)
            canvas.drawCircle(tx, ty, ringR * (1f + p * 0.9f), alignPulsePaint)
        }
    }

    /**
     * 设置智能自动取景的裁切窗（2026-10-04，★ 主线程）。
     *
     * @param window 归一化裁切窗；null = 无建议（撤掉压暗与边框，恢复全屏视野）
     */
    fun setSmartFramerWindow(window: SmartFramer.Window?) {
        val box = window?.let { SubjectBox(it.left, it.top, it.right, it.bottom) }
        if (smartFramerWindow == box) return
        Log.d(
            TAG,
            "自动取景窗更新: " + (box?.let {
                "[${"%.2f".format(it.left)},${"%.2f".format(it.top)}," +
                        "${"%.2f".format(it.right)},${"%.2f".format(it.bottom)}]"
            } ?: "(撤销)")
        )
        smartFramerWindow = box
        invalidate()
    }

    /**
     * 绘制智能自动取景的裁切窗（2026-10-04，对标 Doka「AI 自动选取最佳区域」）。
     *
     * 两件事同时做，缺一不可：
     * ① **窗外压暗** —— 这是本功能的核心表达。只画个框的话，用户对"相机要裁到哪"没有实感；
     *    窗外压暗之后一眼就懂"相机只要这一块，其它都会被裁掉"。
     * ② **青色虚线边框** —— 明确边界位置，且与"白点圆圈"的黄色语言区分开。
     *
     * ★ 压暗用四条矩形拼（上/下/左/右）而不是"整屏铺一层 + 挖洞"：
     *   挖洞要走 [android.graphics.PorterDuff] 的图层合成，多一次全屏合成开销，
     *   且部分机型上 `XOR` / `CLEAR` 的效果会因硬件加速路径不同而不一致。
     *   四矩形是纯色填充，等价且最省（本项目上过"每帧开销"的当，见易错点）。
     */
    private fun drawSmartFramerWindow(canvas: Canvas, win: SubjectBox, w: Float, h: Float) {
        // 归一化 → 像素
        val left = (win.left * w).coerceIn(0f, w)
        val top = (win.top * h).coerceIn(0f, h)
        val right = (win.right * w).coerceIn(0f, w)
        val bottom = (win.bottom * h).coerceIn(0f, h)
        if (right <= left || bottom <= top) return

        // ① 窗外压暗：上、下、左、右四条。★ 四条都画，窗贴边时对应条宽度为 0，天然不出问题。
        if (top > 0f) {
            smartFramerRect.set(0f, 0f, w, top)
            canvas.drawRect(smartFramerRect, smartFramerScrimPaint)
        }
        if (bottom < h) {
            smartFramerRect.set(0f, bottom, w, h)
            canvas.drawRect(smartFramerRect, smartFramerScrimPaint)
        }
        if (left > 0f) {
            smartFramerRect.set(0f, top, left, bottom)
            canvas.drawRect(smartFramerRect, smartFramerScrimPaint)
        }
        if (right < w) {
            smartFramerRect.set(right, top, w, bottom)
            canvas.drawRect(smartFramerRect, smartFramerScrimPaint)
        }

        // ② 边框
        smartFramerRect.set(left, top, right, bottom)
        canvas.drawRect(smartFramerRect, smartFramerStrokePaint)
    }

    /**
     * 绘制水平校正条（2026-09-30，对齐 Doka/Mola）。
     *
     * 线表示「世界水平方向」在屏幕上的呈现：手机倾斜 [levelRollDeg] 时线跟着倾斜；
     * 摆正（|roll| ≤ [LEVEL_TOLERANCE_DEG]）时线变绿，提示可以按快门。
     * 两端各画一段**垂直短线**，摆正时它们呈竖直 —— 便于判断"是不是真的平了"。
     */
    private fun drawLevelIndicator(canvas: Canvas, w: Float, h: Float) {
        val cx = w / 2f
        val cy = h / 2f
        val halfLen = w * 0.28f
        val rad = Math.toRadians(levelRollDeg.toDouble())
        val cosR = cos(rad).toFloat()
        val sinR = sin(rad).toFloat()
        val dx = halfLen * cosR
        val dy = halfLen * sinR

        levelLinePaint.color =
            if (abs(levelRollDeg) <= LEVEL_TOLERANCE_DEG) COLOR_FRAME_ALIGNED else COLOR_FRAME_IDLE

        // 主线（世界水平方向）
        canvas.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, levelLinePaint)

        // 两端垂直短线
        val ndx = -sinR * 14f
        val ndy = cosR * 14f
        canvas.drawLine(cx - dx - ndx, cy - dy - ndy, cx - dx + ndx, cy - dy + ndy, levelLinePaint)
        canvas.drawLine(cx + dx - ndx, cy + dy - ndy, cx + dx + ndx, cy + dy + ndy, levelLinePaint)
    }

    // ===== 公开方法 =====

    fun toggleVisibility() {
        isVisible = !isVisible
        Log.d(TAG, "构图层可见性切换: isVisible=$isVisible")
        invalidate()
    }

    fun setCompositionType(type: CompositionType) {
        if (compositionType == type) return
        Log.i(TAG, "构图类型切换: ${compositionType.displayName} → ${type.displayName}")
        compositionType = type
        invalidate()
    }

    fun getCompositionType(): CompositionType = compositionType

    fun setGuideInfo(text: String?, tip: String?) {
        if (guideText == text && tipText == tip) return
        Log.d(TAG, "构图引导文案更新: 主=\"${text ?: ""}\", 副=\"${tip ?: ""}\"")
        guideText = text
        tipText = tip
        invalidate()
    }

    fun setGuideArrow(startX: Float, startY: Float, endX: Float, endY: Float) {
        arrowStartX = startX; arrowStartY = startY; arrowEndX = endX; arrowEndY = endY
        showArrow = true
        Log.d(TAG, "显示引导箭头: ($startX, $startY) → ($endX, $endY)")
        invalidate()
    }

    fun hideGuideArrow() {
        if (!showArrow) return
        Log.d(TAG, "隐藏引导箭头")
        showArrow = false
        invalidate()
    }

    /**
     * 设置 Mola 式引导目标（2026-09-25）。
     *
     * @param current 当前主体框（归一化，白点）；null 表示当前无主体（只画圆圈不画白点）
     * @param target  推荐目标框（归一化，圆圈）；null 表示隐藏引导
     * @param aligned 是否已对齐（对齐后圆圈/连线变绿并启动呼吸动画）
     */
    fun setGuideTarget(current: SubjectBox?, target: SubjectBox?, aligned: Boolean) {
        if (currentBox == current && targetBox == target && guideFrameAligned == aligned) return
        currentBox = current
        targetBox = target
        val alignmentChanged = guideFrameAligned != aligned
        guideFrameAligned = aligned
        // ★ 节流（2026-10-06）：调用方跑在 60fps 显示层上，不能每次变化都打日志。
        //   对齐状态的**跳变**必须立刻可见（那是关键里程碑），位置微动则按 800ms 采样。
        val now = SystemClock.elapsedRealtime()
        if (alignmentChanged || now - lastGuideLogAtMs >= GUIDE_LOG_THROTTLE_MS) {
            lastGuideLogAtMs = now
            Log.d(TAG, "引导目标更新: 当前=$current, 目标=$target, 对齐=$aligned")
        }
        if (alignmentChanged) {
            updateBreatheAnimation(aligned)
        }
        invalidate()
    }

    /** 对齐状态变化时启动/停止呼吸动画（绿色 alpha 轻微往复，表达"已锁定"的生命感）。 */
    private fun updateBreatheAnimation(aligned: Boolean) {
        breatheAnimator?.cancel()
        breatheAnimator = null
        if (!aligned) {
            // 恢复满不透明度，避免残留动画时的半透明
            targetRingAlignedPaint.alpha = 255
            targetRingFillPaint.alpha = 255
            return
        }
        // ★ 已从窗口移除时不再启动（2026-09-23 体检 🟠-7）：
        //   [onDetachedFromWindow] 是**唯一**的取消点，一旦它执行过，之后再启动的动画就没人能取消 ——
        //   一个 repeatCount = INFINITE 的 ValueAnimator 会一直跑下去（每秒 60 次 invalidate，
        //   并强引用持有本 View → View 持有 Activity binding → 页面无法回收）。
        //   触发路径：分析线程在页面销毁之后才被主线程执行的那一帧仍会走到这里。
        if (!isAttachedToWindow) {
            Log.d(TAG, "已脱离窗口，跳过呼吸动画启动")
            return
        }
        breatheAnimator = ValueAnimator.ofFloat(0.7f, 1.0f).apply {
            duration = 900L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val a = (anim.animatedValue as Float * 255f).toInt()
                targetRingAlignedPaint.alpha = a
                targetRingFillPaint.alpha = (a * 0.6f).toInt()
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        // View 从窗口移除时停掉动画，避免泄漏
        breatheAnimator?.cancel()
        breatheAnimator = null
        alignPulseAnimator?.cancel()
        alignPulseAnimator = null
    }

    /**
     * 设置顶部对准提示文字（2026-10-03，对标 Doka「请对准彩色圆环」）。
     *
     * @param text 提示文案；null 表示隐藏（例如未检测到主体时不该催用户对准）
     */
    fun setTopHint(text: String?) {
        if (topHintText == text) return
        Log.d(TAG, "顶部对准提示: ${text ?: "(隐藏)"}")
        topHintText = text
        invalidate()
    }

    /**
     * 触发一次「对准成功」脉冲反馈（2026-10-03）。
     *
     * 只在状态**由未对准变为已对准**的那一刻调用（由上层判断，不要每帧调用，
     * 否则会变成持续闪烁）。
     */
    fun playAlignPulse() {
        // ★ 已脱离窗口时不启动动画（同呼吸动画的教训：唯一取消点已过，动画将无人能停）
        if (!isAttachedToWindow) {
            Log.d(TAG, "已脱离窗口，跳过对准脉冲")
            return
        }
        alignPulseAnimator?.cancel()
        alignPulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ALIGN_PULSE_DURATION_MS
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                alignPulseProgress = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
        Log.d(TAG, "播放对准成功脉冲")
    }

    /**
     * 设置水平校正条（★ 主线程，数据来自 [com.zhimei.camera.ai.level.LevelMonitor]）。
     *
     * @param rollDeg 手机绕镜头光轴的倾斜角（度）
     * @param visible false = 俯仰过大（读数不可靠）→ 隐藏水平条
     */
    fun setLevel(rollDeg: Float, visible: Boolean) {
        if (levelVisible == visible && abs(levelRollDeg - rollDeg) < 0.1f) return
        levelRollDeg = rollDeg
        levelVisible = visible
        invalidate()
    }

    /**
     * 底部面板（滤镜条）是否展开 —— 展开时把构图提示文字上移一档。
     *
     * 2026-09-30 真机截图发现：提示文字原先锚定 h×0.75，而滤镜条（条目 + 强度行）
     * 正好在同一横带，两者叠在一起互相看不清。上移到 [BOTTOM_SAFE_RATIO_PANEL] 后错开。
     */
    fun setBottomPanelOpen(open: Boolean) {
        val ratio = if (open) BOTTOM_SAFE_RATIO_PANEL else BOTTOM_SAFE_RATIO
        if (bottomSafeRatio == ratio) return
        bottomSafeRatio = ratio
        Log.d(TAG, "底部面板${if (open) "展开" else "收起"}，提示文字锚定比例 → $ratio")
        invalidate()
    }

    fun setVisible(visible: Boolean) {
        if (isVisible == visible) return
        Log.d(TAG, "构图层可见性设置: $isVisible → $visible")
        isVisible = visible
        invalidate()
    }
}
