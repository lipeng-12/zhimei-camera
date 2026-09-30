package com.zhimei.camera.ai.guidance

import com.zhimei.camera.ai.pose.PoseAdvisor

/**
 * 指导文案合成器（M3-05）。
 *
 * 把 M3-02/03/04 三类建议器各自产出的「枚举建议」，统一映射成**中文文案**，
 * 并按优先级合成**一条**最重要的提示，再做**时间防抖**（同一提示 3 秒内不重复弹）。
 *
 * ## 三类建议来源
 * - **构图**（M3-02 [ShiftAdvisor]）：位移方向 + 距离档位 → "向右移一点"
 * - **姿势**（M3-03 [PortraitAdvisor]）：头部倾斜/面部朝向/大小/留白 → "头往左歪了点"
 * - **光线**（M3-04 [LightingAdvisor]）：阴阳脸/过曝/欠曝/偏暗 → "光线偏暗，建议补光"
 *
 * ## 优先级（构图 > 光线 > 姿势）
 * 同一时刻只显示一条最重要的：构图对齐最基础（先站对位置），其次光线，最后姿势微调。
 * 优先级数值越小越优先（见 [priorityOf]）。
 *
 * ## 防抖（3 秒）
 * 逐帧合成出的文案会因模型抖动而反复变化。用 [next] 做时间防抖：
 * 文案与当前一致 → 保持；文案变化但距上次切换 < 3 秒 → 暂不切换；否则切换。
 * 这保证"同一提示 3 秒内不重复弹"，避免疯狂闪烁。
 *
 * ## 设计约束
 * - **不依赖 Android 类**，只收枚举与 `Long` 时间戳，JVM 单测可直接跑。
 * - 本类**不打日志**：帧循环高频调用，日志由上层在提示变化处记录。
 *
 * ## 时间戳
 * 传入 `nowMs` 应为单调时钟（`SystemClock.elapsedRealtime()`），
 * 与系统墙钟（`System.currentTimeMillis()`）无关 —— 单调时钟不受用户改时间影响，
 * 防抖才可靠。
 */
object GuidanceAdvisor {

    /** 防抖冷却时间：同一提示在此时间内不重复弹（毫秒） */
    const val COOLDOWN_MS = 3000L

    /** 一条最终提示：文案 + 优先级（供调试/排序），文案为 null 表示当前无需提示 */
    data class Message(
        val text: String?,
        val priority: Int
    )

    // ===== 文案映射（纯函数，供单元测试直接调用） =====

    /**
     * 位移方向 → 中文（构图）。
     *
     * @return 方向词，如 "左" / "右上"；[ShiftAdvisor.Direction.NONE] 返回 null
     */
    fun shiftDirectionText(direction: ShiftAdvisor.Direction): String? = when (direction) {
        ShiftAdvisor.Direction.LEFT -> "左"
        ShiftAdvisor.Direction.RIGHT -> "右"
        ShiftAdvisor.Direction.UP -> "上"
        ShiftAdvisor.Direction.DOWN -> "下"
        ShiftAdvisor.Direction.UP_LEFT -> "左上"
        ShiftAdvisor.Direction.UP_RIGHT -> "右上"
        ShiftAdvisor.Direction.DOWN_LEFT -> "左下"
        ShiftAdvisor.Direction.DOWN_RIGHT -> "右下"
        ShiftAdvisor.Direction.NONE -> null
    }

    /**
     * 完整位移文案（构图），如 "向右移一点" / "向左上微调"。
     *
     * @return 文案；已对齐或方向为 NONE 时返回 null（无需提示）
     */
    fun shiftText(shift: ShiftAdvisor.Shift): String? {
        if (shift.isAligned) return null
        val dir = shiftDirectionText(shift.direction) ?: return null
        return when (shift.level) {
            ShiftAdvisor.DistanceLevel.NEAR -> "向${dir}微调"
            ShiftAdvisor.DistanceLevel.MEDIUM -> "向${dir}移一点"
            ShiftAdvisor.DistanceLevel.FAR -> "向${dir}移一些"
            ShiftAdvisor.DistanceLevel.ALIGNED -> null
        }
    }

    /**
     * 姿势建议 → 中文（M3-03）。
     */
    fun portraitText(advice: PortraitAdvisor.Advice): String = when (advice) {
        PortraitAdvisor.Advice.HEAD_TILT_LEFT -> "头往左歪了"
        PortraitAdvisor.Advice.HEAD_TILT_RIGHT -> "头往右歪了"
        PortraitAdvisor.Advice.FACE_TURNED -> "脸正对镜头"
        PortraitAdvisor.Advice.FACE_TOO_SMALL -> "离近一点"
        PortraitAdvisor.Advice.FACE_TOO_LARGE -> "离远一点"
        PortraitAdvisor.Advice.HEADROOM_TOO_MUCH -> "头往下一点"
        PortraitAdvisor.Advice.HEADROOM_TOO_LITTLE -> "头往上一点"
    }

    /**
     * 光线建议 → 中文（M3-04）。
     */
    fun lightingText(advice: LightingAdvisor.Advice): String = when (advice) {
        LightingAdvisor.Advice.UNEVEN_FACE -> "脸上有阴影，换个角度"
        LightingAdvisor.Advice.OVEREXPOSED -> "画面过曝，降低曝光"
        LightingAdvisor.Advice.UNDEREXPOSED -> "画面过暗，提高曝光"
        LightingAdvisor.Advice.TOO_DARK -> "光线偏暗，建议补光"
    }

    /**
     * 身体姿势建议 → 中文（M8-03，BlazePose 路线）。
     */
    fun poseText(advice: PoseAdvisor.Advice): String = when (advice) {
        PoseAdvisor.Advice.BODY_TILT_LEFT -> "身体往左歪了"
        PoseAdvisor.Advice.BODY_TILT_RIGHT -> "身体往右歪了"
        PoseAdvisor.Advice.BODY_TOO_SMALL -> "离近一点，人物太远"
        PoseAdvisor.Advice.BODY_TOO_LARGE -> "离远一点，人物太近"
    }

    /**
     * 背景杂乱建议 → 中文（2026-09-30，对齐 Mola「剔除杂乱背景」）。
     */
    fun clutterText(advice: ClutterAdvisor.Advice): String = when (advice) {
        ClutterAdvisor.Advice.BACKGROUND_CLUTTERED -> "背景有点乱，换个角度或靠近主体"
    }

    // ===== 优先级 =====

    /** 构图（位移）优先级：最基础，最高 */
    const val PRIORITY_COMPOSITION = 0

    /** 光线优先级：其次 */
    const val PRIORITY_LIGHTING = 10

    /** 背景杂乱优先级（2026-09-30）：光线之后、身体姿势之前 */
    const val PRIORITY_CLUTTER = 12

    /** 身体姿势优先级（M8-03）：身体歪/远近，比脸部微调更重要 */
    const val PRIORITY_POSE = 15

    /** 姿势（脸部）优先级：最后 */
    const val PRIORITY_PORTRAIT = 20

    /**
     * 合成一条最终提示（纯函数，供单元测试直接调用）。
     *
     * 从三类建议里挑**优先级最高**的一条（构图 > 光线 > 姿势），映射成文案。
     *
     * @param shift 位移建议（可为 null 表示本帧未算出位移）
     * @param portraitAdvices 姿势建议列表（可为空）
     * @param lightingAdvices 光线建议列表（可为空）
     * @return 最终消息；无任何建议时 text 为 null
     */
    fun compose(
        shift: ShiftAdvisor.Shift?,
        portraitAdvices: List<PortraitAdvisor.Advice>,
        lightingAdvices: List<LightingAdvisor.Advice>,
        poseAdvices: List<PoseAdvisor.Advice> = emptyList(),
        clutterAdvices: List<ClutterAdvisor.Advice> = emptyList()
    ): Message {
        var bestText: String? = null
        var bestPriority = Int.MAX_VALUE

        // 构图（最高优先级）
        if (shift != null) {
            val text = shiftText(shift)
            if (text != null && PRIORITY_COMPOSITION < bestPriority) {
                bestPriority = PRIORITY_COMPOSITION
                bestText = text
            }
        }

        // 光线（次优先级）：取列表里第一条（内部按诊断顺序，阴阳脸最严重）
        if (lightingAdvices.isNotEmpty() && PRIORITY_LIGHTING < bestPriority) {
            bestPriority = PRIORITY_LIGHTING
            bestText = lightingText(lightingAdvices.first())
        }

        // 背景杂乱（2026-09-30）
        if (clutterAdvices.isNotEmpty() && PRIORITY_CLUTTER < bestPriority) {
            bestPriority = PRIORITY_CLUTTER
            bestText = clutterText(clutterAdvices.first())
        }

        // 身体姿势（M8-03）
        if (poseAdvices.isNotEmpty() && PRIORITY_POSE < bestPriority) {
            bestPriority = PRIORITY_POSE
            bestText = poseText(poseAdvices.first())
        }

        // 脸部姿势（最低优先级）
        if (portraitAdvices.isNotEmpty() && PRIORITY_PORTRAIT < bestPriority) {
            bestPriority = PRIORITY_PORTRAIT
            bestText = portraitText(portraitAdvices.first())
        }

        return Message(bestText, if (bestText == null) Int.MAX_VALUE else bestPriority)
    }

    // ===== 防抖（纯函数，供单元测试直接调用） =====

    /**
     * 时间防抖：决定本帧该显示哪条文案。
     *
     * 规则：
     * 1. 候选为 null（无建议）→ 返回 null（隐藏提示）
     * 2. 候选与当前一致 → 保持当前（不重复弹）
     * 3. 候选变化但距上次切换 < [COOLDOWN_MS] → 暂不切换（返回当前，防闪烁）
     * 4. 候选变化且已过冷却 → 切换到候选
     *
     * @param candidate 本帧合成的候选文案（可为 null）
     * @param current 当前正在显示的文案（可为 null）
     * @param lastSwitchAtMs 上次文案切换的单调时间戳
     * @param nowMs 当前单调时间戳
     * @return 本帧应显示的文案
     */
    fun next(
        candidate: String?,
        current: String?,
        lastSwitchAtMs: Long,
        nowMs: Long
    ): String? {
        // 无候选 → 隐藏
        if (candidate == null) return null
        // 首次有文案 → 直接显示
        if (current == null) return candidate
        // 文案一致 → 保持（不重复弹）
        if (candidate == current) return current
        // 文案变化但未过冷却 → 暂不切换
        if (nowMs - lastSwitchAtMs < COOLDOWN_MS) return current
        // 过冷却 → 切换
        return candidate
    }
}
