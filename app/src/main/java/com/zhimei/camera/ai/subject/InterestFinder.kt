package com.zhimei.camera.ai.subject

import com.zhimei.camera.ai.composition.GeometryRules.SubjectBox
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 风景「看点」检测（2026-10-04）。
 *
 * ## 它解决什么（★ 老表反馈的根因修复）
 * 老表："我给他一个画面，他不能自动为我选取最好的那一部分。"
 * 真因：现有的 [SubjectDetector] 用的是 **selfie_multiclass_256x256** —— 这是一个
 * **人像**分割模型。画面里没有人（拍风景）时它的前景掩码基本为空 → 返回 null
 * → 整套取景引导（白点/圆圈/自动拉近）**压根不启动**。
 * 老表只能**手点**一下画面（手动圈选）才"喂"给相机一个主体 —— 这就是他说的
 * "需要我手点一下画面中的某一个地方，他才提示"。
 *
 * 本类补上这块能力：**没有人也能找到"画面里最值得拍的那一块"**。
 *
 * ## 为什么用"边缘能量"而不是再接一个模型
 * - 风景的"看点"在视觉上高度一致：**细节密集、明暗变化剧烈**的地方（建筑、树丛、
 *   山石、纹理）比**平坦**的地方（天空、水面、纯色草地）更抢眼。局部的边缘/对比度
 *   强度就是这条直觉最便宜、最稳的量化代理。
 * - 不引入新模型：省 APK 体积、省电、**离线可跑**、且是**纯函数**（可单测）。
 *   项目已有教训：模型越多，加载失败/算子不支持的面越大（selfie_segmenter 曾被
 *   自定义算子坑过一次，见 [SubjectDetector] 类注释）。
 * - 与"美学打分降级为规则"的既有决策一致。
 *
 * ## 算法
 * 1. 把画面切成 [grid]×[grid] 个格子，逐像素累加**梯度能量**（`|dx| + |dy|`）取均值
 *    → 得到一张粗粒度的"看点强度图"。
 * 2. 3×3 均值平滑（去掉单格尖刺，避免选到一颗孤立的噪点）。
 * 3. 从**峰值格**出发做连通区域生长（阈值 = 全局均值与峰值的中点），得到看点区域。
 * 4. 区域外扩一圈边界余量 → 归一化包围框。
 * 5. **置信度 = 峰值 / 全局均值**，低于 [minConfidence] 直接返回 null
 *    （画面本来就很平、或到处一样热闹 → 没有"最值得拍的那一块"，**什么都不做**）。
 *
 * ## 保守原则（项目铁律）
 * "给不出靠谱结果时什么都不做优于给个错的"：本类宁可返回 null（调用方据此不出引导、
 * 不下发变焦），也不要随便框一块让相机去拉近。
 *
 * ## 日志约定
 * 纯函数**不打日志**（会被每帧调用）。调用方在真正下发变焦时记里程碑日志。
 */
object InterestFinder {

    /** 网格边长（[grid]×[grid] 个格子）。12×12 对 640 宽的帧约每格 53px，够粗也够定位。 */
    const val GRID = 12

    /**
     * 置信度门槛（峰值格能量 / 全局平均能量）。
     *
     * ★ 这是"有没有明确看点"的判据：
     *   - 风景照（有建筑/树/山）通常能到 2~4 倍；
     *   - 纯色天空、平整墙面、糊成一片的画面只有 1.0~1.3 倍。
     *   取 1.5 是"明显高于平均"的保守门槛，宁可不出手。
     */
    const val MIN_CONFIDENCE = 1.5f

    /** 判定"整幅画面基本平坦"的梯度下限（低于它说明没有内容可言，直接放弃）。 */
    const val FLAT_EPS = 0.6f

    /**
     * ★★ 峰值格的**绝对**能量下限（2026-10-05 真机补上）。
     *
     * ### 为什么光有 [MIN_CONFIDENCE] 不够
     * 那个门槛是**比值**（峰值/全局均值），**尺度无关** —— 画面越糊、越没内容，
     * 均值越低，**一个稍微有结构的角落反而更容易把比值顶上去**。
     * 真机实测正是如此：对着近处糊墙，比值 **2.33**（远超 1.5），峰值却只有 15。
     *
     * ### ★ 取值 8 是**按真机数据**定的，不是拍脑袋
     * 最初我按仿真场景（园林 ~200、建筑 ~110）定了 25 —— 但那是**合成图**，
     * 结构远比真实照片锐利。真机实测两处实景：
     *
     * | 场景 | 峰值 | 均值 | 比值 |
     * | --- | --- | --- | --- |
     * | 近处糊墙 | 15 | 6 | 2.4 |
     * | 桌上杯子（暗光近景） | 11 | 5 | 2.4 |
     *
     * → **真实（且是暗光、偏软）画面的峰值只有 11~15**。若门槛定 25，
     *   **真风景会被一起拦掉 = 把功能悄悄关死**。那比"偶尔误判"严重得多。
     *
     * ### 所以这一道门槛的职责是"挡退化的画面"，不是"判断好不好看"
     * 8 的含义是"相邻像素平均差约 4 个灰阶"—— 镜头被挡住、纯色墙面、
     * 严重过曝这类**确实没有内容**的画面会低于它；任何**真实场景**都在它之上。
     * ★ "该不该取景"的真正判断在 [SmartFramer] 那边（安全闸 + 占比区间 + 保守门槛），
     *   本类只负责"有没有东西"，**不要把审美判断塞进这道门槛**。
     */
    const val MIN_PEAK_ENERGY = 8f

    /** 看点框外扩余量（占画面比例）：别贴着细节边缘切，留一点呼吸。 */
    const val BOX_PADDING = 0.06f

    /** 看点框最小边长（占画面比例）：再小就没法作为"主体"去构图了。 */
    const val MIN_BOX_FRACTION = 0.10f

    /**
     * ★★ 看点框最大边长（占画面比例，2026-10-05 真机补上）。
     *
     * 为什么必须有上限：能量图较均匀时（夜景、室内、大片纹理）连通区域会长得很大，
     * 真机实测拿到过 `[0.00,0.27,0.81,0.64]` 这种"半幅以上、还贴着左边缘"的框 ——
     * 那说明**整幅都挺热闹，挑不出"最值得拍的一块"**，而不是真的有一块大看点。
     *
     * 更糟的是它会让下游**彻底不敢动**：`SmartFramer` 的安全闸要求主体完整落在
     * 放大后的可见窗内，而任何窗都装不下一个贴着画面边缘的大框 → 一个候选档都过不了 →
     * 永远是 `IDLE`（"自动取景没反应"）。
     *
     * 取 0.5：既能保证给出的确实是一块"子区域"，又能让它在 z≈1.4~1.8 的窗里装得下
     * （需要 `0.5 + 2×0.02 ≤ 1/z` → z ≤ 1.85），从而留有真正动手的余地。
     */
    const val MAX_BOX_FRACTION = 0.50f

    /**
     * 连通生长的阈值比例：`阈值 = 全局均值 + (峰值 − 全局均值) × 该比例`。
     *
     * 0.6 比原来的 0.5（中点）更严 —— 只把"接近峰值"的格子算进看点区域，
     * 避免区域顺着"中等热闹"的格子蔓延成一大片（这是框过大的直接来源之一）。
     */
    const val GROWTH_RATIO = 0.6f

    /**
     * 看点强度的诊断数据（★ 2026-10-05 真机补上：**判不出看点时也要有数**）。
     *
     * 为什么需要：原来日志只在"找到看点"时打峰值/均值 —— 于是**被门槛拦下的那一半情况
     * 反而没有数据**，无法判断门槛（[MIN_CONFIDENCE] / [MIN_PEAK_ENERGY]）是偏松还是偏严，
     * 也就无法回答"这块风景是真没看点，还是门槛把它误拦了"。诊断必须覆盖**两种结果**。
     */
    data class Stats(val peakEnergy: Float, val meanEnergy: Float, val confidence: Float)

    /**
     * 只算看点强度统计，**不做任何门槛判断**（纯诊断用，调用方不打日志时别调它）。
     *
     * @return 输入非法时返回 null；画面完全平坦（均值 ≈ 0）时 [Stats.confidence] 为 0
     */
    fun energyStats(
        gray: IntArray,
        width: Int,
        height: Int,
        grid: Int = GRID
    ): Stats? {
        if (grid < 3) return null
        if (width < grid * 2 || height < grid * 2) return null
        if (gray.size < width * height) return null
        val energy = cellEnergies(gray, width, height, grid) ?: return null

        var sum = 0f
        var used = 0
        for (v in energy) {
            if (v >= 0f) {
                sum += v
                used++
            }
        }
        if (used == 0) return null
        val mean = sum / used
        val smoothed = smooth(energy, grid)
        var peak = 0f
        for (v in smoothed) if (v > peak) peak = v
        return Stats(peak, mean, if (mean > 0f) peak / mean else 0f)
    }

    /**
     * 一次看点检测的结果。
     *
     * @param box 归一化看点包围框（0~1）
     * @param confidence 峰值 / 全局均值；越大说明"看点越集中、越值得拍"
     * @param peakEnergy 峰值格的平均梯度（绝对值，用于区分"真有结构"与"糊成一片"）
     * @param meanEnergy 全图平均梯度
     */
    data class Interest(
        val box: SubjectBox,
        val confidence: Float,
        val peakEnergy: Float,
        val meanEnergy: Float
    )

    /**
     * 在灰度图上找"最值得拍的那一块"（纯函数）。
     *
     * @param gray 灰度数组（行主序，长度 ≥ width×height，取值 0~255）
     * @param width 灰度图宽
     * @param height 灰度图高
     * @param grid 网格边长（可注入以便测试）
     * @param minConfidence 置信度门槛（可注入以便测试）
     * @return 看点框与置信度；**画面太平时返回 null**（调用方据此什么都不做）
     */
    fun find(
        gray: IntArray,
        width: Int,
        height: Int,
        grid: Int = GRID,
        minConfidence: Float = MIN_CONFIDENCE
    ): Interest? {
        // ① 健壮性：尺寸太小或数组长度不足时直接放弃（不抛异常，调用方降级）
        if (grid < 3) return null
        if (width < grid * 2 || height < grid * 2) return null
        if (gray.size < width * height) return null

        val energy = cellEnergies(gray, width, height, grid) ?: return null

        // ② 全局均值（只看有像素的格子）
        var globalSum = 0f
        var used = 0
        for (v in energy) {
            if (v >= 0f) {
                globalSum += v
                used++
            }
        }
        if (used == 0) return null
        val globalMean = globalSum / used

        // ③ 整幅画面都平（纯色墙/严重过曝）→ 没有"看点"可言
        if (globalMean <= FLAT_EPS) return null

        // ④ 平滑（3×3 均值），去掉单格尖刺；负值代表"空格子"，不参与
        val smoothed = smooth(energy, grid)

        // ⑤ 找峰值格
        var peakIdx = -1
        var peak = -1f
        for (i in smoothed.indices) {
            if (smoothed[i] > peak) {
                peak = smoothed[i]
                peakIdx = i
            }
        }
        if (peakIdx < 0 || peak <= 0f) return null

        // ⑥ 置信度：峰值相对全局平均高出多少
        val confidence = peak / globalMean
        if (confidence < minConfidence) return null

        // ⑥b ★ 绝对能量门槛（2026-10-05 真机补上）：比值门槛是尺度无关的，
        //     画面越糊越容易"矮子里拔将军"（真机对着糊墙也通过了 1.5 倍）。
        //     这里再要求峰值格**绝对**够强，才算"真有东西可拍"。
        if (peak < MIN_PEAK_ENERGY) return null

        // ⑦ 从峰值格连通生长（阈值取"均值 → 峰值"之间的 [GROWTH_RATIO] 处，比中点更严）
        val threshold = globalMean + (peak - globalMean) * GROWTH_RATIO
        val region = growRegion(smoothed, grid, peakIdx, threshold)
        if (region.isEmpty()) return null

        // ⑧ 区域 → 归一化框（按格边界）
        var minCx = grid
        var minCy = grid
        var maxCx = -1
        var maxCy = -1
        for (idx in region) {
            val cx = idx % grid
            val cy = idx / grid
            if (cx < minCx) minCx = cx
            if (cx > maxCx) maxCx = cx
            if (cy < minCy) minCy = cy
            if (cy > maxCy) maxCy = cy
        }
        if (maxCx < 0) return null

        var left = minCx.toFloat() / grid - BOX_PADDING
        var top = minCy.toFloat() / grid - BOX_PADDING
        var right = (maxCx + 1).toFloat() / grid + BOX_PADDING
        var bottom = (maxCy + 1).toFloat() / grid + BOX_PADDING

        // ⑨ 夹到画面内，并保证最小尺寸（太小的框没法用来构图）
        left = left.coerceIn(0f, 1f)
        top = top.coerceIn(0f, 1f)
        right = right.coerceIn(0f, 1f)
        bottom = bottom.coerceIn(0f, 1f)
        if (right - left < MIN_BOX_FRACTION) {
            val grow = (MIN_BOX_FRACTION - (right - left)) / 2f
            left = (left - grow).coerceAtLeast(0f)
            right = (right + grow).coerceAtMost(1f)
        }
        if (bottom - top < MIN_BOX_FRACTION) {
            val grow = (MIN_BOX_FRACTION - (bottom - top)) / 2f
            top = (top - grow).coerceAtLeast(0f)
            bottom = (bottom + grow).coerceAtMost(1f)
        }

        // ⑩ ★★ 上限：看点框必须**确实是一块子区域**（2026-10-05 真机补上）。
        //    连通区域长得过大时（能量图均匀，如夜景/室内/大片纹理），以**峰值格**为中心
        //    裁到 [MAX_BOX_FRACTION]。为什么以峰值格而不是框中心裁：区域是**长歪的**
        //    （可能从左边缘蔓延到画面中部），按框中心裁会把真正的看点挤到边上；
        //    按峰值格裁才能保证"最有看点的那一格"留在框内。
        val pcx = (peakIdx % grid + 0.5f) / grid
        val pcy = (peakIdx / grid + 0.5f) / grid
        if (right - left > MAX_BOX_FRACTION) {
            left = (pcx - MAX_BOX_FRACTION / 2f).coerceIn(0f, 1f - MAX_BOX_FRACTION)
            right = left + MAX_BOX_FRACTION
        }
        if (bottom - top > MAX_BOX_FRACTION) {
            top = (pcy - MAX_BOX_FRACTION / 2f).coerceIn(0f, 1f - MAX_BOX_FRACTION)
            bottom = top + MAX_BOX_FRACTION
        }

        if (right <= left || bottom <= top) return null

        return Interest(SubjectBox(left, top, right, bottom), confidence, peak, globalMean)
    }

    /**
     * 逐格计算平均梯度能量（返回长度 grid² 的数组，**空格子为 -1**）。
     *
     * 对每个像素取右邻与下邻的亮度差（`|dx| + |dy|`）累加进所属格子。
     * 只遍历到 `width-1 / height-1`，保证邻居不越界。
     */
    fun cellEnergies(gray: IntArray, width: Int, height: Int, grid: Int): FloatArray? {
        if (grid < 1) return null
        if (width < 2 || height < 2) return null
        if (gray.size < width * height) return null

        val sum = FloatArray(grid * grid)
        val count = IntArray(grid * grid)

        for (y in 0 until height - 1) {
            val rowBase = y * width
            var cy = y * grid / height
            if (cy >= grid) cy = grid - 1
            val cellRowBase = cy * grid
            for (x in 0 until width - 1) {
                val i = rowBase + x
                val dx = abs(gray[i + 1] - gray[i])
                val dy = abs(gray[i + width] - gray[i])
                var cx = x * grid / width
                if (cx >= grid) cx = grid - 1
                val ci = cellRowBase + cx
                sum[ci] += (dx + dy).toFloat()
                count[ci]++
            }
        }

        val out = FloatArray(grid * grid)
        for (i in out.indices) {
            out[i] = if (count[i] > 0) sum[i] / count[i] else -1f
        }
        return out
    }

    /** 3×3 均值平滑（空格子（-1）不参与平均；周围全空则保持 -1）。 */
    private fun smooth(energy: FloatArray, grid: Int): FloatArray {
        val out = FloatArray(energy.size)
        for (cy in 0 until grid) {
            for (cx in 0 until grid) {
                var s = 0f
                var n = 0
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val nx = cx + dx
                        val ny = cy + dy
                        if (nx < 0 || ny < 0 || nx >= grid || ny >= grid) continue
                        val v = energy[ny * grid + nx]
                        if (v < 0f) continue
                        s += v
                        n++
                    }
                }
                out[cy * grid + cx] = if (n > 0) s / n else -1f
            }
        }
        return out
    }

    /** 从 [startIdx] 出发，把 ≥ [threshold] 的格子连通起来（8 邻域，BFS）。 */
    private fun growRegion(
        smoothed: FloatArray,
        grid: Int,
        startIdx: Int,
        threshold: Float
    ): List<Int> {
        val visited = BooleanArray(smoothed.size)
        val stack = IntArray(smoothed.size)
        var sp = 0
        stack[sp++] = startIdx
        visited[startIdx] = true
        val out = ArrayList<Int>(16)

        while (sp > 0) {
            val idx = stack[--sp]
            out.add(idx)
            val cx = idx % grid
            val cy = idx / grid
            for (dy in -1..1) {
                for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = cx + dx
                    val ny = cy + dy
                    if (nx < 0 || ny < 0 || nx >= grid || ny >= grid) continue
                    val ni = ny * grid + nx
                    if (visited[ni]) continue
                    val v = smoothed[ni]
                    if (v < 0f || v < threshold) continue
                    visited[ni] = true
                    stack[sp++] = ni
                }
            }
        }
        return out
    }

    /** 便于调用方复用：把归一化看点框裁到画面内（防止意外越界）。 */
    fun clampToFrame(box: SubjectBox): SubjectBox = SubjectBox(
        max(0f, min(1f, box.left)),
        max(0f, min(1f, box.top)),
        max(0f, min(1f, box.right)),
        max(0f, min(1f, box.bottom))
    )
}
