package com.zhimei.camera.ai.composition

/**
 * 拍摄模式（2026-10-05，老表提出）。
 *
 * ## 它解决什么
 * 老表原话：
 * > "这 app 现在不是无法分清拍人还是拍景，可不可以设置个按钮，点一下就可以切换模式，
 * > 拍人就以人为主角、景为承托，拍景则相反。"
 *
 * 这个直觉是对的，而且正好补上一个**真机验证暴露的硬伤**：
 * 在此之前，"拍人还是拍景"是**推断**出来的 —— 人像分割模型检出人就算拍人，否则拍景。
 * 但那个模型**只认人**，画面里没有人时它必然返回 `null`，所以：
 * - 它的"拍景"结论其实是"没检出人"，**不等于"这是个风景"**；
 * - 一旦出现**偶发误检**（真机实测约每 3 秒蹦一次），模式会在两套之间来回跳，
 *   用户看到的就是"相机一直在乱指挥"。
 *
 * → 给用户一个**明确的手动开关**，让他直接说了算；自动判断只在 AUTO 档兜底。
 *
 * ## 三档语义
 * - [AUTO]：相机自己判断（有人像主体 → 拍人；否则看有没有看点 → 拍景），
 *   保持"打开就会自动"的手感。
 * - [PORTRAIT]：**以人为主角、景作承托**。即使检出人像主体的置信度不够，也**不擅自退化成拍景**
 *   —— 用户已经说了要拍人，悄悄给他拍景比"什么都不做"更让人困惑。
 * - [SCENERY]：**以景为主角**。★ 必须**忽略人脸 / 人体**，
 *   否则镜头里路过一个人就跳走了（这正是"拍景则相反"的字面意思）。
 *
 * ## 为什么是纯函数
 * 判定逻辑（选哪一路主体、要不要进风景模式）全部放在这里，可 JVM 单测；
 * [com.zhimei.camera.MainActivity] 只负责按结论接线。
 *
 * ## 日志约定
 * 纯函数不打日志。上层在模式**变化**时记一条（模式是低频事件，不需要节流）。
 */
enum class ShootingMode {
    /** 自动：相机自己判断拍人还是拍景（默认） */
    AUTO,

    /** 拍人：以人为主角、景作承托 */
    PORTRAIT,

    /** 拍景：以景为主角，**忽略人脸 / 人体** */
    SCENERY;

    companion object {

        /** 默认模式：自动（保持"打开相机就会自动"的手感，与 Doka 一致） */
        val DEFAULT = AUTO

        /** 点一下循环：自动 → 拍人 → 拍景 → 自动。 */
        fun next(current: ShootingMode): ShootingMode = when (current) {
            AUTO -> PORTRAIT
            PORTRAIT -> SCENERY
            SCENERY -> AUTO
        }

        /**
         * 从持久化的名字解析（未知 / 空 → [DEFAULT]）。
         *
         * 存字符串而不是序号：序号会随枚举顺序变动而错位（旧数据读到别的模式）。
         */
        fun fromName(name: String?): ShootingMode =
            entries.firstOrNull { it.name == name } ?: DEFAULT

        /**
         * 结合当前画面，定出**实际生效**的模式（纯函数）。
         *
         * @param mode 用户选的模式
         * @param hasTrustedPerson 是否有**可信的**人像主体（调用方需先过可信度守卫）
         * @param hasInterest 是否找到了风景看点
         * @return 实际生效的模式；**`null` = 本帧判不出来**（调用方据此不出引导、不下发变焦）
         */
        fun resolve(
            mode: ShootingMode,
            hasTrustedPerson: Boolean,
            hasInterest: Boolean
        ): ShootingMode? = when (mode) {
            // 自动：人优先；没人再看有没有看点
            AUTO -> when {
                hasTrustedPerson -> PORTRAIT
                hasInterest -> SCENERY
                else -> null
            }
            // 拍人：只要没有可信人像主体就**不猜**。
            // ★ 关键：这里**刻意不看 hasInterest** —— 否则"用户按了拍人却没人在画面里"时
            //   会悄悄退化成拍景，用户会以为开关坏了。
            PORTRAIT -> if (hasTrustedPerson) PORTRAIT else null
            // 拍景：**完全不看 hasTrustedPerson** —— 风景优先，人只是点缀（"拍景则相反"）。
            SCENERY -> if (hasInterest) SCENERY else null
        }
    }
}
