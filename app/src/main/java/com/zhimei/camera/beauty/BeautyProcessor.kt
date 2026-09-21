package com.zhimei.camera.beauty

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.Log

/**
 * 美颜处理器 —— 磨皮 / 美白（M6-04 质量重做）。
 *
 * ## 档位
 * 0=关闭，1=轻度，2=中度（规格要求 3 档，UI 用 `SeekBar max=2`）。
 *
 * ## M6-04 改了什么（以及为什么）
 * 旧实现有两条"整张图一起动"的路径，观感就是验收标准点名的 **"糊成塑料 / 假白"**：
 * 1. 磨皮：全图按同一强度混合 → 背景、头发、眉毛、眼睛一起糊；
 * 2. 美白：在整张图上铺一层半透明白 → 高光撞到 255 变死白，暗部浮灰。
 *
 * 现在两条路径都改为**逐像素、按权重**处理：
 * - 磨皮权重 = 档位强度 × [BeautyMask.skinWeight]（只动肤色）× [BeautyMask.edgeGuard]（边缘少动）
 * - 美白权重 = 档位强度 × 肤色权重，且提亮走**幂律曲线**（两端不动、中间提亮、亮部少提）
 *
 * 结果是：皮肤变柔和均匀，而头发丝、睫毛、唇线、衣服纹理**原样保留** —— 这就是"有质感"。
 *
 * ## 内存（"修内存债"）
 * - 磨皮：**滚动行缓冲**（`2r+1` 行原始像素），12MP 图约 144KB，不再是 96MB。
 * - 美白：**按行条带**处理（默认 64 行缓冲，12MP 约 1MB）。
 *   ★ 旧实现为了铺那层白，专门建了一张**全尺寸**临时位图（4000×3000 = 48MB）——
 *   纯粹为了填一个纯色，代价却是一整张 12MP 位图。现在这条路彻底没有了。
 *
 * ## 线程与复用
 * 本类**无状态**，可在拍照线程直接调用；入参位图不会被修改（内部先 `copy` 一份）。
 *
 * ## 日志级别
 * - `i`：处理完成（档位、耗时、肤色覆盖率）—— 真机调参就看这条
 * - `d`：各阶段开始/完成（含区域与半径）
 * - `v`：跳过原因
 * - `w`：区域过小、瘦脸未实现
 */
class BeautyProcessor {

    companion object {
        private const val TAG = "BeautyProcessor"

        /** 美白条带行数：4000 宽时约 1MB 缓冲 */
        private const val WHITEN_BAND_ROWS = 64
    }

    data class BeautySettings(
        val smoothLevel: Int = 0,   // 磨皮 0-2
        val whitenLevel: Int = 0,   // 美白 0-2
        val slimLevel: Int = 0      // 瘦脸 0-2
    ) {
        val isEnabled: Boolean get() = smoothLevel > 0 || whitenLevel > 0 || slimLevel > 0
    }

    /**
     * 应用美颜效果到 Bitmap。
     *
     * @param original 原始照片（**不会被修改**）
     * @param settings 美颜参数
     * @return 处理后的新位图；未启用任何档位时**原样返回入参**
     */
    fun applyBeauty(
        original: Bitmap,
        settings: BeautySettings
    ): Bitmap {
        if (!settings.isEnabled) {
            Log.v(TAG, "美颜跳过: 磨皮/美白/瘦脸均为 0 档")
            return original
        }

        val startedAt = SystemClock.elapsedRealtime()
        Log.d(
            TAG,
            "开始美颜: 输入 ${original.width}x${original.height}, " +
                    "参数=${getSettingsDescription(settings)}"
        )

        val result = original.copy(Bitmap.Config.ARGB_8888, true)
        if (result == null) {
            Log.e(TAG, "美颜失败: 位图拷贝返回 null（可能内存不足），返回原图")
            return original
        }

        // 1. 磨皮：肤色加权 + 边缘保护的邻域平均
        if (settings.smoothLevel > 0) {
            applySmoothing(result, settings.smoothLevel)
        }

        // 2. 美白：肤色加权 + 幂律提亮的自然提亮
        if (settings.whitenLevel > 0) {
            applyWhitening(result, settings.whitenLevel)
        }

        // 3. 瘦脸：需要网格变形，当前为预留接口（仅有档位、不产生效果）
        if (settings.slimLevel > 0) {
            Log.w(TAG, "瘦脸未生效: 档位=${settings.slimLevel}，需要网格变形算法（当前为预留接口）")
        }

        Log.i(
            TAG,
            "美颜完成: 输出 ${result.width}x${result.height} (${result.byteCount / 1024}KB), " +
                    "参数=${getSettingsDescription(settings)}, " +
                    "总耗时=${SystemClock.elapsedRealtime() - startedAt}ms"
        )
        return result
    }

    /**
     * 磨皮：对**肤色**像素做邻域平均，再按档位强度混合回原图。
     *
     * ## ★ 内存策略（T11 修复 → M6-04 保留）
     * 旧实现一次性把整图读进 `IntArray` 又 `copyOf()` 一份副本：
     * 4000×3000 需要 48MB × 2 = **约 96MB**，低内存机型连拍时极易 OOM。
     * 现为**滚动行缓冲**：只保留"上下各 r 行"共 `2r+1` 行的**原始**像素，
     * 逐行计算、逐行写回（r=4、宽 4000 时约 144KB）。
     *
     * ## 为什么只留原始行就够
     * 写回自上而下进行，所有读取都来自窗口中的原始像素，每行一旦写回就不再作为输入，
     * 因此不会把"已模糊的结果"再拿去模糊。
     *
     * ## ★ 权重（M6-04 质量）
     * `混合系数 = 档位强度 × 肤色权重 × 边缘保护`。任一为 0 就完全不动该像素：
     * - 非肤色（背景/头发/衣服）→ 保持原样，背景不再发灰；
     * - 强边缘（眼睛/睫毛/唇线/发丝）→ 保持原样，五官不糊。
     * 两个权重都是**连续**的（梯形衰减），所以不会在皮肤与背景之间留下一条硬边。
     */
    private fun applySmoothing(bitmap: Bitmap, level: Int) {
        val strength = BeautyTone.smoothing(level)
        val radius = strength.radius
        if (radius <= 0 || strength.blend <= 0f) {
            Log.v(TAG, "磨皮跳过: 档位=$level 对应半径/强度为 0")
            return
        }

        val width = bitmap.width
        val height = bitmap.height
        val rowCount = 2 * radius + 1

        // 四周留出 radius，避免取样越界（边界像素保持原样）
        val startX = radius
        val endX = width - radius
        val startY = radius
        val endY = height - radius

        if (startX >= endX || startY >= endY) {
            Log.w(TAG, "磨皮跳过: 位图过小无法卷积（${width}x$height, 半径=$radius）")
            return
        }

        val startedAt = SystemClock.elapsedRealtime()
        val newBufferKb = rowCount.toLong() * width * 4 / 1024
        val oldBufferKb = width.toLong() * height * 4 * 2 / 1024
        Log.d(
            TAG,
            "磨皮开始: 档位=$level, 半径=$radius, 基础混合=${strength.blend}, " +
                    "处理区=[$startX,$startY,$endX,$endY], 位图=${width}x$height"
        )
        Log.i(
            TAG,
            "磨皮内存优化生效: 滚动窗口 $rowCount 行约 ${newBufferKb}KB" +
                    "（整图方案需 ${oldBufferKb}KB）"
        )

        // 滚动窗口：图像行 i 的原始像素存放在槽位 (i % rowCount)
        val window = IntArray(rowCount * width)
        val outRow = IntArray(width)

        // 载入初始窗口：覆盖处理首行所需的 [startY-radius, startY+radius]。
        // ★ 槽位必须与主循环的取址规则**完全一致**：图像行 R 存于槽位 (R % rowCount)。
        //   若按 0,1,2… 顺序填槽，只有 (startY-radius) 恰好整除 rowCount 时才碰巧正确，
        //   其余情况会读到错位的行，画面出现串行/错乱。
        for (imageRow in (startY - radius)..(startY + radius)) {
            val slot = imageRow % rowCount
            bitmap.getPixels(window, slot * width, width, 0, imageRow, width, 1)
        }
        Log.v(TAG, "滚动窗口已载入: 行范围=[${startY - radius}, ${startY + radius}], 槽位数=$rowCount")

        val tapCount = rowCount * rowCount
        val baseBlend = strength.blend

        for (y in startY until endY) {
            val origSlot = (y % rowCount) * width
            // 输出行先整体复制原始行，这样边界列与未生效的像素自然保持原样
            System.arraycopy(window, origSlot, outRow, 0, width)

            for (x in startX until endX) {
                var r = 0
                var g = 0
                var b = 0

                // 纵向遍历窗口内的 2r+1 行，槽位从 (y-radius) 起逐行递增并回绕
                var slot = (y - radius) % rowCount
                for (i in 0 until rowCount) {
                    var idx = slot * width + x - radius
                    for (j in 0 until rowCount) {
                        val pixel = window[idx]
                        r += Color.red(pixel)
                        g += Color.green(pixel)
                        b += Color.blue(pixel)
                        idx++
                    }
                    slot++
                    if (slot == rowCount) slot = 0
                }

                val origPixel = window[origSlot + x]
                val or = Color.red(origPixel)
                val og = Color.green(origPixel)
                val ob = Color.blue(origPixel)

                // ★ 非肤色直接跳过（背景/头发/衣服不做任何改动）
                val skin = BeautyMask.skinWeight(or, og, ob)
                if (skin > 0f) {
                    val blurR = r / tapCount
                    val blurG = g / tapCount
                    val blurB = b / tapCount

                    // ★ 边缘保护：原图与模糊图亮度差越大越像五官/发丝，越少动
                    val guard = BeautyMask.edgeGuard(
                        BeautyMask.luma(or, og, ob),
                        BeautyMask.luma(blurR, blurG, blurB)
                    )
                    val blend = baseBlend * skin * guard
                    if (blend > 0f) {
                        val keep = 1f - blend
                        val finalR = BeautyTone.clamp255(or * keep + blurR * blend)
                        val finalG = BeautyTone.clamp255(og * keep + blurG * blend)
                        val finalB = BeautyTone.clamp255(ob * keep + blurB * blend)
                        outRow[x] = Color.argb(Color.alpha(origPixel), finalR, finalG, finalB)
                    }
                }
            }

            // 写回本行（未达权重的像素仍是原值）
            bitmap.setPixels(outRow, 0, width, 0, y, width, 1)

            // 滑动窗口：补入下一行原始像素。
            // 下一行尚未被写回（写回自上而下进行），因此取到的仍是原始数据。
            val nextRow = y + radius + 1
            if (nextRow < height) {
                bitmap.getPixels(window, (nextRow % rowCount) * width, width, 0, nextRow, width, 1)
            }
        }

        Log.d(
            TAG,
            "磨皮完成: ${width}x$height, 档位=$level, " +
                    "耗时=${SystemClock.elapsedRealtime() - startedAt}ms"
        )
    }

    /**
     * 美白：对**肤色**像素做自然提亮。
     *
     * ## 为什么不用"铺一层半透明白"
     * 那样做会让高光撞到 255 变成死白、暗部浮成灰雾 —— 即"假白"。
     * 改用幂律曲线（见 [BeautyTone.whitenLut]）：两端不动、中间提亮、亮部少提。
     *
     * ## 内存
     * **按行条带**处理（[WHITEN_BAND_ROWS] 行一块）。提亮本身是逐像素运算、不需要邻域，
     * 所以条带比滚动窗口更简单；关键是**不再需要那张全尺寸的白色临时位图（12MP 约 48MB）**。
     *
     * ## 日志
     * 顺带统计"肤色像素占比"：真机上若这个值接近 0，说明肤色判定没命中（白平衡偏色的图常见），
     * 一眼就能看出"美白为什么没效果"。
     */
    private fun applyWhitening(bitmap: Bitmap, level: Int) {
        val strength = BeautyTone.whitenStrength(level)
        if (strength <= 0f) {
            Log.v(TAG, "美白跳过: 档位=$level")
            return
        }

        val gamma = BeautyTone.whitenGamma(strength)
        val lut = BeautyTone.whitenLut(gamma)
        val chromaKeep = BeautyTone.chromaKeep(strength)

        val startedAt = SystemClock.elapsedRealtime()
        val w = bitmap.width
        val h = bitmap.height
        val rows = WHITEN_BAND_ROWS.coerceIn(1, maxOf(h, 1))
        val buffer = IntArray(w * rows)

        Log.d(
            TAG,
            "美白开始: 档位=$level, 强度=$strength, γ=${"%.3f".format(gamma)}, " +
                    "保色=${"%.2f".format(chromaKeep)}, 条带=${rows}行（缓冲 ${buffer.size * 4 / 1024}KB）"
        )

        var skinPixels = 0L
        var y = 0
        var bands = 0
        while (y < h) {
            val n = minOf(rows, h - y)
            val count = w * n
            bitmap.getPixels(buffer, 0, w, 0, y, w, n)

            for (i in 0 until count) {
                val p = buffer[i]
                val pr = (p shr 16) and 0xFF
                val pg = (p shr 8) and 0xFF
                val pb = p and 0xFF
                val skin = BeautyMask.skinWeight(pr, pg, pb)
                if (skin <= 0f) continue
                skinPixels++
                // 肤色越强提亮越多；非纯肤色区域按权重过渡，避免肤色/非肤色之间出现硬边
                val eff = strength * skin
                if (eff <= 0f) continue
                buffer[i] = if (eff >= 1f) {
                    BeautyTone.whitenPixel(p, lut, chromaKeep)
                } else {
                    // 部分强度：在"原图"与"全强度结果"之间插值（保持过渡连续）
                    val full = BeautyTone.whitenPixel(p, lut, chromaKeep)
                    blendPixel(p, full, eff)
                }
            }

            bitmap.setPixels(buffer, 0, w, 0, y, w, n)
            y += n
            bands++
        }

        val total = w.toLong() * h
        Log.i(
            TAG,
            "美白完成: ${w}x$h（${bands} 条带）, 档位=$level, " +
                    "肤色像素占比=${"%.1f".format(skinPixels * 100.0 / total)}%, " +
                    "耗时=${SystemClock.elapsedRealtime() - startedAt}ms"
        )
    }

    /** 按 `t`(0~1) 在 [from] 与 [to] 之间逐通道插值（用于肤色边缘的平滑过渡）。 */
    private fun blendPixel(from: Int, to: Int, t: Float): Int {
        val keep = 1f - t
        val a = (from ushr 24) and 0xFF
        val r = BeautyTone.clamp255(((from shr 16) and 0xFF) * keep + ((to shr 16) and 0xFF) * t)
        val g = BeautyTone.clamp255(((from shr 8) and 0xFF) * keep + ((to shr 8) and 0xFF) * t)
        val b = BeautyTone.clamp255((from and 0xFF) * keep + (to and 0xFF) * t)
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** 美颜设置的文字描述。 */
    fun getSettingsDescription(settings: BeautySettings): String {
        if (!settings.isEnabled) return "美颜关闭"

        val parts = mutableListOf<String>()
        if (settings.smoothLevel > 0) {
            parts.add("磨皮${getLevelName(settings.smoothLevel)}")
        }
        if (settings.whitenLevel > 0) {
            parts.add("美白${getLevelName(settings.whitenLevel)}")
        }
        if (settings.slimLevel > 0) {
            parts.add("瘦脸${getLevelName(settings.slimLevel)}")
        }
        return parts.joinToString("、")
    }

    private fun getLevelName(level: Int): String = when (level) {
        1 -> "轻度"
        2 -> "中度"
        else -> ""
    }
}
