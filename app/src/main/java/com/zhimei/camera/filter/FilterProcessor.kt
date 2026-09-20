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

    /** 滤镜类型 */
    enum class FilterType(val displayName: String, val iconRes: String) {
        NONE("原图", "⚪"),
        FANHUA("繁华如梦", "🌸"),
        SHIGUANG("拾光", "📷"),
        JIAOPIAN("胶片", "🎞️"),
        HEIBAI("黑白", "⚫"),
        RIXI("日系", "🍃"),
        GANGFENG("港风", "🌆"),
        QINGXIN("清新", "💧"),
        NUANYANG("暖阳", "☀️"),
        SENXI("森系", "🌲")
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
