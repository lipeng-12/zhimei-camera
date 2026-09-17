package com.zhimei.camera.filter

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.os.SystemClock
import android.util.Log

/**
 * 滤镜处理器 - 通过ColorMatrix实现热门滤镜效果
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
     * 应用滤镜到Bitmap
     */
    fun applyFilter(bitmap: Bitmap, filterType: FilterType): Bitmap {
        if (filterType == FilterType.NONE) {
            Log.v(TAG, "滤镜跳过: 原图（不做处理）")
            return bitmap
        }

        val startedAt = SystemClock.elapsedRealtime()
        Log.d(TAG, "应用滤镜 ${filterType.displayName}: 输入 ${bitmap.width}x${bitmap.height}, " +
                "源位图已回收=${bitmap.isRecycled}")
        val result = bitmap.copy(Bitmap.Config.ARGB_8888, true)
        if (result == null) {
            Log.e(TAG, "滤镜拷贝位图失败，返回原图: ${filterType.displayName}")
            return bitmap
        }
        val canvas = Canvas(result)
        val paint = Paint().apply {
            isAntiAlias = true
            colorFilter = ColorMatrixColorFilter(getColorMatrix(filterType))
        }
        canvas.drawBitmap(result, 0f, 0f, paint)
        Log.d(TAG, "滤镜 ${filterType.displayName} 完成: 输出 ${result.width}x${result.height} " +
                "(${result.byteCount / 1024}KB), 耗时=${SystemClock.elapsedRealtime() - startedAt}ms")
        return result
    }

    /**
     * 获取滤镜对应的ColorMatrix
     */
    private fun getColorMatrix(filterType: FilterType): ColorMatrix {
        return when (filterType) {
            FilterType.NONE -> ColorMatrix()

            // 繁华如梦：暖金色调，饱和度略降，高光偏暖
            FilterType.FANHUA -> ColorMatrix(floatArrayOf(
                1.1f, 0.1f, 0.0f, 0f, 15f,
                0.0f, 1.0f, 0.0f, 0f, 8f,
                0.0f, 0.0f, 0.85f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            ))

            // 拍光：复古胶片感，低对比度，偏青绿
            FilterType.SHIGUANG -> ColorMatrix(floatArrayOf(
                0.9f, 0.1f, 0.0f, 0f, 10f,
                0.05f, 0.95f, 0.05f, 0f, 5f,
                0.0f, 0.1f, 0.85f, 0f, 15f,
                0f, 0f, 0f, 1f, 0f
            ))

            // 胶片：经典胶片色调，偏暖黄，暗部偏绿
            FilterType.JIAOPIAN -> ColorMatrix(floatArrayOf(
                1.05f, 0.15f, 0.0f, 0f, 8f,
                0.0f, 1.0f, 0.05f, 0f, 4f,
                0.0f, 0.05f, 0.85f, 0f, 10f,
                0f, 0f, 0f, 1f, 0f
            ))

            // 黑白：经典黑白，保留层次感
            FilterType.HEIBAI -> ColorMatrix(floatArrayOf(
                0.3f, 0.59f, 0.11f, 0f, 0f,
                0.3f, 0.59f, 0.11f, 0f, 0f,
                0.3f, 0.59f, 0.11f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            ))

            // 日系：低饱和、偏青蓝、高亮度、柔和
            FilterType.RIXI -> ColorMatrix(floatArrayOf(
                0.85f, 0.05f, 0.05f, 0f, 15f,
                0.0f, 0.9f, 0.05f, 0f, 10f,
                0.05f, 0.1f, 0.95f, 0f, 20f,
                0f, 0f, 0f, 1f, 0f
            ))

            // 港风：高对比度、偏青绿暗部、暖色高光
            FilterType.GANGFENG -> ColorMatrix(floatArrayOf(
                1.15f, 0.05f, 0.0f, 0f, 5f,
                0.0f, 1.05f, 0.05f, 0f, 3f,
                0.0f, 0.1f, 0.9f, 0f, 8f,
                0f, 0f, 0f, 1f, 0f
            ))

            // 清新：高亮度、低对比、偏绿蓝
            FilterType.QINGXIN -> ColorMatrix(floatArrayOf(
                0.95f, 0.05f, 0.0f, 0f, 12f,
                0.0f, 1.05f, 0.05f, 0f, 10f,
                0.0f, 0.05f, 0.95f, 0f, 15f,
                0f, 0f, 0f, 1f, 0f
            ))

            // 暖阳：暖色调、高亮度、偏橙黄
            FilterType.NUANYANG -> ColorMatrix(floatArrayOf(
                1.15f, 0.1f, 0.0f, 0f, 12f,
                0.05f, 1.05f, 0.0f, 0f, 6f,
                0.0f, 0.0f, 0.8f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            ))

            // 森系：偏绿、低对比、自然清新
            FilterType.SENXI -> ColorMatrix(floatArrayOf(
                0.9f, 0.05f, 0.0f, 0f, 8f,
                0.05f, 1.1f, 0.05f, 0f, 8f,
                0.0f, 0.1f, 0.85f, 0f, 5f,
                0f, 0f, 0f, 1f, 0f
            ))
        }
    }

    /**
     * 获取所有滤镜列表
     */
    fun getAllFilters(): List<FilterType> {
        val all = FilterType.values().toList()
        Log.d(TAG, "可用滤镜 ${all.size} 种: ${all.joinToString { it.displayName }}")
        return all
    }
}
