package com.zhimei.camera.filter

import com.zhimei.camera.filter.FilterProcessor.FilterType

/**
 * 滤镜色彩矩阵的**唯一出处**（M5-01）。
 *
 * ## 为什么单独抽出来
 * 同一套滤镜要同时用在**两个地方**，必须保证完全一致：
 * - **CPU 路径**：拍照时把滤镜烧进成片（[FilterProcessor] 用 `ColorMatrix`）
 * - **GPU 路径**：取景预览实时变色（`filter/gl/` 用 OpenGL 着色器）
 *
 * 若两处各写一份矩阵，迟早分叉（"预览是暖调、拍出来是冷调"）。
 * 所以矩阵定义集中在此，CPU 与 GPU 都从这里取，并可用 JVM 单测锁住。
 *
 * ## 矩阵格式
 * [matrixFor] 返回 **4×5 行主序**（与 `android.graphics.ColorMatrix` 的排列一致）：
 * ```
 * [ a00 a01 a02 a03 a04 ]   // outR = a00*R + a01*G + a02*B + a03*A + a04
 * [ a10 a11 a12 a13 a14 ]   // outG = ...
 * [ a20 a21 a22 a23 a24 ]   // outB = ...
 * [ a30 a31 a32 a33 a34 ]   // outA = ...
 * ```
 * 注意**第 5 列（a04/a14/a24）是 0~255 尺度的偏移**（Android `ColorMatrix` 的约定），
 * 而 GL 着色器里颜色是 0~1，故 [glColorOffsetFor] 会除以 255。
 *
 * ## 说明
 * 本类**不打日志**（纯数据与纯函数）。
 */
object FilterMatrices {

    /** 单位矩阵（原图） */
    private val IDENTITY = floatArrayOf(
        1f, 0f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f, 0f,
        0f, 0f, 1f, 0f, 0f,
        0f, 0f, 0f, 1f, 0f
    )

    /**
     * 滤镜 → 4×5 色彩矩阵（纯函数，供单元测试直接调用）。
     *
     * @return 长度 20 的行主序数组（与 `ColorMatrix(floatArrayOf(...))` 的排列一致）
     */
    fun matrixFor(type: FilterType): FloatArray = when (type) {
        FilterType.NONE -> IDENTITY

        // ===== 徕卡/小米风格（2026-09-30 替换）=====

        // 徕卡生动：色彩自然通透（饱和 1.10 + 轻微提亮）—— 日常、美食、晴天
        FilterType.LEICA_VIBRANT -> floatArrayOf(
            1.0701f, -0.0587f, -0.0114f, 0f, 4f,
            -0.0299f, 1.0413f, -0.0114f, 0f, 4f,
            -0.0299f, -0.0587f, 1.0886f, 0f, 4f,
            0f, 0f, 0f, 1f, 0f
        )

        // 徕卡经典：色调沉稳、层次柔和（饱和 0.92 + 略压暗）—— 城市、人文、阴天
        FilterType.LEICA_CLASSIC -> floatArrayOf(
            0.92f, 0.05f, 0.01f, 0f, -2f,
            0.03f, 0.94f, 0.01f, 0f, -2f,
            0.03f, 0.05f, 0.90f, 0f, -2f,
            0f, 0f, 0f, 1f, 0f
        )

        // 徕卡黑白双摄：高反差黑白（灰阶 + 对比 1.35）—— 建筑、街头光影
        FilterType.LEICA_BW -> floatArrayOf(
            0.4037f, 0.7925f, 0.1539f, 0f, -44.8f,
            0.4037f, 0.7925f, 0.1539f, 0f, -44.8f,
            0.4037f, 0.7925f, 0.1539f, 0f, -44.8f,
            0f, 0f, 0f, 1f, 0f
        )

        // 单色柔和：低对比黑白 + 抬亮（对比 0.75 + 提亮）—— 室内人像、暗光
        FilterType.MONO_SOFT -> floatArrayOf(
            0.2243f, 0.4403f, 0.0855f, 0f, 50f,
            0.2243f, 0.4403f, 0.0855f, 0f, 50f,
            0.2243f, 0.4403f, 0.0855f, 0f, 50f,
            0f, 0f, 0f, 1f, 0f
        )

        // 单色硬朗：高对比黑白 + 压暗（对比 1.6）—— 建筑、夜景
        FilterType.MONO_HARD -> floatArrayOf(
            0.4784f, 0.9392f, 0.1824f, 0f, -88.8f,
            0.4784f, 0.9392f, 0.1824f, 0f, -88.8f,
            0.4784f, 0.9392f, 0.1824f, 0f, -88.8f,
            0f, 0f, 0f, 1f, 0f
        )

        // 徕卡自然：真实还原（接近单位矩阵，仅极轻微提亮）—— 记录类拍摄
        FilterType.LEICA_NATURAL -> floatArrayOf(
            1.02f, 0f, 0f, 0f, 1f,
            0f, 1.02f, 0f, 0f, 1f,
            0f, 0f, 1.02f, 0f, 1f,
            0f, 0f, 0f, 1f, 0f
        )

        // 徕卡鲜艳：色彩浓郁（饱和 1.35）—— 风光、蓝天
        FilterType.LEICA_VIVID -> floatArrayOf(
            1.2453f, -0.2055f, -0.0399f, 0f, 0f,
            -0.1047f, 1.1445f, -0.0399f, 0f, 0f,
            -0.1047f, -0.2055f, 1.3101f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f
        )

        // 橘调胶片：暖色复古（R 提、B 压、对比略降）—— 日落、街景
        FilterType.ORANGE_FILM -> floatArrayOf(
            1.08f, 0.06f, 0.00f, 0f, 14f,
            0.00f, 1.00f, 0.00f, 0f, 6f,
            0.00f, 0.04f, 0.84f, 0f, -2f,
            0f, 0f, 0f, 1f, 0f
        )

        // 冷白青调：冷色干净（R 压、B 提、整体提亮）—— 夜景、城市灯光
        FilterType.COOL_CYAN -> floatArrayOf(
            0.93f, 0.00f, 0.02f, 0f, 6f,
            0.00f, 1.00f, 0.03f, 0f, 8f,
            0.00f, 0.03f, 1.12f, 0f, 12f,
            0f, 0f, 0f, 1f, 0f
        )
    }

    /**
     * 供 GL 着色器使用的 3×3 颜色变换部分（纯函数，供单元测试直接调用）。
     *
     * 取 4×5 矩阵的前 3 行、前 3 列（RGB ← RGB），**行主序** 9 个元素：
     * `[a00,a01,a02, a10,a11,a12, a20,a21,a22]`。
     *
     * 上传注意（🔴 2026-09-24 预览全黑教训）：**GLES 2.0 的 `glUniformMatrix3fv`
     * 不支持 `transpose=true`**（传 true 产生 GL_INVALID_OPERATION 且 uniform 不更新）。
     * 本方法返回**行主序**数组，GL 侧必须先转置成列主序再以 `transpose=false` 上传
     * （见 `GlFilterProcessor.transposeInto`）。
     */
    fun glColorMatrixFor(type: FilterType): FloatArray {
        val m = matrixFor(type)
        return floatArrayOf(
            m[0], m[1], m[2],
            m[5], m[6], m[7],
            m[10], m[11], m[12]
        )
    }

    /**
     * 供 GL 着色器使用的颜色偏移（纯函数，供单元测试直接调用）。
     *
     * 取 4×5 矩阵第 5 列的 RGB 三行，并**除以 255**（矩阵里是 0~255 尺度，
     * GL 颜色是 0~1 尺度）。
     */
    fun glColorOffsetFor(type: FilterType): FloatArray {
        val m = matrixFor(type)
        return floatArrayOf(m[4] / 255f, m[9] / 255f, m[14] / 255f)
    }

    // ===== 强度（M5-03 调色盘滑杆）=====

    /**
     * 按强度缩放后的 4×5 色彩矩阵（纯函数，**CPU 拍照路径用**）。
     *
     * 做法是朝 [IDENTITY] 插值：`t=0` 严格还原原图、`t=1` 为完整效果、中间平滑过渡。
     * 不能"矩阵乘以 t" —— 那得到的是**另一种色调**，不是"原色调变淡"。
     *
     * @param intensity 0~1（越界自动截断）
     */
    fun matrixFor(type: FilterType, intensity: Float): FloatArray {
        val base = matrixFor(type)
        val t = intensity.coerceIn(0f, 1f)
        val inv = 1f - t
        val out = FloatArray(base.size)
        for (i in base.indices) {
            out[i] = IDENTITY[i] * inv + base[i] * t
        }
        return out
    }

    /** GL 3×3 部分的恒等矩阵（RGB 不变），用于强度插值的"零强度端"。 */
    private val GL_IDENTITY_3X3 = floatArrayOf(
        1f, 0f, 0f,
        0f, 1f, 0f,
        0f, 0f, 1f
    )

    /**
     * 把 GL 3×3 颜色矩阵按强度向恒等插值（纯函数，供单元测试直接调用）。
     *
     * ## 为什么要插值而不是"直接乘 t"
     * 矩阵代表一次线性变换，"乘以 t" 得到的是**另一种色调**（变淡不是变弱）；
     * 只有朝**恒等矩阵插值**，才在数学上等价于"把这次变换按比例减弱" ——
     * `t=0` 时严格还原原图，`t=1` 时是完整效果，中间是平滑过渡。
     *
     * @param matrix [glColorMatrixFor] 的结果（行主序 9 个元素）
     * @param intensity 0~1（越界自动截断）
     */
    fun scaleGlMatrix(matrix: FloatArray, intensity: Float): FloatArray {
        require(matrix.size == 9) { "GL 颜色矩阵应为 9 个元素，实际 ${matrix.size}" }
        val t = intensity.coerceIn(0f, 1f)
        val inv = 1f - t
        val out = FloatArray(9)
        for (i in 0 until 9) {
            out[i] = GL_IDENTITY_3X3[i] * inv + matrix[i] * t
        }
        return out
    }

    /**
     * 按强度缩放 GL 颜色偏移（纯函数）。偏移的"零强度端"是 0，故直接乘 t。
     *
     * @param offset [glColorOffsetFor] 的结果（3 个元素）
     * @param intensity 0~1（越界自动截断）
     */
    fun scaleGlOffset(offset: FloatArray, intensity: Float): FloatArray {
        require(offset.size == 3) { "GL 颜色偏移应为 3 个元素，实际 ${offset.size}" }
        val t = intensity.coerceIn(0f, 1f)
        return floatArrayOf(offset[0] * t, offset[1] * t, offset[2] * t)
    }
}
