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
            SceneType.NIGHT -> SceneParams(
                exposureCompensation = 2, saturation = -5, contrast = 5,
                sharpness = 5, whiteBalance = WhiteBalance.INCANDESCENT,
                focusMode = FocusMode.CONTINUOUS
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
        Log.i(TAG, "应用场景参数: ${sceneType.displayName} → 曝光=${params.exposureCompensation}, " +
                "饱和度=${params.saturation}, 对比度=${params.contrast}, 锐度=${params.sharpness}, " +
                "白平衡=${params.whiteBalance.displayName}, 对焦=${params.focusMode.displayName}")
        applyToCamera(camera)
    }

    /**
     * 将当前参数应用到相机硬件
     */
    private fun applyToCamera(camera: Camera?) {
        if (camera == null) {
            Log.w(TAG, "相机尚未就绪，曝光参数未下发到硬件（仅保存在内存中，下次下发时生效）")
            return
        }
        try {
            // 曝光补偿
            val exposure = manualExposure ?: currentParams.exposureCompensation
            val range = camera.cameraInfo.exposureState.exposureCompensationRange
            val clamped = exposure.coerceIn(range.lower, range.upper)
            camera.cameraControl.setExposureCompensationIndex(clamped)
            Log.d(TAG, "曝光补偿下发: 目标=$exposure, 实际=$clamped " +
                    "(硬件范围 ${range.lower}~${range.upper}, 来源=${if (manualExposure != null) "手动" else "场景"})")
        } catch (e: Exception) {
            Log.e(TAG, "应用相机参数失败 (曝光目标=$currentParams.exposureCompensation)", e)
        }
    }

    // ===== 手动设置 =====

    fun setManualExposure(value: Int, camera: Camera?) {
        manualExposure = value
        Log.d(TAG, "手动曝光设为 $value（硬件可调，立即下发）")
        applyToCamera(camera)
    }

    fun setManualSaturation(value: Int) {
        manualSaturation = value.coerceIn(-20, 20)
        Log.d(TAG, "手动饱和度设为 $manualSaturation（拍照时由 ImageAdjuster 应用，预览画面不变）")
    }

    fun setManualContrast(value: Int) {
        manualContrast = value.coerceIn(-20, 20)
        Log.d(TAG, "手动对比度设为 $manualContrast（拍照时由 ImageAdjuster 应用，预览画面不变）")
    }

    fun setManualSharpness(value: Int) {
        manualSharpness = value.coerceIn(-20, 20)
        Log.d(TAG, "手动锐度设为 $manualSharpness（拍照时由 ImageAdjuster 卷积应用，预览画面不变）")
    }

    fun setManualWhiteBalance(wb: WhiteBalance, camera: Camera?) {
        manualWhiteBalance = wb
        // CameraX 不直接控制白平衡，需要 Camera2 互操作；
        // 当前实现改为拍照时由 ImageAdjuster 以 ColorMatrix 通道增益应用
        Log.i(TAG, "手动白平衡设为 ${wb.displayName}" +
                "（CameraX 无硬件白平衡能力，相机绑定=${camera != null}，将在拍照时以色彩矩阵应用）")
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
        Log.i(TAG, "清除全部手动覆盖，恢复场景自动参数: 曝光=$manualExposure, 饱和度=$manualSaturation, " +
                "对比度=$manualContrast, 锐度=$manualSharpness, " +
                "白平衡=${manualWhiteBalance?.displayName ?: "null"}")
        manualExposure = null
        manualSaturation = null
        manualContrast = null
        manualSharpness = null
        manualWhiteBalance = null
    }

    fun getCurrentParams(): SceneParams = currentParams
}
