package com.zhimei.camera.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.util.Log
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import com.zhimei.camera.params.ParameterManager

/**
 * Camera2 参数下发器（M4-03）。
 *
 * ## 为什么需要它
 * 此前 [ParameterManager] 的「白平衡」「对焦」只在**拍照后处理**里用 ColorMatrix 模拟，
 * **取景画面（预览）根本不变**——白平衡 `setManualWhiteBalance` 更是只打了一句日志。
 * M4-03 的目标就是让这些参数**实时作用到取景画面**（验收：参数变化时画面色温/焦点实时变）。
 *
 * ## 实现方式
 * CameraX 原生 [androidx.camera.core.CameraControl] 只暴露了曝光补偿、对焦（点按）、变焦，
 * **没有白平衡/对焦模式的直接接口**。要下发这两个参数，必须走 **Camera2 互操作**：
 * 通过 [Camera2CameraControl]（`Camera2Interop`）在运行时给相机的 CaptureRequest
 * 追加 `CONTROL_AWB_MODE`（自动白平衡预设）与 `CONTROL_AF_MODE`（自动对焦模式）两个键。
 *
 * ## 白平衡选型：为什么用 CONTROL_AWB_MODE 而非 COLOR_CORRECTION_GAINS
 * 规格拆解里提到 `COLOR_CORRECTION_GAINS`（手动通道增益），但那是**关闭自动白平衡后手动定增益**，
 * 需要先设 `CONTROL_AWB_MODE_OFF` 再逐通道调 R/G/B 增益，不同机型增益范围差异大、极易偏色。
 * 我们的 [ParameterManager.WhiteBalance] 枚举本来就是「日光/阴天/白炽灯…」这类**预设**，
 * 与 Camera2 的 `CONTROL_AWB_MODE_*` 一一对应，语义天然匹配、兼容性最好。
 * 故 M4-03 用 **AWB 预设模式**；精细的手动色温（GAINS）留待 M5 实时调色盘再上。
 *
 * ## 降级兜底（规格要求「不支持就降级」）
 * 每次下发前先读 [CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES] /
 * [CONTROL_AF_AVAILABLE_MODES] 判断目标模式是否被当前机型支持，不支持则降级为 AUTO 并打日志。
 * 此外，「无穷远对焦」在 Camera2 里**没有对应的 AF 模式**，统一降级为连续对焦。
 *
 * ## 线程约定
 * [apply] 可在主线程调用（`setCaptureRequestOptions` 内部异步执行）。
 *
 * ## 日志级别
 * - `i`：下发成功（里程碑，记录下发了什么）
 * - `d`：映射过程、读支持列表
 * - `w`：降级（模式不支持 / 无穷远对焦）
 * - `e`：异常（整个下发 try-catch 兜底）
 */
// ★ 这里必须用 **androidx 的** `@OptIn`，不能用 Kotlin 自带的 `kotlin.OptIn`
//   —— 这正是 2026-09-23 体检 🟡-11 的根因：`ExperimentalCamera2Interop` 是 **Java 注解**
//   （来自 androidx.annotation.experimental），而 Kotlin 的 `@OptIn` 只对 Kotlin 的
//   `@RequiresOptIn` 机制生效。直接写 `@OptIn(...)` 会被解析成 `kotlin.OptIn` → **对 Java 注解无效**
//   → lint 一口气报 20 个 `UnsafeOptInUsageError`（文件里明明"写了"注解却依然报错，极易误判）。
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
object Camera2ParamApplier {

    private const val TAG = "Camera2ParamApplier"

    /**
     * 白平衡枚举 → Camera2 `CONTROL_AWB_MODE_*` 常量（纯函数，供单元测试直接调用）。
     *
     * 常量值来自 [CameraMetadata]（编译期常量）：
     * AUTO=1 / INCANDESCENT=2 / FLUORESCENT=3 / DAYLIGHT=5 / CLOUDY_DAYLIGHT=6 / SHADE=8。
     */
    fun awbModeFor(wb: ParameterManager.WhiteBalance): Int = when (wb) {
        ParameterManager.WhiteBalance.AUTO -> CameraMetadata.CONTROL_AWB_MODE_AUTO
        ParameterManager.WhiteBalance.DAYLIGHT -> CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT
        ParameterManager.WhiteBalance.CLOUDY -> CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
        ParameterManager.WhiteBalance.INCANDESCENT -> CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT
        ParameterManager.WhiteBalance.FLUORESCENT -> CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT
        ParameterManager.WhiteBalance.SHADE -> CameraMetadata.CONTROL_AWB_MODE_SHADE
    }

    /**
     * 对焦模式枚举 → Camera2 `CONTROL_AF_MODE_*` 常量（纯函数，供单元测试直接调用）。
     *
     * 常量值来自 [CameraMetadata]：
     * AUTO=1 / MACRO=2 / CONTINUOUS_PICTURE=4。
     *
     * ⚠️ Camera2 **没有「无穷远对焦」模式**（AF 模式只有 OFF/AUTO/MACRO/CONTINUOUS_VIDEO/
     * CONTINUOUS_PICTURE/EDOF），故 [ParameterManager.FocusMode.INFINITY] 降级为
     * `CONTINUOUS_PICTURE`（连续对焦在拍远景时会自动对到远处，效果最接近）。
     */
    fun afModeFor(focus: ParameterManager.FocusMode): Int = when (focus) {
        ParameterManager.FocusMode.AUTO -> CameraMetadata.CONTROL_AF_MODE_AUTO
        ParameterManager.FocusMode.MACRO -> CameraMetadata.CONTROL_AF_MODE_MACRO
        ParameterManager.FocusMode.INFINITY -> CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        ParameterManager.FocusMode.CONTINUOUS -> CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
    }

    /**
     * 降级判断（纯函数，供单元测试直接调用）。
     *
     * @param requested 目标模式（由 [awbModeFor] / [afModeFor] 算出）
     * @param available 当前机型支持的模式列表（可能为 null，表示读不到）
     * @param autoValue 降级目标（通常是 `CONTROL_*_MODE_AUTO`）
     * @return 若 [requested] 是 autoValue、或 [available] 里包含它则原样返回；
     *   否则降级为 [autoValue]。
     */
    fun resolveMode(requested: Int, available: IntArray?, autoValue: Int): Int {
        // AUTO 模式所有设备都支持，无需降级
        if (requested == autoValue) return requested
        // 读不到支持列表时保守降级为 AUTO（不赌硬件支持）
        if (available == null || available.isEmpty()) return autoValue
        return if (available.contains(requested)) requested else autoValue
    }

    /**
     * 把白平衡 + 对焦实时下发到相机（★ 需真机验证）。
     *
     * 读支持列表 → 映射枚举 → 降级判断 → `setCaptureRequestOptions` 一次提交两个键。
     *
     * @param camera 已绑定的相机；为 null 时直接返回并打 w 日志。
     */
    fun apply(camera: Camera?, wb: ParameterManager.WhiteBalance, focus: ParameterManager.FocusMode) {
        if (camera == null) {
            Log.w(TAG, "相机尚未就绪，白平衡/对焦未下发（仅保存在内存，下次下发时生效）")
            return
        }
        try {
            // ① 读硬件支持列表（用于降级兜底）
            val camera2Info = Camera2CameraInfo.from(camera.cameraInfo)
            val availableAwb = camera2Info.getCameraCharacteristic(
                CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES
            )
            val availableAf = camera2Info.getCameraCharacteristic(
                CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES
            )

            // ② 枚举 → Camera2 模式，并做降级判断
            val requestedAwb = awbModeFor(wb)
            val requestedAf = afModeFor(focus)
            val resolvedAwb = resolveMode(requestedAwb, availableAwb, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            val resolvedAf = resolveMode(requestedAf, availableAf, CameraMetadata.CONTROL_AF_MODE_AUTO)

            // ③ 降级日志
            if (resolvedAwb != requestedAwb) {
                Log.w(TAG, "白平衡降级: ${wb.displayName} 模式($requestedAwb)不支持，降级为 AUTO($resolvedAwb)")
            }
            if (resolvedAf != requestedAf) {
                Log.w(TAG, "对焦降级: ${focus.displayName} 模式($requestedAf)不支持，降级为 AUTO($resolvedAf)")
            }

            // ④ 组装 CaptureRequest 选项并一次提交（set 会先清空旧值再应用，避免残留）
            val options = CaptureRequestOptions.Builder()
                .setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, resolvedAwb)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, resolvedAf)
                .build()
            Camera2CameraControl.from(camera.cameraControl).setCaptureRequestOptions(options)

            Log.i(TAG, "白平衡/对焦已下发: 白平衡=${wb.displayName}($resolvedAwb), " +
                    "对焦=${focus.displayName}($resolvedAf)")
        } catch (e: Exception) {
            Log.e(TAG, "Camera2 参数下发失败（白平衡=${wb.displayName}, 对焦=${focus.displayName}）", e)
        }
    }
}
