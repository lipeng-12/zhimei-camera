package com.zhimei.camera.ai.zoom

import com.zhimei.camera.ai.composition.GeometryRules
import com.zhimei.camera.ai.zoom.FocalRecommender.FocalTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    // ===== 主体框可信度守卫（2026-09-24 真机检测 R-2 修复）=====

    @Test
    fun `可信度_真机实测的误检框_判为不可信`() {
        // ★ 照抄真机日志：SubjectBox(left=0.59, top=0.92, right=0.73, bottom=0.99)
        //   这就是那个"把画面自动数码变焦放大"的元凶框：贴着画面最底部、只占约 1%
        val misdetected = GeometryRules.SubjectBox(0.59f, 0.92f, 0.73f, 0.99f)
        assertFalse("贴底的小框必须被判为不可信，否则会误触发数码变焦", FocalRecommender.isTrustworthySubject(misdetected))
    }

    @Test
    fun `可信度_画面中央的正常主体_判为可信`() {
        val normal = GeometryRules.SubjectBox(0.3f, 0.25f, 0.7f, 0.75f)
        assertTrue(FocalRecommender.isTrustworthySubject(normal))
    }

    @Test
    fun `可信度_贴顶的框_判为不可信`() {
        // bottom=0.10 < MIN_TRUSTED_BOTTOM(0.15)：多半是天空/天花板纹理
        val topStrip = GeometryRules.SubjectBox(0.2f, 0.0f, 0.8f, 0.10f)
        assertFalse(FocalRecommender.isTrustworthySubject(topStrip))
    }

    @Test
    fun `可信度_占比小到噪声级别_判为不可信`() {
        // 0.02 × 0.02 = 0.0004 < MIN_TRUSTED_RATIO(0.003)
        val tiny = GeometryRules.SubjectBox(0.5f, 0.5f, 0.52f, 0.52f)
        assertFalse(FocalRecommender.isTrustworthySubject(tiny))
    }

    @Test
    fun `可信度_贴底边界值_恰好0点85仍可信`() {
        // 判据是 `> MAX_TRUSTED_TOP`，所以恰好等于阈值仍算可信（边界含在内）
        val onEdge = GeometryRules.SubjectBox(0.3f, 0.85f, 0.7f, 1.0f)
        assertTrue(FocalRecommender.isTrustworthySubject(onEdge))
    }

    @Test
    fun `可信度_全屏框_判为可信`() {
        assertTrue(FocalRecommender.isTrustworthySubject(GeometryRules.SubjectBox(0f, 0f, 1f, 1f)))
    }

    @Test
    fun `可信度_小但可信的远景主体_仍判为可信`() {
        // 占比 1.5% > MIN_TRUSTED_RATIO(0.3%)，且四边都不贴边 —— 这是"真的离得远"，
        // 应当允许焦段推荐。与上面那个"贴底小框"的误检区分开，避免守卫误伤正常功能。
        val distant = GeometryRules.SubjectBox(0.45f, 0.40f, 0.60f, 0.50f)
        assertTrue(FocalRecommender.isTrustworthySubject(distant))
    }
}
