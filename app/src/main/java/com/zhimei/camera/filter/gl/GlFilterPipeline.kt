package com.zhimei.camera.filter.gl

import android.util.Log
import androidx.camera.core.CameraEffect
import androidx.core.util.Consumer
import com.zhimei.camera.filter.FilterProcessor.FilterType
import com.zhimei.camera.filter.LutPresets
import com.zhimei.camera.filter.LutSampler
import java.util.concurrent.Executor

/**
 * GPU 滤镜管线对外入口（M5-01）。
 *
 * ## 职责
 * - 持有当前 [GlFilterProcessor]（GPU 渲染器）与其对应 [CameraEffect]
 * - [setFilter]：切滤镜（只改着色器 uniform，近乎零开销）
 * - [createEffect]：给 [com.zhimei.camera.camera.CameraController] 在每次绑定时创建 effect
 * - [release]：停止渲染并释放
 *
 * ## 为什么每次绑定都重建 processor
 * CameraX 重新绑定用例（如切换前后置）时会重新请求输入/输出 Surface，
 * 旧渲染器状态不再适用。重建最简单可靠；**当前滤镜会保留并应用到新渲染器**。
 *
 * ## 日志级别
 * - `i`：创建/释放
 */
object GlFilterPipeline {

    private const val TAG = "GlFilterPipeline"

    private var processor: GlFilterProcessor? = null

    /** 当前滤镜（跨重建保留） */
    private var currentType = FilterType.NONE

    /** 当前滤镜强度 0~1（跨重建保留，M5-03） */
    private var currentIntensity = 1f

    /**
     * 创建挂到相机用例的 CameraEffect。
     *
     * @param executor 回调执行器（建议主线程）
     * @param onError 渲染不可恢复错误回调
     * @param includeVideoCapture 是否**同时**作用到录像（M8-02）：
     *   - `false`（拍照模式）：只挂预览，成片的滤镜走 CPU 烘焙（M5-04）；
     *   - `true`（录像模式）：预览 + 录像都挂 —— 视频没有"事后烘焙"的机会，
     *     滤镜必须在取流阶段就生效（理由与风险见 [GlFilterEffect] 的类注释）。
     */
    fun createEffect(
        executor: Executor,
        onError: (Throwable) -> Unit,
        includeVideoCapture: Boolean = false
    ): CameraEffect {
        release()
        val p = GlFilterProcessor(executor)
        p.setFilter(currentType)
        // M5-03：滤镜强度也要跟着重建的渲染器恢复，否则"切前后置后强度回到 100%"
        p.setIntensity(currentIntensity)
        // M5-02：渲染器每次绑定都会重建，故把当前风格的 LUT 重新挂上
        //（LUT 像素数组由 LutPresets 缓存持有，此处只是重新上传为纹理）
        applyLutTo(p, currentType)
        processor = p
        val targets = if (includeVideoCapture) {
            CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE
        } else {
            CameraEffect.PREVIEW
        }
        Log.i(
            TAG,
            "创建 GPU 滤镜 effect（当前滤镜=${currentType.displayName}, " +
                    "强度=${(currentIntensity * 100).toInt()}%, " +
                    "作用=${if (includeVideoCapture) "预览+录像" else "仅预览"}）"
        )
        return GlFilterEffect(executor, p, Consumer { onError(it) }, targets)
    }

    /**
     * 切换滤镜（可在任意线程调用）。渲染未启动时仅记录，下次渲染生效。
     *
     * M5-02：同时同步该风格的 LUT。首次切换到某风格会**生成 LUT**（约几十毫秒），
     * 建议在 App 启动后调用 [LutPresets.warmUp] 预热以避免顿挫。
     */
    fun setFilter(type: FilterType) {
        currentType = type
        processor?.let { p ->
            p.setFilter(type)
            applyLutTo(p, type)
        }
    }

    /**
     * 设置滤镜强度（0~1，可在任意线程调用，M5-03 调色盘滑杆）。
     *
     * 强度同时作用于色彩矩阵与 LUT，`0` = 完全原图。只改 uniform，
     * 拖动滑杆时预览实时跟手。
     */
    fun setIntensity(value: Float) {
        currentIntensity = value.coerceIn(0f, 1f)
        processor?.setIntensity(currentIntensity)
    }

    /** 把某风格对应的 LUT 应用到渲染器（无风格时清除，回到仅色彩矩阵）。 */
    private fun applyLutTo(p: GlFilterProcessor, type: FilterType) {
        val lut = LutPresets.get(type)
        if (lut != null) {
            p.setLut(lut, LutSampler.LUT_SIZE)
        } else {
            p.clearLut()
        }
    }

    // 注：LUT 的对外设置接口（setLut / clearLut / setLutIntensity）已于 M5-03 移除 ——
    // LUT 现在完全由 setFilter 按当前风格自动跟随（见 applyLutTo），
    // 强度则由 setIntensity 统一控制（同时作用于矩阵与 LUT）。
    // 保留这些入口只会造成"M5-03 的强度"与"另一套 LUT 强度"两套状态互相覆盖。

    /**
     * 停止渲染并释放。幂等。
     */
    fun release() {
        processor?.stop()
        processor = null
        Log.d(TAG, "GPU 滤镜管线已释放")
    }
}
