package com.zhimei.camera.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.util.Log
import java.util.Locale

/**
 * 本机相机硬件能力**自动探测**。
 *
 * ## 为什么需要它
 * 规格里的「智能焦段推荐（M4-04）」「长焦 / 长曝光 / 实况 / RAW（M7-04）」都**依赖具体机型**：
 * 有的手机有长焦镜头，有的没有；有的支持 RAW 输出，有的不支持。
 *
 * 与其让用户手动告知机型、再写死分支，不如**运行时探测**：
 * **有这项能力就启用对应功能，没有就自动隐藏或降级**——用户换手机也不用改代码。
 *
 * ## 探测项
 * | 能力 | 用途 | 降级策略 |
 * |---|---|---|
 * | 长焦镜头 | M4-04 智能焦段 | 无长焦则只用数码变焦 |
 * | 多摄 | M4-04 | 单摄则隐藏镜头切换 |
 * | RAW 输出 | M7-04 RAW | 不支持则隐藏 RAW 开关 |
 * | 手动曝光（MANUAL_SENSOR） | M7-04 长曝光 | 不支持则降级为普通快门 |
 * | 闪光灯 | 通用 | 无则不显示闪光灯按钮 |
 *
 * ## 说明
 * 探测**不需要相机权限**（`getCameraIdList` 与 `getCameraCharacteristics` 均不需授权），
 * 但需要在相机可用时调用。任何异常都会被捕获并返回"全部不支持"的安全默认值。
 */
object DeviceCapability {

    private const val TAG = "DeviceCapability"

    /** 判定「存在长焦镜头」的焦距倍数阈值（相对最短焦距）。偏保守，宁可漏判不做误判。 */
    private const val TELEPHOTO_FOCAL_RATIO = 1.8f

    /**
     * 设备相机能力快照。
     *
     * @param cameraCount 摄像头总数（含前后）
     * @param backCameraCount 后置摄像头数量
     * @param hasTelephoto 是否检测到物理长焦镜头
     * @param minFocalLength 全机最短焦距（mm），用于区分超广角
     * @param maxFocalLength 全机最长焦距（mm）
     * @param maxDigitalZoom 最大数码变焦倍数
     * @param supportsRaw 是否支持 RAW（DNG）输出
     * @param supportsManualSensor 是否支持手动传感器控制（长曝光的硬件前提）
     * @param hasFlash 是否有闪光灯
     * @param hardwareLevel 硬件能力等级（LEGACY / LIMITED / FULL / LEVEL_3）
     * @param detected 探测是否成功（false 表示异常兜底，全部按不支持处理）
     */
    data class Capabilities(
        val cameraCount: Int = 0,
        val backCameraCount: Int = 0,
        val hasTelephoto: Boolean = false,
        val minFocalLength: Float = 0f,
        val maxFocalLength: Float = 0f,
        val maxDigitalZoom: Float = 1f,
        val supportsRaw: Boolean = false,
        val supportsManualSensor: Boolean = false,
        val hasFlash: Boolean = false,
        val hardwareLevel: String = "UNKNOWN",
        val detected: Boolean = false
    ) {
        /** 一行摘要，便于日志与调试面板展示。 */
        fun summary(): String = String.format(
            Locale.US,
            "摄像头=%d(后置%d) 长焦=%s 焦距=%.1f~%.1fmm 数码变焦=%.1fx " +
                    "RAW=%s 手动曝光=%s 闪光灯=%s 等级=%s",
            cameraCount, backCameraCount,
            if (hasTelephoto) "有" else "无",
            minFocalLength, maxFocalLength, maxDigitalZoom,
            if (supportsRaw) "支持" else "不支持",
            if (supportsManualSensor) "支持" else "不支持",
            if (hasFlash) "有" else "无",
            hardwareLevel
        )
    }

    /**
     * 探测本机相机能力。
     *
     * 探测失败时返回 [Capabilities.detected] 为 false 的默认值（全部按"不支持"处理），
     * 保证调用方**永远不需要判空**，且不会因为探测失败而崩溃。
     */
    fun detect(context: Context): Capabilities {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        Log.d(TAG, "开始探测相机硬件能力")

        return try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            if (manager == null) {
                Log.w(TAG, "无法获取 CameraManager，按全部不支持处理")
                return Capabilities()
            }

            val ids = manager.cameraIdList
            var backCount = 0
            var minFocal = Float.MAX_VALUE
            var maxFocal = 0f
            var maxZoom = 1f
            var raw = false
            var manualSensor = false
            var flash = false
            var primaryLevel = -1

            for (id in ids) {
                val ch = try {
                    manager.getCameraCharacteristics(id)
                } catch (e: Exception) {
                    Log.w(TAG, "读取摄像头 $id 特征失败，跳过: ${e.message}")
                    continue
                }

                val facing = ch.get(CameraCharacteristics.LENS_FACING)
                val isBack = facing == CameraCharacteristics.LENS_FACING_BACK
                if (isBack) backCount++

                // 焦距
                val focals = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                if (focals != null) {
                    for (f in focals) {
                        if (f > 0f) {
                            if (f < minFocal) minFocal = f
                            if (f > maxFocal) maxFocal = f
                        }
                    }
                }

                // 变焦能力
                val zoom = ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 0f
                if (zoom > maxZoom) maxZoom = zoom

                // 闪光灯
                if (ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) flash = true

                // 能力清单
                val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                if (caps != null) {
                    if (caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)) raw = true
                    if (caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)) {
                        manualSensor = true
                    }
                }

                // 硬件等级取后置摄像头中最高的那个（更能代表实际可用能力）
                val lv = ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: -1
                if (isBack && lv > primaryLevel) {
                    primaryLevel = lv
                }
            }

            if (minFocal == Float.MAX_VALUE) minFocal = 0f

            // 长焦判定：存在明显长于最短焦距的镜头，且确实有多个后置摄像头
            val hasTelephoto = backCount >= 2 &&
                    minFocal > 0f &&
                    maxFocal >= minFocal * TELEPHOTO_FOCAL_RATIO

            val capabilities = Capabilities(
                cameraCount = ids.size,
                backCameraCount = backCount,
                hasTelephoto = hasTelephoto,
                minFocalLength = minFocal,
                maxFocalLength = maxFocal,
                maxDigitalZoom = maxZoom,
                supportsRaw = raw,
                supportsManualSensor = manualSensor,
                hasFlash = flash,
                hardwareLevel = levelName(primaryLevel),
                detected = true
            )

            val costMs = android.os.SystemClock.elapsedRealtime() - startedAt
            Log.i(TAG, "硬件能力探测完成（${costMs}ms）: ${capabilities.summary()}")
            if (hasTelephoto) {
                Log.i(TAG, "检测到长焦镜头 → M4-04 智能焦段功能可启用")
            } else {
                Log.i(TAG, "未检测到长焦镜头 → 智能焦段将降级为数码变焦")
            }
            capabilities
        } catch (e: Exception) {
            Log.e(TAG, "相机硬件能力探测失败，按全部不支持处理", e)
            Capabilities()
        }
    }

    private fun levelName(level: Int): String = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "UNKNOWN"
    }

    /** 当前 Android 版本号，用于日志排查（API 30+ 有更多相机能力可探测）。 */
    fun androidApiLevel(): Int = Build.VERSION.SDK_INT
}
