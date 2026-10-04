package com.zhimei.camera.filter.gl

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import com.zhimei.camera.filter.FilterMatrices
import com.zhimei.camera.filter.FilterProcessor.FilterType
import com.zhimei.camera.filter.LutSampler
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.util.concurrent.Executor

/**
 * GPU 滤镜处理器（M5-01）。
 *
 * 实现 CameraX 的 [SurfaceProcessor]，在**独立渲染线程**上用 OpenGL ES 对相机帧做色彩矩阵滤镜，
 * 结果直接送给预览。相比 CPU 逐像素处理，GPU 渲染开销极低，可实现「切滤镜预览立刻变色」。
 *
 * ## 数据流
 * ```
 * 相机帧 → SurfaceTexture(OES 纹理) → 片元着色器(色彩矩阵) → 输出 Surface → 预览
 * ```
 * - [onInputSurface]：CameraX 要一个"输入 Surface"接收相机帧 → 我们提供 SurfaceTexture 的 Surface
 * - [onOutputSurface]：CameraX 给出"输出 Surface"（即预览） → 我们渲染到这里
 * - 两者**都到齐**才启动渲染（调用顺序不保证，故用暂存 + 齐了再起）
 *
 * ## 设计要点
 * - **色彩矩阵来自 [FilterMatrices]**：与 CPU 拍照路径同一套，保证「预览与成片一致」。
 * - **切换滤镜只改 uniform**（[setFilter]）：不重建 GL 资源，切滤镜几乎零开销 → 满足验收「切滤镜立刻变色」。
 * - 渲染循环用 `SurfaceTexture.onFrameAvailable` + `wait/notify` 驱动，无帧时不空转（省电）。
 * - 本类方法可跨线程调用；GL 资源只在渲染线程访问。
 *
 * ## 日志级别
 * - `i`：渲染启动/结束（里程碑）
 * - `d`：滤镜切换、Surface 提供结果
 * - `w`：单帧渲染异常（可继续）
 * - `e`：EGL/着色器失败（GPU 滤镜不可用，预览将无滤镜，但 App 不崩）
 *
 * ## ⚠️ 真机验证
 * GPU 渲染结果**无法在编译期验证**。真机上需确认：① 预览有色彩变化；② 画面方向正确
 * （若上下颠倒，翻转 [TEX_COORDS] 的 v 值）。
 */
class GlFilterProcessor(private val executor: Executor) : SurfaceProcessor {

    companion object {
        private const val TAG = "GlFilterProcessor"

        /** 全屏四边形的顶点（TRIANGLE_STRIP：左下 → 右下 → 左上 → 右上） */
        private val QUAD_COORDS = floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f
        )

        /**
         * 纹理坐标（标准顺序，与 [QUAD_COORDS] 的顶点一一对应：左下/右下/左上/右上）。
         *
         * ★ 旋转、翻转、宽高比校正**全部交给 [uTexMatrix]**（2026-09-24 比例修复）：
         * 相机 sensor 出的帧是横向的（如 1920x1080），竖屏预览需要旋转 90°；
         * 这个变换由 CameraX 经 [SurfaceOutput.updateTransformMatrix] 复合进
         * `SurfaceTexture.getTransformMatrix` 的结果里，shader 里用矩阵变换纹理坐标即可。
         * 此前"全屏四边形直接采样 + 手写 v 翻转"的做法没有旋转 → 画面被拉伸变形。
         */
        private val TEX_COORDS = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            uniform mat3 uColorMatrix;
            uniform vec3 uColorOffset;
            uniform sampler2D uLut;
            uniform float uLutSize;
            uniform float uLutIntensity;
            uniform float uLutTileCount;

            // 3D LUT 的 2D 展开图采样坐标：b 定位瓦片，(r,g) 定位瓦片内像素
            vec2 lutUv(float r, float g, float b) {
                float tileX = mod(b, uLutTileCount);
                float tileY = floor(b / uLutTileCount);
                float tileSize = 1.0 / uLutTileCount;
                float u = (tileX + (r * (uLutSize - 1.0) + 0.5) / uLutSize) * tileSize;
                float v = (tileY + (g * (uLutSize - 1.0) + 0.5) / uLutSize) * tileSize;
                return vec2(u, v);
            }

            // 三线性采样：相邻两个蓝层各取一次，再按蓝方向插值
            vec3 applyLut(vec3 color) {
                float blue = color.b * (uLutSize - 1.0);
                float b0 = floor(blue);
                float b1 = min(b0 + 1.0, uLutSize - 1.0);
                float bf = blue - b0;
                vec3 low = texture2D(uLut, lutUv(color.r, color.g, b0)).rgb;
                vec3 high = texture2D(uLut, lutUv(color.r, color.g, b1)).rgb;
                return mix(low, high, bf);
            }

            void main() {
                vec4 c = texture2D(uTexture, vTexCoord);
                vec3 rgb = clamp(uColorMatrix * c.rgb + uColorOffset, 0.0, 1.0);
                // LUT 与色彩矩阵可叠加：强度 0 时完全不启用（不增加开销分支）
                if (uLutIntensity > 0.001) {
                    rgb = mix(rgb, applyLut(rgb), uLutIntensity);
                }
                // ★ alpha 固定 1.0（2026-09-24 排查黑屏时确认）：samplerExternalOES 的 alpha
                //   通道在部分机型上可能返回 0，直接用 `c.a` 会让画面变透明 ——
                //   相机预览永远是不透明的，固定 1.0 更稳。
                gl_FragColor = vec4(rgb, 1.0);
            }
        """

        private fun createFloatBuffer(data: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(data.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply { put(data); position(0) }

        /**
         * 3×3 行主序矩阵 → 列主序（转置）（纯函数，供单元测试直接调用）。
         *
         * ## 为什么必须转置（🔴 2026-09-24 预览全黑的根因）
         * **OpenGL ES 2.0 的 `glUniformMatrix3fv` 不支持 `transpose=true`** ——
         * 传入 true 会产生 `GL_INVALID_OPERATION` 且 **uniform 根本不会被更新**
         * （保持默认值全 0），于是着色器里 `uColorMatrix * c.rgb` 恒为 0 → 预览全黑。
         * （桌面版 OpenGL 支持 transpose，ES 规范明确要求 false —— 当年的写法在桌面能跑，上真机就黑。）
         * 正确做法：把行主序数据转置成列主序后，以 `transpose=false` 上传。
         *
         * @param m 行主序 9 元素（[m0,m1,m2, m3,m4,m5, m6,m7,m8]）
         */
        fun transpose3x3(m: FloatArray): FloatArray {
            require(m.size == 9) { "矩阵应为 9 个元素，实际 ${m.size}" }
            val out = FloatArray(9)
            transposeInto(m, out)
            return out
        }

        /** 把行主序 3×3 矩阵 [src] 转置写入 [dst]（渲染线程每帧调用，不分配对象）。 */
        fun transposeInto(src: FloatArray, dst: FloatArray) {
            for (row in 0 until 3) {
                for (col in 0 until 3) {
                    dst[col * 3 + row] = src[row * 3 + col]
                }
            }
        }
    }

    // ===== 跨线程状态 =====
    private val stateLock = Any()
    private var pendingInput: SurfaceRequest? = null

    /**
     * 待接入的**所有**输出表面（★ 可能不止一个，见 2026-10-04 修「视频无法拍」）。
     *
     * 当 effect 目标是 `PREVIEW | VIDEO_CAPTURE` 时，CameraX 对两路输出**各回调一次**
     * `onOutputSurface`。旧实现只存一个字段，第二次回调把第一次覆盖掉（或反之），
     * 导致**后到的那路一帧都收不到** → 录像写出 `ERROR_NO_VALID_DATA`。
     */
    private var pendingOutputs: MutableList<SurfaceOutput> = mutableListOf()

    private var started = false

    // ===== 色彩矩阵状态（M5-01；强度由 M5-03 引入）=====
    /** 滤镜的**原始**矩阵（未经强度缩放），[setFilter] 时更新 */
    @Volatile
    private var baseMatrix = FilterMatrices.glColorMatrixFor(FilterType.NONE)

    @Volatile
    private var baseOffset = FilterMatrices.glColorOffsetFor(FilterType.NONE)

    /**
     * 滤镜强度（0~1，M5-03 调色盘滑杆）。
     *
     * ★ **同时**作用于色彩矩阵与 LUT —— 拖到 0 必须是完全原图；
     * 若只降 LUT，"原图"上仍残留一层矩阵色调，与用户预期不符。
     */
    @Volatile
    private var filterIntensity = 1f

    /** 按当前强度缩放后的**生效**矩阵（渲染线程每帧读取，故 @Volatile） */
    @Volatile
    private var colorMatrix = baseMatrix

    @Volatile
    private var colorOffset = baseOffset

    // ===== LUT 状态（M5-01 第 2 步）=====
    /** 待上传的 LUT 像素（null 表示暂无）。@Volatile：任意线程写、渲染线程读 */
    @Volatile
    private var pendingLut: IntArray? = null

    /** 待上传 LUT 的每通道级数 */
    @Volatile
    private var pendingLutSize = 0

    /** 是否有新 LUT 待上传纹理（渲染线程消费后置 false） */
    @Volatile
    private var lutDirty = false

    /** LUT 是否启用（[setLut] 置真、[clearLut] 置假）；应用强度统一取 [filterIntensity] */
    @Volatile
    private var lutEnabled = false

    // ===== GL 资源（仅渲染线程访问）=====
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    /**
     * 帧回调专用线程（2026-09-25 修帧率）。
     *
     * ★ 为什么单独开一条：CameraX 的 SurfaceProcessor 是**背压式**的 ——
     *   我们处理完一帧、交还 buffer，相机才会出下一帧。
     *   此前帧回调挂在**主线程**，主线程一忙（UI 刷新、AI 结果处理、弹窗动画），
     *   回调就被推迟 → 渲染循环唤醒晚 → 背压 → 实测相机被压到 **24.7fps**（而非 30fps）。
     *   换成专用轻量线程后，回调只做一次 notify，延迟与主线程解耦。
     */
    private var frameCallbackThread: HandlerThread? = null

    private var running = false
    private var egl: EglEnv? = null

    private var textureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null

    /**
     * 一路输出表面（★ 2026-10-04 引入，替代原来的单个 boundOutput/outputWidth/outputHeight）。
     *
     * @param source    CameraX 给的 SurfaceOutput，每帧要用它 `updateTransformMatrix` 复合该路变换
     * @param surface   从 source 取出的原始 Surface（EGL 已包装，此处仅留引用便于排查）
     * @param eglIndex  在 [EglEnv] 里的绘制目标下标（makeCurrent / swapBuffers 用）
     */
    private class OutputSlot(
        val source: SurfaceOutput,
        @Suppress("unused") val surface: Surface,
        val eglIndex: Int
    ) {
        val width: Int get() = source.size.width
        val height: Int get() = source.size.height
    }

    /** 当前已接入的输出路（预览 1 路、录像时 2 路）。渲染线程写读，另用 [outputLock] 保护跨线程读。 */
    private val boundOutputs = mutableListOf<OutputSlot>()
    private val outputLock = Any()

    /**
     * 纹理采样矩阵（每帧刷新，预分配避免分配对象）：
     * [texMatrix] 存 `SurfaceTexture.getTransformMatrix` 的结果，
     * [finalTexMatrix] 存经 [SurfaceOutput.updateTransformMatrix] 复合
     * CameraX 旋转/裁剪后的最终矩阵（两者不能是同一数组）。
     */
    private val texMatrix = FloatArray(16)
    private val finalTexMatrix = FloatArray(16)

    /** 相机帧回调计数（监控用：持续为 0 说明帧没到达 GPU 输入链路） */
    private val frameCallbackCount = java.util.concurrent.atomic.AtomicInteger(0)

    private var program = 0
    private var posLoc = 0
    private var texLoc = 0
    private var texMatrixLoc = 0
    private var matrixLoc = 0
    private var offsetLoc = 0
    private var samplerLoc = 0
    private var lutSamplerLoc = 0
    private var lutSizeLoc = 0
    private var lutIntensityLoc = 0
    private var lutTileCountLoc = 0
    private var lutTextureId = 0

    /**
     * 1×1 占位纹理（GL_TEXTURE_2D，白色）。
     *
     * 用途见 [drawFrame] 的 LUT else 分支注释：sampler2D 类型的 uLut 必须始终
     * 指向一个绑定了 GL_TEXTURE_2D 的单元，否则 glDrawArrays 报 INVALID_OPERATION。
     */
    private var placeholderTexId = 0

    private val quadBuffer = createFloatBuffer(QUAD_COORDS)
    private val texBuffer = createFloatBuffer(TEX_COORDS)

    /**
     * 列主序颜色矩阵的上传缓冲（预分配，避免每帧分配对象）。
     * 每帧由 [drawFrame] 从行主序的 [colorMatrix] 转置写入。
     */
    private val colorMatrixColumnMajor = FloatArray(9)

    private val frameLock = Object()
    private var frameAvailable = false

    /**
     * 切换滤镜（可在任意线程调用）。只更新 uniform 值，下次 draw 即生效。
     */
    fun setFilter(type: FilterType) {
        baseMatrix = FilterMatrices.glColorMatrixFor(type)
        baseOffset = FilterMatrices.glColorOffsetFor(type)
        refreshMatrices()
        Log.d(TAG, "GPU 滤镜切换: ${type.displayName}（强度=${(filterIntensity * 100).toInt()}%）")
    }

    /**
     * 设置滤镜强度（0~1，可在任意线程调用，M5-03）。
     *
     * 强度**同时**作用于色彩矩阵与 LUT：`0` = 完全原图，`1` = 完整效果。
     * 改变强度只更新 uniform（不重建任何 GL 资源），故拖动滑杆时预览实时跟手。
     */
    fun setIntensity(value: Float) {
        filterIntensity = value.coerceIn(0f, 1f)
        refreshMatrices()
    }

    /** 按当前强度重算生效矩阵（任意线程可调；@Volatile 保证渲染线程可见）。 */
    private fun refreshMatrices() {
        colorMatrix = FilterMatrices.scaleGlMatrix(baseMatrix, filterIntensity)
        colorOffset = FilterMatrices.scaleGlOffset(baseOffset, filterIntensity)
    }

    override fun onInputSurface(request: SurfaceRequest) {
        synchronized(stateLock) { pendingInput = request }
        Log.d(TAG, "收到输入 Surface 请求: ${request.resolution}")
        maybeStart()
    }

    /**
     * ★★ 注意本方法**可能被调用多次**（2026-10-04 修「视频无法拍」的根因所在）。
     *
     * 官方文档原文：`onOutputSurface` 的说明是 "Invoked when CameraX provides output
     * **Surface(s)** for drawing processed frames"，且"CameraX may provide new output
     * Surface before requesting to close the existing one"。
     *
     * 也就是说：**effect 目标含几路输出，本方法就被回调几次**（预览 1 次 + 录像 1 次）。
     * 我们把每一次都收进 [pendingOutputs] —— 渲染循环会**逐路各画一帧**，
     * 保证预览与录像两条路都能拿到处理后的画面。
     *
     * 旧实现只保留最后一个（或第一个）表面，是"录像能录、但录出来是空的"的直接原因。
     */
    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        val alreadyStarted: Boolean
        synchronized(stateLock) {
            alreadyStarted = started
            // ★ 无论渲染是否已启动，都先收进 pendingOutputs：
            //   - 未启动：maybeStart() 会连它一起带走；
            //   - 已启动：渲染循环的 drainPendingLateOutputs() 会补接它。
            //   这样即使"渲染线程的 handler 尚未就绪"这段极小窗口内到达，也不会丢。
            if (pendingOutputs.none { it === surfaceOutput }) {
                pendingOutputs.add(surfaceOutput)
            }
        }
        Log.d(TAG, "收到输出 Surface: ${surfaceOutput.size}（已启动=$alreadyStarted）")
        if (!alreadyStarted) {
            maybeStart()
        } else {
            // ★ 渲染已启动后才到的输出（典型的第二路：录像 surface）：
            //   唤醒渲染循环去补接 —— EGL 表面只能在渲染线程创建。
            synchronized(frameLock) { frameLock.notifyAll() }
        }
    }

    /**
     * 输入/输出都到齐时，启动渲染线程。
     *
     * ★ 注意：这里只要"输入 + **至少一路**输出"就够启动，**不等第二路**。
     *   因为两路输出的到达顺序不保证，若死等两路会把启动时机推迟到不可预期；
     *   而先到的那路立刻开画没有副作用 —— 第二路到达后会由 [attachLateOutput] 补接上。
     */
    private fun maybeStart() {
        val input: SurfaceRequest
        val outputs: List<SurfaceOutput>
        synchronized(stateLock) {
            if (started) return
            val i = pendingInput ?: return
            if (pendingOutputs.isEmpty()) return
            started = true
            input = i
            outputs = pendingOutputs.toList()
            pendingInput = null
            pendingOutputs = mutableListOf()
        }
        Log.i(TAG, "输入/${outputs.size} 路输出就绪，启动 GPU 渲染线程")
        val t = HandlerThread("GlFilterRender").apply { start() }
        thread = t
        handler = Handler(t.looper)
        handler?.post { setupAndRun(input, outputs) }
    }

    /** 渲染线程入口：建 EGL → 编译着色器 → 建纹理 → 提供输入 Surface → 进渲染循环。 */
    private fun setupAndRun(input: SurfaceRequest, outputs: List<SurfaceOutput>) {
        val e = EglEnv()
        if (!e.init()) {
            Log.e(TAG, "EGL 初始化失败，GPU 滤镜不可用（预览将无滤镜，App 正常运行）")
            // ★ 必须走 cleanupGl() 而不是直接 return（2026-09-23 体检 🟠-5）：
            //   `thread?.quitSafely()` 只写在 cleanupGl() 里，而 cleanupGl() 原本只在
            //   renderLoop() 跑到末尾时才执行。从这里直接 return —— 渲染循环根本没进去 ——
            //   会让 HandlerThread("GlFilterRender") 连同它的 Looper / MessageQueue **永久存活**；
            //   且 `running` 恒为 false，[stop] 只置标志 + notify，永远叫不醒一个没进循环的线程。
            cleanupGl()
            return
        }
        egl = e

        // ★★ 先把输出表面接进来并 makeCurrent，**再**建着色器与纹理（2026-10-05 真机修复）。
        //
        // 为什么顺序不能反：GL 的绝大多数调用（`glCreateShader` / `glGenTextures` / `glTexImage2D` …）
        // 都要求当前线程"有 current 的 context **和** surface"。
        // - 旧版 `EglEnv.init(surface)` 是在 init 内部就 `eglMakeCurrent` 了，所以紧接着建 program 没问题；
        // - 2026-10-04 改成支持多输出后 `init()` 不再建 surface（因为两路输出的到达顺序不保证），
        //   但这里仍然先建 program → 就是在**没有 current surface** 的情况下编译着色器。
        //
        // 真机症状极具特征（照这个特征一眼就能认出来）：
        //   顶点与片元着色器**同时**失败，且 info log **为空** ——
        //   空 log 说明编译根本没真正发生，而不是"着色器代码写错了"。
        //
        // ★★ 后果远不止"没滤镜"，而是**整个取景功能全废**：
        //   本处理器拿不到可用的 GL 管线就不会 `provideSurface`（提前 cleanup 返回）→
        //   CameraX 等够 5 秒报 `Cannot complete surfaceList within 5000` →
        //   相机配置超时 → **预览黑屏 + ImageAnalysis 一帧都不来**（AI 引导/主体检测全部停摆）。
        //   排查时容易误判成"模型坏了/分析器没注册"，其实是相机压根没配起来。
        for (output in outputs) {
            attachOutput(output)
        }
        if (!e.makeCurrentAt(0)) {
            Log.e(TAG, "eglMakeCurrent 失败，GPU 滤镜不可用")
            cleanupGl()
            return
        }
        // ★ 冒烟自检：确认 context 真的生效了。
        //   `glGetString(GL_VERSION)` 在"没有 current context"时返回 null ——
        //   一行判空就能把上面那类问题在源头拦住，比等到 CameraX 报超时早得多。
        val glVersion = GLES20.glGetString(GLES20.GL_VERSION)
        if (glVersion == null) {
            Log.e(TAG, "GL 上下文未生效（glGetString(GL_VERSION)=null），GPU 滤镜不可用")
            cleanupGl()
            return
        }
        Log.d(TAG, "EGL 已就绪：${e.targetCount} 路输出，第 0 路已设为 current，GL=$glVersion")

        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        if (program == 0) {
            Log.e(TAG, "着色器编译链接失败，GPU 滤镜不可用")
            // 同理交给 cleanupGl() 统一收尾：它内部对 egl / program / 纹理都有判空与幂等保护，
            // 顺带也把"已 release 的 EglEnv 留在字段里"这个隐患一并消除。
            cleanupGl()
            return
        }
        posLoc = GLES20.glGetAttribLocation(program, "aPosition")
        texLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        texMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
        matrixLoc = GLES20.glGetUniformLocation(program, "uColorMatrix")
        offsetLoc = GLES20.glGetUniformLocation(program, "uColorOffset")
        samplerLoc = GLES20.glGetUniformLocation(program, "uTexture")
        lutSamplerLoc = GLES20.glGetUniformLocation(program, "uLut")
        lutSizeLoc = GLES20.glGetUniformLocation(program, "uLutSize")
        lutIntensityLoc = GLES20.glGetUniformLocation(program, "uLutIntensity")
        lutTileCountLoc = GLES20.glGetUniformLocation(program, "uLutTileCount")

        // 外部纹理（相机帧经 SurfaceTexture 送入）
        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        textureId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        // 1×1 白色占位纹理（给未启用 LUT 时的 uLut sampler 提供类型匹配的绑定，见 drawFrame）
        val phIds = IntArray(1)
        GLES20.glGenTextures(1, phIds, 0)
        placeholderTexId = phIds[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, placeholderTexId)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE,
            ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).put(byteArrayOf(-1, -1, -1, -1)).position(0)
        )
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(textureId)
        // ★★ 必须显式设置 buffer 尺寸（2026-09-24 真机黑屏**根因**修复，🔴🔴）：
        //   SurfaceTexture 的默认 buffer 尺寸是 **1×1**。不设置的话，生产者（CameraX）
        //   根本无法把相机帧写进来 —— `onFrameAvailable` 永不触发、纹理始终为空，
        //   渲染循环只能每 1 秒空转一次（真机日志里"每 1 秒出现一次的 GL error 0x501"
        //   正是它等超时后空跑 updateTexImage 的痕迹），预览表现为**全黑**。
        //   ★ 尺寸要用**输入**分辨率（相机实际输出给我们的尺寸），不是预览的输出尺寸。
        //   实测本机：输入 1920x1080（横），输出 1080x1920（竖）—— 两者宽高相反。
        val inSize = input.resolution
        st.setDefaultBufferSize(inSize.width, inSize.height)
        Log.i(TAG, "输入 SurfaceTexture 已配置: buffer=${inSize.width}x${inSize.height}")
        // ★ 帧回调挂**专用线程**（2026-09-25 修帧率）：既不能用渲染线程（它阻塞在
        //   renderLoop 里，回调永不执行），也不能用主线程（主线程繁忙会压低帧率）。
        val cbThread = HandlerThread("GlFilterFrameCb").apply { start() }
        frameCallbackThread = cbThread
        st.setOnFrameAvailableListener({
            val n = frameCallbackCount.incrementAndGet()
            if (n <= 3 || n % 600 == 0) Log.d(TAG, "收到相机帧回调（第 $n 次）")
            synchronized(frameLock) {
                frameAvailable = true
                frameLock.notifyAll()
            }
        }, Handler(cbThread.looper))
        surfaceTexture = st

        val inSurface = Surface(st)
        inputSurface = inSurface

        // ★ 逐路输出表面**已在前面接入**（必须先于着色器与纹理创建，见上方那段注释）。
        //   这里不再重复接入：`addTarget` 虽然对同一 Surface 幂等，但重复调用会让代码
        //   看上去"两处都在接线"，后人改一处漏一处就会踩坑。
        input.provideSurface(inSurface, executor) { result ->
            Log.d(TAG, "输入 Surface 已提供: resultCode=${result.resultCode}, " +
                    "输入尺寸=${inSize.width}x${inSize.height}, 输出路数=${egl?.targetCount}")
        }

        running = true
        renderLoop()
    }

    /**
     * 把一个输出表面接入渲染（可在渲染循环运行中调用，用于补接后到的输出）。
     *
     * 渲染线程内调用。每路输出存进 [boundOutputs] 的一个 [OutputSlot]：
     * - `source`（SurfaceOutput 引用）：每帧用它的 `updateTransformMatrix` 复合该路旋转/裁剪；
     * - `eglIndex`：在 [EglEnv] 里的绘制目标下标，渲染该路时用它 makeCurrent / swapBuffers；
     * - 尺寸直接从 `source.size` 取，按各自尺寸设 viewport。
     */
    private fun attachOutput(output: SurfaceOutput) {
        val outSurface = output.getSurface(executor) { event ->
            if (event.eventCode == SurfaceOutput.Event.EVENT_REQUEST_CLOSE) {
                Log.d(TAG, "某路输出请求关闭（渲染继续，其它路不受影响）")
            }
        }
        val idx = egl?.addTarget(outSurface) ?: -1
        if (idx < 0) {
            Log.e(TAG, "输出表面接入 EGL 失败，该路将收不到画面")
            return
        }
        synchronized(outputLock) {
            boundOutputs.add(OutputSlot(output, outSurface, idx))
        }
        Log.i(TAG, "输出已接入（第 ${idx + 1} 路，尺寸=${output.size.width}x${output.size.height}）")
    }

    /**
     * 补接渲染启动后**才到达**的输出（典型的第二路）。
     *
     * 由 `onOutputSurface` 在 `started == true` 时投递到渲染线程执行 ——
     * 必须在渲染线程加，因为要操作 EGL 表面（GL 资源只能在渲染线程访问）。
     */
    private fun attachLateOutput(output: SurfaceOutput) {
        synchronized(outputLock) {
            if (boundOutputs.any { it.source === output }) return
        }
        attachOutput(output)
    }

    /** 渲染循环：等新帧 → 更新纹理 → 逐路各绘制一次 → 提交。 */
    private fun renderLoop() {
        Log.i(TAG, "GPU 渲染循环开始: 输出路数=${egl?.targetCount}")
        while (running) {
            synchronized(frameLock) {
                var waited = 0L
                while (running && !frameAvailable && waited < 1000L) {
                    try {
                        frameLock.wait(100L)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                    waited += 100L
                }
                frameAvailable = false
            }
            if (!running) break

            // ★ 渲染期间新到的输出（第二路）在这里补接 —— 保证录像那条路一定被接上
            drainPendingLateOutputs()

            try {
                surfaceTexture?.updateTexImage()
            } catch (e: Throwable) {
                Log.w(TAG, "updateTexImage 失败，跳过本帧", e)
                continue
            }

            val st = surfaceTexture
            if (st == null) continue
            val slots = synchronized(outputLock) { boundOutputs.toList() }
            if (slots.isEmpty()) continue
            // ★ 逐路各画一帧、各交换一次（2026-10-04 修「视频无法拍」）：
            //   ① 纹理采样矩阵**逐路分开算** —— 预览与录像的分辨率/裁剪不同，
            //      SurfaceOutput.updateTransformMatrix 给出的复合变换也不同，
            //      共用一份会让其中一路拉伸变形（2026-09-24 比例修复的同类坑）。
            //   ② viewport 用**该路自己的**输出尺寸（预览 1080x1920、录像可能 3840x2160）。
            //   ③ EGL 是单上下文多表面：makeCurrentAt 切到该路 → 画 → swapBuffersAt 提交。
            for (slot in slots) {
                val e = egl ?: break
                if (!e.makeCurrentAt(slot.eglIndex)) continue
                GLES20.glViewport(0, 0, slot.width.coerceAtLeast(1), slot.height.coerceAtLeast(1))
                st.getTransformMatrix(texMatrix)
                slot.source.updateTransformMatrix(finalTexMatrix, texMatrix)
                drawFrame()
                e.swapBuffersAt(slot.eglIndex)
            }
        }
        cleanupGl()
    }

    /** 把渲染启动后新到的输出接到渲染链路上（渲染线程内调用）。 */
    private fun drainPendingLateOutputs() {
        val late: List<SurfaceOutput>
        synchronized(stateLock) {
            if (pendingOutputs.isEmpty()) return
            late = pendingOutputs.toList()
            pendingOutputs = mutableListOf()
        }
        for (o in late) attachLateOutput(o)
    }

    /** 画一帧：全屏四边形 + 外部纹理 + 色彩矩阵。调用前须已 makeCurrent 并设好 viewport。 */
    private fun drawFrame() {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)

        quadBuffer.position(0)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, quadBuffer)
        GLES20.glEnableVertexAttribArray(posLoc)

        texBuffer.position(0)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, texBuffer)
        GLES20.glEnableVertexAttribArray(texLoc)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(samplerLoc, 0)
        // ★ 纹理采样矩阵（2026-09-24 比例修复）：含 SurfaceTexture 的 y 翻转与
        //   CameraX 复合的 90° 旋转/裁剪，shader 里用它变换纹理坐标（见 VERTEX_SHADER）。
        GLES20.glUniformMatrix4fv(texMatrixLoc, 1, false, finalTexMatrix, 0)
        // ★★ transpose 必须为 false（🔴 2026-09-24 预览全黑根因之一）：GLES 2.0 不支持 true，
        //   传 true 会产生 GL_INVALID_OPERATION 且 uniform 不被更新（保持全 0）→ 画面全黑。
        //   行主序 → 列主序的转置在 CPU 侧手工完成（transposeInto），写入预分配缓冲避免每帧分配。
        transposeInto(colorMatrix, colorMatrixColumnMajor)
        GLES20.glUniformMatrix3fv(matrixLoc, 1, false, colorMatrixColumnMajor, 0)
        GLES20.glUniform3fv(offsetLoc, 1, colorOffset, 0)

        // LUT（M5-01 第 2 步）：有则绑定到纹理单元 1 并应用；无则强度置 0（着色器跳过）
        if (lutDirty) {
            uploadLutTexture()
            lutDirty = false
        }
        GLES20.glUniform1f(lutSizeLoc, pendingLutSize.toFloat())
        GLES20.glUniform1f(lutTileCountLoc, LutSampler.TILE_COUNT.toFloat())
        // 强度统一取 filterIntensity（M5-03）：仅"已启用且纹理已上传"时应用，否则系数 0（着色器跳过）
        if (lutEnabled && lutTextureId != 0) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTextureId)
            GLES20.glUniform1i(lutSamplerLoc, 1)
            GLES20.glUniform1f(lutIntensityLoc, filterIntensity)
        } else {
            // ★★ uLut 必须始终指向一个绑定了 GL_TEXTURE_2D 的纹理单元（🔴 2026-09-24
            //   预览全黑根因之二）：uLut 是 sampler2D 且从不赋值时默认指向 unit 0，
            //   而 unit 0 上是 EXTERNAL_OES 相机纹理 ——「同一纹理单元出现两种类型的
            //   sampler」是 GL 禁止状态，glDrawArrays 会直接报 GL_INVALID_OPERATION，
            //   一帧都画不出来。故这里把 uLut 固定到 unit 1，并绑一张 1×1 占位纹理
            //   保证类型匹配；强度为 0 时着色器不会真正采样它，无性能与视觉影响。
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, placeholderTexId)
            GLES20.glUniform1i(lutSamplerLoc, 1)
            GLES20.glUniform1f(lutIntensityLoc, 0f)
        }

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(texLoc)
    }

    /** 渲染循环退出后的 GL 清理（渲染线程内调用）。 */
    private fun cleanupGl() {
        try {
            synchronized(outputLock) { boundOutputs.clear() }
            surfaceTexture?.setOnFrameAvailableListener(null)
            surfaceTexture?.release()
            surfaceTexture = null
            inputSurface?.release()
            inputSurface = null
            if (lutTextureId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(lutTextureId), 0)
                lutTextureId = 0
            }
            if (placeholderTexId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(placeholderTexId), 0)
                placeholderTexId = 0
            }
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
            egl?.release()
            egl = null
        } catch (e: Exception) {
            Log.e(TAG, "GL 资源清理异常", e)
        }
        thread?.quitSafely()
        frameCallbackThread?.quitSafely()
        frameCallbackThread = null
        Log.i(TAG, "GPU 渲染资源已清理")
    }

    /** 停止渲染（任意线程可调）。 */
    fun stop() {
        running = false
        synchronized(frameLock) { frameLock.notifyAll() }
    }

    // ===== LUT（M5-01 第 2 步）=====

    /**
     * 设置 LUT（可在任意线程调用）。渲染线程会在下一帧上传纹理并应用。
     *
     * @param pixels ARGB 行主序像素，长度须为 `(8×lutSize)²`
     * @param lutSize 每通道级数（如 64）
     */
    fun setLut(pixels: IntArray, lutSize: Int) {
        pendingLut = pixels
        pendingLutSize = lutSize
        lutDirty = true
        lutEnabled = true
        Log.d(TAG, "GPU LUT 已设置: 级数=$lutSize, 像素数=${pixels.size}")
    }

    /**
     * 停用 LUT（保留已上传纹理，仅置启用标记为假，着色器即跳过）。
     * 比删纹理更简单，且便于再次启用。
     */
    fun clearLut() {
        lutEnabled = false
        Log.d(TAG, "GPU LUT 已停用")
    }

    /** 上传 LUT 纹理（★ 仅渲染线程调用）。 */
    private fun uploadLutTexture() {
        val pixels = pendingLut ?: return
        val lutSize = pendingLutSize
        if (lutSize <= 0) return

        val imageSize = LutSampler.imageSizeFor(lutSize)
        val needed = imageSize * imageSize
        if (pixels.size < needed) {
            Log.w(TAG, "LUT 像素数不足: 需要 $needed, 实际 ${pixels.size}，已跳过上传")
            return
        }

        if (lutTextureId == 0) {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            lutTextureId = ids[0]
        }

        val buffer = IntBuffer.allocate(needed)
        buffer.put(pixels, 0, needed)
        buffer.position(0)

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTextureId)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
            imageSize, imageSize, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer
        )
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        Log.i(TAG, "LUT 纹理已上传: ${imageSize}x$imageSize (级数=$lutSize)")
    }

    // ===== 着色器工具 =====

    private fun createProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc) ?: return 0
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        if (fs == 0) {
            GLES20.glDeleteShader(vs)
            return 0
        }
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (status[0] != GLES20.GL_TRUE) {
            Log.e(TAG, "着色器链接失败: ${GLES20.glGetProgramInfoLog(prog)}")
            GLES20.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            Log.e(TAG, "着色器编译失败(type=$type): ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }
}
