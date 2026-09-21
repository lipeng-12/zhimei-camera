package com.zhimei.camera.editor

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.zhimei.camera.filter.FilterProcessor
import com.zhimei.camera.filter.LutApplier
import com.zhimei.camera.filter.LutPresets
import com.zhimei.camera.filter.LutSampler
import com.zhimei.camera.params.ImageAdjuster
import com.zhimei.camera.params.ParameterManager

/**
 * 编辑页的**调色处理链**（M6-03）—— 全项目唯一实现，编辑页的预览与导出都走它。
 *
 * ## 为什么必须是"唯一一份"
 * 编辑页有两处渲染：屏幕上频繁刷新的**低分辨率预览**，和保存时的**原始分辨率重做**。
 * 如果两处各写一套"先调什么、后叠什么"，必然会出现细微分叉
 * （少做一步、顺序颠倒、强度口径不同），用户看到的就是
 * **"屏幕上是我调的样子，存下来却不一样"** —— 而这类问题用户自己无法补救。
 *
 * 所以这里只做一件事：拿到 [EditPlan.of] 算出的步骤，**逐条照做**，自己不写任何 if。
 * 判断只存在于 [EditPlan]（纯函数、有单测），于是"两处一致"从"约定"变成了**结构上的事实**。
 *
 * ## 复用的既有算法
 * - 色调：`params/ImageAdjuster`（拍照链路同一份）
 * - 滤镜矩阵：`filter/FilterProcessor`（拍照链路同一份）
 * - 滤镜 LUT：`filter/LutApplier` + `filter/LutPresets`（M5-04 同一份）
 * 本类不含任何新的像素算法，只负责"按计划串起来"。
 *
 * ## 内存约定（★ 容易出错）
 * - **不回收 [src]**：它归调用方所有。
 * - 中间产物逐级回收（`owned` 标记），只在确认是我们新分配的位图时才 `recycle`。
 * - LUT 烘焙是**就地修改**，所以执行前必须确保当前位图归我们所有。
 *
 * ## 日志级别
 * - `i`：调色完成（步骤数、尺寸、耗时）——真机判断"卡不卡"靠它
 * - `d`：开始调色（含计划与参数）、整段跳过
 * - `w`：LUT 生成失败（降级为只有矩阵）、需要复制位图才能就地烘焙
 */
object EditPipeline {

    private const val TAG = "EditPipeline"

    private val filterProcessor = FilterProcessor()

    /**
     * 按计划把调节与滤镜应用到 [src] 上。
     *
     * @return 处理后的位图。★ 参数全为默认时**原样返回 [src]**；
     *         其他情况下返回新位图（可能是中间产物之一），调用方需用同一性判断后再决定回收。
     */
    fun apply(src: Bitmap, adjustments: EditAdjustments, filter: EditFilter): Bitmap {
        val steps = EditPlan.of(adjustments, filter)
        if (steps.isEmpty()) {
            Log.d(TAG, "调色整段跳过: 调节项与滤镜均为默认值（省掉若干次整图拷贝）")
            return src
        }

        val adj = adjustments.clamped()
        val f = filter.clamped()
        val startedAt = SystemClock.elapsedRealtime()
        Log.d(
            TAG,
            "调色开始: 输入 ${src.width}x${src.height}, 计划=${steps.joinToString(" → ") { it.label }}, " +
                    "亮度=${adj.brightness}, 对比度=${adj.contrast}, 饱和度=${adj.saturation}, " +
                    "锐度=${adj.sharpness}, 滤镜=${f.type.displayName}(${(f.intensity * 100).toInt()}%)"
        )

        var cur = src
        /** 当前 [cur] 是否为我们新分配的位图（否则就是调用方的 [src]，绝不能回收、也不能就地改） */
        var owned = false

        for (step in steps) {
            when (step) {
                EditStep.TONE -> {
                    // 锐度传 0：锐化是单独一步（见 SHARPEN），避免同一次调用里重复做
                    val next = ImageAdjuster.apply(
                        cur, adj.saturation, adj.contrast,
                        ParameterManager.WhiteBalance.AUTO, 0, adj.brightness
                    )
                    if (next !== cur) {
                        if (owned) cur.recycle()
                        cur = next
                        owned = true
                    }
                }

                EditStep.SHARPEN -> {
                    val next = ImageAdjuster.apply(
                        cur, 0, 0, ParameterManager.WhiteBalance.AUTO, adj.sharpness, 0
                    )
                    if (next !== cur) {
                        if (owned) cur.recycle()
                        cur = next
                        owned = true
                    }
                }

                EditStep.FILTER_MATRIX -> {
                    val next = filterProcessor.applyFilter(cur, f.type, f.intensity)
                    if (next !== cur) {
                        if (owned) cur.recycle()
                        cur = next
                        owned = true
                    }
                }

                EditStep.FILTER_LUT -> {
                    // FILTER_MATRIX 总是先于本步执行（[EditPlan] 保证成对添加），
                    // 所以正常情况下这里 owned 一定是 true。万一不是，就地烘焙会污染调用方的位图。
                    if (!owned) {
                        Log.w(TAG, "LUT 就地烘焙前发现位图仍归调用方所有，先复制一份以避免污染")
                        val copy = cur.copy(Bitmap.Config.ARGB_8888, true)
                        if (copy != null) {
                            cur = copy
                            owned = true
                        }
                    }
                    if (!owned) {
                        Log.e(TAG, "位图复制失败，跳过 LUT 烘焙（仅保留矩阵效果）")
                    } else {
                        val lut = LutPresets.get(f.type)
                        if (lut == null) {
                            Log.w(TAG, "LUT 生成失败，仅保留矩阵效果: ${f.type.displayName}")
                        } else {
                            LutApplier.applyToBitmap(cur, lut, LutSampler.LUT_SIZE, f.intensity)
                        }
                    }
                }
            }
        }

        Log.i(
            TAG,
            "调色完成: ${src.width}x${src.height} → ${cur.width}x${cur.height}, " +
                    "步骤=${steps.size}, 耗时=${SystemClock.elapsedRealtime() - startedAt}ms"
        )
        return cur
    }
}
