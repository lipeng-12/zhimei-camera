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
 * ## 日志级别
 * - `d`：创建成功
 * - `e`：任一步失败（EGL 各调用用返回值报错而非抛异常，必须逐个判）
 */
class EglEnv {

    companion object {
        private const val TAG = "EglEnv"
    }

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var config: EGLConfig? = null

    /**
     * 初始化 EGL，并把 [outputSurface] 作为绘制目标。
     *
     * @return 是否成功；失败时已释放中间资源，可安全重试或放弃
     */
    fun init(outputSurface: Surface): Boolean {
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

        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        surface = EGL14.eglCreateWindowSurface(display, config, outputSurface, surfaceAttribs, 0)
        if (surface == EGL14.EGL_NO_SURFACE) {
            Log.e(TAG, "eglCreateWindowSurface 失败 (error=0x${Integer.toHexString(EGL14.eglGetError())})")
            release()
            return false
        }

        if (!makeCurrent()) {
            release()
            return false
        }

        Log.d(TAG, "EGL 初始化成功 (ES2)")
        return true
    }

    /** 把本环境的 context 与绘制表面绑为当前线程的当前环境。 */
    fun makeCurrent(): Boolean {
        if (display == EGL14.EGL_NO_DISPLAY || surface == EGL14.EGL_NO_SURFACE) return false
        val ok = EGL14.eglMakeCurrent(display, surface, surface, context)
        if (!ok) Log.e(TAG, "eglMakeCurrent 失败 (error=0x${Integer.toHexString(EGL14.eglGetError())})")
        return ok
    }

    /** 提交绘制结果（双缓冲交换）。 */
    fun swapBuffers(): Boolean {
        if (display == EGL14.EGL_NO_DISPLAY || surface == EGL14.EGL_NO_SURFACE) return false
        val ok = EGL14.eglSwapBuffers(display, surface)
        if (!ok) Log.w(TAG, "eglSwapBuffers 失败 (error=0x${Integer.toHexString(EGL14.eglGetError())})")
        return ok
    }

    /** 释放全部 EGL 资源。幂等。 */
    fun release() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
            )
            if (surface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, surface)
                surface = EGL14.EGL_NO_SURFACE
            }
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
