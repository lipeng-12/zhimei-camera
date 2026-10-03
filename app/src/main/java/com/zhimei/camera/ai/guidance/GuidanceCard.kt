package com.zhimei.camera.ai.guidance

import com.zhimei.camera.ai.pose.PoseAdvisor

/**
 * 底部提示的「两行卡片」映射器（2026-10-03，老表反馈现有单行提示"不是很好"）。
 *
 * ## 为什么要有这个类
 * 原来底部只有 [com.zhimei.camera.MainActivity] 的 `tvGuide` 一个单行 TextView，
 * 塞的是 [GuidanceAdvisor] 合成的**一整句**中文（如「向左手边移一点」）。
 * 问题有两个：
 * 1. **不像"要你做事"，像"在陈述现状"** —— 用户瞄一眼不知道该干嘛；
 * 2. **一行装不下** —— 姿势小贴士那种长句（"试试侧身 45°，比正面站着更显瘦自然"）
 *    挤在窄条里，观感很差。
 *
 * 对照 Doka 的做法：底部是 **「图标 + 动词短语」+ 一行小字说明**，长短分层。
 * 本类就是那个"翻译层"：**输入一句 [GuidanceAdvisor] 的文案，输出卡片三要素**。
 *
 * ## ★ 为什么不直接改 GuidanceAdvisor
 * [GuidanceAdvisor] 是 M3-05 的产物，**700 个单测里有一大批钉着它的输出字符串**
 * （"向${dir}移一点"这类）。直接改它的文案 = 一大批测试集体崩，
 * 而且会牵连"防抖比对的是哪条文案"的逻辑。
 *
 * 所以采用**旁挂一层**：老逻辑一个字不动，新增本类做"中文 → 卡片"的翻译。
 * 好处是：**回归风险为零**，且映射表本身可以被单独、完整地单测覆盖。
 *
 * ## 输入输出
 * - 输入：`GuidanceAdvisor` 产出的文案（也可能是 [PoseTips] 的贴士，或录像模式的提示）
 * - 输出：[Card]（动作短语 + 说明 + 图标）
 *
 * ## 兜底策略（★ 关键）
 * 映射表**不可能穷举所有未来文案**（比如录像提示、往后来加的建议）。
 * 所以 [cardOf] 对"没见过的文案"必须**给出可用的结果而不是崩/空白**：
 * 动作 = 原文按标点切出的前半段（够短就直接用原文），说明 = 后半段（没有就留空）。
 * 这样即使漏配一条，用户看到的仍是**原来那句文案**，只是少了个图标、少了个分层 ——
 * 属于"降级但不丢失信息"。
 *
 * ## 设计约束
 * - **不依赖 Android 类**（图标用 [Icon] 枚举表达，由 UI 层映射成 drawable）→ JVM 单测可直接跑。
 * - **纯函数、无状态、不打日志**：帧循环每帧可能调用，日志会刷屏。
 */
object GuidanceCard {

    /**
     * 卡片图标。UI 层负责映射成具体 drawable ——
     * 本类只用枚举表达语义，从而不依赖 Android 资源（保证可单测）。
     */
    enum class Icon {
        /** 方向位移（箭头，具体朝向由 [Card.arrowDegrees] 决定） */
        ARROW,

        /** 远近调整（放大/缩小） */
        ZOOM,

        /** 人物姿势 */
        POSE,

        /** 光线 */
        LIGHT,

        /** 背景 */
        BACKGROUND,

        /** 通用提示（无明确语义时的兜底） */
        INFO
    }

    /**
     * 一张待显示的提示卡片。
     *
     * @param action 动作短语（**短**，建议 ≤8 字），显示在主行、字号大、字重高
     * @param detail 一行说明（可空）。为空时卡片只显示动作行（紧凑形态）
     * @param icon 图标语义
     * @param arrowDegrees 仅 [Icon.ARROW] 有意义：箭头朝向角度（0 = 向右，顺时针为正，屏幕坐标 y 向下）
     */
    data class Card(
        val action: String,
        val detail: String?,
        val icon: Icon,
        val arrowDegrees: Float = 0f
    )

    // ===== 方向 → 箭头角度 =====
    // 屏幕坐标 y 向下，故"向上"是 -90°。角度制、顺时针为正。

    private const val DEG_RIGHT = 0f
    private const val DEG_DOWN = 90f
    private const val DEG_LEFT = 180f
    private const val DEG_UP = -90f
    private const val DEG_DOWN_RIGHT = 45f
    private const val DEG_DOWN_LEFT = 135f
    private const val DEG_UP_RIGHT = -45f
    private const val DEG_UP_LEFT = -135f

    /**
     * 位移方向 → （中文方向词, 箭头角度）纯函数，供单测直接调用。
     *
     * @return null 表示方向为 [ShiftAdvisor.Direction.NONE]（已对齐，无需提示）
     */
    fun directionOf(direction: ShiftAdvisor.Direction): Pair<String, Float>? = when (direction) {
        ShiftAdvisor.Direction.LEFT -> "左" to DEG_LEFT
        ShiftAdvisor.Direction.RIGHT -> "右" to DEG_RIGHT
        ShiftAdvisor.Direction.UP -> "上" to DEG_UP
        ShiftAdvisor.Direction.DOWN -> "下" to DEG_DOWN
        ShiftAdvisor.Direction.UP_LEFT -> "左上" to DEG_UP_LEFT
        ShiftAdvisor.Direction.UP_RIGHT -> "右上" to DEG_UP_RIGHT
        ShiftAdvisor.Direction.DOWN_LEFT -> "左下" to DEG_DOWN_LEFT
        ShiftAdvisor.Direction.DOWN_RIGHT -> "右下" to DEG_DOWN_RIGHT
        ShiftAdvisor.Direction.NONE -> null
    }

    /**
     * 位移档位 → 说明文字（"多远"）。
     *
     * ★ 说明行的价值就在这里：**动作行只讲"往哪"，说明行讲"挪多少"**。
     * 分开之后用户先看动作（瞬间明白做什么），有需要再看说明。
     */
    fun levelDetail(level: ShiftAdvisor.DistanceLevel): String? = when (level) {
        ShiftAdvisor.DistanceLevel.NEAR -> "只需微调一点点"
        ShiftAdvisor.DistanceLevel.MEDIUM -> "明显偏了，挪一下"
        ShiftAdvisor.DistanceLevel.FAR -> "离目标位置还比较远"
        ShiftAdvisor.DistanceLevel.ALIGNED -> null
    }

    /**
     * 位移建议 → 卡片（构图类）。
     *
     * @return null 表示已对齐或方向未知（本帧不给构图提示）
     */
    fun shiftCard(shift: ShiftAdvisor.Shift): Card? {
        if (shift.isAligned) return null
        val (dirText, deg) = directionOf(shift.direction) ?: return null
        return Card(
            action = "向${dirText}移动",
            detail = levelDetail(shift.level),
            icon = Icon.ARROW,
            arrowDegrees = deg
        )
    }

    /**
     * 姿势建议 → 卡片（脸部微调, M3-03）。
     *
     * 说明行的口径：**讲"怎么做"**，动作行讲"改什么" ——
     * 因为这类建议用户往往不知道具体怎么调（"头歪了"之后呢？）。
     */
    fun portraitCard(advice: PortraitAdvisor.Advice): Card = when (advice) {
        PortraitAdvisor.Advice.HEAD_TILT_LEFT ->
            Card("头回正", "现在往左歪了", Icon.POSE)
        PortraitAdvisor.Advice.HEAD_TILT_RIGHT ->
            Card("头回正", "现在往右歪了", Icon.POSE)
        PortraitAdvisor.Advice.FACE_TURNED ->
            Card("正对镜头", "侧脸会让五官不够清楚", Icon.POSE)
        PortraitAdvisor.Advice.FACE_TOO_SMALL ->
            Card("靠近一点", "人物在画面里偏小", Icon.ZOOM)
        PortraitAdvisor.Advice.FACE_TOO_LARGE ->
            Card("退后一点", "人物占得太满，留点空间", Icon.ZOOM)
        PortraitAdvisor.Advice.HEADROOM_TOO_MUCH ->
            Card("镜头往下", "头顶留白太多", Icon.ARROW, DEG_DOWN)
        PortraitAdvisor.Advice.HEADROOM_TOO_LITTLE ->
            Card("镜头往上", "头顶快出画了", Icon.ARROW, DEG_UP)
    }

    /**
     * 光线建议 → 卡片（M3-04）。
     */
    fun lightingCard(advice: LightingAdvisor.Advice): Card = when (advice) {
        LightingAdvisor.Advice.UNEVEN_FACE ->
            Card("换个角度", "脸上一半亮一半暗", Icon.LIGHT)
        LightingAdvisor.Advice.OVEREXPOSED ->
            Card("降低曝光", "画面高光溢出了", Icon.LIGHT)
        LightingAdvisor.Advice.UNDEREXPOSED ->
            Card("提高曝光", "画面整体偏暗", Icon.LIGHT)
        LightingAdvisor.Advice.TOO_DARK ->
            Card("找个亮点的地方", "环境光太弱，容易糊", Icon.LIGHT)
    }

    /**
     * 身体姿势建议 → 卡片（M8-03, BlazePose）。
     *
     * ★ 与脸部建议的区别在这条说明里讲清楚：**"身体"级别的偏移比 "头" 更宏观**，
     * 所以说明行用"整体/站姿"这类词，避免用户误以为只是头的问题。
     */
    fun poseCard(advice: PoseAdvisor.Advice): Card = when (advice) {
        PoseAdvisor.Advice.BODY_TILT_LEFT ->
            Card("身体回正", "整体往左歪了", Icon.POSE)
        PoseAdvisor.Advice.BODY_TILT_RIGHT ->
            Card("身体回正", "整体往右歪了", Icon.POSE)
        PoseAdvisor.Advice.BODY_TOO_SMALL ->
            Card("靠近一点", "人物太远，细节不够", Icon.ZOOM)
        PoseAdvisor.Advice.BODY_TOO_LARGE ->
            Card("退后一点", "人物太近，容易裁到", Icon.ZOOM)
    }

    /**
     * 背景杂乱建议 → 卡片（对齐 Mola）。
     */
    fun clutterCard(advice: ClutterAdvisor.Advice): Card = when (advice) {
        ClutterAdvisor.Advice.BACKGROUND_CLUTTERED ->
            Card("避开杂乱", "背景干扰多，靠近主体或换角度", Icon.BACKGROUND)
    }

    // ===== 姿势小贴士（PoseTips）=====

    /**
     * 姿势贴士 → 卡片。
     *
     * ★ 贴士是**整句建议**（"试试侧身 45°，比正面站着更显瘦自然"），
     * 与上面几类的"动作 + 原因"结构天然吻合：
     * **逗号前是做法、逗号后是理由** —— 正好切两行，不用另写映射表。
     * 若某条贴士没有逗号（未来新增可能），整条进动作行、说明留空。
     */
    fun tipCard(tip: String): Card {
        val idx = tip.indexOfFirst { it == '，' || it == ',' || it == '。' }
        return if (idx in 1 until tip.length - 1) {
            val action = tip.substring(0, idx).trim()
            // 去掉后半段开头可能残留的标点
            val detail = tip.substring(idx + 1).trim().trimStart('，', ',', '。', '：', ':')
            Card(action, detail.ifEmpty { null }, Icon.POSE)
        } else {
            Card(tip.trim(), null, Icon.POSE)
        }
    }

    /**
     * 通用兜底：把一句未知文案塞进卡片。
     *
     * ★ 目标不是"变好看"，是**"降级但不丢信息"** ——
     * 宁可显示成一张朴素的卡片，也绝不能让用户看不到提示。
     *
     * 切分规则与 [tipCard] 一致（按首个逗号），
     * 但**要求前半段足够短**（≤ [MAX_ACTION_CHARS]）才切 —— 否则整句留在动作行，
     * 因为"动作行被塞成长句"比"不切分"更难看。
     */
    fun fallbackCard(text: String): Card {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return Card("", null, Icon.INFO)

        val idx = trimmed.indexOfFirst { it == '，' || it == ',' }
        if (idx in 1 until trimmed.length - 1) {
            val head = trimmed.substring(0, idx).trim()
            if (head.length <= MAX_ACTION_CHARS) {
                val tail = trimmed.substring(idx + 1).trim().trimStart('，', ',', '。')
                return Card(head, tail.ifEmpty { null }, Icon.INFO)
            }
        }
        return Card(trimmed, null, Icon.INFO)
    }

    /** 动作行能容纳的最大字数（超过则不再从逗号处切分，改为整句入内） */
    const val MAX_ACTION_CHARS = 10

    /**
     * 主入口：一句话 → 一张卡片。
     *
     * 匹配顺序：**先试各类枚举的已知文案，全部落空则走 [fallbackCard]**。
     *
     * ★ 为什么用"文案字符串"而不是直接收枚举？
     * 因为 [GuidanceAdvisor] 已经把枚举翻译成中文了，调用方（MainActivity）
     * 手上就是那个字符串。若改成收枚举，就得把 `GuidanceAdvisor.compose` 的
     * 返回值类型也改掉 —— 又是一次大范围回归。**保持接口面最小**。
     *
     * @return null 表示"本帧无提示"（文案为空）
     */
    fun cardOf(text: String?): Card? {
        if (text.isNullOrBlank()) return null

        // ① 位移：形如 "向左移动" / "向右上微调" / "向左手边移一点" 之外的老文案
        shiftCardOf(text)?.let { return it }

        // ② 已知的建议文案（逐条比对，见下方映射表）
        KNOWN[text]?.let { return it }

        // ③ 姿势贴士：整句式，逗号切两行
        if (PoseTips.isPoseTip(text)) return tipCard(text)

        // ④ 兜底
        return fallbackCard(text)
    }

    /**
     * 位移文案解析（形如 `向${方向}${程度词}`）。
     *
     * ★ 这里刻意**重新解析字符串**而不是让调用方传枚举：
     * [GuidanceAdvisor.shiftText] 生成的格式是固定的三种后缀（微调/移一点/移一些），
     * 解析回来是稳定可靠的（且有单测钉死）。这样 MainActivity 那边
     * 一行都不用改 —— 它只管把文案丢给 [cardOf]。
     *
     * @return 解析成功返回卡片；不是位移文案则返回 null（交给后续分支）
     */
    private fun shiftCardOf(text: String): Card? {
        if (!text.startsWith("向")) return null
        for ((suffix, level) in SHIFT_SUFFIXES) {
            if (!text.endsWith(suffix)) continue
            val dirText = text.removePrefix("向").removeSuffix(suffix)
            val deg = ARROW_BY_DIR[dirText] ?: continue
            return Card(
                action = "向${dirText}移动",
                detail = levelDetail(level),
                icon = Icon.ARROW,
                arrowDegrees = deg
            )
        }
        return null
    }

    /** 位移文案后缀 → 档位（与 [GuidanceAdvisor.shiftText] 的输出一一对应） */
    private val SHIFT_SUFFIXES: List<Pair<String, ShiftAdvisor.DistanceLevel>> = listOf(
        "微调" to ShiftAdvisor.DistanceLevel.NEAR,
        "移一点" to ShiftAdvisor.DistanceLevel.MEDIUM,
        "移一些" to ShiftAdvisor.DistanceLevel.FAR
    )

    /**
     * 方向词 → 箭头角度（与 [directionOf] 同源，此处按"字面"反查）。
     *
     * ★ 每个方向都配**两种写法**：`GuidanceAdvisor.shiftDirectionText` 现在产出的是
     * 短式（"下"），但把"下方"这类长式也一并认下 ——
     * 万一哪天文案改成"向下方移一点"，这里不会**静默退化成兜底卡片**
     * （兜底不会报错，只会"少了个箭头"，属于最难发现的退化）。
     */
    private val ARROW_BY_DIR: Map<String, Float> = mapOf(
        "左" to DEG_LEFT,
        "右边" to DEG_RIGHT,
        "右" to DEG_RIGHT,
        "上" to DEG_UP,
        "上方" to DEG_UP,
        "下" to DEG_DOWN,
        "下方" to DEG_DOWN,
        "左上" to DEG_UP_LEFT,
        "右上" to DEG_UP_RIGHT,
        "左下" to DEG_DOWN_LEFT,
        "右下" to DEG_DOWN_RIGHT
    )

    /**
     * 已知文案 → 卡片 的静态映射表。
     *
     * ★ 键必须与 [GuidanceAdvisor] 里各 `*Text()` 的输出**逐字一致** ——
     * 这是字符串耦合，所以有单测（`GuidanceCardTest.已知文案全部命中映射表`）
     * 反向校验：**遍历各枚举的所有取值，断言 `cardOf(GuidanceAdvisor.xxxText(it))` 命中
     * 具名卡片而不是兜底**。往后再加枚举值而忘了配映射，测试会立刻报警。
     */
    private val KNOWN: Map<String, Card> = buildMap {
        // 脸部姿势（M3-03）
        PortraitAdvisor.Advice.values().forEach { put(GuidanceAdvisor.portraitText(it), portraitCard(it)) }
        // 光线（M3-04）
        LightingAdvisor.Advice.values().forEach { put(GuidanceAdvisor.lightingText(it), lightingCard(it)) }
        // 身体姿势（M8-03）
        PoseAdvisor.Advice.values().forEach { put(GuidanceAdvisor.poseText(it), poseCard(it)) }
        // 背景杂乱
        ClutterAdvisor.Advice.values().forEach { put(GuidanceAdvisor.clutterText(it), clutterCard(it)) }
    }
}
