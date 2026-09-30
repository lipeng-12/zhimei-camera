package com.zhimei.camera.ai

import com.zhimei.camera.filter.FilterProcessor.FilterType

/**
 * 场景 → 滤镜映射（2026-09-30，对齐 Doka/Mola「自动调好滤镜」）。
 *
 * 场景识别**确认变化**后，自动套用与该题材匹配的滤镜，让用户"所见即所得"地拿到
 * 合适色调，而不必自己一个个试。
 *
 * ## 映射依据（按"该题材常见的好看色调"）
 * - 美食 → 暖阳：暖调提升食欲
 * - 人像 → 日系：通透柔和，肤色干净
 * - 风景 → 清新：清透自然，不抢戏
 * - 建筑 → 拾光：暖调质感，强化纹理
 * - 静物 → 胶片：胶片氛围，适合摆拍
 * - 夜景 → 港风：冷暖对比，灯红酒绿的氛围
 * - 未知 → **不干预**（返回 null）
 *
 * ## 设计约束
 * 纯函数、不依赖 Android 类，JVM 单测可直接跑。
 */
object SceneFilterMapper {

    /**
     * 场景对应的推荐滤镜；null 表示**不干预**（保持用户当前选择）。
     */
    fun filterFor(scene: SceneType): FilterType? = when (scene) {
        SceneType.FOOD -> FilterType.NUANYANG
        SceneType.PORTRAIT -> FilterType.RIXI
        SceneType.LANDSCAPE -> FilterType.QINGXIN
        SceneType.ARCHITECTURE -> FilterType.SHIGUANG
        SceneType.STILL_LIFE -> FilterType.JIAOPIAN
        SceneType.NIGHT -> FilterType.GANGFENG
        SceneType.UNKNOWN -> null
    }

    /**
     * 自动套用时的提示文案；null 表示不提示（未知场景）。
     */
    fun tipFor(scene: SceneType): String? {
        val filter = filterFor(scene) ?: return null
        return "已按${scene.displayName}自动套用「${filter.displayName}」"
    }
}
