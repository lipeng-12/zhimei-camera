package com.zhimei.camera.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.Log
import android.view.MotionEvent
import android.view.View
import com.zhimei.camera.editor.CropBox
import com.zhimei.camera.editor.EditorGeometry

/**
 * 裁剪遮罩层（M6-02）。
 *
 * 画在图片**之上**：框外压暗、框内留亮，四角有可拖动的把手，框内叠三条三分线。
 *
 * ## 只做"显示 + 触摸"，不做几何计算
 * 拖到哪、边界怎么夹、比例怎么锁，全部交给 [EditorGeometry]（纯函数、有单测）。
 * 本类只负责两件事：把归一化框换算成控件坐标画出来；把手指坐标换算成归一化坐标喂进去。
 * 边界一旦模糊，"同一个 bug 要在两个地方各改一次"，所以刻意切干净。
 *
 * ## 换算必须与绘制同源
 * 图像显示矩形由 [EditorGeometry.fitCenterRect] 算一次、存下来，
 * 绘制和触摸都读它 —— 各算一次很容易差 1~2 像素，手感变成"把手画在这里却抓不住"。
 *
 * ## 日志级别
 * - `d`：手势开始（命中哪个把手）、手势结束（最终裁剪框）
 * ★ 不在 `onDraw` 与 `ACTION_MOVE` 里打日志 —— 那是每帧/每次移动都触发的回调，会把日志刷爆。
 */
class CropOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        private const val TAG = "CropOverlay"

        /** 手指命中容差（dp）。太小会点不中，太大对角会互相抢。 */
        private const val TOUCH_RADIUS_DP = 28f

        /** 把手半径（dp） */
        private const val HANDLE_RADIUS_DP = 8f

        /** 框外遮罩颜色（70% 黑）。★ 用 val 而非 const：`0xB3000000` 超出 Int 范围，
         *  需要 `.toInt()` 转换，而 const 不允许函数调用。 */
        private val MASK_COLOR = 0xB3000000.toInt()

        /** 三分线颜色（40% 白），比边框淡，不抢视觉 */
        private const val GRID_COLOR = 0x66FFFFFF
    }

    /** 当前裁剪框（归一化）。由外部设置；用户拖动后通过 [onBoxChanged] 回报。 */
    var cropBox: CropBox = CropBox.FULL
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** 锁定的像素宽高比；null 表示自由裁剪。 */
    var aspectRatio: Float? = null

    /** 用户拖动改变了裁剪框时回调（每次移动都会触发，调用方不要在这里做重活）。 */
    var onBoxChanged: ((CropBox) -> Unit)? = null

    private val density = resources.displayMetrics.density

    /** 图像在控件内的显示矩形 `[left, top, width, height]`（控件像素） */
    private var imageRect = intArrayOf(0, 0, 0, 0)

    private var imageWidth = 0
    private var imageHeight = 0

    private var activeHandle = EditorGeometry.HANDLE_NONE
    private var lastU = 0f
    private var lastV = 0f

    private val maskPaint = Paint().apply { color = MASK_COLOR; style = Paint.Style.FILL }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = GRID_COLOR
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }

    /** 白色外框下面垫一圈深色，保证在纯白照片上也看得见 */
    private val borderShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99000000.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 4f * density
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val handleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99000000.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }

    private val boxRect = RectF()

    /** 告知本控件要显示哪张图（像素尺寸），用于算显示矩形。 */
    fun setImageSize(width: Int, height: Int) {
        if (imageWidth == width && imageHeight == height) return
        imageWidth = width
        imageHeight = height
        Log.d(TAG, "设置图像尺寸: ${width}x${height}, 控件=${this.width}x${this.height}")
        updateImageRect()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateImageRect()
    }

    private fun updateImageRect() {
        val next = EditorGeometry.fitCenterRect(width, height, imageWidth, imageHeight)
        if (next.contentEquals(imageRect)) return
        imageRect = next
        Log.d(
            TAG,
            "图像显示矩形更新: left=${next[0]}, top=${next[1]}, w=${next[2]}, h=${next[3]}"
        )
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val imageW = imageRect[2].toFloat()
        val imageH = imageRect[3].toFloat()
        if (imageW <= 0f || imageH <= 0f) return

        val originX = imageRect[0].toFloat()
        val originY = imageRect[1].toFloat()
        boxRect.set(
            originX + cropBox.left * imageW,
            originY + cropBox.top * imageH,
            originX + cropBox.right * imageW,
            originY + cropBox.bottom * imageH
        )

        // ① 框外压暗：先把整块涂暗，再把裁剪框"挖掉"
        canvas.save()
        canvas.clipOutRect(boxRect)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), maskPaint)
        canvas.restore()

        // ② 三分线（只在框内画）
        canvas.save()
        canvas.clipRect(boxRect)
        val thirdW = boxRect.width() / 3f
        val thirdH = boxRect.height() / 3f
        for (i in 1..2) {
            val x = boxRect.left + thirdW * i
            val y = boxRect.top + thirdH * i
            canvas.drawLine(x, boxRect.top, x, boxRect.bottom, gridPaint)
            canvas.drawLine(boxRect.left, y, boxRect.right, y, gridPaint)
        }
        canvas.restore()

        // ③ 边框 + ④ 四角把手
        canvas.drawRect(boxRect, borderShadowPaint)
        canvas.drawRect(boxRect, borderPaint)
        val radius = HANDLE_RADIUS_DP * density
        drawHandle(canvas, boxRect.left, boxRect.top, radius)
        drawHandle(canvas, boxRect.right, boxRect.top, radius)
        drawHandle(canvas, boxRect.left, boxRect.bottom, radius)
        drawHandle(canvas, boxRect.right, boxRect.bottom, radius)
    }

    private fun drawHandle(canvas: Canvas, x: Float, y: Float, radius: Float) {
        canvas.drawCircle(x, y, radius, handlePaint)
        canvas.drawCircle(x, y, radius, handleStrokePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val imageW = imageRect[2].toFloat()
        val imageH = imageRect[3].toFloat()
        if (imageW <= 0f || imageH <= 0f) return false

        val u = (event.x - imageRect[0]) / imageW
        val v = (event.y - imageRect[1]) / imageH
        // 容差按"较短的显示边"换算：横竖两个方向的容差保持一致的手感
        val radius = TOUCH_RADIUS_DP * density / minOf(imageW, imageH)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activeHandle = EditorGeometry.hitTest(cropBox, u, v, radius)
                lastU = u
                lastV = v
                Log.d(TAG, "裁剪手势开始: handle=$activeHandle, 框=$cropBox")
                // ★ 无障碍（lint ClickableViewAccessibility）：重写了 onTouchEvent 的 View 应在
                //   识别到"点击"时回调 performClick()。只在**命中把手**的按下时回调，
                //   MOVE 里不回调（否则每移动一指都产生一次 click 事件，TalkBack 会不停播报）。
                if (activeHandle != EditorGeometry.HANDLE_NONE) performClick()
                return activeHandle != EditorGeometry.HANDLE_NONE
            }

            MotionEvent.ACTION_MOVE -> {
                if (activeHandle == EditorGeometry.HANDLE_NONE) return false
                val next = if (activeHandle == EditorGeometry.HANDLE_INSIDE) {
                    // 平移用"相对上次的增量"：直接跟手指绝对坐标会因按下点偏移而跳一下
                    EditorGeometry.moveBox(cropBox, u - lastU, v - lastV)
                } else {
                    EditorGeometry.resizeBox(
                        cropBox, activeHandle, u, v,
                        EditorGeometry.MIN_SIZE, aspectRatio, imageWidth, imageHeight
                    )
                }
                lastU = u
                lastV = v
                if (next != cropBox) {
                    cropBox = next
                    onBoxChanged?.invoke(next)
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (activeHandle != EditorGeometry.HANDLE_NONE) {
                    Log.d(TAG, "裁剪手势结束: 框=$cropBox")
                }
                activeHandle = EditorGeometry.HANDLE_NONE
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()
}
