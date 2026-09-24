package com.zhimei.camera.ai

/**
 * 场景切换防抖（纯函数 + 不可变状态，2026-09-24 真机检测 R-1 修复）。
 *
 * ## 为什么需要它（真机实测）
 * 规则引擎在判据边界会**振荡**。真机日志实证：4 秒内场景切换 8 次
 * （美食 → 风景 → 美食 → 夜景 → 未知 → 美食 …），而每一次切换都会立刻
 * `applySceneParams()` 重新下发 **白平衡 / 对焦 / 饱和度 / 曝光**。
 *
 * 于是用户看到的是：**取景画面的色温、焦点、饱和度一直在跳**
 * （白平衡在 阴影↔自动↔日光 之间切，对焦在 微距↔连续↔无穷远 之间切 = 焦段拉风箱）。
 *
 * ## 为什么"变化才下发"挡不住
 * `MainActivity.onSceneAnalyzed` 此前只做了"场景变化时才下发参数"这一层优化
 * （那本身是对的，修的是"每帧都下发"）。但**场景自己在抖**时，这层优化完全无效 ——
 * 每一次振荡都算一次"变化"，于是每次都下发。**防抖必须做在场景这一层。**
 *
 * ## 做法
 * 候选场景必须**连续 [CONFIRM_FRAMES] 帧**都被判为同一个，才算真正切换；
 * 中途换人（出现别的候选）就把计数清零。抖动序列 A B A B A B 因此永远无法确认。
 *
 * 与 `GuidanceAdvisor.next()`（指导文案防抖）是同一套思路 —— 那条链路此前已有防抖，
 * 场景这条没有，现在补齐。
 *
 * ## 设计约束
 * - **不依赖 Android 类**（纯数据 + 纯函数），JVM 单测直接跑。
 * - 本类**不打日志**：帧循环调用，日志由上层在场景**真正切换**处记录。
 *
 * ## 阈值取舍
 * 3 帧 × 500ms（分析间隔）≈ **1.5 秒**才生效。刻意偏保守：
 * 场景参数会直接改变画面观感，"晚一点调对"远好于"调来调去"。
 */
object SceneStabilizer {

    /**
     * 候选场景要**连续**判定这么多帧，才被确认为新场景。
     *
     * 取 3：等于 1.5 秒（分析间隔 500ms）。能滤掉"每帧都变"和"两帧一周期"的振荡，
     * 而真实的场景变化（从拍人转向拍食物）用户本来也需要 1 秒以上才能完成动作。
     */
    const val CONFIRM_FRAMES = 3

    /**
     * 上一步的稳定场景（null = 还没定过，通常只在 App 刚启动时）。
     * 取 null 时第一帧**立即采纳**，不让用户白等 1.5 秒。
     */
    val INITIAL = SceneStabilizerState()

    /**
     * 推进一帧（纯函数）。
     *
     * @param state 上一帧的状态
     * @param candidate 本帧的场景判定结果
     * @return 新状态；`state.stable` 即当前**应当生效**的场景
     */
    fun step(
        state: SceneStabilizerState,
        candidate: SceneType,
        confidence: Float = 0f
    ): SceneStabilizerState {
        // ① 与当前稳定场景一致 → 撤销候选，回到稳定态
        //    （抖动里"变回来"的那一帧走这里，计数必须清零）
        if (candidate == state.stable) {
            return if (state.pending == null) state else state.copy(pending = null, pendingCount = 0)
        }

        // ② 首次启动：还没有稳定场景，立即采纳（避免开场 1.5 秒无场景）
        if (state.stable == null) {
            return SceneStabilizerState(stable = candidate, stableConfidence = confidence)
        }

        // ③ 候选延续：计数达标即确认切换
        if (candidate == state.pending) {
            val count = state.pendingCount + 1
            return if (count >= CONFIRM_FRAMES) {
                SceneStabilizerState(stable = candidate, stableConfidence = confidence)
            } else {
                state.copy(pendingCount = count)
            }
        }

        // ④ 换了一个新候选：重新开始计数（抖动序列在这里被不断打断，永远到不了 3）
        return state.copy(pending = candidate, pendingCount = 1)
    }
}

/**
 * [SceneStabilizer] 的状态快照（不可变）。
 *
 * @param stable 当前**已确认**的场景；null 表示还没定过
 * @param pending 正在计数中的候选场景；null 表示没有候选
 * @param pendingCount 候选已连续出现的帧数（从 1 开始）
 */
data class SceneStabilizerState(
    val stable: SceneType? = null,
    val pending: SceneType? = null,
    val pendingCount: Int = 0,
    /**
     * 稳定场景被**确认那一刻**的置信度。
     *
     * 存它是为了 UI 自洽：场景标签要显示"这个场景 + 它的置信度"；
     * 若直接用本帧的置信度，抖动期间会出现"标签写着美食、置信度却是风景那一帧的"错位。
     */
    val stableConfidence: Float = 0f
)
