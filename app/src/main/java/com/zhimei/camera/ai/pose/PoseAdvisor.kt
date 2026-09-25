package com.zhimei.camera.ai.pose

import com.zhimei.camera.ai.composition.GeometryRules
import com.zhimei.camera.ai.guidance.ShiftAdvisor
import kotlin.math.abs

/**
 * 身体姿态建议器（M8-03，BlazePose 路线）。
 *
 * 用 [PoseDetector] 输出的**人体框 + 4 关键点**（关键点 0=髋中点、1=肩中点），
 * 算出几个"拍人站姿"指标，映射成建议：
 *
 * 1. **身体倾斜**（肩中点相对髋中点的水平偏移比例）→ "身体往左/右歪了"
 * 2. **人体大小**（人体框占画面高度比例）→ "离近/远一点"
 * 3. **人体落三分点** —— 复用 M3-02 的 [ShiftAdvisor]，把人体框当主体框对齐三分点
 *
 * ## ★ 能力边界（务必知晓）
 * 本类基于 pose_detection 的 **4 个虚拟关键点**（髋中点 + 肩中点 + 2 辅助点），
 * 只能可靠算出"身体整体倾斜 / 大小 / 位置"这类**粗粒度站姿**。
 * 以下精细姿态**做不到**，需 pose_landmark（33 关键点）第二阶段：
 * - 手臂/腿的具体姿势、手势（需 33 点含手腕/手肘/膝盖）
 * - 精确身体朝向角度
 * 这些列为遗留（见任务清单 M8-03 备注）。
 *
 * ## 坐标约定
 * [PoseDetector] 输出归一化（0~1），本类全部按归一化处理，阈值也是归一化比例。
 *
 * ## 设计约束
 * - 纯函数、不依赖 Android 类，JVM 单测可直接跑。
 * - 不打日志（帧循环高频调用）。
 *
 * ## 阈值初值
 * 合理初值，待真机调优。
 */
object PoseAdvisor {

    /** 关键点索引（对齐 [PoseDetector] 类注释） */
    const val HIP_MID = 0
    const val SHOULDER_MID = 1

    /** 身体倾斜判定：肩中点相对髋中点的水平偏移 / 垂直距离，超过此值提示（≈11°） */
    const val TILT_RATIO_THRESHOLD = 0.2f

    /** 人体框高度占画面比例低于此值 → 离太远 */
    const val BODY_MIN_HEIGHT_RATIO = 0.3f

    /** 人体框高度占画面比例超过此值 → 离太近 */
    const val BODY_MAX_HEIGHT_RATIO = 0.9f

    /** 一条站姿建议 */
    enum class Advice {
        /** 身体向画面左侧倾斜 */
        BODY_TILT_LEFT,
        /** 身体向画面右侧倾斜 */
        BODY_TILT_RIGHT,
        /** 人体太小（离太远） */
        BODY_TOO_SMALL,
        /** 人体太大（离太近） */
        BODY_TOO_LARGE
    }

    /**
     * 身体倾斜比例（纯函数，供单元测试直接调用）。
     *
     * = 肩中点相对髋中点的水平偏移 ÷ 肩髋垂直距离。
     * - `0`：肩中点在髋中点正上方，身体竖直
     * - `> 0`：肩中点偏右 → 身体向右歪
     * - `< 0`：肩中点偏左 → 身体向左歪
     * 关键点不足（少于 2 个）或肩髋垂直距离退化时返回 0（无法判断，不提示）。
     */
    fun bodyTiltRatio(person: PoseDetector.Person): Float {
        val kp = person.keypoints
        if (kp.size <= SHOULDER_MID) return 0f
        val hip = kp[HIP_MID]
        val shoulder = kp[SHOULDER_MID]
        val dy = hip.y - shoulder.y
        if (dy <= 0f) return 0f
        return (shoulder.x - hip.x) / dy
    }

    /** 人体框占画面高度比例（纯函数） */
    fun bodySizeRatio(person: PoseDetector.Person): Float = person.box.height

    /**
     * 核心入口：分析一个人体检测结果，输出建议列表（空 = 站姿正确）。
     */
    fun analyze(person: PoseDetector.Person): List<Advice> {
        val result = mutableListOf<Advice>()

        // 1. 身体倾斜
        val tilt = bodyTiltRatio(person)
        if (tilt > TILT_RATIO_THRESHOLD) {
            result.add(Advice.BODY_TILT_RIGHT)
        } else if (tilt < -TILT_RATIO_THRESHOLD) {
            result.add(Advice.BODY_TILT_LEFT)
        }

        // 2. 人体大小
        val size = bodySizeRatio(person)
        if (size < BODY_MIN_HEIGHT_RATIO) {
            result.add(Advice.BODY_TOO_SMALL)
        } else if (size > BODY_MAX_HEIGHT_RATIO) {
            result.add(Advice.BODY_TOO_LARGE)
        }

        return result
    }

    /**
     * 人体落三分点（复用 M3-02 ShiftAdvisor）。
     *
     * 把 [PoseDetector.PoseBox] 转成 [GeometryRules.SubjectBox]，用
     * [ShiftAdvisor.adviseToNearestThird] 算"人体中心 vs 最近三分交点"的位移。
     */
    fun bodyPlacement(person: PoseDetector.Person): ShiftAdvisor.Shift {
        val box = person.box
        val subject = GeometryRules.SubjectBox(box.left, box.top, box.right, box.bottom)
        return ShiftAdvisor.adviseToNearestThird(subject, 1f, 1f)
    }
}
