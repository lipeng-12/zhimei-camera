package com.zhimei.camera.beauty

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import kotlin.math.floor

/**
 * 美颜处理器 —— 大眼 / 磨皮 / 美白（M6-05 加入大眼）。
 *
 * ## 档位
 * 0=关闭，1=轻度，2=中度（规格要求 3 档，UI 用 `SeekBar max=2`）。
 *
 * ## 处理顺序
 * **大眼（变形）→ 磨皮 → 美白**。先塑形再修饰：变形会引入插值，
 * 放在后面会让磨皮去糊一层刚插过值的边缘。
 *
 * ## M6-04 改过什么（为什么原来是"糊成塑料 + 假白"）
 * 旧实现有两条"整张图一起动"的路径：
 * 1. 磨皮：全图按同一强度混合 → 背景、头发、眉毛、眼睛一起糊；
 * 2. 美白：在整张图上铺一层半透明白 → 高光撞到 255 变死白，暗部浮灰。
 *
 * 现在两条路径都**逐像素、按权重**处理（肤色 × 边缘），美白改走幂律提亮曲线。
 *
 * ## M6-05 加入大眼
 * 以两眼为圆心做**局部径向放大**（几何与强度映射见 [BigEyeWarp]）。
 * 眼位由分析帧给出、**归一化**传递，并有画幅一致性 / 眼位可信度 / 半径下限三重守卫 ——
 * 宁可不做，也不要在错误的位置鼓一个包。
 *
 * ## 内存
 * - 大眼：只读写"两个圆盘的并集"（缓冲区约为该区域 ×2），热循环零分配
 * - 磨皮：滚动行缓冲（`2r+1` 行原始像素），12MP 约 144KB
 * - 美白：按行条带（64 行），12MP 约 1MB
 *   ★ 旧实现为了铺那层白，专门建了一张**全尺寸**临时位图（12MP = 48MB）—— 已删除
 *
 * ## 线程与复用
 * 本类**无状态**，可在拍照线程直接调用；入参位图不会被修改（内部先 `copy` 一份）。
 *
 * ## 日志级别
 * - `i`：处理完成（档位、耗时、肤色覆盖率 / 变形像素数）—— 真机调参就看这些
 * - `d`：各阶段开始/完成（含区域、半径、放大倍数）
 * - `v`：跳过原因（档位为 0）
 * - `w`：被守卫拦下（画幅不一致 / 眼位不可信 / 半径过小 / 区域过小）、瘦脸未实现
 * - `e`：位图拷贝失败
 */
class BeautyProcessor {

    companion object {
        private const val TAG = "BeautyProcessor"

        /** 美白条带行数：4000 宽时约 1MB 缓冲 */
        private const val WHITEN_BAND_ROWS = 64

        /** 通道位移（A/R/G/B）。★ 提到伴生对象：热循环里不能每次新建数组 */
        private val CHANNEL_SHIFTS = intArrayOf(24, 16, 8, 0)
    }

    data class BeautySettings(
        val smoothLevel: Int = 0,   // 磨皮 0-2
        val whitenLevel: Int = 0,   // 美白 0-2
        val eyeLevel: Int = 0,      // 大眼 0-2（M6-05）
        val slimLevel: Int = 0      // 瘦脸 0-2（预留，尚未实现）
    ) {
        val isEnabled: Boolean
            get() = smoothLevel > 0 || whitenLevel > 0 || eyeLevel > 0 || slimLevel > 0
    }

    /**
     * 应用美颜效果到 Bitmap。
     *
     * 处理顺序：**大眼（变形）→ 磨皮 → 美白**。
     * 先塑形再修饰 —— 变形会引入插值，放在后面会让磨皮去糊一层刚插过值的边缘。
     *
     * @param original 原始照片（**不会被修改**）
     * @param settings 美颜参数
     * @param face 拍照时刻的面部几何（**归一化**，来自分析帧）；null 或不可信时只跳过"大眼"
     * @return 处理后的新位图；未启用任何档位时**原样返回入参**
     */
    fun applyBeauty(
        original: Bitmap,
        settings: BeautySettings,
        face: FaceGeometry? = null
    ): Bitmap {
        if (!settings.isEnabled) {
            Log.v(TAG, "美颜跳过: 各档位均为 0")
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

        // 1. 大眼：局部径向放大（几何变形，最先做）
        if (settings.eyeLevel > 0) {
            applyEyeWarp(result, settings.eyeLevel, face)
        }

        // 2. 磨皮：肤色加权 + 边缘保护的邻域平均
        if (settings.smoothLevel > 0) {
            applySmoothing(result, settings.smoothLevel)
        }

        // 3. 美白：肤色加权 + 幂律提亮的自然提亮
        if (settings.whitenLevel > 0) {
            applyWhitening(result, settings.whitenLevel)
        }

        // 4. 瘦脸：需要网格变形，当前为预留接口（仅有档位、不产生效果）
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
     * 大眼：以两眼为圆心做**局部径向放大**（几何见 [BigEyeWarp]）。
     *
     * ## 做法
     * 只读写"两个圆盘的并集"那一小块（而不是整图）：12MP 照片上人脸可能只占一角，
     * 全图扫一遍纯属浪费。把这一块读进缓冲区 → 逐像素**逆映射 + 双线性采样** → 写回。
     *
     * ## 两个关键点
     * 1. **采样永远从原始缓冲区读**（读 `src`、写 `out`，两个数组）。
     *    若边算边写同一个数组，已变形的内容会被反复采样，画面会"糊成一团"。
     * 2. **热循环里零分配** —— 采样点用复用的 `FloatArray(2)` 承接。
     *    逐像素新建临时数组在 12MP 上是千万次分配，会把 GC 打爆（LUT 烘焙时已踩过这个坑）。
     *
     * ## 三重守卫（宁可不做，也不要在错误的位置鼓一个包）
     * - 画幅一致性：分析帧与成片画幅不一致时，归一化坐标不再对应同一物理位置 → 跳过
     * - 眼睛可信度：间距占画面比例异常（误检/人脸太远）→ 跳过
     * - 半径下限：变形半径过小 → 跳过
     */
    private fun applyEyeWarp(bitmap: Bitmap, level: Int, face: FaceGeometry?) {
        val strength = BigEyeWarp.strengthFor(level)
        val s = BigEyeWarp.warpAmount(strength)
        if (s <= 0f) {
            Log.v(TAG, "大眼跳过: 档位=$level 对应力度为 0")
            return
        }
        if (face == null) {
            Log.w(TAG, "大眼跳过: 没有可用的面部几何（该帧未检测到人脸，或几何已过期）")
            return
        }

        val w = bitmap.width
        val h = bitmap.height
        if (!BigEyeWarp.aspectMatches(face.frameWidth, face.frameHeight, w, h)) {
            Log.w(
                TAG,
                "大眼跳过: 分析帧画幅(${face.frameWidth}x${face.frameHeight}) 与成片画幅(${w}x$h) 不一致，" +
                        "归一化眼位无法直接换算（宁可不做，也不要在错误位置变形）"
            )
            return
        }

        val aX = face.leftEyeX * w
        val aY = face.leftEyeY * h
        val bX = face.rightEyeX * w
        val bY = face.rightEyeY * h
        if (!BigEyeWarp.eyesPlausible(aX, aY, bX, bY, w, h)) {
            Log.w(TAG, "大眼跳过: 眼位不可信（左=$aX,$aY 右=$bX,$bY，画面 ${w}x$h）")
            return
        }

        val interocular = BigEyeWarp.interocularDistance(aX, aY, bX, bY)
        val radius = BigEyeWarp.radiusFor(interocular, strength)
        if (radius < BigEyeWarp.MIN_RADIUS_PX) {
            Log.w(TAG, "大眼跳过: 半径过小（${radius}px < ${BigEyeWarp.MIN_RADIUS_PX}）")
            return
        }

        val startedAt = SystemClock.elapsedRealtime()
        val rect = BigEyeWarp.affectedRect(aX, aY, bX, bY, radius, w, h)
        val rw = rect[2] - rect[0]
        val rh = rect[3] - rect[1]
        if (rw <= 2 || rh <= 2) {
            Log.w(TAG, "大眼跳过: 处理区过小（$rw x $rh）")
            return
        }

        Log.d(
            TAG,
            "大眼开始: 档位=$level, 力度=$strength, s=${"%.3f".format(s)}, " +
                    "中心放大=${"%.3f".format(BigEyeWarp.centerMagnification(s))}倍, " +
                    "半径=${"%.1f".format(radius)}px, 处理区=[${rect[0]},${rect[1]},${rect[2]},${rect[3]}]"
        )

        val bufferSize = rw * rh
        val src = IntArray(bufferSize)
        bitmap.getPixels(src, 0, rw, rect[0], rect[1], rw, rh)
        // 输出数组先复制一份：圆盘外的像素保持原样，不必逐个判断是否命中
        val out = src.copyOf()
        val sample = FloatArray(2)
        var touched = 0L

        for (y in 0 until rh) {
            val gy = rect[1] + y + 0.5f
            val rowBase = y * rw
            for (x in 0 until rw) {
                val gx = rect[0] + x + 0.5f
                // 两个圆盘互不重叠（见 BigEyeWarp.RADIUS_RATIO），所以命中其一即可
                val hit = BigEyeWarp.samplePointInto(gx, gy, aX, aY, radius, s, sample) ||
                        BigEyeWarp.samplePointInto(gx, gy, bX, bY, radius, s, sample)
                if (!hit) continue
                out[rowBase + x] = sampleBilinear(src, rw, rh, sample[0] - rect[0], sample[1] - rect[1])
                touched++
            }
        }

        bitmap.setPixels(out, 0, rw, rect[0], rect[1], rw, rh)
        Log.i(
            TAG,
            "大眼完成: 档位=$level, 变形像素=$touched/${bufferSize}, " +
                    "缓冲 ${bufferSize * 4 * 2 / 1024}KB, 耗时=${SystemClock.elapsedRealtime() - startedAt}ms"
        )
    }

    /**
     * 双线性采样（ARGB 逐通道插值）。
     *
     * 变形会落到非整数坐标上，必须插值 —— 用最近邻会出现明显的锯齿与"块状"眼睛。
     *
     * ★ **纹素中心约定**：像素 `i` 覆盖连续区间 `[i, i+1)`、中心在 `i+0.5`，
     * 所以把连续坐标转成纹素坐标要先减 `0.5`（`x0 = floor(fx - 0.5)`）。
     * 直接写 `floor(fx)` 会让每次采样偏半个像素 —— 肉眼几乎看不出，
     * 但会让"圆心处采样点恰好是圆心"这条性质失效，并在变形区边界多吸进约 1 像素的外部内容
     * （像素级验证脚本 `tools/verify-eye-warp.js` 就是这么把它抓出来的）。
     *
     * 采样点理论上一定落在缓冲区内（源半径 ≤ 输出半径），这里仍做夹取以兜住浮点误差。
     */
    private fun sampleBilinear(src: IntArray, w: Int, h: Int, fx: Float, fy: Float): Int {
        val tx0 = fx - 0.5f
        val ty0 = fy - 0.5f
        val x0 = floor(tx0).toInt().coerceIn(0, w - 1)
        val y0 = floor(ty0).toInt().coerceIn(0, h - 1)
        val x1 = (x0 + 1).coerceAtMost(w - 1)
        val y1 = (y0 + 1).coerceAtMost(h - 1)
        val tx = (tx0 - x0).coerceIn(0f, 1f)
        val ty = (ty0 - y0).coerceIn(0f, 1f)

        val p00 = src[y0 * w + x0]
        val p10 = src[y0 * w + x1]
        val p01 = src[y1 * w + x0]
        val p11 = src[y1 * w + x1]

        var result = 0
        for (shift in CHANNEL_SHIFTS) {
            val c00 = (p00 ushr shift) and 0xFF
            val c10 = (p10 ushr shift) and 0xFF
            val c01 = (p01 ushr shift) and 0xFF
            val c11 = (p11 ushr shift) and 0xFF
            val top = c00 + (c10 - c00) * tx
            val bottom = c01 + (c11 - c01) * tx
            val value = BeautyTone.clamp255(top + (bottom - top) * ty)
            result = result or (value shl shift)
        }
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
        if (settings.eyeLevel > 0) {
            parts.add("大眼${getLevelName(settings.eyeLevel)}")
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
