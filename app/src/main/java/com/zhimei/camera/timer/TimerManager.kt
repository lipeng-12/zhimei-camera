package com.zhimei.camera.timer

import android.os.CountDownTimer
import android.util.Log

/**
 * 倒计时管理器 - 支持自定义秒数
 */
class TimerManager {

    companion object {
        private const val TAG = "TimerManager"
        const val TIMER_OFF = 0
        const val MIN_SECONDS = 1
        const val MAX_SECONDS = 60
    }

    interface TimerCallback {
        fun onTick(secondsRemaining: Int)
        fun onFinish()
        fun onCancel()
    }

    private var countDownTimer: CountDownTimer? = null
    private var currentDuration = TIMER_OFF
    private var isRunning = false

    fun getCurrentDuration(): Int = currentDuration

    /**
     * 设置倒计时秒数（1-60秒）
     */
    fun setDuration(seconds: Int) {
        currentDuration = when {
            seconds <= TIMER_OFF -> TIMER_OFF
            seconds > MAX_SECONDS -> MAX_SECONDS
            else -> seconds
        }
        if (seconds > MAX_SECONDS || seconds < TIMER_OFF) {
            Log.w(TAG, "倒计时输入越界: 请求 $seconds 秒，已校正为 ${getDisplayText()} " +
                    "(合法范围 $MIN_SECONDS~$MAX_SECONDS)")
        } else {
            Log.d(TAG, "倒计时设置为: ${getDisplayText()}")
        }
    }

    /**
     * 切换模式：关闭 -> 3秒 -> 5秒 -> 10秒 -> 关闭
     */
    fun cycleTimerMode(): Int {
        currentDuration = when (currentDuration) {
            TIMER_OFF -> 3
            3 -> 5
            5 -> 10
            10 -> TIMER_OFF
            else -> TIMER_OFF
        }
        Log.d(TAG, "倒计时切换为: ${getDisplayText()}")
        return currentDuration
    }

    /**
     * 开始倒计时
     */
    fun start(callback: TimerCallback) {
        if (currentDuration == TIMER_OFF) {
            Log.d(TAG, "倒计时处于关闭状态，直接触发拍摄回调")
            callback.onFinish()
            return
        }

        cancel()

        val durationMs = currentDuration * 1000L
        countDownTimer = object : CountDownTimer(durationMs, 1000) {
            override fun onTick(millisUntilFinished: Long) {
                val seconds = (millisUntilFinished / 1000).toInt() + 1
                isRunning = true
                Log.v(TAG, "倒计时 tick: 剩余 ${millisUntilFinished}ms（显示 $seconds 秒）")
                callback.onTick(seconds)
            }

            override fun onFinish() {
                isRunning = false
                Log.d(TAG, "倒计时正常结束（总时长 ${durationMs}ms）")
                callback.onFinish()
            }
        }.start()

        isRunning = true
        Log.i(TAG, "倒计时开始: ${currentDuration}秒")
    }

    fun cancel() {
        if (isRunning || countDownTimer != null) {
            Log.d(TAG, "倒计时取消: 原定 ${getDisplayText()}")
        }
        countDownTimer?.cancel()
        countDownTimer = null
        isRunning = false
    }

    fun isCountingDown(): Boolean = isRunning

    fun getDisplayText(): String {
        return if (currentDuration == TIMER_OFF) "关闭" else "${currentDuration}秒"
    }

    fun release() {
        Log.d(TAG, "释放倒计时资源: 当前状态=${getDisplayText()}, 运行中=$isRunning")
        cancel()
    }
}
