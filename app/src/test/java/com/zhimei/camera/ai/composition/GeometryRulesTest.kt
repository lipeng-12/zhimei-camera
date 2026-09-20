package com.zhimei.camera.ai.composition

import com.zhimei.camera.ai.composition.GeometryRules.Point
import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 几何构图规则引擎的单元测试（M2-01，本项目第一个 JVM 单测）。
 *
 * 覆盖三分线交点、黄金分割点、水平线检测、主体框偏差、对齐判定，以及各自的
 * 边界（非法宽高、空交点列表）。全部为纯函数，不依赖 Android，直接跑在 JVM 上。
 */
class GeometryRulesTest {

    // ===== 三分线交点 =====

    @Test
    fun `三分线交点_正方形_四个点坐标正确`() {
        val pts = GeometryRules.thirdsIntersections(300f, 300f)
        assertEquals(4, pts.size)
        // 宽高各三等分：300/3=100，200
        assertEquals(Point(100f, 100f), pts[0]) // 左上
        assertEquals(Point(200f, 100f), pts[1]) // 右上
        assertEquals(Point(100f, 200f), pts[2]) // 左下
        assertEquals(Point(200f, 200f), pts[3]) // 右下
    }

    @Test
    fun `三分线交点_非正方形_按宽高各自三等分`() {
        val pts = GeometryRules.thirdsIntersections(900f, 300f)
        // 宽 900 → 300/600；高 300 → 100/200
        assertEquals(Point(300f, 100f), pts[0])
        assertEquals(Point(600f, 100f), pts[1])
        assertEquals(Point(300f, 200f), pts[2])
        assertEquals(Point(600f, 200f), pts[3])
    }

    @Test
    fun `三分线交点_非法宽高抛异常`() {
        try {
            GeometryRules.thirdsIntersections(0f, 300f)
            fail("宽为 0 应抛出 IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // 预期异常
        }
    }

    // ===== 黄金分割点 =====

    @Test
    fun `黄金分割点_位置满足黄金比例`() {
        val width = 1618f
        val height = 1618f
        val pts = GeometryRules.goldenRatioPoints(width, height)
        assertEquals(4, pts.size)
        val gx = width / GeometryRules.GOLDEN_RATIO
        // 左上 = (width/φ, height/φ)
        assertEquals(gx, pts[0].x, 0.01f)
        assertEquals(gx, pts[0].y, 0.01f)
        // 右下 = (width - width/φ, height - height/φ)，与左上关于中心对称
        assertEquals(width - gx, pts[3].x, 0.01f)
        assertEquals(height - gx, pts[3].y, 0.01f)
    }

    @Test
    fun `黄金分割点_比三分点更靠中心`() {
        val third = GeometryRules.thirdsIntersections(3000f, 3000f)[0]
        val golden = GeometryRules.goldenRatioPoints(3000f, 3000f)[0]
        // 三分点 = 1000；黄金点 = 3000/1.618 ≈ 1854，更靠近中心 1500
        assertTrue(golden.x > third.x)
        assertTrue(golden.y > third.y)
    }

    // ===== 水平线检测 =====

    @Test
    fun `水平线偏离_正好在上三分线_为0`() {
        assertEquals(0f, GeometryRules.horizonOffsetRatio(100f, 300f), 1e-6f)
    }

    @Test
    fun `水平线偏离_正好在下三分线_为0`() {
        assertEquals(0f, GeometryRules.horizonOffsetRatio(200f, 300f), 1e-6f)
    }

    @Test
    fun `水平线偏离_两三分线正中_取最近并归一化`() {
        // y=150 距上三分线(100)与下三分线(200)均为 50，归一化 50/300
        assertEquals(50f / 300f, GeometryRules.horizonOffsetRatio(150f, 300f), 1e-6f)
    }

    @Test
    fun `水平线偏离_非法高度抛异常`() {
        try {
            GeometryRules.horizonOffsetRatio(100f, 0f)
            fail("高度为 0 应抛出 IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // 预期异常
        }
    }

    @Test
    fun `倾斜角_水平线为0`() {
        assertEquals(0f, GeometryRules.tiltAngle(Point(0f, 0f), Point(100f, 0f)), 1e-4f)
    }

    @Test
    fun `倾斜角_垂直线为90度`() {
        assertEquals(Math.PI.toFloat() / 2f, GeometryRules.tiltAngle(Point(0f, 0f), Point(0f, 100f)), 1e-4f)
    }

    @Test
    fun `倾斜角_45度为四分之一pi`() {
        assertEquals(Math.PI.toFloat() / 4f, GeometryRules.tiltAngle(Point(0f, 0f), Point(10f, 10f)), 1e-3f)
    }

    // ===== 主体框与交点偏差 =====

    @Test
    fun `主体框_中心恰在交点上_偏差为0`() {
        val box = SubjectBox(80f, 80f, 120f, 120f) // 中心(100,100) = 左上三分交点
        val anchors = GeometryRules.thirdsIntersections(300f, 300f)
        assertEquals(0f, GeometryRules.nearestAnchorDistance(box, anchors), 1e-4f)
    }

    @Test
    fun `主体框_中心不在交点上_偏差为正`() {
        val box = SubjectBox(100f, 100f, 200f, 200f) // 中心(150,150)
        val anchors = GeometryRules.thirdsIntersections(300f, 300f)
        // 到最近交点(100,100)距离 ≈ √(50²+50²) ≈ 70.71
        assertEquals(70.71f, GeometryRules.nearestAnchorDistance(box, anchors), 0.02f)
    }

    @Test
    fun `主体框_空交点列表_偏差为哨兵值`() {
        val box = SubjectBox(0f, 0f, 100f, 100f)
        assertEquals(Float.MAX_VALUE, GeometryRules.nearestAnchorDistance(box, emptyList()))
    }

    @Test
    fun `主体框_找最近交点`() {
        val box = SubjectBox(90f, 90f, 110f, 110f) // 中心(100,100)
        val anchors = GeometryRules.thirdsIntersections(300f, 300f)
        assertEquals(Point(100f, 100f), GeometryRules.nearestAnchor(box, anchors))
    }

    @Test
    fun `主体框_空交点列表找最近_抛异常`() {
        val box = SubjectBox(0f, 0f, 100f, 100f)
        try {
            GeometryRules.nearestAnchor(box, emptyList())
            fail("空交点列表应抛出 IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // 预期异常
        }
    }

    // ===== 对齐判定 =====

    @Test
    fun `对齐判定_容差内为true`() {
        val box = SubjectBox(90f, 90f, 110f, 110f) // 中心(100,100)，偏差 0
        val anchors = GeometryRules.thirdsIntersections(300f, 300f)
        assertTrue(GeometryRules.isAligned(box, anchors, 10f))
    }

    @Test
    fun `对齐判定_超出容差为false`() {
        val box = SubjectBox(100f, 100f, 200f, 200f) // 偏差约 70.7 > 10
        val anchors = GeometryRules.thirdsIntersections(300f, 300f)
        assertFalse(GeometryRules.isAligned(box, anchors, 10f))
    }

    // ===== 基础几何 =====

    @Test
    fun `两点距离_勾股定理`() {
        assertEquals(5f, GeometryRules.distance(Point(0f, 0f), Point(3f, 4f)), 1e-4f)
    }

    @Test
    fun `主体框_几何属性计算正确`() {
        val box = SubjectBox(10f, 20f, 50f, 80f)
        assertEquals(40f, box.width, 1e-4f)
        assertEquals(60f, box.height, 1e-4f)
        assertEquals(30f, box.centerX, 1e-4f)
        assertEquals(50f, box.centerY, 1e-4f)
        assertEquals(Point(30f, 50f), box.center)
        assertTrue(box.isValid)
    }

    @Test
    fun `主体框_宽高为零时无效`() {
        assertFalse(SubjectBox(10f, 10f, 10f, 20f).isValid) // 宽为 0
        assertFalse(SubjectBox(10f, 10f, 20f, 10f).isValid) // 高为 0
    }
}
