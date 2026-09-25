package com.zhimei.camera.ai.pose

import com.zhimei.camera.ai.pose.PoseAdvisor.Advice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 身体姿态建议器（PoseAdvisor）的纯函数单元测试。
 */
class PoseAdvisorTest {

    /** 构造一个关键点位于 (x,y) 的人体，框归一化 */
    private fun person(
        hipX: Float, hipY: Float,
        shoulderX: Float, shoulderY: Float,
        boxHeight: Float = 0.6f
    ): PoseDetector.Person {
        val kp = listOf(
            PoseDetector.Point(hipX, hipY),       // 0 髋中点
            PoseDetector.Point(shoulderX, shoulderY) // 1 肩中点
        )
        val box = PoseDetector.PoseBox(0.3f, 0.1f, 0.7f, 0.1f + boxHeight)
        return PoseDetector.Person(score = 0.9f, box = box, keypoints = kp)
    }

    @Test
    fun `身体竖直_倾斜比0`() {
        val p = person(hipX = 0.5f, hipY = 0.8f, shoulderX = 0.5f, shoulderY = 0.3f)
        assertEquals(0f, PoseAdvisor.bodyTiltRatio(p), 1e-6f)
    }

    @Test
    fun `肩偏右_倾斜比为正`() {
        val p = person(hipX = 0.5f, hipY = 0.8f, shoulderX = 0.6f, shoulderY = 0.3f)
        assertTrue(PoseAdvisor.bodyTiltRatio(p) > 0f)
    }

    @Test
    fun `肩偏左_倾斜比为负`() {
        val p = person(hipX = 0.5f, hipY = 0.8f, shoulderX = 0.4f, shoulderY = 0.3f)
        assertTrue(PoseAdvisor.bodyTiltRatio(p) < 0f)
    }

    @Test
    fun `关键点不足_倾斜比0`() {
        val p = PoseDetector.Person(
            score = 0.9f,
            box = PoseDetector.PoseBox(0f, 0f, 0.5f, 0.5f),
            keypoints = listOf(PoseDetector.Point(0.5f, 0.5f)) // 只有 1 个点
        )
        assertEquals(0f, PoseAdvisor.bodyTiltRatio(p), 1e-6f)
    }

    @Test
    fun `身体倾斜_触发右歪`() {
        val p = person(hipX = 0.5f, hipY = 0.8f, shoulderX = 0.7f, shoulderY = 0.3f)
        assertTrue(PoseAdvisor.analyze(p).contains(Advice.BODY_TILT_RIGHT))
    }

    @Test
    fun `身体倾斜_触发左歪`() {
        val p = person(hipX = 0.5f, hipY = 0.8f, shoulderX = 0.3f, shoulderY = 0.3f)
        assertTrue(PoseAdvisor.analyze(p).contains(Advice.BODY_TILT_LEFT))
    }

    @Test
    fun `人体太小_触发离太远`() {
        val p = person(hipX = 0.5f, hipY = 0.8f, shoulderX = 0.5f, shoulderY = 0.3f, boxHeight = 0.1f)
        assertTrue(PoseAdvisor.analyze(p).contains(Advice.BODY_TOO_SMALL))
    }

    @Test
    fun `人体太大_触发离太近`() {
        val p = person(hipX = 0.5f, hipY = 0.8f, shoulderX = 0.5f, shoulderY = 0.3f, boxHeight = 1.0f)
        assertTrue(PoseAdvisor.analyze(p).contains(Advice.BODY_TOO_LARGE))
    }

    @Test
    fun `姿态正确_无建议`() {
        val p = person(hipX = 0.5f, hipY = 0.8f, shoulderX = 0.5f, shoulderY = 0.3f, boxHeight = 0.6f)
        assertTrue(PoseAdvisor.analyze(p).isEmpty())
    }
}
