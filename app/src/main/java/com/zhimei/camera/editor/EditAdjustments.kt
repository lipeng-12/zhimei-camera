package com.zhimei.camera.editor

import com.zhimei.camera.filter.FilterProcessor

/**
 * 编辑页"轻修"的**参数账本**（M6-03）：调节项。
 *
 * ## 为什么参数要独立成对象（而不是散在 Activity 里）
 * 同一组参数要作用在**两种分辨率**上：屏幕上那张降采样图、以及保存时的原始分辨率图。
 * 只有把参数抽成不可变对象，才能「原样传给两个渲染入口」，让预览与成片走**完全同一套**参数 ——
 * 否则很容易出现"预览调了、导出漏了某一项"这种很难发现的偏差。
 *
 * 取值口径与 [com.zhimei.camera.params.ImageAdjuster] 一致：每项 -20 ~ +20，0 表示不动。
 *
 * ## 与 Android 无关
 * 纯数据类，可被 JVM 单测直接构造比较。
 */
data class EditAdjustments(
    val brightness: Int = 0,
    val contrast: Int = 0,
    val saturation: Int = 0,
    val sharpness: Int = 0
) {
    /** 四项都没调过（此时渲染可以整段跳过，省掉几次整图拷贝）。 */
    val isDefault: Boolean
        get() = brightness == 0 && contrast == 0 && saturation == 0 && sharpness == 0

    /** 色调段是否有活：亮度/对比度/饱和度三项都是逐像素线性变换，合并在一次色彩矩阵绘制里完成。 */
    val hasTone: Boolean
        get() = brightness != 0 || contrast != 0 || saturation != 0

    /** 锐度是卷积，色彩矩阵做不到，必须单独一趟。 */
    val hasSharpen: Boolean get() = sharpness != 0

    /** 把越界值夹回合法区间（滑块之外也可能被程序改动，进渲染前统一收口）。 */
    fun clamped(): EditAdjustments = EditAdjustments(
        brightness = brightness.coerceIn(MIN, MAX),
        contrast = contrast.coerceIn(MIN, MAX),
        saturation = saturation.coerceIn(MIN, MAX),
        sharpness = sharpness.coerceIn(MIN, MAX)
    )

    companion object {
        /** 各调节项的取值范围（与相机页滑块口径一致） */
        const val MIN = -20
        const val MAX = 20

        /**
         * 滑块旁的数字显示（纯函数，供单元测试直接调用）。
         *
         * 正值补 `+`：一列数字里"5"和"-5"的差别很细，带上符号用户一眼能看出偏向哪边。
         */
        fun formatValue(value: Int): String = if (value > 0) "+$value" else value.toString()
    }
}

/**
 * 编辑页"轻修"的参数账本：滤镜项（M6-03）。
 *
 * [intensity] 与相机调色盘同一口径（0~1，**朝恒等插值**），
 * 这样"编辑页再叠一次滤镜"和"取景时叠的滤镜"对同一张图会得到同一个结果。
 */
data class EditFilter(
    val type: FilterProcessor.FilterType = FilterProcessor.FilterType.NONE,
    val intensity: Float = 1f
) {
    /** 原图，或强度为 0 —— 两种情况都等于"不处理"。 */
    val isDefault: Boolean
        get() = type == FilterProcessor.FilterType.NONE || intensity <= 0f

    fun clamped(): EditFilter = copy(
        intensity = intensity.coerceIn(0f, 1f),
        type = type
    )

    companion object {
        /** 不做任何滤镜 */
        val NONE = EditFilter()
    }
}

/**
 * 调色阶段的一个步骤。**顺序即执行顺序**。
 *
 * 拆成枚举而不是在渲染代码里写 if，是为了让"两处渲染用同一套步骤"这件事
 * 可以被单测直接验证 —— 见 [EditPlan.of]。
 */
enum class EditStep(val label: String) {
    /** 白平衡 / 亮度 / 饱和度 / 对比度（一次色彩矩阵绘制） */
    TONE("色调"),

    /** 锐化（3x3 卷积，单独一趟） */
    SHARPEN("锐度"),

    /** 滤镜色彩矩阵 */
    FILTER_MATRIX("滤镜矩阵"),

    /** 滤镜 LUT 烘焙 */
    FILTER_LUT("滤镜LUT")
}

/**
 * 把"参数账本"翻译成"按什么顺序做哪几步"的**纯函数**（M6-03）。
 *
 * ## 它存在的唯一理由：防止预览与成片分叉
 * 编辑页有两处渲染：① 屏幕上的实时预览（低分辨率、频繁）；② 保存时的原始分辨率重做（一次）。
 * 这两处如果各写一份"什么时候做哪步"的判断，迟早会不一致 ——
 * 表现就是"预览里看到的颜色和存下来的不一样"，而且用户没法自己补救。
 *
 * 所以判断只写在这里一份：[EditPipeline.apply] 拿到 [EditPlan.of] 的结果**逐条照做**，
 * 不再有自己的 if。于是"两处一致"就成了结构性事实，而不是靠人记得。
 *
 * ## 顺序为什么是这样
 * 与拍照链路（`capture/CaptureHandler`：参数调节 → 滤镜矩阵 → LUT）保持一致：
 * 先做几何无关的**色调**，再**锐化**，最后**风格化**。
 * 反过来先加风格再锐化，会把风格引入的色边一起放大。
 */
object EditPlan {

    /**
     * 计算执行计划。
     *
     * @return 有序步骤列表；参数全为默认时返回**空列表**（调用方据此整段跳过渲染）
     */
    fun of(adjustments: EditAdjustments, filter: EditFilter): List<EditStep> {
        val adj = adjustments.clamped()
        val f = filter.clamped()
        val steps = mutableListOf<EditStep>()
        if (adj.hasTone) steps.add(EditStep.TONE)
        if (adj.hasSharpen) steps.add(EditStep.SHARPEN)
        // 矩阵与 LUT 是滤镜的两半，必须成对出现：只做矩阵会让风格"半生不熟"，
        // 只做 LUT 则会丢掉矩阵带来的基调。两处渲染都必须同时做或同时不做。
        if (!f.isDefault) {
            steps.add(EditStep.FILTER_MATRIX)
            steps.add(EditStep.FILTER_LUT)
        }
        return steps
    }
}
