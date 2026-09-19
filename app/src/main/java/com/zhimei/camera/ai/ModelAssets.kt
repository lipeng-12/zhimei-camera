package com.zhimei.camera.ai

import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.Tensor
import java.io.FileInputStream
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * 模型资源清单与自检（M1-02）。
 *
 * ## 用途
 * 1. **运行时可观测**：启动时扫描 `assets/models/`，打印每个模型的体积、输入输出形状，
 *    让"模型到底有没有打进包里、能不能加载"一目了然，不必靠猜。
 * 2. **为后置模块铺路**：M1-03 的 `ModelRunner` 依赖这里产出的 [ModelInfo] 来决定输入张量尺寸。
 * 3. **早暴露打包问题**：见下方"资源压缩"说明。
 *
 * ## ★ 资源压缩坑（务必知晓）
 * `assets/openFd()` 要求资源**未被压缩**存放。而 AGP 默认会压缩 `.tflite`，
 * 此时 `openFd()` 会抛 `FileNotFoundException: ... probably compressed`，
 * 导致模型无法用 `mmap` 零拷贝加载。
 * 因此 `app/build.gradle.kts` 中必须声明：
 * ```kotlin
 * androidResources { noCompress += "tflite" }
 * ```
 * 本类在遇到该异常时会打出**可操作的提示**，而不是让人对着报错发呆。
 *
 * ## 日志级别
 * - `i`：扫描总览、单个模型加载成功（启动时一次性，不会刷屏）
 * - `d`：非 TFLite 文件跳过
 * - `w` / `e`：资源缺失、解析失败（含处理建议）
 */
object ModelAssets {

    private const val TAG = "ModelAssets"

    /** 模型资源目录（位于 `app/src/main/assets/` 下） */
    const val DIR = "models"

    /**
     * 单个模型的描述信息。
     *
     * @param name 文件名
     * @param sizeKb 体积（KB）
     * @param inputShapes 输入张量描述，形如 `1x224x224x3:float32`
     * @param outputShapes 输出张量描述
     * @param loadable 是否能被 TFLite 成功加载
     * @param error 加载失败原因（成功时为 null）
     */
    data class ModelInfo(
        val name: String,
        val sizeKb: Long,
        val inputShapes: List<String> = emptyList(),
        val outputShapes: List<String> = emptyList(),
        val loadable: Boolean = false,
        val error: String? = null
    )

    /**
     * 扫描并自检全部模型资源。
     *
     * 即使目录为空或某个模型损坏也不会抛异常——返回已成功解析的部分，
     * 让 App 能在"无模型"状态下继续以降级模式运行。
     */
    fun scan(context: Context): List<ModelInfo> {
        val startedAt = SystemClock.elapsedRealtime()
        val result = mutableListOf<ModelInfo>()

        val names: List<String> = try {
            context.assets.list(DIR)?.sorted() ?: emptyList()
        } catch (e: Exception) {
            Log.e(TAG, "读取 assets/$DIR 失败，模型自检跳过", e)
            return result
        }

        if (names.isEmpty()) {
            Log.w(TAG, "assets/$DIR 为空：涉及模型的 AI 功能将处于降级/模拟模式")
            return result
        }

        Log.i(TAG, "开始模型自检：发现 ${names.size} 个文件（${names.joinToString()}）")

        for (name in names) {
            val path = "$DIR/$name"
            val sizeKb = sizeOf(context, path)

            if (!name.endsWith(".tflite")) {
                Log.d(TAG, "  [$name] 非 .tflite，跳过解析（${sizeKb}KB）")
                result += ModelInfo(name = name, sizeKb = sizeKb)
                continue
            }

            result += inspect(context, name, path, sizeKb)
        }

        val okCount = result.count { it.loadable }
        val totalKb = result.sumOf { if (it.sizeKb > 0) it.sizeKb else 0L }
        Log.i(
            TAG,
            "模型自检完成：${result.size} 个文件，可加载 $okCount 个，" +
                    "合计约 ${totalKb}KB（APK 体积影响），耗时=${SystemClock.elapsedRealtime() - startedAt}ms"
        )
        if (okCount == 0) {
            Log.w(TAG, "没有任何模型可加载：请确认已放入 assets/$DIR 且已声明 noCompress \"tflite\"")
        }
        return result
    }

    /** 加载单个 .tflite 并读出输入/输出张量描述，随即释放解释器（此处只为自检，不做推理）。 */
    private fun inspect(context: Context, name: String, path: String, sizeKb: Long): ModelInfo {
        var interpreter: Interpreter? = null
        return try {
            val buffer = loadModelFile(context, path)
            interpreter = Interpreter(buffer, Interpreter.Options().setNumThreads(1))

            val inputShapes = (0 until interpreter.inputTensorCount)
                .map { describe(interpreter.getInputTensor(it)) }
            val outputShapes = (0 until interpreter.outputTensorCount)
                .map { describe(interpreter.getOutputTensor(it)) }

            Log.i(
                TAG,
                "  ✅ [$name] ${sizeKb}KB  输入=${inputShapes.joinToString(" | ")}  " +
                        "输出=${outputShapes.joinToString(" | ")}"
            )
            ModelInfo(name, sizeKb, inputShapes, outputShapes, loadable = true)
        } catch (e: Exception) {
            val hint = buildHint(e)
            Log.e(TAG, "  ❌ [$name] 加载失败：${e.message}$hint", e)
            ModelInfo(name, sizeKb, loadable = false, error = e.message)
        } finally {
            // 自检只需要形状信息，用完立即释放，避免占用内存
            try {
                interpreter?.close()
            } catch (e: Exception) {
                Log.w(TAG, "  [$name] 释放解释器失败：${e.message}")
            }
        }
    }

    /** 把常见异常翻译成**可操作的提示**，而不是让人对着报错发呆。 */
    private fun buildHint(e: Exception): String = when {
        e.message?.contains("compressed", ignoreCase = true) == true ->
            "  → 资源被压缩导致 openFd 不可用，请在 build.gradle.kts 加 androidResources { noCompress += \"tflite\" }"
        e.message?.contains("not found", ignoreCase = true) == true ->
            "  → 文件可能缺失或路径错误，请确认位于 assets/$DIR/ 下"
        else -> ""
    }

    /** 读取资源体积（KB）。优先用 openFd 精确取长度，失败则退化为流式读取。 */
    private fun sizeOf(context: Context, path: String): Long {
        try {
            context.assets.openFd(path).use { return it.length / 1024 }
        } catch (e: Exception) {
            Log.w(TAG, "  [$path] openFd 取体积失败（资源可能被压缩），改用流式读取：${e.message}")
        }
        return try {
            context.assets.open(path).use { it.readBytes().size.toLong() / 1024 }
        } catch (e: Exception) {
            Log.e(TAG, "  [$path] 读取体积失败：${e.message}")
            -1L
        }
    }

    /** 以 mmap 方式映射模型文件（零拷贝，TFLite 推荐做法）。 */
    private fun loadModelFile(context: Context, path: String): MappedByteBuffer {
        context.assets.openFd(path).use { fd ->
            FileInputStream(fd.fileDescriptor).use { fis ->
                return fis.channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    fd.startOffset,
                    fd.declaredLength
                )
            }
        }
    }

    /** 输出"形状:类型"，例如 `1x224x224x3:float32`。 */
    private fun describe(tensor: Tensor): String {
        val shape = tensor.shape().joinToString("x")
        return "$shape:${typeName(tensor.dataType())}"
    }

    private fun typeName(type: DataType): String = type.name.lowercase()
}
