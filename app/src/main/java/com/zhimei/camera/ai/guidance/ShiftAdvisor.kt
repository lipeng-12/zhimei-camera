package com.zhimei.camera.ai.guidance

import com.zhimei.camera.ai.composition.GeometryRules
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * 位移方向映射器（M3-02）。
 *
 * 把「主体当前在哪 vs 理想位置（三分交点）在哪」映射成通俗的位移指引：
 * **方向**（上/下/左/右 + 四个对角）+ **距离档位**（已对齐/近/中/远）。
 *
 * ## 为什么需要它
 * 取景引导不能只说"没对齐"，得告诉用户**往哪挪、挪多少**。M2-01 的 [GeometryRules]
 * 只算出"离最近交点差多远"（一个标量），本类把这个标量拆成「方向 + 档位」，
 * 供 M3-05 渲染成"向右移一点"这类提示。
 *
 * ## 方向判定（8 扇区）
 * 用位移向量 `(dx, dy)` 的角度分 8 个 45° 扇区。注意屏幕坐标 **y 向下**：
 * - `dx > 0` 目标在右 → 向右移；`dx < 0` → 向左移
 * - `dy > 0` 目标在下（屏幕下方）→ 向下移；`dy < 0` → 向上移
 * 对角方向由两者组合。已对齐（距离极近）时方向收敛为 [Direction.NONE]。
 *
 * ## 距离档位（归一化）
 * 位移按画面宽高归一化后取欧氏距离 `hypot(dx/width, dy/height)`，
 * 范围约 0（中心）~ 0.707（角落）。档位阈值见 [ALIGNED_THRESHOLD] 等常量，
 * 与分辨率无关，跨机型一致。
 *
 * ## 设计约束
 * - **不依赖任何 Android 类**，只收自有数据类 [GeometryRules.SubjectBox] / [GeometryRules.Point]
 *   与 `Float` —— JVM 单测可直接跑（延续 M2 的模式）。
 * - 本类**不打日志**：会在帧循环里高频调用（M3-05 接入后），打日志严重刷屏。
 *   日志由上层在"业务里程碑"（提示文字变化）处记录。
 *
 * ## 参考
 * 三分法把画面横/纵各三等分，4 个交点是视觉重心（见 [GeometryRules.thirdsIntersections]）。
 */
object ShiftAdvisor {

    /** 距离档位：已对齐 / 近（微调）/ 中（明显偏移）/ 远（大幅移动） */
    enum class DistanceLevel {
        ALIGNED, NEAR, MEDIUM, FAR
    }

    /** 位移方向：四个主轴 + 四个对角 + 无（已对齐） */
    enum class Direction {
        LEFT, RIGHT, UP, DOWN,
        UP_LEFT, UP_RIGHT, DOWN_LEFT, DOWN_RIGHT,
        NONE
    }

    /** 已对齐阈值（归一化距离 < 此值视为无需移动）。约 3% 画面，与 M2-07 对齐状态机口径接近。 */
    const val ALIGNED_THRESHOLD = 0.03f

    /** 近档阈值（归一化距离 < 此值视为"微调"） */
    const val NEAR_THRESHOLD = 0.12f

    /** 中档阈值（归一化距离 < 此值视为"明显偏移"），≥ 此值为"大幅移动" */
    const val MEDIUM_THRESHOLD = 0.30f

    /**
     * 一条位移指引：方向 + 距离档位 + 归一化距离（用于调试/后续强度量化）。
     */
    data class Shift(
        val direction: Direction,
        val level: DistanceLevel,
        val normalizedDistance: Float
    ) {
        /** 是否已对齐（无需移动） */
        val isAligned: Boolean get() = level == DistanceLevel.ALIGNED
    }

    /**
     * 位移方向（纯函数，供单元测试直接调用）。
     *
     * @param dx 目标 x − 主体中心 x（屏幕坐标，正值 = 目标在右）
     * @param dy 目标 y − 主体中心 y（屏幕坐标，正值 = 目标在下）
     * @return 8 扇区方向；向量长度为零时返回 [Direction.NONE]
     */
    fun directionOf(dx: Float, dy: Float): Direction {
        if (dx == 0f && dy == 0f) return Direction.NONE
        val angleDeg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
        return when {
            angleDeg > 157.5f || angleDeg <= -157.5f -> Direction.LEFT
            angleDeg > 112.5f -> Direction.DOWN_LEFT
            angleDeg > 67.5f -> Direction.DOWN
            angleDeg > 22.5f -> Direction.DOWN_RIGHT
            angleDeg > -22.5f -> Direction.RIGHT
            angleDeg > -67.5f -> Direction.UP_RIGHT
            angleDeg > -112.5f -> Direction.UP
            angleDeg > -157.5f -> Direction.UP_LEFT
            else -> Direction.LEFT
        }
    }

    /**
     * 归一化距离（纯函数，供单元测试直接调用）。
     *
     * 归一化距离 = hypot(dx/width, dy/height)，与分辨率无关。
     *
     * @param dx 目标 x − 主体中心 x（像素）
     * @param dy 目标 y − 主体中心 y（像素）
     * @param width 画面宽（像素），必须为正
     * @param height 画面高（像素），必须为正
     */
    fun normalizedDistance(dx: Float, dy: Float, width: Float, height: Float): Float {
        require(width > 0f && height > 0f) { "画面宽高必须为正: ${width}x$height" }
        val nx = dx / width
        val ny = dy / height
        return hypot(nx.toDouble(), ny.toDouble()).toFloat()
    }

    /**
     * 核心入口：主体当前位置 vs 目标点，输出位移指引。
     *
     * @param subject 主体框（用其中心点代表当前位置）
     * @param target 理想位置（如三分交点，归一化或像素坐标皆可，与 [subject] 同坐标系）
     * @param width 画面宽，用于距离归一化
     * @param height 画面高，用于距离归一化
     * @return 方向 + 档位；已对齐时方向为 [Direction.NONE]
     */
    fun advise(
        subject: GeometryRules.SubjectBox,
        target: GeometryRules.Point,
        width: Float,
        height: Float
    ): Shift {
        val dx = target.x - subject.centerX
        val dy = target.y - subject.centerY
        val dist = normalizedDistance(dx, dy, width, height)
        val level = when {
            dist < ALIGNED_THRESHOLD -> DistanceLevel.ALIGNED
            dist < NEAR_THRESHOLD -> DistanceLevel.NEAR
            dist < MEDIUM_THRESHOLD -> DistanceLevel.MEDIUM
            else -> DistanceLevel.FAR
        }
        val direction = if (level == DistanceLevel.ALIGNED) Direction.NONE else directionOf(dx, dy)
        return Shift(direction, level, dist)
    }

    /**
     * 便捷入口：主体相对「最近的三分交点」的位移指引。
     *
     * 三分构图是最常用的拍人构图（人脸/主体落三分交点），本方法先把最近三分交点
     * 找出来（复用 [GeometryRules.nearestAnchor]），再走 [advise]。
     */
    fun adviseToNearestThird(
        subject: GeometryRules.SubjectBox,
        width: Float,
        height: Float
    ): Shift {
        val anchors = GeometryRules.thirdsIntersections(width, height)
        val target = GeometryRules.nearestAnchor(subject, anchors)
        return advise(subject, target, width, height)
    }
}
