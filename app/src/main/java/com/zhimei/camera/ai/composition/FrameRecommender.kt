package com.zhimei.camera.ai.composition

import com.zhimei.camera.ai.composition.GeometryRules.Point
import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import kotlin.math.sqrt

/**
 * 取景框推荐器（M2-04）。
 *
 * 把 M2-01（几何规则）、M2-02（主体检测）、M2-03（美学打分）三件套拼起来：
 * 给定已检测到的主体框，算出「建议把主体放在哪个构图点」，输出推荐框。
 *
 * ## 算法流程
 * 1. **生成候选锚点**（[candidateAnchors]）：三分线交点 + 黄金分割点，共 8 个。
 *    每个锚点附带"构图质量"（黄金点略高于三分点 —— 黄金分割视觉上更柔和高级）。
 * 2. **选最佳锚点**（[bestAnchor]）：综合「就近」（主体离哪个锚点近，移动最少）
 *    与「构图质量」（黄金点略优）选出最佳，避免推荐一个要用户大幅移动手机的位置。
 * 3. **构造推荐框**（[recommendFrame]）：主体框平移到该锚点（大小不变），并夹回画面内。
 * 4. **时间平滑 + 滞回**（[smoothFrame]）：逐帧推荐会因主体检测的微小抖动而跳动，
 *    用滞回阈值去抖（变化小于阈值保持旧框）+ EMA 平滑（渐变过渡）。
 *
 * ## 纯函数与可测试性
 * 全部是**纯函数**（object 静态方法，不持状态），可直接 JVM 单测。
 * 平滑状态（上一帧的框）由调用方维护 —— 本类只算"给定 prev/current 后返回什么"。
 *
 * ## 坐标
 * 主体框与锚点都用**归一化坐标（0~1）**，与 [com.zhimei.camera.ai.subject.SubjectDetector]
 * 的输出一致；M2-05 AR 图层再映射到屏幕像素。
 *
 * ## 日志约定
 * 纯函数不打日志（会被高频调用）。日志由上层调用方（M2-05 渲染循环）记录。
 */
object FrameRecommender {

    /** 构图锚点：坐标（归一化）+ 质量（0~1） */
    data class Anchor(val point: Point, val quality: Float)

    /** 就近（移动成本）权重，剩余权重给构图质量 */
    const val MOVE_WEIGHT = 0.6f

    /** 三分线交点的构图质量 */
    const val QUALITY_THIRDS = 0.9f

    /** 黄金分割点的构图质量 */
    const val QUALITY_GOLDEN = 1.0f

    /** 归一化坐标下的最大距离（(0,0) 到 (1,1) = √2） */
    const val MAX_DIST = 1.41421356f

    /** 默认平滑系数（EMA α） */
    const val DEFAULT_ALPHA = 0.35f

    /** 默认滞回阈值（归一化距离）：新旧推荐框中心距离小于此值则保持旧框，避免来回跳 */
    const val DEFAULT_HYSTERESIS = 0.02f

    /**
     * 生成候选锚点（归一化坐标）：先 4 个三分线交点，再 4 个黄金分割点，共 8 个。
     *
     * 返回顺序固定：三分（左上、右上、左下、右下）→ 黄金（同序），便于测试断言。
     */
    fun candidateAnchors(): List<Anchor> {
        val thirds = listOf(1f / GeometryRules.THIRDS_DIVISIONS, 2f / GeometryRules.THIRDS_DIVISIONS)
        val golden = listOf(
            1f / GeometryRules.GOLDEN_RATIO,
            1f - 1f / GeometryRules.GOLDEN_RATIO
        )
        val result = mutableListOf<Anchor>()
        for (x in thirds) for (y in thirds) {
            result.add(Anchor(Point(x, y), QUALITY_THIRDS))
        }
        for (x in golden) for (y in golden) {
            result.add(Anchor(Point(x, y), QUALITY_GOLDEN))
        }
        return result
    }

    /**
     * 选出最佳锚点（纯函数）。
     *
     * 打分 = `moveWeight × 就近分 + (1 - moveWeight) × 构图质量`，取最高者。
     * - 就近分 = `1 - 主体中心到锚点距离 / MAX_DIST`（越近越高）
     * - 构图质量 = 黄金点 1.0、三分点 0.9（黄金点略优）
     *
     * @param subjectBox 当前主体框（归一化）
     * @param anchors    候选锚点（[candidateAnchors] 的结果）
     * @param moveWeight 就近权重（0~1），越大越倾向"离得近的锚点"
     */
    fun bestAnchor(
        subjectBox: SubjectBox,
        anchors: List<Anchor>,
        moveWeight: Float = MOVE_WEIGHT
    ): Anchor {
        require(anchors.isNotEmpty()) { "候选锚点列表不能为空" }
        val center = subjectBox.center
        val w = moveWeight.coerceIn(0f, 1f)
        return anchors.maxByOrNull { a ->
            val moveDist = GeometryRules.distance(center, a.point)
            val moveScore = (1f - moveDist / MAX_DIST).coerceIn(0f, 1f)
            w * moveScore + (1f - w) * a.quality
        } ?: anchors.first()
    }

    /**
     * 构造推荐框：把主体框平移到 [anchor]（中心对齐），大小不变，并夹回画面 [0,1] 内。
     */
    fun recommendFrame(subjectBox: SubjectBox, anchor: Point): SubjectBox {
        val w = subjectBox.width
        val h = subjectBox.height
        val left = (anchor.x - w / 2f).coerceIn(0f, 1f - w)
        val top = (anchor.y - h / 2f).coerceIn(0f, 1f - h)
        return SubjectBox(left, top, left + w, top + h)
    }

    /**
     * 时间平滑 + 滞回（纯函数）。
     *
     * 先滞回去抖：新旧推荐框中心距离 < [hysteresis] 时**保持旧框**（抑制微小抖动）；
     * 否则做 EMA 平滑：`new = prev × (1-α) + current × α`。
     *
     * @param prev       上一帧推荐框（首次为 null，直接返回 current 副本）
     * @param current    本帧推荐框
     * @param alpha      平滑系数（0~1），越界收敛到 [0,1]
     * @param hysteresis 滞回阈值（归一化距离），< 0 表示禁用滞回
     */
    fun smoothFrame(
        prev: SubjectBox?,
        current: SubjectBox,
        alpha: Float = DEFAULT_ALPHA,
        hysteresis: Float = DEFAULT_HYSTERESIS
    ): SubjectBox {
        val p = prev ?: return current.copy()
        // 滞回：中心移动距离小于阈值 → 保持旧框，抑制抖动
        if (hysteresis >= 0f && GeometryRules.distance(p.center, current.center) < hysteresis) {
            return p
        }
        val a = alpha.coerceIn(0f, 1f)
        val b = 1f - a
        return SubjectBox(
            left = p.left * b + current.left * a,
            top = p.top * b + current.top * a,
            right = p.right * b + current.right * a,
            bottom = p.bottom * b + current.bottom * a
        )
    }
}
