package com.zhimei.camera.filter.gl

import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceProcessor
import androidx.core.util.Consumer
import java.util.concurrent.Executor

/**
 * 把 GPU 滤镜处理器挂到相机用例上的 CameraEffect（M5-01 起；M8-02 起支持录像）。
 *
 * ## targets 决定"滤镜进到哪一路"（★ 这里最容易搞错）
 * - **拍照模式**：只挂 `PREVIEW` —— 照片的滤镜由 CPU 路径（`FilterProcessor` + `LutApplier`）
 *   在成片上烘焙（M5-04），两条路径共用 [com.zhimei.camera.filter.FilterMatrices] 与 `LutPresets`。
 *   ★ 若这里也挂上 `IMAGE_CAPTURE`，照片会被**双重上色**（GPU 一次、CPU 再烘一次），
 *   表现为"预览看着对、成片却偏了"，且只有对比过才看得出来，属于最难排查的一类问题。
 * - **录像模式**：挂 `PREVIEW or VIDEO_CAPTURE` —— 视频没有"事后烘焙"的机会（编码器直接编所见的帧），
 *   必须让滤镜在**取流阶段**就生效。同时挂上 PREVIEW 是为了保证"预览与成片一致"：
 *   要么两路都带滤镜、要么都不带，**绝不能只带一路**，那正是所谓"所见非所得"。
 *
 * @param targets 位掩码，见 [CameraEffect] 的 `PREVIEW` / `VIDEO_CAPTURE` / `IMAGE_CAPTURE`
 */
class GlFilterEffect(
    executor: Executor,
    processor: SurfaceProcessor,
    errorListener: Consumer<Throwable>,
    targets: Int = CameraEffect.PREVIEW
) : CameraEffect(targets, executor, processor, errorListener)
