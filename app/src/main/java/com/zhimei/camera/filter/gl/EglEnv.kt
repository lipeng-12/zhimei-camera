package com.zhimei.camera.filter.gl

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.util.Log
import android.view.Surface

/**
 * EGL 环境管理（M5-01 GPU 滤镜管线）。
 *
 * 负责 OpenGL ES 的「显示-上下文-绘制表面」三件套：创建、绑定为当前、交换缓冲、销毁。
 * 渲染线程内使用，**不跨线程共享**。
 *
 * ## 为什么要有它
 * GPU 渲染不是"调用一个 API 就画好了"，必须先建立 EGL 环境（相当于给 GPU 开一块工作区），
 * 把要渲染的目标 Surface 绑上去，画完再 `eglSwapBuffers` 提交。这套样板代码集中在此。
 *
 * ## ★★ 为什么支持**多个**绘制表面（2026-10-04 修「视频无法拍」）
 * 当 CameraEffect 的目标是 `PREVIEW | VIDEO_CAPTURE` 时，CameraX 会为**两路**输出
 * 分别回调 `onOutputSurface`（官方文档原文："CameraX provides the output **Surface(s)**"，
 * 见 [androidx.camera.core.SurfaceProcessor#onOutputSurface]）。
 * 只有一个 `EGLSurface` 时，渲染循环只能把帧画进先到的那个 surface，
 * 后到的录像 surface **一帧都收不到** → 编码器拿不到数据 →
 * 停止时 Finalize 报 `ERROR_NO_VALID_DATA`，用户看到"录制时间太短，未生成视频"
 * （但界面上红点与计时器都正常，极具迷惑性）。
 *
 * 正解：**一个 EGLContext 可以绑定多个 EGLSurface**，逐帧对每路各画一次、各交换一次。
 * 因此本类持有 `List<Pair<Surface, EGLSurface>>`，对外提供 [makeCurrentAt] / [swapBuffersAt]。
 *
 * ## 日志级别
 * - `d`：创建成功、新增/移除绘制表面
 * - `e`：任一步失败（EGL 各调用用返回值报错而非抛异常，必须逐个判）
 */
class EglEnv {

    companion object {
        private const val TAG = "EglEnv"
    }

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null

    /**
     * 绘制目标表面列表（★ 可能是 2 个：预览 + 录像）。
     *
     * 用 `Pair<Surface, EGLSurface>`：`second` 是 EGL 包装，`first` 是原始 Surface ——
     * 需要它来判定"同一个 Surface 是否已包装过"（EGL14 没有反查 API）。
     */
    private val targets = mutableListOf<Pair<Surface, EGLSurface>>()

    /** 已创建 EGL 表面的数量 */
    val targetCount: Int get() = targets.size

    /**
     * 初始化 EGL 上下文（**不建绘制表面**）。
     *
     * ★ 与旧版 `init(outputSurface)` 的区别：以前必须在初始化时就知道唯一的输出表面；
     *   现在上下文先建好，输出表面由 [addTarget] 按 CameraX 的回调顺序逐个加进来
     *   —— 因为两路输出的到达顺序是不保证的。
     *
     * @return 是否成功；失败时已释放中间资源，可安全重试或放弃
     */
    fun init(): Boolean {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) {
            Log.e(TAG, "eglGetDisplay 失败")
            return false
        }

        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            Log.e(TAG, "eglInitialize 失败 (error=0x${Integer.toHexString(EGL14.eglGetError())})")
            release()
            return false
        }

        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) ||
            numConfigs[0] <= 0 || configs[0] == null
        ) {
            Log.e(TAG, "eglChooseConfig 失败，找不到合适的 EGLConfig")
            release()
            return false
        }
        config = configs[0]

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (context == EGL14.EGL_NO_CONTEXT) {
            Log.e(TAG, "eglCreateContext 失败 (error=0x${Integer.toHexString(EGL14.eglGetError())})")
            release()
            return false
        }

        Log.d(TAG, "EGL 上下文初始化成功 (ES2)")
        return true
    }

    /**
     * 新增一个绘制目标表面。返回它在 [targets] 中的下标；失败返回 -1。
     *
     * ★ 同一个 Surface 重复调用是**幂等**的（返回既有下标）——
     *   CameraX 在管线重配时可能对同一个输出再回调一次，
     *   不判重会重复 `eglCreateWindowSurface`，既浪费又可能让旧表面泄漏。
     */
    fun addTarget(outputSurface: Surface): Int {
        if (display == EGL14.EGL_NO_DISPLAY) return -1
        targets.indexOfFirst { it.first == outputSurface }.let { if (it >= 0) return it }

        val cfg = config
        if (cfg == null) {
            Log.e(TAG, "新增绘制目标失败：EGLConfig 未就绪")
            return -1
        }
        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        val eglSurface = EGL14.eglCreateWindowSurface(display, cfg, outputSurface, surfaceAttribs, 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            Log.e(TAG, "eglCreateWindowSurface 失败 (error=0x${Integer.toHexString(EGL14.eglGetError())})")
            return -1
        }
        targets.add(outputSurface to eglSurface)
        Log.d(TAG, "新增绘制目标：当前共 ${targets.size} 路")
        return targets.size - 1
    }

    /** 把第 [index] 个绘制目标绑为当前线程的当前环境，并设好该路的 viewport 尺寸由调用方负责。 */
    fun makeCurrentAt(index: Int): Boolean {
        if (display == EGL14.EGL_NO_DISPLAY || context == EGL14.EGL_NO_CONTEXT) return false
        val eglSurface = targets.getOrNull(index)?.second ?: return false
        val ok = EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
        if (!ok) Log.e(TAG, "eglMakeCurrent($index) 失败 (error=0x${Integer.toHexString(EGL14.eglGetError())})")
        return ok
    }

    /** 提交第 [index] 个绘制目标的绘制结果（双缓冲交换）。 */
    fun swapBuffersAt(index: Int): Boolean {
        if (display == EGL14.EGL_NO_DISPLAY) return false
        val eglSurface = targets.getOrNull(index)?.second ?: return false
        val ok = EGL14.eglSwapBuffers(display, eglSurface)
        if (!ok) Log.w(TAG, "eglSwapBuffers($index) 失败 (error=0x${Integer.toHexString(EGL14.eglGetError())})")
        return ok
    }

    /** 是否已有可用绘制目标（渲染循环据此决定能否开画）。 */
    fun hasTarget(): Boolean = targets.isNotEmpty() && display != EGL14.EGL_NO_DISPLAY

    /** 释放全部 EGL 资源。幂等。 */
    fun release() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
            )
            for ((_, eglSurface) in targets) {
                if (eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(display, eglSurface)
                }
            }
            targets.clear()
            if (context != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(display, context)
                context = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglTerminate(display)
            display = EGL14.EGL_NO_DISPLAY
            Log.d(TAG, "EGL 资源已释放")
        }
        config = null
    }
}
