package com.zhimei.camera.editor

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.slider.Slider
import com.zhimei.camera.R
import com.zhimei.camera.ai.subject.SubjectDetector
import com.zhimei.camera.databinding.ActivityEditorBinding
import com.zhimei.camera.filter.FilterProcessor
import com.zhimei.camera.image.ImageIo
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * 拍后编辑页（M6-01 骨架 → M6-02 几何编辑 → M6-03 参数与滤镜 → M6-06 智能裁剪）。
 *
 * ## 定位（规格理念：手动为主 + 可选轻修）
 * 用户从主界面相册按钮点进来，**在副本上**做轻量修改，**绝不覆盖原片**。
 * 现支持：左转/右转 90°、水平翻转、裁剪（含比例锁定 + 智能取框）、
 * 亮度/对比度/饱和度/锐度调节、9 种滤镜 + 强度。
 *
 * ## ★ 两条铁律
 * **① 编辑在降采样图上跑，导出在原始分辨率上重做。**
 * 屏幕上是 2048 的降采样图（快、省内存），但保存时重新按原分辨率解码原图，
 * 把同一套几何 + 同一套调色**重做一遍**。否则一张 4000×3000 的原片会被悄悄压成 2048，
 * 用户看到的就是"修完变糊了"，而且**无法补救**。
 *
 * **② 预览与导出走同一条处理链。**
 * 调色统一交给 [EditPipeline]（内部按 [EditPlan] 的步骤执行），
 * 这里只负责"什么时候渲染"与"账本怎么记"。
 * 两端各写一套处理顺序必然分叉，表现就是"屏幕上是我调的样子、存下来却不一样"。
 *
 * ## 渲染策略
 * 拖动滑杆时用 [DRAG_PREVIEW_SIZE] 的**低分辨率**结果做实时反馈（几十毫秒才跟得上手），
 * 松手后再按全尺寸重渲一次 —— 所以是"拖着略糊、松手变清晰"。
 * 渲染请求带序号：拖动会连着发很多次，**只有最新一次**真正执行，其余在进入线程时就被丢弃。
 *
 * ## 缓存与内存
 * - [orientedBitmap]：方向已应用、未裁剪（裁剪遮罩以它为准）
 * - [displayBitmap]：裁剪 + 调色后的最终显示
 * - [cropViewBitmap]：未裁剪 + 调色（裁剪模式下显示，这样调完色再进裁剪不会"颜色突然没了"）
 * ★ 调色为默认值时后两者会**复用 [orientedBitmap] 同一个对象**，不产生额外分配；
 * 一旦开始调色，最多同时存在 3 张 ≤2048 的位图（≈36MB）。
 * 回收统一走 [recycleIfTransient]（换图后同一张位图可能被多处引用）。
 *
 * ## 日志级别
 * - `i`：打开 / 载入完成 / 几何操作完成 / 渲染完成 / 保存成功 / 关闭
 * - `d`：模式切换、被忽略的重复操作、丢弃过期渲染、回收位图
 * - `w`：没有可保存的位图、降级导出、页面已结束而丢弃结果
 * - `e`：载入失败、渲染失败、保存失败
 */
class EditorActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "EditorActivity"

        private const val EXTRA_IMAGE_URI = "extra_image_uri"

        /** 屏幕展示用的最大边长（超过则降采样，避免大图 OOM） */
        private const val MAX_DECODE_SIZE = 2048

        /**
         * 导出时的最大边长。
         * 取 4096 而不是"无限"：常见手机原图 4000×3000 正好落在 4096 以内 → 不降采样（原画质）；
         * 更夸张的图（如 8000×6000）则降一档，避免 ARGB_8888 下 200MB 级别的分配。
         */
        private const val EXPORT_MAX_SIZE = 4096

        /**
         * 拖动滑杆时的实时预览最长边。
         *
         * 720 时一次完整调色（色彩矩阵 + 锐化 + 滤镜矩阵 + LUT）约几十毫秒，能跟得上手；
         * 用 2048 会到几百毫秒，拖动就变成"一顿一顿"。松手后会按全尺寸重渲，不会留下糊图。
         */
        private const val DRAG_PREVIEW_SIZE = 720

        private const val EXECUTOR_SHUTDOWN_TIMEOUT_MS = 500L

        /** 构造进入编辑页的 Intent。 */
        fun intent(context: Context, uri: Uri): Intent =
            Intent(context, EditorActivity::class.java)
                .putExtra(EXTRA_IMAGE_URI, uri.toString())
    }

    /** 渲染槽位：裁剪后的成品显示 / 裁剪时用的未裁剪显示。 */
    private enum class RenderSlot { CROPPED, UNCROPPED }

    /** 调节面板的一行（滑杆 + 数值 + 读写账本的存取器）。 */
    private class AdjustRow(
        val slider: Slider,
        val label: TextView,
        val read: () -> Int,
        val write: (Int) -> Unit
    )

    private lateinit var binding: ActivityEditorBinding

    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "editor-io").apply { isDaemon = true }
    }

    private var sourceUri: Uri? = null

    /** 原图真实像素尺寸（只读图片头得到），用于如实告知"裁剪后大约多少像素" */
    private var sourceWidth = 0
    private var sourceHeight = 0

    // ---- 账本（与分辨率无关，导出时靠它重做）----
    private var orientation: Orientation = Orientation.IDENTITY
    private var cropBox: CropBox = CropBox.FULL
    private var adjustments = EditAdjustments()
    private var editFilter = EditFilter.NONE

    // ---- 位图 ----
    private var orientedBitmap: Bitmap? = null
    private var displayBitmap: Bitmap? = null
    private var cropViewBitmap: Bitmap? = null

    private var cropMode = false

    /** 是否有阻塞式任务在跑（几何操作 / 裁剪 / 渲染 / 保存）。期间屏蔽一切新操作。 */
    private var busy = false

    /** 两个缓存是否与当前账本一致；不一致时切到对应模式需要重新渲染。 */
    private var displayDirty = true
    private var cropViewDirty = true

    /**
     * 渲染请求序号。拖动滑杆会连着发很多次请求，
     * 任务进入线程时先比一次序号：不是最新的就直接丢弃，**不浪费一次整图处理**。
     * ★ [beginBusy] 也会让它自增 —— 用来作废所有在途渲染，
     * 否则正在跑的渲染可能用过期的几何/参数覆盖掉刚提交的新状态。
     */
    private val renderTicket = AtomicInteger(0)

    // ---- 智能裁剪（M6-06）----

    /**
     * 主体检测器，**懒创建**（首次用到才加载模型，不让"打开编辑页"白白付这份开销）。
     * 检测线程独占使用，页面结束时释放。
     *
     * ★ `@Volatile` 不可省（2026-09-23 体检 🟠-6）：它在 **IO 线程**（[obtainSubjectDetector]）
     *   被赋值，而**主线程**在 [onDestroy] 里读它做 close。缺了它有两种坏结果：
     *   ① IO 线程稍后赋值，把主线程刚设的 `null` 覆盖回来 → 该检测器**永不 close**（native 泄漏）；
     *   ② 主线程读到的仍是过期 `null` → 同上。
     */
    @Volatile
    private var subjectDetector: SubjectDetector? = null

    /**
     * 最近一次检出的主体框（归一化，相对 [orientedBitmap]）。
     * ★ 与裁剪框一样：**旋转/翻转时必须跟着做同样的变换**，
     * 否则底图转过了、主体框还停在旧坐标系，智能裁剪会框到别的地方去。
     */
    private var subjectBox: CropBox? = null

    /** 检测是否在进行中（避免连点「智能」时重复跑模型）。 */
    private var detectingSubject = false

    /** 用户是否亲手调整过裁剪框。自动建议只在"用户还没动过"时才覆盖。 */
    private var cropBoxTouched = false

    /**
     * 主体识别请求序号。与 [renderTicket] 同一套路：
     * 底图一旦发生旋转/翻转（坐标系变了），在途的那次识别结果就必须作废 ——
     * 否则它带着**旧坐标系**的主体框回来，会把刚同步好的主体框覆盖成错的。
     */
    private val detectTicket = AtomicInteger(0)

    // ---- 消除去物（M6-07）----

    /** 是否处于消除模式。 */
    private var eraseMode = false

    /**
     * 累积待消除掩码（相对 [orientedBitmap] 全图坐标系，true = 待消除）。
     * ★ 与裁剪框、主体框一样是"要一起变的东西"：旋转/翻转时必须跟着做同样的变换，
     * 否则保存时按错位的掩码重做，消除的区域就跑偏了。
     */
    private var eraseMask: BooleanArray? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnBack.setOnClickListener {
            Log.d(TAG, "返回主界面")
            finish()
        }
        binding.btnSave.setOnClickListener { saveAsCopy() }

        binding.btnRotateLeft.setOnClickListener {
            runGeometryOp("左转90°", EditorGeometry::rotateBoxCcw, Orientation::rotatedCcw, ImageOps::rotateCcw, Inpaint::rotateMaskCcw)
        }
        binding.btnRotateRight.setOnClickListener {
            runGeometryOp("右转90°", EditorGeometry::rotateBoxCw, Orientation::rotatedCw, ImageOps::rotateCw, Inpaint::rotateMaskCw)
        }
        binding.btnFlipH.setOnClickListener {
            runGeometryOp(
                "水平翻转",
                EditorGeometry::flipBoxHorizontal,
                Orientation::flippedHorizontal,
                ImageOps::flipHorizontal,
                Inpaint::flipMaskHorizontal
            )
        }

        binding.btnCropCancel.setOnClickListener { exitCropMode(apply = false) }
        binding.btnCropConfirm.setOnClickListener { exitCropMode(apply = true) }
        binding.ratioChips.setOnCheckedStateChangeListener { _, checkedIds ->
            onRatioSelected(checkedIds.firstOrNull() ?: R.id.chipRatioFree)
        }
        binding.modeChips.setOnCheckedStateChangeListener { _, checkedIds ->
            onModeChanged(checkedIds.firstOrNull())
        }

        // 拖动裁剪框时只更新一行提示，不做任何重活 —— 这里手指每移动一下都会回调
        binding.cropOverlay.onBoxChanged = { box ->
            // 用户亲手拖过之后，自动建议就不再覆盖他的框（否则等于跟用户抢方向盘）
            cropBoxTouched = true
            showCropSize(box)
        }
        binding.btnSmartCrop.setOnClickListener { requestSmartCrop(auto = false) }

        // 消除模式（M6-07）
        binding.btnEraseClear.setOnClickListener {
            binding.eraseOverlay.clear()
            Log.d(TAG, "清除涂抹标记")
        }
        binding.btnEraseConfirm.setOnClickListener { exitEraseMode(apply = true) }
        binding.sliderEraseRadius.addOnChangeListener(object : Slider.OnChangeListener {
            override fun onValueChange(slider: Slider, value: Float, fromUser: Boolean) {
                binding.eraseOverlay.brushRadius = value
                binding.tvEraseRadius.text = value.roundToInt().toString()
                if (fromUser) Log.d(TAG, "笔刷半径设为 ${value.roundToInt()}")
            }
        })

        setupAdjustPanel()
        setupFilterPanel()

        binding.tvEditorHint.text = getString(currentHintRes())
        updatePanels()
        setToolsEnabled(false)

        val uriString = intent.getStringExtra(EXTRA_IMAGE_URI)
        Log.i(TAG, "编辑页打开: uri=$uriString")
        if (uriString == null) {
            Log.e(TAG, "缺少图片 URI，无法打开编辑页")
            showLoadFailed()
            return
        }
        sourceUri = Uri.parse(uriString)
        loadImage(sourceUri!!)
    }

    // ---------------------------------------------------------------- 载入

    /** 后台解码 + 主线程显示。 */
    private fun loadImage(uri: Uri) {
        binding.progressLoading.visibility = View.VISIBLE
        binding.tvEditorHint.text = getString(R.string.editor_loading)
        val startedAt = SystemClock.elapsedRealtime()

        ioExecutor.execute {
            // ★ 整段包 try/Throwable（2026-09-23 体检 🔴-4）：原先这一段**没有任何兜底** ——
            //   readImageSize / decodeSampled / readExifOrientation 任一处抛异常（文件损坏、OOM…），
            //   异常都会裸奔到 Executor 线程 → 进程被杀（闪退）；且进度条永不消失、页面卡死在"正在载入"。
            var decoded: Bitmap? = null
            try {
                val sourceSize = ImageIo.readImageSize(this, uri)
                decoded = ImageIo.decodeSampled(this, uri, MAX_DECODE_SIZE)
                val bitmap = decoded
                // ★ M7-03：相册导入的照片可能"像素躺着 + EXIF 标了方向"（本 App 拍的照片不会），
                //    这里把 EXIF 翻译成编辑页的方向账本，作为**初始方向**
                val exifValue = ImageIo.readExifOrientation(this, uri)
                val exifOrientation = ExifOrientation.fromExif(exifValue)
                runOnUiThread {
                    binding.progressLoading.visibility = View.GONE
                    if (isFinishing || isDestroyed) {
                        ImageOps.recycleIfNot(bitmap, null)
                        return@runOnUiThread
                    }
                    if (bitmap == null) {
                        showLoadFailed()
                        return@runOnUiThread
                    }
                    sourceWidth = sourceSize?.get(0) ?: bitmap.width
                    sourceHeight = sourceSize?.get(1) ?: bitmap.height
                    // EXIF 方向就是这个图片的"初始账本"：显示与导出都走同一套 applyOrientation
                    orientation = exifOrientation
                    cropBox = CropBox.FULL
                    adjustments = EditAdjustments()
                    editFilter = EditFilter.NONE
                    // 换图后旧主体框失效（坐标系是相对底图的），在途识别也一并作废
                    subjectBox = null
                    cropBoxTouched = false
                    detectTicket.incrementAndGet()
                    // 换图后旧消除掩码失效
                    eraseMask = null
                    eraseMode = false
                    clearBitmaps()
                    // 底图 = 原图按 EXIF 方向摆正一次（无方向要求时 applyOrientation 原样返回入参，不额外分配）
                    val base = ImageOps.applyOrientation(bitmap, exifOrientation)
                    if (base !== bitmap) {
                        // 转出了新位图 ⇒ 原图已无人引用，回收掉（12MP 的 ARGB 一份就是 48MB）
                        bitmap.recycle()
                    }
                    orientedBitmap = base
                    displayDirty = true
                    cropViewDirty = true
                    // 先给个即时反馈（此刻还没有任何调色，画面就是原图摆正后的样子）
                    binding.imagePreview.setImageBitmap(base)
                    syncAdjustUi()
                    syncFilterUi()
                    Log.i(
                        TAG,
                        "图片载入完成: 原图 ${sourceWidth}x${sourceHeight}, " +
                                "展示用 ${base.width}x${base.height}, " +
                                "EXIF=$exifValue（${ExifOrientation.name(exifValue)}）→ 初始方向=$exifOrientation, " +
                                "耗时=${SystemClock.elapsedRealtime() - startedAt}ms"
                    )
                    // 首屏也走同一套渲染流程：避免"首屏"与"后续"变成两条不同的代码路径
                    requestRender(RenderSlot.CROPPED, maxSize = 0, blocking = true, label = "首屏")
                }
            } catch (e: Throwable) {
                Log.e(TAG, "载入图片失败（耗时=${SystemClock.elapsedRealtime() - startedAt}ms）", e)
                // 已解出的位图没人接手，这里必须回收（12MP 一份就是 48MB）
                val d = decoded
                if (d != null && !d.isRecycled) d.recycle()
                runOnUiThread {
                    binding.progressLoading.visibility = View.GONE
                    if (!isFinishing && !isDestroyed) showLoadFailed()
                }
            }
        }
    }

    private fun showLoadFailed() {
        binding.progressLoading.visibility = View.GONE
        binding.tvEditorHint.text = getString(R.string.editor_load_failed)
        setToolsEnabled(false)
        Toast.makeText(this, R.string.editor_load_failed, Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------- 渲染

    /**
     * 请求渲染一帧。
     *
     * @param maxSize  最长边上限；≤0 表示按当前尺寸全渲染（"定稿"用）
     * @param blocking 是否会阻塞界面（几何/裁剪这类"必须等待"的操作）。
     *                 拖动滑杆时为 false —— 拖动期间界面必须保持可用。
     */
    private fun requestRender(slot: RenderSlot, maxSize: Int, blocking: Boolean, label: String) {
        val base = orientedBitmap ?: return
        if (blocking && !busy) beginBusy(getString(R.string.editor_processing))

        val ticket = renderTicket.incrementAndGet()
        // 快照：整帧渲染期间用同一套参数，避免渲染到一半账本被改
        val snapCrop = cropBox
        val snapAdjust = adjustments
        val snapFilter = editFilter
        val snapErase = eraseMask
        val startedAt = SystemClock.elapsedRealtime()

        ioExecutor.execute {
            if (ticket != renderTicket.get()) {
                Log.d(TAG, "渲染丢弃（已有更新的请求）: $label")
                if (blocking) releaseBusyLater()
                return@execute
            }

            var owned: Bitmap? = null
            var cur = base
            var out: Bitmap? = null
            try {
                // ① 消除在全图上做（裁剪之前），掩码是相对全图的
                if (snapErase != null) {
                    val inpainted = ImageOps.inpaint(cur, snapErase)
                    if (inpainted !== cur) {
                        cur = inpainted
                        owned = inpainted
                    }
                }
                // ② 裁剪
                if (slot == RenderSlot.CROPPED) {
                    val px = EditorGeometry.toPixelBox(snapCrop, base.width, base.height)
                    val cropped = ImageOps.crop(cur, px)
                    if (cropped !== cur) {
                        if (owned != null) owned!!.recycle() // 回收上一步的中间产物（可能是消除结果）
                        cur = cropped
                        owned = cropped
                    }
                }
                // ③ 低分辨率缩放（拖动预览用）
                if (maxSize > 0) {
                    val small = ImageOps.scaleTo(cur, maxSize)
                    if (small !== cur) {
                        if (owned != null) owned!!.recycle()
                        cur = small
                        owned = small
                    }
                }
                // ④ 调色
                out = EditPipeline.apply(cur, snapAdjust, snapFilter)
                // 中间图用完就回收；只有当它就是最终结果时才留着
                if (owned != null && owned !== out) owned!!.recycle()
            } catch (e: Throwable) {
                // ★ 改 Throwable（2026-09-23 体检 🔴-4）：渲染链是 OOM 高发区 ——
                //   每做一步非恒等变换（消除/裁剪/缩放/调色）就再分配一张等尺寸 ARGB 位图，
                //   而 OOM 属于 Error。原先 `catch (Exception)` 接不住 → 异常逃逸出 lambda，
                //   跳过后面的 `releaseBusyLater()`，让 busy 永久为 true（所有按钮永久变灰）。
                Log.e(TAG, "渲染失败: $label", e)
                val leftover = owned
                if (leftover != null && leftover !== out && !leftover.isRecycled) leftover.recycle()
            }

            val elapsed = SystemClock.elapsedRealtime() - startedAt
            val result = out
            if (result == null) {
                if (blocking) releaseBusyLater()
                return@execute
            }
            if (ticket != renderTicket.get()) {
                Log.d(TAG, "渲染结果已过期，丢弃: $label")
                // 回收必须回主线程做：判断"是否还有人引用"要看主线程那几个位图字段
                runOnUiThread {
                    recycleIfTransient(result)
                    if (blocking && busy) endBusy(currentHintRes())
                }
                return@execute
            }
            runOnUiThread { commitRender(slot, maxSize, result, label, elapsed, blocking, ticket) }
        }
    }

    /** 渲染结果落到对应槽位并显示。 */
    private fun commitRender(
        slot: RenderSlot,
        maxSize: Int,
        next: Bitmap,
        label: String,
        elapsedMs: Long,
        blocking: Boolean,
        ticket: Int
    ) {
        // ★ 主线程再比一次序号：从"任务做完"到"回调执行"之间，可能又发生了 beginBusy（几何操作）
        if (ticket != renderTicket.get()) {
            Log.d(TAG, "渲染完成前已被作废，丢弃: $label")
            recycleIfTransient(next)
            if (blocking && busy) endBusy(currentHintRes())
            return
        }
        if (isFinishing || isDestroyed) {
            Log.w(TAG, "页面已结束，丢弃「$label」的渲染结果")
            recycleIfTransient(next)
            return
        }
        val old = if (slot == RenderSlot.CROPPED) displayBitmap else cropViewBitmap
        if (slot == RenderSlot.CROPPED) displayBitmap = next else cropViewBitmap = next
        showCurrent()
        recycleIfTransient(old)
        // ★ 只有"全尺寸"渲染才算缓存可用 —— 拖动时的低分辨率结果不能标记为干净，
        //   否则下次切模式会把糊图当成最新状态显示出来
        if (maxSize <= 0) {
            if (slot == RenderSlot.CROPPED) displayDirty = false else cropViewDirty = false
        }
        if (blocking && busy) endBusy(currentHintRes())
        Log.i(
            TAG,
            "「$label」渲染完成: ${next.width}x${next.height}, 槽位=$slot, " +
                    "尺寸上限=${if (maxSize <= 0) "原尺寸" else maxSize.toString()}, 耗时=${elapsedMs}ms"
        )
    }

    private fun releaseBusyLater() {
        runOnUiThread { if (busy) endBusy(currentHintRes()) }
    }

    /** 提示行的"待机文案"：裁剪/消除模式下提示各自怎么操作，其他时候提示各面板能干什么。 */
    private fun currentHintRes(): Int =
        if (cropMode) R.string.editor_crop_hint
        else if (eraseMode) R.string.editor_erase_hint
        else R.string.editor_hint_geometry

    /** 把当前模式该显示的位图挂到 ImageView 上。 */
    private fun showCurrent() {
        val target = if (cropMode) cropViewBitmap else displayBitmap
        if (target != null && !target.isRecycled) binding.imagePreview.setImageBitmap(target)
    }

    // ---------------------------------------------------------------- 几何操作

    /**
     * 执行一次几何操作（左转/右转/翻转）。
     *
     * 三件事必须**作为一组**保持一致，否则预览就会跟"账本"对不上：
     * ① 位图转一次；② 方向状态更新（导出用）；③ 裁剪框跟着做同样的变换。
     */
    private fun runGeometryOp(
        label: String,
        rotateBox: (CropBox) -> CropBox,
        nextOrient: (Orientation) -> Orientation,
        applyBitmap: (Bitmap) -> Bitmap,
        mapMask: (BooleanArray, Int, Int) -> BooleanArray
    ) {
        val base = orientedBitmap ?: return
        if (busy) {
            Log.d(TAG, "「$label」被忽略：上一次操作尚未完成")
            return
        }
        val nextOrientation = nextOrient(orientation)
        val nextCrop = rotateBox(cropBox)
        // 底图要转了：在途的主体识别带的是旧坐标系，作废掉（回来时会被丢弃）
        detectTicket.incrementAndGet()
        beginBusy(getString(R.string.editor_processing))
        val startedAt = SystemClock.elapsedRealtime()

        ioExecutor.execute {
            // ★ try/Throwable 兜底（2026-09-23 体检 🔴-4）：applyBitmap 会再分配一张整图位图
            //   （12MP 旋转/翻转就是再要 48MB），是 OOM 高发点。原先**完全没有兜底** →
            //   异常裸奔杀进程；而且 [beginBusy] 之后再没人复位 busy，
            //   表现为**所有编辑按钮永久变灰**，用户只能退出重进。
            val newBase = try {
                applyBitmap(base)
            } catch (e: Throwable) {
                Log.e(TAG, "「$label」几何变换失败", e)
                runOnUiThread { if (busy) endBusy(currentHintRes()) }
                return@execute
            }
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            runOnUiThread {
                commitGeometry(label, base, newBase, nextOrientation, nextCrop, rotateBox, mapMask, elapsed)
            }
        }
    }

    /** 一组新的几何状态落地：更新账本、换底图、让两个显示缓存失效，然后重渲当前那个。 */
    private fun commitGeometry(
        label: String,
        oldBase: Bitmap,
        newBase: Bitmap,
        newOrientation: Orientation,
        newCrop: CropBox,
        mapBox: (CropBox) -> CropBox,
        mapMask: (BooleanArray, Int, Int) -> BooleanArray,
        elapsedMs: Long
    ) {
        if (isFinishing || isDestroyed) {
            Log.w(TAG, "页面已结束，丢弃「$label」的结果并回收位图")
            recycleIfTransient(newBase)
            recycleIfTransient(oldBase)
            return
        }
        orientation = newOrientation
        cropBox = newCrop
        // ★ 主体框必须与底图、裁剪框一起转（第四样）—— 漏了这一样，智能裁剪会框到别处
        subjectBox = subjectBox?.let { mapBox(it) }
        // ★ 消除掩码也要一起转（第五样），以旧底图尺寸作源、产出新底图尺寸
        eraseMask = eraseMask?.let { mapMask(it, oldBase.width, oldBase.height) }
        orientedBitmap = newBase
        displayDirty = true
        cropViewDirty = true
        if (cropMode) {
            binding.cropOverlay.setImageSize(newBase.width, newBase.height)
            binding.cropOverlay.cropBox = newCrop
        }
        // 换了底图，旧底图（可能正是当前显示的那张）在这里统一回收
        recycleIfTransient(oldBase)
        Log.i(
            TAG,
            "「$label」完成: 图 ${newBase.width}x${newBase.height}, 方向=$newOrientation, " +
                    "裁剪框=$newCrop, 主体框=${subjectBox ?: "无"}, 消除掩码=${if (eraseMask != null) "有" else "无"}, 耗时=${elapsedMs}ms"
        )
        // busy 保持到这次渲染结束 —— 中间不能让用户再发一个几何操作
        requestRender(
            if (cropMode) RenderSlot.UNCROPPED else RenderSlot.CROPPED,
            maxSize = 0,
            blocking = true,
            label = label
        )
    }

    // ---------------------------------------------------------------- 裁剪模式

    private fun enterCropMode() {
        val base = orientedBitmap ?: return
        if (busy) {
            Log.d(TAG, "进入裁剪模式被忽略：有阻塞任务在跑")
            return
        }
        cropMode = true
        // 新的一轮裁剪：用户还没动过框，自动建议可以覆盖
        cropBoxTouched = false
        binding.cropOverlay.setImageSize(base.width, base.height)
        binding.cropOverlay.aspectRatio = null
        binding.cropOverlay.cropBox = cropBox
        binding.cropOverlay.visibility = View.VISIBLE
        binding.ratioChips.check(R.id.chipRatioFree)
        Log.i(TAG, "进入裁剪模式: 图 ${base.width}x${base.height}, 当前裁剪框=$cropBox")
        // 还没裁过 → 主动识别主体并自动框住（验收："主体偏边的照片，进入后自动框住主体"）；
        // 已经裁过 → 尊重用户上次的结果，只在他点「智能」时才重新建议
        if (cropBox.isFull()) {
            requestSmartCrop(auto = true)
        }
        if (cropViewDirty || cropViewBitmap == null) {
            // 显示"未裁剪 + 已调色"的图：否则调完色再进裁剪会看到颜色突然没了
            requestRender(RenderSlot.UNCROPPED, maxSize = 0, blocking = true, label = "进入裁剪")
        } else {
            showCurrent()
        }
    }

    private fun exitCropMode(apply: Boolean) {
        if (!cropMode) return
        if (busy) {
            Log.d(TAG, "退出裁剪被忽略：有阻塞任务在跑")
            return
        }
        cropMode = false
        binding.cropOverlay.visibility = View.GONE
        val newCrop = binding.cropOverlay.cropBox
        if (apply && newCrop != cropBox) {
            cropBox = newCrop
            displayDirty = true
            Log.i(TAG, "裁剪确认: $newCrop")
        } else {
            Log.d(TAG, "退出裁剪未改变裁剪框（apply=$apply, 当前框=$cropBox）")
        }
        updatePanels()
        if (displayDirty || displayBitmap == null) {
            requestRender(RenderSlot.CROPPED, maxSize = 0, blocking = true, label = "退出裁剪")
        } else {
            showCurrent()
            binding.tvEditorHint.text = getString(currentHintRes())
        }
    }

    /** 比例 chip → 像素宽高比；`null` 表示自由。 */
    private fun ratioOf(chipId: Int): Float? = when (chipId) {
        R.id.chipRatioSquare -> 1f
        R.id.chipRatio4x3 -> 4f / 3f
        R.id.chipRatio3x4 -> 3f / 4f
        R.id.chipRatio16x9 -> 16f / 9f
        else -> null
    }

    /** 当前选中的裁剪比例（与遮罩上锁定的比例同源，避免两处各写一份判断）。 */
    private fun currentRatio(): Float? = ratioOf(binding.ratioChips.checkedChipId)

    /** 比例预设切换：自由 / 1:1 / 4:3 / 3:4 / 16:9。只改遮罩上的框，不需要重渲。 */
    private fun onRatioSelected(chipId: Int) {
        val ratio = ratioOf(chipId)
        if (!cropMode) {
            Log.d(TAG, "比例选择被忽略（不在裁剪模式）: chipId=$chipId")
            return
        }
        binding.cropOverlay.aspectRatio = ratio
        val base = orientedBitmap ?: return
        if (ratio == null) {
            Log.d(TAG, "裁剪比例：自由（保持当前框=$cropBox）")
            return
        }
        // 已识别到主体就按主体取框（换个比例也照样框得住主体），否则退回"居中最大"
        val suggested = subjectBox?.let { SmartCrop.suggest(it, ratio, base.width, base.height) }
        val box = suggested ?: EditorGeometry.ratioBox(ratio, base.width, base.height)
        binding.cropOverlay.cropBox = box
        showCropSize(box)
        Log.d(TAG, "裁剪比例：$ratio → 裁剪框=$box（按主体=${suggested != null}）")
    }

    // ---------------------------------------------------------------- 智能裁剪（M6-06）

    /**
     * 开始一次主体识别。**不设 busy**：识别只是"锦上添花"，
     * 不该把界面锁住几百毫秒（用户完全可以边等边手动拖框）。
     *
     * @param auto true = 进入裁剪模式时的自动建议（用户已动过框就不覆盖）；
     *             false = 用户主动点「智能」（无条件重新取框）
     */
    private fun requestSmartCrop(auto: Boolean) {
        val base = orientedBitmap ?: return
        if (!cropMode) {
            Log.d(TAG, "智能裁剪被忽略：不在裁剪模式 (auto=$auto)")
            return
        }
        if (detectingSubject) {
            Log.d(TAG, "智能裁剪被忽略：上一次识别尚未结束 (auto=$auto)")
            return
        }
        detectingSubject = true
        val ticket = detectTicket.incrementAndGet()
        val startedAt = SystemClock.elapsedRealtime()
        binding.btnSmartCrop.isEnabled = false
        binding.tvEditorHint.text = getString(R.string.editor_smart_detecting)
        Log.i(TAG, "智能裁剪：开始识别主体 (auto=$auto, 图 ${base.width}x${base.height})")

        ioExecutor.execute {
            // ★ try/Throwable 兜底（2026-09-23 体检 🔴-4）：这里首次会**现加载 15.6MB 主体模型**
            //   （SubjectDetector 构造 + detect），是 Error 的高发点。原先完全没有兜底 →
            //   异常裸奔杀进程；而且 detectingSubject 恒为 true，[setToolsEnabled] 里
            //   `!detectingSubject` 会让「智能」按钮**永久灰掉**。
            //   失败时按"未识别到主体"处理：既复位状态，也走既有的"保持当前裁剪框"降级路径。
            val detected = try {
                obtainSubjectDetector()?.let { detector ->
                    // 编辑页只有一张静态图，不需要时间平滑：每次识别都从头算
                    detector.reset()
                    detector.detect(base)
                }?.let { CropBox(it.left, it.top, it.right, it.bottom) }
            } catch (e: Throwable) {
                Log.e(TAG, "智能裁剪：主体识别失败，降级为不推荐（auto=$auto）", e)
                runOnUiThread { onSubjectDetected(null, auto, ticket, 0L) }
                return@execute
            }
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            runOnUiThread { onSubjectDetected(detected, auto, ticket, elapsed) }
        }
    }

    /** 懒创建主体检测器；模型不可用时返回 null（功能降级，不影响其它编辑操作）。 */
    private fun obtainSubjectDetector(): SubjectDetector? {
        val existing = subjectDetector
        if (existing != null) return if (existing.isAvailable) existing else null
        val created = SubjectDetector(this)
        subjectDetector = created
        return if (created.isAvailable) created else null
    }

    private fun onSubjectDetected(box: CropBox?, auto: Boolean, ticket: Int, elapsedMs: Long) {
        detectingSubject = false
        if (ticket != detectTicket.get()) {
            Log.d(TAG, "智能裁剪：结果已过期（期间底图发生旋转/翻转），丢弃 (耗时=${elapsedMs}ms)")
            return
        }
        if (isFinishing || isDestroyed) {
            Log.w(TAG, "编辑页已结束，丢弃主体识别结果")
            return
        }
        binding.btnSmartCrop.isEnabled = orientedBitmap != null

        if (box == null) {
            Log.w(TAG, "智能裁剪：未识别到主体（模型不可用或画面无人像），保持当前裁剪框，耗时=${elapsedMs}ms")
            binding.tvEditorHint.text = getString(R.string.editor_smart_none)
            return
        }
        subjectBox = box
        Log.i(TAG, "智能裁剪：识别到主体 $box，耗时=${elapsedMs}ms")
        applySubjectSuggestion(auto)
    }

    /**
     * 把主体框换算成建议裁剪框并套用到遮罩上。
     *
     * @param auto true = 自动建议，**用户手动调过框就不覆盖**（否则等于跟用户抢方向盘）
     */
    private fun applySubjectSuggestion(auto: Boolean) {
        val subject = subjectBox ?: return
        val base = orientedBitmap ?: return
        if (!cropMode) {
            Log.d(TAG, "主体框已记录，但不在裁剪模式，暂不套用")
            return
        }
        if (auto && cropBoxTouched) {
            Log.d(TAG, "自动建议跳过：用户已手动调整过裁剪框")
            return
        }
        val ratio = currentRatio()
        val box = SmartCrop.suggest(subject, ratio, base.width, base.height)
        if (box == null) {
            // 主体过小/过大/框过窄都属于"给不出靠谱建议"，安全降级为不动
            Log.w(TAG, "智能裁剪：本次不适合自动取框（主体=$subject），保持当前框")
            binding.tvEditorHint.text = getString(R.string.editor_smart_none)
            return
        }
        binding.cropOverlay.cropBox = box
        binding.tvEditorHint.text = getString(
            if (auto) R.string.editor_smart_applied else R.string.editor_smart_manual
        )
        Log.i(
            TAG,
            "智能裁剪：建议框=$box (auto=$auto, 比例=${ratio ?: "自由"}, 主体=$subject)"
        )
    }

    /**
     * 在提示行显示"裁剪后大约多少像素"。
     *
     * ★ 用**原图尺寸**换算，而不是屏幕上那张降采样图的尺寸 ——
     * 否则显示的数字只有实际成片的一半（成片是在原分辨率上重做的），等于误导用户。
     */
    private fun showCropSize(box: CropBox) {
        if (sourceWidth <= 0 || sourceHeight <= 0) return
        binding.tvEditorHint.text = getString(
            R.string.editor_crop_size,
            (box.width * sourceWidth).roundToInt(),
            (box.height * sourceHeight).roundToInt()
        )
    }

    // ---------------------------------------------------------------- 模式切换

    private fun onModeChanged(checkedId: Int?) {
        if (busy) {
            Log.d(TAG, "模式切换被忽略：上一次操作尚未完成")
            return
        }
        val wantCrop = checkedId == R.id.chipModeCrop
        val wantErase = checkedId == R.id.chipModeErase
        Log.d(TAG, "模式切换: checkedId=$checkedId, wantCrop=$wantCrop, wantErase=$wantErase")
        // 先退出旧模式，再进入新模式（裁剪与消除互斥，调节/滤镜是被动收起）
        if (!wantCrop && cropMode) exitCropMode(apply = false)
        if (!wantErase && eraseMode) exitEraseMode(apply = false)
        if (wantCrop && !cropMode) enterCropMode()
        if (wantErase && !eraseMode) enterEraseMode()
        binding.tvEditorHint.text = getString(currentHintRes())
        updatePanels()
    }

    /** 面板互斥：裁剪栏 / 消除栏 / 调节面板 / 滤镜面板 同时最多一个可见。 */
    private fun updatePanels() {
        val mode = binding.modeChips.checkedChipId
        val adjustOpen = !cropMode && !eraseMode && mode == R.id.chipModeAdjust
        val filterOpen = !cropMode && !eraseMode && mode == R.id.chipModeFilter
        binding.cropBar.visibility = if (cropMode) View.VISIBLE else View.GONE
        binding.eraseBar.visibility = if (eraseMode) View.VISIBLE else View.GONE
        binding.adjustPanel.visibility = if (adjustOpen) View.VISIBLE else View.GONE
        binding.filterPanel.visibility = if (filterOpen) View.VISIBLE else View.GONE
        // 裁剪/消除模式下让位给各自面板；调节/滤镜打开时几何行仍保留（常会连用）
        binding.geometryRow.visibility = if (cropMode || eraseMode) View.GONE else View.VISIBLE
    }

    // ---------------------------------------------------------------- 消除模式（M6-07）

    private fun enterEraseMode() {
        val base = orientedBitmap ?: return
        if (busy) {
            Log.d(TAG, "进入消除模式被忽略：有阻塞任务在跑")
            return
        }
        eraseMode = true
        binding.eraseOverlay.setImageSize(base.width, base.height)
        binding.eraseOverlay.clear() // 进入即清空上一轮的涂抹
        binding.eraseOverlay.visibility = View.VISIBLE
        Log.i(TAG, "进入消除模式: 图 ${base.width}x${base.height}")
        if (displayDirty || displayBitmap == null) {
            requestRender(RenderSlot.CROPPED, maxSize = 0, blocking = true, label = "进入消除")
        } else {
            showCurrent()
        }
    }

    /**
     * 退出消除模式。
     *
     * @param apply true = 应用当前涂抹（并入累积掩码、重渲填充）；false = 丢弃未完成的涂抹
     */
    private fun exitEraseMode(apply: Boolean) {
        if (!eraseMode) return
        val hasMarks = binding.eraseOverlay.hasMarks()
        if (apply && hasMarks) {
            val mask = binding.eraseOverlay.getMask()
            if (mask != null) {
                eraseMask = mergeMask(eraseMask, mask)
                Log.i(TAG, "应用消除: 累计掩码像素=${eraseMask!!.count { it }}")
                displayDirty = true
                cropViewDirty = true
            }
        }
        eraseMode = false
        binding.eraseOverlay.visibility = View.GONE
        binding.eraseOverlay.clear()
        updatePanels()
        if (apply && hasMarks) {
            requestRender(RenderSlot.CROPPED, maxSize = 0, blocking = true, label = "应用消除")
        } else {
            showCurrent()
            binding.tvEditorHint.text = getString(currentHintRes())
        }
    }

    /** 把本轮涂抹掩码并入累积掩码（两者同尺寸，逐像素 OR）。 */
    private fun mergeMask(acc: BooleanArray?, add: BooleanArray): BooleanArray {
        if (acc == null) return add
        val merged = BooleanArray(acc.size)
        for (i in acc.indices) merged[i] = acc[i] || add[i]
        return merged
    }

    // ---------------------------------------------------------------- 调节面板

    private fun setupAdjustPanel() {
        val rows = listOf(
            AdjustRow(
                binding.sliderBrightness, binding.tvBrightness,
                { adjustments.brightness }, { adjustments = adjustments.copy(brightness = it) }
            ),
            AdjustRow(
                binding.sliderContrast, binding.tvContrast,
                { adjustments.contrast }, { adjustments = adjustments.copy(contrast = it) }
            ),
            AdjustRow(
                binding.sliderSaturation, binding.tvSaturation,
                { adjustments.saturation }, { adjustments = adjustments.copy(saturation = it) }
            ),
            AdjustRow(
                binding.sliderSharpness, binding.tvSharpness,
                { adjustments.sharpness }, { adjustments = adjustments.copy(sharpness = it) }
            )
        )

        for (row in rows) {
            row.label.text = EditAdjustments.formatValue(row.read())
            row.slider.addOnChangeListener(object : Slider.OnChangeListener {
                override fun onValueChange(slider: Slider, value: Float, fromUser: Boolean) {
                    val v = value.roundToInt()
                    row.label.text = EditAdjustments.formatValue(v)
                    if (!fromUser) return
                    row.write(v)
                    // 拖动中：低分辨率实时反馈（不阻塞界面）
                    requestRender(RenderSlot.CROPPED, DRAG_PREVIEW_SIZE, blocking = false, label = "调节预览")
                }
            })
            row.slider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(slider: Slider) = Unit

                override fun onStopTrackingTouch(slider: Slider) {
                    // 松手：按全尺寸重渲一次，把拖动期间的糊图换掉
                    requestRender(RenderSlot.CROPPED, maxSize = 0, blocking = false, label = "调节定稿")
                }
            })
        }

        binding.btnResetAdjust.setOnClickListener {
            if (busy) {
                Log.d(TAG, "重置被忽略：上一次操作尚未完成")
                return@setOnClickListener
            }
            Log.i(TAG, "重置调节项: 原值=$adjustments")
            adjustments = EditAdjustments()
            syncAdjustUi()
            requestRender(RenderSlot.CROPPED, maxSize = 0, blocking = false, label = "重置调节")
            Toast.makeText(this, R.string.editor_adjust_reset_done, Toast.LENGTH_SHORT).show()
        }
    }

    /** 把账本里的调节值刷到界面（滑杆 + 数值）。设值时监听器以 fromUser=false 回调，不会触发渲染。 */
    private fun syncAdjustUi() {
        val rows = listOf(
            Triple(binding.sliderBrightness, binding.tvBrightness, adjustments.brightness),
            Triple(binding.sliderContrast, binding.tvContrast, adjustments.contrast),
            Triple(binding.sliderSaturation, binding.tvSaturation, adjustments.saturation),
            Triple(binding.sliderSharpness, binding.tvSharpness, adjustments.sharpness)
        )
        for ((slider, label, value) in rows) {
            slider.value = value.toFloat()
            label.text = EditAdjustments.formatValue(value)
        }
    }

    // ---------------------------------------------------------------- 滤镜面板

    private fun setupFilterPanel() {
        val container = binding.filterChips
        container.removeAllViews()
        FilterProcessor.FilterType.entries.forEach { filterType ->
            val chip = MaterialButton(this).apply {
                // ★ 把滤镜类型绑到 View 的 tag（体检问题 13）：选中态从 tag 读，
                // 不靠"子 View 下标 == 滤镜列表下标"对齐，顺序变了也不会错位
                tag = filterType
                text = filterType.displayName
                textSize = 12f
                setTextColor(getColor(R.color.white))
                setPadding(16, 8, 16, 8)
                setOnClickListener { onFilterSelected(filterType) }
            }
            updateFilterChipState(chip, filterType)
            container.addView(chip)
        }

        binding.sliderFilterIntensity.addOnChangeListener(object : Slider.OnChangeListener {
            override fun onValueChange(slider: Slider, value: Float, fromUser: Boolean) {
                val percent = value.roundToInt()
                binding.tvFilterIntensity.text = "$percent%"
                if (!fromUser) return
                editFilter = editFilter.copy(intensity = percent / 100f)
                requestRender(RenderSlot.CROPPED, DRAG_PREVIEW_SIZE, blocking = false, label = "滤镜强度预览")
            }
        })
        binding.sliderFilterIntensity.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) = Unit

            override fun onStopTrackingTouch(slider: Slider) {
                requestRender(RenderSlot.CROPPED, maxSize = 0, blocking = false, label = "滤镜强度定稿")
            }
        })

        syncFilterUi()
    }

    private fun onFilterSelected(type: FilterProcessor.FilterType) {
        if (busy) {
            Log.d(TAG, "滤镜选择被忽略：上一次操作尚未完成")
            return
        }
        // 从"原图"或强度为 0 切到某个风格时，强度补回 100%，否则会出现"选了滤镜却看不出变化"
        val intensity = if (type == FilterProcessor.FilterType.NONE) {
            editFilter.intensity
        } else {
            editFilter.intensity.takeIf { it > 0f } ?: 1f
        }
        editFilter = EditFilter(type, intensity)
        Log.i(TAG, "选择滤镜: ${type.displayName}（强度=${(intensity * 100).toInt()}%）")
        syncFilterUi()
        requestRender(RenderSlot.CROPPED, maxSize = 0, blocking = false, label = "选择滤镜")
    }

    /** 刷新滤镜 chip 选中态、强度行显隐与强度值。 */
    private fun syncFilterUi() {
        val container = binding.filterChips
        for (i in 0 until container.childCount) {
            val chip = container.getChildAt(i) as? MaterialButton ?: continue
            val filterType = chip.tag as? FilterProcessor.FilterType ?: continue
            updateFilterChipState(chip, filterType)
        }
        // 原图没有强度可调
        binding.filterIntensityRow.visibility =
            if (editFilter.type == FilterProcessor.FilterType.NONE) View.GONE else View.VISIBLE
        val percent = (editFilter.intensity * 100).roundToInt()
        binding.sliderFilterIntensity.value = percent.toFloat().coerceIn(0f, 100f)
        binding.tvFilterIntensity.text = "$percent%"
    }

    /** 按"当前选中滤镜"刷新单个 chip 的背景色，选中与未选中同一处逻辑，避免状态分叉。 */
    private fun updateFilterChipState(chip: MaterialButton, filterType: FilterProcessor.FilterType) {
        chip.backgroundTintList = ColorStateList.valueOf(
            if (filterType == editFilter.type) getColor(R.color.white_70) else getColor(R.color.white_30)
        )
    }

    // ---------------------------------------------------------------- 保存

    /**
     * 另存为新图（非破坏性保存）—— 在**原始分辨率**上重做几何与调色。
     *
     * 见类注释：直接存屏幕上的 2048 预览会让"修过的图"掉画质，所以这里重新解码原图，
     * 走**与预览完全同一条** [EditPipeline]。
     * 全尺寸位图在 12MP 下约 48MB，故对解码失败（含内存不足）做了降级：退到 [MAX_DECODE_SIZE] 再试一次。
     */
    private fun saveAsCopy() {
        val uri = sourceUri
        if (uri == null) {
            Log.w(TAG, "保存被忽略：没有源图 URI")
            Toast.makeText(this, R.string.editor_load_failed, Toast.LENGTH_SHORT).show()
            return
        }
        if (busy) {
            Log.d(TAG, "保存被忽略：上一次操作尚未完成")
            return
        }
        // 快照：保证整个导出过程用的是同一套几何 + 调色参数
        val snapOrientation = orientation
        val snapCrop = cropBox
        val snapAdjust = adjustments
        val snapFilter = editFilter
        val snapErase = eraseMask
        // 消除掩码是相对「方向后的显示图」的，记录其源尺寸，导出时缩放到原图尺寸重做
        val snapMaskW = orientedBitmap?.width ?: 0
        val snapMaskH = orientedBitmap?.height ?: 0
        val startedAt = SystemClock.elapsedRealtime()
        beginBusy(getString(R.string.editor_saving))
        Log.i(
            TAG,
            "开始导出: 方向=$snapOrientation, 裁剪框=$snapCrop, 调节=$snapAdjust, " +
                    "滤镜=${snapFilter.type.displayName}(${(snapFilter.intensity * 100).toInt()}%)"
        )

        ioExecutor.execute {
            // ★ 整段 try/catch(Throwable)/finally（2026-09-23 体检 🔴-4）：
            //   这是**全项目最容易 OOM 的链路** —— 最长边 4096，每做一步非恒等变换就再分配一张
            //   等尺寸 ARGB（4096×3072 ≈ 48MB），而原先**从头到尾没有任何兜底**。任一处抛 Error：
            //   ① 中间位图成为无主对象（48MB × N 漏回收）；
            //   ② finishSave 不执行 → busy 永久为 true → **编辑页所有按钮永久禁用，只能退出**。
            //   下面用 `current` 单变量跟踪"链路上当前存活的那张"，finally 里必回收、必复位 busy。
            var lowRes = false
            var outW = 0
            var outH = 0
            var savedUri: Uri? = null
            var current: Bitmap? = null
            try {
                var full = ImageIo.decodeSampled(this, uri, EXPORT_MAX_SIZE)
                if (full == null) {
                    Log.w(TAG, "原分辨率解码失败（可能内存不足），降级按 ${MAX_DECODE_SIZE} 导出")
                    lowRes = true
                    full = ImageIo.decodeSampled(this, uri, MAX_DECODE_SIZE)
                }
                if (full == null) {
                    Log.e(TAG, "导出失败：原图无法解码")
                    return@execute
                }

                current = full
                val orientedFull = ImageOps.applyOrientation(current, snapOrientation)
                if (orientedFull !== current) current.recycle()
                current = orientedFull
                // 消除：掩码从显示图尺寸缩放到原图尺寸，按原分辨率重做同一套消除（与预览一致）
                if (snapErase != null && snapMaskW > 0 && snapMaskH > 0) {
                    val scaledMask =
                        Inpaint.scaleMask(snapErase, snapMaskW, snapMaskH, current.width, current.height)
                    val inpainted = ImageOps.inpaint(current, scaledMask)
                    if (inpainted !== current) current.recycle()
                    current = inpainted
                }
                val px = EditorGeometry.toPixelBox(snapCrop, current.width, current.height)
                val cropped = ImageOps.crop(current, px)
                if (cropped !== current) current.recycle()
                current = cropped
                // ★ 与预览同一条处理链：顺序与强度口径都一致，成片才会和屏幕上看到的一样
                val colored = EditPipeline.apply(current, snapAdjust, snapFilter)
                if (colored !== current) current.recycle()
                current = colored

                outW = current.width
                outH = current.height
                savedUri = ImageIo.saveToGallery(this, current, ImageIo.PREFIX_EDIT)
            } catch (e: Throwable) {
                Log.e(TAG, "导出失败（耗时=${SystemClock.elapsedRealtime() - startedAt}ms，lowRes=$lowRes）", e)
            } finally {
                // 全尺寸图一定不是屏幕在用的那几张，但保守走同一守卫（它内部会判 isRecycled）
                recycleIfTransient(current)
                // ★ 无论成功、失败还是提前 return，都必须走到这里：它是 busy 的唯一复位点
                runOnUiThread { finishSave(savedUri, lowRes, outW, outH, startedAt) }
            }
        }
    }

    private fun finishSave(uri: Uri?, lowRes: Boolean, outW: Int, outH: Int, startedAt: Long) {
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        if (isFinishing || isDestroyed) {
            Log.w(TAG, "页面已结束，保存结果不再提示: uri=$uri")
            return
        }
        endBusy(currentHintRes())
        if (uri == null) {
            binding.tvEditorHint.text = getString(R.string.editor_save_failed)
            Toast.makeText(this, R.string.editor_save_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val messageRes = if (lowRes) R.string.editor_export_low_res else R.string.editor_saved
        binding.tvEditorHint.text = getString(messageRes)
        Toast.makeText(this, messageRes, Toast.LENGTH_SHORT).show()
        Log.i(
            TAG,
            "已另存为新图: $uri (${outW}x$outH, 降级=$lowRes, 原片未改动, 耗时=${elapsed}ms)"
        )
    }

    // ---------------------------------------------------------------- 通用状态

    private fun beginBusy(hint: CharSequence) {
        busy = true
        // ★ 作废所有在途渲染：否则正在跑的那一帧会用**过期**的几何/参数把新状态覆盖回去
        renderTicket.incrementAndGet()
        binding.tvEditorHint.text = hint
        setToolsEnabled(false)
    }

    private fun endBusy(hintRes: Int) {
        busy = false
        binding.tvEditorHint.text = getString(hintRes)
        setToolsEnabled(orientedBitmap != null)
    }

    private fun setToolsEnabled(enabled: Boolean) {
        binding.btnSave.isEnabled = enabled
        binding.btnRotateLeft.isEnabled = enabled
        binding.btnRotateRight.isEnabled = enabled
        binding.btnFlipH.isEnabled = enabled
        binding.btnResetAdjust.isEnabled = enabled
        binding.sliderBrightness.isEnabled = enabled
        binding.sliderContrast.isEnabled = enabled
        binding.sliderSaturation.isEnabled = enabled
        binding.sliderSharpness.isEnabled = enabled
        binding.sliderFilterIntensity.isEnabled = enabled
        binding.btnCropCancel.isEnabled = enabled
        binding.btnCropConfirm.isEnabled = enabled
        // 识别中保持禁用，否则用户能连点「智能」把检测任务堆起来
        binding.btnSmartCrop.isEnabled = enabled && !detectingSubject
        // ★ ChipGroup 的 isEnabled 不会传给子 chip，必须逐个设
        binding.chipRatioFree.isEnabled = enabled
        binding.chipRatioSquare.isEnabled = enabled
        binding.chipRatio4x3.isEnabled = enabled
        binding.chipRatio3x4.isEnabled = enabled
        binding.chipRatio16x9.isEnabled = enabled
        binding.chipModeCrop.isEnabled = enabled
        binding.chipModeAdjust.isEnabled = enabled
        binding.chipModeFilter.isEnabled = enabled
        binding.chipModeErase.isEnabled = enabled
        binding.btnEraseClear.isEnabled = enabled
        binding.btnEraseConfirm.isEnabled = enabled
        binding.sliderEraseRadius.isEnabled = enabled
        // 滤镜 chip 是动态加的，逐个设
        val chips = binding.filterChips
        for (i in 0 until chips.childCount) chips.getChildAt(i).isEnabled = enabled
        // 裁剪遮罩：禁用后不再接收触摸，避免"渲染中手指还在拖框"
        binding.cropOverlay.isEnabled = enabled
        // 消除涂抹层同样处理
        binding.eraseOverlay.isEnabled = enabled
    }

    /**
     * 回收位图 —— 但**只在没有任何存活引用持有它时**才真正回收。
     *
     * ★ 换图之后同一张位图可能同时被 [orientedBitmap]、[displayBitmap]、[cropViewBitmap]
     * 中的多个字段引用（调色为默认时三者本来就是同一个对象），所以不能简单地 `recycle(old)`。
     * 所有回收都走这里，就不必在每个调用点各写一遍判断。
     */
    private fun recycleIfTransient(bitmap: Bitmap?) {
        if (bitmap == null || bitmap.isRecycled) return
        if (bitmap === orientedBitmap || bitmap === displayBitmap || bitmap === cropViewBitmap) return
        Log.d(TAG, "回收不再使用的位图: ${bitmap.width}x${bitmap.height}")
        bitmap.recycle()
    }

    /** 释放全部位图（去重后逐个回收 —— 三者可能指向同一张）。 */
    private fun clearBitmaps() {
        val disp = displayBitmap
        val cropView = cropViewBitmap
        val base = orientedBitmap
        displayBitmap = null
        cropViewBitmap = null
        orientedBitmap = null
        val unique = linkedSetOf<Bitmap>()
        listOf(disp, cropView, base).forEach { if (it != null) unique.add(it) }
        for (b in unique) if (!b.isRecycled) b.recycle()
    }

    // ---------------------------------------------------------------- 生命周期

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "编辑页关闭，开始释放资源")
        ioExecutor.shutdownNow()
        val terminated = try {
            ioExecutor.awaitTermination(EXECUTOR_SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(TAG, "等待 IO 线程终止时被中断")
            false
        }
        // ★ 超时未终止时**跳过**回收（2026-09-23 体检 🔴-2）：
        //   io 线程上可能正在跑全尺寸渲染或导出（4096 长边 + 多张中间位图），500ms 远远不够；
        //   而 shutdownNow() 无法中断这类纯计算任务。原先超时后照常往下走 ——
        //   clearBitmaps() 会回收 io 线程正在读写的位图（轻则
        //   "Canvas: trying to use a recycled bitmap"、重则导出一张花图），
        //   subjectDetector?.close() 更是抽掉 detector.detect() 脚下的 native 解释器。
        //   取舍：**宁可不回收**（进程退出时由系统回收），也不能销毁正在被使用的对象。
        if (!terminated) {
            Log.w(
                TAG,
                "IO 线程在 ${EXECUTOR_SHUTDOWN_TIMEOUT_MS}ms 内未终止，" +
                        "本次**跳过**位图回收与检测器释放（避免与在途渲染/导出竞争；由系统回收）"
            )
            return
        }
        // 先断开 View 对位图的引用，再回收 —— 顺序反了可能让正在绘制的 View 拿到已回收位图
        binding.imagePreview.setImageDrawable(null)
        binding.cropOverlay.visibility = View.GONE
        clearBitmaps()
        // 主体检测器持有 native 资源，必须显式释放；同时作废可能在途的识别结果
        detectTicket.incrementAndGet()
        subjectDetector?.close()
        subjectDetector = null
        subjectBox = null
    }
}
