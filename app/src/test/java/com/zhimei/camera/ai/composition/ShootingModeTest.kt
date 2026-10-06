package com.zhimei.camera.ai.composition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [ShootingMode] 的单元测试（拍人 / 拍景 两档手动切换）。
 *
 * ## 2026-10-06 的改动
 * 老表要求去掉「自动」档，从三档改为两档。相应的用例重写：
 * - 循环从"三下一圈"变为"点一下必到另一档、两下回原点"
 * - 删除全部"自动档"用例
 * - ★ 补一条**旧数据兼容**用例：老版本存过 `"AUTO"`，删档之后必须安静回落到默认，
 *   不许抛异常、也不许读到脏值（这是删枚举项最容易踩的坑）
 *
 * ## 钉住的两条关键行为（错了用户会困惑）
 * 1. **拍人模式下没有可信人像主体时不许退化成拍景**
 *    —— 用户按了"拍人"，结果相机偷偷给他拍景，他会以为开关坏了；
 * 2. **拍景模式下必须忽略人像主体**
 *    —— 这是老表原话"拍景则相反"的字面含义，否则镜头里路过一个人就跳走了。
 */
class ShootingModeTest {

    // ===== 切换 =====

    @Test
    fun `点一下必到另一档`() {
        assertEquals(ShootingMode.SCENERY, ShootingMode.next(ShootingMode.PORTRAIT))
        assertEquals(ShootingMode.PORTRAIT, ShootingMode.next(ShootingMode.SCENERY))
    }

    @Test
    fun `点两下回到原点`() {
        var m = ShootingMode.DEFAULT
        repeat(2) { m = ShootingMode.next(m) }
        assertEquals(ShootingMode.DEFAULT, m)
    }

    @Test
    fun `从任一档出发两下都回原点`() {
        for (start in ShootingMode.entries) {
            var m = start
            repeat(2) { m = ShootingMode.next(m) }
            assertEquals("从 $start 出发两下应回到原处", start, m)
        }
    }

    @Test
    fun `默认是拍人`() {
        // ★ 见 ShootingMode.DEFAULT 的注释：选拍人是因为**它出错时能自我解释**
        //   （没找到人会明确提示"点一下指定主体"；反过来拍景档忽略人在画面上看不出来）
        assertEquals(ShootingMode.PORTRAIT, ShootingMode.DEFAULT)
    }

    @Test
    fun `只剩两档_没有自动档`() {
        assertEquals("老表要求去掉「自动」档", 2, ShootingMode.entries.size)
        assertEquals(
            "枚举里不许再出现 AUTO",
            emptyList<String>(),
            ShootingMode.entries.map { it.name }.filter { it == "AUTO" }
        )
    }

    // ===== 持久化名字 =====

    @Test
    fun `名字解析能往返`() {
        for (m in ShootingMode.entries) {
            assertEquals(m, ShootingMode.fromName(m.name))
        }
    }

    @Test
    fun `未知或空名字回落到默认`() {
        assertEquals(ShootingMode.DEFAULT, ShootingMode.fromName(null))
        assertEquals(ShootingMode.DEFAULT, ShootingMode.fromName(""))
        assertEquals(ShootingMode.DEFAULT, ShootingMode.fromName("BANANA"))
        // 存的是字符串不是序号：小写也不该崩，按未知处理
        assertEquals(ShootingMode.DEFAULT, ShootingMode.fromName("portrait"))
    }

    @Test
    fun `旧版本存下的 AUTO 安静回落到默认`() {
        // ★ 2026-10-05 那版是三档，老表的手机上**确实可能已经落盘了 "AUTO"**。
        //   删掉枚举项之后它就成了"未知名字" —— 必须安静回落，不许崩、不许读到别的档。
        assertEquals(ShootingMode.DEFAULT, ShootingMode.fromName("AUTO"))
        // 迁移后应当落在"能自我解释"的那一档
        assertEquals(ShootingMode.PORTRAIT, ShootingMode.fromName("AUTO"))
    }

    // ===== 拍人档（★ 关键：不许偷偷退化成拍景）=====

    @Test
    fun `拍人档_有人像主体时走拍人`() {
        assertEquals(
            ShootingMode.PORTRAIT,
            ShootingMode.resolve(ShootingMode.PORTRAIT, hasTrustedPerson = true, hasInterest = true)
        )
    }

    @Test
    fun `拍人档_没有可信人像主体时不退化成拍景`() {
        assertNull(
            "★ 用户按了'拍人'却给他拍景，比什么都不做更让人困惑；这里必须判不出来",
            ShootingMode.resolve(ShootingMode.PORTRAIT, hasTrustedPerson = false, hasInterest = true)
        )
        assertNull(ShootingMode.resolve(ShootingMode.PORTRAIT, hasTrustedPerson = false, hasInterest = false))
    }

    // ===== 拍景档（★ 关键：必须忽略人，否则路过一个人就跳走）=====

    @Test
    fun `拍景档_有看点时走拍景`() {
        assertEquals(
            ShootingMode.SCENERY,
            ShootingMode.resolve(ShootingMode.SCENERY, hasTrustedPerson = false, hasInterest = true)
        )
    }

    @Test
    fun `拍景档_即使有人像主体也仍然走拍景`() {
        assertEquals(
            "★ 拍景模式下人是点缀不是主角 —— 镜头里有人不该把模式拽回去",
            ShootingMode.SCENERY,
            ShootingMode.resolve(ShootingMode.SCENERY, hasTrustedPerson = true, hasInterest = true)
        )
    }

    @Test
    fun `拍景档_没有看点时判不出来`() {
        assertNull(ShootingMode.resolve(ShootingMode.SCENERY, hasTrustedPerson = true, hasInterest = false))
        assertNull(ShootingMode.resolve(ShootingMode.SCENERY, hasTrustedPerson = false, hasInterest = false))
    }

    // ===== 全组合穷举：结论要么是有效模式、要么是 null，绝不抛异常 =====

    @Test
    fun `全组合都能得到合法结论`() {
        var nonNull = 0
        var total = 0
        for (mode in ShootingMode.entries) {
            for (person in listOf(true, false)) {
                for (interest in listOf(true, false)) {
                    total++
                    val r = ShootingMode.resolve(mode, person, interest)
                    if (r != null) {
                        nonNull++
                        if (mode == ShootingMode.PORTRAIT) {
                            assertEquals("拍人档出结论时必然是人", ShootingMode.PORTRAIT, r)
                        }
                        if (mode == ShootingMode.SCENERY) {
                            assertEquals("拍景档出结论时必然是景", ShootingMode.SCENERY, r)
                        }
                    }
                }
            }
        }
        assertEquals("两档 × 2 × 2 = 8 种组合", 8, total)
        assertEquals("其中 4 种能出结论", 4, nonNull)
    }

    @Test
    fun `同一个画面在两档下结论不同_说明模式确实在起作用`() {
        // 画面里有人也有看点：拍人档走拍人，拍景档走拍景
        assertEquals(ShootingMode.PORTRAIT, ShootingMode.resolve(ShootingMode.PORTRAIT, true, true))
        assertEquals(ShootingMode.SCENERY, ShootingMode.resolve(ShootingMode.SCENERY, true, true))

        // 画面里只有风景：拍人档**不出结论**（而不是"变成拍景"），拍景档走拍景
        assertNull(
            "★ 手动选了拍人 + 画面只有风景 → 必须'判不出来'，不能悄悄切走",
            ShootingMode.resolve(ShootingMode.PORTRAIT, false, true)
        )
        assertEquals(ShootingMode.SCENERY, ShootingMode.resolve(ShootingMode.SCENERY, false, true))
    }
}
