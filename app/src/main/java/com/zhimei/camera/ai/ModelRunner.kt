package com.zhimei.camera.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.Tensor
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.Locale

/**
 * 通用推理封装（M1-03）—— 全项目**唯一**的「模型 → 结果」通路。
 *
 * ## 为什么需要它
 * 在它之前，每个 AI 功能都要自己写一遍「mmap 加载 → 建解释器 → GPU 委托 → 缩放归一化 → 推理 → 解析输出」。
 * 场景识别写了一遍，人脸检测、主体分割、关键点还要各写一遍 —— 重复代码是 bug 的温床
 * （M1-04 修掉的两份已分叉的图像转换代码就是前车之鉴）。
 * 本类把这套流程收口到一处，后续所有模型只需一行 [load]。
 *
 * ## ★ 三条硬约束（都是真实会踩的坑）
 *
 * **1. 一个模型 = 一个 [ModelRunner] 实例，且实例内串行推理**
 * TFLite 的 `Interpreter` **不是线程安全的**：多线程并发调用同一个解释器会直接崩溃
 * 或产出错乱结果。因此本类内部用 [lock] 把所有推理串行化；
 * 同时约定**调用方不得让多个线程共用一个实例做并发推理**（本类已保证安全，但会排队）。
 * 反过来，多个模型各自持有独立实例是**可以并发**的。
 *
 * **2. GPU 委托要做两层兜底，而不只是初始化那层**
 * 部分机型的 GPU 委托**只在特定算子/输入尺寸上出错**，初始化阶段完全看不出问题
 * （旧实现只在 `Interpreter` 构造时 try-catch，推理期一旦抛异常整条链路就废了）。
 * 本类在推理异常时会自动 `降级为 CPU 重建 → 重试一次`，并记录 [fallbackCount]。
 *
 * **3. 输入规格全部从模型读出，绝不硬编码**
 * 每个模型的输入尺寸、通道数、数据类型都不同（224/256/128、RGB/灰度、float32/uint8）。
 * 硬编码必然在换模型时静默出错。本类通过 `Tensor.shape()` / `Tensor.dataType()`
 * 在运行时读取，预处理逻辑据此自适应。
 *
 * ## 日志级别
 * - `i`：加载成功、首次推理成功、自检结论（一次性，不刷屏）
 * - `d`：首次预处理规格、释放汇总
 * - `v`：每次推理的尺寸细节（仅首次，避免每帧刷屏）
 * - `w`：GPU 初始化失败、推理期降级（重要但不致命）
 * - `e`：加载失败、推理失败、释放失败
 */
class ModelRunner private constructor(
    /** 模型文件名，用于日志与统计 */
    val name: String,
    /** mmap 后的模型缓冲。降级重建时复用（同一 buffer 可被多个解释器只读共享） */
    private val modelBuffer: MappedByteBuffer,
    private var interpreter: Interpreter,
    private var gpuDelegate: GpuDelegate?,
    initialUnit: ComputeUnit,
    private val numThreads: Int
) : Closeable {

    /** 实际使用的计算单元。GPU 推理期出错并降级后会变为 [CPU]。 */
    enum class ComputeUnit {
        /** GPU 委托加速 */
        GPU,

        /** 纯 CPU（多线程） */
        CPU
    }

    /**
     * 张量规格：形状与数据类型，**全部由模型读出**。
     *
     * 注意 [shape] 用 `List<Int>` 而非 `IntArray`：数组没有结构化的 equals，
     * 用它当数据载体容易在比较/打印时出意外。
     */
    class TensorSpec(
        val shape: List<Int>,
        val dataType: DataType,
        /** 该张量实际占用字节数（由 TFLite 给出，已含对齐，比自己算更可靠） */
        val numBytes: Int
    ) {
        /** 元素总数 */
        val elementCount: Int = shape.fold(1) { acc, d -> acc * d }

        /** 浮点输入（需归一化到 [0,1]） */
        val isFloat: Boolean = dataType == DataType.FLOAT32

        /** 8 位定点输入（保持 [0,255] 原始值） */
        val isUint8: Boolean = dataType == DataType.UINT8

        /** 4D 图像张量（N,H,W,C），且通道数在 1~4 之间 */
        val isImageLike: Boolean = shape.size == 4 && shape[3] in 1..4

        val imageHeight: Int = if (shape.size == 4) shape[1] else 0
        val imageWidth: Int = if (shape.size == 4) shape[2] else 0
        val channels: Int = if (shape.size == 4) shape[3] else 0

        /** 是否可直接用于 [runImage]：4D 图像输入 + float32 输出 */
        fun canRunImageWith(output: TensorSpec): Boolean = isImageLike && output.isFloat

        override fun toString(): String = "${shape.joinToString("x")}:${typeLabel(dataType)}"
    }

    // ===================== 对外状态（供 UI / 性能仪表读取） =====================

    @Volatile
    var computeUnit: ComputeUnit = initialUnit
        private set

    /** 全部输入张量规格（顺序与模型一致） */
    val inputSpecs: List<TensorSpec>

    /** 全部输出张量规格 */
    val outputSpecs: List<TensorSpec>

    /** 第 0 号输入规格；模型至少有一个输入张量，故必然存在 */
    val inputSpec: TensorSpec get() = inputSpecs[0]

    /** 第 0 号输出规格 */
    val outputSpec: TensorSpec get() = outputSpecs[0]

    /** 单输入单输出模型才有的快捷判断（多数模型成立） */
    val isSingleInSingleOut: Boolean get() = inputSpecs.size == 1 && outputSpecs.size == 1

    /** 最近一次推理耗时（毫秒），未推理过为 -1。供性能仪表（M1-05）读取 */
    @Volatile
    var lastInferenceMs: Long = -1L
        private set

    /** 平均推理耗时（毫秒），未推理过为 -1 */
    @Volatile
    var avgInferenceMs: Long = -1L
        private set

    /** 累计推理次数 */
    @Volatile
    var runCount: Long = 0L
        private set

    /** GPU 推理失败并降级为 CPU 的次数 */
    @Volatile
    var fallbackCount: Int = 0
        private set

    private var totalInferenceMs = 0L

    /** 推理与释放互斥：TFLite 的解释器不是线程安全的 */
    private val lock = Any()

    private var closed = false

    /** 首次预处理的规格日志只打一次，避免每帧刷屏 */
    private var inputSpecLogged = false

    /** 首次推理成功日志只打一次 */
    private var firstRunLogged = false

    /** 复用的输入/输出缓冲（按张量序号），避免每帧新建 ByteBuffer */
    private val inputBuffers: List<ByteBuffer>
    private val outputBuffers: List<ByteBuffer>

    /** 复用的像素取数缓冲，避免每帧分配 IntArray */
    private var pixelCache = IntArray(0)

    init {
        val count = interpreter.inputTensorCount
        if (count < 1) {
            // 无法工作，直接失败，避免留下"看似加载成功"的坏实例
            throw IllegalArgumentException("模型 $name 没有输入张量，无法使用")
        }
        inputSpecs = (0 until count).map { specOf(interpreter.getInputTensor(it)) }
        outputSpecs = (0 until interpreter.outputTensorCount).map { specOf(interpreter.getOutputTensor(it)) }
        if (outputSpecs.isEmpty()) {
            throw IllegalArgumentException("模型 $name 没有输出张量，无法使用")
        }

        inputBuffers = inputSpecs.map { newDirectBuffer(it.numBytes) }
        outputBuffers = outputSpecs.map { newDirectBuffer(it.numBytes) }
    }

    // ============================ 推理入口 ============================

    /**
     * 图像输入模型的快捷路径：**缩放 → 归一化 → 推理**，返回第 0 号输出的**扁平** float 数组。
     *
     * 绝大多数模型（分割、人脸、关键点、分类）都是"一张图进、一个张量出"，
     * 走这个方法即可，无需关心 ByteBuffer 与张量形状。
     *
     * 返回 `null` 表示本次未成功 —— 可能是：
     * - 模型已释放（[close] 之后）
     * - 输入不是 4D 图像张量、或输出不是 float32（详见日志，请改用 [runTensors]）
     * - 推理异常且 CPU 降级重试仍失败
     *
     * 调用方不需要（也不应该）回收返回的数组；内部缓冲会被复用。
     */
    fun runImage(bitmap: Bitmap): FloatArray? {
        if (inputSpecs.size != 1) {
            Log.w(TAG, "[$name] 有 ${inputSpecs.size} 个输入张量，runImage 只支持单输入，请改用 runTensors")
            return null
        }
        val inSpec = inputSpec
        val outSpec = outputSpec
        if (!inSpec.canRunImageWith(outSpec)) {
            Log.w(TAG, "[$name] 不满足 runImage 条件：输入=${inSpec}（需 4D 图像）输出=${outSpec}（需 float32）")
            return null
        }

        return synchronized(lock) {
            if (closed) {
                Log.w(TAG, "[$name] 已释放，忽略本次推理")
                return@synchronized null
            }
            if (!inputSpecLogged) {
                inputSpecLogged = true
                Log.d(
                    TAG,
                    "[$name] 预处理规格：缩放到 ${inSpec.imageWidth}x${inSpec.imageHeight}，" +
                            "通道=${inSpec.channels}，数值域=${if (inSpec.isFloat) "float32 [0,1]" else "uint8 [0,255]"}"
                )
            }

            // 第一次尝试
            val first = try {
                inferImageOnce(bitmap, inSpec, outSpec)
            } catch (e: Exception) {
                Log.e(TAG, "[$name] 推理失败：${e.message}", e)
                null
            }
            if (first != null) {
                onInferenceSucceeded(inSpec, outSpec, first.size)
                return@synchronized first
            }

            // ★ 推理期兜底：GPU 委托在特定机型/算子组合上会失败，此时降级为 CPU 重建并重试一次。
            // 旧实现只在解释器"构造时"兜底，推理期一抛异常整条链路就永久失效。
            if (computeUnit == ComputeUnit.GPU) {
                Log.w(TAG, "[$name] GPU 推理失败，尝试降级为 CPU 后重试一次")
                if (rebuildAsCpu()) {
                    val retried = try {
                        inferImageOnce(bitmap, inSpec, outSpec)
                    } catch (e: Exception) {
                        Log.e(TAG, "[$name] 降级 CPU 后重试仍失败：${e.message}", e)
                        null
                    }
                    if (retried != null) {
                        onInferenceSucceeded(inSpec, outSpec, retried.size)
                    }
                    return@synchronized retried
                }
            }
            null
        }
    }

    /**
     * 图像输入模型的**多输出**快捷路径：缩放 → 归一化 → 推理，返回**全部**输出张量的扁平 float 数组。
     *
     * 与 [runImage] 的区别只在返回值：它返回第 0 号输出，本方法返回所有输出（顺序与 [outputSpecs] 一致）。
     * 适用于「一个图像进、多个 float 张量出」的模型 —— 例如 BlazeFace 人脸检测
     * （分数 `[1,896,1]` + 框/关键点回归 `[1,896,16]` 两个输出）。
     *
     * 返回 `null` 表示本次未成功 —— 可能是：
     * - 模型已释放
     * - 输入不是 4D 图像张量、或存在非 float32 输出
     * - 推理异常且 CPU 降级重试仍失败
     *
     * 调用方不需要（也不应该）回收返回的数组；内部缓冲会被复用。
     */
    fun runImageAll(bitmap: Bitmap): List<FloatArray>? {
        if (inputSpecs.size != 1) {
            Log.w(TAG, "[$name] 有 ${inputSpecs.size} 个输入张量，runImageAll 只支持单输入，请改用 runTensors")
            return null
        }
        val inSpec = inputSpec
        if (!inSpec.isImageLike || outputSpecs.any { !it.isFloat }) {
            Log.w(TAG, "[$name] 不满足 runImageAll 条件：需 4D 图像输入 + 全部 float32 输出（输入=${inSpec}）")
            return null
        }

        return synchronized(lock) {
            if (closed) {
                Log.w(TAG, "[$name] 已释放，忽略本次推理")
                return@synchronized null
            }
            if (!inputSpecLogged) {
                inputSpecLogged = true
                Log.d(
                    TAG,
                    "[$name] 预处理规格：缩放到 ${inSpec.imageWidth}x${inSpec.imageHeight}，" +
                            "通道=${inSpec.channels}，数值域=${if (inSpec.isFloat) "float32 [0,1]" else "uint8 [0,255]"}，" +
                            "输出 ${outputSpecs.size} 个张量"
                )
            }

            // 第一次尝试
            val first = try {
                inferImageOnceAll(bitmap, inSpec)
            } catch (e: Exception) {
                Log.e(TAG, "[$name] 推理失败：${e.message}", e)
                null
            }
            if (first != null) {
                onInferenceSucceeded(inSpec, outputSpec, first[0].size)
                return@synchronized first
            }

            // GPU 降级重试（与 runImage 同一套兜底策略）
            if (computeUnit == ComputeUnit.GPU) {
                Log.w(TAG, "[$name] GPU 推理失败，尝试降级为 CPU 后重试一次")
                if (rebuildAsCpu()) {
                    val retried = try {
                        inferImageOnceAll(bitmap, inSpec)
                    } catch (e: Exception) {
                        Log.e(TAG, "[$name] 降级 CPU 后重试仍失败：${e.message}", e)
                        null
                    }
                    if (retried != null) {
                        onInferenceSucceeded(inSpec, outputSpec, retried[0].size)
                    }
                    return@synchronized retried
                }
            }
            null
        }
    }

    /**
     * 通用推理：由调用方自备全部输入/输出张量容器（键为张量序号）。
     *
     * 适用于 [runImage] 覆盖不到的情况 —— 多输入、非图像输入、非 float32 输出。
     * 容器的形状必须与 [inputSpecs] / [outputSpecs] 一致（TFLite 会校验并抛异常）。
     *
     * @return 是否真正执行了推理（`false` 表示已释放或发生异常）
     */
    fun runTensors(inputs: Array<Any>, outputs: MutableMap<Int, Any>): Boolean {
        synchronized(lock) {
            if (closed) {
                Log.w(TAG, "[$name] 已释放，忽略本次推理")
                return false
            }
            val startedAt = SystemClock.elapsedRealtime()
            var ok = try {
                interpreter.runForMultipleInputsOutputs(inputs, outputs)
                true
            } catch (e: Exception) {
                Log.e(TAG, "[$name] 推理失败：${e.message}", e)
                false
            }
            if (!ok && computeUnit == ComputeUnit.GPU) {
                Log.w(TAG, "[$name] GPU 推理失败，尝试降级为 CPU 后重试一次")
                if (rebuildAsCpu()) {
                    ok = try {
                        interpreter.runForMultipleInputsOutputs(inputs, outputs)
                        true
                    } catch (e: Exception) {
                        Log.e(TAG, "[$name] 降级 CPU 后重试仍失败：${e.message}", e)
                        false
                    }
                }
            }
            if (ok) recordTiming(SystemClock.elapsedRealtime() - startedAt)
            return ok
        }
    }

    // ============================ 内部实现 ============================

    /**
     * 执行一次图像推理并读取第 0 号 float 输出。
     *
     * 不在此处捕获异常 —— 是否降级重试由调用方（[runImage]）决定。
     * 调用方必须已持有 [lock]。
     */
    private fun inferImageOnce(bitmap: Bitmap, inSpec: TensorSpec, outSpec: TensorSpec): FloatArray {
        val startedAt = SystemClock.elapsedRealtime()
        fillImageInput(bitmap, inSpec, inputBuffers[0])

        // 输出缓冲按张量序号一一给出（TFLite 要求全部输出都提供容器）
        val outputs = HashMap<Int, Any>(outputBuffers.size)
        outputBuffers.forEachIndexed { index, buffer ->
            buffer.rewind()
            outputs[index] = buffer
        }

        interpreter.runForMultipleInputsOutputs(arrayOf<Any>(inputBuffers[0]), outputs)
        // 计时在推理刚结束时采集（随后读输出属于搬运，不计入推理耗时）
        recordTiming(SystemClock.elapsedRealtime() - startedAt)

        // 读回第 0 号输出（缓冲以 nativeOrder 分配，asFloatBuffer 可直接按 float 解读）
        val buffer = outputBuffers[0]
        buffer.rewind()
        val floats = FloatArray(outSpec.elementCount)
        buffer.asFloatBuffer().get(floats)
        return floats
    }

    /**
     * 执行一次图像推理并读取**全部** float 输出（对应 [runImageAll]）。
     *
     * 与 [inferImageOnce] 同源，只差"读回第 0 号输出"改为"读回所有输出"。
     * 不在此处捕获异常 —— 是否降级重试由调用方（[runImageAll]）决定。
     * 调用方必须已持有 [lock]。
     */
    private fun inferImageOnceAll(bitmap: Bitmap, inSpec: TensorSpec): List<FloatArray> {
        val startedAt = SystemClock.elapsedRealtime()
        fillImageInput(bitmap, inSpec, inputBuffers[0])

        val outputs = HashMap<Int, Any>(outputBuffers.size)
        outputBuffers.forEachIndexed { index, buffer ->
            buffer.rewind()
            outputs[index] = buffer
        }

        interpreter.runForMultipleInputsOutputs(arrayOf<Any>(inputBuffers[0]), outputs)
        recordTiming(SystemClock.elapsedRealtime() - startedAt)

        // 读回全部输出（顺序与 outputSpecs 一致）
        return outputBuffers.mapIndexed { index, buffer ->
            buffer.rewind()
            val floats = FloatArray(outputSpecs[index].elementCount)
            buffer.asFloatBuffer().get(floats)
            floats
        }
    }

    /**
     * 把 [bitmap] 填进输入张量。三件事全部依据模型的实际张量规格自适应：
     *
     * 1. **尺寸** —— 缩放到 `(imageWidth, imageHeight)`；尺寸恰好相同时不缩放（省一次拷贝）
     * 2. **通道** —— 1 通道取亮度（ITU-R BT.601 加权），3 通道 RGB，4 通道 RGBA
     * 3. **数值域** —— float32 归一化到 `[0,1]`；uint8 保持 `[0,255]`
     *
     * 调用方必须已持有 [lock]。
     */
    private fun fillImageInput(bitmap: Bitmap, spec: TensorSpec, buffer: ByteBuffer) {
        val width = spec.imageWidth
        val height = spec.imageHeight
        val channels = spec.channels

        // 尺寸相同则直接复用原图，避免多余的一份全尺寸拷贝
        val scaled = if (bitmap.width == width && bitmap.height == height) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, width, height, true)
        }

        try {
            val needed = width * height
            if (pixelCache.size < needed) {
                pixelCache = IntArray(needed)
                Log.d(TAG, "[$name] 重建像素取数缓冲：$needed 个像素（${needed * 4 / 1024}KB）")
            }
            scaled.getPixels(pixelCache, 0, width, 0, 0, width, height)

            buffer.rewind()
            for (i in 0 until needed) {
                val pixel = pixelCache[i]
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF

                if (spec.isFloat) {
                    when (channels) {
                        1 -> buffer.putFloat(luma(r, g, b) / 255f)
                        4 -> {
                            buffer.putFloat(r / 255f)
                            buffer.putFloat(g / 255f)
                            buffer.putFloat(b / 255f)
                            buffer.putFloat(((pixel ushr 24) and 0xFF) / 255f)
                        }
                        else -> {
                            buffer.putFloat(r / 255f)
                            buffer.putFloat(g / 255f)
                            buffer.putFloat(b / 255f)
                        }
                    }
                } else {
                    when (channels) {
                        1 -> buffer.put(luma(r, g, b).toByte())
                        4 -> {
                            buffer.put(r.toByte())
                            buffer.put(g.toByte())
                            buffer.put(b.toByte())
                            buffer.put(((pixel ushr 24) and 0xFF).toByte())
                        }
                        else -> {
                            buffer.put(r.toByte())
                            buffer.put(g.toByte())
                            buffer.put(b.toByte())
                        }
                    }
                }
            }
            buffer.rewind()
        } finally {
            // createScaledBitmap 在尺寸恰好相同时可能直接返回原对象，
            // 此时绝不能回收，否则会误释放调用方仍在使用的位图（M1-04 的教训）。
            if (scaled !== bitmap && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
    }

    /**
     * 把当前解释器重建为纯 CPU 版本（GPU 推理期出错后的兜底）。
     *
     * 采取"先建新、再关旧"的顺序：新建失败时保留原解释器，不至于让模型彻底不可用。
     * 调用方必须已持有 [lock]。
     *
     * @return 是否重建成功
     */
    private fun rebuildAsCpu(): Boolean {
        val startedAt = SystemClock.elapsedRealtime()
        var fresh: Interpreter? = null
        return try {
            fresh = Interpreter(modelBuffer, Interpreter.Options().setNumThreads(numThreads))
            // 新的建成了，再关旧的（Interpreter.close 会连带释放挂载的委托）
            try {
                interpreter.close()
            } catch (e: Exception) {
                Log.w(TAG, "[$name] 释放旧解释器失败：${e.message}")
            }
            try {
                gpuDelegate?.close()
            } catch (e: Exception) {
                Log.w(TAG, "[$name] 释放 GPU 委托失败：${e.message}")
            }
            interpreter = fresh
            gpuDelegate = null
            computeUnit = ComputeUnit.CPU
            fallbackCount++
            Log.w(
                TAG,
                "[$name] 已降级为 CPU（第 $fallbackCount 次），原因通常是该机型的 GPU 委托不支持模型中的个别算子，" +
                        "影响仅限速度不影响结果；耗时=${SystemClock.elapsedRealtime() - startedAt}ms"
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "[$name] 降级 CPU 重建失败，该模型此后不可用：${e.message}", e)
            try {
                fresh?.close()
            } catch (t: Exception) {
                Log.w(TAG, "[$name] 释放新建解释器失败：${t.message}")
            }
            false
        }
    }

    private fun onInferenceSucceeded(inSpec: TensorSpec, outSpec: TensorSpec, outSize: Int) {
        if (!firstRunLogged) {
            firstRunLogged = true
            Log.i(
                TAG,
                "[$name] 首次推理成功：${inSpec.imageWidth}x${inSpec.imageHeight}x${inSpec.channels} " +
                        "→ 输出 ${outSpec.shape.joinToString("x")}（$outSize 个值），" +
                        "耗时=${lastInferenceMs}ms，计算单元=$computeUnit"
            )
        }
    }

    private fun recordTiming(ms: Long) {
        lastInferenceMs = ms
        totalInferenceMs += ms
        runCount++
        avgInferenceMs = totalInferenceMs / runCount
    }

    /** 一份便于日志/界面展示的汇总 */
    fun summary(): String = buildString {
        append("[$name] ").append(computeUnit)
        append("，推理 ").append(runCount).append(" 次")
        if (runCount > 0) append("，最近 ").append(lastInferenceMs).append("ms，平均 ").append(avgInferenceMs).append("ms")
        if (fallbackCount > 0) append("，GPU 降级 ").append(fallbackCount).append(" 次")
    }

    /**
     * 释放解释器与委托。**幂等**，重复调用安全；与推理互斥。
     *
     * 释放后本实例不可再用于推理（[runImage] / [runTensors] 会拒绝并给出提示）。
     */
    override fun close() {
        synchronized(lock) {
            if (closed) {
                Log.d(TAG, "[$name] 已释放过，忽略重复调用")
                return
            }
            closed = true
            val startedAt = SystemClock.elapsedRealtime()
            try {
                interpreter.close()
            } catch (e: Exception) {
                Log.e(TAG, "[$name] 释放解释器失败：${e.message}", e)
            }
            try {
                gpuDelegate?.close()
            } catch (e: Exception) {
                Log.e(TAG, "[$name] 释放 GPU 委托失败：${e.message}", e)
            }
            gpuDelegate = null
            Log.d(
                TAG,
                "[$name] 已释放（累计推理 $runCount 次，平均 ${avgInferenceMs}ms，" +
                        "GPU 降级 $fallbackCount 次，耗时=${SystemClock.elapsedRealtime() - startedAt}ms）"
            )
        }
    }

    companion object {

        private const val TAG = "ModelRunner"

        /** 默认推理线程数。与旧实现保持一致（4 线程）。 */
        const val DEFAULT_THREADS = 4

        /** 模型资源目录 */
        const val DIR = ModelAssets.DIR

        /**
         * 加载模型并建立推理器。
         *
         * 计算单元的选择策略：**先试 GPU，失败自动降级 CPU**。
         * 两者都失败时返回 `null`，调用方应让相关功能进入降级模式（而不是崩溃）。
         *
         * @param modelFile 模型文件名（位于 assets/[assetDir] 下）
         * @param preferGpu 是否优先尝试 GPU 委托（默认 true；单元测试/自检可关掉）
         * @param numThreads CPU 推理线程数
         */
        fun load(
            context: Context,
            modelFile: String,
            preferGpu: Boolean = true,
            numThreads: Int = DEFAULT_THREADS
        ): ModelRunner? {
            val startedAt = SystemClock.elapsedRealtime()
            val path = "$DIR/$modelFile"
            Log.i(TAG, "加载模型 [$modelFile]：优先GPU=$preferGpu 线程数=$numThreads")

            val buffer = try {
                mapModelFile(context, path)
            } catch (e: Exception) {
                Log.e(TAG, "[$modelFile] 模型文件映射失败：${e.message}", e)
                Log.e(TAG, "[$modelFile] 排查：① 文件是否在 assets/$DIR/ 下；② build.gradle.kts 是否已声明 noCompress \"tflite\"")
                return null
            }

            if (preferGpu) {
                create(buffer, modelFile, ComputeUnit.GPU, numThreads, startedAt)?.let { return it }
                Log.w(TAG, "[$modelFile] GPU 委托不可用，降级为 CPU 加载")
            }

            val cpu = create(buffer, modelFile, ComputeUnit.CPU, numThreads, startedAt)
            if (cpu == null) {
                Log.e(TAG, "[$modelFile] CPU 加载同样失败，该模型不可用（相关功能应进入降级模式）")
            }
            return cpu
        }

        /**
         * 用指定计算单元创建实例。失败时**释放半成品**并返回 null，不留 native 资源泄漏。
         */
        private fun create(
            buffer: MappedByteBuffer,
            modelFile: String,
            unit: ComputeUnit,
            numThreads: Int,
            startedAt: Long
        ): ModelRunner? {
            var delegate: GpuDelegate? = null
            var interpreter: Interpreter? = null
            return try {
                val options = Interpreter.Options().setNumThreads(numThreads)
                if (unit == ComputeUnit.GPU) {
                    delegate = GpuDelegate()
                    options.addDelegate(delegate)
                }
                interpreter = Interpreter(buffer, options)

                val runner = ModelRunner(modelFile, buffer, interpreter, delegate, unit, numThreads)
                Log.i(
                    TAG,
                    "[$modelFile] 加载成功（$unit）：输入=${runner.inputSpecs.joinToString()} " +
                            "输出=${runner.outputSpecs.joinToString()}，耗时=${SystemClock.elapsedRealtime() - startedAt}ms"
                )
                runner
            } catch (e: Throwable) {
                // ★ 必须是 Throwable 而非 Exception：GPU 委托可能抛 NoClassDefFoundError /
                //   UnsatisfiedLinkError 这类 Error（缺 tensorflow-lite-gpu-api 依赖、驱动不兼容），
                //   Exception 抓不住 → 直接崩。这里的目标是"创建失败就降级"，Error 也应降级而非崩溃。
                Log.w(TAG, "[$modelFile] 以 $unit 创建失败（${e.javaClass.simpleName}）：${e.message}")
                // 解释器建成时会连带持有委托，故先关解释器
                try {
                    interpreter?.close()
                } catch (t: Exception) {
                    Log.w(TAG, "[$modelFile] 释放半成品解释器失败：${t.message}")
                }
                // 解释器没建成，委托可能已单独创建，需单独释放，否则 native 资源泄漏
                if (interpreter == null) {
                    try {
                        delegate?.close()
                    } catch (t: Exception) {
                        Log.w(TAG, "[$modelFile] 释放半成品委托失败：${t.message}")
                    }
                }
                null
            }
        }

        /**
         * 以 **mmap 零拷贝**方式映射模型文件（TFLite 推荐做法）。
         *
         * 全项目只此一处，[ModelAssets] 自检也复用它 —— 避免出现多份已分叉的实现。
         *
         * @throws Exception 文件缺失或被压缩时抛出（调用方负责给出可操作提示）
         */
        fun mapModelFile(context: Context, path: String): MappedByteBuffer {
            context.assets.openFd(path).use { fd ->
                FileInputStream(fd.fileDescriptor).use { fis ->
                    return fis.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
        }

        /**
         * 模型管线自检：对每个模型跑一次**真实推理**，验证「加载 → 预处理 → 推理 → 读输出」整条链路可用。
         *
         * 用纯色合成图而非真实照片，目的是**不依赖任何外部输入、随时可复现**；
         * 因此结果本身没有业务含义 —— **它验证的是张量形状与耗时，不是识别精度**。
         *
         * 建议只在可调试包调用（GPU 初始化有百毫秒级开销，不宜拖慢正式包启动）。
         *
         * @return 是否全部通过（失败的模型不影响其他模型）
         */
        fun selfTest(context: Context, modelFiles: List<String>): Boolean {
            Log.i(TAG, "========== 推理管线自检开始（${modelFiles.size} 个模型）==========")
            var allPassed = true
            for (file in modelFiles) {
                val runner = load(context, file)
                if (runner == null) {
                    allPassed = false
                    continue
                }
                try {
                    val inSpec = runner.inputSpec
                    val outSpec = runner.outputSpec
                    if (!inSpec.canRunImageWith(outSpec)) {
                        Log.w(
                            TAG,
                            "  [$file] 非「图像进 / float 出」模型（输入=${inSpec} 输出=${outSpec}），" +
                                    "自检跳过（接入该功能时请直接调用 runTensors）"
                        )
                        continue
                    }

                    val probe = Bitmap.createBitmap(inSpec.imageWidth, inSpec.imageHeight, Bitmap.Config.ARGB_8888)
                    probe.eraseColor(Color.rgb(128, 128, 128))
                    try {
                        // 预热一次：首次推理含算子准备与内存分配，耗时不具代表性
                        runner.runImage(probe)
                        val output = runner.runImage(probe)

                        if (output == null) {
                            allPassed = false
                            Log.e(TAG, "  ❌ [$file] 推理返回空，详见上文异常")
                        } else {
                            var min = Float.MAX_VALUE
                            var max = -Float.MAX_VALUE
                            for (v in output) {
                                if (v < min) min = v
                                if (v > max) max = v
                            }
                            Log.i(
                                TAG,
                                "  ✅ [$file] 输入=${inSpec}  输出=${outSpec}（${output.size} 个值）" +
                                        "  取值范围=[${fmt(min)}, ${fmt(max)}]" +
                                        "  单次推理=${runner.lastInferenceMs}ms（平均 ${runner.avgInferenceMs}ms）" +
                                        "  计算单元=${runner.computeUnit}"
                            )
                        }
                    } finally {
                        if (!probe.isRecycled) probe.recycle()
                    }
                } catch (e: Exception) {
                    allPassed = false
                    Log.e(TAG, "  ❌ [$file] 自检异常：${e.message}", e)
                } finally {
                    runner.close()
                }
            }
            Log.i(
                TAG,
                "========== 推理管线自检结束：" +
                        "${if (allPassed) "全部通过" else "存在失败项，对应功能将降级运行"} =========="
            )
            return allPassed
        }

        private fun specOf(tensor: Tensor): TensorSpec =
            TensorSpec(tensor.shape().toList(), tensor.dataType(), tensor.numBytes())

        /** ITU-R BT.601 亮度加权，用于把彩色转灰度（1 通道模型）。 */
        private fun luma(r: Int, g: Int, b: Int): Int = (299 * r + 587 * g + 114 * b) / 1000

        private fun newDirectBuffer(bytes: Int): ByteBuffer {
            // 兜底：极端情况下 numBytes 可能为 0（动态形状模型），给 1 字节避免 allocateDirect(0) 抛异常
            val size = if (bytes > 0) bytes else 1
            return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
        }

        /**
         * 张量类型的中文可读名。
         *
         * 直接取枚举名转小写，而**不逐个列举成员** —— 不同 TFLite 版本的 `DataType`
         * 成员数量不一致（例如 FLOAT16 在部分版本不存在），逐个列举会导致换版本编译失败。
         */
        private fun typeLabel(type: DataType): String = type.name.lowercase(Locale.US)

        private fun fmt(value: Float): String = String.format(Locale.US, "%.4f", value)
    }
}
