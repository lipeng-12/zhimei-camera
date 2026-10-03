package com.zhimei.camera.ai.aesthetic

import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox

/**
 * 多帧选优器（2026-10-03，对标 Doka「AI 正在选取最佳区域，请保持手机不动」）。
 *
 * ## 做什么
 * 用户对准并举稳后，相机连续取 [TARGET_FRAMES] 帧，为每帧算一个综合质量分，
 * **挑分最高的那一帧的参数出片**。手持拍摄最大的敌人是按快门瞬间的抖动 ——
 * 与其赌用户按的那一下手稳，不如从"已经稳住的这几帧"里挑最清晰、构图最好的一张。
 *
 * ## 打分维度
 * 复用 [AestheticScorer]（M2-03 做的降级打分器，此前一直没接进实际链路）：
 * - **清晰度** 30%：拉普拉斯方差（挑不糊的那帧，手持抖动的主要受害者）
 * - **构图对齐** 40%：主体离最近构图交点越近越好
 * - **主体占比** 30%：占比落在 1/3~2/3 最佳
 *
 * ## 与 AestheticScorer 的关系
 * 本类**不重新实现**打分，只是"收集 + 比较 + 挑最优"的容器；
 * 单帧分数由调用方用 [AestheticScorer.score] 算好后传入（见 [Candidate.score]）。
 * 这样打分口径永远只有一处，不会出现"两个模块各算一套"的分叉。
 *
 * ## 兜底：低置信度时宁可给清晰的、也不给"构图好但糊的"
 * 若两帧分差极小（< [SCORE_EPSILON]），说明综合分没拉开差距 —— 此时**以清晰度决胜**。
 * 理由：构图略有偏差用户能接受（甚至看不出），但糊了就是废片。
 *
 * ## 纯函数与可测试性
 * 全部是纯函数（object 静态方法，不持状态），可直接 JVM 单测。
 * 候选列表由调用方维护（本类只回答"给定这批候选，选哪个"）。
 *
 * ## 日志约定
 * 纯函数不打日志（可能被高频调用）。选优结果日志由上层调用方记录。
 */
object StableShotSelector {

    /** 目标候选帧数（约 1.5 秒 @ 500ms 分析间隔） */
    const val TARGET_FRAMES = 3

    /**
     * 判定"分差没拉开"的容差。
     *
     * 综合分差小于它时，改以清晰度决胜 —— 见类注释的兜底说明。
     */
    const val SCORE_EPSILON = 0.05f

    /** 最少需要几帧才能做"选优"（少于它就直接用现有帧，谈不上挑） */
    const val MIN_FRAMES_TO_SELECT = 2

    /**
     * 一帧候选。
     *
     * @param score 综合质量分（[AestheticScorer.score] 的输出，1~10）
     * @param sharpness 清晰度原始值（拉普拉斯方差，用于分差极小时的决胜）
     * @param subjectRatio 主体面积占比（0~1，仅用于日志与诊断）
     * @param capturedAtMs 该帧的采集时刻（单调时钟）
     */
    data class Candidate(
        val score: Float,
        val sharpness: Float,
        val subjectRatio: Float,
        val capturedAtMs: Long
    )

    /**
     * 从候选里挑最优的一帧（纯函数，供单元测试直接调用）。
     *
     * 规则：
     * 1. 空列表 → null（没有任何候选，调用方应保持原状态）；
     * 2. 综合分最高者为优；
     * 3. **并列（分差 < [SCORE_EPSILON]）时用清晰度决胜** —— 宁可构图略偏，也不给糊片。
     *
     * @return 最优候选在列表中的下标；空列表返回 -1
     */
    fun bestIndex(candidates: List<Candidate>): Int {
        if (candidates.isEmpty()) return -1
        var best = 0
        for (i in 1 until candidates.size) {
            val s = candidates[i]
            val b = candidates[best]
            val diff = s.score - b.score
            best = when {
                // 明显更高分 → 换
                diff > SCORE_EPSILON -> i
                // 明显更低分 → 不换
                diff < -SCORE_EPSILON -> best
                // 分数接近 → 清晰度决胜（糊片一票否决）
                else -> if (s.sharpness > b.sharpness) i else best
            }
        }
        return best
    }

    /**
     * 便捷入口：直接取最优候选。
     *
     * @return 最优候选；空列表返回 null
     */
    fun best(candidates: List<Candidate>): Candidate? {
        val idx = bestIndex(candidates)
        return if (idx < 0) null else candidates[idx]
    }

    /**
     * 候选是否已够数，可以开始选优。
     *
     * 少于 [MIN_FRAMES_TO_SELECT] 帧时谈不上"选优"（只有一帧就不存在比较）。
     */
    fun isReady(candidates: List<Candidate>): Boolean =
        candidates.size >= MIN_FRAMES_TO_SELECT

    /**
     * 候选是否已收满目标帧数（收满即停止收集，尽早出片）。
     */
    fun isFull(candidates: List<Candidate>): Boolean =
        candidates.size >= TARGET_FRAMES

    /**
     * 判断候选列表是否**过度陈旧**（用于超时放弃选优）。
     *
     * 若最老的一帧距今已超过 [maxAgeMs]，说明收集过程被拖得太久
     * （例如用户在收集期间又移动了手机），此时这批候选已不代表"稳定那一刻"的画面，
     * 应作废重来，而不是拿旧帧出片。
     *
     * @param nowMs 当前单调时钟毫秒
     */
    fun isStale(candidates: List<Candidate>, nowMs: Long, maxAgeMs: Long): Boolean {
        if (candidates.isEmpty()) return false
        val oldest = candidates.minOf { it.capturedAtMs }
        return nowMs - oldest > maxAgeMs
    }

    /**
     * 主体占比（纯函数，供单元测试直接调用）。
     *
     * 与 [com.zhimei.camera.ai.zoom.AutoZoomController.subjectRatio] 同一口径
     * （框面积 / 画面面积），此处保留一份是为了让"选优"链路自洽、
     * 不反向依赖 zoom 包。
     */
    fun subjectRatio(box: SubjectBox): Float {
        val w = box.right - box.left
        val h = box.bottom - box.top
        if (w <= 0f || h <= 0f) return 0f
        return (w * h).coerceIn(0f, 1f)
    }
}
