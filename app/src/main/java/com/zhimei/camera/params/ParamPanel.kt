package com.zhimei.camera.params

import com.zhimei.camera.params.ParameterManager.WhiteBalance

/**
 * 取景页底部参数条（2026-10-04 改版）的**纯数据定义与逻辑**。
 *
 * ## 为什么单独拆一个文件
 * 老表把右侧竖排面板改成「底部：点参数名 → 只出那一条横向滑杆」。
 * 这样"有几个参数、各叫什么、取值范围与步长是多少、值怎么显示"就成了一份**数据表**，
 * 与"怎么画、怎么绑监听"（在 MainActivity 里）分开 —— 后续加参数只改这里，
 * 且这份表可以直接 JVM 单测（不碰 Android 类）。
 *
 * ## 与 [ParameterManager] 的关系
 * 本文件只描述**界面层**的参数条目；真正的参数值仍由 [ParameterManager] 持有与下发。
 * 条目里的 `from/to/step` 与 ParameterManager 的裁剪范围必须一致
 * （曝光走硬件范围由它自己 clamp；饱和度/对比度/锐度是 ±20），
 * [ParamKindTest] 会把这条契约钉住。
 */
object ParamPanel {

    /** 底部参数条支持的参数种类。顺序即界面排列顺序。 */
    enum class ParamKind(val label: String, val from: Float, val to: Float, val step: Float) {
        /** 曝光补偿：硬件可调，档位 0.5 */
        EXPOSURE("曝光", -2f, 2f, 0.5f),

        /** 饱和度：拍照时烘焙，整数档 5 */
        SATURATION("饱和度", -20f, 20f, 5f),

        /** 对比度：拍照时烘焙，整数档 5 */
        CONTRAST("对比度", -20f, 20f, 5f),

        /** 锐度：拍照时卷积，整数档 5 */
        SHARPNESS("锐度", -20f, 20f, 5f),

        /** 白平衡：不适用滑杆（枚举值），选中后弹列表 —— 见 [isSlider] */
        WHITE_BALANCE("白平衡", 0f, 0f, 0f);

        /** 是否用横向滑杆调整（白平衡是否）。 */
        val isSlider: Boolean get() = this != WHITE_BALANCE
    }

    /** 可选参数列表（界面按此顺序渲染参数名）。 */
    val kinds: List<ParamKind> = ParamKind.values().toList()

    /**
     * 参数值的显示文本（纯函数，单测覆盖）。
     *
     * 口径：
     * - 曝光有小数档（0.5 步长），显示带一位小数并带正负号（如 `+1.5`）；0 显示 `0`。
     * - 饱和度/对比度/锐度是整数档，显示不带小数（如 `+15`）；0 显示 `0`。
     */
    fun formatValue(kind: ParamKind, value: Float): String {
        val rounded = Math.round(value * 10f) / 10f
        return when {
            rounded == 0f -> "0"
            kind == ParamKind.EXPOSURE -> {
                val sign = if (rounded > 0f) "+" else "-"
                val abs = Math.abs(rounded)
                // 整数值不显示 ".0"（+2 而不是 +2.0），半档才带小数
                if (abs == Math.floor(abs.toDouble()).toFloat()) {
                    "$sign${abs.toInt()}"
                } else {
                    "$sign$abs"
                }
            }
            else -> {
                val sign = if (rounded > 0f) "+" else "-"
                "$sign${Math.abs(rounded).toInt()}"
            }
        }
    }

    /**
     * 把滑杆的浮点值转成交给 [ParameterManager] 的整数值。
     *
     * 饱和度/对比度/锐度本就按整数工作，四舍五入；曝光同理
     * （ParameterManager 会按硬件范围自行 clamp）。
     */
    fun toManagerValue(value: Float): Int = Math.round(value)

    /**
     * 从当前生效的取值反推滑杆位置。
     *
     * 曝光用硬件档位（可能超出 ±2，若超出则夹回，避免滑杆越界崩溃）；
     * 白平衡返回 0（它不用滑杆）。
     */
    fun sliderPosition(kind: ParamKind, current: Int): Float =
        current.toFloat().coerceIn(kind.from, kind.to)

    /** 白平衡档位 vs [WhiteBalance] 枚举的映射（底部参数条弹列表用）。 */
    fun whiteBalanceOptions(): List<WhiteBalance> = WhiteBalance.values().toList()

    /**
     * 白平衡的简称（滑杆行右侧显示用）。
     *
     * 枚举的 `displayName` 最长是 3 个字（白炽灯/荧光灯），直接显示不截断。
     */
    fun whiteBalanceLabel(wb: WhiteBalance): String = wb.displayName
}
