package com.zhimei.camera.ai

import android.util.Log
import com.zhimei.camera.ui.CompositionOverlay

/**
 * 场景构图推荐器 - 模拟专业摄影师的构图思路
 * 每种场景提供多种构图方案，按推荐度排序
 */
class SceneCompositionRecommender {

    companion object {
        private const val TAG = "SceneCompositionRec"
    }

    data class CompositionRecommendation(
        val compositionType: CompositionOverlay.CompositionType,
        val guideText: String,
        val tip: String,
        val styleName: String,       // 模拟的摄影风格名称
        val bestAreaDescription: String
    )

    /**
     * 根据场景返回多种构图推荐（按推荐度排序，第一个是最推荐的）
     */
    fun recommendAll(sceneType: SceneType): List<CompositionRecommendation> {
        val list = when (sceneType) {
            SceneType.LANDSCAPE -> listOf(
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.GOLDEN_RATIO,
                    "地平线放在下方黄金分割线",
                    "天空留2/3，前景找引导物（石头、小路）",
                    "风光大片风格",
                    "黄金分割点"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.RULE_OF_THIRDS,
                    "地平线对齐三分线，天空占1/3或2/3",
                    "避免天地对半分，寻找前景兴趣点",
                    "经典风光",
                    "三分线交叉点"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.DIAGONAL,
                    "利用山脊线或河流形成对角线",
                    "对角线让画面更有动感和纵深",
                    "动态风光",
                    "对角线交叉点"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.S_CURVE,
                    "寻找河流、小路、海岸线的S形曲线",
                    "S曲线是最优雅的引导线，能延长视觉停留",
                    "流水/小路风格",
                    "S曲线路径"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.LEADING_LINES,
                    "利用道路、栅栏、河流引导视线到远方",
                    "引导线从画面底部进入效果最佳",
                    "纵深风光",
                    "引导线汇聚处"
                )
            )

            SceneType.ARCHITECTURE -> listOf(
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.SYMMETRY,
                    "建筑中轴线对齐画面中线",
                    "对称构图体现建筑的庄严和秩序感",
                    "建筑对称大片",
                    "中轴线"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.LEADING_LINES,
                    "利用走廊、栏杆、建筑边缘汇聚线条",
                    "仰拍建筑线条更显气势",
                    "建筑透视",
                    "引导线汇聚点"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.FRAME_IN_FRAME,
                    "用门窗、拱门框住建筑主体",
                    "框架增加画面层次感，像画中画",
                    "门窗框架风格",
                    "内框区域"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.DIAGONAL,
                    "倾斜手机让建筑线条形成对角线",
                    "对角线让建筑更有张力和动感",
                    "创意建筑",
                    "对角线交叉处"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.GRID,
                    "用网格辅助保持建筑横平竖直",
                    "建筑摄影最重要的是线条不歪",
                    "建筑纪实",
                    "网格交叉点"
                )
            )

            SceneType.PORTRAIT -> listOf(
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.RULE_OF_THIRDS,
                    "眼睛放在上方三分线交叉点",
                    "留出视线方向的空间，不要把人贴边",
                    "经典人像",
                    "上方三分线交叉点"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.CENTER,
                    "人物居中，背景对称或简洁",
                    "中心构图适合正式人像和证件照风格",
                    "中心人像",
                    "画面正中心"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.NEGATIVE_SPACE,
                    "人物偏左或偏右，留大面积空白",
                    "留白让画面更有意境，适合文艺风格",
                    "文艺留白",
                    "画面1/3处"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.TRIANGLE,
                    "人物身体形成三角形姿态",
                    "三角形构图让人物更稳定、有力量感",
                    "姿态人像",
                    "三角形顶点"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.FRAME_IN_FRAME,
                    "用树枝、门窗框住人脸",
                    "框架让人物更突出，背景不杂乱",
                    "环境人像",
                    "内框区域"
                )
            )

            SceneType.STILL_LIFE -> listOf(
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.GOLDEN_RATIO,
                    "主体放在黄金分割点",
                    "黄金比例让画面最舒服、最耐看",
                    "静物大片",
                    "黄金分割点"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.TRIANGLE,
                    "物品摆成三角形布局",
                    "高低错落形成三角，画面更丰富",
                    "产品摄影",
                    "三角形顶点"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.CENTER,
                    "主体居中，四周留白",
                    "极简风格，突出主体本身",
                    "极简静物",
                    "画面正中心"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.RULE_OF_THIRDS,
                    "主体偏离中心放在交叉点",
                    "三分法最通用，适合大多数静物",
                    "日常静物",
                    "三分线交叉点"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.NEGATIVE_SPACE,
                    "主体只占画面小部分，大面积留白",
                    "留白让画面干净、高级",
                    "杂志风格",
                    "画面角落"
                )
            )

            SceneType.FOOD -> listOf(
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.GOLDEN_RATIO,
                    "主菜放在黄金分割点，配菜环绕",
                    "俯拍时用黄金比例最显精致",
                    "美食杂志",
                    "黄金分割点"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.CENTER,
                    "碗盘居中拍摄",
                    "居中俯拍适合单一主菜，简洁有力",
                    "日式美食",
                    "画面正中心"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.RULE_OF_THIRDS,
                    "主菜偏一侧，另一侧放餐具或配料",
                    "三分法让画面有呼吸感",
                    "餐桌场景",
                    "三分线交叉点"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.TRIANGLE,
                    "三道菜摆成三角形",
                    "三角形布局让餐桌更丰富有序",
                    "丰盛餐桌",
                    "三角形顶点"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.DIAGONAL,
                    "45°角斜拍，餐具沿对角线摆放",
                    "对角线让食物更有动感和食欲感",
                    "斜拍美食",
                    "对角线区域"
                )
            )

            SceneType.NIGHT -> listOf(
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.RULE_OF_THIRDS,
                    "亮部（灯光/天空）放在上三分线",
                    "夜景靠灯光与天空的亮暗对比构图，避免大面积死黑",
                    "夜景风光",
                    "三分线交叉点"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.LEADING_LINES,
                    "利用路灯、车轨、桥灯形成引导线",
                    "灯光轨迹能引导视线，延长曝光效果更佳",
                    "车轨夜景",
                    "引导线汇聚处"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.SYMMETRY,
                    "利用水面倒影做上下对称",
                    "平静水面倒影是夜景的经典构图",
                    "倒影夜景",
                    "中轴线"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.CENTER,
                    "主体（建筑/人物）居中，四周留暗",
                    "暗部包围主体，突出亮部",
                    "暗调主体",
                    "画面正中心"
                )
            )

            SceneType.UNKNOWN -> listOf(
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.RULE_OF_THIRDS,
                    "将主体放在三分线交叉点",
                    "三分法是最通用的构图方式",
                    "通用构图",
                    "三分线交叉点"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.CENTER,
                    "主体居中",
                    "中心构图简单直接",
                    "通用中心",
                    "画面正中心"
                ),
                CompositionRecommendation(
                    CompositionOverlay.CompositionType.GOLDEN_RATIO,
                    "主体放在黄金分割点",
                    "黄金比例让画面更和谐",
                    "通用黄金",
                    "黄金分割点"
                )
            )
        }
        Log.d(TAG, "场景 ${sceneType.displayName} 推荐 ${list.size} 种构图, " +
                "首选=${list.first().compositionType.displayName}(${list.first().styleName})")
        return list
    }

    /**
     * 获取当前场景的首选推荐
     */
    fun recommend(sceneType: SceneType): CompositionRecommendation {
        val best = recommendAll(sceneType).first()
        Log.v(TAG, "首选推荐: ${best.compositionType.displayName} — \"${best.guideText}\"")
        return best
    }

    /**
     * 获取所有构图类型列表
     */
    fun getAllCompositionTypes(): List<Pair<CompositionOverlay.CompositionType, String>> {
        val all = CompositionOverlay.CompositionType.values().map { it to it.displayName }
        Log.d(TAG, "可用构图类型 ${all.size} 种")
        return all
    }
}
