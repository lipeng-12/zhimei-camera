package com.zhimei.camera.ai

/**
 * 场景类型枚举
 */
enum class SceneType(val displayName: String, val iconRes: String) {
    LANDSCAPE("风景", "🏔️"),
    ARCHITECTURE("建筑", "🏛️"),
    PORTRAIT("人像", "👤"),
    STILL_LIFE("静物", "📦"),
    FOOD("美食", "🍔"),
    NIGHT("夜景", "🌙"),
    UNKNOWN("未知", "❓");

    companion object {
        /**
         * 根据索引获取场景类型
         */
        fun fromIndex(index: Int): SceneType {
            return when (index) {
                0 -> LANDSCAPE
                1 -> ARCHITECTURE
                2 -> PORTRAIT
                3 -> STILL_LIFE
                4 -> FOOD
                else -> UNKNOWN
            }
        }
    }
}
