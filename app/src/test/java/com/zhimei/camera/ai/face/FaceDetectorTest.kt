package com.zhimei.camera.ai.face

import com.zhimei.camera.ai.face.FaceDetector.FaceBox
import com.zhimei.camera.ai.face.FaceDetector.Point
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 人脸检测器后处理的单元测试（M3-01）。
 *
 * 覆盖 anchor 生成、sigmoid、框/关键点解码、IoU、NMS 五个纯函数，以及各自的
 * 边界（空输入、分数阈值、重叠抑制）。全部为纯函数，不依赖 Android，直接跑在 JVM 上。
 *
 * 关键：这些纯函数复刻了 MediaPipe 官方 BlazeFace 的后处理算法，
 * 算法正确性由测试锁死 —— 真机只有一张脸时，"框套得准不准"依赖这里算对。
 */
class FaceDetectorTest {

    // ===== anchor 生成 =====

    @Test
    fun `anchor生成_总数896`() {
        val anchors = FaceDetector.generateAnchors()
        assertEquals(FaceDetector.NUM_ANCHORS, anchors.size)
    }

    @Test
    fun `anchor生成_前512个是stride8网格_每点2个`() {
        val anchors = FaceDetector.generateAnchors()
        // 前 512 个来自 16×16 网格 ×2
        // 第 0、1 个 anchor 中心都是 (0.5/16, 0.5/16)
        assertEquals(Point(0.5f / 16f, 0.5f / 16f), anchors[0])
        assertEquals(Point(0.5f / 16f, 0.5f / 16f), anchors[1])
        // 第 2、3 个 anchor 中心是 (1.5/16, 0.5/16)
        assertEquals(Point(1.5f / 16f, 0.5f / 16f), anchors[2])
        assertEquals(Point(1.5f / 16f, 0.5f / 16f), anchors[3])
        // 最后一个 stride8 网格点（x=15.5/16, y=15.5/16）在第 510、511 个
        assertEquals(Point(15.5f / 16f, 15.5f / 16f), anchors[510])
        assertEquals(Point(15.5f / 16f, 15.5f / 16f), anchors[511])
    }

    @Test
    fun `anchor生成_后384个是stride16网格_每点6个`() {
        val anchors = FaceDetector.generateAnchors()
        // 第 512 个起是 stride16 网格：8×8 ×6
        // 第 512~517 个中心都是 (0.5/8, 0.5/8)
        for (i in 512 until 518) {
            assertEquals(Point(0.5f / 8f, 0.5f / 8f), anchors[i])
        }
        // 最后 6 个是网格右下角 (7.5/8, 7.5/8)
        for (i in 890 until 896) {
            assertEquals(Point(7.5f / 8f, 7.5f / 8f), anchors[i])
        }
    }

    // ===== sigmoid =====

    @Test
    fun `sigmoid_零点为05`() {
        assertEquals(0.5f, FaceDetector.sigmoid(0f), 1e-6f)
    }

    @Test
    fun `sigmoid_单调且两端收敛`() {
        assertTrue(FaceDetector.sigmoid(5f) > 0.99f)
        assertTrue(FaceDetector.sigmoid(-5f) < 0.01f)
        // 极值不溢出
        assertEquals(1f, FaceDetector.sigmoid(100f), 1e-6f)
        assertEquals(0f, FaceDetector.sigmoid(-100f), 1e-6f)
    }

    // ===== 解码 =====

    @Test
    fun `解码_单框_分数达标_框与关键点按公式还原`() {
        val anchors = FaceDetector.generateAnchors()
        // 构造一个 anchor：第 0 个，中心 (0.5/16, 0.5/16) ≈ (0.03125, 0.03125)
        // 其余 anchor 分数置 -100（sigmoid≈0，远低于阈值，确保被过滤）
        val rawScores = FloatArray(FaceDetector.NUM_ANCHORS) { -100f }
        rawScores[0] = 10f // sigmoid(10) ≈ 1.0，远超阈值
        val rawBoxes = FloatArray(FaceDetector.NUM_ANCHORS * FaceDetector.COORDS_PER_ANCHOR)
        // 框：cx 偏移 +64/128=0.5，cy +64/128=0.5，w=64/128=0.5，h=32/128=0.25
        rawBoxes[0] = 64f
        rawBoxes[1] = 64f
        rawBoxes[2] = 64f
        rawBoxes[3] = 32f
        // 关键点 0（右眼）：x +32/128=0.25，y +16/128=0.125
        rawBoxes[4] = 32f
        rawBoxes[5] = 16f

        val faces = FaceDetector.decodeDetections(rawBoxes, rawScores, anchors)

        assertEquals(1, faces.size)
        val f = faces[0]
        val ax = 0.5f / 16f
        val ay = 0.5f / 16f
        // cx = 64/128 + ax = 0.5 + 0.03125；w = 0.5
        val expectedLeft = (0.5f + ax) - 0.25f
        val expectedTop = (0.5f + ay) - 0.125f
        assertEquals(expectedLeft, f.box.left, 1e-5f)
        assertEquals(expectedTop, f.box.top, 1e-5f)
        assertEquals(0.5f, f.box.width, 1e-5f)
        assertEquals(0.25f, f.box.height, 1e-5f)
        // 关键点 0
        assertEquals(Point(0.25f + ax, 0.125f + ay), f.keypoints[0])
        // 6 个关键点都在
        assertEquals(FaceDetector.NUM_KEYPOINTS, f.keypoints.size)
    }

    @Test
    fun `解码_分数低于阈值被过滤`() {
        val anchors = FaceDetector.generateAnchors()
        val rawScores = FloatArray(FaceDetector.NUM_ANCHORS)
        rawScores[0] = 0f // sigmoid(0)=0.5，恰好等于阈值（不达标）
        val rawBoxes = FloatArray(FaceDetector.NUM_ANCHORS * FaceDetector.COORDS_PER_ANCHOR)

        val faces = FaceDetector.decodeDetections(rawBoxes, rawScores, anchors, minScore = 0.51f)
        assertTrue(faces.isEmpty())
    }

    @Test
    fun `解码_分数无意义时sigmoid压低`() {
        // 所有分数都是 -100（远低于 0），sigmoid 后 ≈ 0，全部被过滤
        val anchors = FaceDetector.generateAnchors()
        val rawScores = FloatArray(FaceDetector.NUM_ANCHORS) { -100f }
        val rawBoxes = FloatArray(FaceDetector.NUM_ANCHORS * FaceDetector.COORDS_PER_ANCHOR)
        val faces = FaceDetector.decodeDetections(rawBoxes, rawScores, anchors)
        assertTrue(faces.isEmpty())
    }

    // ===== IoU =====

    @Test
    fun `iou_完全重叠为1`() {
        val a = FaceBox(0f, 0f, 1f, 1f)
        assertEquals(1f, FaceDetector.iou(a, a), 1e-6f)
    }

    @Test
    fun `iou_不相交为0`() {
        val a = FaceBox(0f, 0f, 0.5f, 0.5f)
        val b = FaceBox(0.6f, 0.6f, 1f, 1f)
        assertEquals(0f, FaceDetector.iou(a, b), 1e-6f)
    }

    @Test
    fun `iou_半重叠为三分之一`() {
        // a 覆盖 [0,1]×[0,1]，b 覆盖 [0.5,1.5]×[0,1]
        // 交集面积 0.5（[0.5,1]×[0,1]），并集 = 1+1-0.5 = 1.5 → IoU = 1/3
        val a = FaceBox(0f, 0f, 1f, 1f)
        val b = FaceBox(0.5f, 0f, 1.5f, 1f)
        assertEquals(1f / 3f, FaceDetector.iou(a, b), 1e-5f)
    }

    // ===== NMS =====

    @Test
    fun `nms_重叠框保留最高分`() {
        val a = FaceDetector.Face(0.9f, FaceBox(0f, 0f, 0.5f, 0.5f), emptyList())
        val b = FaceDetector.Face(0.8f, FaceBox(0.4f, 0.4f, 0.9f, 0.9f), emptyList()) // 与 a 部分重叠
        val c = FaceDetector.Face(0.7f, FaceBox(0.45f, 0.45f, 0.95f, 0.95f), emptyList()) // 与 b 高度重叠

        val kept = FaceDetector.nonMaxSuppression(listOf(b, c, a), iouThreshold = 0.3f)
        // a 与 b/c 的 IoU 都 < 0.3？算一下：a 面积 0.25，b 面积 0.25，交集 (0.5-0.4)*(0.5-0.4)=0.01 → IoU 0.01/0.49≈0.02
        // b 与 c 交集 (0.9-0.45)*(0.9-0.45)=0.2025，并集 0.25+0.25-0.2025=0.2975 → IoU≈0.68 > 0.3
        assertEquals(2, kept.size)
        assertEquals(0.9f, kept[0].score, 1e-6f)
        assertEquals(0.8f, kept[1].score, 1e-6f)
    }

    @Test
    fun `nms_空列表返回空`() {
        assertTrue(FaceDetector.nonMaxSuppression(emptyList()).isEmpty())
    }

    @Test
    fun `nms_单框返回自身`() {
        val a = FaceDetector.Face(0.9f, FaceBox(0f, 0f, 0.5f, 0.5f), emptyList())
        val kept = FaceDetector.nonMaxSuppression(listOf(a))
        assertEquals(1, kept.size)
        assertEquals(a, kept[0])
    }
}
