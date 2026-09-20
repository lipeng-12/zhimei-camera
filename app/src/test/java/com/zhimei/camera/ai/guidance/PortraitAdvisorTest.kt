package com.zhimei.camera.ai.guidance

import com.zhimei.camera.ai.face.FaceDetector
import com.zhimei.camera.ai.guidance.PortraitAdvisor.Advice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 拍人构图建议器的单元测试（M3-03）。
 *
 * 覆盖头部倾斜角、面部朝向、人脸大小、头顶留白、analyze 主入口、facePlacement 落点，
 * 以及边界（关键点不足、正立、正对、退化）。全部为纯函数，不依赖 Android。
 *
 * 关键点顺序：0 右眼 / 1 左眼 / 2 鼻尖 / 3 嘴 / 4 右耳 / 5 左耳。
 */
class PortraitAdvisorTest {

    /** 构造一张人脸：框 + 6 关键点（顺序：右眼/左眼/鼻尖/嘴/右耳/左耳） */
    private fun face(
        left: Float, top: Float, right: Float, bottom: Float,
        rightEye: Pair<Float, Float>, leftEye: Pair<Float, Float>,
        nose: Pair<Float, Float>
    ): FaceDetector.Face {
        val kp = listOf(
            FaceDetector.Point(rightEye.first, rightEye.second),  // 0 右眼
            FaceDetector.Point(leftEye.first, leftEye.second),    // 1 左眼
            FaceDetector.Point(nose.first, nose.second),          // 2 鼻尖
            FaceDetector.Point(nose.first, nose.second + 0.05f),  // 3 嘴（粗略）
            FaceDetector.Point(left - 0.01f, top + 0.5f),         // 4 右耳（粗略）
            FaceDetector.Point(right + 0.01f, top + 0.5f)         // 5 左耳（粗略）
        )
        return FaceDetector.Face(
            score = 0.9f,
            box = FaceDetector.FaceBox(left, top, right, bottom),
            keypoints = kp
        )
    }

    // ===== 头部倾斜角 =====

    @Test
    fun `倾斜角_双眼水平_为0`() {
        val f = face(0.3f, 0.3f, 0.7f, 0.6f, 0.4f to 0.4f, 0.6f to 0.4f, 0.5f to 0.5f)
        assertEquals(0f, PortraitAdvisor.headTiltAngleDeg(f), 1e-4f)
    }

    @Test
    fun `倾斜角_左眼低_头向左歪_正角`() {
        // 左眼(0.6, 0.5) 比右眼(0.4, 0.4) 更低 → dy>0 → 正角
        val f = face(0.3f, 0.3f, 0.7f, 0.7f, 0.4f to 0.4f, 0.6f to 0.5f, 0.5f to 0.55f)
        assertTrue(PortraitAdvisor.headTiltAngleDeg(f) > 0f)
    }

    @Test
    fun `倾斜角_右眼低_头向右歪_负角`() {
        // 左眼(0.6, 0.4) 比右眼(0.4, 0.5) 更高 → dy<0 → 负角
        val f = face(0.3f, 0.3f, 0.7f, 0.7f, 0.4f to 0.5f, 0.6f to 0.4f, 0.5f to 0.45f)
        assertTrue(PortraitAdvisor.headTiltAngleDeg(f) < 0f)
    }

    @Test
    fun `倾斜角_关键点不足_返回0`() {
        val f = FaceDetector.Face(
            score = 0.9f,
            box = FaceDetector.FaceBox(0.3f, 0.3f, 0.7f, 0.6f),
            keypoints = listOf(FaceDetector.Point(0.5f, 0.5f)) // 只有 1 个点
        )
        assertEquals(0f, PortraitAdvisor.headTiltAngleDeg(f), 1e-4f)
    }

    // ===== 面部朝向 =====

    @Test
    fun `朝向_鼻尖在双眼正中_为0`() {
        val f = face(0.3f, 0.3f, 0.7f, 0.6f, 0.4f to 0.4f, 0.6f to 0.4f, 0.5f to 0.5f)
        assertEquals(0f, PortraitAdvisor.faceYawRatio(f), 1e-4f)
    }

    @Test
    fun `朝向_鼻尖偏右_为正`() {
        // 双眼间距 0.2，鼻尖在 0.55（偏右 0.05）→ 0.05/0.2 = 0.25
        val f = face(0.3f, 0.3f, 0.7f, 0.6f, 0.4f to 0.4f, 0.6f to 0.4f, 0.55f to 0.5f)
        assertEquals(0.25f, PortraitAdvisor.faceYawRatio(f), 1e-4f)
    }

    @Test
    fun `朝向_关键点不足_返回0`() {
        val f = FaceDetector.Face(
            score = 0.9f,
            box = FaceDetector.FaceBox(0.3f, 0.3f, 0.7f, 0.6f),
            keypoints = listOf(FaceDetector.Point(0.4f, 0.4f), FaceDetector.Point(0.6f, 0.4f))
        )
        assertEquals(0f, PortraitAdvisor.faceYawRatio(f), 1e-4f)
    }

    // ===== 人脸大小 / 头顶留白 =====

    @Test
    fun `大小比例_直接取框高`() {
        val f = face(0.3f, 0.3f, 0.7f, 0.6f, 0.4f to 0.4f, 0.6f to 0.4f, 0.5f to 0.5f)
        assertEquals(0.3f, PortraitAdvisor.faceSizeRatio(f), 1e-4f)
    }

    @Test
    fun `留白比例_直接取框顶`() {
        val f = face(0.3f, 0.2f, 0.7f, 0.6f, 0.4f to 0.4f, 0.6f to 0.4f, 0.5f to 0.5f)
        assertEquals(0.2f, PortraitAdvisor.headroomRatio(f), 1e-4f)
    }

    // ===== analyze 主入口 =====

    @Test
    fun `analyze_姿势正确_返回空列表`() {
        // 头正、脸正对、大小 0.3（在 0.15~0.65 内）、留白 0.3（在 0.05~0.35 内）
        val f = face(0.3f, 0.3f, 0.7f, 0.6f, 0.4f to 0.4f, 0.6f to 0.4f, 0.5f to 0.5f)
        assertTrue(PortraitAdvisor.analyze(f).isEmpty())
    }

    @Test
    fun `analyze_头向左歪_给出HEAD_TILT_LEFT`() {
        val f = face(0.3f, 0.3f, 0.7f, 0.7f, 0.4f to 0.4f, 0.6f to 0.6f, 0.5f to 0.55f) // 左眼明显低
        val advice = PortraitAdvisor.analyze(f)
        assertTrue(advice.contains(Advice.HEAD_TILT_LEFT))
    }

    @Test
    fun `analyze_头向右歪_给出HEAD_TILT_RIGHT`() {
        val f = face(0.3f, 0.3f, 0.7f, 0.7f, 0.4f to 0.6f, 0.6f to 0.4f, 0.5f to 0.45f) // 右眼明显低
        val advice = PortraitAdvisor.analyze(f)
        assertTrue(advice.contains(Advice.HEAD_TILT_RIGHT))
    }

    @Test
    fun `analyze_脸没正对_给出FACE_TURNED`() {
        // 鼻尖偏右 0.3（> 0.25 阈值）
        val f = face(0.3f, 0.3f, 0.7f, 0.6f, 0.4f to 0.4f, 0.6f to 0.4f, 0.56f to 0.5f)
        val advice = PortraitAdvisor.analyze(f)
        assertTrue(advice.contains(Advice.FACE_TURNED))
    }

    @Test
    fun `analyze_脸太小_给出FACE_TOO_SMALL`() {
        val f = face(0.4f, 0.4f, 0.6f, 0.5f, 0.45f to 0.45f, 0.55f to 0.45f, 0.5f to 0.5f) // 高 0.1 < 0.15
        val advice = PortraitAdvisor.analyze(f)
        assertTrue(advice.contains(Advice.FACE_TOO_SMALL))
    }

    @Test
    fun `analyze_脸太大_给出FACE_TOO_LARGE`() {
        val f = face(0.1f, 0.1f, 0.9f, 0.9f, 0.3f to 0.4f, 0.7f to 0.4f, 0.5f to 0.6f) // 高 0.8 > 0.65
        val advice = PortraitAdvisor.analyze(f)
        assertTrue(advice.contains(Advice.FACE_TOO_LARGE))
    }

    @Test
    fun `analyze_留白太少_给出HEADROOM_TOO_LITTLE`() {
        val f = face(0.3f, 0.01f, 0.7f, 0.4f, 0.4f to 0.2f, 0.6f to 0.2f, 0.5f to 0.3f) // 顶 0.01 < 0.05
        val advice = PortraitAdvisor.analyze(f)
        assertTrue(advice.contains(Advice.HEADROOM_TOO_LITTLE))
    }

    @Test
    fun `analyze_留白太多_给出HEADROOM_TOO_MUCH`() {
        val f = face(0.3f, 0.5f, 0.7f, 0.8f, 0.4f to 0.6f, 0.6f to 0.6f, 0.5f to 0.7f) // 顶 0.5 > 0.35
        val advice = PortraitAdvisor.analyze(f)
        assertTrue(advice.contains(Advice.HEADROOM_TOO_MUCH))
    }

    @Test
    fun `analyze_多重问题_同时返回多条`() {
        // 头歪 + 脸太大，同时出现
        val f = face(0.1f, 0.1f, 0.9f, 0.9f, 0.3f to 0.3f, 0.7f to 0.5f, 0.5f to 0.6f)
        val advice = PortraitAdvisor.analyze(f)
        assertTrue(advice.contains(Advice.FACE_TOO_LARGE))
        assertTrue(advice.contains(Advice.HEAD_TILT_LEFT))
        assertFalse(advice.isEmpty())
    }

    // ===== facePlacement 落点（复用 ShiftAdvisor） =====

    @Test
    fun `facePlacement_脸在左上_指向最近三分点`() {
        // 脸框中心约 (0.2, 0.2)，最近三分点 (1/3, 1/3) → 向右下
        val f = face(0.1f, 0.1f, 0.3f, 0.3f, 0.15f to 0.2f, 0.25f to 0.2f, 0.2f to 0.25f)
        val shift = PortraitAdvisor.facePlacement(f)
        assertEquals(ShiftAdvisor.Direction.DOWN_RIGHT, shift.direction)
    }

    @Test
    fun `facePlacement_脸已在三分点_对齐`() {
        // 脸框中心正好 (1/3, 1/3)
        val f = face(0.3f, 0.3f, 0.366f, 0.366f, 0.31f to 0.32f, 0.35f to 0.32f, 0.333f to 0.35f)
        val shift = PortraitAdvisor.facePlacement(f)
        assertTrue(shift.isAligned)
    }
}
