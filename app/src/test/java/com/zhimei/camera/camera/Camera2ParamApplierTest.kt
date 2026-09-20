package com.zhimei.camera.camera

import android.hardware.camera2.CameraMetadata
import com.zhimei.camera.params.ParameterManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M4-03 Camera2 参数下发的单元测试。
 *
 * 只测 [Camera2ParamApplier] 的纯函数（枚举→Camera2 常量映射 + 降级判断），
 * 不测需要真机的 [Camera2ParamApplier.apply]。
 */
class Camera2ParamApplierTest {

    @Test
    fun `白平衡_自动_映射AUTO模式`() {
        assertEquals(
            CameraMetadata.CONTROL_AWB_MODE_AUTO,
            Camera2ParamApplier.awbModeFor(ParameterManager.WhiteBalance.AUTO)
        )
    }

    @Test
    fun `白平衡_日光_映射DAYLIGHT`() {
        assertEquals(
            CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT,
            Camera2ParamApplier.awbModeFor(ParameterManager.WhiteBalance.DAYLIGHT)
        )
    }

    @Test
    fun `白平衡_阴天_映射CLOUDY_DAYLIGHT`() {
        assertEquals(
            CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
            Camera2ParamApplier.awbModeFor(ParameterManager.WhiteBalance.CLOUDY)
        )
    }

    @Test
    fun `白平衡_白炽灯_映射INCANDESCENT`() {
        assertEquals(
            CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT,
            Camera2ParamApplier.awbModeFor(ParameterManager.WhiteBalance.INCANDESCENT)
        )
    }

    @Test
    fun `白平衡_荧光灯_映射FLUORESCENT`() {
        assertEquals(
            CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT,
            Camera2ParamApplier.awbModeFor(ParameterManager.WhiteBalance.FLUORESCENT)
        )
    }

    @Test
    fun `白平衡_阴影_映射SHADE`() {
        assertEquals(
            CameraMetadata.CONTROL_AWB_MODE_SHADE,
            Camera2ParamApplier.awbModeFor(ParameterManager.WhiteBalance.SHADE)
        )
    }

    @Test
    fun `对焦_自动_映射AUTO`() {
        assertEquals(
            CameraMetadata.CONTROL_AF_MODE_AUTO,
            Camera2ParamApplier.afModeFor(ParameterManager.FocusMode.AUTO)
        )
    }

    @Test
    fun `对焦_微距_映射MACRO`() {
        assertEquals(
            CameraMetadata.CONTROL_AF_MODE_MACRO,
            Camera2ParamApplier.afModeFor(ParameterManager.FocusMode.MACRO)
        )
    }

    @Test
    fun `对焦_连续_映射CONTINUOUS_PICTURE`() {
        assertEquals(
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
            Camera2ParamApplier.afModeFor(ParameterManager.FocusMode.CONTINUOUS)
        )
    }

    @Test
    fun `对焦_无穷远_降级为连续对焦`() {
        // Camera2 无「无穷远对焦」模式，应降级为连续对焦（拍远景时自动对远处）
        assertEquals(
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
            Camera2ParamApplier.afModeFor(ParameterManager.FocusMode.INFINITY)
        )
    }

    @Test
    fun `降级_目标为AUTO时原样保留`() {
        // AUTO 模式所有设备都支持，即使可用列表里没有它也不该再降
        assertEquals(
            CameraMetadata.CONTROL_AWB_MODE_AUTO,
            Camera2ParamApplier.resolveMode(
                CameraMetadata.CONTROL_AWB_MODE_AUTO,
                intArrayOf(), // 空列表
                CameraMetadata.CONTROL_AWB_MODE_AUTO
            )
        )
    }

    @Test
    fun `降级_目标在支持列表里_原样保留`() {
        val requested = CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT
        val available = intArrayOf(
            CameraMetadata.CONTROL_AWB_MODE_AUTO,
            CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT,
            CameraMetadata.CONTROL_AWB_MODE_SHADE
        )
        assertEquals(
            requested,
            Camera2ParamApplier.resolveMode(requested, available, CameraMetadata.CONTROL_AWB_MODE_AUTO)
        )
    }

    @Test
    fun `降级_目标不在支持列表_降级为AUTO`() {
        val requested = CameraMetadata.CONTROL_AWB_MODE_SHADE
        val available = intArrayOf(CameraMetadata.CONTROL_AWB_MODE_AUTO)
        assertEquals(
            CameraMetadata.CONTROL_AWB_MODE_AUTO,
            Camera2ParamApplier.resolveMode(requested, available, CameraMetadata.CONTROL_AWB_MODE_AUTO)
        )
    }

    @Test
    fun `降级_支持列表为空_降级为AUTO`() {
        val requested = CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT
        assertEquals(
            CameraMetadata.CONTROL_AWB_MODE_AUTO,
            Camera2ParamApplier.resolveMode(requested, intArrayOf(), CameraMetadata.CONTROL_AWB_MODE_AUTO)
        )
    }

    @Test
    fun `降级_支持列表为null_降级为AUTO`() {
        val requested = CameraMetadata.CONTROL_AF_MODE_MACRO
        assertEquals(
            CameraMetadata.CONTROL_AF_MODE_AUTO,
            Camera2ParamApplier.resolveMode(requested, null, CameraMetadata.CONTROL_AF_MODE_AUTO)
        )
    }

    @Test
    fun `对焦微距_在支持列表里_保留微距`() {
        val requested = Camera2ParamApplier.afModeFor(ParameterManager.FocusMode.MACRO)
        val available = intArrayOf(
            CameraMetadata.CONTROL_AF_MODE_AUTO,
            CameraMetadata.CONTROL_AF_MODE_MACRO
        )
        assertTrue(available.contains(requested))
        assertEquals(
            requested,
            Camera2ParamApplier.resolveMode(requested, available, CameraMetadata.CONTROL_AF_MODE_AUTO)
        )
    }
}
