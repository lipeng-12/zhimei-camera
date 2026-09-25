package com.zhimei.camera.ai.pose

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.zhimei.camera.ai.ModelRunner
import java.io.Closeable
import kotlin.math.exp

/**
 * 人体姿态检测器（第一阶段，BlazePose Detector）。
 *
 * 用 MediaPipe **pose_detection.tflite**（BlazePose detector，2.96MB）检测人体，
 * 输出**人体框 + 4 个关键点**（归一化坐标 0~1）。
 *
 * ## 与 BlazeFace 的关系
 * BlazePose detector 是 BlazeFace 的"人体版"：同样 SSD + 固定大小 anchor，
 * 但输出 **4 个关键点**（而非 6 个）。集成方式与 [com.zhimei.camera.ai.face.FaceDetector]
 * 完全一致，走统一 [ModelRunner]（mmap + GPU 兜底 + 线程安全）。
 *
 * ## 4 个关键点语义（MediaPipe 官方，用于身体 ROI 计算）
 * - 关键点 0：**髋中点**（hip midpoint）
 * - 关键点 1：**肩中点**（shoulder midpoint）
 * - 关键点 2/3：上半身辅助点
 * 前两个点连成"身体轴线"，可算**身体倾斜角**（姿态引导的核心）。
 * （本类只做检测，姿态语义由 [PoseAdvisor] 解读。）
 *
 * ## 后处理（对齐 MediaPipe TensorsToDetectionsCalculator）
 * - anchor 数 **2254**（strides `[8,16,32,32,32]`，每位置 2 个 interpolated scale）
 * - `fixed_anchor_size=true`：anchor 宽高恒 1.0，只保留中心坐标
 * - 解码缩放 `x/y/w/h_scale = 224`（输入边长）
 * - `sigmoid_score=true`、`reverse_output_order=true`（回归在前、分数在后）
 * - 框解码：`cx = raw/224 + anchor.x`、`w = raw/224`
 * - NMS：IoU > 0.3 抑制
 *
 * ## 线程约定
 * [detect] 由帧分析线程单线程调用；[close] 在主线程。与 FaceDetector / SubjectDetector 一致。
 *
 * ## 日志级别
 * - `i`：加载成功/失败、首次检测成功
 * - `d`：释放
 * - `w`：模型不可用、输出结构异常（降级不崩）
 * 不在 [detect] 每帧打日志。
 */
class PoseDetector(context: Context) : Closeable {

    /** 归一化二维点（0~1） */
    data class Point(val x: Float, val y: Float)

    /** 归一化轴对齐包围框（0~1） */
    data class PoseBox(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
        val centerX: Float get() = (left + right) / 2f
        val centerY: Float get() = (top + bottom) / 2f
    }

    /** 一次人体检测结果：分数 + 框 + 4 关键点 */
    data class Person(
        val score: Float,
        val box: PoseBox,
        val keypoints: List<Point>
    )

    companion object {
        private const val TAG = "PoseDetector"

        /** 模型文件名（位于 assets/models/ 下） */
        const val MODEL_FILE = "pose_detection.tflite"

        /** 输入边长（pose_detection 为 224×224 方形输入） */
        const val INPUT_SIZE = 224

        /** 解码缩放系数（x/y/w/h_scale = 224，来自官方 pbtxt） */
        const val DECODE_SCALE = 224f

        /** anchor 总数：strides [8,16,32,32,32]，每位置 2 个 → 28²·2 + 14²·2 + 7²·2·3 */
        const val NUM_ANCHORS = 2254

        /** 每个 anchor 的回归值个数：4 框 + 4 关键点×2 */
        const val COORDS_PER_ANCHOR = 12

        /** 关键点个数（BlazePose detector 输出 4 个虚拟关键点） */
        const val NUM_KEYPOINTS = 4

        /** 关键点在回归向量中的起始偏移（前 4 个是框坐标） */
        const val KEYPOINT_OFFSET = 4

        /** 分数阈值：sigmoid 后低于此值忽略 */
        const val MIN_SCORE = 0.5f

        /** NMS 的 IoU 阈值 */
        const val IOU_THRESHOLD = 0.3f

        /** anchor 生成用的 stride 列表（含重复的 32，共 5 层） */
        private val STRIDES = intArrayOf(8, 16, 32, 32, 32)

        /**
         * sigmoid（纯函数，供单元测试直接调用）。
         */
        fun sigmoid(x: Float): Float {
            val clamped = x.coerceIn(-20f, 20f)
            return 1f / (1f + exp(-clamped))
        }

        /**
         * 生成 2254 个 anchor 中心（纯函数，供单元测试直接调用）。
         *
         * strides `[8,16,32,32,32]`，每层 feature_map = 224/stride，
         * 每位置 2 个 anchor（interpolated_scale_aspect_ratio 引入）。
         * `fixed_anchor_size=true`：anchor 宽高恒 1.0，只需中心坐标。
         */
        fun generateAnchors(): List<Point> {
            val anchors = ArrayList<Point>(NUM_ANCHORS)
            for (stride in STRIDES) {
                val grid = INPUT_SIZE / stride
                for (y in 0 until grid) {
                    for (x in 0 until grid) {
                        val cx = (x + 0.5f) / grid
                        val cy = (y + 0.5f) / grid
                        repeat(2) { anchors.add(Point(cx, cy)) }
                    }
                }
            }
            return anchors
        }

        /**
         * 解码原始回归输出为带分数的候选（纯函数，供单元测试直接调用）。
         */
        fun decodeDetections(
            rawBoxes: FloatArray,
            rawScores: FloatArray,
            anchors: List<Point>,
            minScore: Float = MIN_SCORE
        ): List<Person> {
            val result = ArrayList<Person>()
            val count = minOf(anchors.size, rawScores.size)
            for (i in 0 until count) {
                val score = sigmoid(rawScores[i])
                if (score < minScore) continue

                val anchor = anchors[i]
                val base = i * COORDS_PER_ANCHOR
                if (base + COORDS_PER_ANCHOR > rawBoxes.size) break

                val cx = rawBoxes[base] / DECODE_SCALE + anchor.x
                val cy = rawBoxes[base + 1] / DECODE_SCALE + anchor.y
                val w = rawBoxes[base + 2] / DECODE_SCALE
                val h = rawBoxes[base + 3] / DECODE_SCALE

                val keypoints = ArrayList<Point>(NUM_KEYPOINTS)
                for (k in 0 until NUM_KEYPOINTS) {
                    val kx = rawBoxes[base + KEYPOINT_OFFSET + k * 2] / DECODE_SCALE + anchor.x
                    val ky = rawBoxes[base + KEYPOINT_OFFSET + k * 2 + 1] / DECODE_SCALE + anchor.y
                    keypoints.add(Point(kx, ky))
                }

                result.add(
                    Person(
                        score = score,
                        box = PoseBox(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f),
                        keypoints = keypoints
                    )
                )
            }
            return result
        }

        /** 两框 IoU（纯函数） */
        fun iou(a: PoseBox, b: PoseBox): Float {
            val interLeft = maxOf(a.left, b.left)
            val interTop = maxOf(a.top, b.top)
            val interRight = minOf(a.right, b.right)
            val interBottom = minOf(a.bottom, b.bottom)
            if (interRight <= interLeft || interBottom <= interTop) return 0f
            val interArea = (interRight - interLeft) * (interBottom - interTop)
            val union = a.width * a.height + b.width * b.height - interArea
            return if (union <= 0f) 0f else interArea / union
        }

        /** 非极大值抑制（纯函数） */
        fun nonMaxSuppression(detections: List<Person>, iouThreshold: Float = IOU_THRESHOLD): List<Person> {
            val sorted = detections.sortedByDescending { it.score }
            val kept = ArrayList<Person>(sorted.size)
            val suppressed = BooleanArray(sorted.size)
            for (i in sorted.indices) {
                if (suppressed[i]) continue
                kept.add(sorted[i])
                for (j in i + 1 until sorted.size) {
                    if (suppressed[j]) continue
                    if (iou(sorted[i].box, sorted[j].box) > iouThreshold) {
                        suppressed[j] = true
                    }
                }
            }
            return kept
        }
    }

    /** 推理器。模型缺失/加载失败时为 null，此时 [detect] 恒返回空列表。 */
    private val runner: ModelRunner? = ModelRunner.load(context, MODEL_FILE)

    /** 预生成 anchor 中心（仅依赖常量）。 */
    private val anchors: List<Point> = generateAnchors()

    private var firstDetectLogged = false

    init {
        if (runner == null) {
            Log.w(TAG, "人体姿态检测器进入降级模式：模型 $MODEL_FILE 加载失败，detect 恒返回空列表")
        } else {
            Log.i(
                TAG,
                "人体姿态检测器就绪：输入=${runner.inputSpec}，输出=${runner.outputSpecs.joinToString()}，" +
                        "anchor=${anchors.size}，分数阈值=${MIN_SCORE}"
            )
        }
    }

    /** 是否可用（模型加载成功） */
    val isAvailable: Boolean get() = runner != null

    /**
     * 检测人体，返回按分数降序、已 NMS 去重的人体列表（含框 + 4 关键点，归一化 0~1）。
     */
    fun detect(bitmap: Bitmap): List<Person> {
        val r = runner ?: return emptyList()
        val outputs = r.runImageAll(bitmap)
        if (outputs == null) {
            Log.w(TAG, "人体推理返回空（图像转换或推理异常）")
            return emptyList()
        }

        // 按输出张量元素个数区分「回归 [1,2254,12]」与「分数 [1,2254,1]」
        val specs = r.outputSpecs
        var rawScores: FloatArray? = null
        var rawBoxes: FloatArray? = null
        for (index in specs.indices) {
            when (specs[index].elementCount) {
                NUM_ANCHORS -> rawScores = outputs[index]
                NUM_ANCHORS * COORDS_PER_ANCHOR -> rawBoxes = outputs[index]
            }
        }
        if (rawScores == null || rawBoxes == null) {
            Log.w(TAG, "模型输出结构不符合 pose_detection 预期：${specs.joinToString()}，无法解码")
            return emptyList()
        }

        val candidates = decodeDetections(rawBoxes, rawScores, anchors, MIN_SCORE)
        val persons = nonMaxSuppression(candidates, IOU_THRESHOLD)

        if (persons.isEmpty()) {
            Log.v(TAG, "本帧未检测到人体（分数阈值=${MIN_SCORE}）")
        } else if (!firstDetectLogged) {
            firstDetectLogged = true
            Log.i(
                TAG,
                "首次检测到 ${persons.size} 个人体，最高分=${"%.3f".format(persons[0].score)}，" +
                        "关键点 ${persons[0].keypoints.size} 个"
            )
        }
        return persons
    }

    override fun close() {
        runner?.close()
        Log.d(TAG, "人体姿态检测器已释放")
    }
}
