package com.zhimei.camera.settings

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.zhimei.camera.ai.composition.ShootingMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors

/** DataStore 文件名（落盘位置：`/data/data/<包名>/files/datastore/app_settings.preferences_pb`） */
private const val SETTINGS_FILE = "app_settings"

/**
 * DataStore 实例必须是**全进程唯一**的 —— 同一个文件创建两个实例会抛异常
 * （DataStore 内部靠文件锁保证单写者）。因此用顶层委托属性 + [SettingsStore.get] 单例入口。
 */
private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = SETTINGS_FILE)

/**
 * 全部用户设置的**不可变快照**。
 *
 * 一次性把设置读全（而不是各处按需单个读），好处是：
 * 读取时只要一次磁盘访问，且能一眼看清"这个 App 到底记住了哪些东西"。
 *
 * 新增设置项时：这里加字段 → `toSettings` / `writeFrom` 各加一行 → 在 [SettingsStore] 加一个 setter。
 */
data class Settings(
    /** 美颜总开关 */
    val beautyEnabled: Boolean = false,

    /**
     * 上次选择的滤镜，存**枚举名**而非下标。
     *
     * 体检时发现原代码靠"子 View 下标"去对齐滤镜列表，一旦列表增删或调序就会错位。
     * 存名字则天然免疫这个问题（名字找不到时按默认值处理）。
     */
    val filterName: String = "NONE",

    /** 上次选择的构图辅助线，同样存枚举名 */
    val compositionType: String = "GRID",

    /** 倒计时秒数，0 表示关闭 */
    val timerSeconds: Int = 0,

    /**
     * 滤镜强度百分比（0~100，M5-03 调色盘滑杆）。
     *
     * 存整数百分比而非 0~1 浮点：UI 滑杆本来就是整数刻度，且避免浮点精度比较
     * 导致"值没变却判定为变化"而反复落盘。
     */
    val filterIntensity: Int = 100,

    /**
     * 构图就绪自动拍摄开关（M5-05，规格 A6）。
     *
     * ★ 默认**关闭**：这是"机器替用户按快门"的侵入性行为，默认开启会让不明所以的用户
     * 被"自己拍照了"吓到。需要的人自己去开。
     */
    val autoCaptureEnabled: Boolean = false,

    /**
     * 一键轻修开关（M6-08，规格 B3）。
     *
     * ★ 默认**关闭**：规格明确「手动为主 + 可选轻修，绝不强制自动修图」。
     * 打开后拍照时会自动做一次保守的白平衡/对比度微调与美颜兜底（详见 `params/AutoEnhance.kt`）。
     */
    val autoEnhanceEnabled: Boolean = false,

    /**
     * 稳定选优开关（2026-10-03，对标 Doka「AI 正在选取最佳区域」）。
     *
     * ★ 默认**关闭**：与 [autoCaptureEnabled] 同属"机器替用户按快门"的侵入性行为。
     * 打开后：对准圆环并举稳约 1.5 秒 → 自动收 3 帧打分 → 按最优帧的构图出片。
     * ★ 两者**互斥**（同时开启就是连拍）：开启本项时会自动关掉自动拍摄，反之亦然不做自动处理。
     */
    val stableShotEnabled: Boolean = false,

    /**
     * 智能自动取景开关（2026-10-04，对标 Doka「AI 自动选取最佳区域」）。
     *
     * 打开后：**拍风景**（画面里没有人）时，相机用边缘能量找到"最值得拍的那一块"，
     * **自动拉近**把它变成主体 —— 用户什么都不用做。
     *
     * ★ 默认**开启**（2026-10-04 老表澄清后由"默认关"改为"默认开"）：
     *   老表的原话是"**不是他自动选好看的部分**"—— 他要的就是"打开相机就会自动"，
     *   像 Doka 那样（Doka 并没有"自动取景开关"）。
     *   保留这个开关只是给他一个**关掉它的退路**，而不是让他先去打开。
     * ★ 只在**拍风景模式**生效：画面里有人时走「对准圆圈 + 自动拉近」那一路
     *   （见 `updateGuideFrame` 的 sceneMode 分支），两者不会同时写变焦。
     */
    val smartFramerEnabled: Boolean = true,

    /**
     * 拍摄模式（2026-10-05，老表要求）：自动 / 拍人 / 拍景。
     *
     * ★ 存**枚举名**（`"AUTO"` / `"PORTRAIT"` / `"SCENERY"`）而不是序号 ——
     *   序号会随枚举顺序变动而错位，旧数据会读到别的模式。
     *   解析统一走 [ShootingMode.fromName]，未知值自动回落到 [ShootingMode.DEFAULT]。
     *
     * ★ 默认**自动**：保持"打开相机就会自动判断"的手感（与 Doka 一致）；
     *   点一下按钮可切到拍人 / 拍景，由用户直接说了算。
     */
    val shootingMode: String = ShootingMode.DEFAULT.name,

    /**
     * 水印开关（M7-02，规格 D3）。
     *
     * ★ 默认**开启** —— 规格原文是「机身/自定义水印，默认可在设置关闭」：
     * 默认给成片打一行机身水印（设备型号），不想要的人点一下顶部按钮就能关掉。
     */
    val watermarkEnabled: Boolean = true,

    /**
     * 自定义水印文字（M7-02）。
     *
     * **空串表示"用机身型号"** —— 这样"从没设置过"与"清成空"是同一个语义，
     * 不必再引入一个多余的"是否使用自定义"开关。
     */
    val watermarkText: String = ""
)

/**
 * 设置项持久化（M1-06）—— 基于 Jetpack DataStore。
 *
 * ## 为什么是这个设计：内存缓存 + 异步落盘
 * DataStore 的 API 本质是**异步**的（读走 `Flow`、写走 `suspend`），而本项目 UI 是传统命令式写法。
 * 如果强行让上层到处 `await`，会把简单的事情搞得很难读。所以这里做了一层折中：
 *
 * | 操作 | 行为 |
 * |---|---|
 * | **读** | 同步读内存 [current]，**零阻塞**，UI 线程可放心调用 |
 * | **写** | 立即更新内存缓存（调用方马上能读到新值），落盘交给 IO 线程异步完成 |
 * | **启动** | 调用一次 [loadBlocking] 把磁盘内容灌进缓存（只在启动时阻塞一次） |
 *
 * 这样既保留了 DataStore 的可靠落盘（**原子写**，写一半掉电不会损坏文件），
 * 又不用把整个 App 改成异步写法。
 *
 * ## 一个刻意的取舍
 * 落盘时是**全量写**（把 [Settings] 所有字段写一遍），而不是"只写变化的那一个键"。
 * 对四个字段来说开销可以忽略，换来的是"缓存与磁盘永远同构"，不容易出现漏写某个键的 bug。
 * 字段多到几十个时可再改为按需写。
 *
 * ## 日志级别
 * - `i`：加载完成（含耗时与内容，启动时一次性）
 * - `d`：设置变更（哪个字段、从什么变成什么）
 * - `v`：无变化跳过、落盘成功（高频细节）
 * - `e`：加载失败、写入失败
 */
class SettingsStore private constructor(private val appContext: Context) {

    companion object {
        private const val TAG = "SettingsStore"

        private val KEY_BEAUTY_ENABLED = booleanPreferencesKey("beauty_enabled")
        private val KEY_FILTER_NAME = stringPreferencesKey("filter_name")
        private val KEY_COMPOSITION_TYPE = stringPreferencesKey("composition_type")
        private val KEY_TIMER_SECONDS = intPreferencesKey("timer_seconds")
        private val KEY_FILTER_INTENSITY = intPreferencesKey("filter_intensity")
        private val KEY_AUTO_CAPTURE = booleanPreferencesKey("auto_capture_enabled")
        private val KEY_AUTO_ENHANCE = booleanPreferencesKey("auto_enhance_enabled")
        private val KEY_STABLE_SHOT = booleanPreferencesKey("stable_shot_enabled")
        private val KEY_SMART_FRAMER = booleanPreferencesKey("smart_framer_enabled")
        private val KEY_SHOOTING_MODE = stringPreferencesKey("shooting_mode")
        private val KEY_WATERMARK_ENABLED = booleanPreferencesKey("watermark_enabled")
        private val KEY_WATERMARK_TEXT = stringPreferencesKey("watermark_text")

        /** 首次启动（或某个键缺失）时使用的默认值，与 [Settings] 默认构造保持同一份来源。 */
        private val DEFAULT = Settings()

        @Volatile
        private var instance: SettingsStore? = null

        /** 获取全局唯一实例（DataStore 要求同一文件只有一个实例）。 */
        fun get(context: Context): SettingsStore =
            instance ?: synchronized(this) {
                instance ?: SettingsStore(context.applicationContext).also { instance = it }
            }
    }

    /**
     * 落盘调度器：**专属单线程**。
     * 单线程保证多次写入严格按提交顺序执行，不会出现"后一次先落盘、又被前一次覆盖"。
     * 这里不用 `Dispatchers.IO`，是为了避免共享线程池带来的顺序不确定性。
     */
    private val writeDispatcher: ExecutorCoroutineDispatcher =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "settings-writer").apply { isDaemon = true }
        }.asCoroutineDispatcher()

    private val writeScope = CoroutineScope(SupervisorJob() + writeDispatcher)

    /** 内存缓存。读接口全部读它，故用 `@Volatile` 保证跨线程可见性。 */
    @Volatile
    private var cache = Settings()

    /** 当前设置快照（同步、零阻塞）。 */
    val current: Settings get() = cache

    /**
     * 从磁盘加载设置到缓存。**只在启动时调用一次**。
     *
     * 用 `runBlocking` 是刻意的：启动阶段需要"读完才能建界面"，
     * 读一个几 KB 的 preferences 文件通常只需个位数毫秒（实测会打印耗时）。
     * 加载失败不抛异常 —— 退回默认值并打 `e` 级日志，App 仍可正常使用。
     */
    fun loadBlocking(): Settings {
        val startedAt = SystemClock.elapsedRealtime()
        return try {
            val loaded = runBlocking { appContext.settingsDataStore.data.first().toSettings() }
            cache = loaded
            Log.i(
                TAG,
                "设置加载完成（耗时=${SystemClock.elapsedRealtime() - startedAt}ms）：" +
                        "美颜=${if (loaded.beautyEnabled) "开" else "关"}, " +
                        "滤镜=${loaded.filterName}, 辅助线=${loaded.compositionType}, " +
                        "倒计时=${loaded.timerSeconds}s, 滤镜强度=${loaded.filterIntensity}%, " +
                        "自动拍摄=${if (loaded.autoCaptureEnabled) "开" else "关"}, " +
                        "一键轻修=${if (loaded.autoEnhanceEnabled) "开" else "关"}, " +
                        "稳定选优=${if (loaded.stableShotEnabled) "开" else "关"}, " +
                        "自动取景=${if (loaded.smartFramerEnabled) "开" else "关"}, " +
                        "拍摄模式=${loaded.shootingMode}, " +
                        "水印=${if (loaded.watermarkEnabled) "开" else "关"}" +
                        "（文字=${if (loaded.watermarkText.isBlank()) "机身型号" else "「${loaded.watermarkText}」"}）"
            )
            loaded
        } catch (e: Exception) {
            Log.e(
                TAG,
                "设置加载失败（耗时=${SystemClock.elapsedRealtime() - startedAt}ms），" +
                        "本次启动使用默认值；后续写入若也失败会另打日志",
                e
            )
            cache
        }
    }

    /**
     * 更新设置：**同步更新内存缓存 + 异步落盘**。
     *
     * @param transform 基于当前值算出新值，例如 `{ it.copy(beautyEnabled = true) }`
     */
    fun update(transform: (Settings) -> Settings) {
        val before = cache
        val after = transform(before)
        if (after == before) {
            Log.v(TAG, "设置无变化，跳过写入")
            return
        }

        // 先更新缓存：调用方（UI）随后的读取立刻能拿到新值，不会出现"写完读还是旧的"
        cache = after
        Log.d(TAG, "设置变更：${diff(before, after)}")

        writeScope.launch {
            try {
                appContext.settingsDataStore.edit { prefs -> prefs.writeFrom(after) }
                Log.v(TAG, "设置已落盘：${diff(before, after)}")
            } catch (e: Exception) {
                // 落盘失败不影响本次使用（内存里已是新值），但重启后会回到旧值 —— 必须让排查者看得见
                Log.e(TAG, "设置落盘失败（本次运行内仍然生效，重启后会丢失）：${e.message}", e)
            }
        }
    }

    // ===== 便利 setter（调用方不必自己写 copy）=====

    fun setBeautyEnabled(enabled: Boolean) = update { it.copy(beautyEnabled = enabled) }

    fun setFilter(filterName: String) = update { it.copy(filterName = filterName) }

    fun setCompositionType(typeName: String) = update { it.copy(compositionType = typeName) }

    fun setTimerSeconds(seconds: Int) = update { it.copy(timerSeconds = seconds.coerceAtLeast(0)) }

    /** 设置滤镜强度百分比（入参自动收敛到 0~100）。 */
    fun setFilterIntensity(percent: Int) = update { it.copy(filterIntensity = percent.coerceIn(0, 100)) }

    /** 开/关构图就绪自动拍摄（M5-05）。 */
    fun setAutoCaptureEnabled(enabled: Boolean) = update { it.copy(autoCaptureEnabled = enabled) }

    /** 稳定选优开关（2026-10-03）：见 [Settings.stableShotEnabled] */
    fun setStableShotEnabled(enabled: Boolean) = update { it.copy(stableShotEnabled = enabled) }

    /** 智能自动取景开关（2026-10-04）：见 [Settings.smartFramerEnabled] */
    fun setSmartFramerEnabled(enabled: Boolean) = update { it.copy(smartFramerEnabled = enabled) }

    /** 拍摄模式（2026-10-05）：见 [Settings.shootingMode]；只存枚举名 */
    fun setShootingMode(mode: ShootingMode) = update { it.copy(shootingMode = mode.name) }

    /** 开/关一键轻修（M6-08）。 */
    fun setAutoEnhanceEnabled(enabled: Boolean) = update { it.copy(autoEnhanceEnabled = enabled) }

    /** 开/关水印（M7-02）。 */
    fun setWatermarkEnabled(enabled: Boolean) = update { it.copy(watermarkEnabled = enabled) }

    /** 设置自定义水印文字（空串 = 用机身型号）。 */
    fun setWatermarkText(text: String) = update { it.copy(watermarkText = text.trim()) }

    // ===== 序列化 =====

    /** 比较前后差异，用于日志（只列出真正变化的字段）。 */
    private fun diff(before: Settings, after: Settings): String {
        val changes = mutableListOf<String>()
        if (before.beautyEnabled != after.beautyEnabled) {
            changes += "美颜 ${before.beautyEnabled} → ${after.beautyEnabled}"
        }
        if (before.filterName != after.filterName) {
            changes += "滤镜 ${before.filterName} → ${after.filterName}"
        }
        if (before.compositionType != after.compositionType) {
            changes += "辅助线 ${before.compositionType} → ${after.compositionType}"
        }
        if (before.timerSeconds != after.timerSeconds) {
            changes += "倒计时 ${before.timerSeconds}s → ${after.timerSeconds}s"
        }
        if (before.filterIntensity != after.filterIntensity) {
            changes += "滤镜强度 ${before.filterIntensity}% → ${after.filterIntensity}%"
        }
        if (before.autoCaptureEnabled != after.autoCaptureEnabled) {
            changes += "自动拍摄 ${before.autoCaptureEnabled} → ${after.autoCaptureEnabled}"
        }
        if (before.autoEnhanceEnabled != after.autoEnhanceEnabled) {
            changes += "一键轻修 ${before.autoEnhanceEnabled} → ${after.autoEnhanceEnabled}"
        }
        if (before.stableShotEnabled != after.stableShotEnabled) {
            changes += "稳定选优 ${before.stableShotEnabled} → ${after.stableShotEnabled}"
        }
        if (before.smartFramerEnabled != after.smartFramerEnabled) {
            changes += "智能自动取景 ${before.smartFramerEnabled} → ${after.smartFramerEnabled}"
        }
        if (before.shootingMode != after.shootingMode) {
            changes += "拍摄模式 ${before.shootingMode} → ${after.shootingMode}"
        }
        if (before.watermarkEnabled != after.watermarkEnabled) {
            changes += "水印 ${before.watermarkEnabled} → ${after.watermarkEnabled}"
        }
        if (before.watermarkText != after.watermarkText) {
            changes += "水印文字「${before.watermarkText}」→「${after.watermarkText}」"
        }
        return if (changes.isEmpty()) "(无字段变化)" else changes.joinToString("，")
    }

    private fun Preferences.toSettings(): Settings = Settings(
        beautyEnabled = this[KEY_BEAUTY_ENABLED] ?: DEFAULT.beautyEnabled,
        filterName = this[KEY_FILTER_NAME] ?: DEFAULT.filterName,
        compositionType = this[KEY_COMPOSITION_TYPE] ?: DEFAULT.compositionType,
        timerSeconds = this[KEY_TIMER_SECONDS] ?: DEFAULT.timerSeconds,
        filterIntensity = this[KEY_FILTER_INTENSITY] ?: DEFAULT.filterIntensity,
        autoCaptureEnabled = this[KEY_AUTO_CAPTURE] ?: DEFAULT.autoCaptureEnabled,
        autoEnhanceEnabled = this[KEY_AUTO_ENHANCE] ?: DEFAULT.autoEnhanceEnabled,
        stableShotEnabled = this[KEY_STABLE_SHOT] ?: DEFAULT.stableShotEnabled,
        smartFramerEnabled = this[KEY_SMART_FRAMER] ?: DEFAULT.smartFramerEnabled,
        shootingMode = this[KEY_SHOOTING_MODE] ?: DEFAULT.shootingMode,
        watermarkEnabled = this[KEY_WATERMARK_ENABLED] ?: DEFAULT.watermarkEnabled,
        watermarkText = this[KEY_WATERMARK_TEXT] ?: DEFAULT.watermarkText
    )

    private fun MutablePreferences.writeFrom(settings: Settings) {
        this[KEY_BEAUTY_ENABLED] = settings.beautyEnabled
        this[KEY_FILTER_NAME] = settings.filterName
        this[KEY_COMPOSITION_TYPE] = settings.compositionType
        this[KEY_TIMER_SECONDS] = settings.timerSeconds
        this[KEY_FILTER_INTENSITY] = settings.filterIntensity
        this[KEY_AUTO_CAPTURE] = settings.autoCaptureEnabled
        this[KEY_AUTO_ENHANCE] = settings.autoEnhanceEnabled
        this[KEY_STABLE_SHOT] = settings.stableShotEnabled
        this[KEY_SMART_FRAMER] = settings.smartFramerEnabled
        this[KEY_SHOOTING_MODE] = settings.shootingMode
        this[KEY_WATERMARK_ENABLED] = settings.watermarkEnabled
        this[KEY_WATERMARK_TEXT] = settings.watermarkText
    }
}
