package com.zhimei.camera.editor

/**
 * EXIF 方向标记 → 编辑页方向账本（M7-03）。
 *
 * ## 为什么相册导入必须处理它
 * 本 App 拍摄的照片在保存前**已经把旋转烘焙进像素**（`FrameConverter` 里做过矫正），
 * 相册里那些照片没有 EXIF 方向问题。
 *
 * 但**从系统相册选来的照片不一样**：微信保存的、其他相机拍的、从电脑拷进手机的，
 * 很可能是"**像素是躺着的 + EXIF 里标了 6（需顺时针转 90°）**"。
 * 不读这个标记，竖拍照片进编辑页就是**横躺着**的，而且用户会认为"是这个 App 把我的图转坏了"。
 *
 * ## 8 个取值是什么
 * EXIF 规范里 `Orientation` 有 8 个合法值，恰好也是**二面体群 D4 的 8 个元素** ——
 * 与编辑页的 [Orientation]（`(quarterTurns, mirrored)`）一一对应，所以这里只是一张**查表**。
 *
 * | EXIF | 含义 | 编辑页账本 |
 * |---|---|---|
 * | 1 | 正常 | `(0, false)` |
 * | 2 | 水平镜像 | `(0, true)` |
 * | 3 | 旋转 180° | `(2, false)` |
 * | 4 | 垂直镜像 | `(2, true)` |
 * | 5 | 主对角线转置 | `(3, true)` |
 * | 6 | 顺时针 90° | `(1, false)` |
 * | 7 | 副对角线转置 | `(1, true)` |
 * | 8 | 逆时针 90° | `(3, false)` |
 *
 * ## 纯函数
 * 只有整数运算，不碰任何 Android 类 —— 因此这 8 条映射可以被单测逐个钉死
 * （包括用**另一套独立的点映射实现**对照验证，见 `ExifOrientationTest`）。
 */
object ExifOrientation {

    /** EXIF 的 8 个合法取值的规范名（供日志使用）。 */
    fun name(exifValue: Int): String = when (exifValue) {
        1 -> "正常"
        2 -> "水平镜像"
        3 -> "旋转180°"
        4 -> "垂直镜像"
        5 -> "主对角线转置"
        6 -> "顺时针90°"
        7 -> "副对角线转置"
        8 -> "逆时针90°"
        else -> "未知($exifValue)"
    }

    /**
     * 把 EXIF 方向值翻译成编辑页的方向账本。
     *
     * 非法/缺失的值（0、9、负数等）一律当作"正常" —— 与其猜一个方向把图转错，
     * 不如不动（这与项目里"给不出靠谱结果时什么都不做"的原则一致）。
     */
    fun fromExif(exifValue: Int): Orientation = when (exifValue) {
        2 -> Orientation(0, true)
        3 -> Orientation(2, false)
        4 -> Orientation(2, true)
        5 -> Orientation(3, true)
        6 -> Orientation(1, false)
        7 -> Orientation(1, true)
        8 -> Orientation(3, false)
        else -> Orientation.IDENTITY   // 1 = 正常；其余非法值也按正常处理
    }

    /** 这个 EXIF 值是否要求我们动一下（值 1 与非法值都不用）。 */
    fun needsTransform(exifValue: Int): Boolean = fromExif(exifValue) != Orientation.IDENTITY
}
