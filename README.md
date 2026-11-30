# 智美相机 · ZhiMei Camera

> 一个**纯离线**的 Android AI 摄影辅助相机：取景时实时引导构图，对准后自动拉近，按下快门直接出片。

手机相机的自动模式只会帮你曝光，不会告诉你**该站哪、该把什么放进画面**。
这个 App 把这件事提前到按下快门前：先在画面里找到主体，再用一个白点和一个圆圈引导你把它挪到合适的位置，
对准之后相机自己把主体推到合适的比例——你不需要懂三分法，也不需要后期裁切。

---

## 它解决什么问题

| 痛点 | 做法 |
|---|---|
| 拍完才发现在相册里没法用 | 取景阶段就把构图问题指出来（上下左右往哪挪、地平线歪没歪） |
| 远处主体太小，放大又找不到主体 | **对准之后**相机逐级推近（×1.3/级），推到位就停 |
| 风景照不知道该拍哪一块 | 用边缘能量找"最值得拍的一块"，居中就自动拉近，偏出中心就请你把它转进圆圈 |
| 后期修图太麻烦 | 滤镜在取景时实时预览，按下快门就烘焙进成片 |

---

## 功能

**取景引导**
- 白点套圆圈对准（对标 Doka），对准后自动拉近
- **拍人 / 拍景** 两档手动切换（拍景档会完全忽略人脸人体）
- 风景看点检测：无人物也能自动找到可拍的画面主体
- 水平校正条、三分法辅助线、位移方向指引
- 人像姿势贴士、光线诊断、画面杂乱诊断

**拍摄**
- 徕卡风格滤镜 9 款（GPU 实时预览 + 强度调节，成片烘焙）
- 参数面板：曝光 / 饱和度 / 对比度 / 锐度 / 白平衡
- 构图就绪后自动拍摄（可开关）
- 稳定选优：举稳后连拍数帧，自动挑最清晰的一张
- 视频录制（带滤镜）、倒计时拍摄、水印

**拍后**
- 编辑页：裁剪、智能裁剪、轻修调节、修复

---

## 技术栈

| 项 | 版本 / 说明 |
|---|---|
| 语言 | Kotlin |
| 相机 | CameraX 1.3.1（Preview / ImageCapture / ImageAnalysis / VideoCapture） |
| 推理 | TensorFlow Lite 2.14（GPU delegate，失败自动降级 CPU） |
| 图像处理 | OpenGL ES 2.0（色彩矩阵 + 3D LUT） |
| 设置持久化 | DataStore Preferences |
| 构建 | Gradle 8.10 + AGP 8.5，Kotlin 2.0 |
| SDK | compileSdk 35 / targetSdk 35 / **minSdk 29**（Android 10+） |

---

## 环境要求

- **JDK 17**（Android Studio 自带的 JBR 即可）
- **Android SDK Platform 35** + Build-Tools
- 无需额外安装 Gradle —— 仓库已内置 Gradle Wrapper（8.10）

---

## 快速开始

```bash
git clone <this-repo-url>
cd zhimei-camera
```

**构建 Debug 包**

```bash
./gradlew assembleDebug          # Windows: gradlew.bat assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

**安装到真机**

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

**跑单元测试 / 静态检查**

```bash
./gradlew testDebugUnitTest      # 目前 836 个用例
./gradlew lintDebug
```

> ★ 首次构建会联网下载 Gradle 发行版与依赖。国内网络建议配置镜像，或先在本机缓存过一遍。

---

## 关于签名（重要）

仓库**不包含任何签名文件**，`app/build.gradle.kts` 里是"配置文件存在才启用 release 签名"的条件写法。
因此：

- 没有 keystore 也能正常 `assembleDebug`、跑单测、装真机；
- 只有 `assembleRelease` 会打出**未签名**包。

需要打签名版时，在项目根目录新建 `keystore.properties`：

```properties
storeFile=your-release.jks
storePassword=******
keyAlias=******
keyPassword=******
```

`.gitignore` 已排除 `*.jks`、`*.keystore` 与 `keystore.properties`，**请勿把它们提交上来**。

---

## 目录结构

```
.
├── app/
│   └── src/
│       ├── main/
│       │   ├── java/com/zhimei/camera/
│       │   │   ├── MainActivity.kt       取景界面与全链路编排（最大的一个文件）
│       │   │   ├── ai/                    ★ 全部纯算法与模型封装（见下）
│       │   │   ├── camera/                CameraX 封装、帧转换、变焦控制
│       │   │   ├── capture/               拍照管线（快门 → 处理 → 落盘）
│       │   │   ├── editor/                编辑页（裁剪 / 轻修 / 修复）
│       │   │   ├── filter/                GL 滤镜管线、色彩矩阵、LUT 生成
│       │   │   ├── params/                参数面板定义
│       │   │   ├── settings/              DataStore 设置持久化
│       │   │   ├── ui/                    自定义 View（构图层、参数面板等）
│       │   │   └── debug/                 性能仪表
│       │   ├── assets/models/             ⚠️ TFLite 模型文件（约 36 MB）
│       │   └── res/                       布局 / 文案 / 图标
│       └── test/java/                     单元测试（836 个用例，无 Android 依赖）
├── docs/                                  设计、规范、进度与排错手册
├── 开发日志/                               逐日开发记录
├── tools/                                 离线校验脚本（模型 / 设置键 / 平滑算法）
└── gradle/wrapper/                        Gradle Wrapper
```

`ai/` 下按职责分包，**每个算法都是可 JVM 单测的纯函数**（不依赖 Android 框架）：

| 包 | 职责 |
|---|---|
| `ai/composition` | 构图几何、锚点推荐、对齐状态机、自动取景、引导缓动 |
| `ai/subject` | 主体（人像分割）检测、风景看点（边缘能量）检测 |
| `ai/zoom` | 焦段推荐、对准判定、自动拉近控制器 |
| `ai/face` `ai/pose` | 人脸 / 人体姿态检测 |
| `ai/guidance` | 构图、姿势、光线、杂乱、位移五类文字建议 |
| `ai/tracking` | 主体追踪（跟丢保持 + 超时隐藏） |
| `ai/aesthetic` | 清晰度评分、稳定选优 |
| `ai/rules` | 场景规则引擎（模型不可用时的兜底） |

---

## AI 模型

全部随 APK 打包，**运行时不联网**。

| 文件 | 用途 | 输入 | 来源 |
|---|---|---|---|
| `selfie_segmenter.tflite` | 人像 / 主体分割（反推主体框） | 256×256×3 | MediaPipe Image Segmenter（Apache-2.0） |
| `blaze_face_short_range.tflite` | 人脸检测 + 关键点 | 128×128×3 | MediaPipe BlazeFace（Apache-2.0） |
| `pose_detection.tflite` | 人体检测（判断画面里有没有人） | 224×224×3 | MediaPipe Pose（Apache-2.0） |
| `scene_model.tflite` | 场景分类（人像 / 夜景 / 美食 / 风景） | 224×224×3 | EfficientNet-Lite0（Apache-2.0） |

模型的输入输出形状由 App 启动时自动读出并打印，见 `ai/ModelAssets.kt`，所以文档不会与实物不符。
更完整的登记见 `docs/模型清单.md`。

---

## 文档

| 文档 | 内容 |
|---|---|
| [`docs/需求文档.md`](docs/需求文档.md) | 完整功能需求与 UI 要求 |
| [`docs/技术规范.md`](docs/技术规范.md) | 架构设计、分层约定、性能要求 |
| [`docs/开发计划-碎片化任务拆解.md`](docs/开发计划-碎片化任务拆解.md) | 8 个里程碑、45 个小项 |
| [`docs/任务清单.md`](docs/任务清单.md) | **实时进度**与逐批次记录 |
| [`docs/项目速查-给AI的上下文.md`](docs/项目速查-给AI的上下文.md) | **73 条实测易错点** + 组件索引（改代码前必读） |
| [`docs/模型清单.md`](docs/模型清单.md) | 模型来源、体积、许可证 |
| [`docs/测试指南.md`](docs/测试指南.md) | 真机验证清单与 adb 用法 |
| [`docs/对标分析-伯虎光影-2026-11-06.md`](docs/对标分析-伯虎光影-2026-11-06.md) | 与同类产品的差距分析 |
| [`开发日志/`](开发日志/) | 逐日开发记录（含踩坑与根因） |

---

## 开发状态

- 8 个里程碑 45 个小项，已完成 **42 项**；剩余 3 项均需真机验收
- 单元测试 **836 个全部通过**（50 个测试类，纯 JVM，无 Android 依赖）
- `lintDebug` **0 errors**

---

## 已知限制

- **暂不支持横屏**：Manifest 锁定竖屏，横着拿手机会出现画面方向不符
- **主体检测模型只认人**：风景场景靠独立的"边缘能量看点"检测兜底，不是语义级理解
- **全离线**：没有云端大模型增强，弱光 / 逆光的表现取决于机型 ISP
- **仅 Android**：未做 iOS 版本

---

## 许可

本仓库**未附带开源许可证**，默认保留所有权利。
若需开源发布，请自行补充 `LICENSE`（并确认内置模型的许可证与本项目分发方式相容）。
