package com.zhimei.camera.ai.subject

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.zhimei.camera.ai.ModelRunner
import com.zhimei.camera.ai.composition.GeometryRules
import java.io.Closeable

/**
 * 主体检测器（M2-02）。
 *
 * 用 MediaPipe **Selfie Segmenter** 输出人像前景掩码，
 * 从掩码中**反推主体包围框**，并做时间维度的指数平滑，避免框抖。
 *
 * ## ★ 模型已换（M6-06 真机首跑后）
 * 旧 `selfie_segmenter.tflite`（244KB）带了 MediaPipe 自定义算子 `Convolution2DTransposeBias`，
 * 标准 TFLite 解释器（无论 CPU 还是 GPU 委托）都无法加载 → 首次真机暴露，主体检测一直是死路径。
 * 现换成 MediaPipe 官方的 **selfie_multiclass_256x256**（15.6MB，纯标准算子），
 * 输出 6 类（背景/头发/身体皮肤/面部皮肤/衣物/其它），前景 = 1 − 背景，见 [toForegroundMask]。
 *
 * ## 为什么是 Selfie Segmenter 而不是通用显著性模型
 * 项目模型清单（`docs/模型清单.md`）已决策：Selfie Segmenter 是"显著性/主体检测"
 * 的落地模型 —— 它输出 256×256 的人像前景掩码，从掩码即可算出主体位置与包围框，
 * 同一掩码还能服务 B2 智能裁剪。它是已下载的、最轻量、最先跑通的模型。
 * 局限：它偏向检测"人"这一主体，对杯子等非人主体检测能力有限（这是人像分割模型的
 * 固有边界，M2-04 会结合几何规则补强）。
 *
 * ## 输出坐标
 * [detect] 返回**归一化坐标**（0~1，相对掩码/原图，二者同比例），
 * 调用方（后续 M2-05 AR 图层）再映射到屏幕像素。这样不与具体分辨率耦合。
 * 返回值类型复用 [GeometryRules.SubjectBox]（M2-01 的纯数据类），
 * 便于 M2-04 直接对接 `GeometryRules.nearestAnchorDistance` 等几何函数。
 *
 * ## 时间平滑
 * 逐帧检测的包围框会因模型输出的微小波动而抖动。这里用一阶指数平滑（EMA）：
 * `new = prev * (1 - α) + cur * α`，α 越小越稳、越大越跟手。
 *
 * ## 线程约定
 * [detect] 由调用方（后续接入帧分析线程）单线程调用；[close] 在主线程。
 * [smoothedBox] 是检测线程独占状态，但加 [Volatile] 防御，避免日后误改调用线程。
 *
 * ## 日志级别
 * - `i`：加载成功/失败（构造时一次性）、首次检测成功（里程碑）
 * - `d`：释放、重置
 * - `v`：掩码无主体（高频但属降级，仅 verbose）
 * - `w`：模型不可用（降级，不影响稳定性）
 * 不在 [detect] 每帧打日志（高频调用，会刷屏）。
 */
class SubjectDetector(context: Context) : Closeable {

    companion object {
        private const val TAG = "SubjectDetector"

        /** 模型文件名（位于 assets/models/ 下） */
        const val MODEL_FILE = "selfie_segmenter.tflite"

        /** 前景掩码阈值：像素值 > 该阈值视为"主体" */
        const val MASK_THRESHOLD = 0.5f

        /** 时间平滑系数（EMA α），值越小框越稳 */
        const val SMOOTHING_ALPHA = 0.35f

        /** 少于该数量的前景像素视为"没有主体"，返回 null */
        const val MIN_FOREGROUND_PIXELS = 64

        /**
         * 从扁平掩码反推主体包围框（纯函数，供单元测试直接调用）。
         *
         * @param mask 扁平浮点掩码（模型输出，长度 = W×H×channels）
         * @param w     掩码宽
         * @param h     掩码高
         * @param channels 掩码通道数（取第 0 通道作为主体概率）
         * @param threshold 前景阈值
         * @return 归一化主体框（0~1）；前景像素不足 [MIN_FOREGROUND_PIXELS] 或入参非法时返回 null
         */
        fun maskToBox(
            mask: FloatArray,
            w: Int,
            h: Int,
            channels: Int,
            threshold: Float = MASK_THRESHOLD
        ): GeometryRules.SubjectBox? {
            if (w <= 0 || h <= 0 || channels <= 0 || mask.size < w * h * channels) return null

            var minX = w
            var minY = h
            var maxX = -1
            var maxY = -1
            var count = 0

            for (y in 0 until h) {
                for (x in 0 until w) {
                    // 取第 0 通道（主体概率）；多通道时按 channels 跨步
                    val v = mask[(y * w + x) * channels]
                    if (v > threshold) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                        count++
                    }
                }
            }

            if (count < MIN_FOREGROUND_PIXELS || maxX < 0 || maxY < 0) return null
            return GeometryRules.SubjectBox(
                left = minX.toFloat() / w,
                top = minY.toFloat() / h,
                right = maxX.toFloat() / w,
                bottom = maxY.toFloat() / h
            )
        }

        /**
         * 一阶指数平滑（纯函数，供单元测试直接调用）。
         *
         * @param prev 上一次平滑框（首次为 null，此时直接返回 current 副本）
         * @param current 本帧原始框
         * @param alpha 平滑系数（0~1），越界时收敛到 [0,1]
         */
        fun smoothBox(
            prev: GeometryRules.SubjectBox?,
            current: GeometryRules.SubjectBox,
            alpha: Float
        ): GeometryRules.SubjectBox {
            val p = prev ?: return current.copy()
            val a = alpha.coerceIn(0f, 1f)
            val b = 1f - a
            return GeometryRules.SubjectBox(
                left = p.left * b + current.left * a,
                top = p.top * b + current.top * a,
                right = p.right * b + current.right * a,
                bottom = p.bottom * b + current.bottom * a
            )
        }

        /**
         * 把分割模型输出转成单通道「前景概率」掩码（0~1）。
         *
         * ★ selfie_multiclass（M6-06 换入，替代带 Convolution2DTransposeBias 自定义算子的旧模型）
         * 输出 **6 类**：0=背景、1=头发、2=身体皮肤、3=面部皮肤、4=衣物、5=其它。
         * softmax 下「前景」= 1 − 背景概率（第 0 通道）。旧单通道模型则原样返回。
         *
         * @return 单通道前景掩码（长度 = w×h）；入参非法返回 null
         */
        fun toForegroundMask(mask: FloatArray, w: Int, h: Int, channels: Int): FloatArray? {
            if (w <= 0 || h <= 0 || channels <= 0 || mask.size < w * h * channels) return null
            if (channels == 1) return mask // 单通道（旧模型）直接复用，不额外分配
            val fg = FloatArray(w * h)
            for (i in fg.indices) {
                fg[i] = 1f - mask[i * channels] // 第 0 通道是背景概率
            }
            return fg
        }
    }

    /** 推理器。模型缺失/加载失败时为 null，此时 [detect] 恒返回 null（功能降级不崩溃）。 */
    private val runner: ModelRunner? = ModelRunner.load(context, MODEL_FILE)

    /** 平滑后的主体框（归一化 0~1）。检测线程独占，[Volatile] 仅作防御。 */
    @Volatile
    private var smoothedBox: GeometryRules.SubjectBox? = null

    /** 是否已打过"首次检测成功"日志，避免每帧重复 */
    private var firstDetectLogged = false

    init {
        if (runner == null) {
            Log.w(TAG, "主体检测器进入降级模式：模型 $MODEL_FILE 加载失败，detect 将恒返回 null")
        } else {
            Log.i(
                TAG,
                "主体检测器就绪：输入=${runner.inputSpec}，输出=${runner.outputSpec}，" +
                        "掩码阈值=${MASK_THRESHOLD}，平滑系数=${SMOOTHING_ALPHA}"
            )
        }
    }

    /** 是否可用（模型加载成功） */
    val isAvailable: Boolean get() = runner != null

    /**
     * 检测主体，返回平滑后的主体包围框（归一化 0~1）。
     *
     * @return 主体框；模型不可用、掩码无主体、或推理失败时返回 `null`
     */
    fun detect(bitmap: Bitmap): GeometryRules.SubjectBox? {
        val r = runner ?: return null
        val output = r.runImage(bitmap)
        if (output == null) {
            Log.w(TAG, "主体推理返回空（图像转换或推理异常）")
            return null
        }
        val spec = r.outputSpec
        // 多类分割（6 类）先转成单通道前景，再反推主体框（旧模型单通道则直接复用）
        val foreground = toForegroundMask(output, spec.imageWidth, spec.imageHeight, spec.channels)
        if (foreground == null) {
            Log.w(TAG, "主体掩码尺寸非法（w=${spec.imageWidth} h=${spec.imageHeight} ch=${spec.channels}）")
            return null
        }
        val box = maskToBox(foreground, spec.imageWidth, spec.imageHeight, 1, MASK_THRESHOLD)
        if (box == null) {
            Log.v(TAG, "掩码中未发现足够前景像素（阈值=${MASK_THRESHOLD}），本帧无主体")
            return null
        }

        val smoothed = smoothBox(smoothedBox, box, SMOOTHING_ALPHA)
        smoothedBox = smoothed

        if (!firstDetectLogged) {
            firstDetectLogged = true
            Log.i(TAG, "首次检测到主体：原始框=${box}，平滑后=${smoothed}")
        }
        return smoothed
    }

    /** 重置平滑状态（切换场景/镜头时调用，避免旧框拖尾）。 */
    fun reset() {
        smoothedBox = null
        Log.d(TAG, "已重置主体框平滑状态")
    }

    override fun close() {
        runner?.close()
        Log.d(TAG, "主体检测器已释放")
    }
}
