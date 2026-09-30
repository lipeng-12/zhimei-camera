package com.zhimei.camera.ai.guidance

import com.zhimei.camera.ai.composition.GeometryRules
import kotlin.math.abs

/**
 * 杂物/干扰诊断器（2026-09-30，对齐 Mola「智能剔除杂乱背景」）。
 *
 * 用**灰度像素数组** + **主体框**评估"背景有多乱"，太乱时提示换个角度 ——
 * 对应 Mola 抖音视频里"杂树遮挡、飞檐难显真容"那类场景。
 *
 * ## 算法（启发式，不引入新模型）
 * 统计**主体框之外**区域的"边缘密度"：
 * 按 [SAMPLE_STEP] 降采样后，比较水平相邻采样点的灰度差，
 * 差值超过 [EDGE_DIFF_THRESHOLD] 的算作一个"边缘点"；
 * 边缘点占背景采样点的比例即杂乱度。背景边缘越密 → 越杂乱（树枝、招牌、人群）。
 *
 * ## ★ 保守策略（重要）
 * - **没有主体时不诊断**（返回空）：风景照本身边缘就多（树叶/建筑），
 *   若照此判"杂乱"会大面积误报。只在"有明确主体、背景却乱"时才提示。
 * - 阈值设得偏高（[CLUTTER_RATIO_THRESHOLD]），宁可漏报不可误报。
 *
 * ## 设计约束
 * - 不依赖 Android 类，只收 `IntArray` / 自有数据类，JVM 单测可直接跑。
 * - 不打日志（帧循环高频调用）。
 */
object ClutterAdvisor {

    /** 边缘判定：相邻采样点灰度差超过此值算"边缘"（0~255） */
    const val EDGE_DIFF_THRESHOLD = 28

    /** 背景边缘密度超过此值 → 判为"杂乱"（保守取高值） */
    const val CLUTTER_RATIO_THRESHOLD = 0.30f

    /** 降采样步长：全图按此间隔取点（4 → 采样点数降为 1/16） */
    const val SAMPLE_STEP = 4

    /** 一条杂乱诊断建议 */
    enum class Advice {
        /** 背景杂乱，建议换个角度或靠近主体 */
        BACKGROUND_CLUTTERED
    }

    /** 诊断结果：杂乱度 + 建议列表 */
    data class Diagnosis(
        /** 背景边缘密度（0~1） */
        val clutterRatio: Float,
        val advices: List<Advice>
    )

    /**
     * 计算背景边缘密度（纯函数，供单元测试直接调用）。
     *
     * @param gray    灰度数组（长度 = w*h，值 0~255）
     * @param w       宽（像素）
     * @param h       高（像素）
     * @param subject 主体框（归一化 0~1）；其**内部**不计入统计
     * @return 边缘密度 0~1；无有效采样点时返回 0
     */
    fun backgroundEdgeRatio(
        gray: IntArray,
        w: Int,
        h: Int,
        subject: GeometryRules.SubjectBox?
    ): Float {
        if (w <= 0 || h <= 0 || gray.size < w * h) return 0f
        val step = SAMPLE_STEP
        var edge = 0
        var total = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x + step < w) {
                if (!insideSubject(x, y, w, h, subject)) {
                    val a = gray[y * w + x]
                    val b = gray[y * w + x + step]
                    total++
                    if (abs(a - b) > EDGE_DIFF_THRESHOLD) edge++
                }
                x += step
            }
            y += step
        }
        return if (total == 0) 0f else edge.toFloat() / total
    }

    /** 采样点是否落在主体框内（归一化框 → 像素） */
    private fun insideSubject(
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        subject: GeometryRules.SubjectBox?
    ): Boolean {
        if (subject == null) return false
        val l = (subject.left * w).toInt()
        val t = (subject.top * h).toInt()
        val r = (subject.right * w).toInt()
        val b = (subject.bottom * h).toInt()
        return x in l..r && y in t..b
    }

    /**
     * 核心入口：诊断背景杂乱度。
     *
     * ★ 没有主体时**直接返回空建议**（见类注释"保守策略"）。
     *
     * @param subject 主体框；null 时不诊断
     */
    fun diagnose(
        gray: IntArray,
        w: Int,
        h: Int,
        subject: GeometryRules.SubjectBox?
    ): Diagnosis {
        if (subject == null) return Diagnosis(0f, emptyList())
        val ratio = backgroundEdgeRatio(gray, w, h, subject)
        val advices =
            if (ratio >= CLUTTER_RATIO_THRESHOLD) listOf(Advice.BACKGROUND_CLUTTERED) else emptyList()
        return Diagnosis(ratio, advices)
    }
}
