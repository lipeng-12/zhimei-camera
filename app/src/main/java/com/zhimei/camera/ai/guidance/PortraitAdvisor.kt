package com.zhimei.camera.ai.guidance

import com.zhimei.camera.ai.composition.GeometryRules
import com.zhimei.camera.ai.face.FaceDetector
import kotlin.math.abs
import kotlin.math.atan2

/**
 * 拍人构图建议器（M3-03）。
 *
 * 用 [FaceDetector] 输出的**人脸框 + 6 个关键点**（右眼/左眼/鼻尖/嘴/右耳/左耳，归一化 0~1），
 * 算出几个"拍人姿势"指标，映射成通俗的建议：
 *
 * 1. **头部倾斜角**（双眼连线与水平的夹角）→ "头歪了"
 * 2. **面部朝向**（鼻尖相对双眼中心的水平偏移）→ "脸没正对镜头"
 * 3. **人脸大小**（人脸框占画面比例）→ "太近/太远"
 * 4. **头顶留白**（人脸框顶部到画面上沿）→ "留白太多/太少"
 *
 * 加上「人脸落三分点」—— 复用 M3-02 的 [ShiftAdvisor]，把脸框当主体框对齐到三分点。
 *
 * ## ★ 能力边界（务必知晓，避免过度承诺）
 * BlazeFace 只有 **6 个关键点**，能可靠算出的只有上面的几何量。以下两项**做不到**，
 * 需要更重的模型，已明确列为遗留（见 `docs/任务清单.md` M3-03 备注）：
 * - **身体侧转**：需要左右肩关键点 → Pose Landmarker（两阶段 + 体积超红线）
 * - **精确视线方向**：需要虹膜关键点 → Face Mesh（468 点含虹膜 + 两阶段）
 * 本次的"面部朝向"只是用鼻尖偏移做**近似**，能判断"脸有没有正对镜头"，
 * 不能判断"眼睛在看哪"。
 *
 * ## 坐标约定
 * [FaceDetector] 输出**归一化坐标（0~1）**，本类所有输入均按归一化处理，
 * 阈值也是归一化比例，与分辨率无关。关键点顺序见 [FaceDetector] 类注释。
 *
 * ## 设计约束
 * - **不依赖 Android 类**，只收 [FaceDetector.Face]（纯数据类）与 `Float`，JVM 单测可直接跑。
 * - 本类**不打日志**：帧循环高频调用（M3-05 接入后），日志由上层在提示变化处记录。
 *
 * ## 阈值初值
 * 下面阈值是**合理初值，待真机调优**（真机上看"头歪多少度该提醒"体感最佳）。
 */
object PortraitAdvisor {

    // ===== 关键点索引（对齐 FaceDetector 类注释） =====
    const val RIGHT_EYE = 0
    const val LEFT_EYE = 1
    const val NOSE = 2
    const val MOUTH = 3
    const val RIGHT_EAR = 4
    const val LEFT_EAR = 5

    // ===== 阈值（归一化 / 角度，待真机调优） =====

    /** 头部倾斜角超过此度数（绝对值）才提示"头歪了" */
    const val HEAD_TILT_THRESHOLD_DEG = 10f

    /** 鼻尖相对双眼中心的水平偏移（占双眼间距比例）超过此值，判定"脸没正对镜头" */
    const val FACE_YAW_THRESHOLD = 0.25f

    /** 人脸框高度占画面比例低于此值 → 脸太小（离太远） */
    const val FACE_MIN_HEIGHT_RATIO = 0.15f

    /** 人脸框高度占画面比例超过此值 → 脸太大（离太近） */
    const val FACE_MAX_HEIGHT_RATIO = 0.65f

    /** 头顶留白（脸框顶到画面上沿）低于此比例 → 留白太少（头快顶出画面） */
    const val HEADROOM_MIN_RATIO = 0.05f

    /** 头顶留白超过此比例 → 留白太多（脸太靠下） */
    const val HEADROOM_MAX_RATIO = 0.35f

    /**
     * 一条拍人构图建议。
     *
     * 方向语义：
     * - [HEAD_TILT_LEFT] 头向画面**左**侧倾斜；[HEAD_TILT_RIGHT] 头向画面**右**侧倾斜
     * - [FACE_TURNED] 脸没正对镜头（不区分左右，精确方向需虹膜，超出 6 点能力）
     * - [FACE_TOO_SMALL] 脸太小（离太远）；[FACE_TOO_LARGE] 脸太大（离太近）
     * - [HEADROOM_TOO_MUCH] 头顶留白太多；[HEADROOM_TOO_LITTLE] 头顶留白太少
     */
    enum class Advice {
        HEAD_TILT_LEFT,
        HEAD_TILT_RIGHT,
        FACE_TURNED,
        FACE_TOO_SMALL,
        FACE_TOO_LARGE,
        HEADROOM_TOO_MUCH,
        HEADROOM_TOO_LITTLE
    }

    /**
     * 头部倾斜角（纯函数，供单元测试直接调用）。
     *
     * 用双眼连线与水平线的夹角。返回**带符号**角度（度）：
     * - `0`：双眼水平，头正立
     * - `> 0`：头向画面左侧倾斜（右眼低于左眼）
     * - `< 0`：头向画面右侧倾斜（右眼高于左眼）
     *
     * 关键点不足（少于 2 个）时返回 0（视为无法判断，不提示）。
     */
    fun headTiltAngleDeg(face: FaceDetector.Face): Float {
        val kp = face.keypoints
        if (kp.size <= LEFT_EYE) return 0f
        val leftEye = kp[LEFT_EYE]
        val rightEye = kp[RIGHT_EYE]
        val dx = leftEye.x - rightEye.x
        val dy = leftEye.y - rightEye.y
        if (dx == 0f && dy == 0f) return 0f
        return Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
    }

    /**
     * 面部水平朝向比例（纯函数，供单元测试直接调用）。
     *
     * 用鼻尖相对双眼中心的水平偏移，除以双眼间距归一化：
     * - `0`：鼻尖在双眼正中间 → 脸正对镜头
     * - 绝对值越大 → 脸转得越偏（±1 表示鼻尖偏移了整整一个眼距）
     *
     * 关键点不足（少于 3 个）或双眼退化重合时返回 0（无法判断，不提示）。
     */
    fun faceYawRatio(face: FaceDetector.Face): Float {
        val kp = face.keypoints
        if (kp.size <= NOSE) return 0f
        val leftEye = kp[LEFT_EYE]
        val rightEye = kp[RIGHT_EYE]
        val nose = kp[NOSE]
        val interOcular = leftEye.x - rightEye.x
        if (interOcular == 0f) return 0f
        val eyeCenterX = (leftEye.x + rightEye.x) / 2f
        return (nose.x - eyeCenterX) / interOcular
    }

    /**
     * 人脸框占画面高度比例（纯函数）。
     *
     * 直接取 [FaceDetector.FaceBox.height]（FaceDetector 输出归一化，height 即占比）。
     */
    fun faceSizeRatio(face: FaceDetector.Face): Float = face.box.height

    /**
     * 头顶留白比例（纯函数）。
     *
     * 人脸框顶部到画面上沿的距离 = [FaceDetector.FaceBox.top]（归一化即占比）。
     */
    fun headroomRatio(face: FaceDetector.Face): Float = face.box.top

    /**
     * 核心入口：分析一张人脸，输出建议列表（可能为空 = 姿势正确）。
     *
     * @return 建议列表；姿势正确时返回空列表
     */
    fun analyze(face: FaceDetector.Face): List<Advice> {
        val result = mutableListOf<Advice>()

        // 1. 头部倾斜
        val tilt = headTiltAngleDeg(face)
        if (tilt > HEAD_TILT_THRESHOLD_DEG) {
            result.add(Advice.HEAD_TILT_LEFT)
        } else if (tilt < -HEAD_TILT_THRESHOLD_DEG) {
            result.add(Advice.HEAD_TILT_RIGHT)
        }

        // 2. 面部朝向（只判"是否正对"，不判方向）
        if (abs(faceYawRatio(face)) > FACE_YAW_THRESHOLD) {
            result.add(Advice.FACE_TURNED)
        }

        // 3. 人脸大小
        val sizeRatio = faceSizeRatio(face)
        if (sizeRatio < FACE_MIN_HEIGHT_RATIO) {
            result.add(Advice.FACE_TOO_SMALL)
        } else if (sizeRatio > FACE_MAX_HEIGHT_RATIO) {
            result.add(Advice.FACE_TOO_LARGE)
        }

        // 4. 头顶留白
        val headroom = headroomRatio(face)
        if (headroom < HEADROOM_MIN_RATIO) {
            result.add(Advice.HEADROOM_TOO_LITTLE)
        } else if (headroom > HEADROOM_MAX_RATIO) {
            result.add(Advice.HEADROOM_TOO_MUCH)
        }

        return result
    }

    /**
     * 人脸落三分点（复用 M3-02 ShiftAdvisor）。
     *
     * 把 [FaceDetector.FaceBox] 转成 [GeometryRules.SubjectBox]，用 [ShiftAdvisor.adviseToNearestThird]
     * 算"脸中心 vs 最近三分交点"的位移方向 + 距离档位。
     * 画面尺寸传 `1x1`（因为 FaceBox 已是归一化坐标，三分交点也是归一化的 1/3、2/3）。
     *
     * @return 位移指引（方向 + 档位）；已对齐时方向为 [ShiftAdvisor.Direction.NONE]
     */
    fun facePlacement(face: FaceDetector.Face): ShiftAdvisor.Shift {
        val box = face.box
        val subject = GeometryRules.SubjectBox(box.left, box.top, box.right, box.bottom)
        return ShiftAdvisor.adviseToNearestThird(subject, 1f, 1f)
    }
}
