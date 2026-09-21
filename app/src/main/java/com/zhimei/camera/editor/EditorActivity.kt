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

/**
 * 拍后编辑页（M6-01 骨架）。
 *
 * ## 定位（规格理念：手动为主 + 可选轻修）
 * 用户从主界面的相册按钮点进来，**在副本上**做轻量修改，**绝不覆盖原片**。
 * 目前是骨架：只做"进来 → 看图 → 另存为新图"，先把链路跑通；
 * M6-02 加裁剪/旋转/翻转，M6-03 加参数与滤镜滑杆。
 *
 * ## 非破坏性保存是怎么保证的
 * 保存走 [ImageIo.saveToGallery]，每次都是 `MediaStore.insert` + 写**新文件名**
 * （前缀 `ZM_edit`），从机制上不可能动到原片 —— 而不是靠"记得别覆盖"这种约定。
 *
 * ## 线程
 * 解码与保存都在**独立单线程**上做（编辑页只服务一个用户动作，不需要线程池）：
 * 解码 4000×3000 的图即使降采样也要几十毫秒，放主线程会卡顿；
 * 保存涉及 JPEG 压缩与磁盘写，更慢。
 *
 * ## 内存
 * 展示图按 [MAX_DECODE_SIZE] 降采样（见 [ImageIo.decodeSampled]），
 * 不把原图全尺寸读进内存；退出时主动回收。
 *
 * ## 日志级别
 * - `i`：打开、载入完成（含耗时）、另存成功、关闭
 * - `d`：被忽略的重复操作
 * - `w`：没有可保存的位图
 */
class EditorActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "EditorActivity"

        private const val EXTRA_IMAGE_URI = "extra_image_uri"

        /** 展示用的最大边长（超过则降采样，避免大图 OOM） */
        private const val MAX_DECODE_SIZE = 2048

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

    /** 当前编辑中的位图。M6-01 阶段等同原图；M6-02/03 会在此之上叠加编辑结果。 */
    private var workingBitmap: Bitmap? = null

    private var saveInProgress = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnBack.setOnClickListener {
            Log.d(TAG, "返回主界面")
            finish()
        }
        binding.btnSave.setOnClickListener { saveAsCopy() }
        binding.tvEditorHint.text = getString(R.string.editor_hint_skeleton)

        val uriString = intent.getStringExtra(EXTRA_IMAGE_URI)
        Log.i(TAG, "编辑页打开: uri=$uriString")
        if (uriString == null) {
            Log.e(TAG, "缺少图片 URI，无法打开编辑页")
            showLoadFailed()
            return
        }
        loadImage(Uri.parse(uriString))
    }

    /** 后台解码 + 主线程显示。 */
    private fun loadImage(uri: Uri) {
        binding.progressLoading.visibility = View.VISIBLE
        binding.tvEditorHint.text = getString(R.string.editor_loading)
        val startedAt = SystemClock.elapsedRealtime()

        ioExecutor.execute {
            val bitmap = ImageIo.decodeSampled(this, uri, MAX_DECODE_SIZE)
            runOnUiThread {
                binding.progressLoading.visibility = View.GONE
                if (bitmap == null) {
                    showLoadFailed()
                    return@runOnUiThread
                }
                workingBitmap = bitmap
                binding.imagePreview.setImageBitmap(bitmap)
                binding.tvEditorHint.text = getString(R.string.editor_hint_skeleton)
                Log.i(
                    TAG,
                    "图片载入完成: ${bitmap.width}x${bitmap.height}, " +
                            "耗时=${SystemClock.elapsedRealtime() - startedAt}ms"
                )
            }
        }
    }

    private fun showLoadFailed() {
        binding.progressLoading.visibility = View.GONE
        binding.tvEditorHint.text = getString(R.string.editor_load_failed)
        Toast.makeText(this, R.string.editor_load_failed, Toast.LENGTH_SHORT).show()
    }

    /**
     * 另存为新图（非破坏性保存）。
     *
     * 保存的是**当前编辑结果** —— M6-01 阶段还没有编辑操作，所以等同于原图的一份副本，
     * 用来验证"存得出来、原片没被动"这条链路。
     */
    private fun saveAsCopy() {
        val bitmap = workingBitmap
        if (bitmap == null || bitmap.isRecycled) {
            Log.w(TAG, "保存被忽略：当前没有可保存的位图")
            Toast.makeText(this, R.string.editor_load_failed, Toast.LENGTH_SHORT).show()
            return
        }
        if (saveInProgress) {
            Log.d(TAG, "保存被忽略：上一次保存尚未完成")
            return
        }

        saveInProgress = true
        binding.btnSave.isEnabled = false
        binding.tvEditorHint.text = getString(R.string.editor_saving)
        val startedAt = SystemClock.elapsedRealtime()

        ioExecutor.execute {
            val uri = ImageIo.saveToGallery(this, bitmap, ImageIo.PREFIX_EDIT)
            runOnUiThread {
                saveInProgress = false
                binding.btnSave.isEnabled = true
                if (uri != null) {
                    binding.tvEditorHint.text = getString(R.string.editor_saved)
                    Toast.makeText(this, R.string.editor_saved, Toast.LENGTH_SHORT).show()
                    Log.i(
                        TAG,
                        "已另存为新图: $uri（原片未改动, 耗时=${SystemClock.elapsedRealtime() - startedAt}ms）"
                    )
                } else {
                    binding.tvEditorHint.text = getString(R.string.editor_save_failed)
                    Toast.makeText(this, R.string.editor_save_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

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
        workingBitmap?.let { if (!it.isRecycled) it.recycle() }
        workingBitmap = null
    }
}
