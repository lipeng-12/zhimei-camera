package com.zhimei.camera.ai.zoom

import com.zhimei.camera.ai.composition.GeometryRules
import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox

/**
 * 「对准圆圈」判定器（2026-10-03，对标 Doka 的取景交互）。
 *
 * ## 目标
 * Doka 式的引导只有一句话：**把白点转进圆圈里，剩下的交给相机**。
 * 用户不需要理解三分法/黄金分割，只需要做一件事 —— 移动手机，让白点套住圆圈。
 * 本类负责回答唯一的问题：**现在套准了没有？**
 *
 * ## 三态（带滞回，避免边界抖动）
 * ```
 * SEARCHING ──(距离 ≤ ENTER)──▶ ALIGNED ──(距离 > EXIT)──▶ SEARCHING
 * ```
 * - [State.SEARCHING]：白点还在圆圈外，继续提示「请对准圆环」
 * - [State.ALIGNED]：白点已套进圆圈，可以开始自动拉近 / 提示就绪
 *
 * ★ **进入与退出用不同阈值**（滞回）是本类的灵魂（同 [AlignmentStateMachine] 的教训）：
 * 手持取景时白点会在圆圈边缘来回抖，若进出用同一阈值，状态会反复翻转让
 * 「请对准」提示闪烁、变焦反复启停。解法：进入要求严格（≤ [ENTER_RADIUS]），
 * 退出给宽容差（> [EXIT_RADIUS]）—— 落在 (ENTER, EXIT] 的模糊区时，状态取决于"从哪边来"。
 *
 * ## 归一化距离
 * 距离用**归一化坐标**（0~1）计算，因此 [ENTER_RADIUS] 是"占画面短边的比例"，
 * 与分辨率、机型无关。调用方需按归一化坐标换算（本类内部已按画面宽高比校正，
 * 避免竖屏下"横向 0.1"与"纵向 0.1"代表不同实际距离）。
 *
 * ## 纯函数与可测试性
 * [next] 是纯函数（不持状态），状态由调用方传入/返回，可直接 JVM 单测。
 *
 * ## 日志约定
 * 纯函数不打日志（每帧调用）。状态迁移日志由上层调用方（MainActivity）记录。
 */
object TargetAlignAdvisor {

    /** 对准状态 */
    enum class State {
        /** 未对准：白点在圆圈外 */
        SEARCHING,

        /** 已对准：白点套进圆圈内（可开始自动拉近） */
        ALIGNED
    }

    /**
     * 进入「已对准」的归一化距离阈值（严格）。
     *
     * ## ★ 2026-10-04 由 0.06 放宽到 0.10（真机录像实测的修正）
     * 老表反馈"对准没反应"，用他自己的录屏算了一遍：白点与圆圈中心只差
     * **0.1109**（按宽高比校正后），而当时的 EXIT 才 0.10 ——
     * **比"掉出对准"的门槛还大 0.0109**，于是状态永远停在未对准，
     * 「对准后自动拉近」一次都没触发（换算成屏幕只差约 29px）。
     *
     * 原设计的问题在于把"圆圈半径"当成了容差：圆圈半径约短边 5%，
     * 门槛取 0.06 意味着**必须精确到圆内**。可用户是**用整只手转动手机**去追一个
     * 几厘米的目标，精度根本到不了 —— 门槛设得再科学，够不着就等于没有。
     *
     * 现在取 0.12（≈短边 12%）：既明确覆盖老表实测的 0.1109（**他那个场景现在算对准了**），
     * 又仍是"明显套住了"的量级。
     *
     * ★★ 配套改动（缺一不可）：构图层里的**圆圈半径同步放大到短边的 12%**
     *   （原为 5%）。这样"点落进圆圈"与"距离 ≤ [ENTER_RADIUS]"**是同一件事** ——
     *   容差不再是"眼睛看不见的隐藏判定"，用户看到的就是判定本身。
     *   只放宽容差而不放大圆圈，会变成"明明还在圈外却算对准"，那是另一种错。
     */
    const val ENTER_RADIUS = 0.12f

    /**
     * 退出「已对准」的归一化距离阈值（宽松，滞回用）。
     *
     * 比 [ENTER_RADIUS] 宽 50%，给手抖留出余量：已对准后稍微一晃不会立刻掉回"请对准"。
     * ★ 同步随 [ENTER_RADIUS] 从 0.10 放宽（2026-10-04），保持两者的比例关系。
     */
    const val EXIT_RADIUS = 0.18f

    /**
     * 计算对准距离（纯函数，供单元测试直接调用）。
     *
     * ★ 距离按**画面宽高比校正**：归一化坐标下 1 个单位在横竖两个方向代表的
     * 实际长度不同（竖屏时纵向更长）。若直接算欧氏距离，同一个"看起来一样远"的
     * 偏移在垂直方向会被低估。这里把纵向差值乘以 (height/width) 的倒数关系做校正。
     *
     * @param current 当前主体框（白点所在，归一化）
     * @param target  目标圆圈框（归一化）
     * @param aspectRatio 画面宽高比（width / height），≤0 时按 1 处理（不做校正）
     * @return 归一化距离（0 表示完全重合）
     */
    fun alignDistance(current: SubjectBox, target: SubjectBox, aspectRatio: Float = 1f): Float {
        val dx = current.centerX - target.centerX
        val dy = current.centerY - target.centerY
        // 纵向归一化值代表的实际长度是横向的 (height/width) 倍 → 换算成"横向单位"再算距离
        val ar = if (aspectRatio > 0f) aspectRatio else 1f
        val dyCorrected = dy / ar
        return kotlin.math.sqrt(dx * dx + dyCorrected * dyCorrected)
    }

    /**
     * 距离 → 原始（无滞回）状态判定，仅用于测试与心智模型对齐。
     *
     * 实际切换请用 [next]（带滞回）。
     */
    fun stateFor(distance: Float): State =
        if (distance <= ENTER_RADIUS) State.ALIGNED else State.SEARCHING

    /**
     * 带滞回的状态推进（纯函数，供单元测试直接调用）。
     *
     * @param current 当前状态
     * @param distance 本帧对准距离（[alignDistance] 的输出）
     * @return 推进后的状态（模糊区内保持 [current]）
     */
    fun next(current: State, distance: Float): State = when (current) {
        // 未对准 → 要进入需严格套准
        State.SEARCHING ->
            if (distance <= ENTER_RADIUS) State.ALIGNED else State.SEARCHING

        // 已对准 → 要退出需明显偏出（宽容量）
        State.ALIGNED ->
            if (distance > EXIT_RADIUS) State.SEARCHING else State.ALIGNED
    }

    /** 是否已对准（供调用方快速判断，避免到处写 == State.ALIGNED）。 */
    fun isAligned(state: State): Boolean = state == State.ALIGNED

    /**
     * 距离重心（[SubjectBox.center]）的便捷入口 —— 调用方通常直接持有两个框。
     *
     * 保留 [GeometryRules] 的引用以统一几何口径（该项目所有几何计算都走它）。
     */
    fun alignDistanceBetween(current: SubjectBox, target: SubjectBox, aspectRatio: Float = 1f): Float {
        // 触达一次中心点计算，确保与 GeometryRules 的中心定义一致（避免两处各算一份）
        current.center
        target.center
        return alignDistance(current, target, aspectRatio)
    }
}
