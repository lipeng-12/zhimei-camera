package com.zhimei.camera.save

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 照片保存器 - 将拍摄的照片保存到系统相册
 */
class PhotoSaver(private val context: Context) {

    companion object {
        private const val TAG = "PhotoSaver"
        private const val ALBUM_NAME = "智美相机"
        private const val JPEG_QUALITY = 95
    }

    interface SaveCallback {
        fun onSaved(uri: Uri)
        fun onError(e: Exception)
    }

    private val timeStampFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())

    /**
     * 保存Bitmap到相册
     */
    fun saveBitmap(bitmap: Bitmap, callback: SaveCallback) {
        try {
            val fileName = "ZM_${timeStampFormat.format(Date())}.jpg"

            val contentValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$ALBUM_NAME")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }

            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)

            if (uri != null) {
                val outputStream: OutputStream? = resolver.openOutputStream(uri)
                outputStream?.use { stream ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    contentValues.clear()
                    contentValues.put(MediaStore.Images.Media.IS_PENDING, 0)
                    resolver.update(uri, contentValues, null, null)
                }

                Log.d(TAG, "照片已保存: $uri")
                callback.onSaved(uri)
            } else {
                callback.onError(Exception("无法创建媒体文件"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "保存照片失败", e)
            callback.onError(e)
        }
    }

    /**
     * 从文件路径保存到相册（兼容旧方式）
     */
    fun saveFileToGallery(file: File, callback: SaveCallback) {
        try {
            val bitmap = BitmapFactory.decodeFile(file.absolutePath)
            if (bitmap != null) {
                saveBitmap(bitmap, callback)
                bitmap.recycle()
                file.delete() // 删除临时文件
            } else {
                callback.onError(Exception("无法解码图片文件"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "保存文件到相册失败", e)
            callback.onError(e)
        }
    }

    /**
     * 获取相册目录下已保存的照片数量
     */
    fun getSavedPhotoCount(): Int {
        return try {
            val projection = arrayOf(MediaStore.Images.Media._ID)
            val selection = "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
            val selectionArgs = arrayOf("%$ALBUM_NAME%")

            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                null
            )?.use { cursor ->
                cursor.count
            } ?: 0
        } catch (e: Exception) {
            Log.e(TAG, "查询照片数量失败", e)
            0
        }
    }
}
