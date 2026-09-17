package com.zhimei.camera.beauty

import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.util.concurrent.ExecutorService

/**
 * 人脸检测辅助类 - 使用ML Kit进行实时人脸检测
 */
class FaceDetectorHelper {

    companion object {
        private const val TAG = "FaceDetectorHelper"
    }

    data class FaceInfo(
        val bounds: Rect,
        val leftEyeOpenProbability: Float?,
        val rightEyeOpenProbability: Float?,
        val smilingProbability: Float?,
        val headEulerAngleX: Float?,
        val headEulerAngleY: Float?,
        val headEulerAngleZ: Float?
    )

    interface DetectionCallback {
        fun onFacesDetected(faces: List<FaceInfo>)
        fun onDetectionError(e: Exception)
    }

    private var detector: FaceDetector? = null
    private var isInitialized = false

    /**
     * 初始化人脸检测器
     */
    fun initialize() {
        try {
            val options = FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
                .setMinFaceSize(0.15f)
                .build()

            detector = FaceDetection.getClient(options)
            isInitialized = true
            Log.d(TAG, "人脸检测器初始化成功")
        } catch (e: Exception) {
            Log.e(TAG, "人脸检测器初始化失败", e)
            isInitialized = false
        }
    }

    /**
     * 检测Bitmap中的人脸
     */
    fun detectFaces(bitmap: Bitmap, rotationDegrees: Int = 0, callback: DetectionCallback) {
        if (!isInitialized || detector == null) {
            callback.onDetectionError(Exception("检测器未初始化"))
            return
        }

        try {
            // 确保Bitmap是ARGB_8888格式，避免ML Kit崩溃
            val safeBitmap = if (bitmap.config != Bitmap.Config.ARGB_8888) {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                bitmap
            }

            val image = InputImage.fromBitmap(safeBitmap, rotationDegrees)

            detector!!.process(image)
                .addOnSuccessListener { faces ->
                    val faceInfos = faces.map { face ->
                        FaceInfo(
                            bounds = face.boundingBox,
                            leftEyeOpenProbability = face.leftEyeOpenProbability,
                            rightEyeOpenProbability = face.rightEyeOpenProbability,
                            smilingProbability = face.smilingProbability,
                            headEulerAngleX = face.headEulerAngleX,
                            headEulerAngleY = face.headEulerAngleY,
                            headEulerAngleZ = face.headEulerAngleZ
                        )
                    }
                    callback.onFacesDetected(faceInfos)
                }
                .addOnFailureListener { e ->
                    Log.e(TAG, "人脸检测失败", e)
                    callback.onDetectionError(e)
                }
        } catch (e: Exception) {
            Log.e(TAG, "人脸检测异常", e)
            callback.onDetectionError(e)
        }
    }

    /**
     * 释放资源
     */
    fun close() {
        detector?.close()
        detector = null
        isInitialized = false
        Log.d(TAG, "人脸检测器资源已释放")
    }
}
