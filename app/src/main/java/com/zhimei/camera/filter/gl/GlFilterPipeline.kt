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

    /**
     * 创建挂到预览的 CameraEffect。
     *
     * @param executor 回调执行器（建议主线程）
     * @param onError 渲染不可恢复错误回调
     */
    fun createEffect(executor: Executor, onError: (Throwable) -> Unit): CameraEffect {
        release()
        val p = GlFilterProcessor(executor)
        p.setFilter(currentType)
        // M5-02：渲染器每次绑定都会重建，故把当前风格的 LUT 重新挂上
        //（LUT 像素数组由 LutPresets 缓存持有，此处只是重新上传为纹理）
        applyLutTo(p, currentType)
        processor = p
        Log.i(TAG, "创建 GPU 滤镜 effect（当前滤镜=${currentType.displayName}）")
        return GlFilterEffect(executor, p, Consumer { onError(it) })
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

    /** 把某风格对应的 LUT 应用到渲染器（无风格时清除，回到仅色彩矩阵）。 */
    private fun applyLutTo(p: GlFilterProcessor, type: FilterType) {
        val lut = LutPresets.get(type)
        if (lut != null) {
            p.setLut(lut, LutSampler.LUT_SIZE)
        } else {
            p.clearLut()
        }
    }

    /**
     * 设置 LUT（M5-01 第 2 步）。
     *
     * 渲染未启动时忽略并打日志（LUT 数据较大，不予长期持有）——请在预览启动后再设置。
     */
    fun setLut(pixels: IntArray, lutSize: Int) {
        val p = processor
        if (p == null) {
            Log.w(TAG, "渲染未启动，LUT 设置被忽略（请在预览启动后再设置）")
            return
        }
        p.setLut(pixels, lutSize)
    }

    /** 停用 LUT（回到仅色彩矩阵）。 */
    fun clearLut() {
        processor?.clearLut()
    }

    /** 设置 LUT 强度（0~1）。 */
    fun setLutIntensity(value: Float) {
        processor?.setLutIntensity(value)
    }

    /**
     * 停止渲染并释放。幂等。
     */
    fun release() {
        processor?.stop()
        processor = null
        Log.d(TAG, "GPU 滤镜管线已释放")
    }
}
