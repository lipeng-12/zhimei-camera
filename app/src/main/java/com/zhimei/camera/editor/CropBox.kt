package com.zhimei.camera.editor

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 归一化裁剪框（M6-02）：坐标全部落在 `0..1`，表示"占当前显示图像的百分之几"。
 *
 * ## 为什么用归一化坐标而不是像素
 * 同一个裁剪框要同时作用在**两种分辨率**上：
 * - 屏幕上展示的是降采样图（≤2048）；
 * - 保存时要把同一裁剪范围**重做在原始分辨率**上（相机原图可能有 4000×3000）。
 *
 * 如果裁剪框存的是像素值，换分辨率时就得换算，很容易算错、还容易漏。
 * 存归一化值则天然与分辨率无关 —— 顺带把"编辑后图片变糊"这个坑绕开了：
 * 编辑过程在 2048 的图上跑（快、省内存），**导出时按同一比例在原图上重做一遍**，
 * 所以成片依旧是原始分辨率，不会因为"修过"而掉画质。
 *
 * ## 与 Android 无关
 * 刻意不依赖 `android.graphics.Rect` —— 那样 JVM 单元测试里会变成 stub（"not mocked"），
 * 几何算法就没法测了。全部用 `Float` + `IntArray` 表达。
 */
data class CropBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    /** 是否等于整幅图（用于判断"没裁过"，避免白白分配一张新位图）。 */
    fun isFull(eps: Float = 1e-3f): Boolean =
        left <= eps && top <= eps && right >= 1f - eps && bottom >= 1f - eps

    companion object {
        /** 整幅图 */
        val FULL = CropBox(0f, 0f, 1f, 1f)
    }
}

/**
 * 编辑页几何运算的**唯一出处**（M6-02）。
 *
 * 全部是纯函数：给同样的输入必然得到同样的输出，不持有状态、不碰 Android 类 ——
 * 因此 [EditorGeometry] 的每个函数都能被 JVM 单测直接锁死。
 * 裁剪框的边界处理（拖出画布、缩到负尺寸、比例锁定撑爆边界）是这类交互最容易出错的地方，
 * 靠"读代码觉得对"完全不可靠（本项目已多次验证这一点）。
 *
 * 坐标系约定：`u` 向右、`v` 向下，都是 `0..1`；原点在图像左上角。
 */
object EditorGeometry {

    const val HANDLE_NONE = 0
    const val HANDLE_TOP_LEFT = 1
    const val HANDLE_TOP_RIGHT = 2
    const val HANDLE_BOTTOM_LEFT = 3
    const val HANDLE_BOTTOM_RIGHT = 4
    const val HANDLE_INSIDE = 5

    /** 裁剪框最小边长（归一化）。太小会缩成一个点，用户再也拖不回来。 */
    const val MIN_SIZE = 0.08f

    /** 把值夹到 `[lo, hi]`；`hi < lo` 时返回 `lo`（`coerceIn` 在空区间会抛异常，故自写）。 */
    private fun clampTo(value: Float, lo: Float, hi: Float): Float = when {
        hi < lo -> lo
        value < lo -> lo
        value > hi -> hi
        else -> value
    }

    /**
     * 把任意四个边界约束成合法裁剪框：先夹到 `0..1`，再保证宽高不小于 [minSize]。
     *
     * 注意"撑开"的方向：宽度不够时**优先向右撑**，只有顶到右边界才改为向左收 ——
     * 这样拖到边角时框会贴着边界站住，而不是突然整体跳走。
     */
    fun clampBox(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        minSize: Float = MIN_SIZE
    ): CropBox {
        var l = clampTo(left, 0f, 1f)
        var t = clampTo(top, 0f, 1f)
        var r = clampTo(right, 0f, 1f)
        var b = clampTo(bottom, 0f, 1f)

        if (r - l < minSize) {
            r = min(l + minSize, 1f)
            l = clampTo(r - minSize, 0f, 1f)
        }
        if (b - t < minSize) {
            b = min(t + minSize, 1f)
            t = clampTo(b - minSize, 0f, 1f)
        }
        return CropBox(l, t, r, b)
    }

    /**
     * 整体平移（拖动框内部）。位移量按"相对上次触摸"的增量传入。
     *
     * 贴边即停（不反弹、不缩框）：框大小保持不变，超出部分被吃掉。
     */
    fun moveBox(box: CropBox, du: Float, dv: Float): CropBox {
        val w = box.width
        val h = box.height
        val l = clampTo(box.left + du, 0f, 1f - w)
        val t = clampTo(box.top + dv, 0f, 1f - h)
        return CropBox(l, t, l + w, t + h)
    }

    /**
     * 拖某个角改变大小。
     *
     * @param handle 必须是四个角之一，否则原样返回
     * @param u      手指的归一化横坐标
     * @param v      手指的归一化纵坐标
     * @param ratio  锁定的**像素**宽高比（如 1:1 传 1f）；null 表示自由裁剪
     * @param imgW   当前图像像素宽（换算比例用；自由裁剪时可传 0）
     * @param imgH   当前图像像素高
     *
     * 锁定比例时取"手指横竖两个方向推算出的框里较小的那个"，
     * 这样框永远不超出手指划过的范围，手感是"跟手但听话"。
     */
    fun resizeBox(
        box: CropBox,
        handle: Int,
        u: Float,
        v: Float,
        minSize: Float = MIN_SIZE,
        ratio: Float? = null,
        imgW: Int = 0,
        imgH: Int = 0
    ): CropBox {
        val isCorner = handle == HANDLE_TOP_LEFT || handle == HANDLE_TOP_RIGHT ||
                handle == HANDLE_BOTTOM_LEFT || handle == HANDLE_BOTTOM_RIGHT
        if (!isCorner) return box

        val movesLeft = handle == HANDLE_TOP_LEFT || handle == HANDLE_BOTTOM_LEFT
        val movesTop = handle == HANDLE_TOP_LEFT || handle == HANDLE_TOP_RIGHT

        if (ratio == null || ratio <= 0f || imgW <= 0 || imgH <= 0) {
            val l = if (movesLeft) clampTo(u, 0f, box.right - minSize) else box.left
            val r = if (movesLeft) box.right else clampTo(u, box.left + minSize, 1f)
            val t = if (movesTop) clampTo(v, 0f, box.bottom - minSize) else box.top
            val b = if (movesTop) box.bottom else clampTo(v, box.top + minSize, 1f)
            return CropBox(l, t, r, b)
        }

        // 像素宽高比 = ratio  ⇒  归一化宽高比 rn = ratio * imgH / imgW
        val rn = ratio * imgH.toFloat() / imgW.toFloat()
        val anchorU = if (movesLeft) box.right else box.left
        val anchorV = if (movesTop) box.bottom else box.top
        val maxW = if (movesLeft) anchorU else 1f - anchorU
        val maxH = if (movesTop) anchorV else 1f - anchorV

        val wantW = abs(u - anchorU)
        val wantH = abs(v - anchorV)
        var w = min(wantW, wantH * rn)
        var h = w / rn

        // 先按可用空间收，再按最小尺寸撑 —— 空间实在不够时以空间为上限（宁可小也不能出界）
        if (w > maxW) { w = maxW; h = w / rn }
        if (h > maxH) { h = maxH; w = h * rn }
        if (w < minSize) { w = minSize; h = w / rn }
        if (h < minSize) { h = minSize; w = h * rn }
        if (w > maxW) { w = maxW; h = w / rn }
        if (h > maxH) { h = maxH; w = h * rn }

        val l = if (movesLeft) anchorU - w else anchorU
        val t = if (movesTop) anchorV - h else anchorV
        return clampBox(l, t, l + w, t + h, minSize)
    }

    /**
     * 按锁定比例生成"居中、尽可能大"的裁剪框（切换比例预设时用）。
     *
     * @param ratio 目标像素宽高比（宽/高）
     */
    fun ratioBox(ratio: Float, imgW: Int, imgH: Int): CropBox {
        if (ratio <= 0f || imgW <= 0 || imgH <= 0) return CropBox.FULL
        val rn = ratio * imgH.toFloat() / imgW.toFloat()
        val w: Float
        val h: Float
        if (rn >= 1f) { w = 1f; h = 1f / rn } else { h = 1f; w = rn }
        val l = (1f - w) / 2f
        val t = (1f - h) / 2f
        return CropBox(l, t, l + w, t + h)
    }

    /**
     * 判断手指落在哪里：四个角优先，其次框内部。
     *
     * @param radius 触摸容差（归一化）。调用方按"手指粗细 ÷ 图像显示尺寸"换算。
     */
    fun hitTest(box: CropBox, u: Float, v: Float, radius: Float): Int {
        val nearLeft = abs(u - box.left) <= radius
        val nearRight = abs(u - box.right) <= radius
        val nearTop = abs(v - box.top) <= radius
        val nearBottom = abs(v - box.bottom) <= radius

        if (nearLeft && nearTop) return HANDLE_TOP_LEFT
        if (nearRight && nearTop) return HANDLE_TOP_RIGHT
        if (nearLeft && nearBottom) return HANDLE_BOTTOM_LEFT
        if (nearRight && nearBottom) return HANDLE_BOTTOM_RIGHT
        if (u >= box.left - radius && u <= box.right + radius &&
            v >= box.top - radius && v <= box.bottom + radius
        ) {
            return HANDLE_INSIDE
        }
        return HANDLE_NONE
    }

    /**
     * 算出图像在控件里的**显示矩形**（信箱式居中，等价于 ImageView 的 `fitCenter`）。
     *
     * @return `[left, top, width, height]`（控件坐标，像素）
     *
     * ★ 遮罩绘制与触摸换算必须用**同一个**函数、同一份结果 ——
     * 两边各算一次很容易差一两个像素，表现为"把手画在这里、却要偏一点才抓得住"。
     */
    fun fitCenterRect(viewW: Int, viewH: Int, imgW: Int, imgH: Int): IntArray {
        if (viewW <= 0 || viewH <= 0 || imgW <= 0 || imgH <= 0) return intArrayOf(0, 0, 0, 0)
        val scale = min(viewW.toFloat() / imgW, viewH.toFloat() / imgH)
        val w = (imgW * scale).roundToInt()
        val h = (imgH * scale).roundToInt()
        return intArrayOf((viewW - w) / 2, (viewH - h) / 2, w, h)
    }

    /**
     * 归一化裁剪框 → 像素矩形。
     *
     * @return `[x, y, width, height]`，保证落在图像内且宽高 ≥1
     * （`Bitmap.createBitmap` 传 0 宽会直接抛异常）。
     */
    fun toPixelBox(box: CropBox, imgW: Int, imgH: Int): IntArray {
        if (imgW <= 0 || imgH <= 0) return intArrayOf(0, 0, 0, 0)
        val x = (box.left * imgW).roundToInt().coerceIn(0, imgW - 1)
        val y = (box.top * imgH).roundToInt().coerceIn(0, imgH - 1)
        val w = (box.width * imgW).roundToInt().coerceIn(1, imgW - x)
        val h = (box.height * imgH).roundToInt().coerceIn(1, imgH - y)
        return intArrayOf(x, y, w, h)
    }

    /**
     * 算出"等比缩到最长边不超过 [maxSize]"后的尺寸（纯函数，供单元测试直接调用）。
     *
     * 拖动滑杆时用低分辨率图做实时预览（每帧几十毫秒才跟得上手），
     * 松手后再按原尺寸重渲一次 —— 这个函数就是"缩到多大"的唯一出处。
     *
     * @param maxSize ≤0 或尺寸非法时原样返回（表示不缩放）
     * @return `[宽, 高]`，且保证两边都 ≥1（`createScaledBitmap` 传 0 会抛异常）
     */
    fun scaledSize(srcW: Int, srcH: Int, maxSize: Int): IntArray {
        if (srcW <= 0 || srcH <= 0) return intArrayOf(0, 0)
        if (maxSize <= 0) return intArrayOf(srcW, srcH)
        val longest = maxOf(srcW, srcH)
        if (longest <= maxSize) return intArrayOf(srcW, srcH)
        val scale = maxSize.toFloat() / longest
        return intArrayOf(
            (srcW * scale).roundToInt().coerceAtLeast(1),
            (srcH * scale).roundToInt().coerceAtLeast(1)
        )
    }

    /**
     * 图像右转 90° 后，裁剪框跟着转。
     *
     * 新坐标系里旧点 `(u,v)` 会落到 `(1-v, u)`，所以旧框的四个角各转一次再取外包。
     * `left/right` 与 `top/bottom` 在 90° 旋转下会互换身份，这是最容易写反的一处。
     */
    fun rotateBoxCw(box: CropBox): CropBox =
        CropBox(1f - box.bottom, box.left, 1f - box.top, box.right)

    /** 图像左转 90° 后，裁剪框跟着转（旧点 `(u,v)` → `(v, 1-u)`）。 */
    fun rotateBoxCcw(box: CropBox): CropBox =
        CropBox(box.top, 1f - box.right, box.bottom, 1f - box.left)

    /** 图像水平翻转后，裁剪框跟着镜像（左右互换）。 */
    fun flipBoxHorizontal(box: CropBox): CropBox =
        CropBox(1f - box.right, box.top, 1f - box.left, box.bottom)
}
