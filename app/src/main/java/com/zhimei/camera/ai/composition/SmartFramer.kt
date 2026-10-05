package com.zhimei.camera.ai.composition

import com.zhimei.camera.ai.composition.GeometryRules.Point
import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 智能自动取景 —— 「相机自己决定该拉近多少」（2026-10-04）。
 *
 * ## 它解决什么
 * 老表要 Doka 式的 **AI 自动取景**：给相机一幅画面，它自己判断哪里最好看，
 * 然后**自动裁切 + 拉近**把那一块变成主体，用户什么都不用做。
 *
 * ## ★★ 为什么是"只有变焦、没有位移"（本类最重要的一条约束）
 * 本 App 唯一能驱动画面的手段是 [androidx.camera.core.CameraControl.setZoomRatio]，
 * 而**相机变焦永远是"以画面中心为基准放大"** —— 没有任何 API 能把画面平移。
 * 这一条直接决定了算法形态：
 *
 * - 如果按"在画面里滑动找一块最好的窗、然后按窗宽算倍数"来做，**是错的**：
 *   窗在左边、我们却只能居中放大 → 实际看到的根本不是那块窗，甚至可能把主体挤出画面
 *   （违反项目铁律「绝不把主体裁掉」，也违反「给不出靠谱结果时什么都不做优于给个错的」）。
 * - 所以候选窗**只能是居中的**：放大 z 倍后，实际可见区域就是画面正中央的 1/z
 *   （归一化坐标下宽高各 1/z，因为归一化把两轴按同一比例缩放）。
 *
 * 于是"选最好的一块"在本工程里 = **选一个恰到好处的放大倍数**：
 * 倍数太小 → 主体还是个小点；倍数太大 → 主体被切掉或撑满。
 * 主体的**位置**不归本类管 —— 位置偏了是「请对准圆环 / 向左移动」那套引导的职责
 * （见 [TargetAlignAdvisor] / [ShiftAdvisor]）。本类只回答"该推多近"。
 *
 * ## 算法（可单测的纯函数）
 * 1. **枚举放大档** [ZOOM_STEPS]（1.0 = 不裁切）。
 * 2. 每个档位算出**居中可见窗** [visibleWindow]，先过**安全闸**：主体必须完整落在窗内
 *    且不贴边（[EDGE_MARGIN]），否则这一档直接淘汰（放大就会切到主体）。
 * 3. 过闸的档位打分（[scoreWindow]）：主体完整度（越居中越好）+ 窗内占比是否合适 + 信息量。
 * 4. **保守决策**（[plan]）：最佳档必须比"不裁切"基线高出 [ACT_MARGIN] 才动手；
 *    否则返回 [Plan.IDLE]（什么都不做优于给个错的 —— 项目铁律）。
 *
 * ## 与 [FrameRecommender] / [AutoZoomController] 的分工（三者别混）
 * - [FrameRecommender]：主体不动，算"主体该落在哪个构图点"，画虚线框**让用户自己移手机**；
 * - [AutoZoomController]：**用户先把主体对准圆环**，相机才逐级帮忙推近（人是发起者）；
 * - 本类：**不需要用户做任何事**，画面里有主体就自己判断该推多近（相机是发起者）。
 *
 * ## 日志约定
 * 纯函数**不打日志**（会被每帧调用）。上层在真正下发变焦时记里程碑日志。
 */
object SmartFramer {

    /**
     * 候选放大档（变焦倍数）。
     *
     * `1.0` 表示不裁切（整个画面）。★ 上限刻意只到 2.5：
     * 数码裁切倍数越高画质崩得越快，超过 2.5× 即使在 4K 传感器上也会明显糊，
     * 不适合"自动"替用户做 —— 想要更大倍数应由用户手动捏合（那是他的选择）。
     */
    val ZOOM_STEPS = floatArrayOf(1.0f, 1.4f, 1.8f, 2.2f, 2.5f)

    /** 主体落入窗内的权重（最高 —— 自动取景的第一要务是"别把主体裁掉"） */
    const val WEIGHT_CONTAIN = 0.55f

    /** 主体在窗内占比是否合适的权重 */
    const val WEIGHT_RATIO = 0.25f

    /** 窗内信息量（清晰度代理）的权重 */
    const val WEIGHT_DETAIL = 0.20f

    /** 主体在窗内占比的理想区间 */
    const val RATIO_IDEAL_LOW = 0.20f
    const val RATIO_IDEAL_HIGH = 0.60f

    /**
     * ★★ 安全闸边距：主体必须完整落在可见窗内，且离窗边至少留这么多（归一化，占整幅画面）。
     *
     * 为什么必须有这一条：放大是**居中**的，主体一旦超出可见窗就会被**切掉**。
     * 留 2% 边距是为了"主体不贴边"——贴边在观感上等于被裁，用户会以为拍坏了。
     * 这一条让"主体偏在画面边上"时本类自动什么都不做（位置问题交给引导去催用户移动）。
     */
    const val EDGE_MARGIN = 0.02f

    /**
     * 动手门槛：最佳档必须比"不裁切"基线高出这么多分才自动拉近。
     *
     * ★ 这是"保守"的核心：画面本来就挺好时（主体已经够大、构图已正），
     *   拉近带来的提升很小 → 分差不到门槛 → **什么都不做**。
     *   宁可不动，也不要为了"显得智能"而每次都推一下。
     */
    const val ACT_MARGIN = 0.08f

    /** 拿不到清晰度时的中性值（不奖不罚，让其它两项决定） */
    const val NEUTRAL_DETAIL = 0.5f

    /**
     * 一个可见区域（归一化坐标，0~1）。
     *
     * 本类的窗**永远是居中的**（见类注释：变焦只能居中放大），
     * 但仍保留完整的四边字段，方便与 [SubjectBox] / 构图层直接对接。
     */
    data class Window(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
        val centerX: Float get() = (left + right) / 2f
        val centerY: Float get() = (top + bottom) / 2f
        val center: Point get() = Point(centerX, centerY)

        /** 本窗对应的变焦倍数（窗越小 → 倍数越大）。 */
        val zoomRatio: Float get() = if (width <= 0f) 1f else 1f / width
    }

    /**
     * 一次自动取景决策。
     *
     * @param window   建议生效后的可见窗（null = 不动）
     * @param zoom     建议下发的变焦倍数
     * @param score    最佳档得分（诊断用）
     * @param baseline "不裁切"基线得分（诊断用）
     */
    data class Plan(
        val window: Window?,
        val zoom: Float,
        val score: Float,
        val baseline: Float
    ) {
        /** 是否需要下发变焦 */
        val shouldAct: Boolean get() = window != null

        companion object {
            /** 什么都不做（无主体 / 无提升 / 达上限 / 会切到主体） */
            val IDLE = Plan(null, 1f, 0f, 0f)
        }
    }

    /**
     * 这个主体**能否被"居中放大"利用**（纯函数，2026-10-05 老表选的方案要用）。
     *
     * ## 为什么需要它
     * 相机只能**居中放大、不能平移**，所以一个主体能不能通过"拉近"来取景，
     * 完全取决于**它离画面中心够不够近、够不够小**：
     * - 主体小且居中 → 拉近就能把它变成主角 → **相机自己动手即可**（[plan]）；
     * - 主体偏在边上（或太大）→ 任何居中可见窗都装不下它 → **拉近没有意义**，
     *   这时唯一的路是"请用户把它转进圆圈"（Doka 就是这么做的）。
     *
     * 本函数就是这个**分岔判据**：调用方据此决定
     * "交给自动取景" 还是 "出圆圈请用户对准"，从而保证同一帧**只有一个变焦的主人**。
     *
     * 判据：**存在一个 >1 的放大档，使主体完整且不贴边地落在该档的居中可见窗内**。
     *
     * @param subject 主体/看点框（归一化）
     * @param zoomSteps 候选放大档（可注入以便测试）
     * @param maxZoom 硬件最大变焦
     */
    fun canFrame(
        subject: SubjectBox?,
        zoomSteps: FloatArray = ZOOM_STEPS,
        maxZoom: Float = 4f
    ): Boolean {
        val box = subject ?: return false
        if (!box.isValid) return false
        val upper = if (maxZoom > 1f) maxZoom else 1f
        for (step in zoomSteps) {
            // ★ 只看 >1 的档：1.0 就是"原本那样"，不构成"取景"
            if (step <= 1.001f) continue
            val zoom = step.coerceAtMost(upper)
            if (zoom <= 1.001f) continue
            if (isSafelyInside(visibleWindow(zoom), box)) return true
        }
        return false
    }

    // ===== 可见窗 =====

    /**
     * 放大 [zoom] 倍后**实际可见**的区域（归一化，居中）。
     *
     * 推导：归一化坐标 = 像素 / 画幅边长。放大 z 倍后可见像素边长 = 原边长 / z，
     * 于是归一化边长 = 1/z；又因为变焦居中，所以是"以 (0.5,0.5) 为中心的 1/z 见方"。
     *
     * ★ 注意：这个窗在**归一化坐标下是正方形**，但它对应的是**按比例裁切**的像素区域
     *   （两轴同比例缩放），所以**不需要**考虑 16:9 / 4:3 —— 引入宽高比反而会算错。
     *
     * @param zoom 变焦倍数，会被夹到 ≥1
     */
    fun visibleWindow(zoom: Float): Window {
        val z = if (zoom < 1f) 1f else zoom
        val half = 0.5f / z
        return Window(0.5f - half, 0.5f - half, 0.5f + half, 0.5f + half)
    }

    // ===== 打分 =====

    /**
     * 主体与窗的"包含度"（0~1，纯函数）。
     *
     * 语义：主体**落在窗内的比例** × 主体在窗内**贴近构图点**的程度。
     * - 主体完全在窗外 → 0；
     * - 主体越完整地落在窗内、且中心越靠近窗内的三分/黄金点 → 越接近 1。
     */
    fun containmentScore(window: Window, subject: SubjectBox): Float {
        val ix = max(0f, min(window.right, subject.right) - max(window.left, subject.left))
        val iy = max(0f, min(window.bottom, subject.bottom) - max(window.top, subject.top))
        val subjectArea = subject.width * subject.height
        if (subjectArea <= 0f) return 0f
        val inside = ((ix * iy) / subjectArea).coerceIn(0f, 1f)
        if (inside <= 0f) return 0f

        // ★ 关键修正：主体在**原图**里的位置不代表它在**窗内**的位置。
        //   两者不同（如主体在原图左上、裁切窗也在左上时，主体在窗内其实居中）。
        //   所以这里把主体中心换算成"相对窗的局部坐标"再比构图点。
        val localCx = (subject.centerX - window.left) / window.width
        val localCy = (subject.centerY - window.top) / window.height
        val nearest = LOCAL_ANCHORS.minOf { p ->
            val dx = localCx - p.x
            val dy = localCy - p.y
            kotlin.math.sqrt(dx * dx + dy * dy)
        }
        // 归一到 [0,1]：距离 0 → 1 分，距离 ≥0.5（约半窗）→ 0 分
        val alignment = (1f - nearest / 0.5f).coerceIn(0f, 1f)
        return inside * alignment
    }

    /** 窗内局部坐标的构图点缓存（三分交点 + 黄金点，共 8 个）。 */
    private val LOCAL_ANCHORS: List<Point> = buildList {
        for (x in listOf(1f / 3f, 2f / 3f)) for (y in listOf(1f / 3f, 2f / 3f)) {
            add(Point(x, y))
        }
        val g = 1f / 1.6180339887f
        for (x in listOf(g, 1f - g)) for (y in listOf(g, 1f - g)) {
            add(Point(x, y))
        }
    }

    /**
     * 主体在窗内的面积占比是否合适（0~1，纯函数）。
     *
     * 占窗面积比越接近 [RATIO_IDEAL_LOW, RATIO_IDEAL_HIGH] 越接近 1；
     * 太小（主体在窗里一点点）或太大（主体撑满窗、没有留白）都降分。
     */
    fun ratioScore(window: Window, subject: SubjectBox): Float {
        val winArea = window.width * window.height
        if (winArea <= 0f) return 0f
        val ix = max(0f, min(window.right, subject.right) - max(window.left, subject.left))
        val iy = max(0f, min(window.bottom, subject.bottom) - max(window.top, subject.top))
        val ratio = (ix * iy) / winArea
        return when {
            ratio <= 0f -> 0f
            ratio < RATIO_IDEAL_LOW -> ratio / RATIO_IDEAL_LOW
            ratio <= RATIO_IDEAL_HIGH -> 1f
            else -> (1f - ratio) / (1f - RATIO_IDEAL_HIGH)
        }.coerceIn(0f, 1f)
    }

    /**
     * 窗内信息量（0~1，纯函数）。
     *
     * @param windowDetail 该窗区域的信息量原始值（0~1，由上层算好；null 视为中性 0.5）
     */
    fun detailScore(window: Window, windowDetail: Float?): Float {
        if (window.width <= 0f || window.height <= 0f) return 0f
        return (windowDetail ?: NEUTRAL_DETAIL).coerceIn(0f, 1f)
    }

    /**
     * ★★ 安全闸：主体是否**完整且不贴边**地落在窗内（纯函数）。
     *
     * 这是"中心放大"这个物理约束下必须有的守卫 —— 不满足就绝不能放大，
     * 否则会把主体切掉（观感上等同于"相机把我要拍的人裁出了画面"）。
     *
     * @param margin 侧边留白（归一化，占整幅画面），默认 [EDGE_MARGIN]
     */
    fun isSafelyInside(window: Window, subject: SubjectBox, margin: Float = EDGE_MARGIN): Boolean =
        subject.left >= window.left + margin &&
                subject.right <= window.right - margin &&
                subject.top >= window.top + margin &&
                subject.bottom <= window.bottom - margin

    /**
     * 综合分（0~1，纯函数）。
     *
     * `WEIGHT_CONTAIN × 包含度 + WEIGHT_RATIO × 占比合适 + WEIGHT_DETAIL × 信息量`
     *
     * @param windowDetail 该窗的信息量（null 用中性值）
     */
    fun scoreWindow(window: Window, subject: SubjectBox, windowDetail: Float? = null): Float {
        val contain = containmentScore(window, subject)
        // ★ 主体一点没进窗 → 直接 0（无论其它项多好），避免"选了景却把人裁掉"
        if (contain <= 0f) return 0f
        val ratio = ratioScore(window, subject)
        val detail = detailScore(window, windowDetail)
        return WEIGHT_CONTAIN * contain + WEIGHT_RATIO * ratio + WEIGHT_DETAIL * detail
    }

    // ===== 决策 =====

    /**
     * 做出自动取景决策（纯函数）。
     *
     * @param subject      主体框（归一化）；null 表示画面里没有主体 → 不动
     * @param zoomSteps    候选放大档（可注入以便测试）
     * @param detailOf     可选：给定窗返回其信息量（0~1）；null 表示拿不到，用中性值
     * @param currentZoom  当前变焦倍数（用于避免"建议的目标≈当前值"时的空动作）
     * @param maxZoom      硬件最大变焦；建议值不会超过它
     */
    fun plan(
        subject: SubjectBox?,
        zoomSteps: FloatArray = ZOOM_STEPS,
        detailOf: ((Window) -> Float?)? = null,
        currentZoom: Float = 1f,
        maxZoom: Float = 4f
    ): Plan {
        // ① 无主体 → 不动。没有"主体"就无从谈"最佳区域"，全凭猜只会乱动（保守原则）
        val box = subject ?: return Plan.IDLE
        if (!box.isValid) return Plan.IDLE

        val upper = if (maxZoom > 1f) maxZoom else 1f

        // ② 不裁切基线 = 整幅画面（zoom = 1）
        val baselineWindow = visibleWindow(1f)
        val baseline = scoreWindow(baselineWindow, box, detailOf?.invoke(baselineWindow))

        // ③ 逐档评估：过不了安全闸的档位直接淘汰（放大就切到主体 = 绝对不能做）
        var bestWindow: Window? = null
        var bestScore = -1f
        for (step in zoomSteps) {
            val zoom = step.coerceIn(1f, upper)
            val window = visibleWindow(zoom)
            if (!isSafelyInside(window, box)) continue
            val s = scoreWindow(window, box, detailOf?.invoke(window))
            if (s > bestScore) {
                bestScore = s
                bestWindow = window
            }
        }
        val winner = bestWindow ?: return Plan.IDLE

        // ④ 保守门槛：提升不够就什么都不做
        if (bestScore - baseline < ACT_MARGIN) return Plan.IDLE

        // ⑤ 建议倍数夹到硬件上限；且与当前值几乎相同则视为无需动作
        val zoom = winner.zoomRatio.coerceIn(1f, upper)
        if (abs(zoom - currentZoom) < 0.05f) return Plan.IDLE

        return Plan(winner, zoom, bestScore, baseline)
    }
}
