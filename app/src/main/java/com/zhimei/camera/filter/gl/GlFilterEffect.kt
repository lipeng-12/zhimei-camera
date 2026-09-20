package com.zhimei.camera.filter.gl

import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceProcessor
import androidx.core.util.Consumer
import java.util.concurrent.Executor

/**
 * 把 GPU 滤镜处理器挂到预览上的 CameraEffect（M5-01）。
 *
 * `targets = [CameraEffect.PREVIEW]`：只作用于**预览**。
 * 拍照成片的滤镜由 CPU 路径（`FilterProcessor`）负责（M5-04），两者共用 [com.zhimei.camera.filter.FilterMatrices]。
 */
class GlFilterEffect(
    executor: Executor,
    processor: SurfaceProcessor,
    errorListener: Consumer<Throwable>
) : CameraEffect(CameraEffect.PREVIEW, executor, processor, errorListener)
