package com.zhimei.camera.editor

import kotlin.math.abs
import kotlin.math.max

/**
 * 智能裁剪建议框（M6-06）—— 纯函数，无状态、不碰任何 Android 类。
 *
 * ## 它解决什么
 * 照片里主体常常偏在一边（人在画面左侧、猫在右下角），用户要自己盯着找、反复拖框。
 * 这里把"主体在哪"（[com.zhimei.camera.ai.subject.SubjectDetector] 给出的前景包围框，M2-02）
 * 换算成"建议的裁剪框"：**把主体框进来、四周留一点呼吸空间、尽量居中、不越界**。
 * 用户拿到的是一个已经落在主体上的框，只需要微调。
 *
 * ## 为什么单独抽成纯函数
 * 这类"算个框"的逻辑最容易在边界上出错（主体贴边、主体是细长条、图是极端比例），
 * 而且错了以后表现很含糊 —— 只是"框得不太对"，很难看出是哪一步算错的。
 * 抽成纯函数后每条规则都能被单测直接锁死（见 `SmartCropTest`）。
 * 另外**不依赖 `android.graphics.Rect`**：JVM 单测里 Android 类是 stub（"not mocked"），
 * 那样几何算法就没法测了。全部用 `Float` + 自有数据类 [CropBox] 表达。
 *
 * ## 算法（在**像素**空间算，最后转回归一化）
 * 1. 目标比例 `r`：锁定了比例就用它；自由模式用主体自身的宽高比（竖长主体 → 竖构图），
 *    并**吸附**到相近的标准比例（1:1 / 4:3 / 3:4 / 16:9 / 9:16），免得产出 1.03:1 这种怪比例。
 * 2. 尺寸：让主体占裁剪框的 `1 - 2×margin`（即四周各留 margin），再按比例补齐另一边。
 * 3. 上限：不超过"原图里能容纳的同比例最大矩形"（否则一放大就顶出边界）。
 * 4. 位置：先按主体中心居中，再夹回图内 —— 主体贴边时框会贴住边界站住，
 *    此时主体**不在框正中但仍在框内**，这正是我们想要的（宁可偏，也要框住）。
 *
 * ## 不做建议的几种情况（返回 null，调用方保持原框）
 * - 图像尺寸非法 / 主体框为空；
 * - 主体**过小**（<[MIN_SUBJECT_AREA] 面积）：多半是误检或噪点；
 * - 主体**过大**（>[MAX_SUBJECT_AREA] 面积）：分割模型把整张图都当成了人，这是模型的已知失效模式；
 * - **算出的框装不下主体**：锁定比例与主体形状差太远（如横长主体配 9:16 竖构图）。
 *   给一个"明明没框住主体"的建议框比不给更糟 —— 用户得先发现不对，再手动删掉它；
 * - 算出的框比 [EditorGeometry.MIN_SIZE] 还窄：细长主体强行框会得到一个"刀条"，
 *   与其给个没法用的框，不如什么都不做（安全降级）。
 */
object SmartCrop {

    /** 主体四周留白：主体占裁剪框边长的 `1 - 2×margin`。0.16 → 四周各 16%。 */
    const val DEFAULT_MARGIN = 0.16f

    /** 主体面积占比低于此值 → 视为误检/噪点，不建议 */
    const val MIN_SUBJECT_AREA = 0.005f

    /** 主体面积占比高于此值 → 视为分割失效（整图当主体），不建议 */
    const val MAX_SUBJECT_AREA = 0.92f

    /** 自由模式的比例吸附容差（相对误差 12%） */
    const val SNAP_TOLERANCE = 0.12f

    /** 自由模式下允许的极端比例边界（避免产出 1:10 这种没法看的构图） */
    const val MIN_FREE_RATIO = 0.5f
    const val MAX_FREE_RATIO = 2f

    /** 常见标准比例。自由模式下主体形状接近其中之一时直接吸附过去。 */
    val SNAP_RATIOS = floatArrayOf(1f, 4f / 3f, 3f / 4f, 16f / 9f, 9f / 16f)

    /**
     * 把任意宽高比吸附到最接近的标准比例；都不够接近时夹到 [MIN_FREE_RATIO]~[MAX_FREE_RATIO]。
     *
     * @param raw 原始像素宽高比（宽/高）
     */
    fun snapRatio(raw: Float, tolerance: Float = SNAP_TOLERANCE): Float {
        if (raw.isNaN() || raw <= 0f || raw > 1e6f) return 1f
        for (s in SNAP_RATIOS) {
            if (abs(raw - s) / s <= tolerance) return s
        }
        return raw.coerceIn(MIN_FREE_RATIO, MAX_FREE_RATIO)
    }

    /**
     * 由主体框算出建议裁剪框（归一化）。
     *
     * @param subject 主体包围框（归一化，来自分割掩码）
     * @param ratio   目标**像素**宽高比；`null` 或 ≤0 表示自由（跟随主体形状）
     * @param imgW    当前图像像素宽
     * @param imgH    当前图像像素高
     * @param margin  四周留白比例（占裁剪框边长）
     * @return 建议裁剪框（归一化，已保证在 `0..1` 内且边长 ≥ [EditorGeometry.MIN_SIZE]）；
     *         不建议时返回 `null`
     */
    fun suggest(
        subject: CropBox,
        ratio: Float?,
        imgW: Int,
        imgH: Int,
        margin: Float = DEFAULT_MARGIN
    ): CropBox? {
        if (imgW <= 0 || imgH <= 0) return null
        if (subject.width <= 0f || subject.height <= 0f) return null

        // 主体框必须落在图内（掩码算出来的框理论上一定在，但上游一旦改动就可能越界）
        val sLeft = subject.left.coerceIn(0f, 1f)
        val sTop = subject.top.coerceIn(0f, 1f)
        val sRight = subject.right.coerceIn(0f, 1f)
        val sBottom = subject.bottom.coerceIn(0f, 1f)
        if (sRight - sLeft <= 0f || sBottom - sTop <= 0f) return null

        val sw = (sRight - sLeft) * imgW
        val sh = (sBottom - sTop) * imgH
        if (sw < 1f || sh < 1f) return null

        val area = (sRight - sLeft) * (sBottom - sTop)
        if (area < MIN_SUBJECT_AREA || area > MAX_SUBJECT_AREA) return null

        val r = if (ratio != null && ratio > 0f && ratio.isFinite()) ratio else snapRatio(sw / sh)
        if (r <= 0f || !r.isFinite()) return null

        val m = margin.coerceIn(0f, 0.45f)
        val span = 1f - 2f * m
        // 主体要占 span，故两边各补一半留白；比例不同的一边由 r 补齐
        var w = max(sw / span, (sh / span) * r)
        var h = w / r

        // 上限：原图里能容纳的同比例最大矩形（比例比图更"宽"就铺满宽，否则铺满高）
        val capW = if (r >= imgW.toFloat() / imgH.toFloat()) imgW.toFloat() else imgH.toFloat() * r
        val capH = capW / r
        if (w > capW) {
            w = capW
            h = capH
        }
        if (h > capH) {
            h = capH
            w = h * r
        }
        if (w < 1f || h < 1f) return null

        // ★ 装不下主体就**不给建议**：锁定比例与主体形状差太远时（比如"横着的主体配 9:16 竖构图"），
        //   上面那步上限会把框压缩到装不下主体。此时若照常返回，用户会看到一个"明明没框住主体"的框，
        //   比什么都不做更糟 —— 他得先发现不对，再手动删掉这个错误的建议。
        if (w + 0.5f < sw || h + 0.5f < sh) return null

        // 太窄的框（细长主体 + 大边距）给出去也没法用，安全降级
        if (w / imgW < EditorGeometry.MIN_SIZE || h / imgH < EditorGeometry.MIN_SIZE) return null

        val cx = (sLeft + sRight) / 2f * imgW
        val cy = (sTop + sBottom) / 2f * imgH
        val l = (cx - w / 2f).coerceIn(0f, imgW - w)
        val t = (cy - h / 2f).coerceIn(0f, imgH - h)

        return EditorGeometry.clampBox(
            l / imgW,
            t / imgH,
            (l + w) / imgW,
            (t + h) / imgH
        )
    }

    /**
     * [box] 是否完整包含 [target]（用于验证"建议框确实框住了主体"）。
     *
     * @param eps 浮点容差 —— 归一化坐标经过像素往返换算后会带上 1e-7 量级的误差，
     *            精确比较会把"刚好贴边"误判成不包含。
     */
    fun covers(box: CropBox, target: CropBox, eps: Float = 1e-4f): Boolean =
        box.left <= target.left + eps && box.top <= target.top + eps &&
                box.right >= target.right - eps && box.bottom >= target.bottom - eps
}
