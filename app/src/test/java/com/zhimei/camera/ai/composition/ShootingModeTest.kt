package com.zhimei.camera.ai.composition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [ShootingMode] 的单元测试（拍人 / 拍景手动切换）。
 *
 * 重点钉两条**容易写错、且错了用户会困惑**的行为：
 * 1. **拍人模式下没有可信人像主体时不许退化成拍景**
 *    —— 用户按了"拍人"，结果相机偷偷给他拍景，他会以为开关坏了；
 * 2. **拍景模式下必须忽略人像主体**
 *    —— 这是老表原话"拍景则相反"的字面含义，否则镜头里路过一个人就跳走了。
 */
class ShootingModeTest {

    // ===== 循环切换 =====

    @Test
    fun `点一下按 自动到拍人到拍景 循环`() {
        assertEquals(ShootingMode.PORTRAIT, ShootingMode.next(ShootingMode.AUTO))
        assertEquals(ShootingMode.SCENERY, ShootingMode.next(ShootingMode.PORTRAIT))
        assertEquals(ShootingMode.AUTO, ShootingMode.next(ShootingMode.SCENERY))
    }

    @Test
    fun `循环三下回到原点`() {
        var m = ShootingMode.DEFAULT
        repeat(3) { m = ShootingMode.next(m) }
        assertEquals(ShootingMode.DEFAULT, m)
    }

    @Test
    fun `默认是自动`() {
        assertEquals(ShootingMode.AUTO, ShootingMode.DEFAULT)
    }

    @Test
    fun `只有三档`() {
        assertEquals(3, ShootingMode.entries.size)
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

    // ===== 自动档 =====

    @Test
    fun `自动档_有人像主体时走拍人`() {
        assertEquals(
            ShootingMode.PORTRAIT,
            ShootingMode.resolve(ShootingMode.AUTO, hasTrustedPerson = true, hasInterest = true)
        )
        assertEquals(
            "人优先于景",
            ShootingMode.PORTRAIT,
            ShootingMode.resolve(ShootingMode.AUTO, hasTrustedPerson = true, hasInterest = false)
        )
    }

    @Test
    fun `自动档_没人但有看点时走拍景`() {
        assertEquals(
            ShootingMode.SCENERY,
            ShootingMode.resolve(ShootingMode.AUTO, hasTrustedPerson = false, hasInterest = true)
        )
    }

    @Test
    fun `自动档_既没人也没看点时判不出来`() {
        assertNull(ShootingMode.resolve(ShootingMode.AUTO, hasTrustedPerson = false, hasInterest = false))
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
        for (mode in ShootingMode.entries) {
            for (person in listOf(true, false)) {
                for (interest in listOf(true, false)) {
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
        assertEquals("12 种组合里应当有若干种能出结论", true, nonNull > 0)
    }

    @Test
    fun `手动档的结论与自动推断无关`() {
        // 手动选拍人 + 画面只有风景 → 不出结论（而不是"变成拍景"）
        assertNull(ShootingMode.resolve(ShootingMode.PORTRAIT, false, true))
        assertNotNull(
            "同一个画面在自动档下是有结论的（拍景）—— 说明上面那条确实是'手动档'的差异",
            ShootingMode.resolve(ShootingMode.AUTO, false, true)
        )
    }
}
