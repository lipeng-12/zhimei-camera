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
     * 磨皮效果：对区域做均值模糊，再与原图按档位混合。
     *
     * ## ★ 内存策略（T11 修复，2026-09-19）
     * 旧实现一次性把整图读进 `IntArray`，又 `copyOf()` 出一份副本：
     * 4000×3000 的照片需要 48MB × 2 = **约 96MB**，低内存机型连拍时极易 OOM。
     *
     * 现改为**滚动行缓冲**：只保留"上下各 r 行"共 `2r+1` 行的**原始**像素，
     * 逐行计算、逐行写回。
     * - 内存占用：从约 96MB 降到 `(2r+1) × 宽度 × 4B`
     *   （r=4、宽 4000 时约 **144KB**，仅原来的约 1/680）
     * - 效果：**像素混合公式与旧实现逐字一致，输出不变**
     * - 边界：模糊半径内的边界像素保持原样（与旧实现相同的处理范围）
     *
     * ## 为什么只留原始行就够
     * 写回是**自上而下**逐行进行的，而所有读取都来自窗口中的原始像素，
     * 每行一旦写回就不会再被当作输入，因此不会把"已模糊的结果"再拿去模糊。
     */
    private fun applySmoothing(bitmap: Bitmap, level: Int, faceBounds: Rect?) {
        val radius = when (level) {
            1 -> 2
            2 -> 4
            else -> 0
        }
        if (radius <= 0) {
            Log.d(TAG, "磨皮跳过: 档位=$level 对应模糊半径为 0")
            return
        }

        val width = bitmap.width
        val height = bitmap.height
        val rowCount = 2 * radius + 1
        val region = faceBounds ?: Rect(0, 0, width, height)

        // 处理范围与旧实现保持一致：四周留出 radius，避免取样越界
        val startX = maxOf(region.left + radius, radius)
        val endX = minOf(region.right - radius, width - radius)
        val startY = maxOf(region.top + radius, radius)
        val endY = minOf(region.bottom - radius, height - radius)

        if (startX >= endX || startY >= endY) {
            Log.w(TAG, "磨皮跳过: 可处理区域过小（region=$region, 位图=${width}x$height, 半径=$radius）")
            return
        }

        val startedAt = SystemClock.elapsedRealtime()
        val newBufferKb = rowCount.toLong() * width * 4 / 1024
        val oldBufferKb = width.toLong() * height * 4 * 2 / 1024
        Log.d(TAG, "磨皮开始: 档位=$level, 半径=$radius, " +
                "处理区=[$startX,$startY,$endX,$endY], 位图=${width}x$height")
        Log.i(TAG, "磨皮内存优化生效: 滚动窗口 ${rowCount} 行约 ${newBufferKb}KB" +
                "（旧实现需 ${oldBufferKb}KB，省约 ${oldBufferKb - newBufferKb}KB）")

        // 滚动窗口：图像行 i 的原始像素存放在槽位 (i % rowCount)
        val window = IntArray(rowCount * width)
        val outRow = IntArray(width)

        // 载入初始窗口：覆盖处理首行所需的 [startY-radius, startY+radius]。
        // ★ 槽位必须与主循环的取址规则**完全一致**：图像行 R 存于槽位 (R % rowCount)。
        //   若按 0,1,2… 顺序填槽，只有 (startY-radius) 恰好整除 rowCount 时才碰巧正确，
        //   其余情况会读到错位的行，画面出现串行/错乱。
        for (imageRow in (startY - radius)..(startY + radius)) {
            val slot = imageRow % rowCount
            bitmap.getPixels(window, slot * width, width, 0, imageRow, width, 1)
        }
        Log.v(TAG, "滚动窗口已载入: 行范围=[${startY - radius}, ${startY + radius}], 槽位数=$rowCount")

        val tapCount = rowCount * rowCount
        val blend = level * 0.3f

        for (y in startY until endY) {
            val origSlot = (y % rowCount) * width

            // 输出行先整体复制原始行，这样边界列自然保持原样
            System.arraycopy(window, origSlot, outRow, 0, width)

            for (x in startX until endX) {
                var r = 0
                var g = 0
                var b = 0

                // 纵向遍历窗口内的 2r+1 行，槽位从 (y-radius) 起逐行递增并回绕
                var slot = (y - radius) % rowCount
                for (i in 0 until rowCount) {
                    var idx = slot * width + x - radius
                    for (j in 0 until rowCount) {
                        val pixel = window[idx]
                        r += Color.red(pixel)
                        g += Color.green(pixel)
                        b += Color.blue(pixel)
                        idx++
                    }
                    slot++
                    if (slot == rowCount) slot = 0
                }

                val origPixel = window[origSlot + x]
                val blurR = r / tapCount
                val blurG = g / tapCount
                val blurB = b / tapCount

                // 混合原图与模糊图（档位越高模糊占比越大）—— 与旧实现公式一致
                val finalR = (Color.red(origPixel) * (1 - blend) + blurR * blend).toInt().coerceIn(0, 255)
                val finalG = (Color.green(origPixel) * (1 - blend) + blurG * blend).toInt().coerceIn(0, 255)
                val finalB = (Color.blue(origPixel) * (1 - blend) + blurB * blend).toInt().coerceIn(0, 255)

                outRow[x] = Color.argb(Color.alpha(origPixel), finalR, finalG, finalB)
            }

            // 写回本行（内部列已模糊，边界列仍是原值）
            bitmap.setPixels(outRow, 0, width, 0, y, width, 1)

            // 滑动窗口：补入下一行原始像素。
            // 下一行尚未被写回（写回自上而下进行），因此取到的仍是原始数据。
            val nextRow = y + radius + 1
            if (nextRow < height) {
                bitmap.getPixels(window, (nextRow % rowCount) * width, width, 0, nextRow, width, 1)
            }
        }

        Log.d(TAG, "磨皮完成: ${width}x$height, 档位=$level, " +
                "耗时=${SystemClock.elapsedRealtime() - startedAt}ms")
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
