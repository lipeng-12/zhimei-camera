package com.zhimei.camera.ai.level

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * 水平仪（2026-09-30，对齐 Doka/Mola 的「水平校正条」）。
 *
 * 读重力传感器算手机**绕镜头光轴的倾斜角（roll）**，供 UI 画水平参考线：
 * 歪了把线画斜 + 提示，摆正变绿。
 *
 * ## roll 的计算
 * 竖屏拍照（手机接近竖直）时，重力向量在设备坐标系的 (gx, gy) 上投影：
 * - 手机正立：`g = (0, -9.8, 0)`
 * - 手机逆时针倾斜 θ：`g = (g·sinθ, -g·cosθ, 0)`
 * 故 `roll = atan2(gx, -gy)`。
 *
 * ## ★ 俯仰过大时不显示（重要）
 * 俯拍（镜头朝下）时重力主要落在 z 轴，`(gx, gy)` 的投影很小 ——
 * 此时算出的 roll **不可靠**（微小噪声会被放大成巨大角度）。
 * 因此用 [isNearVertical]（`|gy|/g` 是否够大）做闸门，俯仰过大时直接**隐藏**水平条，
 * 而不是给一个乱跳的数字。
 *
 * ## 传感器选型
 * 优先 `TYPE_GRAVITY`（系统已滤除线性加速度）；不支持则退回 `TYPE_ACCELEROMETER`
 * 并做一阶低通滤波（否则走路/手抖时读数会抖）。
 *
 * ## 线程
 * [start]/[stop] 在主线程；[SensorEventListener] 回调在注册线程（主线程），可直接刷 UI。
 *
 * ## 日志
 * - `i`：启动成功（一次性）
 * - `w`：设备无可用传感器（降级：不显示水平条）
 * - 不在 [onSensorChanged] 打日志（高频回调）
 */
class LevelMonitor(
    context: Context,
    private val onRollChanged: (rollDeg: Float, visible: Boolean) -> Unit
) : SensorEventListener {

    companion object {
        private const val TAG = "LevelMonitor"

        /** 认为「已水平」的容差（度）：小于它判为摆正（变绿） */
        const val LEVEL_TOLERANCE_DEG = 1.5f

        /** `|gy|/g` 低于此值视为俯仰过大（俯拍/仰拍），roll 不可靠 → 隐藏 */
        const val NEAR_VERTICAL_MIN_RATIO = 0.80f

        /** roll 变化小于此值不回调（避免高频重绘，也顺带滤掉噪声） */
        const val MIN_CHANGE_DEG = 0.4f

        /**
         * 重力向量 → 倾斜角（度）（纯函数，供单元测试直接调用）。
         *
         * @param gx 设备 x 轴重力分量（向右为正）
         * @param gy 设备 y 轴重力分量（向上为正）
         * @return 有符号角度：0 = 正立；正/负分别对应两个方向的倾斜
         */
        fun rollDegrees(gx: Float, gy: Float): Float {
            if (gx == 0f && gy == 0f) return 0f
            return Math.toDegrees(atan2(gx.toDouble(), -gy.toDouble())).toFloat()
        }

        /**
         * 手机是否接近竖直（纯函数，供单元测试直接调用）。
         *
         * @return true = 竖直（roll 可信）；false = 俯仰过大（应隐藏水平条）
         */
        fun isNearVertical(gx: Float, gy: Float, gz: Float): Boolean {
            val g = sqrt(gx * gx + gy * gy + gz * gz)
            if (g < 1f) return false // 明显不是重力读数（自由落体/异常）
            return abs(gy) / g >= NEAR_VERTICAL_MIN_RATIO
        }

        /** 是否已摆正（纯函数） */
        fun isLevel(rollDeg: Float): Boolean = abs(rollDeg) <= LEVEL_TOLERANCE_DEG
    }

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    /** 优先重力传感器；不支持时退回加速度计 */
    private val gravitySensor: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)

    private val fallbackSensor: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private val usingFallback: Boolean = gravitySensor == null && fallbackSensor != null

    private val sensor: Sensor? = gravitySensor ?: fallbackSensor

    private var started = false
    private var lastRoll = Float.NaN
    private var lastVisible = false

    /** 加速度计模式的低通滤波缓存 */
    private var fx = 0f
    private var fy = 0f
    private var fz = 0f
    private var hasFilter = false

    /** 是否可用（设备有重力或加速度传感器） */
    val isAvailable: Boolean get() = sensor != null

    fun start() {
        if (started) return
        val sm = sensorManager
        val s = sensor
        if (sm == null || s == null) {
            Log.w(TAG, "设备无重力/加速度传感器，水平条不可用（降级不显示）")
            return
        }
        started = sm.registerListener(this, s, SensorManager.SENSOR_DELAY_UI)
        Log.i(
            TAG,
            if (started) "水平仪已启动：传感器=${s.name}（${if (usingFallback) "加速度计+低通" else "重力"}）"
            else "水平仪注册失败（降级不显示）"
        )
    }

    fun stop() {
        if (!started) return
        sensorManager?.unregisterListener(this)
        started = false
        Log.d(TAG, "水平仪已停止")
    }

    override fun onSensorChanged(event: SensorEvent) {
        var gx = event.values.getOrElse(0) { 0f }
        var gy = event.values.getOrElse(1) { 0f }
        var gz = event.values.getOrElse(2) { 0f }

        // 加速度计含线性加速度，做一阶低通（α=0.2）压掉手抖
        if (usingFallback) {
            if (!hasFilter) {
                fx = gx; fy = gy; fz = gz; hasFilter = true
            } else {
                fx += 0.2f * (gx - fx)
                fy += 0.2f * (gy - fy)
                fz += 0.2f * (gz - fz)
            }
            gx = fx; gy = fy; gz = fz
        }

        // 俯仰过大：roll 不可靠 → 隐藏（只在状态变化时回调一次）
        if (!isNearVertical(gx, gy, gz)) {
            if (lastVisible) {
                lastVisible = false
                lastRoll = Float.NaN
                onRollChanged(0f, false)
            }
            return
        }

        val roll = rollDegrees(gx, gy)
        val changed = !lastVisible || lastRoll.isNaN() || abs(roll - lastRoll) >= MIN_CHANGE_DEG
        if (!changed) return
        lastRoll = roll
        lastVisible = true
        onRollChanged(roll, true)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
