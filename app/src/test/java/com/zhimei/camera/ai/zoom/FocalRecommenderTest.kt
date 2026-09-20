package com.zhimei.camera.ai.zoom

import com.zhimei.camera.ai.composition.GeometryRules
import com.zhimei.camera.ai.zoom.FocalRecommender.FocalTier
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * M4-04 智能焦段推荐的单元测试。
 *
 * 全部为纯函数，JVM 直接跑（不依赖 Android）。
 * 覆盖：占比计算、三档映射、滞回防抖、冷却、变焦倍数裁剪。
 */
class FocalRecommenderTest {

    // 冷却已过用的时间（大于 SWITCH_COOLDOWN_MS）
    private val afterCooldown = FocalRecommender.SWITCH_COOLDOWN_MS + 1

    // ===== 占比计算 =====

    @Test
    fun `占比_全屏_为1`() {
        assertEquals(1f, FocalRecommender.subjectRatio(GeometryRules.SubjectBox(0f, 0f, 1f, 1f)), 1e-5f)
    }

    @Test
    fun `占比_半宽半高_为四分之一`() {
        // 0.5 × 0.5 = 0.25
        assertEquals(0.25f, FocalRecommender.subjectRatio(GeometryRules.SubjectBox(0.25f, 0.25f, 0.75f, 0.75f)), 1e-5f)
    }

    @Test
    fun `占比_退化框_为0`() {
        // 宽为 0 的退化框
        assertEquals(0f, FocalRecommender.subjectRatio(GeometryRules.SubjectBox(0.5f, 0.5f, 0.5f, 0.5f)), 1e-5f)
    }

    @Test
    fun `占比_负宽高_为0`() {
        assertEquals(0f, FocalRecommender.subjectRatio(GeometryRules.SubjectBox(0.8f, 0.8f, 0.2f, 0.2f)), 1e-5f)
    }

    // ===== 三档映射（无滞回）=====

    @Test
    fun `映射_主体远_为长焦`() {
        assertEquals(FocalTier.TELE, FocalRecommender.tierFor(0.05f))
    }

    @Test
    fun `映射_主体适中_为主摄`() {
        assertEquals(FocalTier.WIDE, FocalRecommender.tierFor(0.30f))
    }

    @Test
    fun `映射_主体撑满_为超广`() {
        assertEquals(FocalTier.ULTRA_WIDE, FocalRecommender.tierFor(0.70f))
    }

    @Test
    fun `映射_恰在长焦阈值_归主摄`() {
        // 阈值是「小于才判长焦」，等于阈值归主摄
        assertEquals(FocalTier.WIDE, FocalRecommender.tierFor(FocalRecommender.TELE_MAX_RATIO))
    }

    @Test
    fun `映射_恰在超广阈值_归主摄`() {
        assertEquals(FocalTier.WIDE, FocalRecommender.tierFor(FocalRecommender.ULTRA_MIN_RATIO))
    }

    // ===== 冷却 =====

    @Test
    fun `冷却期内_远_仍保持主摄`() {
        val next = FocalRecommender.next(FocalTier.WIDE, 0.02f, 0L)
        assertEquals(FocalTier.WIDE, next)
    }

    @Test
    fun `冷却期内_近_仍保持主摄`() {
        val next = FocalRecommender.next(FocalTier.WIDE, 0.90f, 100L)
        assertEquals(FocalTier.WIDE, next)
    }

    // ===== 冷却过后的正常切换 =====

    @Test
    fun `冷却过后_主体远_切长焦`() {
        assertEquals(FocalTier.TELE, FocalRecommender.next(FocalTier.WIDE, 0.03f, afterCooldown))
    }

    @Test
    fun `冷却过后_主体撑满_切超广`() {
        assertEquals(FocalTier.ULTRA_WIDE, FocalRecommender.next(FocalTier.WIDE, 0.80f, afterCooldown))
    }

    // ===== 滞回（当前在长焦）=====

    @Test
    fun `在长焦_占比略升未越滞回带_保持长焦`() {
        // TELE_MAX + H = 0.14，此处 0.12 未越过 → 保持
        assertEquals(FocalTier.TELE, FocalRecommender.next(FocalTier.TELE, 0.12f, afterCooldown))
    }

    @Test
    fun `在长焦_占比明显升高越过滞回带_回主摄`() {
        // 0.15 > 0.14 → tierFor(0.15) = WIDE
        assertEquals(FocalTier.WIDE, FocalRecommender.next(FocalTier.TELE, 0.15f, afterCooldown))
    }

    // ===== 滞回（当前在主摄）=====

    @Test
    fun `在主摄_占比略降未越滞回带_保持主摄`() {
        // TELE_MAX - H = 0.06，此处 0.07 > 0.06 未越过 → 保持
        assertEquals(FocalTier.WIDE, FocalRecommender.next(FocalTier.WIDE, 0.07f, afterCooldown))
    }

    @Test
    fun `在主摄_占比明显降低越过滞回带_切长焦`() {
        // 0.05 < 0.06 → 切长焦
        assertEquals(FocalTier.TELE, FocalRecommender.next(FocalTier.WIDE, 0.05f, afterCooldown))
    }

    // ===== 滞回（当前在超广）=====

    @Test
    fun `在超广_占比略降未越滞回带_保持超广`() {
        // ULTRA_MIN - H = 0.51，此处 0.52 > 0.51 未越过 → 保持
        assertEquals(FocalTier.ULTRA_WIDE, FocalRecommender.next(FocalTier.ULTRA_WIDE, 0.52f, afterCooldown))
    }

    @Test
    fun `在超广_占比明显降低越过滞回带_回主摄`() {
        // 0.50 < 0.51 → tierFor(0.50) = WIDE
        assertEquals(FocalTier.WIDE, FocalRecommender.next(FocalTier.ULTRA_WIDE, 0.50f, afterCooldown))
    }

    // ===== 变焦倍数裁剪 =====

    @Test
    fun `变焦_长焦_正常范围取2倍`() {
        assertEquals(2.0f, FocalRecommender.zoomRatioFor(FocalTier.TELE, 1.0f, 8.0f), 1e-5f)
    }

    @Test
    fun `变焦_长焦_无长焦能力裁到最大`() {
        // maxZoom=1.2（只能数码变焦一点）→ 裁到 1.2
        assertEquals(1.2f, FocalRecommender.zoomRatioFor(FocalTier.TELE, 1.0f, 1.2f), 1e-5f)
    }

    @Test
    fun `变焦_超广_支持超广取0点6倍`() {
        assertEquals(0.6f, FocalRecommender.zoomRatioFor(FocalTier.ULTRA_WIDE, 0.5f, 8.0f), 1e-5f)
    }

    @Test
    fun `变焦_超广_不支持超广裁到最小_等价主摄`() {
        // 无超广能力（minZoom=1.0）→ 裁到 1.0，等价主摄（降级）
        assertEquals(1.0f, FocalRecommender.zoomRatioFor(FocalTier.ULTRA_WIDE, 1.0f, 8.0f), 1e-5f)
    }

    @Test
    fun `变焦_主摄_恒为1倍`() {
        assertEquals(1.0f, FocalRecommender.zoomRatioFor(FocalTier.WIDE, 0.5f, 8.0f), 1e-5f)
        assertEquals(1.0f, FocalRecommender.zoomRatioFor(FocalTier.WIDE, 1.0f, 8.0f), 1e-5f)
    }
}
