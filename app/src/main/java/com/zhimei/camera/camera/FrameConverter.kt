package com.zhimei.camera.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.util.Log
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream
import kotlin.math.min

/**
 * 相机帧 → Bitmap 的**统一转换器**（全项目唯一实现）。
 *
 * ## 为什么要抽出来
 * 原先 `MainActivity` 与 `SceneClassifier` 各写了一份 `imageProxyToBitmap`，
 * 两份代码已经**分叉**（一处回收位图、一处不回收），导致同一类内存泄漏反复出现（T9）。
 * 现在收敛到这里，改一处即全局生效。
 *
 * ## 修了什么（2026-09-19 体检雷 1）
 * 旧实现在处理 YUV_420_888 时有**两个错误**：
 * 1. 忽略 `rowStride` / `pixelStride`：相机输出的每一行常带填充字节，直接拼接会让画面错位；
 * 2. 色度顺序错误：NV21 要求 V/U **交织**排列（VU VU VU…），旧代码写成"整块 V 接整块 U"，
 *    结果是偏色甚至绿紫条纹，且不同机型表现不一致。
 *
 * 这段代码产出的 Bitmap 是**下游所有视觉算法的输入源**，所以必须准确。
 *
 * ## 三条转换路径（按优先级）
 * | 路径 | 触发条件 | 说明 |
 * |---|---|---|
 * | RGBA 直拷 | 单 plane 且 `pixelStride == 4` | **推荐路径**，最快：一次内存拷贝，无需编码解码 |
 * | JPEG 解码 | 单 plane 且 `pixelStride != 4` | 兼容 JPEG 输出格式 |
 * | YUV 转换 | 多 plane（YUV_420_888） | 兜底路径，已按 stride 正确实现，VU 交织 |
 *
 * 调用方应在 `ImageAnalysis` 上设置
 * `setOutputImageFormat(OUTPUT_IMAGE_FORMAT_RGBA_8888)` 以走最快的 RGBA 路径。
 *
 * ## 内存约定（重要）
 * 返回的 Bitmap **由调用方负责回收**；本类产生的所有中间位图都会在内部自行回收。
 */
object FrameConverter {

    private const val TAG = "FrameConverter"

    /** RGBA_8888 的每像素字节数 */
    private const val RGBA_PIXEL_SIZE = 4

    /**
     * 把 [ImageProxy] 转换为已按 [ImageProxy.getImageInfo] 旋转矫正的 [Bitmap]。
     *
     * @return 转换成功返回位图（**调用方负责回收**）；失败返回 null 并记录错误日志。
     */
    fun imageProxyToBitmap(imageProxy: ImageProxy): Bitmap? {
        return try {
            val planes = imageProxy.planes
            if (planes.isEmpty()) {
                Log.e(TAG, "ImageProxy 没有 planes，无法转换")
                return null
            }

            val rotation = imageProxy.imageInfo.rotationDegrees
            Log.v(
                TAG,
                "开始转换: ${imageProxy.width}x${imageProxy.height}, " +
                        "format=${imageProxy.format}, planes=${planes.size}, " +
                        "pixelStride=${planes[0].pixelStride}, rowStride=${planes[0].rowStride}, " +
                        "rotation=$rotation"
            )

            val converted: Bitmap? = when {
                planes.size == 1 && planes[0].pixelStride == RGBA_PIXEL_SIZE -> rgbaToBitmap(imageProxy)
                planes.size == 1 -> jpegToBitmap(imageProxy)
                planes.size >= 3 -> yuvToBitmap(imageProxy)
                else -> {
                    Log.e(TAG, "不支持的 planes 数量: ${planes.size}")
                    null
                }
            }

            if (converted == null) {
                Log.e(TAG, "转换失败: ${imageProxy.width}x${imageProxy.height}, planes=${planes.size}")
                return null
            }

            rotateBitmap(converted, rotation)
        } catch (e: Exception) {
            Log.e(TAG, "ImageProxy 转换抛出异常", e)
            null
        }
    }

    /**
     * RGBA_8888 直拷路径（最快）。
     *
     * 相机给出的 RGBA 缓冲区每行可能带填充字节，需要按 `rowStride` 取出有效区域后再裁掉右侧填充。
     */
    private fun rgbaToBitmap(imageProxy: ImageProxy): Bitmap? {
        val plane = imageProxy.planes[0]
        val buffer = plane.buffer
        val width = imageProxy.width
        val height = imageProxy.height
        val rowStride = plane.rowStride
        val rowPadding = rowStride - plane.pixelStride * width

        // 按 stride 计算实际位图宽度，多出来的部分稍后裁掉
        val paddedWidth = width + rowPadding / plane.pixelStride

        val padded = try {
            Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "RGBA 位图创建失败: ${paddedWidth}x$height", e)
            return null
        }

        buffer.rewind()
        padded.copyPixelsFromBuffer(buffer)

        if (paddedWidth == width) {
            Log.v(TAG, "RGBA 直拷完成: ${width}x$height（无行填充）")
            return padded
        }

        // 裁掉右侧行填充
        val cropped = Bitmap.createBitmap(padded, 0, 0, width, height)
        if (cropped !== padded) {
            padded.recycle()
        }
        Log.v(TAG, "RGBA 直拷完成: ${paddedWidth}x$height → ${width}x$height（已裁掉行填充）")
        return cropped
    }

    /** JPEG 单 plane 路径：直接交给系统解码。 */
    private fun jpegToBitmap(imageProxy: ImageProxy): Bitmap? {
        val buffer = imageProxy.planes[0].buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)

        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        if (bitmap == null) {
            Log.e(TAG, "JPEG 解码失败: ${bytes.size} 字节")
            return null
        }
        Log.v(TAG, "JPEG 解码完成: ${bitmap.width}x${bitmap.height}（${bytes.size / 1024}KB）")
        return bitmap
    }

    /**
     * YUV_420_888 兜底路径：按 stride 正确重排为 NV21，再交给系统转码。
     *
     * 关键点：
     * - Y 平面逐行拷贝，跳过每行末尾的填充字节；
     * - 色度按 **V 在前 U 在后交替** 写入（NV21 规范），而不是整块拼接；
     * - 色度平面按各自的 `pixelStride` 取值，兼容 semi-planar 与 planar 两种排布。
     */
    private fun yuvToBitmap(imageProxy: ImageProxy): Bitmap? {
        val width = imageProxy.width
        val height = imageProxy.height
        if (width <= 0 || height <= 0) {
            Log.e(TAG, "YUV 尺寸非法: ${width}x$height")
            return null
        }

        val yPlane = imageProxy.planes[0]
        val uPlane = imageProxy.planes[1]
        val vPlane = imageProxy.planes[2]

        val ySize = width * height
        val nv21 = ByteArray(ySize + ySize / 2)

        // ---- Y 平面：逐行拷贝，跳过行填充 ----
        val yBuffer = yPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride

        if (yRowStride == width && yPixelStride == 1) {
            // 紧凑排布，整块取出
            yBuffer.rewind()
            yBuffer.get(nv21, 0, min(ySize, yBuffer.remaining()))
        } else {
            val yBufferLimit = yBuffer.limit()
            val row = ByteArray(yRowStride.coerceAtLeast(width))
            for (r in 0 until height) {
                val rowStart = r * yRowStride
                if (rowStart >= yBufferLimit) break
                val copyLen = min(width, min(yRowStride, yBufferLimit - rowStart))
                yBuffer.position(rowStart)
                yBuffer.get(row, 0, copyLen)
                System.arraycopy(row, 0, nv21, r * width, copyLen)
            }
        }

        // ---- 色度平面：NV21 要求 V、U 交织 ----
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vPixelStride = vPlane.pixelStride
        val uLimit = uBuffer.limit()
        val vLimit = vBuffer.limit()

        val uvHeight = height / 2
        val uvWidth = width / 2
        var uvPos = ySize
        var written = 0

        for (r in 0 until uvHeight) {
            val uRowStart = r * uRowStride
            val vRowStart = r * vRowStride
            for (c in 0 until uvWidth) {
                val uIndex = uRowStart + c * uPixelStride
                val vIndex = vRowStart + c * vPixelStride
                if (uIndex < uLimit && vIndex < vLimit && uvPos + 1 < nv21.size) {
                    nv21[uvPos++] = vBuffer.get(vIndex) // V 在前
                    nv21[uvPos++] = uBuffer.get(uIndex) // U 在后
                    written++
                }
            }
        }

        if (written == 0) {
            Log.e(TAG, "色度平面处理异常: uvHeight=$uvHeight, uvWidth=$uvWidth, " +
                    "uRowStride=$uRowStride, vRowStride=$vRowStride")
            return null
        }

        // NV21 → JPEG → Bitmap（系统 API，作为兜底路径可接受）
        val yuvImage = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val out = ByteArrayOutputStream()
        val compressed = yuvImage.compressToJpeg(Rect(0, 0, width, height), 100, out)
        if (!compressed) {
            Log.e(TAG, "YUV 压缩为 JPEG 失败")
            return null
        }

        val jpegBytes = out.toByteArray()
        val bitmap = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
        if (bitmap == null) {
            Log.e(TAG, "YUV 转出的 JPEG 解码失败: ${jpegBytes.size} 字节")
            return null
        }

        Log.d(
            TAG,
            "YUV 兜底路径完成: ${bitmap.width}x${bitmap.height}, " +
                    "色度写出 ${written}px, yRowStride=$yRowStride, uPixelStride=$uPixelStride"
        )
        return bitmap
    }

    /**
     * 把 [Bitmap] 转换为 ARGB 像素数组（M4-01，供场景规则引擎使用）。
     *
     * @param bitmap 输入位图（不回收，由调用方管理）
     * @return ARGB 像素（每个 int 高 8 位 alpha、低 24 位 RGB），按行优先排列
     */
    fun bitmapToArgb(bitmap: Bitmap): IntArray {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        return pixels
    }

    /**
     * 把 [Bitmap] 转换为灰度像素数组（M3 集成接线，供光线诊断使用）。
     *
     * 灰度用 ITU-R BT.601 亮度加权（`0.299R + 0.587G + 0.114B`），
     * 与 [com.zhimei.camera.ai.ModelRunner] 内部的 `luma` 口径一致。
     *
     * @param bitmap 输入位图（不回收，由调用方管理）
     * @return 灰度数组（0~255，长度 = 宽×高），按行优先排列
     */
    fun bitmapToGray(bitmap: Bitmap): IntArray {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val gray = IntArray(width * height)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            gray[i] = (299 * r + 587 * g + 114 * b) / 1000
        }
        return gray
    }

    /**
     * 一趟取数同时产出**灰度 + ARGB**（2026-10-06 提速）。
     *
     * ## 为什么合并
     * 原先 `bitmapToGray` 与 `bitmapToArgb` 各调一次 `getPixels`，也就是**每帧把整幅图
     * 从 native 位图搬两遍**（720×1280 各 3.7MB）。真机实测一轮分析 ~385ms，
     * 其中这份重复搬运是可以直接省掉的。合并后只搬一遍，灰度在同一次循环里顺带算出。
     *
     * ## `wantArgb` 为什么要可关
     * ARGB 只有一个消费者 —— 场景规则引擎，而它**只在模型没结果/UNKNOWN 时才被采用**
     * （模型正常时结果直接被丢掉）。默认把整幅 ARGB 算出来纯属浪费，故由调用方按需索取。
     *
     * ## 取数缓冲复用
     * 内部先取进 `scratch` 再逐像素转。`scratch` 由调用方持有并跨帧复用 —— 每帧新建一个
     * 3.7MB 的 IntArray 会把 GC 压力堆起来，而 **GC 停顿恰恰也是"一卡一卡"的一部分**
     * （不只是平均帧率的问题）。传入的缓冲不够大时会新建一个，并通过返回值交回给调用方保存。
     *
     * ★ 线程约定：`scratch` 只在**帧分析线程**上使用，不得跨线程共享。
     *
     * @param bitmap 输入位图（不回收、不由本方法持有）
     * @param wantArgb 是否需要 ARGB 结果（false 时 [GrayArgb.argb] 为 null，省一趟填充）
     * @param scratch 复用的取数缓冲；null 或长度不足时内部重建
     * @return 灰度数组 + （可选）ARGB 数组 + 实际使用的取数缓冲
     */
    fun grayAndArgb(bitmap: Bitmap, wantArgb: Boolean, scratch: IntArray?): GrayArgb {
        val width = bitmap.width
        val height = bitmap.height
        val needed = width * height

        // 缓冲不够就换一个更大的（只在分辨率变化时发生一次，不是每帧）
        val pixels = if (scratch != null && scratch.size >= needed) scratch else IntArray(needed)

        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)

        val gray = IntArray(needed)
        val argb = if (wantArgb) IntArray(needed) else null
        for (i in 0 until needed) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            // ITU-R BT.601 亮度加权，与 bitmapToGray / ModelRunner.luma 口径一致
            gray[i] = (299 * r + 587 * g + 114 * b) / 1000
            argb?.set(i, p)
        }
        return GrayArgb(gray, argb, pixels)
    }

    /**
     * [grayAndArgb] 的返回结果。
     *
     * @param gray 灰度图（0~255，行优先，长度 = 宽×高）
     * @param argb ARGB 像素（每像素高 8 位 alpha、低 24 位 RGB）；
     *   `wantArgb = false` 时为 null
     * @param scratch 本次实际使用的取数缓冲 —— 调用方应保存下来，下一帧传回去复用
     */
    class GrayArgb(val gray: IntArray, val argb: IntArray?, val scratch: IntArray)

    /**
     * 按旋转角度矫正位图。
     *
     * **内存约定**：若确实产生了新的位图对象，会**回收传入的源位图**；
     * 若 `createBitmap` 复用了原对象（例如旋转角为 0 或 360 的倍数），则不回收，避免误释放正在使用的位图。
     *
     * @param bitmap 源位图（可能被回收）
     * @return 矫正后的位图；`rotationDegrees == 0` 时原样返回
     */
    fun rotateBitmap(bitmap: Bitmap?, rotationDegrees: Int): Bitmap? {
        if (bitmap == null || rotationDegrees == 0) return bitmap

        val width = bitmap.width
        val height = bitmap.height
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, width, height, matrix, true)

        if (rotated !== bitmap) {
            // 已确认产生新对象，可以安全回收源位图（修复 T9：旧实现此处不回收）
            bitmap.recycle()
            Log.v(TAG, "旋转矫正 ${rotationDegrees}°: ${width}x$height → " +
                    "${rotated.width}x${rotated.height}，源位图已回收")
        } else {
            Log.v(TAG, "旋转矫正 ${rotationDegrees}°: 复用原对象，不做回收")
        }
        return rotated
    }
}
