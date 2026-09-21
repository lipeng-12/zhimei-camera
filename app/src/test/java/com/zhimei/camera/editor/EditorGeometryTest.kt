package com.zhimei.camera.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 裁剪几何的纯函数单测（M6-02）。
 *
 * ## 为什么这批测试必须存在
 * 裁剪框要同时被三处使用：屏幕上的遮罩、手指拖动、**保存时的原分辨率重做**。
 * 只要边界处理差一点，表现就是"框能拖出画布"、"拖到边角后框突然跳走"、"存出来的区域和看到的不是一块"。
 * 这些都不是靠读代码能看出来的（本项目已多次验证"读代码觉得对"不可靠），
 * 所以每个边界条件都用具体数值钉死。
 *
 * 另外 [reshapeTests] 里的"点映射外包"用**另一套写法**独立算了一遍旋转结果，
 * 作为对照基准 —— 两边算法不同但结论必须一致。
 */
class EditorGeometryTest {

    private val eps = 1e-5f

    private fun assertBox(expected: CropBox, actual: CropBox, msg: String = "") {
        assertEquals("$msg left", expected.left, actual.left, eps)
        assertEquals("$msg top", expected.top, actual.top, eps)
        assertEquals("$msg right", expected.right, actual.right, eps)
        assertEquals("$msg bottom", expected.bottom, actual.bottom, eps)
    }

    // ===================== 基础约束 =====================

    @Test
    fun `合法框_原样通过`() {
        val box = CropBox(0.2f, 0.3f, 0.7f, 0.9f)
        assertBox(box, EditorGeometry.clampBox(0.2f, 0.3f, 0.7f, 0.9f))
    }

    @Test
    fun `超出画布_夹回0到1`() {
        assertBox(CropBox(0f, 0f, 0.2f, 0.2f), EditorGeometry.clampBox(-0.5f, -0.5f, 0.2f, 0.2f))
        assertBox(CropBox(0.8f, 0.8f, 1f, 1f), EditorGeometry.clampBox(0.8f, 0.8f, 1.5f, 1.5f))
    }

    @Test
    fun `太小_撑到最小边长`() {
        val box = EditorGeometry.clampBox(0.5f, 0.5f, 0.52f, 0.52f)
        assertBox(CropBox(0.5f, 0.5f, 0.58f, 0.58f), box)
        // ★ 必须带容差：浮点下 0.5f+0.08f=0.57999998，再减回 0.5f 得到的宽是 0.07999998，
        // 比 MIN_SIZE(0.079999998) 小 1.5e-8 —— 这是 IEEE-754 舍入，不是逻辑错。
        // 直接写 `width >= MIN_SIZE` 会失败，且失败原因极难看出（差值只有 1e-8）。
        assertTrue("宽 ${box.width} 小于最小边长 ${EditorGeometry.MIN_SIZE}", box.width >= MIN_SIZE_WITH_TOLERANCE)
        assertTrue("高 ${box.height} 小于最小边长 ${EditorGeometry.MIN_SIZE}", box.height >= MIN_SIZE_WITH_TOLERANCE)
    }

    /** 最小边长的比较容差：只需容忍浮点舍入，量级远小于任何可见差异。 */
    private val MIN_SIZE_WITH_TOLERANCE = EditorGeometry.MIN_SIZE - 1e-6f

    @Test
    fun `贴着右下角又太小时_改为向左上收而不是越界`() {
        val box = EditorGeometry.clampBox(0.95f, 0.95f, 1f, 1f)
        assertBox(CropBox(0.92f, 0.92f, 1f, 1f), box)
    }

    @Test
    fun `任意乱输入_宽高永远不小于最小边长且不出界`() {
        val values = listOf(-1f, 0f, 0.05f, 0.5f, 0.95f, 1f, 2f)
        for (l in values) for (t in values) for (r in values) for (b in values) {
            val box = EditorGeometry.clampBox(l, t, r, b)
            assertTrue("l=$l t=$t r=$r b=$b → $box 出界", box.left >= 0f && box.right <= 1f)
            assertTrue("l=$l t=$t r=$r b=$b → $box 出界", box.top >= 0f && box.bottom <= 1f)
            assertTrue("l=$l t=$t r=$r b=$b → $box 宽太小", box.width >= EditorGeometry.MIN_SIZE - eps)
            assertTrue("l=$l t=$t r=$r b=$b → $box 高太小", box.height >= EditorGeometry.MIN_SIZE - eps)
        }
    }

    // ===================== 平移 =====================

    @Test
    fun `平移_位置变尺寸不变`() {
        val box = CropBox(0.2f, 0.3f, 0.6f, 0.7f)
        val moved = EditorGeometry.moveBox(box, 0.1f, -0.1f)
        assertBox(CropBox(0.3f, 0.2f, 0.7f, 0.6f), moved)
        assertEquals(box.width, moved.width, eps)
        assertEquals(box.height, moved.height, eps)
    }

    @Test
    fun `平移_贴边界即停且尺寸不变`() {
        val box = CropBox(0.2f, 0.3f, 0.6f, 0.7f)
        // 往左上拉爆
        assertBox(CropBox(0f, 0f, 0.4f, 0.4f), EditorGeometry.moveBox(box, -5f, -5f))
        // 往右下拉爆
        assertBox(CropBox(0.6f, 0.6f, 1f, 1f), EditorGeometry.moveBox(box, 5f, 5f))
    }

    @Test
    fun `平移_整图无处可移`() {
        assertBox(CropBox.FULL, EditorGeometry.moveBox(CropBox.FULL, 0.3f, 0.3f))
    }

    // ===================== 自由缩放 =====================

    @Test
    fun `拖右下角_只动右下`() {
        val box = CropBox(0.2f, 0.2f, 0.8f, 0.8f)
        assertBox(
            CropBox(0.2f, 0.2f, 0.9f, 0.9f),
            EditorGeometry.resizeBox(box, EditorGeometry.HANDLE_BOTTOM_RIGHT, 0.9f, 0.9f)
        )
    }

    @Test
    fun `拖左上角_只动左上`() {
        val box = CropBox(0.2f, 0.2f, 0.8f, 0.8f)
        assertBox(
            CropBox(0.1f, 0.1f, 0.8f, 0.8f),
            EditorGeometry.resizeBox(box, EditorGeometry.HANDLE_TOP_LEFT, 0.1f, 0.1f)
        )
    }

    @Test
    fun `拖过对角_被最小尺寸挡住不翻转`() {
        val box = CropBox(0.2f, 0.2f, 0.8f, 0.8f)
        val resized = EditorGeometry.resizeBox(box, EditorGeometry.HANDLE_BOTTOM_RIGHT, 0.05f, 0.05f)
        assertBox(CropBox(0.2f, 0.2f, 0.28f, 0.28f), resized)
        assertTrue(resized.width > 0f && resized.height > 0f)
    }

    @Test
    fun `拖出画布_夹到边界`() {
        val box = CropBox(0.2f, 0.2f, 0.8f, 0.8f)
        assertBox(
            CropBox(0.2f, 0.2f, 1f, 1f),
            EditorGeometry.resizeBox(box, EditorGeometry.HANDLE_BOTTOM_RIGHT, 1.5f, 1.5f)
        )
        assertBox(
            CropBox(0f, 0f, 0.8f, 0.8f),
            EditorGeometry.resizeBox(box, EditorGeometry.HANDLE_TOP_LEFT, -1f, -1f)
        )
    }

    @Test
    fun `非角把手_原样返回`() {
        val box = CropBox(0.2f, 0.2f, 0.8f, 0.8f)
        assertBox(box, EditorGeometry.resizeBox(box, EditorGeometry.HANDLE_INSIDE, 0.1f, 0.1f))
        assertBox(box, EditorGeometry.resizeBox(box, EditorGeometry.HANDLE_NONE, 0.1f, 0.1f))
    }

    // ===================== 锁定比例缩放 =====================

    @Test
    fun `锁定1比1_拖出来的框像素宽高相等`() {
        val imgW = 4000
        val imgH = 3000
        val drags = listOf(0.5f to 0.9f, 0.9f to 0.3f, 1f to 1f, 0.3f to 0.3f)
        for ((u, v) in drags) {
            val box = EditorGeometry.resizeBox(
                CropBox.FULL, EditorGeometry.HANDLE_BOTTOM_RIGHT, u, v,
                EditorGeometry.MIN_SIZE, 1f, imgW, imgH
            )
            val pxW = box.width * imgW
            val pxH = box.height * imgH
            assertEquals("拖到 ($u,$v) → $box 像素不是正方形 ($pxW x $pxH)", pxW, pxH, 0.5f)
        }
    }

    @Test
    fun `锁定比例_仍然不出界且不小于最小尺寸`() {
        val imgW = 4000
        val imgH = 3000
        val ratios = listOf(1f, 4f / 3f, 3f / 4f, 16f / 9f)
        val handles = listOf(
            EditorGeometry.HANDLE_TOP_LEFT, EditorGeometry.HANDLE_TOP_RIGHT,
            EditorGeometry.HANDLE_BOTTOM_LEFT, EditorGeometry.HANDLE_BOTTOM_RIGHT
        )
        for (ratio in ratios) for (handle in handles) {
            for (u in listOf(-0.5f, 0.3f, 0.7f, 1.5f)) for (v in listOf(-0.5f, 0.3f, 0.7f, 1.5f)) {
                val box = EditorGeometry.resizeBox(
                    CropBox.FULL, handle, u, v, EditorGeometry.MIN_SIZE, ratio, imgW, imgH
                )
                assertTrue(
                    "ratio=$ratio handle=$handle ($u,$v) → $box 出界",
                    box.left >= -eps && box.top >= -eps && box.right <= 1f + eps && box.bottom <= 1f + eps
                )
                assertTrue(
                    "ratio=$ratio handle=$handle ($u,$v) → $box 宽太小",
                    box.width >= EditorGeometry.MIN_SIZE - eps
                )
                assertTrue(
                    "ratio=$ratio handle=$handle ($u,$v) → $box 高太小",
                    box.height >= EditorGeometry.MIN_SIZE - eps
                )
                val pxRatio = (box.width * imgW) / (box.height * imgH)
                assertEquals("ratio=$ratio handle=$handle ($u,$v) → $box 比例漂了", ratio, pxRatio, 0.02f)
            }
        }
    }

    @Test
    fun `锁定比例_原图比例不适用时窗口取小值`() {
        // 4:3 的原图里挑 16:9 —— 归一化宽高比 rn>1，应取满宽、压高度
        val box = EditorGeometry.ratioBox(16f / 9f, 4000, 3000)
        assertBox(CropBox(0f, 0.125f, 1f, 0.875f), box)
    }

    // ===================== 比例预设 =====================

    @Test
    fun `比例预设_居中且像素比正确`() {
        val cases = listOf(
            Triple(4000, 3000, 1f),
            Triple(4000, 3000, 16f / 9f),
            Triple(4000, 3000, 3f / 4f),
            Triple(3000, 4000, 1f),
            Triple(1080, 1920, 4f / 3f)
        )
        for ((w, h, ratio) in cases) {
            val box = EditorGeometry.ratioBox(ratio, w, h)
            val px = (box.width * w) / (box.height * h)
            assertEquals("$w x $h 目标比 $ratio → $box", ratio, px, 0.01f)
            assertEquals("$box 未居中", box.left, 1f - box.right, eps)
            assertEquals("$box 未居中", box.top, 1f - box.bottom, eps)
        }
    }

    @Test
    fun `比例预设_至少有一边顶满`() {
        val box = EditorGeometry.ratioBox(1f, 4000, 3000)
        assertTrue(
            "应有一边顶满（取最大可用区域）: $box",
            Math.abs(box.width - 1f) < eps || Math.abs(box.height - 1f) < eps
        )
    }

    @Test
    fun `比例非法_退回整图`() {
        assertBox(CropBox.FULL, EditorGeometry.ratioBox(0f, 4000, 3000))
        assertBox(CropBox.FULL, EditorGeometry.ratioBox(1f, 0, 3000))
    }

    // ===================== 命中判定 =====================

    @Test
    fun `命中判定_四角与内部`() {
        val box = CropBox(0.2f, 0.2f, 0.8f, 0.8f)
        val r = 0.05f
        assertEquals(
            EditorGeometry.HANDLE_TOP_LEFT,
            EditorGeometry.hitTest(box, 0.21f, 0.21f, r)
        )
        assertEquals(
            EditorGeometry.HANDLE_TOP_RIGHT,
            EditorGeometry.hitTest(box, 0.79f, 0.19f, r)
        )
        assertEquals(
            EditorGeometry.HANDLE_BOTTOM_LEFT,
            EditorGeometry.hitTest(box, 0.18f, 0.82f, r)
        )
        assertEquals(
            EditorGeometry.HANDLE_BOTTOM_RIGHT,
            EditorGeometry.hitTest(box, 0.82f, 0.79f, r)
        )
        assertEquals(EditorGeometry.HANDLE_INSIDE, EditorGeometry.hitTest(box, 0.5f, 0.5f, r))
    }

    @Test
    fun `命中判定_远处不响应`() {
        val box = CropBox(0.2f, 0.2f, 0.8f, 0.8f)
        assertEquals(EditorGeometry.HANDLE_NONE, EditorGeometry.hitTest(box, 0.02f, 0.02f, 0.05f))
        assertEquals(EditorGeometry.HANDLE_NONE, EditorGeometry.hitTest(box, 0.5f, 0.02f, 0.05f))
    }

    @Test
    fun `命中判定_角优先于内部`() {
        // 角落区域同时满足"靠近两条边"和"在框内"，必须给出角 —— 否则贴着角拖会变成整体平移
        val box = CropBox(0.2f, 0.2f, 0.8f, 0.8f)
        assertEquals(
            EditorGeometry.HANDLE_TOP_LEFT,
            EditorGeometry.hitTest(box, 0.205f, 0.205f, 0.05f)
        )
    }

    // ===================== 显示矩形 / 像素矩形 =====================

    @Test
    fun `显示矩形_横图上下留白`() {
        assertEquals(
            intArrayOf(0, 555, 1080, 810).toList(),
            EditorGeometry.fitCenterRect(1080, 1920, 4000, 3000).toList()
        )
    }

    @Test
    fun `显示矩形_竖图左右留白`() {
        assertEquals(
            intArrayOf(0, 240, 1080, 1440).toList(),
            EditorGeometry.fitCenterRect(1080, 1920, 3000, 4000).toList()
        )
    }

    @Test
    fun `显示矩形_尺寸非法时全零`() {
        assertEquals(
            intArrayOf(0, 0, 0, 0).toList(),
            EditorGeometry.fitCenterRect(0, 100, 4000, 3000).toList()
        )
        assertEquals(
            intArrayOf(0, 0, 0, 0).toList(),
            EditorGeometry.fitCenterRect(100, 100, 0, 3000).toList()
        )
    }

    @Test
    fun `像素矩形_整图与居中块`() {
        assertEquals(
            intArrayOf(0, 0, 4000, 3000).toList(),
            EditorGeometry.toPixelBox(CropBox.FULL, 4000, 3000).toList()
        )
        assertEquals(
            intArrayOf(1000, 750, 2000, 1500).toList(),
            EditorGeometry.toPixelBox(CropBox(0.25f, 0.25f, 0.75f, 0.75f), 4000, 3000).toList()
        )
    }

    @Test
    fun `像素矩形_极小的框也至少1像素`() {
        // Bitmap.createBitmap 传 0 宽会直接抛异常，必须拦住
        val px = EditorGeometry.toPixelBox(
            CropBox(0.4999f, 0.4999f, 0.5001f, 0.5001f), 4000, 3000
        )
        assertTrue("宽必须 ≥1，实际 ${px[2]}", px[2] >= 1)
        assertTrue("高必须 ≥1，实际 ${px[3]}", px[3] >= 1)
    }

    @Test
    fun `像素矩形_永远不越界`() {
        val boxes = listOf(
            CropBox(-0.5f, -0.5f, 1.5f, 1.5f),
            CropBox(0f, 0f, 1f, 1f),
            CropBox(0.9f, 0.9f, 1f, 1f)
        )
        for (box in boxes) {
            val px = EditorGeometry.toPixelBox(box, 1234, 567)
            assertTrue("$box 越界: ${px.toList()}", px[0] >= 0 && px[1] >= 0)
            assertTrue("$box 越界: ${px.toList()}", px[0] + px[2] <= 1234)
            assertTrue("$box 越界: ${px.toList()}", px[1] + px[3] <= 567)
        }
    }

    // ===================== 几何变换后的裁剪框（reshapeTests） =====================

    /**
     * 用"点映射 + 取外包"的方式**另写一遍**变换结果，作为对照基准。
     *
     * 与 [EditorGeometry.rotateBoxCw] 等直接换边界的写法完全不同 ——
     * 两边独立算出同一个答案才说明公式没写错。
     */
    private fun hullOfCorners(box: CropBox, map: (Float, Float) -> Pair<Float, Float>): CropBox {
        val corners = listOf(
            box.left to box.top,
            box.right to box.top,
            box.left to box.bottom,
            box.right to box.bottom
        ).map { (u, v) -> map(u, v) }
        return CropBox(
            corners.minOf { it.first },
            corners.minOf { it.second },
            corners.maxOf { it.first },
            corners.maxOf { it.second }
        )
    }

    private val sampleBoxes = listOf(
        CropBox(0.1f, 0.2f, 0.6f, 0.8f),
        CropBox.FULL,
        CropBox(0.3f, 0.05f, 0.4f, 0.95f),
        CropBox(0.75f, 0.6f, 0.9f, 0.7f)
    )

    @Test
    fun `右转90度_等价于四角做顺时针点映射后取外包`() {
        // 屏幕坐标 y 向下时，(u,v) 顺时针转 90° 落到 (1-v, u)
        for (box in sampleBoxes) {
            assertBox(
                hullOfCorners(box) { u, v -> (1f - v) to u },
                EditorGeometry.rotateBoxCw(box),
                "右转 $box"
            )
        }
    }

    @Test
    fun `左转90度_等价于四角做逆时针点映射后取外包`() {
        for (box in sampleBoxes) {
            assertBox(
                hullOfCorners(box) { u, v -> v to (1f - u) },
                EditorGeometry.rotateBoxCcw(box),
                "左转 $box"
            )
        }
    }

    @Test
    fun `水平翻转_等价于四角做左右镜像后取外包`() {
        for (box in sampleBoxes) {
            assertBox(
                hullOfCorners(box) { u, v -> (1f - u) to v },
                EditorGeometry.flipBoxHorizontal(box),
                "翻转 $box"
            )
        }
    }

    @Test
    fun `旋转前后_裁剪框的像素宽高恰好互换`() {
        // ★ 这是"裁剪框变换"与"位图旋转"必须同向的硬约束：
        // 旋转后图像宽高互换，裁剪区域的像素尺寸也应当互换（面积守恒）。
        // 若某天把 rotateBoxCw 写成了 rotateBoxCcw，本条会失败。
        val imgW = 4000
        val imgH = 3000
        for (box in sampleBoxes) {
            val before = EditorGeometry.toPixelBox(box, imgW, imgH)
            val afterCw = EditorGeometry.toPixelBox(EditorGeometry.rotateBoxCw(box), imgH, imgW)
            assertEquals("右转后宽应来自原来的高: $box", before[3], afterCw[2])
            assertEquals("右转后高应来自原来的宽: $box", before[2], afterCw[3])

            val afterCcw = EditorGeometry.toPixelBox(EditorGeometry.rotateBoxCcw(box), imgH, imgW)
            assertEquals("左转后宽应来自原来的高: $box", before[3], afterCcw[2])
            assertEquals("左转后高应来自原来的宽: $box", before[2], afterCcw[3])
        }
    }

    @Test
    fun `水平翻转前后_裁剪框像素尺寸不变`() {
        val before = EditorGeometry.toPixelBox(CropBox(0.1f, 0.2f, 0.6f, 0.8f), 4000, 3000)
        val after = EditorGeometry.toPixelBox(
            EditorGeometry.flipBoxHorizontal(CropBox(0.1f, 0.2f, 0.6f, 0.8f)), 4000, 3000
        )
        assertEquals(before[2], after[2])
        assertEquals(before[3], after[3])
    }

    @Test
    fun `变换是互逆的_转回来等于没转`() {
        for (box in sampleBoxes) {
            assertBox(box, EditorGeometry.rotateBoxCcw(EditorGeometry.rotateBoxCw(box)), "右转再左转 $box")
            assertBox(box, EditorGeometry.rotateBoxCw(EditorGeometry.rotateBoxCcw(box)), "左转再右转 $box")
            assertBox(
                box,
                EditorGeometry.flipBoxHorizontal(EditorGeometry.flipBoxHorizontal(box)),
                "翻两次 $box"
            )
        }
    }

    @Test
    fun `整图旋转后仍是整图`() {
        assertBox(CropBox.FULL, EditorGeometry.rotateBoxCw(CropBox.FULL))
        assertBox(CropBox.FULL, EditorGeometry.rotateBoxCcw(CropBox.FULL))
        assertBox(CropBox.FULL, EditorGeometry.flipBoxHorizontal(CropBox.FULL))
    }

    @Test
    fun `右转四次回到原框`() {
        for (box in sampleBoxes) {
            var cur = box
            repeat(4) { cur = EditorGeometry.rotateBoxCw(cur) }
            assertBox(box, cur, "右转四次 $box")
        }
    }

    @Test
    fun `右转九十度_具体数值对照`() {
        // 手工算一遍：(0.1,0.2,0.6,0.8) 右转 → (1-0.8, 0.1, 1-0.2, 0.6)
        assertBox(
            CropBox(0.2f, 0.1f, 0.8f, 0.6f),
            EditorGeometry.rotateBoxCw(CropBox(0.1f, 0.2f, 0.6f, 0.8f))
        )
    }

    @Test
    fun `翻开_具体数值对照`() {
        assertBox(
            CropBox(0.4f, 0.2f, 0.9f, 0.8f),
            EditorGeometry.flipBoxHorizontal(CropBox(0.1f, 0.2f, 0.6f, 0.8f))
        )
    }

    // ===================== 等比缩放尺寸（拖动实时预览用） =====================

    @Test
    fun `缩放_本来就不超限时原样返回`() {
        assertEquals(
            intArrayOf(1280, 960).toList(),
            EditorGeometry.scaledSize(1280, 960, 2048).toList()
        )
        // 刚好等于上限也不缩放
        assertEquals(
            intArrayOf(720, 540).toList(),
            EditorGeometry.scaledSize(720, 540, 720).toList()
        )
    }

    @Test
    fun `缩放_超过上限时最长边压到上限`() {
        val size = EditorGeometry.scaledSize(2048, 1536, 720)
        assertEquals("最长边应等于上限: ${size.toList()}", 720, size[0])
        assertEquals("短边应等比缩放: ${size.toList()}", 540, size[1])
    }

    @Test
    fun `缩放_竖图按高度压`() {
        val size = EditorGeometry.scaledSize(1536, 2048, 720)
        assertEquals("短边应等比缩放: ${size.toList()}", 540, size[0])
        assertEquals("最长边应等于上限: ${size.toList()}", 720, size[1])
    }

    @Test
    fun `缩放_宽高比基本不变`() {
        val cases = listOf(
            Triple(4000, 3000, 720),
            Triple(3000, 4000, 720),
            Triple(2048, 1536, 1080),
            Triple(10000, 500, 512)
        )
        for ((w, h, max) in cases) {
            val size = EditorGeometry.scaledSize(w, h, max)
            val before = w.toFloat() / h
            val after = size[0].toFloat() / size[1]
            // ★ 用**相对**误差：极扁的图短边四舍五入到 1 像素时，绝对误差看着大，比例上其实没事
            val relative = Math.abs(before - after) / before
            assertTrue(
                "$w x $h → ${size.toList()} 比例漂了 ($before → $after, 相对 ${relative})",
                relative < 0.03f
            )
            assertTrue("$w x $h → ${size.toList()} 超限", maxOf(size[0], size[1]) <= max)
        }
    }

    @Test
    fun `缩放_上限非正表示不缩放`() {
        assertEquals(intArrayOf(1000, 500).toList(), EditorGeometry.scaledSize(1000, 500, 0).toList())
        assertEquals(intArrayOf(1000, 500).toList(), EditorGeometry.scaledSize(1000, 500, -7).toList())
    }

    @Test
    fun `缩放_尺寸非法返回全零`() {
        assertEquals(intArrayOf(0, 0).toList(), EditorGeometry.scaledSize(0, 500, 720).toList())
        assertEquals(intArrayOf(0, 0).toList(), EditorGeometry.scaledSize(500, -1, 720).toList())
    }

    @Test
    fun `缩放_极扁的图也至少1像素`() {
        // createScaledBitmap 传 0 会直接抛异常
        val size = EditorGeometry.scaledSize(10000, 3, 512)
        assertTrue("宽应 ≥1，实际 ${size[0]}", size[0] >= 1)
        assertTrue("高应 ≥1，实际 ${size[1]}", size[1] >= 1)
    }

    @Test
    fun `缩放_四千万像素大图不会算爆`() {
        val size = EditorGeometry.scaledSize(8000, 6000, 720)
        assertEquals(720, size[0])
        assertEquals(540, size[1])
    }
}
