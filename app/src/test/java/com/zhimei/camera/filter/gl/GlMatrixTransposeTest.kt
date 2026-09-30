package com.zhimei.camera.filter.gl

import com.zhimei.camera.filter.FilterMatrices
import com.zhimei.camera.filter.FilterProcessor.FilterType
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * GL 3×3 颜色矩阵转置的单元测试。
 *
 * ## 背景（🔴 2026-09-24 预览全黑根因）
 * GLES 2.0 的 `glUniformMatrix3fv` 不支持 `transpose=true`（传 true 产生
 * GL_INVALID_OPERATION 且 uniform 不更新，保持全 0 → 预览全黑）。
 * 因此 GL 侧必须手工把 [FilterMatrices.glColorMatrixFor] 的**行主序**结果
 * 转置成**列主序**后再以 `transpose=false` 上传 —— 本测试锁住转置的正确性。
 */
class GlMatrixTransposeTest {

    @Test
    fun `转置后行列互换`() {
        // [1 2 3]
        // [4 5 6]
        // [7 8 9]（行主序）
        val rowMajor = floatArrayOf(
            1f, 2f, 3f,
            4f, 5f, 6f,
            7f, 8f, 9f
        )
        val columnMajor = GlFilterProcessor.transpose3x3(rowMajor)
        // 转置后：
        // [1 4 7]
        // [2 5 8]
        // [3 6 9]
        val expected = floatArrayOf(
            1f, 4f, 7f,
            2f, 5f, 8f,
            3f, 6f, 9f
        )
        for (i in 0 until 9) {
            assertEquals("下标 $i 不符", expected[i], columnMajor[i], 1e-6f)
        }
    }

    @Test
    fun `连续两次转置还原原矩阵`() {
        val original = FilterMatrices.glColorMatrixFor(FilterType.ORANGE_FILM)
        val twice = GlFilterProcessor.transpose3x3(GlFilterProcessor.transpose3x3(original))
        for (i in 0 until 9) {
            assertEquals("下标 $i 不符", original[i], twice[i], 1e-6f)
        }
    }

    @Test
    fun `单位阵转置后不变`() {
        val identity = FilterMatrices.glColorMatrixFor(FilterType.NONE)
        val transposed = GlFilterProcessor.transpose3x3(identity)
        for (i in 0 until 9) {
            assertEquals("下标 $i 不符", identity[i], transposed[i], 1e-6f)
        }
    }

    @Test
    fun `转置逻辑与手工下标公式一致`() {
        // 用独立的下标公式交叉验证（防止实现里行列写反）
        val m = FilterMatrices.glColorMatrixFor(FilterType.LEICA_BW)
        val t = GlFilterProcessor.transpose3x3(m)
        for (row in 0 until 3) {
            for (col in 0 until 3) {
                assertEquals(
                    "($row,$col) 不符",
                    m[row * 3 + col],
                    t[col * 3 + row],
                    1e-6f
                )
            }
        }
    }
}
