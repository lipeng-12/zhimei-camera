package com.zhimei.camera.ai

import com.zhimei.camera.filter.FilterProcessor.FilterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 场景 → 滤镜映射单元测试（2026-09-30）。
 */
class SceneFilterMapperTest {

    private val knownScenes = listOf(
        SceneType.FOOD, SceneType.PORTRAIT, SceneType.LANDSCAPE,
        SceneType.ARCHITECTURE, SceneType.STILL_LIFE, SceneType.NIGHT
    )

    @Test
    fun `每个已知场景都有明确滤镜`() {
        for (scene in knownScenes) {
            assertNotNull("场景 ${scene.displayName} 应有推荐滤镜", SceneFilterMapper.filterFor(scene))
        }
    }

    @Test
    fun `未知场景不干预`() {
        assertNull(SceneFilterMapper.filterFor(SceneType.UNKNOWN))
    }

    @Test
    fun `美食映射暖阳`() {
        assertEquals(FilterType.NUANYANG, SceneFilterMapper.filterFor(SceneType.FOOD))
    }

    @Test
    fun `人像映射日系`() {
        assertEquals(FilterType.RIXI, SceneFilterMapper.filterFor(SceneType.PORTRAIT))
    }

    @Test
    fun `风景映射清新`() {
        assertEquals(FilterType.QINGXIN, SceneFilterMapper.filterFor(SceneType.LANDSCAPE))
    }

    @Test
    fun `提示文案含场景名与滤镜名`() {
        val tip = SceneFilterMapper.tipFor(SceneType.FOOD)
        assertNotNull(tip)
        assertTrue(tip!!.contains(SceneType.FOOD.displayName))
        assertTrue(tip.contains(FilterType.NUANYANG.displayName))
    }

    @Test
    fun `未知场景无提示`() {
        assertNull(SceneFilterMapper.tipFor(SceneType.UNKNOWN))
    }
}
