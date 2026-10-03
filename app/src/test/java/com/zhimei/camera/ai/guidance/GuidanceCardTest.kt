package com.zhimei.camera.ai.guidance

import com.zhimei.camera.ai.pose.PoseAdvisor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [GuidanceCard] 单测（2026-10-03，底部提示改两行卡片）。
 *
 * ## 覆盖重点
 * 1. **反向校验**（最重要）：遍历 [GuidanceAdvisor] 各 `*Text()` 的全部枚举取值，
 *    断言每一句都能命中**具名卡片**而非兜底 —— 防止往后再加枚举值却忘了配映射。
 * 2. 位移文案的字符串解析（8 方向 × 3 档位 = 24 种组合）。
 * 3. 箭头角度与方向的对应（含"屏幕坐标 y 向下"这个易错点）。
 * 4. 兜底策略：未知文案不能崩、不能空白；长句不硬切。
 * 5. 两个协议：`action` 必须够短；无 `detail` 时应为 null（UI 据此隐藏副行）。
 */
class GuidanceCardTest {

    // ===== ① 反向校验：枚举全覆盖 =====

    @Test
    fun `脸部姿势的全部枚举都能命中具名卡片`() {
        for (advice in PortraitAdvisor.Advice.values()) {
            val text = GuidanceAdvisor.portraitText(advice)
            val card = GuidanceCard.cardOf(text)
            assertNotNull("枚举 $advice 的文案「$text」未能生成卡片", card)
            assertEquals(
                "枚举 $advice 的文案「$text」走了兜底（说明映射表漏配）",
                GuidanceCard.portraitCard(advice),
                card
            )
        }
    }

    @Test
    fun `光线的全部枚举都能命中具名卡片`() {
        for (advice in LightingAdvisor.Advice.values()) {
            val text = GuidanceAdvisor.lightingText(advice)
            val card = GuidanceCard.cardOf(text)
            assertNotNull("枚举 $advice 的文案「$text」未能生成卡片", card)
            assertEquals(
                "枚举 $advice 的文案「$text」走了兜底（说明映射表漏配）",
                GuidanceCard.lightingCard(advice),
                card
            )
        }
    }

    @Test
    fun `身体姿势的全部枚举都能命中具名卡片`() {
        for (advice in PoseAdvisor.Advice.values()) {
            val text = GuidanceAdvisor.poseText(advice)
            val card = GuidanceCard.cardOf(text)
            assertNotNull("枚举 $advice 的文案「$text」未能生成卡片", card)
            assertEquals(
                "枚举 $advice 的文案「$text」走了兜底（说明映射表漏配）",
                GuidanceCard.poseCard(advice),
                card
            )
        }
    }

    @Test
    fun `背景杂乱的全部枚举都能命中具名卡片`() {
        for (advice in ClutterAdvisor.Advice.values()) {
            val text = GuidanceAdvisor.clutterText(advice)
            val card = GuidanceCard.cardOf(text)
            assertNotNull("枚举 $advice 的文案「$text」未能生成卡片", card)
            assertEquals(
                "枚举 $advice 的文案「$text」走了兜底（说明映射表漏配）",
                GuidanceCard.clutterCard(advice),
                card
            )
        }
    }

    @Test
    fun `全部姿势贴士都能生成卡片`() {
        for (tip in PoseTips.TIPS) {
            val card = GuidanceCard.cardOf(tip)
            assertNotNull("贴士「$tip」未能生成卡片", card)
            assertEquals("贴士「$tip」的图标应为 POSE", GuidanceCard.Icon.POSE, card!!.icon)
        }
    }

    // ===== ② 位移解析：8 方向 × 3 档位 =====

    @Test
    fun `位移文案的八个方向都能解析出角度`() {
        val expected = mapOf(
            ShiftAdvisor.Direction.LEFT to 180f,
            ShiftAdvisor.Direction.RIGHT to 0f,
            ShiftAdvisor.Direction.UP to -90f,
            ShiftAdvisor.Direction.DOWN to 90f,
            ShiftAdvisor.Direction.UP_LEFT to -135f,
            ShiftAdvisor.Direction.UP_RIGHT to -45f,
            ShiftAdvisor.Direction.DOWN_LEFT to 135f,
            ShiftAdvisor.Direction.DOWN_RIGHT to 45f
        )
        for ((dir, deg) in expected) {
            val pair = GuidanceCard.directionOf(dir)
            assertNotNull("方向 $dir 未映射", pair)
            assertEquals("方向 $dir 的角度不对", deg, pair!!.second, 0.01f)
        }
    }

    @Test
    fun `方向 NONE 返回 null（已对齐不给箭头）`() {
        assertNull(GuidanceCard.directionOf(ShiftAdvisor.Direction.NONE))
    }

    @Test
    fun `位移文案的三种档位都能解析出说明文字`() {
        // NEAR → "向X微调"
        val near = GuidanceCard.cardOf("向左微调")
        assertNotNull(near)
        assertEquals("向左移动", near!!.action)
        assertEquals("只需微调一点点", near.detail)
        assertEquals(GuidanceCard.Icon.ARROW, near.icon)
        assertEquals(180f, near.arrowDegrees, 0.01f)

        // MEDIUM → "向X移一点"
        val medium = GuidanceCard.cardOf("向右上移一点")
        assertNotNull(medium)
        assertEquals("向右上移动", medium!!.action)
        assertEquals("明显偏了，挪一下", medium.detail)
        assertEquals(-45f, medium.arrowDegrees, 0.01f)

        // FAR → "向X移一些"
        val far = GuidanceCard.cardOf("向下移一些")
        assertNotNull(far)
        assertEquals("向下移动", far!!.action)
        assertEquals("离目标位置还比较远", far.detail)
        assertEquals(90f, far.arrowDegrees, 0.01f)
    }

    /**
     * ★★ 关键回归测试（2026-10-03 由失败用例催生）：
     * 穷举 **8 方向 × 3 档位 = 24 种**由 [GuidanceAdvisor.shiftText] 真实产出的文案，
     * 断言每一种都能解析出**箭头卡片**（`Icon.ARROW`）。
     *
     * ## 为什么这条必须存在
     * 第一版 [GuidanceCard.ARROW_BY_DIR] 只配了短方向词（"下"），
     * 而测试里手写了"向下方移一些" → 解析失败 → **静默退化成兜底卡片**。
     * 兜底不会抛异常、不会报错，只是"**少了个箭头**"，界面上很难察觉。
     * 这类"退化而不报错"的问题必须靠穷举断言钉死。
     */
    @Test
    fun `八个方向乘三种档位共24种位移文案都能解析出箭头`() {
        val dirs = ShiftAdvisor.Direction.values().filter { it != ShiftAdvisor.Direction.NONE }
        val levels = ShiftAdvisor.DistanceLevel.values().filter {
            it != ShiftAdvisor.DistanceLevel.ALIGNED
        }
        var checked = 0
        for (dir in dirs) {
            for (level in levels) {
                val shift = ShiftAdvisor.Shift(dir, level, 0.2f)
                val text = GuidanceAdvisor.shiftText(shift)
                assertNotNull("方向=$dir 档位=$level 未产出位移文案", text)
                val card = GuidanceCard.cardOf(text)
                assertNotNull("方向=$dir 档位=$level 文案「$text」未生成卡片", card)
                assertEquals(
                    "方向=$dir 档位=$level 文案「$text」没解析成箭头（静默走了兜底！）",
                    GuidanceCard.Icon.ARROW,
                    card!!.icon
                )
                assertEquals(
                    "方向=$dir 档位=$level 文案「$text」的卡片与枚举入口不一致",
                    GuidanceCard.shiftCard(shift),
                    card
                )
                checked++
            }
        }
        assertEquals("应穷举 8×3=24 种组合", 24, checked)
    }

    @Test
    fun `位移建议走 shiftCard 与走文案解析结果一致`() {
        val shift = ShiftAdvisor.Shift(
            direction = ShiftAdvisor.Direction.DOWN_LEFT,
            level = ShiftAdvisor.DistanceLevel.MEDIUM,
            normalizedDistance = 0.2f
        )
        val fromEnum = GuidanceCard.shiftCard(shift)
        val fromText = GuidanceCard.cardOf(GuidanceAdvisor.shiftText(shift)!!)
        assertEquals("枚举入口与文案入口必须得到同一张卡片", fromEnum, fromText)
    }

    @Test
    fun `已对齐的位移不产生卡片`() {
        val shift = ShiftAdvisor.Shift(
            direction = ShiftAdvisor.Direction.NONE,
            level = ShiftAdvisor.DistanceLevel.ALIGNED,
            normalizedDistance = 0.01f
        )
        assertNull(GuidanceCard.shiftCard(shift))
        assertNull(GuidanceAdvisor.shiftText(shift))
    }

    @Test
    fun `档位 ALIGNED 的说明文字为空`() {
        assertNull(GuidanceCard.levelDetail(ShiftAdvisor.DistanceLevel.ALIGNED))
    }

    // ===== ③ 兜底策略 =====

    @Test
    fun `空文案返回 null`() {
        assertNull(GuidanceCard.cardOf(null))
        assertNull(GuidanceCard.cardOf(""))
        assertNull(GuidanceCard.cardOf("   "))
    }

    @Test
    fun `未知文案走兜底但不丢信息`() {
        val card = GuidanceCard.cardOf("这是一句没人配过映射的提示")
        assertNotNull(card)
        assertEquals(GuidanceCard.Icon.INFO, card!!.icon)
        // ★ 核心：内容必须原样保留（降级但不能让用户看不到提示）
        assertTrue(
            "兜底必须保留原文，实际=${card.action + (card.detail ?: "")}",
            (card.action + (card.detail ?: "")) == "这是一句没人配过映射的提示"
        )
    }

    @Test
    fun `未知长句按逗号切成两行`() {
        val card = GuidanceCard.fallbackCard("先做这个，然后再做那个")
        assertEquals("先做这个", card.action)
        assertEquals("然后再做那个", card.detail)
    }

    @Test
    fun `未知长句前半段太长则不切分`() {
        // 前半段 12 字 > MAX_ACTION_CHARS(10) → 整句留在动作行，不硬切
        val long = "这是一个特别特别长的前半段，后面还有内容"
        val card = GuidanceCard.fallbackCard(long)
        assertEquals(long, card.action)
        assertNull(card.detail)
    }

    @Test
    fun `没有逗号的文案整句进动作行`() {
        val card = GuidanceCard.fallbackCard("保持手机不动")
        assertEquals("保持手机不动", card.action)
        assertNull(card.detail)
    }

    @Test
    fun `空文本的兜底不崩`() {
        val card = GuidanceCard.fallbackCard("   ")
        assertEquals("", card.action)
        assertNull(card.detail)
    }

    // ===== ④ 姿势贴士的两行切分 =====

    @Test
    fun `姿势贴士按首个逗号切成做法加理由`() {
        val card = GuidanceCard.tipCard("试试侧身 45°，比正面站着更显瘦自然")
        assertEquals("试试侧身 45°", card.action)
        assertEquals("比正面站着更显瘦自然", card.detail)
        assertEquals(GuidanceCard.Icon.POSE, card.icon)
    }

    @Test
    fun `姿势贴士没有逗号时整条进动作行`() {
        val card = GuidanceCard.tipCard("保持自然")
        assertEquals("保持自然", card.action)
        assertNull(card.detail)
    }

    @Test
    fun `姿势贴士开头的冒号整句进动作行`() {
        // 切分字符集只有逗号（中英文），冒号不在其中 → 走"无逗号"分支
        val card = GuidanceCard.tipCard("手别僵着：轻搭口袋、扶帽檐或拨头发都行")
        assertEquals("手别僵着：轻搭口袋、扶帽檐或拨头发都行", card.action)
        assertNull(card.detail)
    }

    @Test
    fun `贴士两行都不带残留标点`() {
        for (tip in PoseTips.TIPS) {
            val card = GuidanceCard.tipCard(tip)
            assertTrue("贴士「$tip」的动作行以标点开头", !card.action.startsWith("，"))
            assertTrue("贴士「$tip」的动作行以标点开头", !card.action.startsWith(","))
            assertTrue("贴士「$tip」的说明行以标点开头", card.detail?.startsWith("，") != true)
        }
    }

    // ===== ⑤ 两个协议：短动作 + 可空说明 =====

    @Test
    fun `已知文案的动作行都不超过字数上限`() {
        val texts = buildList {
            PortraitAdvisor.Advice.values().forEach { add(GuidanceAdvisor.portraitText(it)) }
            LightingAdvisor.Advice.values().forEach { add(GuidanceAdvisor.lightingText(it)) }
            PoseAdvisor.Advice.values().forEach { add(GuidanceAdvisor.poseText(it)) }
            ClutterAdvisor.Advice.values().forEach { add(GuidanceAdvisor.clutterText(it)) }
        }
        for (text in texts) {
            val card = GuidanceCard.cardOf(text)!!
            assertTrue(
                "文案「$text」的动作行「${card.action}」有 ${card.action.length} 字，超出 $MAX_ACTION_LEN 字上限",
                card.action.length <= MAX_ACTION_LEN
            )
        }
    }

    @Test
    fun `主入口对贴士与兜底文案都能给出一致的动作行`() {
        // 走主入口时贴士应走 tipCard 分支（图标 POSE，而非 INFO）
        val tip = PoseTips.TIPS.first()
        val card = GuidanceCard.cardOf(tip)!!
        assertEquals(GuidanceCard.Icon.POSE, card.icon)
        assertEquals(GuidanceCard.tipCard(tip), card)
    }

    private companion object {
        /**
         * 动作行字数上限（4 字中文 ≈ 60px @15sp，卡片最宽约 200dp 内很宽松）。
         * 这里取 12 是给"向下方移动"（5 字）这类留余量，同时卡住意外超长。
         */
        const val MAX_ACTION_LEN = 12
    }
}
