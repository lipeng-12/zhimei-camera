package com.zhimei.camera.editor

import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import android.util.Log

/**
 * 位图的几何操作（M6-02）：旋转 / 翻转 / 裁剪。
 *
 * ## 与 [EditorGeometry] 的分工
 * - [EditorGeometry]：**纯数学**（框在哪、拖到哪、比例怎么锁），可单测；
 * - 本文件：把数学结果**落到像素上**（`Matrix` / `Bitmap.createBitmap`），依赖 Android，不进单测。
 * 这条分界线是刻意的 —— 几何规则是最容易算错的部分，必须可测；
 * 而"调用哪个 API 转位图"是薄薄一层，出错概率低得多。
 *
 * ## ★ 回收位图前必须判"是不是新对象"
 * `Bitmap.createBitmap` 在某些入参下会**直接把原对象返回**（例如整图裁剪、恒等变换）。
 * 若不判断就 `recycle()` 原图，会拿到一张已经回收的位图去用 —— 表现为随机崩溃或黑图。
 * 所以这里统一提供 [recycleIfNot]，所有回收都走它。
 *
 * ## 日志级别
 * - `d`：每次几何操作的输入输出尺寸与耗时（单次几十毫秒，值得记录）
 * - `v`：仅在复用原对象（未新分配）时提示
 */
object ImageOps {

    private const val TAG = "ImageOps"

    /**
     * 按 [orientation] 变换位图（先镜像、后旋转）。
     *
     * @return 变换后的位图；若方向为空（`IDENTITY`）则**原样返回入参**，
     *         调用方必须用 [recycleIfNot] 而不是无条件回收
     */
    fun applyOrientation(src: Bitmap, orientation: Orientation): Bitmap {
        if (orientation.isIdentity) return src
        val matrix = Matrix()
        if (orientation.mirrored) matrix.postScale(-1f, 1f)
        if (orientation.quarterTurns != 0) matrix.postRotate(orientation.quarterTurns * 90f)
        // ★ filter=false 而不是 true：本项目只做 90° 整数倍旋转与镜像，像素坐标是**精确对齐**的，
        // 不需要插值。开着双线性过滤反而会因为矩阵里的浮点误差引入极轻微的混合 ——
        // 单次看不出来，但用户连点几次旋转就会累积成"图有点糊"。
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, false)
    }

    /** 在当前画面上右转 90°。 */
    fun rotateCw(src: Bitmap): Bitmap = timedTransform(src, "右转90°") {
        applyOrientation(it, Orientation.IDENTITY.rotatedCw())
    }

    /** 在当前画面上左转 90°。 */
    fun rotateCcw(src: Bitmap): Bitmap = timedTransform(src, "左转90°") {
        applyOrientation(it, Orientation.IDENTITY.rotatedCcw())
    }

    /** 在当前画面上水平翻转。 */
    fun flipHorizontal(src: Bitmap): Bitmap = timedTransform(src, "水平翻转") {
        applyOrientation(it, Orientation.IDENTITY.flippedHorizontal())
    }

    /**
     * 裁剪。
     *
     * @param box `[x, y, width, height]`，来自 [EditorGeometry.toPixelBox]（已保证在界内且宽高 ≥1）
     * @return 裁剪结果；**整图裁剪时会返回入参本身**，别无条件回收
     */
    fun crop(src: Bitmap, box: IntArray): Bitmap = timedTransform(src, "裁剪${box.contentToString()}") {
        Bitmap.createBitmap(it, box[0], box[1], box[2], box[3])
    }

    /**
     * 等比缩放到"最长边不超过 [maxSize]"。
     *
     * @return 缩放后的位图；**本来就不超限时原样返回入参**（调用方别无条件回收）
     */
    fun scaleTo(src: Bitmap, maxSize: Int): Bitmap {
        val size = EditorGeometry.scaledSize(src.width, src.height, maxSize)
        if (size[0] == src.width && size[1] == src.height) return src
        return timedTransform(src, "缩放→最长边$maxSize") {
            Bitmap.createScaledBitmap(it, size[0], size[1], true)
        }
    }

    /**
     * 对掩码区域做 inpainting 消除（M6-07）。
     *
     * 纯算法在 [Inpaint]（IntArray 版，可单测），这里只做「Bitmap ↔ IntArray」的搬运。
     * ★ 永远返回**新**位图（不会复用 [src]），调用方可安全回收不再使用的 [src]。
     *
     * @param mask 与 [src] 同尺寸的掩码（true = 待消除）
     */
    fun inpaint(src: Bitmap, mask: BooleanArray): Bitmap {
        val w = src.width
        val h = src.height
        require(mask.size == w * h) { "掩码尺寸 ${mask.size} 与位图 ${w}x${h} 不符" }
        val startedAt = SystemClock.elapsedRealtime()
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val filled = Inpaint.inpaint(pixels, mask, w, h)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(filled, 0, w, 0, 0, w, h)
        Log.d(TAG, "消除填充: ${w}x${h}, 耗时=${SystemClock.elapsedRealtime() - startedAt}ms")
        return out
    }

    /**
     * 回收 [bitmap]，但满足下列任一条时**跳过**：
     * - 为 null 或已回收；
     * - 与 [keep] 是同一个对象（还被人用着）。
     *
     * 所有 `recycle()` 调用都必须走这里 —— 这是本项目反复踩过的坑。
     */
    fun recycleIfNot(bitmap: Bitmap?, keep: Bitmap?) {
        if (bitmap == null || bitmap === keep || bitmap.isRecycled) return
        bitmap.recycle()
    }

    /** 统一记录"输入尺寸 → 输出尺寸 + 耗时"，并把"复用原对象"这件事显式说出来。 */
    private fun timedTransform(src: Bitmap, label: String, block: (Bitmap) -> Bitmap): Bitmap {
        val startedAt = SystemClock.elapsedRealtime()
        val out = block(src)
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        if (out === src) {
            Log.v(TAG, "$label 复用原对象（未新分配）: ${src.width}x${src.height}, 耗时=${elapsed}ms")
        } else {
            Log.d(
                TAG,
                "$label: ${src.width}x${src.height} → ${out.width}x${out.height}, " +
                        "耗时=${elapsed}ms, 新分配=${out.byteCount / 1024}KB"
            )
        }
        return out
    }
}
