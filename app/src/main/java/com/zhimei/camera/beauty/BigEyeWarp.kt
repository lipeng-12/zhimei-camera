package com.zhimei.camera.beauty

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 大眼：**局部径向放大**（俗称球面变形 / bulge warp）的纯几何与强度映射（M6-05）。
 *
 * ## 效果原理
 * 以每只眼睛为圆心画一个圆盘，把圆盘内的内容**朝圆心收缩采样** ——
 * 逆着看就是内容被"撑大"。圆盘边界处收缩系数恰好为 1（完全不动），
 * 所以变形区与周围**自然衔接、不留缝**，这是"自然不夸张"的关键。
 *
 * ## 为什么用"逆映射"而不是"把像素推出去"
 * 正向推（把源像素算到目标位置）会在目标图上留下**空洞**（没有被任何源像素覆盖的格子），
 * 表现为雪花噪点。所以一律用逆映射：**遍历目标像素，反查它该从源图哪里取样**。
 * 这是所有图像变形的通用做法。
 *
 * ## 径向收缩系数
 * 输出点半径占比 `t`（0=圆心，1=圆盘边界）处的采样点半径占比为
 * `g(t) = t · (1 − s(1−t)²)`。这个式子同时满足四件事：
 * | 性质 | 含义 |
 * |---|---|
 * | `g(0) = 0` | 圆心不动（图像中心不漂移） |
 * | `g(1) = 1` | 边界不动（与周围无缝衔接） |
 * | `g(t) < t`（0<t<1） | 采样点更靠内 ⇒ 内容被放大 |
 * | `g` 严格单调递增（s<1） | 不会折叠 ⇒ 不会镜像出鬼影 |
 *
 * 中心放大率 = `1/(1−s)`：`s=0.15` → 1.18 倍，`s=0.30` → 1.43 倍。
 *
 * ## 与 Android 无关
 * 全是浮点运算，不碰 `Bitmap`。这样"会不会折叠""方向是不是反了""边界是否不动"
 * 全都能用 JVM 单测钉死 —— 变形算法一旦写反，画面上只会表现为"眼睛变小或脸扭曲"，
 * 靠肉眼在真机上判断代价极高。
 */
object BigEyeWarp {

    /** 变形量上限：s=0.30 → 中心放大率约 1.43 倍（已经相当明显） */
    const val MAX_WARP = 0.30f

    /**
     * 变形半径相对"双眼间距"的比例。
     *
     * 取 0.45：两个圆盘的直径各为 0.9×间距，**互不重叠**（最近处仍留 0.1×间距），
     * 因此可以逐个独立处理、不会互相干扰。半径再大就会盖到鼻梁上。
     */
    const val RADIUS_RATIO = 0.45f

    /** 半径下限（像素）：眼睛太小说明是误检或人脸太远，变形只会变成一块色斑 */
    const val MIN_RADIUS_PX = 6f

    /** 双眼间距的可信范围（占画面宽度的比例）：太小=误检，太大=不可能是同一张脸 */
    private const val MIN_INTEROCULAR_RATIO = 0.01f
    private const val MAX_INTEROCULAR_RATIO = 0.60f

    /** 分析帧与拍照图的画幅比例容差，超过即认为"归一化坐标不可直接换算" */
    const val ASPECT_TOLERANCE = 0.02f

    /**
     * 档位（0/1/2）→ 力度（0 / 0.5 / 1）。
     *
     * ★ 档位 1 就是验收标准里的 **"力度 50%"**：中心放大率约 1.18 倍 ——
     * 能看出眼睛变大，但离"外星人"还差得远。
     */
    fun strengthFor(level: Int): Float = when (level) {
        1 -> 0.5f
        2 -> 1f
        else -> 0f
    }

    /** 力度 → 变形量 s（0..[MAX_WARP]）。 */
    fun warpAmount(strength: Float): Float = MAX_WARP * strength.coerceIn(0f, 1f)

    /** 中心放大率（= `1/(1−s)`）：`s=0.15` → 1.18，`s=0.30` → 1.43。 */
    fun centerMagnification(s: Float): Float =
        if (s <= 0f) 1f else 1f / (1f - s.coerceAtMost(0.9f))

    /**
     * 径向收缩系数 `1 − s(1−t)²`。
     * - `t=0`（圆心）→ `1−s`（**放大最强**）
     * - `t=1`（边界）→ `1`（**完全不动**）
     * - 对 `t` 单调递增，且 `s<1` 时恒为正（不会出现负半径导致翻转）
     *
     * ★ 刻意写成不含除法：写成 `g(t)/t` 会在圆心处变成 `0/0`。
     */
    fun radialFactor(t: Float, s: Float): Float {
        val tc = t.coerceIn(0f, 1f)
        val d = 1f - tc
        return 1f - s * d * d
    }

    /** 逆映射后的**采样半径占比**（= `t × radialFactor`），即源点比输出点更靠内。 */
    fun radialSource(t: Float, s: Float): Float {
        val tc = t.coerceIn(0f, 1f)
        return tc * radialFactor(tc, s)
    }

    /** 变形半径（像素）。力度为 0 或间距非法时返回 0（表示不处理）。 */
    fun radiusFor(interocularPx: Float, strength: Float): Float {
        if (strength <= 0f || interocularPx <= 0f) return 0f
        return interocularPx * RADIUS_RATIO
    }

    /** 双眼间距（像素）。传归一化坐标时请先乘上图像尺寸。 */
    fun interocularDistance(aX: Float, aY: Float, bX: Float, bY: Float): Float =
        hypot(bX - aX, bY - aY)

    /**
     * 逆映射（**无分配版**）：把输出点 `(gx, gy)` 在圆盘内的采样点写进 [out]（长度 ≥2）。
     *
     * @return 是否命中圆盘；`false` 表示该点不受本次变形影响
     *
     * ★ 用出参而不是返回数组：这个函数在逐像素循环里调用，
     * 千万次临时数组会把 GC 打爆（本项目在 LUT 烘焙时已踩过）。
     * 同时它也是"映射公式的唯一出处" —— 单测与像素级脚本都对着它验。
     */
    fun samplePointInto(
        gx: Float, gy: Float,
        cx: Float, cy: Float,
        radius: Float,
        s: Float,
        out: FloatArray
    ): Boolean {
        if (radius <= 0f) return false
        val dx = gx - cx
        val dy = gy - cy
        val dist = sqrt(dx * dx + dy * dy)
        if (dist >= radius) return false
        val f = radialFactor(dist / radius, s)
        out[0] = cx + dx * f
        out[1] = cy + dy * f
        return true
    }

    /**
     * 需要读写的矩形 `[left, top, right, bottom)`：把两个圆盘并起来并夹进图像内。
     *
     * 只读写这一块（而不是整图），是为了让内存与处理量跟"脸占多大"成正比 ——
     * 12MP 照片上人脸可能只占一角，全图扫一遍纯属浪费。
     */
    fun affectedRect(
        aX: Float, aY: Float,
        bX: Float, bY: Float,
        radius: Float,
        width: Int,
        height: Int
    ): IntArray {
        val l = max(0f, min(aX, bX) - radius)
        val t = max(0f, min(aY, bY) - radius)
        val r = min(width.toFloat(), max(aX, bX) + radius)
        val b = min(height.toFloat(), max(aY, bY) + radius)
        return intArrayOf(
            l.toInt(),
            t.toInt(),
            ceil(r).toInt().coerceIn(0, width),
            ceil(b).toInt().coerceIn(0, height)
        )
    }

    /** 眼睛位置是否可信（像素坐标）。不可信就整段跳过，宁可不做也不要在别的部位鼓一个包。 */
    fun eyesPlausible(
        aX: Float, aY: Float,
        bX: Float, bY: Float,
        width: Int,
        height: Int
    ): Boolean {
        if (width <= 0 || height <= 0) return false
        if (aX < 0f || bX < 0f || aY < 0f || bY < 0f) return false
        if (aX > width || bX > width || aY > height || bY > height) return false
        val d = interocularDistance(aX, aY, bX, bY)
        val ratio = d / width
        return ratio in MIN_INTEROCULAR_RATIO..MAX_INTEROCULAR_RATIO
    }

    /**
     * 分析帧与拍照图的**画幅比例**是否一致到"归一化坐标可以直接换算"。
     *
     * ★ 这是本项目最容易埋雷的一处：分析帧（如 640×480）与成片（如 4000×3000）是两次独立输出，
     * 归一化坐标只在**两者画幅相同**时才指向同一物理位置。
     * 画幅不同（例如分析是 16:9、成片是 4:3）时，直接把归一化点乘上成片尺寸会落到**错误的位置**——
     * 变形就会鼓在鼻子或脸颊上，而且这种错很难从画面上判断原因。
     * 所以不一致时**直接跳过**（宁可不做），并留日志。
     */
    fun aspectMatches(analysisWidth: Int, analysisHeight: Int, photoWidth: Int, photoHeight: Int): Boolean {
        if (analysisWidth <= 0 || analysisHeight <= 0 || photoWidth <= 0 || photoHeight <= 0) return false
        val a = analysisWidth.toFloat() / analysisHeight
        val p = photoWidth.toFloat() / photoHeight
        return abs(a - p) / p <= ASPECT_TOLERANCE
    }
}

/**
 * 拍照时刻可用的面部几何（M6-05）：眼位用**归一化坐标**（0~1），
 * 外加分析帧的尺寸（用于画幅一致性判定）。
 *
 * ★ 用归一化坐标而不是像素，正是为了跨分辨率传递：分析帧与成片尺寸差几十倍，
 * 存像素值就必须做换算、而且换算一旦出错就是"变形落在错误位置"。
 * （上一轮 `lastFaceBounds` 存像素 Rect 的做法已经删掉了，这里不再走老路。）
 */
data class FaceGeometry(
    val leftEyeX: Float,
    val leftEyeY: Float,
    val rightEyeX: Float,
    val rightEyeY: Float,
    val frameWidth: Int,
    val frameHeight: Int
)
