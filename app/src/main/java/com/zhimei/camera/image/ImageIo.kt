package com.zhimei.camera.image

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 图片的**读取与落盘**（M6-01），全项目唯一实现。
 *
 * ## 为什么单独抽出来
 * "把位图存进相册"这件事，**拍照**（`capture/CaptureHandler`）和
 * **编辑后另存**（`editor/EditorActivity`）都要做。若各写一份，MediaStore 那套
 * `ContentValues` / `IS_PENDING` / 相对路径的细节迟早分叉 ——
 * 例如一处忘了清 `IS_PENDING`，保存出来的图在相册里就永远是"未完成"状态、别的 App 读不到。
 * 所以收口到这里，两处共用。
 *
 * ## 内存：读大图必须降采样
 * 一张 4000×3000 的照片按 ARGB_8888 解开是 **约 48MB**，而编辑页只需要屏幕上那么大。
 * [decodeSampled] 先只读图片头拿尺寸（`inJustDecodeBounds`，不占内存），
 * 再按 2 的幂倍数降采样解码 —— 直接 `decodeStream` 全尺寸在低内存机型上很容易 OOM。
 *
 * ## 日志级别
 * - `i`：保存成功（里程碑，含耗时）
 * - `d`：开始保存、解码完成（含尺寸与降采样倍数）
 * - `w`：尺寸读取失败、解码时内存不足（已降级返回 null，不崩）
 * - `e`：解码失败、保存失败（含耗时）
 */
object ImageIo {

    private const val TAG = "ImageIo"

    /** 相册子目录名（与拍照保存保持一致） */
    const val ALBUM_SUBDIR = "ZhimeiCamera"

    /** JPEG 压缩质量 */
    const val DEFAULT_JPEG_QUALITY = 95

    /** 拍照原片的前缀 */
    const val PREFIX_CAPTURE = "ZM"

    /** 编辑另存的前缀（一眼能看出是修过的图） */
    const val PREFIX_EDIT = "ZM_edit"

    /**
     * 生成文件名（纯函数，供单元测试直接调用）。
     *
     * @param prefix 前缀，如 [PREFIX_CAPTURE] / [PREFIX_EDIT]
     * @param stamp  时间戳，如 `20260921_110530`
     */
    fun buildFileName(prefix: String, stamp: String): String = "${prefix}_$stamp.jpg"

    /** 当前时间戳字符串（`yyyyMMdd_HHmmss`，本地时区）。 */
    fun timestamp(now: Date = Date()): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(now)

    /**
     * 计算 `BitmapFactory.inSampleSize`（纯函数，供单元测试直接调用）。
     *
     * 返回 **2 的幂**（BitmapFactory 对 2 的幂最高效），且保证
     * `原宽/sample ≤ maxSize` 与 `原高/sample ≤ maxSize` 同时成立。
     *
     * @param maxSize 期望的最大边长（像素）。≤0 或尺寸非法时返回 1（不降采样）
     */
    fun computeInSampleSize(srcWidth: Int, srcHeight: Int, maxSize: Int): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || maxSize <= 0) return 1
        var sample = 1
        var w = srcWidth
        var h = srcHeight
        while (w > maxSize || h > maxSize) {
            w /= 2
            h /= 2
            sample *= 2
        }
        return sample
    }

    /**
     * 按目标最大边长**降采样**解码图片（编辑页用）。
     *
     * @return 解码后的位图；失败返回 null（不抛异常，调用方按"打不开"处理）
     */
    fun decodeSampled(context: Context, uri: Uri, maxSize: Int): Bitmap? {
        return try {
            // ① 只读图片头拿原始尺寸（inJustDecodeBounds 不会分配像素内存）
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                Log.w(TAG, "读取图片尺寸失败（可能不是图片或已损坏）: $uri")
                return null
            }

            // ② 按尺寸降采样解码
            val sample = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxSize)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bitmap = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            }
            Log.d(
                TAG,
                "解码图片: $uri, 原始 ${bounds.outWidth}x${bounds.outHeight}, " +
                        "降采样=$sample → ${bitmap?.width}x${bitmap?.height}"
            )
            bitmap
        } catch (e: OutOfMemoryError) {
            // ★ OutOfMemoryError 属于 Error 而不是 Exception —— 只 catch Exception 会把它漏出去，
            // 结果是"内存不够"直接崩掉整个应用。必须单独接住，让调用方有机会降级重试。
            Log.w(TAG, "解码图片内存不足（maxSize=$maxSize）: $uri")
            null
        } catch (e: Exception) {
            Log.e(TAG, "解码图片失败: $uri", e)
            null
        }
    }

    /**
     * 读取图片的 EXIF 方向标记（M7-03，相册导入用）。
     *
     * ## 为什么相册导入必须读它
     * 本 App 拍摄的照片在保存前**已把旋转烘焙进像素**，不存在 EXIF 方向问题；
     * 但用户从系统相册选来的照片（微信保存的、其他相机拍的）很可能只是
     * "**像素躺着 + EXIF 标了 6（需顺时针 90°）**"。
     * 不读这个标记，竖拍照片在编辑页里就是横躺的 —— 而且用户会以为是这个 App 把图转坏了。
     *
     * ## 为什么用 `android.media.ExifInterface`
     * 它从 API 24 起支持直接吃 `InputStream`，而本项目的图源都是 `content://` 类型的 Uri，
     * 拿不到文件路径。用它就不必为了读个方向标记去引入新依赖。
     *
     * @return EXIF 方向值 1~8；读不到/不支持时返回 1（正常，等价于"不动手"）
     */
    fun readExifOrientation(context: Context, uri: Uri): Int {
        return try {
            val value = context.contentResolver.openInputStream(uri)?.use { input ->
                ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
            // 只回报原始取值；"值 → 方向账本"的翻译属于编辑页的事（见 editor/ExifOrientation）
            Log.d(TAG, "EXIF 方向标记: 值=$value, uri=$uri")
            value
        } catch (e: Throwable) {
            // ★ 读方向失败绝不能让导入失败：按"正常"处理，最多是图躺一下，用户手动转一下即可
            Log.w(TAG, "读取 EXIF 方向失败（按正常方向处理）: $uri, ${e.message}")
            ExifInterface.ORIENTATION_NORMAL
        }
    }

    /**
     * 只读图片头取**原始像素尺寸**（`inJustDecodeBounds`，不分配像素内存）。
     *
     * 编辑页用它把"裁剪后大约多少像素"如实告诉用户 —— 屏幕上展示的是降采样图，
     * 拿它的尺寸去算会只有成片的一半。
     *
     * @return `[宽, 高]`；读不到返回 null
     */
    fun readImageSize(context: Context, uri: Uri): IntArray? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                Log.w(TAG, "读取图片尺寸失败（可能不是图片或已损坏）: $uri")
                null
            } else {
                Log.d(TAG, "原图尺寸: ${bounds.outWidth}x${bounds.outHeight}, uri=$uri")
                intArrayOf(bounds.outWidth, bounds.outHeight)
            }
        } catch (e: Exception) {
            Log.e(TAG, "读取图片尺寸异常: $uri", e)
            null
        }
    }

    /**
     * 把位图保存为相册里的**新图片**（M6-01：非破坏性保存）。
     *
     * 每次保存都 `insert` 一条新记录、写新文件 —— **绝不覆盖任何已有图片**，
     * 这样"编辑后保存"天然不会动到原片。
     *
     * @param filePrefix 文件名前缀（见 [PREFIX_CAPTURE] / [PREFIX_EDIT]）
     * @return 新图片的 Uri；失败返回 null
     */
    fun saveToGallery(
        context: Context,
        bitmap: Bitmap,
        filePrefix: String = PREFIX_CAPTURE,
        quality: Int = DEFAULT_JPEG_QUALITY
    ): Uri? {
        val startedAt = SystemClock.elapsedRealtime()
        val fileName = buildFileName(filePrefix, timestamp())
        Log.d(
            TAG,
            "保存图片: $fileName (${bitmap.width}x${bitmap.height}, " +
                    "${bitmap.byteCount / 1024}KB, recycled=${bitmap.isRecycled})"
        )
        return try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                // ★ 不再判断 `Build.VERSION.SDK_INT >= Q`（2026-09-23 体检 🟡-14，lint ObsoleteSdkInt）：
                //   本项目 minSdk = 29（正是 Q），该判断恒为 true，留着只会让人误以为还要兼容更老版本。
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    "${Environment.DIRECTORY_PICTURES}/$ALBUM_SUBDIR"
                )
                // IS_PENDING=1：写入期间对其他 App 不可见，写完再清 0，
                // 避免相册里出现"读了一半的坏图"
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }

            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri == null) {
                Log.e(TAG, "MediaStore insert 返回空，无法创建图片文件")
                return null
            }

            // ★ insert 之后若写入失败，必须删掉这条记录（2026-09-23 体检 🟡-16）：
            //   insert 已经真实创建了 MediaStore 行 + 一个 0 字节文件。不清理就会留下
            //   "0 字节 + IS_PENDING=1" 的**孤儿记录**（其他 App 看不到它，但会一直占着数据库与文件表项）。
            val outputStream: OutputStream? = try {
                resolver.openOutputStream(uri)
            } catch (e: Throwable) {
                Log.e(TAG, "打开输出流异常，将删除已创建的记录: $uri", e)
                null
            }
            if (outputStream == null) {
                Log.e(TAG, "打开输出流失败，图片未写入，已删除空记录: $uri")
                runCatching { resolver.delete(uri, null, null) }
                return null
            }
            try {
                outputStream.use { bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it) }
            } catch (e: Throwable) {
                // 压缩/写盘失败（含 OOM）：同样清掉孤儿记录，再向上返回 null
                Log.e(TAG, "图片写入失败，已删除空记录: $uri", e)
                runCatching { resolver.delete(uri, null, null) }
                return null
            }

            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            val rows = resolver.update(uri, values, null, null)
            Log.d(TAG, "清除 IS_PENDING: 影响行数=$rows")
            Log.i(TAG, "图片已保存到相册: $uri (耗时=${SystemClock.elapsedRealtime() - startedAt}ms)")
            uri
        } catch (e: Exception) {
            Log.e(TAG, "保存图片失败（已耗时=${SystemClock.elapsedRealtime() - startedAt}ms）", e)
            null
        }
    }

    /**
     * 查询本应用相册目录下**最新的一张**图片（编辑页入口用）。
     *
     * @return 最新图片的 Uri；没有则 null
     */
    fun queryLatestPhoto(context: Context): Uri? {
        return try {
            val projection = arrayOf(MediaStore.Images.Media._ID)
            val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"
            val cursor = context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?",
                arrayOf("%$ALBUM_SUBDIR%"),
                sortOrder
            )
            cursor?.use {
                if (it.moveToFirst()) {
                    val id = it.getLong(it.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
                    val uri = android.content.ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id
                    )
                    Log.d(TAG, "相册最新图片: $uri")
                    uri
                } else {
                    Log.i(TAG, "相册查询无结果：$ALBUM_SUBDIR 下暂无图片")
                    null
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "查询相册最新图片失败", e)
            null
        }
    }
}
