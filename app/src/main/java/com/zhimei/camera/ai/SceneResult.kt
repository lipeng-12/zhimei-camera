package com.zhimei.camera.ai

/**
 * 场景识别结果
 */
data class SceneResult(
    val sceneType: SceneType,
    val confidence: Float,
    val timestamp: Long = System.currentTimeMillis()
) {
    /**
     * 获取置信度百分比
     */
    fun getConfidencePercent(): Int {
        return (confidence * 100).toInt()
    }

    /**
     * 获取显示文本
     */
    fun getDisplayText(): String {
        return "${sceneType.iconRes} ${sceneType.displayName} (${getConfidencePercent()}%)"
    }
}
