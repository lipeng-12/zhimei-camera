package com.zhimei.camera.beauty

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log

/**
 * 美颜处理器 - 对照片进行磨皮、美白、瘦脸处理
 *
 * 强度等级：0=关闭, 1=轻度, 2=中度（需求文档要求3档，用SeekBar max=2实现）
 */
class BeautyProcessor {

    companion object {
        private const val TAG = "BeautyProcessor"
        private const val MAX_INTENSITY = 2
    }

    data class BeautySettings(
        val smoothLevel: Int = 0,   // 磨皮 0-2
        val whitenLevel: Int = 0,   // 美白 0-2
        val slimLevel: Int = 0      // 瘦脸 0-2
    ) {
        val isEnabled: Boolean get() = smoothLevel > 0 || whitenLevel > 0 || slimLevel > 0
    }

    /**
     * 应用美颜效果到Bitmap
     * @param original 原始照片
     * @param settings 美颜参数
     * @param faceBounds 人脸区域（用于局部处理），null则全图处理
     * @return 处理后的照片
     */
    fun applyBeauty(
        original: Bitmap,
        settings: BeautySettings,
        faceBounds: Rect? = null
    ): Bitmap {
        if (!settings.isEnabled) {
            Log.v(TAG, "美颜跳过: 磨皮/美白/瘦脸均为 0 档")
            return original
        }

        val startedAt = SystemClock.elapsedRealtime()
        Log.d(TAG, "开始美颜: 输入 ${original.width}x${original.height}, 参数=${getSettingsDescription(settings)}, " +
                "faceBounds=${faceBounds ?: "未提供（全图处理）"}")

        val result = original.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(result)

        // 1. 磨皮：使用模糊+混合实现皮肤平滑
        if (settings.smoothLevel > 0) {
            applySmoothing(result, settings.smoothLevel, faceBounds)
        }

        // 2. 美白：提高亮度，降低饱和度
        if (settings.whitenLevel > 0) {
            applyWhitening(canvas, settings.whitenLevel, faceBounds)
        }

        // 3. 瘦脸：通过轻微压缩人脸区域实现（简化实现）
        // 真正的瘦脸需要网格变形算法，这里用缩放模拟
        if (settings.slimLevel > 0 && faceBounds != null) {
            // 瘦脸需要更复杂的实现，这里预留接口
            Log.w(TAG, "瘦脸未生效: 档位=${settings.slimLevel}，需要网格变形算法（当前为预留接口）")
        } else if (settings.slimLevel > 0) {
            Log.w(TAG, "瘦脸未生效: 档位=${settings.slimLevel}，但未提供人脸区域（faceBounds 为空）")
        }

        Log.d(TAG, "美颜完成: 输出 ${result.width}x${result.height} (${result.byteCount / 1024}KB), " +
                "总耗时=${SystemClock.elapsedRealtime() - startedAt}ms")
        return result
    }

    /**
     * 磨皮效果：通过降低高频细节实现皮肤平滑
     * 简化实现：对人脸区域进行轻微模糊
     */
    private fun applySmoothing(bitmap: Bitmap, level: Int, faceBounds: Rect?) {
        val region = faceBounds ?: Rect(0, 0, bitmap.width, bitmap.height)
        val radius = when (level) {
            1 -> 2
            2 -> 4
            else -> 0
        }

        if (radius <= 0) {
            Log.d(TAG, "磨皮跳过: 档位=$level 对应模糊半径为 0")
            return
        }

        // 简化的均值模糊：对区域内每个像素取周围像素的平均值
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)

        val tempPixels = pixels.copyOf()

        // 内存提示：此处为整图 IntArray × 2（原图 + 副本）。
        // 4000x3000 的照片约需 48MB × 2 = 96MB，低内存机型存在 OOM 风险。
        // ImageAdjuster 的锐化已改为滚动 3 行缓冲，本方法尚未同步改造（见开发日志）。
        val bufferKb = bitmap.width.toLong() * bitmap.height * 4 * 2 / 1024
        Log.d(TAG, "磨皮开始: 档位=$level, 半径=$radius, 处理区域=$region, " +
                "整图缓冲约 ${bufferKb}KB (${bitmap.width}x${bitmap.height})")
        if (bufferKb > 32 * 1024) {
            Log.w(TAG, "磨皮内存占用偏高（约 ${bufferKb / 1024}MB），大图连拍时存在 OOM 风险")
        }

        for (y in (region.top + radius).coerceAtLeast(radius) until (region.bottom - radius).coerceAtMost(bitmap.height - radius)) {
            for (x in (region.left + radius).coerceAtLeast(radius) until (region.right - radius).coerceAtMost(bitmap.width - radius)) {
                var r = 0; var g = 0; var b = 0; var count = 0

                for (dy in -radius..radius) {
                    for (dx in -radius..radius) {
                        val idx = (y + dy) * bitmap.width + (x + dx)
                        val pixel = tempPixels[idx]
                        r += Color.red(pixel)
                        g += Color.green(pixel)
                        b += Color.blue(pixel)
                        count++
                    }
                }

                val idx = y * bitmap.width + x
                val origPixel = tempPixels[idx]
                val blurR = r / count
                val blurG = g / count
                val blurB = b / count

                // 混合原图和模糊图（level越高，模糊占比越大）
                val blend = level * 0.3f
                val finalR = (Color.red(origPixel) * (1 - blend) + blurR * blend).toInt().coerceIn(0, 255)
                val finalG = (Color.green(origPixel) * (1 - blend) + blurG * blend).toInt().coerceIn(0, 255)
                val finalB = (Color.blue(origPixel) * (1 - blend) + blurB * blend).toInt().coerceIn(0, 255)

                pixels[idx] = Color.argb(Color.alpha(origPixel), finalR, finalG, finalB)
            }
        }

        bitmap.setPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        Log.v(TAG, "磨皮完成: ${bitmap.width}x${bitmap.height}, 档位=$level")
    }

    /**
     * 美白效果：提高亮度
     */
    private fun applyWhitening(canvas: Canvas, level: Int, faceBounds: Rect?) {
        val brightness = when (level) {
            1 -> 15f
            2 -> 30f
            else -> 0f
        }

        if (brightness <= 0f) {
            Log.d(TAG, "美白跳过: 档位=$level")
            return
        }
        Log.d(TAG, "美白开始: 档位=$level, 亮度增量=$brightness, " +
                "区域=${faceBounds ?: "全图 (${canvas.width}x${canvas.height})"}")

        // 使用颜色矩阵提高亮度
        val colorMatrix = ColorMatrix(floatArrayOf(
            1f, 0f, 0f, 0f, brightness,
            0f, 1f, 0f, 0f, brightness,
            0f, 0f, 1f, 0f, brightness,
            0f, 0f, 0f, 1f, 0f
        ))

        val paint = Paint().apply {
            colorFilter = ColorMatrixColorFilter(colorMatrix)
            isAntiAlias = true
        }

        val rect = if (faceBounds != null) {
            RectF(faceBounds)
        } else {
            RectF(0f, 0f, canvas.width.toFloat(), canvas.height.toFloat())
        }

        // 用半透明方式叠加，效果更自然
        paint.alpha = (brightness / 30f * 128).toInt().coerceIn(0, 255)

        val tempBitmap = Bitmap.createBitmap(canvas.width, canvas.height, Bitmap.Config.ARGB_8888)
        val tempCanvas = Canvas(tempBitmap)
        tempCanvas.drawColor(Color.argb(paint.alpha, 255, 255, 255))
        canvas.drawBitmap(tempBitmap, null, rect, paint)
        tempBitmap.recycle()
        Log.v(TAG, "美白完成: 叠加 alpha=${paint.alpha}, 临时位图 ${canvas.width}x${canvas.height} 已回收")
    }

    /**
     * 获取美颜设置的文字描述
     */
    fun getSettingsDescription(settings: BeautySettings): String {
        if (!settings.isEnabled) return "美颜关闭"

        val parts = mutableListOf<String>()
        if (settings.smoothLevel > 0) {
            parts.add("磨皮${getLevelName(settings.smoothLevel)}")
        }
        if (settings.whitenLevel > 0) {
            parts.add("美白${getLevelName(settings.whitenLevel)}")
        }
        if (settings.slimLevel > 0) {
            parts.add("瘦脸${getLevelName(settings.slimLevel)}")
        }
        return parts.joinToString("、")
    }

    private fun getLevelName(level: Int): String {
        return when (level) {
            1 -> "轻度"
            2 -> "中度"
            else -> ""
        }
    }
}
