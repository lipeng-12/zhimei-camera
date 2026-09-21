package com.zhimei.camera.beauty

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 大眼变形几何的纯函数单测（M6-05）。
 *
 * ## 为什么这批测试非写不可
 * 径向变形一旦写错（方向反了、系数符号错了、边界不收敛），画面上只会表现为
 * "眼睛变小了 / 脸有点扭曲 / 变形区外有一圈圈痕迹" —— 都是**主观且难定位**的现象，
 * 在真机上反复试错的代价极高。而它的正确性可以被完全刻画成几条数学性质：
 *
 * | 性质 | 含义 | 写错的后果 |
 * |---|---|---|
 * | `g(0)=0`、`g(1)=1` | 圆心与边界都不动 | 画面整体平移 / 变形区留一圈缝 |
 * | `g(t) < t`（0<t<1） | 采样更靠内 ⇒ **放大** | 方向反了变成"小眼" |
 * | `g` 严格单调 | 不折叠 | 镜像折叠，出现鬼影（同一块内容显示两次） |
 * | 采样点仍在圆盘内 | 不会引入圆外内容 | 圆盘边缘混入外部像素，出现"重影边" |
 */
class BigEyeWarpTest {

    // ===================== 档位与力度 =====================

    @Test
    fun `档位映射_档位1就是验收里的力度50%`() {
        assertEquals(0f, BigEyeWarp.strengthFor(0), 1e-6f)
        assertEquals(0.5f, BigEyeWarp.strengthFor(1), 1e-6f)
        assertEquals(1f, BigEyeWarp.strengthFor(2), 1e-6f)
        // 越界档位等价于关闭（不能因为越界反而变小）
        assertEquals(0f, BigEyeWarp.strengthFor(-1), 1e-6f)
        assertEquals(0f, BigEyeWarp.strengthFor(3), 1e-6f)
    }

    @Test
    fun `变形量_随力度线性且被夹在合法范围`() {
        assertEquals(0f, BigEyeWarp.warpAmount(0f), 1e-6f)
        assertEquals(0.15f, BigEyeWarp.warpAmount(0.5f), 1e-6f)
        assertEquals(BigEyeWarp.MAX_WARP, BigEyeWarp.warpAmount(1f), 1e-6f)
        // 越界力度被夹住，不会出现 s ≥ 1（那会让放大率发散）
        assertEquals(BigEyeWarp.MAX_WARP, BigEyeWarp.warpAmount(9f), 1e-6f)
        assertEquals(0f, BigEyeWarp.warpAmount(-2f), 1e-6f)
        assertTrue("MAX_WARP 必须 < 1，否则放大率会发散或为负", BigEyeWarp.MAX_WARP < 1f)
    }

    @Test
    fun `中心放大率`() {
        assertEquals(1f, BigEyeWarp.centerMagnification(0f), 1e-6f)
        // s=0.15（档位 1）→ 约 1.18 倍；s=0.30（档位 2）→ 约 1.43 倍
        assertEquals(1.176f, BigEyeWarp.centerMagnification(0.15f), 1e-3f)
        assertEquals(1.429f, BigEyeWarp.centerMagnification(0.30f), 1e-3f)
        // 档位 1 必须是"能看出变大但不夸张"的区间
        val m50 = BigEyeWarp.centerMagnification(BigEyeWarp.warpAmount(BigEyeWarp.strengthFor(1)))
        assertTrue("力度 50% 的放大率 $m50 太小，看不出来", m50 > 1.10f)
        assertTrue("力度 50% 的放大率 $m50 太大，会像外星人", m50 < 1.30f)
    }

    // ===================== 径向映射 =====================

    @Test
    fun `收缩系数_圆心最强_边界恢复到1`() {
        val s = 0.30f
        assertEquals("圆心处应为最大收缩（= 1-s）", 1f - s, BigEyeWarp.radialFactor(0f, s), 1e-6f)
        assertEquals("边界处必须完全不动", 1f, BigEyeWarp.radialFactor(1f, s), 1e-6f)
    }

    @Test
    fun `收缩系数_对半径单调递增且恒为正`() {
        for (s in listOf(0.05f, 0.15f, 0.30f)) {
            var prev = -1f
            var t = 0f
            while (t <= 1f) {
                val f = BigEyeWarp.radialFactor(t, s)
                assertTrue("s=$s t=$t 处系数回退（$prev → $f）", f >= prev - 1e-6f)
                assertTrue("s=$s t=$t 处系数非正（$f），会出现翻转", f > 0f)
                prev = f
                t += 0.01f
            }
        }
    }

    @Test
    fun `强度为0时映射恒等`() {
        var t = 0f
        while (t <= 1f) {
            assertEquals("t=$t 处应恒等", t, BigEyeWarp.radialSource(t, 0f), 1e-6f)
            t += 0.02f
        }
    }

    @Test
    fun `采样半径_圆心与边界不动_中间更靠内`() {
        val s = 0.30f
        assertEquals(0f, BigEyeWarp.radialSource(0f, s), 1e-6f)
        assertEquals(1f, BigEyeWarp.radialSource(1f, s), 1e-6f)
        // ★ 圆盘内部：采样点必须比输出点更靠内 ⇒ 内容被放大（方向断言）
        for (t in listOf(0.1f, 0.25f, 0.5f, 0.75f, 0.9f)) {
            val g = BigEyeWarp.radialSource(t, s)
            assertTrue("t=$t 处采样半径 $g 未收缩（方向反了 ⇒ 会变成缩小/外扩）", g < t)
        }
    }

    @Test
    fun `采样半径_严格单调_不折叠`() {
        // 折叠会让同一块内容显示两次（鬼影），是最严重的一类变形错误
        for (s in listOf(0.05f, 0.15f, 0.30f, 0.5f)) {
            var prev = -1f
            var i = 0
            while (i <= 1000) {
                val g = BigEyeWarp.radialSource(i / 1000f, s)
                assertTrue("s=$s i=$i 处映射非严格递增（$prev → $g）⇒ 折叠", g > prev)
                prev = g
                i++
            }
        }
    }

    // ===================== 采样点 =====================

    @Test
    fun `圆盘外不受影响`() {
        val out = floatArrayOf(-1f, -1f)
        val hit = BigEyeWarp.samplePointInto(200f, 100f, 100f, 100f, 50f, 0.3f, out)
        assertFalse("圆盘外的点不该被处理", hit)
        assertEquals("未命中时不应改写 out", -1f, out[0], 1e-6f)
        assertEquals("未命中时不应改写 out", -1f, out[1], 1e-6f)
    }

    @Test
    fun `圆心与边界点不动`() {
        val out = floatArrayOf(0f, 0f)
        assertTrue(BigEyeWarp.samplePointInto(100f, 100f, 100f, 100f, 50f, 0.3f, out))
        assertEquals(100f, out[0], 1e-4f)
        assertEquals(100f, out[1], 1e-4f)

        // 恰好在边界上（dist == radius 视为圆盘外）与略靠内都不该产生跳变
        assertTrue(BigEyeWarp.samplePointInto(149.9f, 100f, 100f, 100f, 50f, 0.3f, out))
        assertTrue("边界附近应几乎不动: ${out[0]}", Math.abs(out[0] - 149.9f) < 0.05f)
    }

    @Test
    fun `圆盘内_采样点更靠圆心`() {
        val out = floatArrayOf(0f, 0f)
        val cx = 100f
        val cy = 100f
        val radius = 50f
        for (t in listOf(0.2f, 0.5f, 0.8f)) {
            val px = cx + radius * t
            assertTrue(BigEyeWarp.samplePointInto(px, cy, cx, cy, radius, 0.3f, out))
            val distOut = BigEyeWarp.interocularDistance(px, cy, cx, cy)
            val distSrc = BigEyeWarp.interocularDistance(out[0], out[1], cx, cy)
            assertTrue("t=$t: 采样距离 $distSrc 应小于输出距离 $distOut", distSrc < distOut)
        }
    }

    @Test
    fun `采样点永远落在圆盘内`() {
        // 若采样越出圆盘，就会把圆盘外的内容拉进来 ⇒ 边缘出现"重影边"
        val out = floatArrayOf(0f, 0f)
        val cx = 60f
        val cy = 40f
        val radius = 30f
        for (s in listOf(0.05f, 0.15f, 0.3f)) {
            var ty = 0f
            while (ty <= 1f) {
                var tx = 0f
                while (tx <= 1f) {
                    val px = cx + (tx * 2f - 1f) * radius
                    val py = cy + (ty * 2f - 1f) * radius
                    if (BigEyeWarp.samplePointInto(px, py, cx, cy, radius, s, out)) {
                        val d = BigEyeWarp.interocularDistance(out[0], out[1], cx, cy)
                        assertTrue("s=$s ($px,$py) 采样越出圆盘: $d > $radius", d <= radius + 1e-3f)
                    }
                    tx += 0.1f
                }
                ty += 0.1f
            }
        }
    }

    @Test
    fun `半径非正时不处理`() {
        val out = floatArrayOf(-1f, -1f)
        assertFalse(BigEyeWarp.samplePointInto(100f, 100f, 100f, 100f, 0f, 0.3f, out))
        assertFalse(BigEyeWarp.samplePointInto(100f, 100f, 100f, 100f, -5f, 0.3f, out))
    }

    // ===================== 半径与覆盖范围 =====================

    @Test
    fun `半径按双眼间距换算`() {
        assertEquals(0f, BigEyeWarp.radiusFor(300f, 0f), 1e-6f)
        assertEquals(135f, BigEyeWarp.radiusFor(300f, 1f), 1e-3f)   // 300 * 0.45
        assertEquals(0f, BigEyeWarp.radiusFor(0f, 1f), 1e-6f)
    }

    @Test
    fun `两个圆盘永不重叠`() {
        // ★ 这条支撑了"逐个独立处理"的实现：互不重叠才能各自按圆盘算，不用考虑叠加顺序
        assertTrue("RADIUS_RATIO 必须 < 0.5，否则两个眼睛的变形区会互相干扰", BigEyeWarp.RADIUS_RATIO < 0.5f)
        val d = 300f
        val radius = d * BigEyeWarp.RADIUS_RATIO
        val out = floatArrayOf(0f, 0f)
        // 两眼中点应同时落在两个圆盘外
        val midX = d / 2f
        assertFalse(BigEyeWarp.samplePointInto(midX, 0f, 0f, 0f, radius, 0.3f, out))
        assertFalse(BigEyeWarp.samplePointInto(midX, 0f, d, 0f, radius, 0.3f, out))
    }

    @Test
    fun `覆盖矩形_包含两个圆盘且夹在图像内`() {
        val rect = BigEyeWarp.affectedRect(100f, 200f, 300f, 200f, 50f, 1000, 800)
        assertTrue("左边界应含半径: ${rect[0]}", rect[0] <= 50)
        assertTrue("上边界应含半径: ${rect[1]}", rect[1] <= 150)
        assertTrue("右边界应含半径: ${rect[2]}", rect[2] >= 350)
        assertTrue("下边界应含半径: ${rect[3]}", rect[3] >= 250)
    }

    @Test
    fun `覆盖矩形_贴近边缘时被夹回图内`() {
        val rect = BigEyeWarp.affectedRect(10f, 10f, 60f, 10f, 40f, 100, 100)
        assertEquals(0, rect[0])
        assertEquals(0, rect[1])
        assertTrue(rect[2] <= 100)
        assertTrue(rect[3] <= 100)
    }

    // ===================== 守卫 =====================

    @Test
    fun `眼位可信度_正常通过`() {
        // 间距 300px / 画面宽 1000 = 0.3，属于正常范围
        assertTrue(BigEyeWarp.eyesPlausible(200f, 300f, 500f, 300f, 1000, 800))
    }

    @Test
    fun `眼位可信度_过小或过大都拒绝`() {
        // 间距过小（误检，例如把两只眼睛检成同一只）
        assertFalse(BigEyeWarp.eyesPlausible(200f, 300f, 205f, 300f, 1000, 800))
        // 间距过大（不可能是同一张脸的两只眼）
        assertFalse(BigEyeWarp.eyesPlausible(10f, 300f, 990f, 300f, 1000, 800))
    }

    @Test
    fun `眼位可信度_出界或非法尺寸都拒绝`() {
        assertFalse(BigEyeWarp.eyesPlausible(-1f, 300f, 500f, 300f, 1000, 800))
        assertFalse(BigEyeWarp.eyesPlausible(200f, 300f, 1200f, 300f, 1000, 800))
        assertFalse(BigEyeWarp.eyesPlausible(200f, 300f, 500f, 300f, 0, 800))
        assertFalse(BigEyeWarp.eyesPlausible(200f, 300f, 500f, 300f, 1000, 0))
    }

    @Test
    fun `画幅一致性_相同或差异极小可换算`() {
        assertTrue("同为 4:3", BigEyeWarp.aspectMatches(640, 480, 4000, 3000))
        assertTrue("同为 16:9", BigEyeWarp.aspectMatches(640, 360, 1920, 1080))
        // 1% 以内视为一致（编码/取整误差）
        assertTrue(BigEyeWarp.aspectMatches(640, 480, 4032, 3024))
    }

    @Test
    fun `画幅一致性_不一致时必须拒绝`() {
        // ★ 这是最容易埋雷的一处：分析 16:9、成片 4:3 时，
        //   归一化坐标乘上成片尺寸会落到错误位置 ⇒ 变形鼓在鼻子/脸颊上
        assertFalse("16:9 的分析帧配 4:3 的成片，不可直接换算", BigEyeWarp.aspectMatches(640, 360, 4000, 3000))
        assertFalse(BigEyeWarp.aspectMatches(640, 480, 1920, 1080))
    }

    @Test
    fun `画幅一致性_非法尺寸返回false`() {
        assertFalse(BigEyeWarp.aspectMatches(0, 480, 4000, 3000))
        assertFalse(BigEyeWarp.aspectMatches(640, 0, 4000, 3000))
        assertFalse(BigEyeWarp.aspectMatches(640, 480, 0, 3000))
        assertFalse(BigEyeWarp.aspectMatches(640, 480, 4000, 0))
    }
}
