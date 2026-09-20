package com.zhimei.camera.ai.zoom

import com.zhimei.camera.ai.composition.GeometryRules

/**
 * 智能焦段推荐（M4-04）。
 *
 * ## 目标
 * 按「主体在画面里的大小」粗估距离，推荐合适的焦段：
 * **主体远（画面里很小）→ 长焦拉近**；**主体近（几乎撑满画面）→ 超广/主摄退开**。
 *
 * ## 距离怎么估
 * 用**主体框面积占整幅画面的比例**近似距离：面积占比 ∝ 1/距离²。
 * 占比越小说明主体离得越远，占比越大说明越近。归一化比例与分辨率无关。
 *
 * ## 焦段三档（与规格「超广/主摄/长焦」对应）
 * | 档位 | 触发条件 | 目标变焦 |
 * |---|---|---|
 * | 长焦 TELE | 主体占比 < [TELE_MAX_RATIO] | 2.0x（拉近远景） |
 * | 主摄 WIDE | 占比居中 | 1.0x（标准） |
 * | 超广 ULTRA_WIDE | 占比 > [ULTRA_MIN_RATIO] | 0.6x（退开收环境） |
 *
 * ## 防抖（两道，缺一不可）
 * 1. **滞回**：档位切换的进入/退出阈值不同（差一个 [HYSTERESIS] 带宽），
 *    占比在边界附近抖动时不会反复切档。
 * 2. **冷却**：[SWITCH_COOLDOWN_MS] 内最多切一次。变焦是会重建画幅的重操作，
 *    频繁切换既卡顿又晃眼。
 *
 * ## 设计约束
 * - **不依赖 Android 类**：输入用 [GeometryRules.SubjectBox]（纯数据类），JVM 单测直接跑。
 * - 本类**不打日志**：帧循环调用，日志由上层（MainActivity）在档位真正切换处记录。
 *
 * ## 阈值初值
 * 均为合理初值，**待真机调优**（真机上"多大算远、多大算近"的体感最佳）。
 */
object FocalRecommender {

    /** 焦段档位 */
    enum class FocalTier(val displayName: String, val targetZoom: Float) {
        /** 超广角：主体几乎撑满画面时退开，收进更多环境 */
        ULTRA_WIDE("超广", 0.6f),

        /** 主摄：标准焦段 */
        WIDE("主摄", 1.0f),

        /** 长焦：主体很远时拉近 */
        TELE("长焦", 2.0f)
    }

    // ===== 阈值（待真机调优）=====

    /** 主体占比低于此值视为「远」→ 长焦 */
    const val TELE_MAX_RATIO = 0.10f

    /** 主体占比高于此值视为「太近、几乎撑满」→ 超广 */
    const val ULTRA_MIN_RATIO = 0.55f

    /** 滞回带宽：切换阈值在此基础上 +/-(带宽)，避免边界抖动 */
    const val HYSTERESIS = 0.04f

    /** 档位切换冷却时间（毫秒）：变焦是重操作，不宜频繁 */
    const val SWITCH_COOLDOWN_MS = 2000L

    /** 推荐的起始档位（主摄） */
    val INITIAL: FocalTier = FocalTier.WIDE

    /**
     * 主体框面积占整幅画面的比例（纯函数，供单元测试直接调用）。
     *
     * @return 归一化面积占比（0~1）；框非法（负宽高）时返回 0
     */
    fun subjectRatio(box: GeometryRules.SubjectBox): Float {
        val w = box.right - box.left
        val h = box.bottom - box.top
        if (w <= 0f || h <= 0f) return 0f
        return (w * h).coerceIn(0f, 1f)
    }

    /**
     * 无滞回的理想档位（纯函数，供单元测试直接调用）。
     *
     * 仅用于参考/测试，实际切换请用 [next]（带滞回与冷却）。
     */
    fun tierFor(ratio: Float): FocalTier = when {
        ratio < TELE_MAX_RATIO -> FocalTier.TELE
        ratio > ULTRA_MIN_RATIO -> FocalTier.ULTRA_WIDE
        else -> FocalTier.WIDE
    }

    /**
     * 带滞回 + 冷却的档位决策（纯函数，供单元测试直接调用）。
     *
     * @param current 当前档位
     * @param ratio 本帧主体占比
     * @param sinceLastSwitchMs 距上次切换的毫秒数（冷却判断用）
     * @return 决策后的档位（冷却期内或不越过滞回带时保持 [current]）
     */
    fun next(current: FocalTier, ratio: Float, sinceLastSwitchMs: Long): FocalTier {
        // 冷却期内一律不切，避免频繁变焦
        if (sinceLastSwitchMs < SWITCH_COOLDOWN_MS) return current

        return when (current) {
            // 在长焦：要离开需要有明显变大（越过 TELE_MAX + 带宽）
            FocalTier.TELE ->
                if (ratio > TELE_MAX_RATIO + HYSTERESIS) tierFor(ratio) else FocalTier.TELE

            // 在超广：要离开需要有明显变小（越过 ULTRA_MIN - 带宽）
            FocalTier.ULTRA_WIDE ->
                if (ratio < ULTRA_MIN_RATIO - HYSTERESIS) tierFor(ratio) else FocalTier.ULTRA_WIDE

            // 在主摄：双向都用更严格的阈值（要明显越界才切）
            FocalTier.WIDE -> when {
                ratio < TELE_MAX_RATIO - HYSTERESIS -> FocalTier.TELE
                ratio > ULTRA_MIN_RATIO + HYSTERESIS -> FocalTier.ULTRA_WIDE
                else -> FocalTier.WIDE
            }
        }
    }

    /**
     * 档位 → 实际变焦倍数（纯函数，供单元测试直接调用）。
     *
     * 裁剪到硬件支持的范围 [minZoom, maxZoom]：
     * - 无超广能力的机型（minZoom=1.0）里，"超广"会被裁成 1.0x，等价主摄（降级）；
     * - 无长焦能力的机型里，2.0x 会变成数码变焦（受 maxZoom 限制）。
     *
     * @param minZoom 硬件最小变焦（来自 ZoomState）
     * @param maxZoom 硬件最大变焦（来自 ZoomState）
     */
    fun zoomRatioFor(tier: FocalTier, minZoom: Float, maxZoom: Float): Float {
        val lo = if (minZoom > 0f) minZoom else 1f
        val hi = if (maxZoom >= lo) maxZoom else lo
        return tier.targetZoom.coerceIn(lo, hi)
    }
}
