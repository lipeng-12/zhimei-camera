# 智美相机 —— R8 / ProGuard 规则（M7-06 起真正生效）
#
# ## 背景
# 在此之前 `release` 的 `isMinifyEnabled = false`，本文件**从未生效**过
# （体检发现 9、模板里还有一处拼写错误 `-renameSourcefileattribute`）。
# 一旦开启 R8，**靠反射加载的库**最容易在运行期炸：类被改名/删除 → `NoClassDefFoundError`，
# 而这类错误**编译期完全看不出来**（这也是它必须靠真机点一遍来验收的原因）。
#
# ## 三条纪律
# 1. **反射入口必须 keep**：TFLite（GPU/NNAPI 委托靠反射）、DataStore（Preferences 序列化）、
#    布局里按类名实例化的自定义 View；
# 2. **元信息必须留**：`Signature` / `InnerClasses` / `EnclosingMethod` ——
#    泛型与内部类的签名被擦掉后，反射按名字找类会失败；
# 3. **`-dontwarn` 只给"确定无害"的库**，绝不写 `-dontwarn **`（那等于关掉所有警告，把真问题一起放走）。

# ===== 元信息（拆解点名必须补的三项 + 注解 + 行号）=====
-keepattributes Signature,InnerClasses,EnclosingMethod
-keepattributes *Annotation*
-keepattributes RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations
# 保留行号并固定源文件名：崩溃堆栈仍然可读（否则线上崩溃只有混淆后的 a.b.c）
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ===== TensorFlow Lite =====
# 项目全部走原生 Interpreter API（统一封装在 ai/ModelRunner.kt）。
# ★ GPU / NNAPI 委托是**反射加载**的：按类名找 GpuDelegateFactory$Options、按库名找 native so ——
#   被 R8 改名或删掉就是运行期 NoClassDefFoundError（真机首跑已经踩过一次同类问题）。
-keep class org.tensorflow.** { *; }
-keep class org.tensorflow.lite.gpu.** { *; }
-keep class org.tensorflow.lite.nnapi.** { *; }
-dontwarn org.tensorflow.**

# ===== CameraX =====
# 该库自带 consumer 规则，这里是**双保险**：相机用例的构建大量依赖反射与泛型签名
# （UseCase / Extender / 配置解析），被裁掉的表现是"启动相机直接崩"。
-keep class androidx.camera.** { *; }
-dontwarn androidx.camera.**

# ===== DataStore（设置持久化 M1-06）=====
# Preferences 的读写走 protobuf-lite 的序列化路径，DataStore 内部也按接口找实现类。
-keep class androidx.datastore.** { *; }
-keep class androidx.datastore.preferences.protobuf.** { *; }
-dontwarn androidx.datastore.**
-dontwarn com.google.protobuf.**

# ===== Kotlin =====
# 保留元数据注解（Kotlin 的空安全/反射依赖它）。
-keep class kotlin.Metadata { *; }
-dontwarn kotlin.**
-dontwarn kotlinx.**

# ===== 自定义 View =====
# 布局 XML 里按**类名**实例化（CropOverlayView / EraseOverlayView / CompositionOverlay …），
# 必须保留三个标准构造器，否则 inflate 时抛 ClassNotFoundException / NoSuchMethodException。
-keep public class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# ===== 本项目自己的类 =====
# 不做整体 keep（那等于白开混淆），只保留"会被系统或框架按名字找"的入口。
# Activity：系统按 AndroidManifest 里的类名启动，名字必须能对上
-keep class com.zhimei.camera.MainActivity { *; }
-keep class com.zhimei.camera.editor.EditorActivity { *; }
# 枚举：设置项存的是**枚举名**（记忆规则 9），枚举名被混淆后旧设置就找不回来了
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum com.zhimei.camera.filter.FilterProcessor$FilterType { *; }
-keepclassmembers enum com.zhimei.camera.params.ParameterManager$WhiteBalance { *; }
-keepclassmembers enum com.zhimei.camera.editor.EditFilter { *; }

# ===== 已移除的依赖（对应规则一并删掉，避免误以为项目在用）=====
# - ML Kit（com.google.mlkit.**）：M1-01 已确认项目不使用任何 ML Kit 能力
# - tensorflow-lite-support：M1-01 已移除该依赖
# - 模板里那句被注释掉的 `-renameSourcefileattribute` 是拼写错误，已在上方以正确写法启用
