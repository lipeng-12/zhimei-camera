package com.zhimei.camera.editor

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.zhimei.camera.R
import com.zhimei.camera.databinding.ActivityEditorBinding
import com.zhimei.camera.image.ImageIo
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * 拍后编辑页（M6-01 骨架 → M6-02 几何编辑）。
 *
 * ## 定位（规格理念：手动为主 + 可选轻修）
 * 用户从主界面的相册按钮点进来，**在副本上**做轻量修改，**绝不覆盖原片**。
 * M6-02 起支持：右转/左转 90°、水平翻转、裁剪（含比例锁定）。
 *
 * ## ★ 编辑在降采样图上跑，导出在原始分辨率上重做
 * 屏幕上的图是 2048 的降采样版（快、省内存），但**保存不能直接存它** ——
 * 那样一张 4000×3000 的原片会被悄悄压成 2048，用户看到的就是"修完变糊了"。
 * 所以这里保存分两步：
 *   ① 把 [orientation] + [cropBox] 记下来（它们是分辨率无关的）；
 *   ② 保存时**重新按原分辨率解码原图**，把同一套几何变换重做一遍再存。
 * 代价是保存时多一次解码 + 一次变换（几百毫秒，放后台线程），换来的是"修过不掉画质"。
 *
 * ## 内存
 * 全程只留两张降采样位图：[orientedBitmap]（方向已应用、未裁剪）与
 * [previewBitmap]（裁剪结果 = 屏幕所见）。裁剪框为整图时两者**复用同一对象**，不重复分配。
 * 导出时会额外吃一张全尺寸位图（12MP 约 48MB），因此做了 OOM 降级（见 [saveAsCopy]）。
 *
 * ## 日志级别
 * - `i`：打开 / 载入完成（含耗时）/ 几何操作完成 / 保存成功 / 关闭
 * - `d`：被忽略的重复操作、裁剪模式进出、比例切换
 * - `w`：没有可保存的位图、降级导出、页面已结束而丢弃结果
 * - `e`：载入失败、保存失败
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

        private const val EXECUTOR_SHUTDOWN_TIMEOUT_MS = 500L

        /** 构造进入编辑页的 Intent。 */
        fun intent(context: Context, uri: Uri): Intent =
            Intent(context, EditorActivity::class.java)
                .putExtra(EXTRA_IMAGE_URI, uri.toString())
    }

    private lateinit var binding: ActivityEditorBinding

    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "editor-io").apply { isDaemon = true }
    }

    private var sourceUri: Uri? = null

    /** 原图真实像素尺寸（只读图片头得到）。用于把"裁剪后大约多少像素"如实告诉用户。 */
    private var sourceWidth = 0
    private var sourceHeight = 0

    /** 累积的方向状态（与位图无关的"账本"，导出时要靠它重做） */
    private var orientation: Orientation = Orientation.IDENTITY

    /** 累积的裁剪框（归一化，相对"方向已应用"的画面） */
    private var cropBox: CropBox = CropBox.FULL

    /** 方向已应用、**未裁剪**的展示位图（进裁剪模式时显示这张） */
    private var orientedBitmap: Bitmap? = null

    /** 裁剪结果位图（= 屏幕所见；裁剪框为整图时与 [orientedBitmap] 同一个对象） */
    private var previewBitmap: Bitmap? = null

    private var cropMode = false

    /** 是否有后台任务在跑（几何操作 / 裁剪 / 保存）。期间屏蔽一切新操作。 */
    private var busy = false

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
        binding.btnCrop.setOnClickListener { enterCropMode() }
        binding.btnCropCancel.setOnClickListener { exitCropMode(apply = false) }
        binding.btnCropConfirm.setOnClickListener { exitCropMode(apply = true) }

        // 拖动裁剪框时只更新一行提示，不做任何重活 —— 这里手指每移动一下都会回调
        binding.cropOverlay.onBoxChanged = { box -> showCropSize(box) }
        binding.ratioChips.setOnCheckedStateChangeListener { _, checkedIds ->
            onRatioSelected(checkedIds.firstOrNull() ?: R.id.chipRatioFree)
        }

        binding.tvEditorHint.text = getString(R.string.editor_hint_geometry)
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
                // 初始状态：方向为空、裁剪框为整图，两张图天然是同一个对象，不额外分配
                orientedBitmap = bitmap
                previewBitmap = bitmap
                binding.imagePreview.setImageBitmap(bitmap)
                binding.tvEditorHint.text = getString(R.string.editor_hint_geometry)
                setToolsEnabled(true)
                Log.i(
                    TAG,
                    "图片载入完成: 原图 ${sourceWidth}x${sourceHeight}, " +
                            "展示用 ${bitmap.width}x${bitmap.height}, " +
                            "耗时=${SystemClock.elapsedRealtime() - startedAt}ms"
                )
            }
        }
    }

    private fun showLoadFailed() {
        binding.progressLoading.visibility = View.GONE
        binding.tvEditorHint.text = getString(R.string.editor_load_failed)
        setToolsEnabled(false)
        Toast.makeText(this, R.string.editor_load_failed, Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------- 几何操作

    /**
     * 执行一次几何操作（左转/右转/翻转）。
     *
     * 三件事必须**作为一组**保持一致，否则预览就会跟"账本"对不上：
     * ① 位图转一次；② 方向状态更新（导出用）；③ 裁剪框跟着做同样的变换。
     * 例如右转时裁剪框必须一起右转 —— 否则框还停在旧坐标系，裁剪出来就是错的区域。
     *
     * @param rotateBox  裁剪框的变换（纯函数）
     * @param nextOrient 方向状态的更新（纯函数）
     * @param applyBitmap 位图的变换
     */
    private fun runGeometryOp(
        label: String,
        rotateBox: (CropBox) -> CropBox,
        nextOrient: (Orientation) -> Orientation,
        applyBitmap: (Bitmap) -> Bitmap
    ) {
        val base = orientedBitmap ?: return
        if (busy) {
            Log.d(TAG, "「${label}」被忽略：上一次操作尚未完成")
            return
        }
        val startedAt = SystemClock.elapsedRealtime()
        beginBusy(getString(R.string.editor_processing))

        val nextOrientation = nextOrient(orientation)
        val nextCrop = rotateBox(cropBox)

        ioExecutor.execute {
            val newBase = applyBitmap(base)
            val px = EditorGeometry.toPixelBox(nextCrop, newBase.width, newBase.height)
            val preview = cropIfNeeded(newBase, px)
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            runOnUiThread {
                commitGeometry(label, base, newBase, preview, nextOrientation, nextCrop, elapsed)
            }
        }
    }

    /**
     * 把一组新的位图/方向/裁剪框落到界面上，并回收不再需要的旧位图。
     *
     * ★ 回收前的三个判断都不能省（`createBitmap` 在整图裁剪、恒等变换时会**直接返回原对象**）：
     * 不能回收 [newBase]、[preview] 本身；也不能回收仍被 [orientedBitmap] 持有的那张。
     * 少写一个，拿到的就是已回收位图 —— 表现为随机黑图或崩溃，且很难复现。
     */
    private fun commitGeometry(
        label: String,
        oldBase: Bitmap,
        newBase: Bitmap,
        preview: Bitmap,
        newOrientation: Orientation,
        newCrop: CropBox,
        elapsedMs: Long
    ) {
        if (isFinishing || isDestroyed) {
            Log.w(TAG, "页面已结束，丢弃「${label}」的结果并回收位图")
            ImageOps.recycleIfNot(newBase, oldBase)
            ImageOps.recycleIfNot(preview, newBase)
            return
        }
        val oldPreview = previewBitmap
        orientation = newOrientation
        cropBox = newCrop
        orientedBitmap = newBase
        previewBitmap = preview

        if (cropMode) {
            binding.cropOverlay.setImageSize(newBase.width, newBase.height)
            binding.cropOverlay.cropBox = newCrop
            binding.imagePreview.setImageBitmap(newBase)
        } else {
            binding.imagePreview.setImageBitmap(preview)
        }

        if (oldPreview != null && oldPreview !== oldBase && oldPreview !== newBase &&
            oldPreview !== preview && !oldPreview.isRecycled
        ) {
            Log.d(TAG, "回收旧预览: ${oldPreview.width}x${oldPreview.height}")
            oldPreview.recycle()
        }
        if (oldBase !== newBase && oldBase !== preview && !oldBase.isRecycled) {
            Log.d(TAG, "回收旧底图: ${oldBase.width}x${oldBase.height}")
            oldBase.recycle()
        }

        endBusy(if (cropMode) R.string.editor_crop_hint else R.string.editor_hint_geometry)
        Log.i(
            TAG,
            "「${label}」完成: 图 ${newBase.width}x${newBase.height}, 方向=$newOrientation, " +
                    "裁剪框=$newCrop, 耗时=${elapsedMs}ms"
        )
    }

    /** 整图裁剪时不分配新位图（`createBitmap` 本来也会返回原对象，这里显式跳过更省事）。 */
    private fun cropIfNeeded(src: Bitmap, px: IntArray): Bitmap =
        if (px[0] == 0 && px[1] == 0 && px[2] == src.width && px[3] == src.height) src
        else ImageOps.crop(src, px)

    // ---------------------------------------------------------------- 裁剪模式

    private fun enterCropMode() {
        val base = orientedBitmap ?: return
        if (busy || cropMode) {
            Log.d(TAG, "进入裁剪模式被忽略: busy=$busy, cropMode=$cropMode")
            return
        }
        cropMode = true
        // 裁剪时显示**未裁剪**的整图（框会在其上标出要保留的部分），这样能重新调整已有裁剪
        binding.imagePreview.setImageBitmap(base)
        binding.cropOverlay.setImageSize(base.width, base.height)
        binding.cropOverlay.aspectRatio = null
        binding.cropOverlay.cropBox = cropBox
        binding.cropOverlay.visibility = View.VISIBLE
        binding.toolBar.visibility = View.GONE
        binding.cropBar.visibility = View.VISIBLE
        binding.ratioChips.check(R.id.chipRatioFree)
        binding.tvEditorHint.text = getString(R.string.editor_crop_hint)
        Log.i(TAG, "进入裁剪模式: 图 ${base.width}x${base.height}, 当前裁剪框=$cropBox")
    }

    private fun exitCropMode(apply: Boolean) {
        if (!cropMode) return
        cropMode = false
        binding.cropOverlay.visibility = View.GONE
        binding.toolBar.visibility = View.VISIBLE
        binding.cropBar.visibility = View.GONE

        if (!apply) {
            Log.d(TAG, "取消裁剪，保持原裁剪框=$cropBox")
            binding.imagePreview.setImageBitmap(previewBitmap)
            binding.tvEditorHint.text = getString(R.string.editor_hint_geometry)
            return
        }

        val newCrop = binding.cropOverlay.cropBox
        if (newCrop == cropBox) {
            Log.d(TAG, "裁剪框未变化，跳过重算: $newCrop")
            binding.imagePreview.setImageBitmap(previewBitmap)
            binding.tvEditorHint.text = getString(R.string.editor_hint_geometry)
            return
        }
        applyCrop(newCrop)
    }

    private fun applyCrop(newCrop: CropBox) {
        val base = orientedBitmap ?: return
        if (busy) {
            Log.d(TAG, "应用裁剪被忽略：上一次操作尚未完成")
            binding.imagePreview.setImageBitmap(previewBitmap)
            return
        }
        val startedAt = SystemClock.elapsedRealtime()
        beginBusy(getString(R.string.editor_processing))

        // 方向不变，只换裁剪框 —— 复用同一条提交流程，避免出现"第二条回收逻辑"
        ioExecutor.execute {
            val px = EditorGeometry.toPixelBox(newCrop, base.width, base.height)
            val preview = cropIfNeeded(base, px)
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            runOnUiThread { commitGeometry("裁剪$newCrop", base, base, preview, orientation, newCrop, elapsed) }
        }
    }

    /** 比例预设切换：自由 / 1:1 / 4:3 / 3:4 / 16:9。 */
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

    // ---------------------------------------------------------------- 保存

    /**
     * 另存为新图（非破坏性保存）—— 在**原始分辨率**上重做几何变换。
     *
     * 见类注释：直接存屏幕上的 2048 预览会让"修过的图"掉画质，所以这里重新解码原图。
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
        // 快照：保证整个导出过程用的是同一套几何参数
        val snapshotOrientation = orientation
        val snapshotCrop = cropBox
        val startedAt = SystemClock.elapsedRealtime()
        beginBusy(getString(R.string.editor_saving))
        Log.i(TAG, "开始导出: 方向=$snapshotOrientation, 裁剪框=$snapshotCrop")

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
            val orientedFull = ImageOps.applyOrientation(stage, snapshotOrientation)
            if (orientedFull !== stage) {
                stage.recycle()
                stage = orientedFull
            }
            val px = EditorGeometry.toPixelBox(snapshotCrop, stage.width, stage.height)
            val out = cropIfNeeded(stage, px)
            val outW = out.width
            val outH = out.height
            val savedUri = ImageIo.saveToGallery(this, out, ImageIo.PREFIX_EDIT)
            // 回收：两次判断加起来保证每张位图恰好回收一次（可能 out === stage）
            ImageOps.recycleIfNot(out, stage)
            ImageOps.recycleIfNot(stage, null)
            runOnUiThread { finishSave(savedUri, lowRes, outW, outH, startedAt) }
        }
    }

    private fun finishSave(uri: Uri?, lowRes: Boolean, outW: Int, outH: Int, startedAt: Long) {
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        if (isFinishing || isDestroyed) {
            Log.w(TAG, "页面已结束，保存结果不再提示: uri=$uri")
            return
        }
        endBusy(R.string.editor_hint_geometry)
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
            "已另存为新图: $uri (${outW}x$outH, 降级=$lowRes, " +
                    "原片未改动, 耗时=${elapsed}ms)"
        )
    }

    // ---------------------------------------------------------------- 通用状态

    private fun beginBusy(hint: CharSequence) {
        busy = true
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
        binding.btnCrop.isEnabled = enabled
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

        val base = orientedBitmap
        val preview = previewBitmap
        orientedBitmap = null
        previewBitmap = null
        Log.d(
            TAG,
            "待释放位图: 底图=${base?.let { "${it.width}x${it.height}" } ?: "无"}, " +
                    "预览与底图同一对象=${preview === base}"
        )
        if (preview != null && preview !== base && !preview.isRecycled) preview.recycle()
        if (base != null && !base.isRecycled) base.recycle()
    }
}
