package com.zhimei.camera.params

import android.util.Log
import androidx.camera.core.Camera
import com.zhimei.camera.ai.SceneType

/**
 * 参数管理器 - 根据场景自动调节相机参数，支持手动微调
 */
class ParameterManager {

    companion object {
        private const val TAG = "ParameterManager"
    }

    /** 白平衡预设 */
    enum class WhiteBalance(val displayName: String) {
        AUTO("自动"),
        DAYLIGHT("日光"),
        CLOUDY("阴天"),
        INCANDESCENT("白炽灯"),
        FLUORESCENT("荧光灯"),
        SHADE("阴影")
    }

    /** 对焦模式 */
    enum class FocusMode(val displayName: String) {
        AUTO("自动对焦"),
        MACRO("微距"),
        INFINITY("无穷远"),
        CONTINUOUS("连续对焦")
    }

    /** 场景参数预设 */
    data class SceneParams(
        val exposureCompensation: Int = 0,
        val saturation: Int = 0,
        val contrast: Int = 0,
        val sharpness: Int = 0,
        val whiteBalance: WhiteBalance = WhiteBalance.AUTO,
        val focusMode: FocusMode = FocusMode.CONTINUOUS
    )

    // 当前场景参数
    private var currentParams = SceneParams()

    // 手动覆盖值（null = 使用场景推荐值）
    private var manualExposure: Int? = null
    private var manualSaturation: Int? = null
    private var manualContrast: Int? = null
    private var manualSharpness: Int? = null
    private var manualWhiteBalance: WhiteBalance? = null

    /**
     * 5种场景的参数预设
     */
    fun getParamsForScene(sceneType: SceneType): SceneParams {
        return when (sceneType) {
            SceneType.LANDSCAPE -> SceneParams(
                exposureCompensation = 0, saturation = 10, contrast = 5,
                sharpness = 10, whiteBalance = WhiteBalance.DAYLIGHT,
                focusMode = FocusMode.INFINITY
            )
            SceneType.ARCHITECTURE -> SceneParams(
                exposureCompensation = 0, saturation = 0, contrast = 10,
                sharpness = 15, whiteBalance = WhiteBalance.AUTO,
                focusMode = FocusMode.INFINITY
            )
            SceneType.PORTRAIT -> SceneParams(
                exposureCompensation = 1, saturation = 5, contrast = -5,
                sharpness = -5, whiteBalance = WhiteBalance.AUTO,
                focusMode = FocusMode.CONTINUOUS
            )
            SceneType.STILL_LIFE -> SceneParams(
                exposureCompensation = 0, saturation = 8, contrast = 5,
                sharpness = 10, whiteBalance = WhiteBalance.AUTO,
                focusMode = FocusMode.MACRO
            )
            SceneType.FOOD -> SceneParams(
                exposureCompensation = 1, saturation = 15, contrast = 5,
                sharpness = 5, whiteBalance = WhiteBalance.DAYLIGHT,
                focusMode = FocusMode.MACRO
            )
            SceneType.UNKNOWN -> SceneParams()
        }
    }

    /**
     * 应用场景参数到相机（硬件可调的部分）
     */
    fun applySceneParams(camera: Camera?, sceneType: SceneType) {
        val params = getParamsForScene(sceneType)
        currentParams = params
        applyToCamera(camera)
    }

    /**
     * 将当前参数应用到相机硬件
     */
    private fun applyToCamera(camera: Camera?) {
        camera ?: return
        try {
            // 曝光补偿
            val exposure = manualExposure ?: currentParams.exposureCompensation
            val range = camera.cameraInfo.exposureState.exposureCompensationRange
            val clamped = exposure.coerceIn(range.lower, range.upper)
            camera.cameraControl.setExposureCompensationIndex(clamped)
            Log.d(TAG, "曝光补偿: $clamped")
        } catch (e: Exception) {
            Log.e(TAG, "应用参数失败", e)
        }
    }

    // ===== 手动设置 =====

    fun setManualExposure(value: Int, camera: Camera?) {
        manualExposure = value
        applyToCamera(camera)
    }

    fun setManualSaturation(value: Int) {
        manualSaturation = value.coerceIn(-20, 20)
    }

    fun setManualContrast(value: Int) {
        manualContrast = value.coerceIn(-20, 20)
    }

    fun setManualSharpness(value: Int) {
        manualSharpness = value.coerceIn(-20, 20)
    }

    fun setManualWhiteBalance(wb: WhiteBalance, camera: Camera?) {
        manualWhiteBalance = wb
        // CameraX 不直接控制白平衡，需要 Camera2 互操作
        Log.d(TAG, "白平衡设置为: ${wb.displayName}")
    }

    // ===== 获取当前值 =====

    fun getCurrentExposure(): Int = manualExposure ?: currentParams.exposureCompensation
    fun getCurrentSaturation(): Int = manualSaturation ?: currentParams.saturation
    fun getCurrentContrast(): Int = manualContrast ?: currentParams.contrast
    fun getCurrentSharpness(): Int = manualSharpness ?: currentParams.sharpness
    fun getCurrentWhiteBalance(): WhiteBalance = manualWhiteBalance ?: currentParams.whiteBalance
    fun getCurrentFocusMode(): FocusMode = currentParams.focusMode

    /**
     * 清除手动覆盖，恢复场景自动参数
     */
    fun clearManualOverrides() {
        manualExposure = null
        manualSaturation = null
        manualContrast = null
        manualSharpness = null
        manualWhiteBalance = null
    }

    fun getCurrentParams(): SceneParams = currentParams
}
