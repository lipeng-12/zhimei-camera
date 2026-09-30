package com.zhimei.camera.filter

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.os.SystemClock
import android.util.Log

/**
 * 滤镜处理器（CPU 路径）。
 *
 * 负责**拍照时**把滤镜烧进成片（预览的实时滤镜由 `filter/gl/` 的 GPU 管线负责，见 M5-01）。
 *
 * 色彩矩阵定义已集中到 [FilterMatrices]（CPU/GPU 共用同一套，避免"预览与成片不一致"），
 * 本类只负责把矩阵画到位图上。
 */
class FilterProcessor {

    companion object {
        private const val TAG = "FilterProcessor"
    }

    /**
     * 滤镜类型（2026-09-30 全面替换为**徕卡/小米相机风格**）。
     *
     * 原 8 个自研风格（繁华如梦/拾光/胶片/黑白/日系/港风/清新/暖阳/森系）已按用户要求
     * 替换为小米/徕卡相机上常见的那 9 个，便于与系统相机对照。
     *
     * 每个滤镜在 [FilterMatrices]（线性色彩矩阵）与 [LutPresets]（非线性 LUT 参数）
     * 各有一份定义，两者叠加出最终风格。
     */
    enum class FilterType(val displayName: String, val iconRes: String) {
        NONE("原图", "⚪"),
        LEICA_VIBRANT("徕卡生动", "🎨"),
        LEICA_CLASSIC("徕卡经典", "🏙️"),
        LEICA_BW("徕卡黑白双摄", "⚫"),
        MONO_SOFT("单色柔和", "🌫️"),
        MONO_HARD("单色硬朗", "⬛"),
        LEICA_NATURAL("徕卡自然", "📷"),
        LEICA_VIVID("徕卡鲜艳", "🌈"),
        ORANGE_FILM("橘调胶片", "🍊"),
        COOL_CYAN("冷白青调", "❄️")
    }

    /**
     * 应用滤镜到 Bitmap（CPU，拍照链路用）。
     *
     * @param intensity 滤镜强度 0~1（M5-03 调色盘滑杆）。**必须与预览用同一个值**，
     *   否则会出现"取景时看着淡、拍出来很浓"。0 表示不处理（等同原图）。
     */
    fun applyFilter(bitmap: Bitmap, filterType: FilterType, intensity: Float = 1f): Bitmap {
        if (filterType == FilterType.NONE || intensity <= 0f) {
            Log.v(TAG, "滤镜跳过: ${if (filterType == FilterType.NONE) "原图" else "强度为 0"}（不做处理）")
            return bitmap
        }

        val startedAt = SystemClock.elapsedRealtime()
        Log.d(TAG, "应用滤镜 ${filterType.displayName}（强度=${(intensity * 100).toInt()}%）: " +
                "输入 ${bitmap.width}x${bitmap.height}, 源位图已回收=${bitmap.isRecycled}")
        val result = bitmap.copy(Bitmap.Config.ARGB_8888, true)
        if (result == null) {
            Log.e(TAG, "滤镜拷贝位图失败，返回原图: ${filterType.displayName}")
            return bitmap
        }
        val canvas = Canvas(result)
        val paint = Paint().apply {
            isAntiAlias = true
            colorFilter = ColorMatrixColorFilter(getColorMatrix(filterType, intensity))
        }
        canvas.drawBitmap(result, 0f, 0f, paint)
        Log.d(TAG, "滤镜 ${filterType.displayName} 完成: 输出 ${result.width}x${result.height} " +
                "(${result.byteCount / 1024}KB), 耗时=${SystemClock.elapsedRealtime() - startedAt}ms")
        return result
    }

    /**
     * 获取滤镜对应的 ColorMatrix（矩阵数据来自 [FilterMatrices]，CPU/GPU 一致）。
     */
    private fun getColorMatrix(filterType: FilterType, intensity: Float): ColorMatrix =
        ColorMatrix(FilterMatrices.matrixFor(filterType, intensity))

    /**
     * 获取所有滤镜列表
     */
    fun getAllFilters(): List<FilterType> {
        val all = FilterType.entries.toList()
        Log.d(TAG, "可用滤镜 ${all.size} 种: ${all.joinToString { it.displayName }}")
        return all
    }
}
