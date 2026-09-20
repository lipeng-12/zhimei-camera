package com.zhimei.camera.ai.composition

import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox

/**
 * 对齐判定状态机（M2-07）。
 *
 * ## 目标
 * 判断「主体是否已经对齐到推荐框」，输出三态：
 * `未对齐（NOT_ALIGNED）→ 就绪（READY）→ 已锁定（LOCKED）`。
 * 已锁定即让 AR 引导框变绿（M2-05），提示用户可以按下快门。
 *
 * ## ★ 滞回（防抖）是本状态机的灵魂
 * 手持相机会**轻微抖动**，主体框中心到推荐框中心的距离会在阈值附近来回波动。
 * 若"进入锁定"和"退出锁定"用同一个阈值，距离在阈值上下一毫米抖动就会导致
 * 引导框反复"绿→黄→绿"闪，体验极差。
 * 滞回的解法是**进入和退出用不同阈值**：
 * - 进入锁定（READY→LOCKED）要求距离 ≤ [LOCK_THRESHOLD]（严格，0.03）
 * - 退出锁定（LOCKED→READY）要求距离 > [UNLOCK_THRESHOLD]（宽松，0.05）
 *
 * 于是距离落在 (0.03, 0.05] 的"模糊区"时，状态取决于**从哪边来**：
 * 已锁定的保持锁定、未锁定的保持未锁 —— 不闪。
 *
 * ## 纯函数与可测试性
 * [next] 是纯函数（不持状态），状态由调用方传入/返回，可直接 JVM 单测。
 *
 * ## 日志约定
 * 纯函数不打日志（每帧调用）。状态迁移日志由上层调用方（集成层）记录。
 */
object AlignmentStateMachine {

    /** 对齐状态 */
    enum class State {
        /** 未对齐：主体离推荐框还远 */
        NOT_ALIGNED,

        /** 就绪：主体接近推荐框，但尚未锁定 */
        READY,

        /** 已锁定：主体稳定对齐到推荐框 */
        LOCKED
    }

    /** 进入锁定的距离阈值（归一化，严格） */
    const val LOCK_THRESHOLD = 0.03f

    /** 退出锁定的距离阈值（归一化，宽松，滞回用） */
    const val UNLOCK_THRESHOLD = 0.05f

    /** 进入就绪的距离阈值（归一化） */
    const val READY_THRESHOLD = 0.15f

    /**
     * 计算对齐距离：主体框中心到推荐框中心的欧氏距离（归一化 0~√2）。
     *
     * 距离越小越"对齐"；0 表示主体中心恰好落在推荐框中心。
     */
    fun alignmentDistance(subjectBox: SubjectBox, guideFrame: SubjectBox): Float =
        GeometryRules.distance(subjectBox.center, guideFrame.center)

    /**
     * 状态机下一步（纯函数）。
     *
     * @param prev     上一状态
     * @param distance 本帧对齐距离（[alignmentDistance] 的结果）
     */
    fun next(prev: State, distance: Float): State {
        return when (prev) {
            State.NOT_ALIGNED ->
                if (distance <= READY_THRESHOLD) State.READY else State.NOT_ALIGNED

            State.READY -> when {
                distance <= LOCK_THRESHOLD -> State.LOCKED
                distance > READY_THRESHOLD -> State.NOT_ALIGNED
                else -> State.READY
            }

            State.LOCKED ->
                if (distance > UNLOCK_THRESHOLD) State.READY else State.LOCKED
        }
    }

    /** 是否已锁定（供 UI 决定框是否变绿） */
    fun isLocked(state: State): Boolean = state == State.LOCKED
}
