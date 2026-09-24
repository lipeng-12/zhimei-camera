package com.zhimei.camera.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.util.AttributeSet
import android.util.Log
import android.view.MotionEvent
import android.view.View
import com.zhimei.camera.editor.EditorGeometry

/**
 * 消除涂抹层（M6-07）：手指在图上涂抹，标记要消除的区域。
 *
 * ## 只做「触摸 → 掩码」+「掩码 → 高亮」，不做填充
 * 与 [CropOverlayView] 同一套分工：这里只负责把手势转成掩码位图、把掩码画成半透明高亮。
 * 实际的 inpainting 填充交给 `editor/Inpaint.kt`（纯函数、有单测），本层不碰像素算法。
 *
 * ## 掩码存储
 * 一张与**显示图同尺寸**的 ARGB 位图：涂抹处画不透明（alpha=255），未涂处透明。
 * 逻辑上「alpha > 0 = 待消除」；显示时用颜色滤镜把不透明处染成半透明红。
 * ★ 掩码与显示图同尺寸（≤2048），保存时由上层缩放到原分辨率后重做（与裁剪/调色同一套「预览↔导出」约定）。
 *
 * ## 坐标换算与 [CropOverlayView] 同源
 * 图像显示矩形由 [EditorGeometry.fitCenterRect] 算一次存下来，绘制与触摸都读它 ——
 * 各算一次会差 1~2 像素，手感变成「笔刷画在这里却涂到别处」。
 *
 * ## 日志级别
 * - `d`：设置图像尺寸、清除
 * ★ 不在 `onDraw` 与 `ACTION_MOVE` 打日志 —— 每帧/每次移动都触发的回调，会把日志刷爆。
 */
class EraseOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        private const val TAG = "EraseOverlay"

        /** 涂抹高亮色（半透明红，只作视觉提示，不影响填充逻辑） */
        private const val HIGHLIGHT_COLOR = 0x59FF3B30.toInt()
    }

    /** 笔刷半径（**图像像素**，与分辨率无关，保存时随图缩放） */
    var brushRadius = 32f

    private val density = resources.displayMetrics.density

    /** 图像显示矩形 `[left, top, width, height]`（控件像素） */
    private var imageRect = intArrayOf(0, 0, 0, 0)

    private var imageWidth = 0
    private var imageHeight = 0

    /** 掩码位图（与显示图同尺寸）及其画布 */
    private var maskBitmap: Bitmap? = null
    private var maskCanvas: Canvas? = null

    /** 在掩码上画实心圆的画笔（不透明即可，颜色被滤镜替换） */
    private val brushPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    /** 把掩码的不透明处染成半透明红的滤镜 */
    private val highlightPaint = Paint().apply {
        colorFilter = PorterDuffColorFilter(HIGHLIGHT_COLOR, PorterDuff.Mode.SRC_IN)
    }

    // ★ 预分配的绘制目标矩形（2026-09-23 体检 🟠-10）：
    //   原先 onDraw 里**每帧**都新建一个 RectF，而 onDraw 是每帧回调（约 60fps），
    //   持续分配会加剧 GC 抖动。改成字段复用 —— onDraw 里只 set 值，不再新建。
    //   （lint 的 DrawAllocation 规则也点名了这里。）
    private val maskDstRect = android.graphics.RectF()

    /**
     * 是否已有涂抹标记的**增量标志**（2026-09-23 体检 🟠-8）。
     *
     * 原先 [hasMarks] 每次都要把整张掩码取出成 IntArray 再全图扫描 —— 2048×1536 就是
     * 一次约 12MB 的分配 + 300 万次比较，而它是在**主线程**点「确认」时调用的。
     * 改成"落笔时置位、清空/换图时复位"，[hasMarks] 退化为 O(1)。
     */
    private var hasAnyMark = false

    /** 设置要涂抹的图像尺寸（进入消除模式 / 换图时调用）。 */
    fun setImageSize(width: Int, height: Int) {
        if (imageWidth == width && imageHeight == height) return
        imageWidth = width
        imageHeight = height
        // 换尺寸 → 旧掩码作废（先断开引用再回收，顺序反了可能让正在绘制的 View 拿到已回收位图）
        val old = maskBitmap
        maskBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        maskCanvas = Canvas(maskBitmap!!)
        if (old != null && !old.isRecycled) old.recycle()
        hasAnyMark = false
        Log.d(TAG, "设置图像尺寸: ${width}x${height}, 笔刷半径=$brushRadius")
        updateImageRect()
        invalidate()
    }

    /** 清空所有涂抹标记。 */
    fun clear() {
        maskCanvas?.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        hasAnyMark = false
        Log.d(TAG, "清除涂抹标记")
        invalidate()
    }

    /**
     * 是否有涂抹标记。
     *
     * ★ 改为读增量标志，不再全图扫描（2026-09-23 体检 🟠-8）：调用点在**主线程**，
     *   而全图扫描要分配 w×h 的 IntArray（2048×1536 ≈ 12MB）再逐像素比较，是明显的掉帧点。
     */
    fun hasMarks(): Boolean = hasAnyMark

    /**
     * 提取掩码（`true` = 待消除）。
     * @return 与显示图同尺寸的掩码数组；尚未设置尺寸时返回 null
     */
    fun getMask(): BooleanArray? {
        val bmp = maskBitmap ?: return null
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val mask = BooleanArray(w * h)
        for (i in pixels.indices) mask[i] = (pixels[i] ushr 24) != 0
        return mask
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateImageRect()
    }

    private fun updateImageRect() {
        val next = EditorGeometry.fitCenterRect(width, height, imageWidth, imageHeight)
        if (next.contentEquals(imageRect)) return
        imageRect = next
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = maskBitmap ?: return
        val imageW = imageRect[2].toFloat()
        val imageH = imageRect[3].toFloat()
        if (imageW <= 0f || imageH <= 0f) return
        // 把掩码画到图像显示矩形上（信箱式居中），不透明处被染成半透明红
        // ★ 复用预分配矩形，只 set 值不新建（2026-09-23 体检 🟠-10）
        maskDstRect.set(
            imageRect[0].toFloat(), imageRect[1].toFloat(),
            imageRect[0] + imageW, imageRect[1] + imageH
        )
        canvas.drawBitmap(bmp, null, maskDstRect, highlightPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val mc = maskCanvas ?: return false
        val imageW = imageRect[2].toFloat()
        val imageH = imageRect[3].toFloat()
        if (imageW <= 0f || imageH <= 0f) return false

        val imgX = (event.x - imageRect[0]) / imageW * imageWidth
        val imgY = (event.y - imageRect[1]) / imageH * imageHeight

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // ★ 无障碍（lint ClickableViewAccessibility）：重写了 onTouchEvent 的 View
                //   应在识别到"点击"时回调 performClick()。这里只在**按下**时回调一次 ——
                //   若放进 ACTION_MOVE，每移动一指都会产生一次 click 事件，TalkBack 会不停播报。
                performClick()
                mc.drawCircle(imgX, imgY, brushRadius, brushPaint)
                hasAnyMark = true
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                // 画实心圆（超出图像边界由 Canvas 自动裁剪）
                mc.drawCircle(imgX, imgY, brushRadius, brushPaint)
                hasAnyMark = true
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()
}
