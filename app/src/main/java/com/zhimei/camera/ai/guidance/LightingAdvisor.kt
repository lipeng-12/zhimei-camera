package com.zhimei.camera.ai.guidance

import com.zhimei.camera.ai.composition.GeometryRules

/**
 * 光线诊断器（M3-04）。
 *
 * 用**灰度像素数组** + **人脸框**诊断拍人时的常见光线问题，映射成通俗建议：
 *
 * 1. **阴阳脸**（半边脸亮、半边脸暗）：把脸部分成左右两半，比较两侧平均亮度差。
 * 2. **过曝**：脸部高亮像素（接近纯白）占比过高。
 * 3. **欠曝**：脸部暗像素（接近纯黑）占比过高。
 * 4. **光线偏暗**（建议补光）：脸部整体平均亮度偏低。
 *
 * ## 为什么用灰度数组而不是 Bitmap
 * 延续 M2-03 [AestheticScorer] 的做法：纯函数收 `IntArray` 灰度（0~255）而非 `Bitmap`，
 * 便于 JVM 单测直接构造，也把"取像素"与"算指标"解耦（灰度转换由 FrameConverter/调用方负责）。
 *
 * ## 坐标约定
 * 人脸框用 [GeometryRules.SubjectBox]（**归一化 0~1**），内部转像素采样。
 * 左右半脸以框中心竖线为界。
 *
 * ## 设计约束
 * - **不依赖 Android 类**，只收 `IntArray` / 自有数据类 / `Float`，JVM 单测可直接跑。
 * - 本类**不打日志**：帧循环高频调用，日志由上层在提示变化处记录。
 *
 * ## 阈值初值
 * 均为合理初值，**待真机调优**（真机上体感"多亮算过曝、多暗算补光"最佳）。
 */
object LightingAdvisor {

    /**
     * 一条光线诊断建议。
     *
     * - [UNEVEN_FACE] 阴阳脸（左右脸亮度差异大）
     * - [OVEREXPOSED] 过曝（脸部大量高亮像素）
     * - [UNDEREXPOSED] 欠曝（脸部大量暗像素）
     * - [TOO_DARK] 光线偏暗，建议补光
     */
    enum class Advice {
        UNEVEN_FACE,
        OVEREXPOSED,
        UNDEREXPOSED,
        TOO_DARK
    }

    /** 诊断结果：建议列表 + 关键亮度指标（供调试/后续强度量化） */
    data class Diagnosis(
        val advices: List<Advice>,
        /** 左半脸平均亮度（0~1） */
        val leftBrightness: Float,
        /** 右半脸平均亮度（0~1） */
        val rightBrightness: Float,
        /** 整个脸部平均亮度（0~1） */
        val overallBrightness: Float
    )

    // ===== 阈值（待真机调优） =====

    /** 左右半脸亮度差超过此值判定"阴阳脸"（归一化 0~1） */
    const val UNEVEN_DIFF_THRESHOLD = 0.15f

    /** 过曝判定的亮度阈值（归一化 0~1，接近纯白） */
    const val OVEREXPOSED_BRIGHT = 0.9f

    /** 脸部高亮像素占比超过此值判定"过曝" */
    const val OVEREXPOSED_RATIO = 0.3f

    /** 欠曝判定的亮度阈值（归一化 0~1，接近纯黑） */
    const val UNDEREXPOSED_DARK = 0.1f

    /** 脸部暗像素占比超过此值判定"欠曝" */
    const val UNDEREXPOSED_RATIO = 0.3f

    /** 脸部平均亮度低于此值判定"光线偏暗，建议补光" */
    const val TOO_DARK_BRIGHTNESS = 0.25f

    /**
     * 平均亮度（纯函数，供单元测试直接调用）。
     *
     * @param gray 灰度像素（0~255）
     * @return 平均亮度（0~1）；空数组返回 0
     */
    fun averageBrightness(gray: IntArray): Float {
        if (gray.isEmpty()) return 0f
        var sum = 0L
        for (v in gray) sum += v
        return (sum.toFloat() / gray.size) / 255f
    }

    /**
     * 高亮像素占比（纯函数，供单元测试直接调用）。
     *
     * @param gray 灰度像素（0~255）
     * @param brightThreshold 亮度阈值（归一化 0~1），亮度 > 阈值视为"高亮"
     * @return 高亮像素占比（0~1）；空数组返回 0
     */
    fun brightRatio(gray: IntArray, brightThreshold: Float): Float {
        if (gray.isEmpty()) return 0f
        var count = 0
        for (v in gray) if (v / 255f > brightThreshold) count++
        return count.toFloat() / gray.size
    }

    /**
     * 暗像素占比（纯函数，供单元测试直接调用）。
     *
     * @param gray 灰度像素（0~255）
     * @param darkThreshold 亮度阈值（归一化 0~1），亮度 < 阈值视为"暗"
     * @return 暗像素占比（0~1）；空数组返回 0
     */
    fun darkRatio(gray: IntArray, darkThreshold: Float): Float {
        if (gray.isEmpty()) return 0f
        var count = 0
        for (v in gray) if (v / 255f < darkThreshold) count++
        return count.toFloat() / gray.size
    }

    /**
     * 左右半脸平均亮度（纯函数，供单元测试直接调用）。
     *
     * 以人脸框中心竖线为界，分别统计左半、右半的平均亮度。
     *
     * @param gray 全图灰度像素（0~255），长度 = w×h
     * @param w 全图宽
     * @param h 全图高
     * @param box 人脸框（归一化 0~1）
     * @return `(左半亮度, 右半亮度)`，均为 0~1；框无效或退化时返回 `(0, 0)`
     */
    fun leftRightBrightness(
        gray: IntArray,
        w: Int,
        h: Int,
        box: GeometryRules.SubjectBox
    ): Pair<Float, Float> {
        if (w <= 0 || h <= 0 || gray.size < w * h) return 0f to 0f

        val left = (box.left * w).toInt().coerceIn(0, w)
        val right = (box.right * w).toInt().coerceIn(0, w)
        val top = (box.top * h).toInt().coerceIn(0, h)
        val bottom = (box.bottom * h).toInt().coerceIn(0, h)
        val centerX = (left + right) / 2
        if (right <= left || bottom <= top || centerX <= left || centerX >= right) return 0f to 0f

        var leftSum = 0L
        var leftCount = 0
        var rightSum = 0L
        var rightCount = 0
        for (y in top until bottom) {
            for (x in left until right) {
                val v = gray[y * w + x]
                if (x < centerX) {
                    leftSum += v
                    leftCount++
                } else {
                    rightSum += v
                    rightCount++
                }
            }
        }
        val leftBright = if (leftCount > 0) leftSum.toFloat() / leftCount / 255f else 0f
        val rightBright = if (rightCount > 0) rightSum.toFloat() / rightCount / 255f else 0f
        return leftBright to rightBright
    }

    /**
     * 核心入口：诊断一张人脸的光线问题。
     *
     * @param gray 全图灰度像素（0~255），长度 = w×h
     * @param w 全图宽
     * @param h 全图高
     * @param box 人脸框（归一化 0~1）
     * @return 诊断结果（建议列表可能为空 = 光线正常）
     */
    fun diagnose(
        gray: IntArray,
        w: Int,
        h: Int,
        box: GeometryRules.SubjectBox
    ): Diagnosis {
        val result = mutableListOf<Advice>()

        // 1. 阴阳脸：左右亮度差
        val (leftBright, rightBright) = leftRightBrightness(gray, w, h, box)
        val diff = kotlin.math.abs(leftBright - rightBright)
        if (diff > UNEVEN_DIFF_THRESHOLD) {
            result.add(Advice.UNEVEN_FACE)
        }

        // 2/3/4. 过曝/欠曝/偏暗：只统计人脸框内的像素
        val faceGray = cropGray(gray, w, h, box)
        val overall = averageBrightness(faceGray)
        if (brightRatio(faceGray, OVEREXPOSED_BRIGHT) > OVEREXPOSED_RATIO) {
            result.add(Advice.OVEREXPOSED)
        }
        if (darkRatio(faceGray, UNDEREXPOSED_DARK) > UNDEREXPOSED_RATIO) {
            result.add(Advice.UNDEREXPOSED)
        }
        if (overall < TOO_DARK_BRIGHTNESS) {
            result.add(Advice.TOO_DARK)
        }

        return Diagnosis(result, leftBright, rightBright, overall)
    }

    /**
     * 裁剪人脸框区域的灰度像素（纯函数，供单元测试直接调用）。
     *
     * @return 框内灰度像素（0~255）；框无效时返回空数组
     */
    fun cropGray(
        gray: IntArray,
        w: Int,
        h: Int,
        box: GeometryRules.SubjectBox
    ): IntArray {
        if (w <= 0 || h <= 0 || gray.size < w * h) return IntArray(0)
        val left = (box.left * w).toInt().coerceIn(0, w)
        val right = (box.right * w).toInt().coerceIn(0, w)
        val top = (box.top * h).toInt().coerceIn(0, h)
        val bottom = (box.bottom * h).toInt().coerceIn(0, h)
        if (right <= left || bottom <= top) return IntArray(0)

        val result = IntArray((right - left) * (bottom - top))
        var idx = 0
        for (y in top until bottom) {
            for (x in left until right) {
                result[idx++] = gray[y * w + x]
            }
        }
        return result
    }
}
