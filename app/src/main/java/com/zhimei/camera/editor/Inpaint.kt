package com.zhimei.camera.editor

import kotlin.math.roundToInt

/**
 * 图像消除的 inpainting 填充（M6-07）。纯函数、无状态、不碰任何 Android 类。
 *
 * ## 做什么
 * 把掩码标记的区域（用户涂抹要消除的物体）用周围已知像素"填"掉。
 * 这是「AI 消除去物」的填充环节 —— 用户圈掉背景路人，这里负责把那个洞补成和周围背景一致。
 *
 * ## 算法：迭代距离加权扩散
 * 从掩码边界向内逐层扩散，每个待填充像素取「8 邻域里已知像素」的**距离加权平均**：
 * - 上下左右（距离² = 1）权重 1
 * - 对角（距离² = 2）权重 1/2
 * 每轮把所有「有已知邻居」的边界像素填掉并标记为已知，再进入下一轮 —— 直到填满或停滞。
 * 这等价于多源扩散：均匀背景区域效果自然；纹理区域会平滑成模糊色块（简单 inpainting 的固有边界）。
 *
 * ## 诚实的边界（重要，避免给用户错误预期）
 * 这是**简化版 inpainting**，不是深度学习修复：
 * - 均匀背景（天空/墙面/草地）上的小物体 → 效果尚可，基本看不出
 * - 复杂纹理 / 大面积物体 → 会留下「糊掉的色块」
 * 移动端离线要做到「自然不留明显痕迹」需要 PatchMatch / LaMa 这类重方案，属后续优化方向。
 *
 * ## 为什么只用 IntArray
 * `Bitmap`/`Color` 在 JVM 单测里是 stub（"not mocked"），这里用 `IntArray`（ARGB 像素）
 * + `BooleanArray`（掩码，true = 待填充），算法可被单测直接锁死。
 */
object Inpaint {

    /**
     * 对掩码区域做 inpainting 填充。
     *
     * @param src  源像素（ARGB，长度 = w×h），**不会被修改**
     * @param mask 掩码（长度 = w×h），`true` 表示该像素待消除/待填充
     * @return 填充后的新数组；掩码为空时等价于 [src] 的副本
     */
    fun inpaint(src: IntArray, mask: BooleanArray, w: Int, h: Int): IntArray {
        require(w > 0 && h > 0 && src.size == w * h && mask.size == w * h) {
            "尺寸非法：w=$w h=$h src=${src.size} mask=${mask.size}"
        }
        val out = src.copyOf()
        val known = BooleanArray(w * h) { i -> !mask[i] } // 已知 = 非掩码区域

        // 掩码为空 → 直接返回副本，不做任何处理
        if (known.all { it }) return out

        // 逐轮扩散：把「有已知邻居」的待填充像素填掉，直到填满或一轮内无进展
        var progress = true
        while (progress) {
            progress = false
            for (i in 0 until w * h) {
                if (known[i]) continue
                val filled = fillFromNeighbors(out, known, i, w, h)
                if (filled) progress = true
            }
        }

        // 死区兜底：极端情况下仍有未填充像素（如掩码延伸到图像边缘、无已知邻居），
        // 用全体已知像素的均值填掉，保证「消除后不再有原始内容残留」这一硬保证。
        var remaining = 0
        for (i in 0 until w * h) if (!known[i]) remaining++
        if (remaining > 0) {
            fillWithAverage(out, known)
        }
        return out
    }

    /**
     * 尝试用 8 邻域里「已知」像素的距离加权平均填充 [i]。
     * @return 是否成功填充（是否有已知邻居）
     */
    private fun fillFromNeighbors(out: IntArray, known: BooleanArray, i: Int, w: Int, h: Int): Boolean {
        val x = i % w
        val y = i / w
        var sr = 0.0
        var sg = 0.0
        var sb = 0.0
        var sa = 0.0
        var sw = 0.0

        for (dy in -1..1) {
            val ny = y + dy
            if (ny < 0 || ny >= h) continue
            val rowBase = ny * w
            for (dx in -1..1) {
                if (dx == 0 && dy == 0) continue
                val nx = x + dx
                if (nx < 0 || nx >= w) continue
                val ni = rowBase + nx
                if (!known[ni]) continue
                val wt = if (dx == 0 || dy == 0) 1.0 else 0.5 // 距离² 反比
                val c = out[ni]
                sa += ((c ushr 24) and 0xFF) * wt
                sr += ((c ushr 16) and 0xFF) * wt
                sg += ((c ushr 8) and 0xFF) * wt
                sb += (c and 0xFF) * wt
                sw += wt
            }
        }

        if (sw <= 0.0) return false
        val a = (sa / sw).roundToInt().coerceIn(0, 255)
        val r = (sr / sw).roundToInt().coerceIn(0, 255)
        val g = (sg / sw).roundToInt().coerceIn(0, 255)
        val b = (sb / sw).roundToInt().coerceIn(0, 255)
        out[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        known[i] = true
        return true
    }

    /** 用全体已知像素的均值填充所有仍未填充的像素（死区兜底）。 */
    private fun fillWithAverage(out: IntArray, known: BooleanArray) {
        var sa = 0L
        var sr = 0L
        var sg = 0L
        var sb = 0L
        var cnt = 0L
        for (i in out.indices) {
            if (!known[i]) continue
            val c = out[i]
            sa += (c ushr 24) and 0xFF
            sr += (c ushr 16) and 0xFF
            sg += (c ushr 8) and 0xFF
            sb += c and 0xFF
            cnt++
        }
        if (cnt == 0L) return // 全图都是掩码，无已知可参考，保持原样
        val avg = (((sa / cnt).toInt() shl 24) or ((sr / cnt).toInt() shl 16) or
                ((sg / cnt).toInt() shl 8) or (sb / cnt).toInt())
        for (i in out.indices) if (!known[i]) out[i] = avg
    }

    /**
     * 把掩码缩放到目标尺寸（**最近邻**采样）。
     *
     * 消除的账本掩码存在**显示图尺寸**（≤2048）上，保存时要**在原分辨率重做**同一套消除，
     * 因此需要把掩码从显示图尺寸缩放到原图尺寸（与「操作参数与分辨率无关」同一套约定，
     * 只是掩码是逐像素布尔，不能归一化，只能缩放）。
     *
     * @return 目标尺寸的掩码数组
     */
    fun scaleMask(mask: BooleanArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int): BooleanArray {
        require(srcW > 0 && srcH > 0 && dstW > 0 && dstH > 0 && mask.size == srcW * srcH) {
            "尺寸非法：src=${srcW}x${srcH} dst=${dstW}x${dstH} mask=${mask.size}"
        }
        val out = BooleanArray(dstW * dstH)
        for (y in 0 until dstH) {
            val sy = (y * srcH / dstH).coerceAtMost(srcH - 1)
            val rowBase = y * dstW
            val srcRowBase = sy * srcW
            for (x in 0 until dstW) {
                val sx = (x * srcW / dstW).coerceAtMost(srcW - 1)
                out[rowBase + x] = mask[srcRowBase + sx]
            }
        }
        return out
    }

    /**
     * 图像右转 90° 后，掩码跟着转（旧点 `(x,y)` → 新点 `(h-1-y, x)`）。
     * ★ 返回的新掩码尺寸为 `h × w`（宽高互换），调用方需用新尺寸解读。
     */
    fun rotateMaskCw(mask: BooleanArray, w: Int, h: Int): BooleanArray {
        require(w > 0 && h > 0 && mask.size == w * h) { "尺寸非法" }
        val out = BooleanArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            out[x * h + (h - 1 - y)] = mask[y * w + x]
        }
        return out
    }

    /** 图像左转 90° 后，掩码跟着转（旧点 `(x,y)` → 新点 `(y, w-1-x)`）。返回尺寸 `h × w`。 */
    fun rotateMaskCcw(mask: BooleanArray, w: Int, h: Int): BooleanArray {
        require(w > 0 && h > 0 && mask.size == w * h) { "尺寸非法" }
        val out = BooleanArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            out[(w - 1 - x) * h + y] = mask[y * w + x]
        }
        return out
    }

    /** 图像水平翻转后，掩码跟着镜像（旧点 `(x,y)` → 新点 `(w-1-x, y)`）。尺寸不变。 */
    fun flipMaskHorizontal(mask: BooleanArray, w: Int, h: Int): BooleanArray {
        require(w > 0 && h > 0 && mask.size == w * h) { "尺寸非法" }
        val out = BooleanArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            out[y * w + (w - 1 - x)] = mask[y * w + x]
        }
        return out
    }
}
