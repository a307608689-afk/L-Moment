plugins {
    id("com.android.application")
    // 路线一 C0：Compose 编译器插件（Kotlin 2.x 起由该插件接管；AGP 9 已内置 Kotlin 编译器）
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.lmcamera.app"
    // 新 Compose / AGP 9 要求（本地已装 android-37.0 平台）
    compileSdk = 37
    // 预编译 ncnn（20261020）用较新的 NDK 构建，其静态库引用 NDK r26+ 才有的
    // libc++ 符号（std::__hash_memory）。留在工具链默认的 r25 会链接失败，故显式钉版本；
    // 缺失的符号由 LibcxxShim.cpp 补齐。
    ndkVersion = "26.3.11579264"

    defaultConfig {
        applicationId = "com.lmcamera.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 10600
        versionName = "1.6.0"
        ndk {
            abiFilters.add("arm64-v8a")
        }
    }

    buildFeatures {
        // 路线一：仅主界面玻璃层使用 ComposeView（View 业务层不动）
        compose = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // 仅分享用途：用自动生成的 debug 密钥签名，使 release 包可直接安装
            //（不走商店，不需要自建 keystore）。如需上架再换成正式签名。
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.18.0")

    // ---- 路线一 C0：Compose + 液态玻璃库（版本对齐 Inkvol 已验证组合）----
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    // backdrop 库（Inkvol 玻璃材质真身，Apache-2.0）+ 形状库（连续曲率胶囊 / lens 前提）
    implementation("io.github.kyant0:backdrop:2.0.1")
    implementation("io.github.kyant0:shapes:1.2.1")
}
