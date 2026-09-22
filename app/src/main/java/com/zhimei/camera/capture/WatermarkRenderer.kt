package com.zhimei.camera.capture

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import kotlin.math.max
import kotlin.math.min

/**
 * 水印渲染（M7-02，规格 **D3**）。
 *
 * ## 需求
 * 「机身 / 自定义水印，默认可在设置关闭」—— 即在成片右下角标一行字：
 * 默认是**设备型号**（机身水印），用户也可以自定义（比如自己的名字或 ID）。
 *
 * ## 一条硬约束：水印必须与分辨率无关
 * 同一句话，画在 12MP 原图和 3MP 缩略图上，**视觉大小必须一致**。
 * 做法是把字号与边距都按**图像短边**取比例（而不是写死多少像素）。
 * 这与项目里"操作参数要存成与分辨率无关的形式"是同一条原则 —— 否则换个尺寸观感就变。
 *
 * ## 为什么可以直接画在传入的位图上
 * 这个位图是本次拍照**独有的副本**（[CaptureHandler] 里逐级 transform 出来的），
 * 画完就立刻写进相册、随即回收。所以这里原地绘制、省掉一次整图分配
 * （12MP 的 ARGB_8888 位图约 48MB，能不复制就不复制）。
 *
 * ## 日志
 * - `d`：绘制成功（含文字内容、字号、位置、耗时）
 * - `v`：跳过（开关关闭 / 文字为空）
 * - `w`：绘制失败或位图不可写（降级为"不加水印"，绝不因此让保存失败）
 */
object WatermarkRenderer {

    private const val TAG = "WatermarkRenderer"

    /** 字号 / 图像**短边**的比例 */
    const val FONT_RATIO = 0.030f

    /** 边距 / 图像短边的比例 */
    const val MARGIN_RATIO = 0.035f

    /** 字号下限（像素）：极小的图也保证看得见 */
    const val MIN_FONT_PX = 12f

    /** 文字最大宽度 / 图像宽度的比例（超过就先缩字号、再截断） */
    const val MAX_TEXT_WIDTH_RATIO = 0.55f

    /** 缩字号的下限系数（低于此值不再缩，改为截断 —— 否则水印小到看不清，等于没加） */
    const val MIN_FONT_SCALE = 0.6f

    /** 文字颜色：约 80% 不透明的白 */
    const val TEXT_COLOR = 0xCCFFFFFF.toInt()

    /** 阴影颜色：半透明黑，用来保证浅色背景上也能看清 */
    const val SHADOW_COLOR = 0xB3000000.toInt()

    /**
     * 解析最终要显示的文字。
     *
     * 自定义优先；自定义是空白（null / 空串 / 全空格）时退回兜底值（设备型号）。
     * 两者都为空则返回空串，调用方据此跳过绘制。
     */
    fun resolveText(custom: String?, fallback: String): String {
        val trimmed = custom?.trim().orEmpty()
        if (trimmed.isNotEmpty()) return trimmed
        return fallback.trim()
    }

    /** 图像短边（字号与边距都相对它取比例）。 */
    fun shortSide(width: Int, height: Int): Int = min(width, height)

    /** 基础字号（像素）。 */
    fun fontSizePx(width: Int, height: Int): Float =
        max(MIN_FONT_PX, shortSide(width, height) * FONT_RATIO)

    /** 边距（像素）。 */
    fun marginPx(width: Int, height: Int): Float =
        max(MIN_FONT_PX, shortSide(width, height) * MARGIN_RATIO)

    /** 允许的最大文字宽度（像素）。 */
    fun maxTextWidthPx(width: Int): Float = max(1f, width * MAX_TEXT_WIDTH_RATIO)

    /**
     * 文字过宽时收缩字号。
     *
     * @param baseSize      基础字号
     * @param measuredWidth 当前实测宽度
     * @param maxWidth      允许的最大宽度
     * @return 实际使用的字号（不低于 `baseSize × [MIN_FONT_SCALE]`；仍超宽由调用方截断）
     */
    fun fitFontSize(baseSize: Float, measuredWidth: Float, maxWidth: Float): Float {
        if (measuredWidth <= maxWidth || measuredWidth <= 0f) return baseSize
        val scaled = baseSize * (maxWidth / measuredWidth)
        return max(baseSize * MIN_FONT_SCALE, scaled)
    }

    /**
     * 右下角对齐时文字的绘制锚点（`Canvas.drawText` 用的是**左下角基线**坐标）。
     *
     * @param descent 字体度量的 descent（基线以下的深度），用于把文字整体抬到边距之内
     * @return `[x, baselineY]`，x 不会小于 0（避免左侧溢出画面）
     */
    fun baselinePosition(
        width: Int,
        height: Int,
        textWidth: Float,
        descent: Float,
        margin: Float
    ): FloatArray {
        val x = (width - margin - textWidth).coerceAtLeast(0f)
        val y = (height - margin - descent).coerceAtMost(height.toFloat())
        return floatArrayOf(x, y)
    }

    /**
     * 把水印画到成片上（**原地修改** [bitmap]）。
     *
     * @return true 表示已绘制（false = 跳过或失败，均不影响保存流程）
     */
    fun draw(bitmap: Bitmap, text: String): Boolean {
        if (text.isBlank()) {
            Log.v(TAG, "水印跳过: 文字为空")
            return false
        }
        if (bitmap.isRecycled) {
            Log.w(TAG, "水印跳过: 位图已回收")
            return false
        }
        if (!bitmap.isMutable) {
            // Canvas 只能画在可变位图上；不动手而不是抛异常
            Log.w(TAG, "水印跳过: 位图不可写（isMutable=false）")
            return false
        }

        val startedAt = SystemClock.elapsedRealtime()
        return try {
            val w = bitmap.width
            val h = bitmap.height
            val baseFont = fontSizePx(w, h)
            val maxTextWidth = maxTextWidthPx(w)

            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = TEXT_COLOR
                textSize = baseFont
                // 轻微阴影：相当于给文字加了一层"描边"，浅色天空/白墙前也能看清
                setShadowLayer(baseFont * 0.12f, 0f, baseFont * 0.06f, SHADOW_COLOR)
            }

            // ① 先按基础字号测宽；② 超宽则缩字号；③ 缩到下限仍超宽则截断（加省略号）
            var content: CharSequence = text
            var measured = paint.measureText(content, 0, content.length)
            if (measured > maxTextWidth) {
                paint.textSize = fitFontSize(baseFont, measured, maxTextWidth)
                measured = paint.measureText(content, 0, content.length)
                if (measured > maxTextWidth) {
                    content = TextUtils.ellipsize(content, paint, maxTextWidth, TextUtils.TruncateAt.END)
                    measured = paint.measureText(content, 0, content.length)
                }
            }

            val margin = marginPx(w, h)
            val descent = paint.fontMetrics.descent
            val pos = baselinePosition(w, h, measured, descent, margin)

            Canvas(bitmap).drawText(content, 0, content.length, pos[0], pos[1], paint)

            Log.d(
                TAG,
                "水印已叠加: 「$content」字号=${"%.1f".format(paint.textSize)}px, " +
                        "位置=(${"%.0f".format(pos[0])}, ${"%.0f".format(pos[1])}), " +
                        "图=${w}x$h, 耗时=${SystemClock.elapsedRealtime() - startedAt}ms"
            )
            true
        } catch (e: Throwable) {
            // ★ 用 Throwable：`Error`（如 OOM）不在 Exception 体系里，不该让"加水印"这种事把保存搞崩
            Log.w(TAG, "水印绘制失败（本次不加水印，照片照常保存）: ${e.message}")
            false
        }
    }
}
