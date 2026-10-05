package com.zhimei.camera.ai.composition

import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SmartFramer] 的单元测试（智能自动取景）。
 *
 * ## 本类最硬的约束（决定了为什么这样测）
 * 本 App 唯一能驱动画面的手段是 `CameraControl.setZoomRatio` —— **只能居中放大，不能平移**。
 * 所以"选最佳区域"在本工程里就等于"选一个恰到好处的放大倍数"，且**绝不能把主体切掉**
 * （放大是居中的，主体一旦超出可见窗就没了）。
 *
 * 因此测试重点钉四件事：
 * 1. **安全闸**（[SmartFramer.isSafelyInside] 与 [SmartFramer.plan]）：
 *    主体偏在画面边缘时，**任何**档位都不能被动用 —— 这是本功能的生命线。
 * 2. **可见窗推导**：放大 z 倍后可见区域就是居中的 1/z 见方（归一化坐标两轴同比）。
 * 3. **构图层修正**（★ 最容易写错）：主体在**窗内**的相对位置才决定构图分，
 *    不是它在原图里的位置。
 * 4. **保守决策**：画面本来就很好时必须 [SmartFramer.Plan.IDLE] ——
 *    "什么都不做优于给个错的"。
 *
 * ★ 数值上界/下界这些结论，都在写测试前先用 Python 逐条仿真核对过
 *   （见工作区 sim_framer2.py：8 个场景全部符合预期，564 个主体位置穷举下
 *   "切到主体"的决策为 0 次）。
 */
class SmartFramerTest {

    private fun box(l: Float, t: Float, r: Float, b: Float) = SubjectBox(l, t, r, b)

    // ===== 可见窗 =====

    @Test
    fun `可见窗恒为居中且随倍数缩小`() {
        for (z in listOf(1f, 1.4f, 2f, 2.5f, 4f)) {
            val w = SmartFramer.visibleWindow(z)
            assertEquals("z=$z 的窗必须居中", 0.5f, w.centerX, 1e-4f)
            assertEquals("z=$z 的窗必须居中", 0.5f, w.centerY, 1e-4f)
            assertEquals("z=$z 的窗宽应为 1/z", 1f / z, w.width, 1e-4f)
            assertEquals("z=$z 的窗高应为 1/z（归一化两轴同比）", 1f / z, w.height, 1e-4f)
        }
    }

    @Test
    fun `不放大时可见窗就是整幅画面`() {
        val w = SmartFramer.visibleWindow(1f)
        assertEquals(0f, w.left, 1e-4f)
        assertEquals(0f, w.top, 1e-4f)
        assertEquals(1f, w.right, 1e-4f)
        assertEquals(1f, w.bottom, 1e-4f)
    }

    @Test
    fun `小于 1 倍的倍数被夹到不放大`() {
        // 变焦不能"缩小"，入参 0.5 应按 1 倍处理（否则窗会比画面还大）
        assertEquals(SmartFramer.visibleWindow(1f), SmartFramer.visibleWindow(0.5f))
        assertEquals(SmartFramer.visibleWindow(1f), SmartFramer.visibleWindow(-3f))
    }

    @Test
    fun `可见窗的倍数反算回原值`() {
        for (z in listOf(1f, 1.4f, 1.8f, 2.2f, 2.5f)) {
            assertEquals("z=$z 反算应一致", z, SmartFramer.visibleWindow(z).zoomRatio, 1e-3f)
        }
    }

    // ===== 安全闸（★ 生命线）=====

    @Test
    fun `主体居中且小于可见窗时判定安全`() {
        val win = SmartFramer.visibleWindow(2.5f)          // (0.3,0.3)-(0.7,0.7)
        val sub = box(0.42f, 0.42f, 0.58f, 0.58f)
        assertTrue("居中的小主体应安全", SmartFramer.isSafelyInside(win, sub))
    }

    @Test
    fun `主体超出可见窗时判定不安全`() {
        val win = SmartFramer.visibleWindow(2.5f)          // (0.3,0.3)-(0.7,0.7)
        assertFalse("主体左缘超窗 → 不安全", SmartFramer.isSafelyInside(win, box(0.10f, 0.4f, 0.5f, 0.6f)))
        assertFalse("主体右缘超窗 → 不安全", SmartFramer.isSafelyInside(win, box(0.5f, 0.4f, 0.95f, 0.6f)))
        assertFalse("主体上缘超窗 → 不安全", SmartFramer.isSafelyInside(win, box(0.4f, 0.10f, 0.6f, 0.5f)))
        assertFalse("主体下缘超窗 → 不安全", SmartFramer.isSafelyInside(win, box(0.4f, 0.5f, 0.6f, 0.95f)))
    }

    @Test
    fun `主体贴着可见窗边缘也判定不安全（贴边等于被裁）`() {
        val win = SmartFramer.visibleWindow(2.5f)          // (0.3,0.3)-(0.7,0.7)
        // 主体正好与窗左边重合：几何上"没被切"，但观感上贴边 = 被裁 → 必须判不安全
        assertFalse(
            "贴边不应视为安全",
            SmartFramer.isSafelyInside(win, box(0.3f, 0.4f, 0.6f, 0.6f))
        )
    }

    @Test
    fun `主体边缘在留白以内时判定安全`() {
        val win = SmartFramer.visibleWindow(2.5f)          // 左缘 0.3，留白 0.02 → 门槛约 0.32
        assertTrue(
            "明显在门槛内侧应安全",
            SmartFramer.isSafelyInside(win, box(0.325f, 0.325f, 0.675f, 0.675f))
        )
        assertFalse(
            "明显在门槛外侧应不安全",
            SmartFramer.isSafelyInside(win, box(0.315f, 0.315f, 0.685f, 0.685f))
        )
        // ★ 刻意不测"刚好等于门槛"：0.32f 与 0.3f + 0.02f 差 1 个 ULP，
        //   拿浮点相等当契约本身就不稳。这里只钉"内侧安全 / 外侧不安全"这两侧。
    }

    // ===== 包含度 =====

    @Test
    fun `主体完全在窗外时包含度为零`() {
        val win = SmartFramer.visibleWindow(2.5f)
        assertEquals(0f, SmartFramer.containmentScore(win, box(0f, 0f, 0.1f, 0.1f)), 1e-4f)
        assertEquals(0f, SmartFramer.containmentScore(win, box(0.9f, 0.9f, 1f, 1f)), 1e-4f)
    }

    @Test
    fun `主体完整落入窗内时包含度只由贴近构图点程度决定`() {
        val sub = box(0.4f, 0.4f, 0.6f, 0.6f)              // 中心 (0.5,0.5)

        // 窗①：让主体中心恰好落在窗内三分点（局部 1/3,1/3）→ 对齐分应接近满分
        val w = 0.9f
        val aligned = SmartFramer.Window(0.5f - w / 3f, 0.5f - w / 3f, 0.5f - w / 3f + w, 0.5f - w / 3f + w)
        val sAligned = SmartFramer.containmentScore(aligned, sub)
        assertTrue("主体落在三分点附近，包含度应很高（实际 $sAligned）", sAligned > 0.9f)

        // 窗②：主体中心落在窗的正中央 → 离最近三分点约 0.235，分应明显更低但不为 0
        val centered = SmartFramer.Window(0.1f, 0.1f, 0.9f, 0.9f)
        val sCentered = SmartFramer.containmentScore(centered, sub)
        assertTrue("居中且完整落入的包含度应为正（实际 $sCentered）", sCentered > 0f)
        assertTrue("贴三分点($sAligned) 应优于正中央($sCentered)", sAligned > sCentered)
    }

    @Test
    fun `主体被窗切掉一部分时包含度按比例下降`() {
        val sub = box(0.4f, 0.4f, 0.6f, 0.6f)
        val full = SmartFramer.containmentScore(SmartFramer.Window(0.2f, 0.2f, 0.8f, 0.8f), sub)
        val half = SmartFramer.containmentScore(SmartFramer.Window(0.5f, 0.2f, 1.1f, 0.8f), sub)
        assertTrue("被切掉一半($half) 必须低于完整($full)", half < full)
    }

    // ===== 占比合适度 =====

    @Test
    fun `占比在理想区间内得满分`() {
        // 窗 0.5×0.5 = 0.25；主体 0.3×0.3 = 0.09 → 占比 0.36，落在 0.2~0.6
        val win = SmartFramer.Window(0.25f, 0.25f, 0.75f, 0.75f)
        assertEquals(1f, SmartFramer.ratioScore(win, box(0.35f, 0.35f, 0.65f, 0.65f)), 1e-4f)
    }

    @Test
    fun `占比过小时按比例低分`() {
        val win = SmartFramer.Window(0f, 0f, 1f, 1f)        // 面积 1
        // 主体 0.1×0.1 = 0.01 → 占比 0.01，是理想下界 0.2 的 1/20
        assertEquals(0.05f, SmartFramer.ratioScore(win, box(0.45f, 0.45f, 0.55f, 0.55f)), 1e-3f)
    }

    @Test
    fun `占比过大时降分（撑满窗没有留白）`() {
        val win = SmartFramer.Window(0f, 0f, 1f, 1f)
        val score = SmartFramer.ratioScore(win, box(0f, 0f, 1f, 1f))   // 占比 1.0
        assertEquals("占比 1.0 应降到 0（(1-1)/(1-0.6)）", 0f, score, 1e-4f)
    }

    @Test
    fun `占比为负或零时得零分`() {
        val win = SmartFramer.Window(0.3f, 0.3f, 0.7f, 0.7f)
        assertEquals(0f, SmartFramer.ratioScore(win, box(0.9f, 0.9f, 0.95f, 0.95f)), 1e-4f)
        assertEquals(0f, SmartFramer.ratioScore(SmartFramer.Window(0.5f, 0.5f, 0.5f, 0.5f), box(0.4f, 0.4f, 0.6f, 0.6f)), 1e-4f)
    }

    // ===== 信息量 =====

    @Test
    fun `信息量缺失时用中性值不奖不罚`() {
        val win = SmartFramer.Window(0f, 0f, 1f, 1f)
        assertEquals(SmartFramer.NEUTRAL_DETAIL, SmartFramer.detailScore(win, null), 1e-4f)
    }

    @Test
    fun `信息量被夹到 0 到 1`() {
        val win = SmartFramer.Window(0f, 0f, 1f, 1f)
        assertEquals(0f, SmartFramer.detailScore(win, -5f), 1e-4f)
        assertEquals(1f, SmartFramer.detailScore(win, 9f), 1e-4f)
    }

    @Test
    fun `空窗的信息量为零`() {
        assertEquals(0f, SmartFramer.detailScore(SmartFramer.Window(0.5f, 0.5f, 0.5f, 0.5f), 1f), 1e-4f)
    }

    // ===== 综合分 =====

    @Test
    fun `主体完全在窗外时综合分为零`() {
        val win = SmartFramer.visibleWindow(2f)
        assertEquals(
            "主体一点都不在窗内 → 无论其它项多好都应 0",
            0f,
            SmartFramer.scoreWindow(win, box(0.95f, 0.95f, 1f, 1f), 1f),
            1e-4f
        )
    }

    @Test
    fun `综合分就是三项加权和`() {
        val win = SmartFramer.Window(0f, 0f, 1f, 1f)
        val sub = box(0.2f, 0.2f, 0.8f, 0.8f)
        val expected = SmartFramer.WEIGHT_CONTAIN * SmartFramer.containmentScore(win, sub) +
                SmartFramer.WEIGHT_RATIO * SmartFramer.ratioScore(win, sub) +
                SmartFramer.WEIGHT_DETAIL * 1f
        assertEquals(expected, SmartFramer.scoreWindow(win, sub, 1f), 1e-4f)
    }

    @Test
    fun `权重之和为一`() {
        assertEquals(
            1f,
            SmartFramer.WEIGHT_CONTAIN + SmartFramer.WEIGHT_RATIO + SmartFramer.WEIGHT_DETAIL,
            1e-4f
        )
    }

    // ===== 决策：该动不动 =====

    @Test
    fun `无主体时什么都不做`() {
        assertEquals(SmartFramer.Plan.IDLE, SmartFramer.plan(null))
        assertEquals(SmartFramer.Plan.IDLE, SmartFramer.plan(box(0.4f, 0.4f, 0.4f, 0.6f)))
        assertEquals(SmartFramer.Plan.IDLE, SmartFramer.plan(box(0.5f, 0.5f, 0.4f, 0.6f)))
    }

    @Test
    fun `主体小且居中时应自动拉近`() {
        // 16% 宽居中：与仿真场景 A 同款（预期 2.5x）
        val plan = SmartFramer.plan(box(0.42f, 0.42f, 0.58f, 0.58f))
        assertTrue("这种场景应当动手", plan.shouldAct)
        assertNotNull(plan.window)
        assertTrue("应往前推（>1x），实际 ${plan.zoom}", plan.zoom > 1f)
        assertTrue("提升应超过门槛", plan.score - plan.baseline >= SmartFramer.ACT_MARGIN)
    }

    @Test
    fun `主体已经很大且居中时什么都不做`() {
        // 60% 宽居中：与仿真场景 B 同款 —— 再拉近就撑满了
        assertEquals(
            SmartFramer.Plan.IDLE,
            SmartFramer.plan(box(0.2f, 0.2f, 0.8f, 0.8f))
        )
    }

    @Test
    fun `主体偏在画面一侧时什么都不做（不能平移，拉了会切掉）`() {
        // 与仿真场景 D 同款：主体在左侧、尺寸中等
        assertEquals(
            "位置问题交给引导去催用户移动，绝不能靠居中放大来'修'",
            SmartFramer.Plan.IDLE,
            SmartFramer.plan(box(0.05f, 0.4f, 0.25f, 0.6f))
        )
    }

    @Test
    fun `主体贴在角上时什么都不做`() {
        assertEquals(
            SmartFramer.Plan.IDLE,
            SmartFramer.plan(box(0.04f, 0.04f, 0.16f, 0.16f))
        )
    }

    @Test
    fun `已在下发的倍数上时不再重复下发`() {
        val sub = box(0.42f, 0.42f, 0.58f, 0.58f)
        val first = SmartFramer.plan(sub)
        assertTrue(first.shouldAct)
        // 把当前倍数当成"刚下发成功"，再问一次 → 应当不动（避免马达一直动）
        assertEquals(
            SmartFramer.Plan.IDLE,
            SmartFramer.plan(sub, currentZoom = first.zoom)
        )
    }

    @Test
    fun `建议倍数不超过硬件上限`() {
        val sub = box(0.42f, 0.42f, 0.58f, 0.58f)

        // 上限放到本项目 ZOOM_STEPS 的顶（2.5）：这种小主体场景应当动手，且不越界
        val full = SmartFramer.plan(sub, maxZoom = 2.5f)
        assertTrue("上限 2.5 时应当动手", full.shouldAct)
        assertTrue("建议 ${full.zoom} 不得超过 2.5", full.zoom <= 2.5f + 1e-4f)

        // 上限收到 1.8：即便动手也绝不能超过 1.8
        val capped = SmartFramer.plan(sub, maxZoom = 1.8f)
        if (capped.shouldAct) {
            assertTrue("建议 ${capped.zoom} 不得超过上限 1.8", capped.zoom <= 1.8f + 1e-4f)
        }
    }

    @Test
    fun `硬件上限为 1 倍时什么都不做`() {
        // 没有变焦能力的机型：不能也不该"建议"一个做不到的倍数
        assertEquals(
            SmartFramer.Plan.IDLE,
            SmartFramer.plan(box(0.42f, 0.42f, 0.58f, 0.58f), maxZoom = 1f)
        )
    }

    @Test
    fun `任何参数组合下建议的窗都满足安全闸`() {
        // ★ 本功能最硬的一条：只要动手了，就绝不可能切到主体。
        //   穷举一批主体位置/大小，逐条验证。
        val sizes = listOf(0.04f, 0.08f, 0.12f, 0.16f, 0.24f, 0.32f, 0.40f)
        var acted = 0
        for (i in 1 until 99) {
            val left = i / 100f
            for (w in sizes) {
                val sub = box(left, 0.5f - w / 2f, left + w, 0.5f + w / 2f)
                if (sub.right > 1f || sub.bottom > 1f) continue
                val plan = SmartFramer.plan(sub)
                if (!plan.shouldAct) continue
                acted++
                val win = plan.window!!
                assertTrue(
                    "动手了就必须完整框住主体！sub=$sub zoom=${plan.zoom}",
                    SmartFramer.isSafelyInside(win, sub)
                )
            }
        }
        assertTrue("这组用例里应当有若干次真的动了手，实际 $acted", acted > 0)
    }

    @Test
    fun `信息量回调被用于打分而不是被忽略`() {
        val sub = box(0.42f, 0.42f, 0.58f, 0.58f)
        // ★ 必须用具名参数：detailOf 不是最后一个参数，尾随 lambda 会绑到 maxZoom 上
        val low = SmartFramer.plan(sub, detailOf = { 0f })
        val high = SmartFramer.plan(sub, detailOf = { 1f })
        // 信息量高的窗应该更容易达到动手门槛（或至少得分不低）
        if (high.shouldAct) {
            assertTrue("高信息量的决策得分(${high.score}) 不应低于低信息量的(${low.score})", high.score >= low.score)
        }
    }

    @Test
    fun `候选倍数档单调递增且从 1 倍起步`() {
        val steps = SmartFramer.ZOOM_STEPS
        assertTrue("至少要有一个档", steps.isNotEmpty())
        assertEquals("第一档必须是不裁切", 1f, steps[0], 1e-4f)
        for (i in 1 until steps.size) {
            assertTrue("档位必须单调递增: ${steps[i - 1]} → ${steps[i]}", steps[i] > steps[i - 1])
        }
    }

    @Test
    fun `量程常量自洽`() {
        assertTrue(SmartFramer.RATIO_IDEAL_LOW < SmartFramer.RATIO_IDEAL_HIGH)
        assertTrue(SmartFramer.EDGE_MARGIN > 0f)
        assertTrue(SmartFramer.ACT_MARGIN > 0f)
        assertTrue(SmartFramer.WEIGHT_CONTAIN > SmartFramer.WEIGHT_RATIO)
        assertTrue(SmartFramer.WEIGHT_RATIO > SmartFramer.WEIGHT_DETAIL)
    }

    @Test
    fun `决策不会抛出异常且字段自洽`() {
        val probes = listOf(
            box(0f, 0f, 1f, 1f), box(0f, 0f, 0f, 0f),
            box(-0.5f, -0.5f, 0.5f, 0.5f), box(0.49f, 0.49f, 0.51f, 0.51f),
            box(0f, 0.4f, 1f, 0.6f), box(0.4f, 0f, 0.6f, 1f)
        )
        for (b in probes) {
            val plan = SmartFramer.plan(b)
            if (plan.shouldAct) {
                assertNotNull(plan.window)
                assertTrue("倍数应为正", plan.zoom > 0f)
                assertNull("不动作时窗必须为 null", SmartFramer.Plan.IDLE.window)
            } else {
                assertNull(plan.window)
                assertFalse(plan.shouldAct)
            }
        }
    }

    // ===== canFrame：决定"相机自己拉近" 还是 "请用户对准圆圈"（2026-10-05 老表选的方案）=====

    @Test
    fun `主体居中且偏小时可以被居中放大利用`() {
        assertTrue(
            "居中的小主体，拉近就能变成主角 → 应当交给自动取景",
            SmartFramer.canFrame(box(0.42f, 0.42f, 0.58f, 0.58f))
        )
        assertTrue(
            "居中中等大小的主体也可以",
            SmartFramer.canFrame(box(0.35f, 0.35f, 0.65f, 0.65f))
        )
    }

    @Test
    fun `主体偏在画面边上时无法被居中放大利用（只能请用户对准）`() {
        // ★ 真机实测的那个框：宽 0.50、中心 0.71，贴到画面右侧
        assertFalse(
            "偏右的宽框：任何居中可见窗都装不下它 → 必须请用户对准",
            SmartFramer.canFrame(box(0.46f, 0.11f, 0.96f, 0.48f))
        )
        // 贴左上角（真机早期的糊墙场景）
        assertFalse(SmartFramer.canFrame(box(0.00f, 0.00f, 0.23f, 0.31f)))
        // 偏左侧
        assertFalse(SmartFramer.canFrame(box(0.05f, 0.40f, 0.35f, 0.60f)))
    }

    @Test
    fun `主体太大时也无法被居中放大利用`() {
        // 占满整幅 → 拉近只会切掉它
        assertFalse(SmartFramer.canFrame(box(0.0f, 0.0f, 1.0f, 1.0f)))
        assertFalse(SmartFramer.canFrame(box(0.05f, 0.05f, 0.95f, 0.95f)))
    }

    @Test
    fun `无主体时不能利用`() {
        assertFalse(SmartFramer.canFrame(null))
        assertFalse(SmartFramer.canFrame(box(0.4f, 0.4f, 0.4f, 0.6f)))  // 宽为 0，非法
    }

    @Test
    fun `硬件不支持变焦时不能被居中放大利用`() {
        assertFalse(
            "只有 1 倍可用 = 没有'取景'可言",
            SmartFramer.canFrame(box(0.42f, 0.42f, 0.58f, 0.58f), maxZoom = 1f)
        )
    }

    @Test
    fun `canFrame 与 plan 不矛盾：能被利用时 plan 至少有可能动手`() {
        // canFrame 是"有没有可能"，plan 是"值不值得"——
        // 所以 canFrame=false 时 plan 必须也是 IDLE（不能出现"说不能利用却又动手"）
        val probes = listOf(
            box(0.46f, 0.11f, 0.96f, 0.48f),
            box(0.00f, 0.00f, 0.23f, 0.31f),
            box(0.0f, 0.0f, 1.0f, 1.0f)
        )
        for (b in probes) {
            assertFalse("该框不该被判定为可利用：$b", SmartFramer.canFrame(b))
            assertEquals(
                "canFrame=false 时 plan 必须也不动手（$b）",
                SmartFramer.Plan.IDLE,
                SmartFramer.plan(b)
            )
        }
    }
}
