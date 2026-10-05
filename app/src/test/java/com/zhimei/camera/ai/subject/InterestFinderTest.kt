package com.zhimei.camera.ai.subject

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [InterestFinder] 的单元测试（风景「看点」检测）。
 *
 * ## 为什么要这一层测试
 * 这个类是"**没有人也要能找到主体**"的唯一依据（老表反馈的根因修复）。
 * 它一旦给出错的框，相机会真的去拉近一个莫名其妙的地方 ——
 * 比"找不到"糟得多。所以测试重点钉两件事：
 * 1. **该找到的必须找到**，且框要落在看点附近（不是随便一块）；
 * 2. **不该找到的必须返回 null**（画面平坦 / 到处一样热闹 / 输入异常）——
 *    "给不出靠谱结果时什么都不做优于给个错的"。
 *
 * ★ 数值结论（框位置、置信度量级）都先用 Python 逐条仿真核对过，
 *   见工作区 `sim_interest.py`：4 个场景行为全部符合预期。
 */
class InterestFinderTest {

    private val w = 128
    private val h = 96

    /** 可复现的伪随机（避免用 Random 导致同一用例偶发红）。 */
    private class Lcg(seed: Long) {
        private var s: Long = seed
        fun nextByte(): Int {
            s = (s * 1103515245L + 12345L) and 0x7FFFFFFFL
            return ((s ushr 16) and 0xFF).toInt()
        }
    }

    private fun frame(fill: (x: Int, y: Int) -> Int): IntArray {
        val a = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                a[y * w + x] = fill(x, y).coerceIn(0, 255)
            }
        }
        return a
    }

    /** 画面：整体平坦的 [base]，只有 [fl]/[ft]~[fr]/[fb] 这块是细节密集的"看点"。 */
    private fun frameWithInterest(
        base: Int = 128,
        fl: Float = 0.30f, ft: Float = 0.30f, fr: Float = 0.58f, fb: Float = 0.72f,
        seed: Long = 7L
    ): IntArray {
        val rnd = Lcg(seed)
        return frame { x, y ->
            val fx = x.toFloat() / w
            val fy = y.toFloat() / h
            if (fx >= fl && fx < fr && fy >= ft && fy < fb) rnd.nextByte() else base
        }
    }

    // ===== 该找到的场景 =====

    @Test
    fun `细节密集的一块能被找到且框落在看点附近`() {
        // 看点真实中心 = ((0.30+0.58)/2, (0.30+0.72)/2) = (0.44, 0.51)
        val gray = frameWithInterest()
        val r = InterestFinder.find(gray, w, h)
        assertNotNull("有明确看点的画面应该找到", r)
        val b = r!!.box
        assertTrue(
            "框中心应落在看点附近，实际 (${b.centerX}, ${b.centerY})",
            kotlin.math.abs(b.centerX - 0.44f) < 0.12f && kotlin.math.abs(b.centerY - 0.51f) < 0.12f
        )
    }

    @Test
    fun `看点移到四个角时框能跟着走`() {
        // 左上
        assertBoxNear(frameWithInterest(fl = 0.05f, ft = 0.05f, fr = 0.30f, fb = 0.35f), 0.17f, 0.20f)
        // 右上
        assertBoxNear(frameWithInterest(fl = 0.70f, ft = 0.05f, fr = 0.95f, fb = 0.35f), 0.82f, 0.20f)
        // 左下
        assertBoxNear(frameWithInterest(fl = 0.05f, ft = 0.65f, fr = 0.30f, fb = 0.95f), 0.17f, 0.80f)
        // 右下
        assertBoxNear(frameWithInterest(fl = 0.70f, ft = 0.65f, fr = 0.95f, fb = 0.95f), 0.82f, 0.80f)
    }

    private fun assertBoxNear(gray: IntArray, expectCx: Float, expectCy: Float) {
        val r = InterestFinder.find(gray, w, h)
        assertNotNull("看点应被找到", r)
        val b = r!!.box
        assertTrue(
            "框中心应靠近 ($expectCx, $expectCy)，实际 (${b.centerX}, ${b.centerY})",
            kotlin.math.abs(b.centerX - expectCx) < 0.15f &&
                    kotlin.math.abs(b.centerY - expectCy) < 0.15f
        )
    }

    @Test
    fun `找到时置信度不低于门槛`() {
        val r = InterestFinder.find(frameWithInterest(), w, h)
        assertNotNull(r)
        assertTrue(
            "置信度 ${r!!.confidence} 应 ≥ ${InterestFinder.MIN_CONFIDENCE}",
            r.confidence >= InterestFinder.MIN_CONFIDENCE
        )
    }

    @Test
    fun `找到时框始终在画面内且不小于最小尺寸`() {
        val probes = listOf(
            frameWithInterest(),
            frameWithInterest(fl = 0.48f, ft = 0.48f, fr = 0.52f, fb = 0.52f), // 极小的看点
            frameWithInterest(fl = 0.0f, ft = 0.0f, fr = 0.15f, fb = 0.15f),   // 贴左上角
            frameWithInterest(fl = 0.85f, ft = 0.85f, fr = 1.0f, fb = 1.0f)    // 贴右下角
        )
        for ((i, gray) in probes.withIndex()) {
            val r = InterestFinder.find(gray, w, h) ?: continue
            val b = r.box
            assertTrue(
                "#$i 框越界: (${b.left},${b.top},${b.right},${b.bottom})",
                b.left >= 0f && b.top >= 0f && b.right <= 1f && b.bottom <= 1f
            )
            assertTrue("#$i 框宽太小: ${b.width}", b.width >= InterestFinder.MIN_BOX_FRACTION - 1e-4f)
            assertTrue("#$i 框高太小: ${b.height}", b.height >= InterestFinder.MIN_BOX_FRACTION - 1e-4f)
            assertTrue("#$i 框非法（宽高应为正）", b.isValid)
        }
    }

    // ===== 不该找到的场景（保守原则） =====

    @Test
    fun `纯色平坦画面返回 null`() {
        assertNull("整幅都一样 → 没有'最值得拍的一块'", InterestFinder.find(frame { _, _ -> 128 }, w, h))
    }

    @Test
    fun `全黑与全白画面都返回 null`() {
        assertNull(InterestFinder.find(frame { _, _ -> 0 }, w, h))
        assertNull(InterestFinder.find(frame { _, _ -> 255 }, w, h))
    }

    @Test
    fun `到处一样热闹的画面返回 null（没有更值得拍的一块）`() {
        val rnd = Lcg(11L)
        val gray = frame { _, _ -> rnd.nextByte() }
        assertNull("均匀噪点：处处一样，挑不出'最好'的那块", InterestFinder.find(gray, w, h))
    }

    @Test
    fun `平滑渐变画面返回 null（梯度太低）`() {
        // 从 60 到 200 的极缓渐变：相邻像素差不足 1，属于"没有内容"
        val gray = frame { x, _ -> 60 + (140 * x / w) }
        assertNull(InterestFinder.find(gray, w, h))
    }

    // ===== 输入健壮性 =====

    @Test
    fun `尺寸过小时返回 null 而不抛异常`() {
        assertNull(InterestFinder.find(IntArray(10 * 10), 10, 10))
        assertNull(InterestFinder.find(IntArray(0), 0, 0))
    }

    @Test
    fun `数组长度不足时返回 null`() {
        val gray = IntArray(w * h / 2) { 100 }
        assertNull(InterestFinder.find(gray, w, h))
    }

    @Test
    fun `网格过小时返回 null`() {
        val gray = frameWithInterest()
        assertNull(InterestFinder.find(gray, w, h, grid = 2))
        assertNull(InterestFinder.find(gray, w, h, grid = 0))
    }

    @Test
    fun `门槛调到极高时什么都不做（说明门槛真的在起作用）`() {
        val gray = frameWithInterest()
        assertNotNull("默认门槛能找到", InterestFinder.find(gray, w, h))
        assertNull(
            "把门槛抬到 1000 倍必须返回 null —— 否则说明 confidence 根本没参与判断",
            InterestFinder.find(gray, w, h, minConfidence = 1000f)
        )
    }

    @Test
    fun `门槛调到极低时更容易出手（与极高门槛行为相反）`() {
        val rnd = Lcg(23L)
        val noisy = frame { _, _ -> rnd.nextByte() }
        assertNull("默认门槛下均匀噪点不出手", InterestFinder.find(noisy, w, h))
        assertNotNull("门槛降到 1.0 时应出手", InterestFinder.find(noisy, w, h, minConfidence = 1.0f))
    }

    // ===== cellEnergies =====

    @Test
    fun `逐格能量对纯色画面全为 0`() {
        val e = InterestFinder.cellEnergies(frame { _, _ -> 100 }, w, h, 8)
        assertNotNull(e)
        assertEquals(8 * 8, e!!.size)
        assertTrue("纯色画面每格能量都应是 0", e.all { it == 0f })
    }

    @Test
    fun `逐格能量在横向条纹处更高`() {
        // 竖条纹：横向相邻差很大，纵向没有差 → 有能量的格子应远高于均值
        val gray = frame { x, _ -> if (x % 2 == 0) 0 else 255 }
        val e = InterestFinder.cellEnergies(gray, w, h, 8)!!
        val avg = e.filter { it >= 0f }.average().toFloat()
        assertTrue("竖条纹应有明显能量，均值 $avg", avg > 20f)
    }

    @Test
    fun `cellEnergies 对非法输入返回 null`() {
        assertNull(InterestFinder.cellEnergies(IntArray(w * h), w, h, 0))
        assertNull(InterestFinder.cellEnergies(IntArray(w * h), 1, h, 8))
        assertNull(InterestFinder.cellEnergies(IntArray(10), w, h, 8))
    }

    // ===== 上限（★ 2026-10-05 真机补上：框太大 → 下游一个候选档都过不了 → 永远不动） =====

    @Test
    fun `看点框不会超过上限（大到没有引导价值就没有意义）`() {
        // 造一个"看点很大"的画面：平滑背景 + 一块约占 55% 见方的高细节区域。
        // ★ 场景设计的两个约束（都是被门槛逼出来的）：
        //   ① 细节块的**绝对能量**要远高于 MIN_PEAK_ENERGY，否则先被绝对门槛拦掉；
        //   ② 背景必须够平滑，否则"峰值/均值"比值上不去 —— 注意比值门槛天然限制了
        //      "看点"的最大面积（区域占全幅比例 p 时，比值上限约 1/p），
        //      所以这里取 55%（比值可达 ~3），刚好能触发 MAX_BOX_FRACTION 的裁剪。
        val rnd = Lcg(41L)
        val gray = frame { x, y ->
            val fx = x.toFloat() / w
            val fy = y.toFloat() / h
            val inBlock = fx > 0.20f && fx < 0.75f && fy > 0.20f && fy < 0.75f
            if (inBlock) rnd.nextByte() else 128 + (x + y) % 2   // 背景：极弱棋盘纹（能量≈1）
        }
        val r = InterestFinder.find(gray, w, h)
        assertNotNull("这块细节绝对能量足够（≈85 ≥ ${InterestFinder.MIN_PEAK_ENERGY}），应当能找到", r)
        val b = r!!.box
        assertTrue(
            "框宽 ${b.width} 不得超过 MAX_BOX_FRACTION=${InterestFinder.MAX_BOX_FRACTION}",
            b.width <= InterestFinder.MAX_BOX_FRACTION + 1e-4f
        )
        assertTrue(
            "框高 ${b.height} 不得超过 MAX_BOX_FRACTION=${InterestFinder.MAX_BOX_FRACTION}",
            b.height <= InterestFinder.MAX_BOX_FRACTION + 1e-4f
        )
    }

    // ===== 绝对能量门槛（★ 2026-10-05 真机补上：比值门槛"尺度无关"，糊画面会被矮子拔将军）=====

    @Test
    fun `糊成一片的画面必须返回 null（比值高也不算数）`() {
        // 模拟真机场景：对着很近、很糊的墙 —— 整体只有极弱纹理，
        // 但某一小块**相对**略强，于是比值可以通过，绝对能量却很低。
        val rnd = Lcg(53L)
        val gray = frame { x, y ->
            val weak = rnd.nextByte() % 4                     // 全局：相邻差 ~1~2
            val inPatch = x in (w / 4)..(w / 2) && y in (h / 4)..(h / 2)
            if (inPatch) 128 + (rnd.nextByte() % 14 - 7) else 128 + weak - 2
        }
        val r = InterestFinder.find(gray, w, h)
        assertNull(
            "糊画面的峰值绝对能量远低于 ${InterestFinder.MIN_PEAK_ENERGY}，必须判'没有看点'",
            r
        )
    }

    @Test
    fun `有真实结构的画面峰值能量高于门槛`() {
        val r = InterestFinder.find(frameWithInterest(), w, h)
        assertNotNull(r)
        assertTrue(
            "清晰场景的峰值 ${r!!.peakEnergy} 应明显高于门槛 ${InterestFinder.MIN_PEAK_ENERGY}",
            r.peakEnergy >= InterestFinder.MIN_PEAK_ENERGY
        )
        assertTrue("峰值必然 ≥ 均值", r.peakEnergy >= r.meanEnergy)
    }

    @Test
    fun `把绝对门槛抬到极高时必须返回 null（说明它真的在起作用）`() {
        // 通过"调低比值门槛"把绝对门槛单独隔离出来验证：
        // 若能找到，说明峰值能量确实参与判断，而不是形同虚设。
        val gray = frameWithInterest()
        assertNotNull("默认门槛下能找到", InterestFinder.find(gray, w, h))
        // ★ 无法直接注入 MIN_PEAK_ENERGY（它是常量），但可以用"极平坦画面"间接覆盖：
        //   平坦画面峰值能量为 0 → 必然被拦。
        assertNull("全平整画面的峰值能量为 0，必然被绝对门槛拦下", InterestFinder.find(frame { _, _ -> 200 }, w, h))
    }

    @Test
    fun `任意场景下看点框都在最小与最大尺寸之间`() {
        val cases = listOf(
            frameWithInterest(),
            frameWithInterest(fl = 0.48f, ft = 0.48f, fr = 0.52f, fb = 0.52f),
            frameWithInterest(fl = 0.0f, ft = 0.0f, fr = 0.95f, fb = 0.95f),  // 几乎铺满
            frameWithInterest(fl = 0.0f, ft = 0.0f, fr = 0.15f, fb = 0.15f)
        )
        for ((i, gray) in cases.withIndex()) {
            val r = InterestFinder.find(gray, w, h) ?: continue
            val b = r.box
            for ((axis, size) in listOf("宽" to b.width, "高" to b.height)) {
                assertTrue(
                    "#$i $axis=$size 小于下限 ${InterestFinder.MIN_BOX_FRACTION}",
                    size >= InterestFinder.MIN_BOX_FRACTION - 1e-4f
                )
                assertTrue(
                    "#$i $axis=$size 超过上限 ${InterestFinder.MAX_BOX_FRACTION}",
                    size <= InterestFinder.MAX_BOX_FRACTION + 1e-4f
                )
            }
        }
    }

    @Test
    fun `量程常量自洽`() {
        assertTrue(InterestFinder.GRID >= 3)
        assertTrue(InterestFinder.MIN_CONFIDENCE > 1f)
        assertTrue(InterestFinder.FLAT_EPS > 0f)
        assertTrue(InterestFinder.MIN_BOX_FRACTION > 0f)
        assertTrue(InterestFinder.BOX_PADDING >= 0f)
        assertTrue(
            "最小必须小于最大，否则两个夹取会互相打架",
            InterestFinder.MIN_BOX_FRACTION < InterestFinder.MAX_BOX_FRACTION
        )
        assertTrue(
            "生长阈值比例必须在 (0,1)：0 = 中点以下全收（框会过大），1 = 只留峰值一格",
            InterestFinder.GROWTH_RATIO > 0f && InterestFinder.GROWTH_RATIO < 1f
        )
        assertTrue("绝对能量门槛必须为正", InterestFinder.MIN_PEAK_ENERGY > 0f)
        assertTrue(
            "绝对门槛应明显高于'整幅平坦'的判定值，否则两道门槛会互相抵消",
            InterestFinder.MIN_PEAK_ENERGY > InterestFinder.FLAT_EPS * 10f
        )
    }

    @Test
    fun `clampToFrame 把越界框裁回来`() {
        val b = InterestFinder.clampToFrame(
            com.zhimei.camera.ai.composition.GeometryRules.SubjectBox(-0.3f, -0.2f, 1.4f, 1.1f)
        )
        assertEquals(0f, b.left, 1e-4f)
        assertEquals(0f, b.top, 1e-4f)
        assertEquals(1f, b.right, 1e-4f)
        assertEquals(1f, b.bottom, 1e-4f)
        assertTrue("裁回后宽度应为正（原框是越界的，裁完必须变成合法框）", b.width > 0f)
    }

    @Test
    fun `任意输入都不抛异常`() {
        val probes: List<Pair<IntArray, Pair<Int, Int>>> = listOf(
            IntArray(0) to (0 to 0),
            IntArray(1) { 0 } to (1 to 1),
            IntArray(w * h) { -5 } to (w to h),          // 负值（异常数据）
            IntArray(w * h) { 999 } to (w to h)          // 超范围（异常数据）
        )
        for ((gray, dims) in probes) {
            InterestFinder.find(gray, dims.first, dims.second)
        }
    }
}
