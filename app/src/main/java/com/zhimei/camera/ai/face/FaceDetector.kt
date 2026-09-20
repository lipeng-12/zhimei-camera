package com.zhimei.camera.ai.face

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.zhimei.camera.ai.ModelRunner
import java.io.Closeable
import kotlin.math.exp

/**
 * 人脸检测器（M3-01）。
 *
 * 用 MediaPipe **BlazeFace short-range**（已入模型，224KB）检测人脸，
 * 输出**人脸框 + 6 个关键点**（右眼/左眼/鼻尖/嘴/右耳/左耳，归一化坐标 0~1）。
 *
 * ## 为什么是 BlazeFace 而不是 ML Kit
 * 项目曾用 ML Kit 做近距人脸检测，但在小米机型上崩溃过（2026-05-29 记录）。
 * 本次改用 MediaPipe/TFLite 路线规避该问题 —— 模型走项目统一的 [ModelRunner]
 * （mmap 零拷贝 + GPU 双兜底 + 线程安全），不再依赖 Google Play 服务。
 *
 * ## 后处理三步（对齐 MediaPipe 官方算法）
 * 1. **anchor 生成**：896 个预定义 anchor。BlazeFace 用固定大小 anchor
 *    （`fixed_anchor_size=true`，宽高恒为 1.0，归一化），只有**中心坐标**随网格变化：
 *    stride 8 → 16×16 网格每点 2 个，stride 16 → 8×8 网格每点 6 个。
 *    2×16×16 + 6×8×8 = 512 + 384 = 896。
 * 2. **框/关键点解码**：模型输出两个张量 —— 分数 `[1,896,1]` + 回归 `[1,896,16]`
 *    （16 = 4 框坐标 + 6 关键点×2，顺序为 `reverse_output_order`，回归在前分数在后）。
 *    框：`cx = raw/128 + anchor.x`、`w = raw/128`（x_scale=w_scale=128，anchor.w=1）；
 *    关键点同公式。分数过 sigmoid（`sigmoid_score=true`）。
 * 3. **NMS**：按分数降序，贪心抑制 IoU > 0.3 的重叠框。
 *
 * ## 关键点顺序（BlazeFace 6 个）
 * 0 右眼 / 1 左眼 / 2 鼻尖 / 3 嘴 / 4 右耳 / 5 左耳（`Keypoint` 数组按下标对应）。
 *
 * ## 线程约定
 * [detect] 由调用方（帧分析线程）单线程调用；[close] 在主线程。与 [SubjectDetector] 一致。
 *
 * ## 日志级别
 * - `i`：加载成功/失败（构造时一次性）、首次检测成功（里程碑）
 * - `d`：释放
 * - `v`：本帧无人脸（高频降级，仅 verbose）
 * - `w`：模型不可用、输出结构异常（降级，不影响稳定性）
 * 不在 [detect] 每帧打日志（高频调用，会刷屏）。
 */
class FaceDetector(context: Context) : Closeable {

    /** 归一化二维点（0~1） */
    data class Point(val x: Float, val y: Float)

    /** 归一化轴对齐包围框（0~1） */
    data class FaceBox(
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

    /** 一张检测到的人脸：分数 + 框 + 6 关键点（顺序见类注释） */
    data class Face(
        val score: Float,
        val box: FaceBox,
        val keypoints: List<Point>
    )

    companion object {
        private const val TAG = "FaceDetector"

        /** 模型文件名（位于 assets/models/ 下） */
        const val MODEL_FILE = "blaze_face_short_range.tflite"

        /** 输入边长（BlazeFace 为 128×128 方形输入） */
        const val INPUT_SIZE = 128

        /** 解码缩放系数（x_scale=y_scale=w_scale=h_scale=128，来自官方 pbtxt） */
        const val DECODE_SCALE = 128f

        /** anchor 总数：stride 8（16×16×2）+ stride 16（8×8×6） */
        const val NUM_ANCHORS = 896

        /** 每个 anchor 的回归值个数：4 框 + 6 关键点×2 */
        const val COORDS_PER_ANCHOR = 16

        /** 关键点个数（BlazeFace 输出 6 个：双眼/鼻/嘴/双耳） */
        const val NUM_KEYPOINTS = 6

        /** 关键点在回归向量中的起始偏移（前 4 个是框坐标） */
        const val KEYPOINT_OFFSET = 4

        /** 分数阈值：sigmoid 后低于此值的人脸忽略 */
        const val MIN_SCORE = 0.5f

        /** NMS 的 IoU 阈值（官方 min_suppression_threshold=0.3） */
        const val IOU_THRESHOLD = 0.3f

        /**
         * sigmoid（纯函数，供单元测试直接调用）。
         * BlazeFace 的分数输出需过 sigmoid（`sigmoid_score=true`）。
         * 对极大/极小输入做裁剪，避免 exp 溢出。
         */
        fun sigmoid(x: Float): Float {
            val clamped = x.coerceIn(-20f, 20f)
            return 1f / (1f + exp(-clamped))
        }

        /**
         * 生成 896 个 anchor 的中心坐标（纯函数，供单元测试直接调用）。
         *
         * BlazeFace 用 `fixed_anchor_size=true`，anchor 宽高恒为 1.0（归一化），
         * 解码时 `raw/128 * anchor.w` 中 anchor.w=1，故只需中心坐标。
         *
         * 顺序（与官方 SsdAnchorsCalculator 一致）：
         * 1. stride 8：16×16 网格，每点 2 个 → 512 个
         * 2. stride 16：8×8 网格，每点 6 个 → 384 个
         * 中心坐标 `(i + 0.5) / grid`（anchor_offset=0.5）。
         *
         * @return 长度恒为 [NUM_ANCHORS] 的中心点列表（归一化 0~1）
         */
        fun generateAnchors(): List<Point> {
            val anchors = ArrayList<Point>(NUM_ANCHORS)
            // stride 8：16×16 网格，每点 2 个 anchor
            for (y in 0 until 16) {
                for (x in 0 until 16) {
                    val cx = (x + 0.5f) / 16f
                    val cy = (y + 0.5f) / 16f
                    repeat(2) { anchors.add(Point(cx, cy)) }
                }
            }
            // stride 16：8×8 网格，每点 6 个 anchor
            for (y in 0 until 8) {
                for (x in 0 until 8) {
                    val cx = (x + 0.5f) / 8f
                    val cy = (y + 0.5f) / 8f
                    repeat(6) { anchors.add(Point(cx, cy)) }
                }
            }
            return anchors
        }

        /**
         * 解码原始回归输出为带分数的候选框（纯函数，供单元测试直接调用）。
         *
         * @param rawBoxes 扁平回归输出（长度 = [NUM_ANCHORS]×[COORDS_PER_ANCHOR]）
         * @param rawScores 扁平分数输出（长度 = [NUM_ANCHORS]，未过 sigmoid）
         * @param anchors 由 [generateAnchors] 生成的 anchor 中心
         * @param minScore sigmoid 后的分数阈值
         * @return 分数达标的候选框（未做 NMS，可能重叠）
         */
        fun decodeDetections(
            rawBoxes: FloatArray,
            rawScores: FloatArray,
            anchors: List<Point>,
            minScore: Float = MIN_SCORE
        ): List<Face> {
            val result = ArrayList<Face>()
            val count = minOf(anchors.size, rawScores.size)
            for (i in 0 until count) {
                val score = sigmoid(rawScores[i])
                if (score < minScore) continue

                val anchor = anchors[i]
                val base = i * COORDS_PER_ANCHOR
                if (base + COORDS_PER_ANCHOR > rawBoxes.size) break

                // 框解码：cx = raw/scale * anchor.w(1) + anchor.x，w = raw/scale * anchor.w(1)
                val cx = rawBoxes[base] / DECODE_SCALE + anchor.x
                val cy = rawBoxes[base + 1] / DECODE_SCALE + anchor.y
                val w = rawBoxes[base + 2] / DECODE_SCALE
                val h = rawBoxes[base + 3] / DECODE_SCALE

                // 关键点解码（6 个 ×2，偏移 KEYPOINT_OFFSET=4）
                val keypoints = ArrayList<Point>(NUM_KEYPOINTS)
                for (k in 0 until NUM_KEYPOINTS) {
                    val kx = rawBoxes[base + KEYPOINT_OFFSET + k * 2] / DECODE_SCALE + anchor.x
                    val ky = rawBoxes[base + KEYPOINT_OFFSET + k * 2 + 1] / DECODE_SCALE + anchor.y
                    keypoints.add(Point(kx, ky))
                }

                result.add(
                    Face(
                        score = score,
                        box = FaceBox(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f),
                        keypoints = keypoints
                    )
                )
            }
            return result
        }

        /**
         * 两框的 IoU（纯函数，供单元测试直接调用）。
         */
        fun iou(a: FaceBox, b: FaceBox): Float {
            val interLeft = maxOf(a.left, b.left)
            val interTop = maxOf(a.top, b.top)
            val interRight = minOf(a.right, b.right)
            val interBottom = minOf(a.bottom, b.bottom)
            if (interRight <= interLeft || interBottom <= interTop) return 0f
            val interArea = (interRight - interLeft) * (interBottom - interTop)
            val aArea = a.width * a.height
            val bArea = b.width * b.height
            val union = aArea + bArea - interArea
            return if (union <= 0f) 0f else interArea / union
        }

        /**
         * 非极大值抑制（纯函数，供单元测试直接调用）。
         *
         * 输入按分数降序排序后，贪心保留当前最高分框，抑制与之 IoU 超阈值的后续框。
         *
         * @param detections 已按 [decodeDetections] 解码的候选框（无需预排序）
         * @param iouThreshold IoU 抑制阈值
         * @return 去重后的框，按分数降序
         */
        fun nonMaxSuppression(detections: List<Face>, iouThreshold: Float = IOU_THRESHOLD): List<Face> {
            val sorted = detections.sortedByDescending { it.score }
            val kept = ArrayList<Face>(sorted.size)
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

    /** 推理器。模型缺失/加载失败时为 null，此时 [detect] 恒返回空列表（功能降级不崩溃）。 */
    private val runner: ModelRunner? = ModelRunner.load(context, MODEL_FILE)

    /** 预生成的 anchor 中心（归一化）。仅依赖常量，加载失败也安全。 */
    private val anchors: List<Point> = generateAnchors()

    /** 是否已打过"首次检测成功"日志，避免每帧重复 */
    private var firstDetectLogged = false

    init {
        if (runner == null) {
            Log.w(TAG, "人脸检测器进入降级模式：模型 $MODEL_FILE 加载失败，detect 将恒返回空列表")
        } else {
            Log.i(
                TAG,
                "人脸检测器就绪：输入=${runner.inputSpec}，输出=${runner.outputSpecs.joinToString()}，" +
                        "anchor=${anchors.size}，分数阈值=${MIN_SCORE}，IoU 阈值=${IOU_THRESHOLD}"
            )
        }
    }

    /** 是否可用（模型加载成功） */
    val isAvailable: Boolean get() = runner != null

    /**
     * 检测人脸，返回按分数降序、已 NMS 去重的人脸列表（含框 + 6 关键点，归一化 0~1）。
     *
     * @return 人脸列表（可能为空 = 本帧无人脸）；模型不可用或推理失败时返回空列表
     */
    fun detect(bitmap: Bitmap): List<Face> {
        val r = runner ?: return emptyList()
        val outputs = r.runImageAll(bitmap)
        if (outputs == null) {
            Log.w(TAG, "人脸推理返回空（图像转换或推理异常）")
            return emptyList()
        }

        // 按输出张量形状区分「分数」与「回归」：分数 [1,896,1]，回归 [1,896,16]
        // 不写死下标 —— 从 outputSpecs 读元素个数判断，避免模型输出顺序变化时静默出错。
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
            Log.w(TAG, "模型输出结构不符合 BlazeFace 预期：${specs.joinToString()}，无法解码")
            return emptyList()
        }

        val candidates = decodeDetections(rawBoxes, rawScores, anchors, MIN_SCORE)
        val faces = nonMaxSuppression(candidates, IOU_THRESHOLD)

        if (faces.isEmpty()) {
            Log.v(TAG, "本帧未检测到人脸（分数阈值=${MIN_SCORE}）")
        } else if (!firstDetectLogged) {
            firstDetectLogged = true
            Log.i(
                TAG,
                "首次检测到 ${faces.size} 张人脸，最高分=${"%.3f".format(faces[0].score)}，" +
                        "关键点 ${faces[0].keypoints.size} 个，" +
                        "首张框=${faces[0].box.left}/${faces[0].box.top}/${faces[0].box.right}/${faces[0].box.bottom}"
            )
        }
        return faces
    }

    override fun close() {
        runner?.close()
        Log.d(TAG, "人脸检测器已释放")
    }
}
