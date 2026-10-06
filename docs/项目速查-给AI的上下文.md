# 项目速查：易错点与组件索引

> 本文件是「智美相机」项目的**开发上下文手册**，从长期记忆（MEMORY.md）迁出，避免记忆文件超限。
> **改动代码前先读本文件**，尤其是易错点清单（全部为实测踩坑，不是理论建议）。

---

## 一、易错点（★ 为实测付出过代价的）

1. **回收位图前判是否新对象** —— 同尺寸/角度的 `createBitmap` 可能返回原对象 → 一律 `ImageOps.recycleIfNot`。
2. 删 import 用"符号名"全文搜索确认，只搜调用写法会漏。
3. 测帧率别用窗口 `FrameMetrics`（PreviewView 走 SurfaceView 不经 App 绘制）→ 用 `Choreographer`。原则：指标必须覆盖目标链路。
4. ★ 索引/步长类算法改造必须"移植成脚本逐像素比对"验证（`tools/verify-*.js`），"读代码觉得对"不可靠。
5. TFLite `DataType` 枚举随版本变（2.14 无 `FLOAT16`）→ 用 `type.name.lowercase()`。
6. `assembleDebug` 报 UP-TO-DATE 不代表改动生效 —— 看产物（解 APK 搜 `classes*.dex`）。
7. ★ 依赖能否移除不能只看代码引用 → **唯一验证：删掉后真编译一次**。
8. ★ 设置持久化键是字符串，读写不一致编译器不报错 → 键用常量 + `node tools/verify-settings-keys.js`。
9. 枚举类设置存「名字」不存「下标」。
10. ★ Kotlin `$变量` 后紧跟中文会编译失败（汉字并入标识符）→ 必须 `${变量}中文`。
11. 复核"赋值即已使用"的假象（算了耗时却从未上报）。
12. 重构 = 搬家，功能一行不能变；分步走，每步编译 + 静态复验（括号平衡/旧符号清空/接线点齐全）。
13. ★ 单测纯函数不能碰 Android 类（`Rect`/`Bitmap`/`Context` 是 stub → "not mocked"）→ 用自有数据类或 `FloatArray`/`IntArray`。
14. 纯函数若需实例状态 → 抽 companion 静态函数，单测免 new。
15. ★ 平台常量/API 签名/可见性不凭记忆写 → `javap` 读本地 `android.jar`，或先编译一次让编译器说
    （M6-03：Material 1.11 的 `BaseSlider` 是**包内可见**，监听器要用 `Slider.OnChangeListener`）。
16. ★ 不可编译期验证的公式（GPU）→ CPU 镜像实现 + 单测锁死。
17. ★ 时间戳/外部输入值不能兼任"状态哨兵"（M5-05 用"时间戳==0"表示未计时，与合法 0 冲突）→ 用独立布尔/枚举。
18. ★ **浮点不变量断言必须带容差** —— `0.5f+0.08f` 减回 `0.5f` 比 `0.08f` 小 1.5e-8；失败只报 `AssertionError` + 差值 1e-8，几乎看不出原因。
19. ★ **`catch (Exception)` 抓不到 `Error` 及其子类** —— `OutOfMemoryError`、`NoClassDefFoundError`、`UnsatisfiedLinkError`
    都会让"本该降级"的路径直接崩。**可选能力/可选加速**（GPU 委托、大图解码、模型加载）的失败降级处，catch 一律用 `Throwable`。
    真机实测：GPU 缺 `tensorflow-lite-gpu-api` 依赖抛 NoClassDefFoundError，原 `catch(Exception)` 没接住 → 启动即崩。
20. ★ **导出/落盘要用原始数据重做，不能存屏幕上的降采样版** → 操作参数存成**与分辨率无关**的形式（归一化）才做得到。
21. ★ 几何/选区/修图类功能：**"操作参数（账本）"与"结果位图（展示）"分开存**；旋转/翻转时**要一起变的东西**包括
    **位图 + 方向账本 + 裁剪框 + 主体框 + 消除掩码** —— 漏一样不会报错，只会"框错位置/修图错位"且画面看着正常。
    掩码类（消除/选区）的旋转/翻转/缩放都要有纯函数 + 单测（`Inpaint.rotateMaskCw/Ccw/flipMaskHorizontal/scaleMask`）。
22. ★ **"跳过无用步骤"这类优化必须回头重审后续 `recycle`** —— 跳过意味着变量**仍指向调用方的位图**（M6-03 实测）→ 用 `owned` 标记。
23. ★ **多入口渲染必须共用一份"执行计划"**（纯函数 + 单测）—— 预览与导出各写一套判断必分叉（"屏幕所见 ≠ 存下来的"）；执行方**逐条照做、不写自己的 if**。
24. ★ 高频交互（拖滑杆）：**低分辨率实时反馈 + 松手按全尺寸重渲**；请求带**序号去重**，过期请求在进入线程时就丢弃；
    拿"中间质量结果"缓存时必须**只在最终质量时置干净**（dirty 语义）。
25. ★ **软阈值/权重优先于硬判定**（美颜/抠图/选区/滤镜通用）：硬阈值在交界处留**肉眼可见的处理边** → 用梯形斜坡；
    判据可量化：扫一遍输入，断言**相邻步进最大权重跳变**足够小（M6-04 用 < 0.1）。
26. ★ **"声明了但从未被赋值"的字段就是死路径** —— M6-04 的 `lastFaceBounds` 只有声明与读取、从无赋值，
    "人脸局部美颜"从未生效。排查要搜**赋值点**，不是搜引用。
27. **输入已量化 + 需要 pow/查表 → 预计算 256 项查表**（LUT、提亮曲线同套路）。曲线"自然性"的三条断言：
    **两端不动**（`lut[0]==0`、`lut[255]==255`）+ **亮部增量随亮度递减**。
28. ★ **图像变形一律"逆映射"**（遍历目标像素反查源），绝不正向推（留空洞 ⇒ 雪花噪点）；**必须读原缓冲、写另一个数组**；
    热循环**零分配**（采样点用复用的 `FloatArray(2)` 出参）。双线性要守**纹素中心约定**：`x0 = floor(fx - 0.5)`，
    少这一步是半像素偏移（肉眼看不出，但"圆心精确不动"失效、边界多吸进 1px）。
29. ★ **变形的正确性用"可量化现象"锁死，不靠肉眼**：`s=0` 恒等 / 区域外不变 / 圆心不动 / **环半径向外移（放大方向）** /
    盘内不吸进盘外内容（"内黑外白"零染色）/ 折叠单调性用单测。索引相关部分必须脚本逐像素比对（`tools/verify-eye-warp.js`）。
30. ★ **验证脚本本身要经得起推敲，且必须有阳性对照**：M6-05 第一版用"对称圆环重心到圆心距离"当环半径 ——
    **对称图形重心恒在圆心** ⇒ 全测成 0，误报"方向反了"；正确量是**能量加权平均距离**。`--buggy` 必须**真的失败**才算数。
31. ★ **"结果比操作晚到"的竞态用序号作废，不要加锁等待**（M6-06）：底图一旋转就作废在途识别/渲染
    （`ticket.incrementAndGet()`），否则旧坐标系的结果回来会把刚同步好的状态覆盖成错的。同套路见 `renderTicket`/`detectTicket`。
32. ★ **给不出靠谱结果时"什么都不做"优于"给个错的"**（M6-06）：建议类功能（取框/推荐/自动参数）宁可保持原状态 + 提示，
    也不要输出一个用户得先发现不对、再手动撤销的结果。判据写进纯函数的"拒绝条件"里，并用单测覆盖每条拒绝路径。
33. ★ **禁止并行编辑同一文件**（含"同一条消息里对同一文件发多个 Edit"）—— M6-06 一轮内静默丢 5 处改动
    （import 丢失直接编译失败、布局插入丢失）。**串行改，一次消息只碰同一文件的一处**，
    改完用脚本把**全部改动点**逐个核对（只核对最后一处正是最容易漏网的方式）。
34. ★ **改动前先核对代码现状**，别照着计划里的"动作清单"重复劳动：计划写着"改 BeautyProcessor 为滚动行缓冲"，
    但该步早在 M1-04 已完成。动手前读一眼目标函数 + 搜关键改动是否已存在。
35. ★ **阈值/常量"声明了"不等于"生效了"** —— M6-08 的 `WB_DEADZONE`（2% 死区）写在常量与文档里，
    但 `clampGain` 实际用的是另一个 0.4% 容差 → 表现是"只偏色 0.8% 的照片也会被动手修"。
    与"字段声明了但从未赋值"是同一类问题：**关键常量要用临界值卡在两侧的单测证明它真的在起作用**。
36. ★ **启动优化：先把"关键路径的终点"定义清楚，再把无关重活全部挪走**（M7-01）。
    本项目冷启动的终点 = **相机就绪、能按快门**；凡是与它无关的（模型加载、硬件探测、自检、清单扫描）
    都该延后到终点之后（**先 `post` 到下一轮消息循环，重活再放后台线程**，主线程只赋值）。
    延后之所以安全，是因为消费方**本来就有降级分支**（可空字段 → 走规则兜底）；
    跨线程赋值的字段记得 `@Volatile`，并且**一定要打一条"★ 关键指标 Xms"的里程碑日志**，
    否则优化完没有数字可比（等于没做）。全程 `catch Throwable` —— 延后初始化绝不允许影响主流程。
37. ★ **两条规则在边界打架时，要有明确优先级、并写进测试**（M7-02 实测）：
    水印"按比例缩字号"与"字号不小于 0.6 倍下限"在极端超宽时冲突 —— 正确语义是**下限优先**
    （宁可截断，也不让水印小到看不清）。我自己的测试期望先写错了（按比例算出 45，实际 54）。
    凡是有"两条规则可能在边界打架"的地方，都该有一条专门用例把优先级钉死。
38. ★ **处理"外部来源"的图片必须读 EXIF 方向**（M7-03）：本 App 自己拍的照片在保存前已经把旋转
    **烘焙进像素**（所以一直没遇到方向问题），但相册导入的（微信保存 / 其他相机）常常是
    "**像素躺着 + EXIF 标了 6**"，不读就会竖图横躺 —— 而且用户会以为"是这个 App 把图转坏了"。
    EXIF 1~8 恰好就是 D4 的 8 个元素 → **查表**成编辑页的方向账本，别自己发明映射；
    ★ 映射表要用**两套独立手段**验证（另写一套点映射实现 + D4 群恒等式），5/7 两个"转置"最容易写反。
    另外：**读取外部数据的失败不该让主流程失败**（读 EXIF 失败 = 按正常处理 + 记 `w` 日志）。
39. ★ **开了 R8/混淆之后，"打包成功"不等于"安全"——要解包复检两类事实**（M7-06）：
    ① **必留项仍在**（TFLite GPU/NNAPI、CameraX、Activity、布局里的自定义 View、**枚举成员名**）；
    ② **纯内部类确实被改名了**（证明 R8 真在干活，而不是"看起来成功其实没跑"）。
    ★ 特别提醒：**设置项存的是枚举名**，keep `values()/valueOf()` 不够，枚举常量名本身也要保（R8 默认会保，但别依赖默认）。
    另外三条构建事实：Kotlin DSL 里 `java.util.Properties` 会被解析成 Gradle 的 `java` **扩展**
    （必须显式 `import java.util.Properties`）；release 会跑 `lintVital`，`lint-gradle` **只在 Google Maven**
    （首次需 `GRADLE_ONLINE=1`，之后可离线）；签名配置写成"文件存在才启用"，缺 keystore 时仍能 debug 构建。
40. ★ **lint 的 `FullBackupContent` 检查能抓到"备份规则写错"这类隐形 bug**（M7-06 实测）：
    模板生成的 `backup_rules.xml` 用了 `no_backup`/`cache` domain（这两个只属于 Android 12 的
    `data-extraction-rules`），且 include 的是 `sharedpref` —— 而**本项目设置存在 DataStore**
    （`files/datastore/`）⇒ **用户换机恢复后设置全丢**，且完全不会被日常使用发现。
    正确写法：两个文件都只 `<include domain="file" path="datastore/"/>`。
    教训：**"从模板抄来的配置"也要当成代码来验证**（模板默认值往往和你的实现方式不匹配）。
41. ★ **"构建失败但没有任何报错"优先怀疑进程被外部杀掉（内存）**（M8-01 实测）：
    `assembleRelease` 连续三次**停在 `minifyReleaseWithR8` 之后、日志里既没有 FAILURE 也没有 OOM**
    （耗时还固定在 ~2 分钟）—— 这是被杀而不是抛异常的特征。本机 15.7GB 内存但空闲仅 2.7GB，
    Gradle 又默认按 **16 核**并发 ⇒ lint 跑完内存还没释放，R8 峰值再叠上去就超了。
    处置：① `org.gradle.jvmargs` 提到 3GB + `MaxMetaspaceSize` 上限 + `org.gradle.workers.max=4`；
    ② 把**重任务拆开跑**（`assembleRelease -x lintVitalRelease` 与 `lintVitalRelease` 分两次）。
42. ★ **"到达上限"类的终结码不是失败**（M8-01 录像）：CameraX 的 `ERROR_DURATION_LIMIT_REACHED` /
    `ERROR_FILE_SIZE_LIMIT_REACHED` 是**正常收尾并写出文件**的信号；当成失败提示 =
    告诉用户「录满那一段白录了」。判"内容是否有效"要看**产出**（`numBytesRecorded > 0` 且 uri 非空），
    不要看错误码是否为 NONE；这类"上限码"要单独归类并写单测钉死。
    同理：**可选权限缺失不该拦死主功能**（无麦克风权限 → 录无声视频 + 提示，而不是不让录）。
43. ★ **直接使用的 API，即使能靠传递依赖编译过，也要显式声明依赖**：`camera-video` 本是 `camera-view`
    的传递依赖（不写也能编译），但代码一旦直接引用它，版本就受上游牵制 —— 哪天上游不再传递，
    编译会毫无征兆地失败。这与易错点 7（依赖能否移除）是同一枚硬币的两面。

44. ★ **`CameraEffect` 的 targets 决定"滤镜进到哪一路"**（做 M8-02 时才发现）：
    `GlFilterEffect` 自 M5-01 起固定 `targets = PREVIEW` —— 换句话说**录像从来就没有过滤镜**。
    照片有"事后 CPU 烘焙"的机会（M5-04），视频没有（编码器直接编它拿到的帧），
    所以录像的滤镜必须挂在 `VIDEO_CAPTURE` 上。★ 两条铁律：
    ① **预览与成片必须同挂或不挂** —— 只挂预览就是典型的"所见非所得"；
    ② **照片那条路绝不能挂 `IMAGE_CAPTURE`** —— 照片的滤镜已由 CPU 烘焙，
       两处都挂会让照片被**双重上色**（预览看着对、成片却偏了），属最难排查的一类问题。
    推论：**"当时不需要"的能力边界，要在真正用到它之前重新读一遍**。

45. ★ **修"一类问题"时要按整条链路 / 整个技能横扫，不能只修被踩到的那一个点**（2026-09-23 体检的教训）：
    2026-09-21 真机闪退的根因是 `catch (Exception)` 接不住 `NoClassDefFoundError`，
    当时只把 **`ModelRunner.create()`（创建解释器处）** 改成了 `Throwable`，
    而 **`runImage()` 推理期**那 6 处 catch 全部漏改 —— 而 GPU 委托恰恰是**推理那一刻**才第一次
    加载 native so / 反射找类。于是形成一条完整逃逸链：
    `ModelRunner:229/245…` → `SceneClassifier:530` → `SceneClassifier:465` → `MainActivity:1025`
    → Executor 线程裸抛 → **进程被杀**。
    判据：**凡是"可选能力降级"的位置（GPU / 大图解码 / 模型加载 / 编码器），一律 `catch (Throwable)`**；
    改一处时用 grep 把同形状的 catch 全找出来一起改。

46. ★ **`lintDebug` 与 `lintVitalRelease` 报告的不是一回事**（2026-09-23 体检才发现）：
    `lintVitalRelease` 只跑 **fatal** 子集，所以项目此前"release 构建通过"**不代表没有 lint error**；
    跑一次 `lintDebug` 才发现 **21 errors + 89 warnings**（20 个 `UnsafeOptInUsageError` 集中在
    `Camera2ParamApplier`：import 了 `ExperimentalCamera2Interop` 却没写 `@OptIn(...)`；
    1 个 `MissingPermission` 在 `VideoRecordingHandler:203`）。
    → **验收前跑 `lintDebug`**，别只依赖 release 构建过不过。

47. ★ **"声明≠生效"的第三次复现**（前两次：`WB_DEADZONE`、`lastFaceBounds`）：
    `MainActivity:1415 updateGuidanceMessage(subjectBox, ...)` 的参数**从未被使用**
    （函数体用的是 `trackState.box`）。功能没坏（追踪框更合理），但**改了它不会有任何反应** ——
    正是最容易浪费排查时间的一类陷阱。**编译器警告 `Parameter 'x' is never used` 必须当真**，
    本项目构建长期只有 2 条警告，逐条清掉成本极低。

48. ★ **`awaitTermination` 超时后"继续释放"等于没修**：`shutdownNow()` 只置中断标志，
    TFLite 的 `interpreter.run()` 与纯位图运算**都不响应中断**。`MainActivity:1936` /
    `EditorActivity:1200` 当前在超时分支仍执行 `close()` / `clearBitmaps()` ——
    只是把"必然 use-after-free"改成了"超时才 use-after-free"。
    **正确做法：超时就不释放**（宁可不释放，也不能访问已释放内存），并把结论写进 `if` 分支。

49. ★ **`onDraw` 里不要 new 对象**（lint `DrawAllocation`）：`CompositionOverlay:196/202`
    每帧都 `RectF(...)` + `Paint()`，`EraseOverlayView:142` 每帧 `RectF(...)`。
    `Paint` 含 native 对象，创建代价高 → GC 抖动 → 取景偶发掉帧。**提为字段，只改值**。

50. ★★ **两套"自动"写同一个硬件时，必须显式约定谁让位**（2026-10-03 做 Doka 式自动拉近时）：
    本项目有**两条**会下发变焦的通路 —— M4-04 三档焦段（`updateFocalTier`）与新加的
    Doka 式自动拉近（`updateTargetAlign`）。两者各自逻辑都对，但同时在跑就会
    "你推 1.3x、我拽回 1.0x"地打架，用户看到的是**画面莫名抖动**（且日志里两边都在打 `i` 日志，
    很像"两个功能各干各的没问题"）。
    解法：**让其中一方显式续期共享的让位时间戳**（自动拉近每次下发后
    `manualZoomUntilMs = now + 冷却`），另一方读它自觉退场。
    教训：**新增"自动"能力前，先 grep 一遍有没有别人已经在写同一个硬件/参数**。

51. ★★ **提示文案的优先级写反了，会让"新功能看起来没生效"**（2026-10-03）：
    第一版写成 `hint = if (!aligned) "请对准圆环" else plan.hint`。问题是
    `plan.hint` 在**冷却期与不动作时是 null** —— 于是对准之后那 1.2 秒里提示退回显示
    "请对准圆环"，用户看到的是"我明明对准了，它还在让我对准"（以为功能坏了）。
    正确写法是**让主状态优先**：`hint = plan.hint ?: if (!aligned) "请对准圆环" else null`。
    同类陷阱：**"某分支返回 null" 在当前语境下到底是"没意见"还是"要清空"**，必须写清楚。

52. ★ **归一化坐标下的距离必须按宽高比校正**（2026-10-03）：
    归一化坐标 (0~1) 在横竖两个方向代表的**实际长度不同**（竖屏时纵向 1.0 比横向 1.0 长得多）。
    若直接 `sqrt(dx² + dy²)` 当"对准距离"，同一个"看起来一样远"的偏移，**垂直方向会被低估** ——
    表现是"用户觉得没对准，程序却判成对准了"。校正：`dy / (width/height)` 后再算距离。
    这与易错点 20（导出要用与分辨率无关的归一化）是同一枚硬币的两面：
    **归一化解决了跨分辨率，但没解决跨方向**。

53. ★★ **"从多帧里选一张"时，别拿分析帧当成品**（2026-10-03 做稳定选优时想清楚的）：
    分析帧（`FrameAnalysisResult` 的 gray/YUV）是**降采样**的，尺寸远小于成片。
    直觉上"既然我手里已经有 3 帧了，挑一张存下来不就完了" —— 那样得到的是**画质断崖**的糊图。
    本项目的正确做法：**用"稳定那一刻"的构图/参数重新按一次快门**（此刻手机是稳的，
    成片质量就是这批帧里最好的）。
    ★ 代价必须对用户讲明白：这样做本质是"**选时刻**"而非"选帧"。若用户要的是
    "相册里只出现 3 张中的 1 张"，就得改成 `ImageCapture` 连拍 3 张到临时目录再挑
    —— 每轮多写 2 张临时文件 + 明显更慢。**先确认用户要哪种，再选实现**。
    同类推论：**任何"拿中间产物当最终产物"的想法，先问一句"它的规格和成品一致吗"**。

54. ★★ **新增一个"会自动出片"的功能前，必须与既有的自动出片功能互斥**（2026-10-03）：
    本项目到目前有**三处**会触发拍照：快门、M5-05 构图就绪自动拍摄、本次的稳定选优。
    前两个各自都对，但**同时开启就是连拍**（用户按一次相册里多出一堆）。
    解法：**开关级互斥 + 明确提示** —— 开「稳定选优」时若「自动拍摄」开着，
    先把它关掉，并 Toast 讲清"两者都会自动出片"，**不能悄悄改状态**。
    反向还要再兜一层：`updateStableShot` 每帧检查 `autoCaptureEnabled`，开着就直接让位
    （即使有人从代码路径改了开关状态，也不会打架）。
    教训与易错点 50 同源，但形态不同：50 是"抢同一个硬件参数"，本条是"触发同一个副作用"。
    **判断方法：`grep` 一下这个副作用（这里是 `captureNow()`/`capture()`）还有谁在调**。

55. ★ **"在途状态"必须在关闭开关时一并复位，否则会残留到下次开启**（2026-10-03）：
    稳定选优有"正在收帧"这个跨帧状态（`selectingShot` + `shotCandidates` + 触发器计时）。
    若关开关只改 `enabled` 标志、不清理这些，用户下次打开开关会看到
    "**刚打开就立刻拍了一张**"（残留的收帧判定在下一帧立刻满足）。
    正确做法：`setStableShotEnabled(false)` 里调 `abortStableShot()` 清干净，
    且**在帧循环里也再兜一次**（`if (!stableShotEnabled) { ... reset(); return }`）。
    这与易错点 8（`setAutoCaptureEnabled` 关闭时复位触发器）是同一个坑的第二次出现 ——
    **凡是"开关 + 跨帧状态机"的组合，关闭路径必须显式复位**。

56. ★★ **"匹配失败走兜底" 是最危险的失败模式：它不报错，只是悄悄少做一件事**（2026-10-03 做底部卡片时）：
    `GuidanceCard` 要把 `"向下移一些"` 反解成方向 + 档位。第一版方向表只配了短式（`"下"`），
    而 `removeSuffix("移一些")` 得到的是 `"向下"` → 查表失败 → **静默退化成兜底卡片**。
    后果不是崩溃、不是异常、不是空白，而是**"这张卡片少了个箭头"** ——
    肉眼扫一眼根本看不出，可能上线很久都没人发现。
    → 两个动作：
    ① **兜底分支必须能"把原文原样显示"**（降级但不丢信息），这样最坏情况用户仍能看到提示；
    ② **补穷举测试**（8 方向 × 3 档位 = 24 种真实组合逐一断言），把"静默退化"钉死。
    教训推广：**凡是 `when/getOrDefault/?:` 这类"有兜底"的分支，都要问一句
    "走到兜底时用户会损失什么，这个损失能被察觉吗"**。察觉不到的损失必须靠测试抓。

57. ★ **挪动 `%d` 这类占位符时，必须同步挪调用方的参数**（2026-10-03，lint 抓到）：
    把 `video_mode_hint` 的 `%d` 挪到新串 `video_mode_hint_detail` 后，代码里仍在
    `getString(R.string.video_mode_hint, 分钟数)` → `String.format` 收到**没有占位符的格式串**，
    直接抛异常（**是崩溃，不是显示异常**）。
    这类问题的特点是"**资源文件与代码分处两地，编译器管不着**"。
    → 幸运的是 lint 的 **`StringFormatInvalid`** 正是为此存在，`lintDebug` 一定能抓到。
    ★ 与易错点 32（文案里写 `%` 要转义）同源：**改动格式串 = 改动代码契约，必须两处一起看**。

58. ★★ **"底部提示"永远只能有一个出口 —— 新增提示前先查还有谁在画**（2026-10-03 真机踩到）：
    取景页底部原本有**两套**提示在同时说话，各自逻辑都对、谁也没错：
    ① `CompositionOverlay` 用 Canvas 画的场景构图建议（主+副两行，锚在 `h * bottomSafeRatio`）；
    ② 给 `tvGuide` 加的「两行卡片」。
    真机一装就露馅：卡片区间 `[1710,1884]`，而叠加层主提示画在 1748~1796、副提示 1836
    —— **三行字糊成一团**。
    ★ 这类问题的隐蔽性在于：**两者在不同的渲染体系里**（一个 Canvas 直绘、一个 View 树），
    单看任一处代码都发现不了"它们位置重叠"。**必须真机截图 / `uiautomator dump` 才看得见**。
    → 处置：**合并到唯一出口**（老表选的方案），叠加层不再绘制、场景建议改走同一张卡片。
    ★ 教训推广：**任何"在屏幕上显示信息"的新需求，先 grep 一遍现有的显示通道**
    （Canvas 绘制 / TextView / Toast / 悬浮窗），确认不会两个一起说话。
    这与易错点 50（两套自动抢同一硬件）、54（两个功能触发同一副作用）是**同一族问题**：
    **副作用/输出通道只能有一个主人。**

59. ★★ **给帧循环加了 `return` 守卫，就要检查"依赖该循环推进的状态机"是否会永远卡住**（2026-10-03）：
    修录像模式提示被顶掉时，在 `onFrameAnalyzed` 开头加了 `if (isVideoMode) return`。
    这行本身没问题，但它顺带掐断了 `collectShotCandidate` 的调用 ——
    而「稳定选优」正处在"收帧中"时**依赖每帧登记候选来凑齐 3 帧**。
    结果会是：`selectingShot` 永远为 true，卡片停在"AI 正在选取最佳区域"，
    切回拍照后立刻莫名拍一张（残留状态被下一帧判定满足）。
    → 修法：**在"停止推进循环"的那个入口处，同步把依赖它的状态机收尾**
    （本次是在 `updateModeUi` 里对 `selectingShot`/`holdSteadyTrigger` 调 `abortStableShot`）。
    ★ 这是易错点 55（开关 + 跨帧状态机必须显式复位）的**第三次出现**，形态又变了：
    前两次是"关开关"，这次是"切换模式导致帧循环停摆"。
    **通用判据：凡是"由帧驱动推进"的状态机，只要有一条路径会让帧不再来，就必须在那里收尾。**

60. ★★ **相机变焦只能"居中放大"，没有任何平移 API —— 这一条决定了"自动取景"的正确形态**（2026-10-04）：
    本 App 唯一能驱动画面的手段是 `CameraControl.setZoomRatio`，而它永远是
    **以画面中心为基准放大**（想切镜头也只是"变焦到某倍数，由 HAL 决定是否换物理镜头"）。
    第一版 `SmartFramer` 按"在画面里**滑动**找一块最好的窗、再按窗宽算倍数"来写 ——
    **从根上就是错的**：窗在左边、我们却只能居中放大，实际看到的根本不是那块窗，
    主体甚至会被放大**挤出画面**。
    → 正解：候选窗**只能是居中的**。放大 z 倍后可见区域就是画面正中央的 1/z
      （归一化坐标下两轴同比缩放，所以**不要**再叠 16:9 换算，那会算错）。
      于是"选最佳区域"在本工程里 = **"选一个恰到好处的放大倍数"**。
    → 且必须有**安全闸**：主体要完整落在可见窗内、且不贴边，该档才允许被选中；
      否则直接淘汰（穷举 564 个主体位置验证：凡动手的决策，"切到主体" **0 次**）。
    ★ 推广：**动手写算法前先确认"我的执行器到底能做什么"**。约束决定算法形态，
      搞反了就会写出"看起来聪明、实际做不到"的逻辑 —— 而且单测还全绿（因为纯函数没撒谎）。
    ★ 主体"位置"偏了不归它管（拉不了），仍由「请对准圆环 / 向左移动」那套引导负责。

61. ★★ **"动作一旦生效，下一帧的决策必然变 IDLE" —— 别拿这个 IDLE 去撤销刚上屏的反馈**（2026-10-04）：
    智能自动取景下发变焦后，下一帧 `plan` 会因为"建议倍数 ≈ 当前倍数"必然返回 `IDLE`。
    第一版把"本次决策是 IDLE"理解成"没有更优区域了"，顺手去撤销提示框 →
    **提示框只闪一帧就消失**（这种"闪一下"在真机上极易被当成"功能没做"）。
    同理，`IDLE` 分支里还把"连续帧计数"清零了 → 防抖永远攒不够。
    → 正解：**提示的撤销只由独立的到期时间控制**（`now - actAtMs > FEEDBACK_MS`），
      与"本次决策是什么"**解耦**；`IDLE` 只负责"本帧不下发"，不负责"撤掉显示"。
    ★ 判据：**"这一次的决策结果"与"上一次动作的展示寿命"是两件事**，别用前者驱动后者。

62. ★★ **CameraX 多目标特效会多次调用 `onOutputSurface`**（2026-10-04，录像失败的根因）：
    录制时 `CameraEffect` 的目标是 `PREVIEW | VIDEO_CAPTURE`，CameraX 会**多次**回调
    `onOutputSurface`（官方文档原话：CameraX provides output **Surface(s)**）。
    原实现只留了一个 `pendingOutput` 字段 → 第二次调用被覆盖、或因为 `started` 已为 true 被忽略
    → 视频那路 Surface **永远拿不到帧** → 停止录制时报 `ERROR_NO_VALID_DATA`，
    界面表现为"录制时间太短，未生成视频"。
    → 正解：`EGLContext` 一个就够，但要绑定**多个** `EGLSurface`；
      每帧对每一路 `makeCurrent(i)` → `glViewport` → **各自的** `updateTransformMatrix` → `swapBuffers(i)`。
    ★ 关键细节：**每路必须用各自的 `updateTransformMatrix`** —— 预览与视频的分辨率/裁剪不同，
      共用一份矩阵会画歪。症状极具迷惑性："**预览完全正常，只有视频是坏的**"。
    ★ 同族：易错点 0（GLES 2.0 的坑）与 50（两套自动抢同一硬件）——
      凡"一路代码服务多路输出"，先确认**每路的参数是不是真的各自算过**。

63. ★ **换滑杆量程前先归零；被拖动过的滑杆要给"一键复位"**（2026-10-04）：
    ① `Material Slider` 要求 `valueFrom < valueTo` **且当前 `value` 在区间内**，
       `(to-from) % step != 0` 也会抛异常 → **切换参数量程前先把 value 置 0**
       （本项目所有参数量程都含 0，置 0 一定安全），再改 `valueFrom/valueTo/stepSize`。
       多参数共用一个 Slider 实例时，这一步漏了就**必崩**。
    ② 拖动过的滑杆很难精确回到 0（曝光是 0.5 步长，靠手感蹭不回去）→ 给一个"复位"更实际。
    ★ 附带一条测试经验：**别把浮点阈值写成"刚好等于"**。
      `isSafelyInside` 的边界用 `0.32f >= 0.3f + 0.02f` 断言会因 1 个 ULP 失败 ——
      改成测"明显在内侧 / 明显在外侧"两侧，稳定性远好于钉死边界。

64. ★★ **"主体检测"用的若是人像模型，它在风景里必然返回空 —— 而这会静默掐断整条链路**（2026-10-04 老表反馈）：
    老表原话："我对准一个大的画面时，他没有任何反应，**需要我手点一下画面中的某一个地方，
    他才提示**，不是他自动选好看的部分。"
    真因：`SubjectDetector` 用的是 **selfie_multiclass_256x256** —— 一个**人像**分割模型。
    画面里没有人（拍风景）时前景掩码基本为空 → `detect()` 返回 null →
    白点/圆圈/对准/自动拉近**整套引导压根不启动**。他"手点一下"走的是**手动圈选**
    （`manualSubject`，固定 30% 框），不是自动能力 —— 所以录屏里那个"半个屏幕的大黄框"
    其实是手动框画出来的 45%，根本不是检测结果。
    ★★ 教训：**"某个模块没反应"要顺着"它依赖的输入从哪来"往上查，而不是怀疑这个模块**。
      这次看起来像"对准太难"，实际是"根本没有主体"。**输入是空的，下游做什么都白搭。**
    ★★ 而且这类缺陷**最擅长伪装**：所有单测全绿、所有纯函数都对、编译零警告 ——
      因为它坏在"一个组件在某一类输入下恒返回 null"这条**跨模块的隐式契约**上。
    → 处置：新增 `ai/subject/InterestFinder.kt`（边缘能量找看点，纯函数、不引入新模型），
      并把主链路拆成**拍人模式 / 拍风景模式**两种（见组件索引）。
    ★ 与易错点 6（检测结果抖动）、R-2（主体框可信度）**同族：检测的"有没有/可不可信"
      必须显式判，不能默认它总是有**。
    ★ 顺带：`isTrustworthySubject` 当时**只用在焦段推荐**、没用在引导/对准链路 ——
      "守卫只守了一半"也是同一类问题（守卫要守在**所有消费者**前面，不是守一处了事）。

65. ★★ **容差必须与用户看得见的反馈一致；门槛再"科学"，够不着就等于没有**（2026-10-04）：
    老表反馈"对准没反应"。用他的录屏算了一遍：白点(245,403) 与圆圈(185,425)，
    576×1280 按宽高比校正后距离 **0.1109**，而旧 `EXIT_RADIUS` 才 0.10
    → **比"掉出对准"的门槛还大** → 状态永远停在 SEARCHING → 自动拉近**一次都没触发**。
    ★ 原设计把"圆圈半径（5%）"当成容差（0.06），等于要求用户把点**精确**送进一个小圈；
      可用户是**用整只手转动手机**去追一个几厘米的目标，精度根本到不了。
    → 正解（**两处必须同步改**）：
      ① `ENTER_RADIUS` 0.06 → 0.12、`EXIT_RADIUS` 0.10 → 0.18；
      ② 构图层**圆圈半径 5% → 12%**，即 `ALIGN_RING_RATIO` 与 `ENTER_RADIUS` **取同值**。
      这样**"点落进圆圈"与"判定已对准"是同一件事** —— 容差不再是"眼睛看不见的隐藏判定"。
      ★ 只放宽容差而不放大圆圈，会变成"明明还在圈外却算对准"，那是另一种错。
    ★ 回归测试直接复现实测的 0.111，并加一条"门槛不得被调回 <0.10"的防回归。
    ★ 推广：**凡"让用户去够某个阈值"的交互，先问一句"这个阈值用户的手够得着吗"**；
      并用真机录屏**量化**实测值，别靠体感猜。

66. ★★ **EGL：必须先 `eglMakeCurrent` 再建着色器/纹理；空 info log 就是"没建上下文"**（2026-10-05 真机，我自己的回归）：
    2026-10-04 把 GL 管线改成"支持多路输出"时，让 `EglEnv.init()` 不再绑定绘制表面
    （因为两路输出的到达顺序不保证），但 `setupAndRun` 里**紧接着就编译着色器** ——
    此时没有任何 surface 是 current，编译必然失败。
    真机日志（特征极好认，照这个认）：
    ```
    D EglEnv : EGL 上下文初始化成功 (ES2)
    E GlFilterProcessor: 着色器编译失败(顶点)   ← info log **为空**
    E GlFilterProcessor: 着色器编译失败(片元)   ← 顶点与片元**同时**失败
    I GlFilterProcessor: GPU 渲染资源已清理
    E Camera2CameraImpl: Cannot complete surfaceList within 5000
    E Camera2CameraImpl: Unable to configure camera 0, timeout!
    ```
    ★★ **空 info log 是关键线索**：说明编译根本没真正发生，而不是"着色器代码写错了"。
      两个着色器**同时**失败同理 —— 真的写错一般只错一个。
    ★★ **后果远不止"没滤镜"**：拿不到可用的 GL 管线就不会 `provideSurface`（提前 cleanup 返回）→
      CameraX 等 5 秒超时 → **相机配置失败、预览黑屏、ImageAnalysis 一帧都不来**
      （AI 引导/主体检测/自动取景**全部停摆**）。
      排查时极易误判成"模型坏了 / 分析器没注册" —— 其实相机压根没配起来。
      → **诊断口径：先看相机有没有配上（`Cannot complete surfaceList` / `Unable to configure camera`），
        再怀疑 AI 链路。**
    → 正解顺序：`init → 接入输出 → makeCurrentAt(0) → 建着色器/纹理 → 挂 SurfaceTexture → 渲染循环`；
      并加一道冒烟自检 `glGetString(GL_VERSION) != null`（没 current context 时它返回 null），
      一行判空就能在源头拦住。
    ★ 修复前后真机对照：着色器失败 2→0、相机超时 1→0、**帧分析 0→68 帧**、看点检测 0→85。

67. ★★ **守卫要挡在"所有消费者"前面 —— 只加在一处等于没加**（2026-10-05 真机）：
    `FocalRecommender.isTrustworthySubject` 早在 `updateFocalTier`（焦段）里用了，
    但**引导/对准这条链路一直没用**。真机日志抓到后果：
    ```
    引导目标更新: 当前=SubjectBox(top=0.96, bottom=0.97)   ← 占画面 1%、贴底边的条带
    顶部对准提示: 请对准彩色圆环
    ```
    → 屏幕上一会儿冒出「请对准彩色圆环」催用户去对准一块**地面/桌面纹理**，下一帧那个框又没了、
      提示跟着消失；而且它让"拍人模式/拍风景模式"**来回跳**（有框=拍人、无框=拍风景）。
      在用户眼里就是"这个相机一直在乱指挥"。
    ★ 这是易错点 64 结尾那句"守卫只守了一半"的**真机实锤**。
    ★ 判据：**凡是"某类输入要统一过滤"的规则，列一遍它的消费者，逐个确认**，
      别在第一个用得上的地方加完就以为完事了。

68. ★ **`git ls-files` / `git status` 会把中文路径转义成八进制 —— 直接 `grep 中文` 会静默返回 0 条**（2026-10-05 差点误判）：
    查 `开发日志/` 是否入库时，`git ls-files | grep 开发日志` 返回 0 条，
    差点得出"这个目录根本没提交"的结论（而实际上 12 篇全在库里，只是路径被显示成
    `"\345\274\200\345\217\221\346\227\245\345\277\227/2026-09-24.md"`）。
    → 正确姿势：`git -c core.quotePath=false ls-files | grep 开发日志`。
    ★ 同类坑：`git status --porcelain` 里中文文件名同样是转义的
      （所以本项目一直能看到 `"P0-GitHub\344\270\212\344\274\240-..."` 这种输出）。
    ★ 判据：**凡"grep 一个中文路径/文件名"得到 0 条结果时，先怀疑是转义而不是"不存在"** ——
      用 `--name-only` 看一眼原始输出，或加 `-c core.quotePath=false`。

    ★ 配套方法（2026-10-05 用上了，很好用）：**文档缺没缺，不要靠印象，用提交记录反查** ——
      ```
      git log --date=short --pretty=format:%ad | sort -u   # 有改动的日期
      ls 开发日志 | 取文件名前 10 位                        # 已写日志的日期
      → 求差集 = 该补的日期
      ```
      本次靠它查出最后一处缺口 `2026-09-26`（当天有提交但没日志）。
      ★ 反查还会顺手暴露反向差异：`05-19/20/28/29` 是"有日志无提交"
      —— 因为那几天还没建 git，属正常，**不用补也不要删**。
      ★ 判据：**"清单类"的东西永远用程序求差集核对，别用眼睛扫**。

69. ★★ **给用户"手动指定"的开关，必须禁止跨档静默退化**（2026-10-05，老表要的拍人/拍景按钮）：
    设计拍人 / 拍景手动切换时有个岔路口：**拍人档下没检测到人**，要不要自动退回拍景？
    → **不能退**。用户主动按了"拍人"，结果相机悄悄给他拍景 —— 他会认为**开关坏了**，
      这比"什么都不做并提示一句"糟得多。
    正解：`resolve(PORTRAIT, hasPerson=false, hasInterest=any) == null`（判不出来），
    并明确提示"暂时没找到人，对准后点一下屏幕指定主体"。
    ★ 同一枚硬币的另一面：**拍景档必须完全忽略人脸/人体** —— 否则镜头里路过一个人，
      主体就被抢走了（老表原话"拍景则相反"）。
    ★ 推广：**凡"用户明确表达意图"的功能，程序只能"照做"或"明说做不到"，
      不能默默改成另一种它认为更好的做法。**

70. ★★ **"比值型"门槛是尺度无关的 —— 越没内容的画面越容易通过，必须再配一道"绝对量"门槛**（2026-10-05 真机）：
    `InterestFinder` 原本只有一道 `confidence = 峰值/全局均值 ≥ 1.5` 的门槛。
    它是**尺度无关**的：画面越糊、越没内容，全局均值越低，
    **一个稍微有结构的角落反而更容易把比值顶上去**。
    真机对着近处糊墙实测：
    ```
    风景看点=(无)[峰值=15 均值=6 比值=2.33 门槛=25/1.5]，场景=风景
                                  ↑ 比值 2.33 远超 1.5，但绝对能量只有 15
    ```
    改前它会通过门槛，给出 `[0.00,0.00,0.23,0.31]` —— 一个**贴左上角的所谓"看点"**；
    而贴边的框，下游 `SmartFramer` 的安全闸必然全挡（居中放大装不下贴边框）
    → **永远不动作**，表现又是"自动取景没反应"。
    → 补 `MIN_PEAK_ENERGY`（峰值格的**绝对**梯度）：两道门槛是**与**关系，
      "相对突出"和"绝对有料"都要满足。
    ★ 推广：**凡用"相对/归一化"指标做判据，都问一句"那绝对量呢"** ——
      比值告诉你"这里比别处突出"，但不会告诉你"这里根本什么都没有"。

71. ★★ **诊断必须覆盖"两种结果"，否则等于没有诊断**（2026-10-05 真机）：
    上面那条差点查不出来，原因就是**日志只在"找到看点"时打峰值/均值**，
    而**被门槛拦下的那一半情况反而没有数据** ——
    于是无法回答"这块风景是真没看点，还是门槛把它误拦了"，也就无法校准门槛。
    → 补 `InterestFinder.energyStats()`（不做门槛判断，永远给出统计），
      日志同时带上**门槛值**，一眼就能看出"差多少"：
      `[峰值=15 均值=6 比值=2.33 门槛=25/1.5]`。
    ★ 判据：**写诊断日志时，先问"失败路径打不打日志"**。
      只打成功路径的日志，排查时永远是瞎子（与易错点 56 同源：兜底/失败分支最需要被看见）。
    ★ 附带：日志里**带上判据的门槛值**，比只给测量值有用得多 ——
      "15"不知道是好是坏，"15 vs 门槛 25"立刻就知道。

72. ★★★ **帧率一旦可变，所有"连续 N 帧"的防抖/超时都必须换成"连续 T 毫秒"**（2026-10-06，为治卡顿提速时踩到）：
    老表反馈"引导时一卡一卡的、没有 Doka 丝滑"，真机日志实测到根因：
    分析节流固定 500ms，而单帧分析本身要 ~385ms（场景分类 105ms + 主体/人脸/人体/灰度/看点 280ms）
    → **实际只有约 1.7 帧/秒**。白点只在出结果时才动，1.7Hz 的位置更新在人眼里就是"一跳一跳"。
    提速到 ~150ms 一帧之后，**所有按帧计数的常数同时失效**：
    | 原写法 | 提速后实际变成 | 后果 |
    |---|---|---|
    | `PERSON_CONFIRM_FRAMES = 2`（≈1 秒） | 0.3 秒 | 防抖窗口缩水 3 倍，偶发误检又开始让提示闪 |
    | `SMART_FRAMER_STREAK = 4`（≈2 秒） | 0.6 秒 | 自动取景的"连续确认"形同虚设 |
    | `SubjectTracker.LOST_TIMEOUT_FRAMES = 6`（≈3 秒） | 0.9 秒 | 主体框比原来更容易突然消失 |
    | `SceneStabilizer.CONFIRM_FRAMES = 3` | 随场景档一起变 | 场景标签切换变得过于灵敏 |
    ★★ 这类 bug **最擅长伪装**：单测全绿（单测也是"一帧一帧喂"的，帧率是测试自己定的）、
      编译零警告、逻辑读起来完全正确 —— **只有真机上才表现为"手感不对"**。
    → 判据：**改动分析帧率（或任何"每帧一次"的节拍）之前，先列一遍所有按帧计数的常数**，
      逐个换算成"它原本想表达的时间"，然后改成时间驱动（状态里存起始时间戳）。
    ★ 反例要留住：`StableShotSelector.TARGET_FRAMES` 这类**语义上就是"要收几帧"**的常数不用改，
      但要确认它仍在**测量档**推进 —— 一旦被挪到 60fps 层，3 帧 50ms 就收满，功能直接失效。

73. ★★ **"绘制"与"测量"要分层：位置更新必须跑满显示帧，判定必须与画出来的位置一致**（2026-10-06）：
    白点/圆圈的位置原来只在分析出结果时才更新（1.7Hz），这是"一卡一卡"的直接来源。
    提高分析帧率只能缓解、不能根治 —— 哪怕是 8Hz 的位置更新，对"跟着手移动的圆点"也远远不够。
    → 拆成两层：
    - **测量层**（分析线程，~5 帧/秒）：只负责"算出目标框" + 所有需要**按帧数**推进的逻辑
      （连续确认、收帧选优、焦段推荐、自动取景决策）
    - **显示层**（主线程，`Choreographer` 60fps）：把显示框**按时间缓动**到最新测量值 + 重绘
    ★★ **一致性的红线**：对准判定必须用**缓动后的那个框**，不能用原始测量值 ——
      否则又会出现"白点看着还在圈外，系统却说对准了"（与易错点 65 同源）。
      所以判定与绘制一起搬进显示层，两者永远读同一个框。
    ★ 缓动必须**时间驱动**（`α = 1 - e^(-dt/τ)`），不能"每帧乘个系数" ——
      后者在 60fps 与 30fps 下的收敛速度差一倍，用户看到的是"有时候跟手、有时候发黏"。
    ★ 配套的省电纪律：没东西可画时**必须停掉心跳**（`removeFrameCallback`），
      并在 `onPause` 也停 —— 一个每显示帧 `invalidate()` 的循环忘了停就是持续耗电 + 持着 Activity。
      ★ 但要注意区分"停绘制"与"降分析档"：风景自动取景模式下**没有圆圈可画**（停绘制），
        可相机仍在等"何时能自动拉近"，那个判断同样要跟手 → **分析不能降档**。

---

## 二、关键组件索引

- **推理** `ai/ModelRunner.kt` = 全项目唯一推理通路（一模型一实例 + synchronized；GPU 双兜底；输入规格读模型；`close()` 幂等）；
  多输出用 `runImageAll()`。**`load()` 每次新实例、无缓存** → 用完必须 `close()`（编辑页懒创建 + onDestroy 释放）。

- **模型** `assets/models/`（登记 `docs/模型清单.md`）：
  - `selfie_segmenter.tflite` = 显著性/主体检测，现为 **selfie_multiclass_256x256 标准算子版 15.6MB**（6 类输出，前景 = 1 − 背景通道）
  - `blaze_face_short_range.tflite`（224KB）
  - `scene_model.tflite` = EfficientNet-Lite0（17.7MB，ImageNet 1000 类）
  - 打包必须 `noCompress += "tflite"`。★ 原"单模型 ≤5MB"红线已被突破（老表确认接受 ~80MB APK）。美学打分已降级为规则。

- **设置** `settings/SettingsStore.kt`：新增一项要动**六处** —— Settings 字段 + KEY 常量 + `toSettings()` + `writeFrom()`
  + 便利 setter + `diff()`（另在 `loadBlocking()` 的日志里带上一句）。键用常量，改完跑 `node tools/verify-settings-keys.js`
  验证"读写对称 + 字段数与键数一致"（键是字符串，读写不一致编译器不报错）。

- **相机** `camera/`：CameraController、FrameConverter（唯一图像转换）、DeviceCapability、Camera2ParamApplier、CameraZoomController；
  `debug/PerfMonitor` + `PerfOverlay`。

- **启动与性能（M7-01）**：冷启动关键路径的终点 = **相机就绪**（`CameraController.start` 的成功回调）。
  `MainActivity.markLaunch`（打点）/ `scheduleDeferredInit`（相机就绪后 post）/ `runDeferredInit`（后台线程做重活）
  把模型加载、硬件探测、模型清单扫描、推理自检全部移出关键路径。
  ★ 日志 `★ 冷启动到可拍: Xms（目标 ≤1500ms）` 就是该指标的数字来源。

- **水印（M7-02）**：`capture/WatermarkRenderer.kt`（纯函数布局 + 原地绘制）。
  ★ 字号/边距按**短边**取比例（与分辨率无关）；超长文字先缩字号、到 0.6 倍下限后转截断（**下限优先**）；
  画在**滤镜之后**；`CaptureSnapshot.watermarkText` 传"最终文字"（空串 = 不画，拍照线程零判断）。

- **居中对准 + 自动拉近（2026-10-03，Doka 式）**：`ai/zoom/TargetAlignAdvisor.kt`
  （对准判定：两态 + 滞回 **0.12/0.18** + 宽高比校正）。
  ★★ 阈值 2026-10-04 已由 0.06/0.10 放宽（老表实测差 0.1109 就永远对不上，见易错点 65）；
  构图层 `ALIGN_RING_RATIO` 同步 5% → **12%**，与 `ENTER_RADIUS` **取同值** ——
  **"点落进圆圈"必须就是"判定已对准"**，否则容差成了看不见的隐藏门槛。
  + `ai/zoom/AutoZoomController.kt`（自动拉近：×1.3 步进、1.2s 冷却、上限 4x、占标 0.18~0.55、**六条拒绝路径**）。
  ★ 与 M4-04 三档焦段（`updateFocalTier`）**互斥** —— 自动拉近下发后续期 `manualZoomUntilMs` 让老的让位（易错点 50）。

- **稳定选优（2026-10-03，Doka 式）**：`ai/aesthetic/StableShotSelector.kt`（多帧选优纯函数：
  分差 < 0.05 时以清晰度决胜）+ `ai/composition/HoldSteadyTrigger.kt`（举稳 1.5s → TRIGGERED；失稳 → ABORTED）。
  编排在 `MainActivity.updateStableShot/collectShotCandidate/finishStableShot/abortStableShot`。
  ★ **出片是重新按快门、不是拿分析帧存**（易错点 53）；★ **与「自动拍摄」互斥**（易错点 54）；
  ★ **关开关必须清在途状态**（易错点 55）。开关持久化在 `SettingsStore.stableShotEnabled`。

- **主体检测（M2-02）** `ai/subject/SubjectDetector.kt` = `selfie_multiclass_256x256`（**人像**分割）
  ★★ **它只认人**：画面里没有人时返回 null（见易错点 64）。
- **风景看点检测（2026-10-04）** `ai/subject/InterestFinder.kt`（纯函数）：
  网格化边缘能量 → 3×3 平滑 → 从峰值格连通生长 → 归一化看点框；
  **置信度 = 峰值 / 全局均值**，低于 `MIN_CONFIDENCE`(1.5) 返回 null。
  不引入新模型（省体积 / 省电 / 离线 / 可单测）。用于**拍风景模式**的主体来源。
  ★ 数值结论先用 `sim_interest.py` 仿真核对过（见易错点 64 与文件注释）。

- **拍摄模式：拍人 / 拍景（2026-10-05 老表要求；2026-10-06 去掉「自动」档）**
  `ai/composition/ShootingMode.kt`（纯函数）：两档切换（`next`）、结论判定（`resolve`）、
  持久化名解析（`fromName`，未知值回落 `PORTRAIT`）。
  `MainActivity`：顶部栏**左侧** `tvShootingMode`（点一下切另一档）+ `setShootingMode` /
  `cycleShootingMode` / `updateShootingModeLabel` / `resetUiStateForModeSwitch`。
  ★★ **为什么要有它**：在此之前模式是**推断**出来的（人像模型检出人 → 拍人），
  而那个模型**只认人**、风景里必然返回 null → 它的"拍景"其实是"没检出人"，
  **不等于"这是个风景"**；再叠加偶发误检，模式会来回跳（见易错点 64）。
  - **拍人**（默认档）：以人为主角 → 走「对准圆圈 + 自动拉近」
  - **拍景**：以景为主角 → **完全忽略人脸/人体** → 走看点检测 → 看点居中则自动拉近，
    偏出中心则同样落到「请对准圆圈」（老表选的方案，对齐 Doka）
  ★ **默认选拍人的理由**：它出错时**能自我解释**（没找到人会明确提示"点一下指定主体"）；
    反过来若默认拍景，画面里站着人时相机却去框一片树，用户只会觉得功能坏了
    （"忽略人"这个语义从画面上完全看不出来）。详见 `ShootingMode.DEFAULT` 注释。
  ★★ **拍人档没有可信人像主体时不退化成拍景**（易错点 69），改为顶部提示"点一下屏幕指定主体"
  ★ 用户手点选的主体**优先于模式判定**（`sceneMode` 里的 `manual == null` 不能省）
  ★ 持久化存**枚举名**（`SettingsStore.shootingMode`，键 `shooting_mode`）—— 存序号会错位
  ★ 旧版本落盘过 `"AUTO"`：删档后它成为"未知名字"→ 安静回落默认（由单测钉死）。

- **取景引导的两层结构（2026-10-06 提速改版，**这是理解现在引导代码的关键**）**：
  - **测量层**：`MainActivity.updateGuideFrame(subjectBox, interestBox)`（分析线程投递，~5 帧/秒）
    负责：模式判定（`ShootingMode.resolve`）→ 追踪 → 推荐框 → 分岔（自动取景 / 请对准）
    → `updateFocalTier` → `updateStableShot`。**只算"目标框"，不画。**
  - **显示层**：`MainActivity.stepGuideDisplay`（`Choreographer` 60fps，`startGuideTick`/`stopGuideTick`）
    负责：`GuideSmoother` 把显示框按时间缓动到最新测量值 → `updateTargetAlign`（判定+自动拉近）
    → `CompositionOverlay.setGuideTarget` 绘制。
  ★★ 为什么必须分层、以及"判定必须用缓动后的框"：见易错点 73。
  ★ 只有测量层能放"按帧数推进"的逻辑（连续确认、收帧选优）；显示层放进去会被帧率吞掉语义。
  ★ 分析档位 `guideActive`：有主体/看点 → 快档（`ANALYSIS_INTERVAL_ACTIVE_MS`=100ms）；
    否则省电档（500ms）。**由 updateGuideFrame 按"眼前有没有引导"设置**，
    注意风景自动取景时是"停绘制但**不降**分析档"（理由见易错点 73）。

- **引导标记缓动器** `ai/composition/GuideSmoother.kt`（纯函数，`step(prev, target, dtMs, tau)`）：
  时间驱动的指数缓动（`α = 1 - e^(-dt/τ)`，τ 默认 80ms，dt 上限 100ms）。
  ★ 帧率无关（易错点 72/73）；首帧直接对齐（不出现"白点从角落飘过来"）。
  ★ 被两处复用：显示层的白点/圆圈（τ=80ms）、**看点框的目标侧平滑**（τ=250ms，
    `SceneAnalyzer.smoothInterestBox` —— 治的是"看点框在两个候选区域之间来回横跳"）。
  ★ 目标侧平滑带"跳变过大直接对齐"规则（`INTEREST_SNAP_DISTANCE`=0.30），
    避免换了主体时白点慢悠悠飘过整个画面。

- **取景引导的两种模式（2026-10-04，老表明确要求"没人的时候拍风景，有主要人物的时侯拍人"）**：
  入口 `MainActivity.updateGuideFrame(subjectBox, interestBox)`。
  - **拍人模式**（有人像主体 / 人脸 / 人体，**或用户手点选了主体**）：
    「白点套圆圈 + 对准后自动拉近」→ `updateTargetAlign`（见下条 A1）。
  - **拍风景模式**（看点居中且够小）：**不画圆圈**、不催"请对准彩色圆环"，
    由 `updateSmartFramer`（智能自动取景）自动拉近。
    ★ 看点**偏出中心**时（`SmartFramer.canFrame` 为 false）→ 落到通用的「请对准圆圈」流程。
  ★★ **两种模式各自只有一个"变焦的主人"**（易错点 50 同族）：风景模式**跳过**
    `updateFocalTier`（M4-04 三档焦段），否则三方抢镜头。
  ★ 主体优先级：**人工手点 > 人像主体 > 风景看点**；手点选出来的一律按拍人模式处理。
  ★ 灰度图与 ARGB 由 `FrameConverter.grayAndArgb()` **一趟取数**同时产出
    （`bitmapToGray`/`bitmapToArgb` 已不在热路径上；要 ARGB 必须由调用方按需索取，
    规则场景引擎只在"模型没结果/UNKNOWN"时才用得上）。

- **智能自动取景（2026-10-04）** `ai/composition/SmartFramer.kt`
  （纯函数：枚举放大档 → **安全闸** → 三项加权打分 → 保守门槛）。
  ★★ **只有"变焦"、没有"位移"** —— 唯一执行器是 `setZoomRatio`，只能**居中放大**（易错点 60）：
  候选窗只能是**居中的**，"选最佳区域" = **"选一个恰到好处的放大倍数"**。
  ★ **安全闸** `isSafelyInside`：主体须完整落在可见窗内**且不贴边**，该档才可被选中。
  编排在 `MainActivity.updateSmartFramer()`，**只在拍风景模式调用**；
  提示在 `CompositionOverlay.setSmartFramerWindow()`（青色虚线框 + 窗外压暗，四条矩形拼）。
  ★ 三道守卫：**持续 700ms 同一档**（`SMART_FRAMER_CONFIRM_MS`，2026-10-06 由"连续 4 帧"改来，
    见易错点 72）/ 1.8s 冷却 / **提示只显示 2.5s**（易错点 61）。
  ★ 复位统一走 `resetSmartFramerWindow(reason)`（四个入口共用，避免"压暗框永远留在画面上"）。
  ★ 开关 `SettingsStore.smartFramerEnabled` **默认开**（老表要"打开就会自动"；Doka 也没有这个开关，
    保留开关只是给他关掉它的退路）。

- **参数面板（2026-10-04 改版为「点参数 → 底部横向滑杆」）**：`params/ParamPanel.kt` = 参数表纯函数
  （量程 `from/to/step` + 数值显示口径 `formatValue` + 越界防护 `sliderPosition`）。
  渲染：`activity_main.xml` 的 `paramsPanel`（贴底）= `paramChips`（参数名横滚）+ **唯一一条** `paramSlider`
  + `tvParamValue` + `btnParamReset` + `btnParamClose`。
  ★ **只保留一个 Slider 实例**，切换参数时改它的 `valueFrom/valueTo/stepSize`；
  **换量程前必须先置 0**，否则旧值超出新量程会**直接崩**（易错点 63）。
  ★ 与滤镜条**互斥**：抽出 `setFilterPanelVisible()`，以保留 `CompositionOverlay.setBottomPanelOpen` 的副作用
  （直接置 `GONE` 会让底部提示文字不复位 → 又变成两处说话，见易错点 58）。
  ★ 白平衡不是滑杆：`selectParam(WHITE_BALANCE)` 提前 `return` 去弹列表，
  所以 `selectedParam` 恒为"有滑杆"的那几个参数（复位按钮据此不必再判类型）。

- **取景提示（2026-10-03 改版为两行卡片）**：`ai/guidance/GuidanceCard.kt` = **文案 → 卡片**的翻译层
  （动作短语 + 一行说明 + 图标 + 箭头角度，纯函数、无 Android 依赖）。
  渲染在 `MainActivity.showGuideCard()`，映射 `GuidanceCard.Icon` → drawable 在 `iconResOf()`。
  ★ **`GuidanceAdvisor` 一个字没改** —— 它同时是"防抖比对基准"，改它会牵连一大批测试（易错点旁挂设计）。
  ★ 卡片容器沿用 id `tvGuide`（内部才是 `ivGuideIcon` / `tvGuideAction` / `tvGuideDetail`），
  这样调用方不必认识新 id，既有约束锚点也不动。
  ★ 箭头**只存一张朝右的图**，靠 `ImageView.rotation` 转 8 个方向；非箭头图标必须**显式归零**
  （rotation 是控件属性，不随 drawable 复位）。
  ★★ **底部唯一出口**（易错点 58）：显示优先级 = **AI 引导（构图/光线/姿势）> 场景构图建议**，
  在 `showGuideMessage(text==null)` 时退回 `pendingSceneGuide`。
  `CompositionOverlay` **已不再绘制** `guideText`/`tipText`（方法保留但空实现）。
  ★ `onFrameAnalyzed` 开头有 `if (isVideoMode) return`（录像时整条引导链路停摆）
  → 对应的状态机收尾在 `updateModeUi`（见易错点 59）。

- **拍照** `capture/CaptureHandler.kt`：快门→相册编排 + 倒计时；独立单线程 executor。
- **录像（M8-01）**：`camera/CameraController.kt` 的 `CameraMode`（PHOTO/VIDEO）+ `start(targetMode)`
  + `bindOnce(...)`（两级降级：带滤镜不行就去掉滤镜重绑）+ `videoCapture` 属性；`Recorder` 实例复用。
  编排在 `capture/VideoRecordingHandler.kt`（时长取 CameraX 回执、只在整秒变化刷 UI、`isBenignEnd` 区分上限码、
  无麦克风权限录无声）；UI 在 `MainActivity`（`btnMode` 切模式、快门按模式分流、`recordingIndicator` 显示时长）。
  ★ 录像模式**不绑 ImageAnalysis**（不需要 AI 取景，少一路流更稳更省电）→ 录像时 AI 引导/AI 面板都停用。
  ★ 相册入口按类型分流（照片进编辑页、视频交播放器），靠 `lastMediaIsVideo` 记类型。
  ★★ **GL 管线必须支持多路输出 Surface**（2026-10-04 修，易错点 62）：
  录像时 `CameraEffect` 目标为 `PREVIEW | VIDEO_CAPTURE`，CameraX 会**多次**回调
  `GlFilterProcessor.onOutputSurface`。旧实现只有一个 `pendingOutput` 字段 →
  视频那路永远没帧 → 停止录制报 `ERROR_NO_VALID_DATA`（界面显示"录制时间太短，未生成视频"）。
  现为 `pendingOutputs` 列表 + `OutputSlot`（每路一份 transform 矩阵与 viewport），
  每帧对每一路 `makeCurrent(i)` → `glViewport` → **各自的** `updateTransformMatrix` → `swapBuffers(i)`；
  `EglEnv` 相应改为一个 context 绑**多个** surface（`addTarget/makeCurrentAt/swapBuffersAt`）。

- **A1 取景引导** `ai/composition/`（GeometryRules / FrameRecommender / AlignmentStateMachine）+ `ai/subject/` + `ui/CompositionOverlay.kt`
  ★ **Doka 式「对准圆圈 + 自动拉近」（2026-10-03）**：`ai/zoom/TargetAlignAdvisor.kt`（对准判定，白点 vs 圆圈，
    阈值 **0.12/0.18** 滞回 + **宽高比校正**）+ `ai/zoom/AutoZoomController.kt`（对准后乘性推近 ×1.3、冷却 1.2s、上限 4x）。
    编排在 `MainActivity.updateTargetAlign()`；顶部提示 + 对准脉冲在 `CompositionOverlay.setTopHint()/playAlignPulse()`。
    ★ 两条铁律：① **未对准时相机绝不下发变焦**（用户先对准、相机才帮忙）；② 自动拉近每次下发后要给
    `manualZoomUntilMs` 续期，否则与 M4-04 三档焦段**抢镜头**。
  （M5-05 `AutoCaptureTrigger` 帧驱动，勿另起 Handler）。

- **A2 拍人指导** `ai/face/FaceDetector.kt`（输出**归一化**框 + 6 关键点：0右眼/1左眼/2鼻/3嘴/4右耳/5左耳）
  + `ai/guidance/`（优先级 构图0 > 光线10 > 姿势20）。

- **A3 自动参数** `ai/rules/SceneRuleEngine.kt` + `params/ParameterManager.kt` + `ai/zoom/FocalRecommender.kt`。

- **A4 调色盘** `filter/`：FilterMatrices（色彩矩阵唯一出处，CPU/GPU 共用）/ gl/（自建 GL 管线，无新依赖）/
  LutPresets（参数化生成，不引外部 LUT）/ LutApplier（成片 CPU 烘焙，按行条带）。
  ★ 滤镜强度"朝恒等插值"且**必须同步到拍照路径**；拖动只改 uniform、松手才落盘。

- **B 拍后处理（M6）**：`image/ImageIo.kt` = 图片读写唯一实现（非破坏性 `saveToGallery` / `decodeSampled` 先读尺寸再 2 的幂降采样 /
  `readImageSize` 只读头 / `queryLatestPhoto`），拍照与编辑共用。
  - M6-01 `editor/EditorActivity.kt`：解码与保存独立单线程；退出先断 View 引用再 recycle。
    M7-03 起也支持**相册导入**（任意 uri，长按主界面相册按钮 → Photo Picker）：
    初始方向取自 EXIF（`editor/ExifOrientation.kt` 纯函数查表 1~8 → 方向账本）；
    `ImageIo.readExifOrientation` 只回报**原始取值**，翻译留给编辑页 —— 保持 `image` 包不反向依赖 `editor` 包。
  - M6-02 几何：`editor/CropBox.kt`（`EditorGeometry` 纯几何唯一出处）+ `editor/Orientation.kt`（＝D4 的 8 态）
    + `editor/ImageOps.kt` + `ui/CropOverlayView.kt`。
    ★ 导出按原分辨率重做；翻转＝**r 反号 + 镜像取反**（`F·R=R⁻¹·F`）；`createBitmap(filter=false)`；裁剪框存归一化并随旋转/翻转变换。
  - M6-03 调色：`editor/EditAdjustments.kt`（账本 + `EditStep` + **`EditPlan.of` 纯计划**）+ `editor/EditPipeline.kt`
    （**唯一**调色链，逐条照做、不写 if）。复用 `params/ImageAdjuster` + `filter/FilterProcessor` + `filter/LutApplier`。
    ★ 铁律：**预览与导出共用同一条链**；拖动用 720 低分辨率 + 松手全尺寸重渲；渲染请求带序号去重；`beginBusy` 作废在途渲染。
  - M6-04 美颜质量：`beauty/BeautyMask.kt`（`rangeWeight` 梯形软阈值 / `skinWeight` CbCr 肤色软权重 / `edgeGuard` 边缘保护）
    + `beauty/BeautyTone.kt`（档位→强度、`whitenLut` 256 项幂律提亮曲线）+ `BeautyProcessor`（磨皮 = 滚动窗口 × 肤色 × 边缘；
    美白 = 条带逐像素，**不建全尺寸临时位图**）。★ 效果必须**乘权重**而非全图同强度（否则背景一起糊 = 塑料感）；
    提亮用曲线而非铺白（否则高光撞 255 = 假白）。
  - M6-05 大眼：`beauty/BigEyeWarp.kt`（径向收缩、圆盘采样、眼位可信度、画幅一致性；`FaceGeometry` 存**归一化**眼位）
    + `tools/verify-eye-warp.js`（逐像素比对 + `--buggy` 阳性对照）。★ 眼位来自分析帧关键点，归一化跨分辨率 + 1.5s 时效
    + 三重守卫（画幅一致 / 眼位可信 / 半径下限）。`BeautyProcessor` 顺序 **大眼 → 磨皮 → 美白**。
  - M6-06 智能裁剪：`editor/SmartCrop.kt`（纯函数：主体框 + 比例 → 建议框；四条拒绝条件）+ `EditorActivity` 里懒创建 `SubjectDetector`。
    ★ 主体框是"第四样要一起变的东西"；识别结果带 `detectTicket` 序号；**识别不设 busy**；用户拖过框后自动建议不覆盖。
  - M6-07 消除去物：`editor/Inpaint.kt`（纯函数：距离加权扩散 inpainting + `scaleMask` 最近邻缩放 + `rotateMaskCw/Ccw/flipMaskHorizontal`）
    + `ui/EraseOverlayView.kt`（涂抹笔刷层）+ `ImageOps.inpaint`（Bitmap↔IntArray 搬运）。
    渲染链顺序 **消除（全图）→ 裁剪 → 缩放 → 调色**。★ 消除掩码是"要一起变的东西"**第六样**；导出时掩码缩放后按原分辨率重做。
    ★ 简化版 inpainting：均匀背景好、复杂纹理有糊块。
  - M6-08 一键轻修（B3）：`params/AutoEnhance.kt`（**全纯函数**：`analyze` 统计 / `planFrom` 保守计划 /
    `mergeLevel` + `mergeBeauty` 合并）+ `params/ImageAdjuster` 的可选 `customGains`（自定义通道增益，
    优先于枚举白平衡且**不叠加**）。接入在 `CaptureHandler` 拍照链 ⓪ 步（先把成片缩到 160px 统计）。
    ★ 保守红线：白平衡 ±7% + **2% 死区**、色调 ≤±6 档、美颜只给兜底档且与用户**取较大值**、
    用户手选白平衡时尊重用户；**取景画面刻意不变**（只作用成片）。开关存 Settings 第 7 项（默认关）。

- **单测**：`app/src/test/java/...`，全过。`isReturnDefaultValues = true` 已开（可测带 Log 的工具类，但默认值可能 null/0 需警惕）。
  用例/套件数一律实测（`app/build/test-results/testDebugUnitTest/TEST-*.xml` 统计）。

- **验证脚本** `tools/`：`verify-settings-keys.js`（设置键契约）、`verify-eye-warp.js`（大眼变形逐像素）、
  `verify-smoothing.js`（磨皮像素对比）等。改索引/步长类算法必须同步更新并跑通。

---

## 三、真机调试

- 设备（2026-09-21 起）：`IVMBDUKNORAUAIC6`，Redmi 22041211AC / Android 14 / arm64。adb 在 `C:/android/sdk/platform-tools/adb.exe`。
- 常用：`adb devices` →（offline 时 `adb reconnect offline`）→ `adb install -r app-debug.apk` →
  `adb logcat -c` → `adb shell am start -n com.zhimei.camera/.MainActivity` → `adb logcat -d | grep -E "FATAL|加载成功|降级"`。
- 抓崩溃：`adb logcat -d -b crash`。
- ★ 真机首跑暴露的问题，**JVM 单测永远抓不到**（单测不加载真实 dex）——关键能力（模型加载、GPU、native）必须真机验证。
- **视频类功能的验证手法**（M8-02 备好，全程不需要 ffmpeg）：
  ① 分辨率 / 时长 / 体积：`adb shell content query --uri content://media/external/video/media`
     （MediaStore 已解析过视频元数据，比自己写 MP4 解析器省事）；
  ② **画面内容**（例如"滤镜到底有没有进视频"）：用系统播放器播放 → `adb exec-out screencap -p > x.png`
     → 直接看图判断颜色；
  ③ 反推画质档位：看录制结束日志里的「平均码率」（4K 约 30~50Mbps、1080p 约 10~20Mbps）。
  ⚠️ 本机**没有 ffmpeg**，且 venv 的 pip 装不上任何包（报 `No matching distribution`，清代理也无效）
  → 不要指望"抽帧脚本"这条路。
- **UI 状态用截图验证比 dump 可靠**：`uiautomator dump` 在录像/复杂界面下会拿到不完整的树
  （实测同一时刻 dump 显示"待录"而截图显示"录制中"）→ 关键 UI 一律 `adb exec-out screencap -p` 看图。
- 注意 `exec-out` 是 **adb 的选项**（`adb exec-out screencap -p`），写成 `adb shell exec-out …` 会报
  `inaccessible or not found`。

---

## 四、发布与构建（M7-06 起）

- **Debug**：`node …\build.js assembleDebug` / `testDebugUnitTest`（技能 `android-offline-build`）
- **Release（含 R8 混淆）**：`node …\build.js assembleRelease`
  - ★ **首次需要 `GRADLE_ONLINE=1`**：`lintVital` 依赖 `com.android.tools.lint:lint-gradle`，
    它只在 **Google Maven**（`dl.google.com` 直连可达），本地缓存通常没有；拉到一次之后即可离线
  - 产物：`app/build/outputs/apk/release/app-release.apk`（**68MB**，R8 后比 debug 小约 12MB）
  - 混淆映射表：`app/build/outputs/mapping/release/mapping.txt` —— 线上还原崩溃堆栈要它
- **签名**：`zhimei-release.jks` + `keystore.properties`（**都在 .gitignore 里，绝不入库**）；
  配置读法是"文件存在才启用"，缺了也能 debug 构建。
  ★ 一旦用于正式发布，**签名文件丢了就再也无法更新已装机的 App**（Android 要求更新包签名一致）。
- **混淆验收姿势**（对应易错点 39）：解包复检"必留项仍在 + 内部类已改名"，**两者都要看**。
- **lint 是朋友**：`lintVitalRelease` 会在 release 构建时拦住致命问题
  （M7-06 就是靠它抓到备份规则的两个真 bug）。
- ★ **lint 与 R8 在内存在紧张时要拆开跑**（M8-01 实测）：同一次构建里 lint 跑完内存尚未释放，
  R8 的峰值再叠上去会被系统杀掉 —— 表现为「日志停在 `minifyReleaseWithR8` 且**没有任何报错**」。
  拆法：`build.js "assembleRelease -x lintVitalRelease"` + `build.js lintVitalRelease`，两步都验证到。
- ★ **`build.js` 会踩"日志句柄被占"的坑**（2026-09-23 实测连中两次）：现象是**耗时 0 秒 / exit=1**，
  而且它打印的"关键行"其实是**上一次构建的旧日志内容** —— 看起来像"新构建失败了"，极易误判。
  根因：build.js 固定重定向到 `build.log`，而 Gradle 守护进程会继承该文件句柄并长期持有，
  下一次 cmd 打开同名文件就失败。
  → 绕过办法：用工作区的 **`verify-run.js`**（环境设置与 build.js 完全一致，但**日志名带时间戳**）。
- ★★ **绝不要用 `cd /c/zhimei && gradle.bat …` 这种命令行方式**（2026-09-23 实测踩坑）：
  **bash 的 `cd` 会解析 junction**，Gradle 最终拿到的是含中文的真实路径（`C:\Users\李鹏 鹏\Desktop\智美相机`）
  → 测试 worker 的 classpath argfile 含中文 → **33 个测试类全部 `ClassNotFoundException`**
  （Gradle 会报"测试失败"，极易误判成代码被改坏了）。
  正确姿势只有一种：**由 Node 传 `cwd: 'C:\\zhimei'`**（Windows CreateProcess 原样传递，不解析 junction）。

---

*本文件与 `.workbuddy/memory/MEMORY.md` 配套：记忆文件只留"最高频必守项 + 指路"，完整清单在此。*
*最后更新：2026年10月3日（真机验证：底部提示合并为唯一出口；新增易错点 58~59）*
