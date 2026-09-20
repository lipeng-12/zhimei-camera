package com.zhimei.camera.ai.composition

import kotlin.math.abs
import kotlin.math.hypot

/**
 * 几何构图规则引擎（M2-01）。
 *
 * 把「三分线交点 / 黄金分割点 / 水平线检测 / 主体框与交点偏差」等构图规则
 * 从绘制代码里剥离成**纯函数**，便于单元测试（本项目第一个 JVM 单测）。
 *
 * ## 设计约束
 * - **不依赖任何 Android 类**（Canvas / View / Paint / Rect 都不碰），只收
 *   `Float` 与自有的数据类 —— 这样 JVM 单元测试无需 Robolectric 即可直接运行。
 * - 所有坐标用**绝对像素**，由调用方传入画面宽高（后续 M2-05 AR 图层再把
 *   像素坐标映射到屏幕）。
 * - 比例常量（黄金比、三分份数）集中定义，避免魔法数散落各处。
 *
 * ## 日志约定
 * 本类**不打日志**：这些纯函数在 M2-04/M2-05 会被**每帧调用多次**（多个候选框 ×
 * 多个锚点），打日志会严重刷屏（违反"不在高频路径打日志"原则）。日志由上层
 * 调用方在"业务里程碑"处记录。
 *
 * ## 参考
 * 三分法把画面横/纵各三等分，4 个交叉点是视觉重心；黄金分割用 φ≈1.618 定位
 * 4 个"黄金点"，比三分点更靠中心、视觉更柔和。
 */
object GeometryRules {

    /** 黄金分割比例 φ ≈ 1.618 */
    const val GOLDEN_RATIO = 1.6180339887f

    /** 三分法把画面等分的份数 */
    const val THIRDS_DIVISIONS = 3

    /** 二维点（绝对像素坐标） */
    data class Point(val x: Float, val y: Float)

    /**
     * 轴对齐的主体包围框（绝对像素坐标）。
     *
     * 来源：后续 M2-02 显著性/主体检测模型输出的主体热力图 → 包围框。
     * 本类只关心它的几何属性（中心点、宽高），不关心它怎么来的。
     */
    data class SubjectBox(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
        val centerX: Float get() = (left + right) / 2f
        val centerY: Float get() = (top + bottom) / 2f
        val center: Point get() = Point(centerX, centerY)

        /** 是否合法（宽高均为正） */
        val isValid: Boolean get() = width > 0f && height > 0f
    }

    // ===== 三分线交点 =====

    /**
     * 计算三分法构图的 4 个交点（两条竖三分线与两条横三分线的交叉点）。
     *
     * 返回顺序固定为：左上、右上、左下、右下。
     *
     * @param width  画面宽（像素），必须为正
     * @param height 画面高（像素），必须为正
     */
    fun thirdsIntersections(width: Float, height: Float): List<Point> {
        require(width > 0f && height > 0f) { "画面宽高必须为正: ${width}x$height" }
        val x1 = width / THIRDS_DIVISIONS
        val x2 = width * 2f / THIRDS_DIVISIONS
        val y1 = height / THIRDS_DIVISIONS
        val y2 = height * 2f / THIRDS_DIVISIONS
        return listOf(
            Point(x1, y1), Point(x2, y1),
            Point(x1, y2), Point(x2, y2)
        )
    }

    // ===== 黄金分割点 =====

    /**
     * 计算黄金分割构图的 4 个"黄金点"。
     *
     * 黄金分割线距边缘 = 边长 / φ，因此：
     * - 竖向黄金线在 x = width/φ 与 x = width - width/φ
     * - 横向黄金线在 y = height/φ 与 y = height - height/φ
     *
     * 返回顺序固定为：左上、右上、左下、右下。
     */
    fun goldenRatioPoints(width: Float, height: Float): List<Point> {
        require(width > 0f && height > 0f) { "画面宽高必须为正: ${width}x$height" }
        val gx = width / GOLDEN_RATIO
        val gy = height / GOLDEN_RATIO
        return listOf(
            Point(gx, gy), Point(width - gx, gy),
            Point(gx, height - gy), Point(width - gx, height - gy)
        )
    }

    // ===== 水平线检测 =====

    /**
     * 计算一条"水平线"偏离最近三分线的归一化偏差。
     *
     * 摄影里"水平线放三分线"很常用：地平线/海平线对齐上三分线（天空占 1/3）
     * 或下三分线（地面占 1/3）。给定水平线的 y 坐标，本函数返回它离最近三分线
     * （y = height/3 或 height*2/3）的距离，再按画面高归一化到 [0, 1/6]。
     *
     * 值越小说明水平线越贴近三分线（越"正"）。
     *
     * @param horizonY 水平线的 y 坐标（像素）
     * @param height   画面高（像素），必须为正
     */
    fun horizonOffsetRatio(horizonY: Float, height: Float): Float {
        require(height > 0f) { "画面高度必须为正: height=$height" }
        val upper = height / THIRDS_DIVISIONS
        val lower = height * 2f / THIRDS_DIVISIONS
        val nearest = if (abs(horizonY - upper) <= abs(horizonY - lower)) upper else lower
        return abs(horizonY - nearest) / height
    }

    /**
     * 计算一条线段（两个端点）相对水平方向的倾斜角（弧度）。
     *
     * 返回 [0, π/2]：0 表示完全水平，π/2 表示完全垂直。
     * 用于后续判断"地平线是否拍歪了"。
     */
    fun tiltAngle(start: Point, end: Point): Float {
        val dx = end.x - start.x
        val dy = end.y - start.y
        if (dx == 0f && dy == 0f) return 0f
        val halfPi = Math.PI.toFloat() / 2f
        val rad = abs(Math.atan2(dy.toDouble(), dx.toDouble())).toFloat()
        return if (rad > halfPi) Math.PI.toFloat() - rad else rad
    }

    // ===== 主体框与交点偏差 =====

    /**
     * 计算主体框中心到最近构图交点的距离（像素）。
     *
     * 偏差越小，说明主体越贴近某个构图交点（越"对齐"）。
     *
     * @param anchors 构图交点列表（如 [thirdsIntersections] 的结果）
     * @return 最近距离；[anchors] 为空时返回 [Float.MAX_VALUE]（哨兵，表示"永远无法对齐"）
     */
    fun nearestAnchorDistance(box: SubjectBox, anchors: List<Point>): Float {
        if (anchors.isEmpty()) return Float.MAX_VALUE
        val c = box.center
        return anchors.minOf { distance(c, it) }
    }

    /**
     * 返回主体框中心最近的构图交点。
     *
     * @throws IllegalArgumentException 当 [anchors] 为空
     */
    fun nearestAnchor(box: SubjectBox, anchors: List<Point>): Point {
        require(anchors.isNotEmpty()) { "构图交点列表不能为空" }
        val c = box.center
        return anchors.minByOrNull { distance(c, it) }!!
    }

    // ===== 对齐判定 =====

    /**
     * 判断主体是否"对齐"到某个构图交点：中心到最近交点的距离 ≤ [tolerance]。
     *
     * @param tolerance 容差（像素），建议取画面较短边的 5% 左右。
     */
    fun isAligned(box: SubjectBox, anchors: List<Point>, tolerance: Float): Boolean {
        return nearestAnchorDistance(box, anchors) <= tolerance
    }

    // ===== 基础几何 =====

    /** 两点欧氏距离（像素） */
    fun distance(a: Point, b: Point): Float {
        return hypot((a.x - b.x).toDouble(), (a.y - b.y).toDouble()).toFloat()
    }
}
