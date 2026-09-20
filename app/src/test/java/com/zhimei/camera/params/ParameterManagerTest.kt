package com.zhimei.camera.params

import com.zhimei.camera.ai.SceneType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M4-02 分题材参数预设表的单元测试。
 *
 * 只测 [ParameterManager.presetFor]（companion 纯函数，不依赖 Android），
 * 覆盖四套核心题材的成像逻辑 + 全部枚举的可查性。
 */
class ParameterManagerTest {

    @Test
    fun `美食_暖调_阴影白平衡`() {
        val p = ParameterManager.presetFor(SceneType.FOOD)
        assertEquals(ParameterManager.WhiteBalance.SHADE, p.whiteBalance)
    }

    @Test
    fun `美食_拉暗部_曝光补偿为正`() {
        val p = ParameterManager.presetFor(SceneType.FOOD)
        assertTrue("美食应拉暗部（曝光补偿为正），实际=${p.exposureCompensation}",
            p.exposureCompensation > 0)
    }

    @Test
    fun `美食_抑过曝_对比度不过高`() {
        val p = ParameterManager.presetFor(SceneType.FOOD)
        assertTrue("美食应抑过曝（对比度不应高于 5），实际=${p.contrast}",
            p.contrast <= 5)
    }

    @Test
    fun `美食_暖调饱和_饱和度明显为正`() {
        val p = ParameterManager.presetFor(SceneType.FOOD)
        assertTrue("美食应偏暖饱和（饱和度应明显大于 0），实际=${p.saturation}",
            p.saturation >= 10)
    }

    @Test
    fun `人像_柔和高光_对比度为负`() {
        val p = ParameterManager.presetFor(SceneType.PORTRAIT)
        assertTrue("人像应柔和高光（对比度为负），实际=${p.contrast}", p.contrast < 0)
    }

    @Test
    fun `人像_保肤色_饱和度略增`() {
        val p = ParameterManager.presetFor(SceneType.PORTRAIT)
        assertTrue("人像应保肤色（饱和度略增），实际=${p.saturation}", p.saturation > 0)
    }

    @Test
    fun `建筑_强化纹理_锐度最高档`() {
        val p = ParameterManager.presetFor(SceneType.ARCHITECTURE)
        assertTrue("建筑应强化纹理（锐度应 ≥ 15），实际=${p.sharpness}", p.sharpness >= 15)
    }

    @Test
    fun `建筑_规整线条_对比度为正`() {
        val p = ParameterManager.presetFor(SceneType.ARCHITECTURE)
        assertTrue("建筑应规整线条（对比度为正），实际=${p.contrast}", p.contrast > 0)
    }

    @Test
    fun `夜景_提曝光_白平衡白炽灯`() {
        val p = ParameterManager.presetFor(SceneType.NIGHT)
        assertEquals(ParameterManager.WhiteBalance.INCANDESCENT, p.whiteBalance)
        assertTrue("夜景应提曝光，实际=${p.exposureCompensation}", p.exposureCompensation > 0)
    }

    @Test
    fun `数据表覆盖全部枚举_无异常且非空`() {
        // 遍历全部 SceneType，确保数据表里每一项都查得到（不抛异常）
        for (type in SceneType.entries) {
            val p = ParameterManager.presetFor(type)
            // 每个场景都应返回合法参数（曝光补偿有界、饱和度/对比度/锐度在 [-20,20]）
            assertTrue("曝光补偿应在合理范围，$type 实际=${p.exposureCompensation}",
                p.exposureCompensation in -6..6)
            assertTrue("饱和度应在 [-20,20]，$type 实际=${p.saturation}", p.saturation in -20..20)
            assertTrue("对比度应在 [-20,20]，$type 实际=${p.contrast}", p.contrast in -20..20)
            assertTrue("锐度应在 [-20,20]，$type 实际=${p.sharpness}", p.sharpness in -20..20)
        }
    }

    @Test
    fun `未知场景_返回默认参数`() {
        val p = ParameterManager.presetFor(SceneType.UNKNOWN)
        assertEquals(0, p.exposureCompensation)
        assertEquals(0, p.saturation)
        assertEquals(0, p.contrast)
        assertEquals(0, p.sharpness)
        assertEquals(ParameterManager.WhiteBalance.AUTO, p.whiteBalance)
    }
}
