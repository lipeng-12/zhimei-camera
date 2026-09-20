package com.zhimei.camera.ai.rules

import com.zhimei.camera.ai.SceneResult
import com.zhimei.camera.ai.SceneType

/**
 * 场景识别规则引擎（M4-01）。
 *
 * 用**纯规则**识别拍摄场景，替换 [com.zhimei.camera.ai.SceneClassifier] 的降级模式
 * （后者依赖的 `scene_model.tflite` 尚未下载，一直返回 UNKNOWN）。
 *
 * ## 识别依据（三条规则，零模型）
 * 1. **是否有人脸** → 判**人像**（最可靠，人脸检测由 M3-01 的 BlazeFace 提供）
 * 2. **亮度直方图**（暗像素占比）→ 判**夜景**（整体偏暗）
 * 3. **色彩丰富度 + 暖色占比** → 判**美食**（色彩丰富且偏暖）或**风景**（色彩丰富偏冷）
 *
 * ## 设计约束
 * - **不依赖 Android 类**：特征提取收 ARGB 像素 `IntArray`，规则判定收自有 [Features] 数据类，
 *   JVM 单测可直接跑（延续 M2/M3 的模式）。
 * - 本类**不打日志**：帧循环高频调用，日志由上层（MainActivity）在场景变化处记录。
 *
 * ## 阈值初值
 * 均为合理初值，**待真机调优**（真机上体感"多暗算夜景、多暖算美食"最佳）。
 */
object SceneRuleEngine {

    /** 一帧图像的场景特征（全部归一化 0~1） */
    data class Features(
        /** 平均亮度（0~1，1=纯白） */
        val avgBrightness: Float,
        /** 暗像素占比（灰度 < 阈值，判夜景） */
        val darkRatio: Float,
        /** 高亮像素占比（灰度 > 阈值，判过曝/逆光） */
        val brightRatio: Float,
        /** 是否检测到人脸（判人像） */
        val hasFace: Boolean,
        /** 色彩丰富度（RGB 通道标准差归一化，判风景/美食） */
        val colorfulness: Float,
        /** 暖色占比（红通道明显高于蓝通道的像素占比，判美食暖调） */
        val warmRatio: Float
    )

    // ===== 阈值（待真机调优） =====

    /** 暗像素判定的灰度阈值（低于此视为"暗"，判夜景） */
    const val DARK_GRAY = 50

    /** 高亮像素判定的灰度阈值（高于此视为"亮"，判过曝/逆光） */
    const val BRIGHT_GRAY = 200

    /** 夜景判定的暗像素占比阈值 */
    const val NIGHT_DARK_RATIO = 0.6f

    /** 人像判定的置信度 */
    const val PORTRAIT_CONFIDENCE = 0.9f

    /** 风景/美食判定的色彩丰富度阈值 */
    const val COLORFULNESS_THRESHOLD = 0.25f

    /** 美食判定的暖色占比阈值 */
    const val FOOD_WARM_RATIO = 0.5f

    /**
     * 从 ARGB 像素数组提取场景特征（纯函数，供单元测试直接调用）。
     *
     * @param pixels ARGB 像素（每个 int 高 8 位为 alpha，低 24 位为 RGB）
     * @param hasFace 是否检测到人脸（由上层人脸检测器提供，本函数不判）
     * @return 归一化特征
     */
    fun extractFeatures(pixels: IntArray, hasFace: Boolean): Features {
        if (pixels.isEmpty()) {
            return Features(0f, 0f, 0f, hasFace, 0f, 0f)
        }
        val n = pixels.size

        var sumGray = 0L
        var dark = 0
        var bright = 0
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var sumR2 = 0L
        var sumG2 = 0L
        var sumB2 = 0L
        var warm = 0

        for (p in pixels) {
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val gray = (299 * r + 587 * g + 114 * b) / 1000

            sumGray += gray
            if (gray < DARK_GRAY) dark++
            if (gray > BRIGHT_GRAY) bright++
            sumR += r; sumG += g; sumB += b
            sumR2 += r.toLong() * r; sumG2 += g.toLong() * g; sumB2 += b.toLong() * b
            // 暖色：红通道明显高于蓝通道（典型暖色调：食物、日落、白炽灯下）
            if (r > b * 1.2f) warm++
        }

        val avgBrightness = (sumGray.toFloat() / n) / 255f
        val darkRatio = dark.toFloat() / n
        val brightRatio = bright.toFloat() / n
        val warmRatio = warm.toFloat() / n

        // 色彩丰富度：RGB 三通道标准差的均值，再归一化到 [0,1]
        // （灰度图三通道标准差都趋近 0 → colorfulness≈0；鲜艳图标准差大 → 接近 1）
        val meanR = sumR.toFloat() / n
        val meanG = sumG.toFloat() / n
        val meanB = sumB.toFloat() / n
        val varR = sumR2.toFloat() / n - meanR * meanR
        val varG = sumG2.toFloat() / n - meanG * meanG
        val varB = sumB2.toFloat() / n - meanB * meanB
        val colorfulness = ((sqrt(varR) + sqrt(varG) + sqrt(varB)) / 3f / 128f).coerceIn(0f, 1f)

        return Features(avgBrightness, darkRatio, brightRatio, hasFace, colorfulness, warmRatio)
    }

    /**
     * 规则判定：特征 → 场景（纯函数，供单元测试直接调用）。
     *
     * 优先级（从高到低）：
     * 1. 有人脸 → 人像（最可靠，优先）
     * 2. 暗像素占比超阈值 → 夜景
     * 3. 色彩丰富且偏暖 → 美食
     * 4. 色彩丰富（偏冷）→ 风景
     * 5. 其余 → 未知
     *
     * @return 场景结果（含置信度，规则引擎的置信度用特征强度近似）
     */
    fun classify(features: Features): SceneResult {
        // 1. 人像
        if (features.hasFace) {
            return SceneResult(SceneType.PORTRAIT, PORTRAIT_CONFIDENCE)
        }

        // 2. 夜景
        if (features.darkRatio >= NIGHT_DARK_RATIO) {
            val confidence = ((features.darkRatio - NIGHT_DARK_RATIO) / (1f - NIGHT_DARK_RATIO) * 0.4f + 0.6f)
                .coerceIn(0.6f, 1f)
            return SceneResult(SceneType.NIGHT, confidence)
        }

        // 3. 美食（色彩丰富 + 暖色）
        if (features.colorfulness >= COLORFULNESS_THRESHOLD && features.warmRatio >= FOOD_WARM_RATIO) {
            val confidence = (features.warmRatio * 0.6f + 0.4f).coerceIn(0.6f, 0.95f)
            return SceneResult(SceneType.FOOD, confidence)
        }

        // 4. 风景（色彩丰富，偏冷）
        if (features.colorfulness >= COLORFULNESS_THRESHOLD) {
            val confidence = (features.colorfulness * 0.5f + 0.4f).coerceIn(0.55f, 0.9f)
            return SceneResult(SceneType.LANDSCAPE, confidence)
        }

        // 5. 未知
        return SceneResult(SceneType.UNKNOWN, 0f)
    }

    private fun sqrt(v: Float): Float = kotlin.math.sqrt(v.toDouble()).toFloat()
}
