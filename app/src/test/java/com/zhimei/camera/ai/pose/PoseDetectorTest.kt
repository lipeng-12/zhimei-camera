package com.zhimei.camera.ai.pose

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 人体姿态检测器（pose_detection）的纯函数单元测试。
 *
 * 覆盖 anchor 生成、解码、sigmoid、IoU、NMS。全部纯函数，不依赖 Android。
 */
class PoseDetectorTest {

    @Test
    fun `anchor总数_2254`() {
        assertEquals(2254, PoseDetector.generateAnchors().size)
    }

    @Test
    fun `anchor_坐标在0到1之间`() {
        for (a in PoseDetector.generateAnchors()) {
            assertTrue("cx 越界: ${a.x}", a.x in 0f..1f)
            assertTrue("cy 越界: ${a.y}", a.y in 0f..1f)
        }
    }

    @Test
    fun `anchor_每层网格中心正确`() {
        val anchors = PoseDetector.generateAnchors()
        // stride 8 → 28×28 网格，前两个 anchor 中心应为 (0.5/28, 0.5/28)
        val first = anchors[0]
        assertEquals(0.5f / 28f, first.x, 1e-6f)
        assertEquals(0.5f / 28f, first.y, 1e-6f)
        // 每位置 2 个，前两个中心相同
        assertEquals(first.x, anchors[1].x, 1e-6f)
        assertEquals(first.y, anchors[1].y, 1e-6f)
    }

    @Test
    fun `sigmoid_中点0_5`() {
        assertEquals(0.5f, PoseDetector.sigmoid(0f), 1e-6f)
    }

    @Test
    fun `sigmoid_单调递增`() {
        assertTrue(PoseDetector.sigmoid(1f) > PoseDetector.sigmoid(-1f))
    }

    @Test
    fun `解码_分数低于阈值被过滤`() {
        val anchors = PoseDetector.generateAnchors()
        // 分数全 -20（sigmoid≈0，远低于 0.5 阈值），不产生任何检测
        val scores = FloatArray(anchors.size) { -20f }
        val boxes = FloatArray(anchors.size * PoseDetector.COORDS_PER_ANCHOR)
        val dets = PoseDetector.decodeDetections(boxes, scores, anchors)
        assertTrue(dets.isEmpty())
    }

    @Test
    fun `解码_高分锚点框中心落在锚点`() {
        val anchors = PoseDetector.generateAnchors()
        val scores = FloatArray(anchors.size) { -20f } // sigmoid≈0
        val boxes = FloatArray(anchors.size * PoseDetector.COORDS_PER_ANCHOR)
        // 只让第 0 个 anchor 高分（sigmoid(10)≈1），回归全 0
        scores[0] = 10f
        val dets = PoseDetector.decodeDetections(boxes, scores, anchors)
        assertEquals(1, dets.size)
        val p = dets[0]
        // 回归全 0 → cx = 0/224 + anchor.x = anchor.x
        assertEquals(anchors[0].x, p.box.centerX, 1e-4f)
        assertEquals(anchors[0].y, p.box.centerY, 1e-4f)
        // 关键点也落在锚点
        assertEquals(4, p.keypoints.size)
        assertEquals(anchors[0].x, p.keypoints[0].x, 1e-4f)
    }

    @Test
    fun `IoU_相同框为1`() {
        val a = PoseDetector.PoseBox(0f, 0f, 0.5f, 0.5f)
        assertEquals(1f, PoseDetector.iou(a, a), 1e-6f)
    }

    @Test
    fun `IoU_不相交为0`() {
        val a = PoseDetector.PoseBox(0f, 0f, 0.2f, 0.2f)
        val b = PoseDetector.PoseBox(0.5f, 0.5f, 0.9f, 0.9f)
        assertEquals(0f, PoseDetector.iou(a, b), 1e-6f)
    }

    @Test
    fun `NMS_抑制重叠框`() {
        val p1 = PoseDetector.Person(0.9f, PoseDetector.PoseBox(0f, 0f, 0.5f, 0.5f), emptyList())
        val p2 = PoseDetector.Person(0.8f, PoseDetector.PoseBox(0.1f, 0.1f, 0.6f, 0.6f), emptyList())
        val p3 = PoseDetector.Person(0.7f, PoseDetector.PoseBox(0.5f, 0.5f, 0.9f, 0.9f), emptyList())
        val kept = PoseDetector.nonMaxSuppression(listOf(p1, p2, p3), 0.3f)
        // p1 与 p2 重叠（IoU>0.3），p2 被抑制；p3 独立保留
        assertEquals(2, kept.size)
        assertTrue(kept.any { it === p1 })
        assertTrue(kept.any { it === p3 })
    }
}
