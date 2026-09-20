package com.zhimei.camera.ai.aesthetic

import com.zhimei.camera.ai.composition.GeometryRules
import com.zhimei.camera.ai.composition.GeometryRules.Point
import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox

/**
 * 美学打分器（M2-03，**降级方案**）。
 *
 * ## 为什么走降级路线（而非 NIMA 模型）
 * 规格原定用 NIMA 类美学打分模型，但调研后确认现成 TFLite 模型存在三重障碍：
 * ① 体积 6.45MB 超出项目"单模型 ≤5MB"红线；② 下载源在 HuggingFace（本机受限网络不确定可达）；
 * ③ 预处理需 `(x/127.5-1)` 归一化到 [-1,1]，与 [com.zhimei.camera.ai.ModelRunner]
 * 统一的 [0,1] 归一化不兼容，接入需另开预处理分叉。
 * 项目已于 2026-09-19 决策：**找不到合适现成模型即降级为「几何规则 + 显著性 + 清晰度」**，
 * 规格本身也认可"规则混合"路线，故本类实现该降级方案（纯算法、无模型、可单测）。
 *
 * ## 打分维度（三个子分加权合成 1~10）
 * 1. **几何对齐**（权重 0.4）：主体框中心离最近构图交点越近，构图越稳，分越高。
 * 2. **显著性**（权重 0.3）：主体占画面比例适中（约 1/3~2/3）最佳，过大过小都扣分。
 * 3. **清晰度**（权重 0.3）：图像拉普拉斯方差越大越清晰（边缘越多），越清晰分越高。
 *
 * ## 纯函数与可测试性
 * 全部子分都是**纯函数**（不依赖 Android），可在 JVM 直接单测，与 M2-01/M2-02 一致。
 * 清晰度输入用灰度像素数组（`IntArray`）而非 `Bitmap`，便于测试时直接构造。
 *
 * ## 日志约定
 * 纯函数不打日志（会被高频调用）。日志由上层调用方（后续 M2-04 候选框遍历）记录。
 */
object AestheticScorer {

    /** 几何对齐权重 */
    const val WEIGHT_GEOMETRY = 0.4f

    /** 显著性权重 */
    const val WEIGHT_SALIENCY = 0.3f

    /** 清晰度权重 */
    const val WEIGHT_SHARPNESS = 0.3f

    /** 显著性的理想面积占比下界（约 1/3） */
    const val SALIENCY_LOWER = 1f / 3f

    /** 显著性的理想面积占比上界（约 2/3） */
    const val SALIENCY_UPPER = 2f / 3f

    /** 清晰度归一化的低阈值（低于此视为模糊） */
    const val SHARPNESS_LOW = 50f

    /** 清晰度归一化的高阈值（高于此视为清晰） */
    const val SHARPNESS_HIGH = 800f

    /**
     * 综合打分（1~10）。
     *
     * @param box      主体框（**归一化 0~1**，与 [com.zhimei.camera.ai.subject.SubjectDetector] 输出一致）
     * @param anchors  构图交点（**像素坐标**，如 [GeometryRules.thirdsIntersections] 的结果）
     * @param imageW   画面像素宽
     * @param imageH   画面像素高
     * @param sharpness 清晰度原始值（拉普拉斯方差，见 [sharpnessVariance]）
     */
    fun score(
        box: SubjectBox,
        anchors: List<Point>,
        imageW: Int,
        imageH: Int,
        sharpness: Float
    ): Float {
        val geo = geometricScore(box, anchors, imageW, imageH)
        val sal = saliencyScore(box)
        val sha = normalizeSharpness(sharpness)
        val total = WEIGHT_GEOMETRY * geo + WEIGHT_SALIENCY * sal + WEIGHT_SHARPNESS * sha
        // 映射到 1~10（最低 1 分，避免出现 0 分让人误以为"没打分"）
        return total * 9f + 1f
    }

    /**
     * 几何对齐分（0~1，纯函数）。
     *
     * 把归一化主体框转成像素坐标，用 [GeometryRules.nearestAnchorDistance] 求中心到最近
     * 构图交点的距离，再除以"画面较短边的一半"归一化，最后取反（越近分越高）。
     */
    fun geometricScore(box: SubjectBox, anchors: List<Point>, imageW: Int, imageH: Int): Float {
        if (imageW <= 0 || imageH <= 0 || anchors.isEmpty()) return 0f
        val pixelBox = SubjectBox(
            left = box.left * imageW,
            top = box.top * imageH,
            right = box.right * imageW,
            bottom = box.bottom * imageH
        )
        val distance = GeometryRules.nearestAnchorDistance(pixelBox, anchors)
        // 最大合理偏差取"较短边的一半"（此时中心已远离所有交点）
        val norm = minOf(imageW, imageH) / 2f
        if (norm <= 0f) return 0f
        return (1f - distance / norm).coerceIn(0f, 1f)
    }

    /**
     * 显著性分（0~1，纯函数）。
     *
     * 主体面积占比越接近理想区间 [1/3, 2/3] 分越高：
     * - 占比 0 → 下界：线性从 0 升到 1
     * - 占比 [下界, 上界]：满分 1
     * - 占比 上界 → 1：线性从 1 降到 0
     */
    fun saliencyScore(box: SubjectBox): Float {
        val area = box.width * box.height
        if (area <= 0f) return 0f
        return when {
            area < SALIENCY_LOWER -> area / SALIENCY_LOWER
            area <= SALIENCY_UPPER -> 1f
            else -> (1f - area) / (1f - SALIENCY_UPPER)
        }
    }

    /**
     * 清晰度：拉普拉斯方差（纯函数）。
     *
     * 用 3×3 拉普拉斯核 `[0,1,0; 1,-4,1; 0,1,0]` 对灰度图卷积，再求方差。
     * 方差越大说明边缘越多、图像越清晰；模糊图像（边缘被平滑）方差趋近 0。
     *
     * @param gray 灰度像素（0~255），长度 = w×h
     */
    fun sharpnessVariance(gray: IntArray, w: Int, h: Int): Float {
        if (w < 3 || h < 3 || gray.size < w * h) return 0f
        var sum = 0.0
        var sumSq = 0.0
        var count = 0
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val c = gray[y * w + x]
                val lap = 4 * c -
                        gray[y * w + (x - 1)] - gray[y * w + (x + 1)] -
                        gray[(y - 1) * w + x] - gray[(y + 1) * w + x]
                sum += lap
                sumSq += lap.toDouble() * lap
                count++
            }
        }
        if (count == 0) return 0f
        val mean = sum / count
        return (sumSq / count - mean * mean).toFloat()
    }

    /**
     * 清晰度归一化（0~1，纯函数）。
     *
     * 用经验阈值把拉普拉斯方差映射到 [0,1]：≤[SHARPNESS_LOW] 为 0（模糊），
     * ≥[SHARPNESS_HIGH] 为 1（清晰），中间线性。
     */
    fun normalizeSharpness(variance: Float): Float {
        if (variance <= SHARPNESS_LOW) return 0f
        if (variance >= SHARPNESS_HIGH) return 1f
        return (variance - SHARPNESS_LOW) / (SHARPNESS_HIGH - SHARPNESS_LOW)
    }
}
