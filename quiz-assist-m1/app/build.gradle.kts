import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

// 正式签名配置：keystore.properties 不入库（.gitignore），密钥库丢失将无法升级安装！
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.local.quizassist"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.local.quizassist"
        minSdk = 24
        targetSdk = 34
        versionCode = 301
        versionName = "3.1"

        // ONNX Runtime 原生库只保留 arm64（真机均为 arm64-v8a，控制 APK 体积）
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        if (keystoreProps.isNotEmpty()) {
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
            // 不混淆：ONNX Runtime / Room 反射依赖多，未验证前保持与 debug 相同的类保留行为
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = if (keystoreProps.isNotEmpty()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    // .onnx 模型不压缩：避免安装期解压开销，且模型经内存加载不受 16KB 对齐限制
    androidResources {
        noCompress += listOf("onnx")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Robolectric 需要读取 res/ 资源（悬浮窗布局真实测量用）
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.activity:activity-ktx:1.9.0")

    // Room 题库落库
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // PaddleOCR (Mobile/Slim) 推理后端：官方 ONNX Runtime Android 包
    // 模型：PP-OCRv6 tiny det/rec（PaddlePaddle 官方 ONNX 导出，见 assets/ocr/）
    // 版本选择：1.32.0 的 arm64 so 达 34.6MB（APK 69MB），1.24.3 仅 ~15MB（APK 34.7MB），
    // 实测两者在本管线性能/精度一致，按 APK 体积敏感约束取 1.24.3
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.24.3")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    // JVM 单测运行环境没有内置 XmlPullParser 实现，Android 真机内置，无需打包
    testImplementation("net.sf.kxml:kxml2:2.3.0")
    // 悬浮窗布局在 JVM 里真实测量/渲染（无真机也能验证不同尺寸下的展示完整性）
    testImplementation("org.robolectric:robolectric:4.13")
    testImplementation("androidx.test:core:1.6.1")
    // 桌面版 ONNX Runtime：JVM 单测直接跑真实 PP-OCR 模型（全场景识别回归）
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.24.3")

    // 真实题库全链路回归测试：通过 -PquizBank=<xlsx路径> 注入题库；未指定则自动跳过
    tasks.withType<Test>().configureEach {
        (project.findProperty("quizBank") as String?)?.let {
            systemProperty("quiz.bank", it)
        }
        testLogging {
            events("passed", "skipped", "failed")
            showStandardStreams = true
        }
    }
}
