// ★ 必须显式 import：在 Kotlin DSL 脚本里写全限定名 `java.util.Properties` 会被解析成
//   Gradle 的 `java` 扩展（JavaPluginExtension）下的 `util` 属性 → "Unresolved reference: util"
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 读取发布签名配置（M7-06）。
// 该文件**刻意不入库**（见 .gitignore 的 *.jks / keystore.properties）：
// 签名是发布资产 —— 泄露了别人能伪造你的更新包，丢了则**永远无法更新已发布的 App**。
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "com.zhimei.camera"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.zhimei.camera"
        minSdk = 29
        targetSdk = 35
        // 版本号与《智能取景相机 App 功能规格 v2.1》对齐（M1-01）：
        // 主版本对应规格大版本、次版本对应规格小版本。
        // 注意：应用**显示名**保持「智美相机」不变（已确认决策），只有版本号跟进规格。
        // 系统「应用信息」页读取的就是这里的 versionName，无需在代码里再写一遍。
        versionCode = 2
        versionName = "2.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    /**
     * 发布签名（M7-06）。
     *
     * 写成"**配置文件存在才创建**"是刻意的：这样换台机器 / 别人 clone 仓库后
     * 没有 keystore 也能正常 `assembleDebug` 与跑单测（只是打不出**签名版** release），
     * 不会一上来就构建失败。
     */
    signingConfigs {
        if (keystorePropsFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // ★ M7-06：开启 R8 压缩 + 混淆。
            //   在此之前是 false —— 也就是说 app/proguard-rules.pro **从未生效过**（体检发现 9）。
            //   风险集中在"靠反射加载的库"（TFLite GPU/NNAPI、DataStore、布局里的自定义 View），
            //   规则见 proguard-rules.pro，且**必须真机点一遍功能**才算验收（编译期看不出这类问题）。
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
            // 资源压缩（shrinkResources）暂不开：本项目资源都是静态引用、理论上安全，
            // 但"能省多少"与"会不会误删"都该在真机确认过再开，属下一步的小优化。
            isShrinkResources = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // 模型文件必须**不压缩**存放。
    // assets/openFd() 只对未压缩资源有效，而 AGP 默认会压缩 .tflite，
    // 一旦被压缩，TFLite 就无法用 mmap 零拷贝加载（会抛 "probably compressed"）。
    // 详见 ai/ModelAssets.kt 的说明。
    androidResources {
        noCompress += "tflite"
    }

    buildFeatures {
        viewBinding = true
    }

    // JVM 单测环境：让 android.util.Log 等无实现的方法返回默认值而不是抛
    // "not mocked"，使"带日志的纯工具类"（如 filter/LutPresets 的缓存入口）
    // 也能被直接测试。★ 注意：这不是"可以随便依赖 Android 类"的许可 ——
    // 默认值多为 null/0，仍可能造成静默错误；纯算法依旧要用自有数据类隔离（见记忆规则 13）。
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // AndroidX Core
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    // ★ androidx 的 OptIn 注解（2026-09-23 体检 🟡-11）
    // `Camera2ParamApplier` 使用 Camera2Interop 的**实验 API**，需要用 androidx 的 `@OptIn`
    // （Java 注解不被 Kotlin 的 `kotlin.OptIn` 识别，否则 lint 报 UnsafeOptInUsageError）。
    // 它虽由 CameraX 传递进来，但既然源码直接引用，就显式声明
    // —— 与易错点 43（"直接使用的 API 即使编译能过也要显式声明依赖"）同一条纪律。
    implementation("androidx.annotation:annotation-experimental:1.3.1")

    // CameraX
    val cameraxVersion = "1.3.1"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")
    // M8-01 录像：VideoCapture / Recorder 直接来自 camera-video。
    // ★ 它本来是 camera-view 的**传递依赖**（不写这行也能编译），但既然代码里直接使用它，
    //   就应当显式声明 —— 传递依赖的版本受上游牵制，哪天 camera-view 不再依赖它，
    //   编译会毫无征兆地失败。这与 M7-06 补 tensorflow-lite-gpu-api 是同一类问题，只是方向相反。
    implementation("androidx.camera:camera-video:$cameraxVersion")

    // TensorFlow Lite —— 全部走**原生 Interpreter API**（统一封装在 ai/ModelRunner.kt）。
    // tensorflow-lite-support 全程未被使用，已于 M1-01 移除。
    implementation("org.tensorflow:tensorflow-lite:2.14.0")
    implementation("org.tensorflow:tensorflow-lite-gpu:2.14.0")
    // ★ tensorflow-lite-gpu-api 必须显式声明：GpuDelegate 构造时引用 GpuDelegateFactory$Options，
    //   该类在 -gpu-api 里，而 tensorflow-lite-gpu 的 POM 并不传递依赖它 → 缺了会在真机
    //   NoClassDefFoundError（首次真机启动即崩）。M6-06 已把 ModelRunner 的 catch 改成 Throwable
    //   兜底降级 CPU，但补上依赖才能让 GPU 委托真正可用（否则一直走 CPU）。
    implementation("org.tensorflow:tensorflow-lite-gpu-api:2.14.0")

    // ★ 协程运行时 —— **不能删**（M1-01 实测结论）
    // 本项目代码里**没有直接使用协程**（统一用 Executor + Handler 做异步），
    // 但它并非冗余：androidx.lifecycle:lifecycle-common:2.7.0 自身就依赖
    // kotlinx-coroutines-core / -android，属于**必需的传递依赖**，库必然会被打进包里。
    // 显式声明的真正作用是**版本对齐** —— 传递依赖要求 1.7.1，而本地缓存只有 1.7.3，
    // 删掉这行会直接导致离线解析失败（实测报 No cached version ... 1.7.1 available）。
    // 结论：**"代码里没用到"不等于"可以移除"**，依赖还承担着版本冲突解决的职责。
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // DataStore —— 设置项持久化（M1-06）
    // 版本选 **1.0.0** 而非 1.1.x：自 1.1.0 起该库改为 Kotlin Multiplatform，
    // 根 aar 只剩一个 AndroidManifest.xml（真正的代码在 `-android` 子模块中），
    // 依赖解析多一层间接；1.0.0 是普通 Android 库、依赖更简单，在受限网络下更稳妥。
    implementation("androidx.datastore:datastore-preferences:1.0.0")

    // 已于 M1-01 移除的依赖：
    //   androidx.lifecycle:lifecycle-runtime-ktx / lifecycle-viewmodel-ktx
    //     —— 代码里未使用 lifecycleScope / ViewModel 等 ktx 扩展，可安全移除。
    //        但它们原本顺带把 lifecycle 各模块提升到了 2.7.0，这个"版本提升"效果必须保留，
    //        故改用下面的 constraints 对齐版本（见注释）。
    //   org.tensorflow:tensorflow-lite-support
    //     —— 始终走原生 Interpreter API，该库 0 处引用，可安全移除。

    // ★ 版本对齐约束（M1-01）
    // 下面这些模块**代码里没有直接调用**，但会被 material / activity / fragment 传递依赖进来。
    // 问题在于：传递依赖要求的是 2.6.1 / 2.3.1 / 2.1.0 等**较旧的版本**，而本机离线缓存里只有 2.7.0。
    // 原先之所以没问题，正是因为 lifecycle-viewmodel-ktx:2.7.0 把整条链
    // （savedstate → livedata-core → arch.core）一并提升到了 2.7.0。
    // constraints 只约束版本、不向编译类路径引入模块，正好用于保留这个提升效果。
    constraints {
        implementation("androidx.lifecycle:lifecycle-runtime:2.7.0")
        implementation("androidx.lifecycle:lifecycle-viewmodel:2.7.0")
        implementation("androidx.lifecycle:lifecycle-viewmodel-savedstate:2.7.0")
    }

    // Testing
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.1")
}
