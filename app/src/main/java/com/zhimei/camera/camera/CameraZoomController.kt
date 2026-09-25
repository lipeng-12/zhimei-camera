package com.zhimei.camera.camera

import android.util.Log
import androidx.camera.core.Camera
import com.zhimei.camera.ai.zoom.FocalRecommender
import java.util.Locale
import kotlin.math.abs

/**
 * 相机焦段下发器（M4-04）。
 *
 * ## 为什么用「变焦」而不是「手动切物理镜头」
 * M4-04 的目标是「按主体距离自动切镜头焦段（超广/主摄/长焦）」。工程上有两条路：
 * 1. 手动选物理镜头（`CameraSelector` + `CameraFilter` 按焦距筛摄像头），**解绑再绑定**；
 * 2. 用 [androidx.camera.core.CameraControl.setZoomRatio] 下发变焦倍数。
 *
 * 选 **方案 2**，原因：
 * - 在支持**逻辑多摄**的机型上，变焦到 2x 时 Camera2 HAL 会**自动切换到长焦物理镜头**
 *   （这正是手机原相机「2x 光学变焦」的实现方式），不用我们干预；
 * - 方案 1 的「解绑→绑定」会**黑屏、切换慢**，还会破坏系统的镜头自动调度；
 * - 无长焦 / 不支持逻辑多摄的机型上，变焦自动**降级为数码变焦**
 *   （受 `ZoomState.maxZoomRatio` 限制）——与规格「没长焦就做数码变焦」一致。
 *
 * ## 降级兜底
 * 下发前读 [androidx.camera.core.ZoomState]（`cameraInfo.zoomState`）拿 min/max，
 * 把目标倍数**裁剪到硬件支持范围**（见 [FocalRecommender.zoomRatioFor]）。
 * 读不到 ZoomState（相机未完全就绪）时跳过本次下发，不抛异常。
 *
 * ## 线程约定
 * [apply] 在主线程调用（变焦下发走 CameraX 内部线程）。
 *
 * ## 日志级别
 * - `i`：下发成功（里程碑：记下焦段与倍数）
 * - `d`：已在该焦段、无需下发
 * - `w`：相机未就绪 / 读不到变焦范围（降级跳过）
 * - `e`：下发异常
 */
object CameraZoomController {

    private const val TAG = "CameraZoomController"

    /** 认为「已经在该焦段」的倍数容差（避免同一焦段反复下发） */
    private const val ZOOM_EPSILON = 0.01f

    /**
     * 把焦段档位下发到相机（★ 需真机验证）。
     *
     * @param camera 已绑定的相机；为 null 时跳过并打 w 日志
     * @param tier 目标焦段档位
     */
    fun apply(camera: Camera?, tier: FocalRecommender.FocalTier) {
        if (camera == null) {
            Log.w(TAG, "相机尚未就绪，焦段（${tier.displayName}）未下发")
            return
        }
        try {
            // ① 读变焦范围（ZoomState 为 LiveData，相机刚起时可能还没值）
            val zoomState = camera.cameraInfo.zoomState.value
            if (zoomState == null) {
                Log.w(TAG, "读不到变焦范围（ZoomState 未就绪），跳过本次焦段下发: ${tier.displayName}")
                return
            }
            val minZoom = zoomState.minZoomRatio
            val maxZoom = zoomState.maxZoomRatio

            // ② 档位 → 倍数，按硬件范围裁剪
            val target = FocalRecommender.zoomRatioFor(tier, minZoom, maxZoom)
            val current = zoomState.zoomRatio

            // ③ 已在该焦段则不下发（避免同档位反复调用）
            if (abs(current - target) < ZOOM_EPSILON) {
                Log.d(TAG, "焦段已是 ${tier.displayName}（当前 ${zoomText(current)}），无需下发")
                return
            }

            // ④ 下发
            camera.cameraControl.setZoomRatio(target)
            Log.i(
                TAG,
                "焦段下发: ${tier.displayName} → ${zoomText(target)} " +
                        "(当前 ${zoomText(current)}, 硬件范围 ${zoomText(minZoom)}~${zoomText(maxZoom)})"
            )
        } catch (e: Exception) {
            Log.e(TAG, "焦段下发失败（${tier.displayName}）", e)
        }
    }

    /** 变焦倍数格式化（统一 Locale，避免小数分隔符随语言变化） */
    private fun zoomText(ratio: Float): String = String.format(Locale.US, "%.2fx", ratio)

    // ===== 手动变焦（2026-09-25，用户双指捏合）=====

    /** 变焦上下限与当前值（min, max, current）；相机未就绪时返回 null */
    data class ZoomBounds(val min: Float, val max: Float, val current: Float)

    /**
     * 读当前变焦范围与倍数（供手势按比例计算）。
     *
     * @return 相机未就绪 / 读不到 ZoomState 时返回 null
     */
    fun zoomBounds(camera: Camera?): ZoomBounds? {
        val zoomState = camera?.cameraInfo?.zoomState?.value ?: return null
        return ZoomBounds(zoomState.minZoomRatio, zoomState.maxZoomRatio, zoomState.zoomRatio)
    }

    /**
     * 手动设置变焦倍数（用户双指捏合）。
     *
     * 与 AI 自动焦段的区别：这里**不过档位表**，用户捏到多少就是多少，
     * 只按硬件范围 [ZoomBounds.min]~[ZoomBounds.max] 裁剪。
     *
     * @return 实际生效的倍数；相机未就绪时返回 null（调用方据此决定是否更新 UI）
     */
    fun setZoomRatio(camera: Camera?, ratio: Float): Float? {
        if (camera == null) {
            Log.w(TAG, "相机尚未就绪，手动变焦（${zoomText(ratio)}）未下发")
            return null
        }
        return try {
            val zoomState = camera.cameraInfo.zoomState.value ?: return null
            val target = ratio.coerceIn(zoomState.minZoomRatio, zoomState.maxZoomRatio)
            camera.cameraControl.setZoomRatio(target)
            target
        } catch (e: Exception) {
            Log.e(TAG, "手动变焦下发失败（${zoomText(ratio)}）", e)
            null
        }
    }
}
