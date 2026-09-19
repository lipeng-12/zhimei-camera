package com.zhimei.camera.debug

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View

/**
 * 性能仪表悬浮层（**调试用**）。
 *
 * ## 用途
 * 实时显示帧率、分析耗时、内存等指标，让每次改代码后**立刻看得出变好还是变坏**。
 * 碎片化开发最大的敌人不是难，而是"改了半天不知道有没有效果"，这个面板就是为此而生。
 *
 * ## 用法
 * 由 [PerfMonitor] 每秒调用一次 [update] 刷新数据；用户长按顶部信息栏切换显隐。
 * 仅在可调试包（debug APK）中启用，正式包不会显示。
 *
 * ## 实现约定（遵循项目日志规范）
 * - **不在 [onDraw] 里打日志**：本 View 每帧都要重绘，打日志会拖慢渲染。
 * - **不在 [onDraw] 里分配对象**：Paint、RectF 均预先创建；显示文本在 [update] 中一次性格式化好。
 */
class PerfOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** 指标状态，决定数值颜色，便于一眼看出异常。 */
    enum class Level { NORMAL, GOOD, WARN, BAD }

    /**
     * 一行指标。
     *
     * @param label 左侧标签（固定宽度列，保证多行对齐）
     * @param value 右侧数值（已格式化好的字符串）
     */
    data class Line(val label: String, val value: String, val level: Level = Level.NORMAL)

    private val density = resources.displayMetrics.density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC000000")
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4DFFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#99FFFFFF")
        textSize = sp(10f)
        isFakeBoldText = true
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B3FFFFFF")
        textSize = sp(11f)
        typeface = Typeface.MONOSPACE
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(11f)
        typeface = Typeface.MONOSPACE
        isFakeBoldText = true
    }
    private val bgRect = RectF()

    private var title = "性能仪表"
    private var lines: List<Line> = emptyList()

    private val padding = dp(8f)
    private val gap = dp(10f)
    private var lineHeight = dp(16f)
    private var labelColumnWidth = 0f

    /** 更新标题（通常带上"长按切换"之类的操作提示）。 */
    fun setTitle(text: String) {
        title = text
        requestLayout()
        invalidate()
    }

    /**
     * 刷新指标数据。每秒调用一次，**不要每帧调用**（会带来不必要的布局与重绘）。
     */
    fun update(newLines: List<Line>) {
        lines = newLines
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // 标签列宽度取所有标签中最宽的一个，保证数值列对齐
        var maxLabel = 0f
        var maxValue = 0f
        for (line in lines) {
            maxLabel = maxOf(maxLabel, labelPaint.measureText(line.label))
            maxValue = maxOf(maxValue, valuePaint.measureText(line.value))
        }
        labelColumnWidth = maxLabel

        val width = padding * 2 + maxLabel + gap + maxValue
        val contentHeight = lineHeight * (lines.size + 1) // +1 为标题行
        val height = padding * 2 + contentHeight

        setMeasuredDimension(
            resolveSize(width.toInt(), widthMeasureSpec),
            resolveSize(height.toInt(), heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val radius = dp(8f)
        bgRect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(bgRect, radius, radius, bgPaint)
        canvas.drawRoundRect(
            bgRect.left + 0.5f, bgRect.top + 0.5f,
            bgRect.right - 0.5f, bgRect.bottom - 0.5f,
            radius, radius, borderPaint
        )

        // 基线从 padding + 首行高度开始
        var baseline = padding + lineHeight - dp(4f)
        canvas.drawText(title, padding, baseline, titlePaint)

        for (line in lines) {
            baseline += lineHeight
            canvas.drawText(line.label, padding, baseline, labelPaint)
            valuePaint.color = colorFor(line.level)
            canvas.drawText(line.value, padding + labelColumnWidth + gap, baseline, valuePaint)
        }
    }

    private fun colorFor(level: Level): Int = when (level) {
        Level.NORMAL -> Color.parseColor("#FFFFFFFF")
        Level.GOOD -> Color.parseColor("#FF7BE38A")
        Level.WARN -> Color.parseColor("#FFFFB74D")
        Level.BAD -> Color.parseColor("#FFEF5350")
    }

    private fun dp(value: Float): Float = value * density

    private fun sp(value: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics
    )
}
