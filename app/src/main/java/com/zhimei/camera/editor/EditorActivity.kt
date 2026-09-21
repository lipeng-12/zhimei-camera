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
import com.zhimei.camera.databinding.ActivityEditorBinding
import com.zhimei.camera.filter.FilterProcessor
import com.zhimei.camera.image.ImageIo
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * 拍后编辑页（M6-01 骨架 → M6-02 几何编辑 → M6-03 参数与滤镜）。
 *
 * ## 定位（规格理念：手动为主 + 可选轻修）
 * 用户从主界面相册按钮点进来，**在副本上**做轻量修改，**绝不覆盖原片**。
 * 现支持：左转/右转 90°、水平翻转、裁剪（含比例锁定）、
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
            runGeometryOp("左转90°", EditorGeometry::rotateBoxCcw, Orientation::rotatedCcw, ImageOps::rotateCcw)
        }
        binding.btnRotateRight.setOnClickListener {
            runGeometryOp("右转90°", EditorGeometry::rotateBoxCw, Orientation::rotatedCw, ImageOps::rotateCw)
        }
        binding.btnFlipH.setOnClickListener {
            runGeometryOp(
                "水平翻转",
                EditorGeometry::flipBoxHorizontal,
                Orientation::flippedHorizontal,
                ImageOps::flipHorizontal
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
        binding.cropOverlay.onBoxChanged = { box -> showCropSize(box) }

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
            val sourceSize = ImageIo.readImageSize(this, uri)
            val bitmap = ImageIo.decodeSampled(this, uri, MAX_DECODE_SIZE)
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
                orientation = Orientation.IDENTITY
                cropBox = CropBox.FULL
                adjustments = EditAdjustments()
                editFilter = EditFilter.NONE
                clearBitmaps()
                orientedBitmap = bitmap
                displayDirty = true
                cropViewDirty = true
                // 先给个即时反馈（此刻还没有任何调色，画面就是原图）
                binding.imagePreview.setImageBitmap(bitmap)
                syncAdjustUi()
                syncFilterUi()
                Log.i(
                    TAG,
                    "图片载入完成: 原图 ${sourceWidth}x${sourceHeight}, " +
                            "展示用 ${bitmap.width}x${bitmap.height}, " +
                            "耗时=${SystemClock.elapsedRealtime() - startedAt}ms"
                )
                // 首屏也走同一套渲染流程：避免"首屏"与"后续"变成两条不同的代码路径
                requestRender(RenderSlot.CROPPED, maxSize = 0, blocking = true, label = "首屏")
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
                if (slot == RenderSlot.CROPPED) {
                    val px = EditorGeometry.toPixelBox(snapCrop, base.width, base.height)
                    val cropped = ImageOps.crop(base, px)
                    if (cropped !== base) {
                        cur = cropped
                        owned = cropped
                    }
                }
                if (maxSize > 0) {
                    val small = ImageOps.scaleTo(cur, maxSize)
                    if (small !== cur) {
                        if (owned != null) owned!!.recycle()
                        cur = small
                        owned = small
                    }
                }
                out = EditPipeline.apply(cur, snapAdjust, snapFilter)
                // 中间图用完就回收；只有当它就是最终结果时才留着
                if (owned != null && owned !== out) owned!!.recycle()
            } catch (e: Exception) {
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

    /** 提示行的"待机文案"：裁剪模式下提示怎么裁剪，其他时候提示各面板能干什么。 */
    private fun currentHintRes(): Int =
        if (cropMode) R.string.editor_crop_hint else R.string.editor_hint_geometry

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
        applyBitmap: (Bitmap) -> Bitmap
    ) {
        val base = orientedBitmap ?: return
        if (busy) {
            Log.d(TAG, "「$label」被忽略：上一次操作尚未完成")
            return
        }
        val nextOrientation = nextOrient(orientation)
        val nextCrop = rotateBox(cropBox)
        beginBusy(getString(R.string.editor_processing))
        val startedAt = SystemClock.elapsedRealtime()

        ioExecutor.execute {
            val newBase = applyBitmap(base)
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            runOnUiThread { commitGeometry(label, base, newBase, nextOrientation, nextCrop, elapsed) }
        }
    }

    /** 一组新的几何状态落地：更新账本、换底图、让两个显示缓存失效，然后重渲当前那个。 */
    private fun commitGeometry(
        label: String,
        oldBase: Bitmap,
        newBase: Bitmap,
        newOrientation: Orientation,
        newCrop: CropBox,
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
                    "裁剪框=$newCrop, 耗时=${elapsedMs}ms"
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
        binding.cropOverlay.setImageSize(base.width, base.height)
        binding.cropOverlay.aspectRatio = null
        binding.cropOverlay.cropBox = cropBox
        binding.cropOverlay.visibility = View.VISIBLE
        binding.ratioChips.check(R.id.chipRatioFree)
        Log.i(TAG, "进入裁剪模式: 图 ${base.width}x${base.height}, 当前裁剪框=$cropBox")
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

    /** 比例预设切换：自由 / 1:1 / 4:3 / 3:4 / 16:9。只改遮罩上的框，不需要重渲。 */
    private fun onRatioSelected(chipId: Int) {
        val ratio = when (chipId) {
            R.id.chipRatioSquare -> 1f
            R.id.chipRatio4x3 -> 4f / 3f
            R.id.chipRatio3x4 -> 3f / 4f
            R.id.chipRatio16x9 -> 16f / 9f
            else -> null
        }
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
        val box = EditorGeometry.ratioBox(ratio, base.width, base.height)
        binding.cropOverlay.cropBox = box
        showCropSize(box)
        Log.d(TAG, "裁剪比例：$ratio → 裁剪框=$box")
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
        Log.d(TAG, "模式切换: checkedId=$checkedId, wantCrop=$wantCrop, 当前cropMode=$cropMode")
        if (wantCrop && !cropMode) {
            enterCropMode()
        } else if (!wantCrop && cropMode) {
            exitCropMode(apply = false)
        } else {
            binding.tvEditorHint.text = getString(currentHintRes())
        }
        updatePanels()
    }

    /** 面板互斥：裁剪栏 / 调节面板 / 滤镜面板 同时最多一个可见。 */
    private fun updatePanels() {
        val mode = binding.modeChips.checkedChipId
        val adjustOpen = !cropMode && mode == R.id.chipModeAdjust
        val filterOpen = !cropMode && mode == R.id.chipModeFilter
        binding.cropBar.visibility = if (cropMode) View.VISIBLE else View.GONE
        binding.adjustPanel.visibility = if (adjustOpen) View.VISIBLE else View.GONE
        binding.filterPanel.visibility = if (filterOpen) View.VISIBLE else View.GONE
        // 裁剪模式下让位给"比例 + 取消/完成"；调节/滤镜面板打开时几何行仍保留（常会连用）
        binding.geometryRow.visibility = if (cropMode) View.GONE else View.VISIBLE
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
        val startedAt = SystemClock.elapsedRealtime()
        beginBusy(getString(R.string.editor_saving))
        Log.i(
            TAG,
            "开始导出: 方向=$snapOrientation, 裁剪框=$snapCrop, 调节=$snapAdjust, " +
                    "滤镜=${snapFilter.type.displayName}(${(snapFilter.intensity * 100).toInt()}%)"
        )

        ioExecutor.execute {
            var lowRes = false
            var full = ImageIo.decodeSampled(this, uri, EXPORT_MAX_SIZE)
            if (full == null) {
                Log.w(TAG, "原分辨率解码失败（可能内存不足），降级按 ${MAX_DECODE_SIZE} 导出")
                lowRes = true
                full = ImageIo.decodeSampled(this, uri, MAX_DECODE_SIZE)
            }
            if (full == null) {
                Log.e(TAG, "导出失败：原图无法解码")
                runOnUiThread { finishSave(null, lowRes, 0, 0, startedAt) }
                return@execute
            }

            var stage: Bitmap = full
            val orientedFull = ImageOps.applyOrientation(stage, snapOrientation)
            if (orientedFull !== stage) {
                stage.recycle()
                stage = orientedFull
            }
            val px = EditorGeometry.toPixelBox(snapCrop, stage.width, stage.height)
            val cropped = ImageOps.crop(stage, px)
            if (cropped !== stage) {
                stage.recycle()
                stage = cropped
            }
            // ★ 与预览同一条处理链：顺序与强度口径都一致，成片才会和屏幕上看到的一样
            val out = EditPipeline.apply(stage, snapAdjust, snapFilter)
            if (out !== stage) stage.recycle()

            val outW = out.width
            val outH = out.height
            val savedUri = ImageIo.saveToGallery(this, out, ImageIo.PREFIX_EDIT)
            // 全尺寸图一定不是屏幕在用的那几张，但保守走同一守卫
            recycleIfTransient(out)
            runOnUiThread { finishSave(savedUri, lowRes, outW, outH, startedAt) }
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
        // ★ ChipGroup 的 isEnabled 不会传给子 chip，必须逐个设
        binding.chipRatioFree.isEnabled = enabled
        binding.chipRatioSquare.isEnabled = enabled
        binding.chipRatio4x3.isEnabled = enabled
        binding.chipRatio3x4.isEnabled = enabled
        binding.chipRatio16x9.isEnabled = enabled
        binding.chipModeCrop.isEnabled = enabled
        binding.chipModeAdjust.isEnabled = enabled
        binding.chipModeFilter.isEnabled = enabled
        // 滤镜 chip 是动态加的，逐个设
        val chips = binding.filterChips
        for (i in 0 until chips.childCount) chips.getChildAt(i).isEnabled = enabled
        // 裁剪遮罩：禁用后不再接收触摸，避免"渲染中手指还在拖框"
        binding.cropOverlay.isEnabled = enabled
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
        try {
            ioExecutor.awaitTermination(EXECUTOR_SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(TAG, "等待 IO 线程终止时被中断")
        }
        // 先断开 View 对位图的引用，再回收 —— 顺序反了可能让正在绘制的 View 拿到已回收位图
        binding.imagePreview.setImageDrawable(null)
        binding.cropOverlay.visibility = View.GONE
        clearBitmaps()
    }
}
