import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.hncscam.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.hncscam.app"
        minSdk = 28
        targetSdk = 36
        versionCode = 29
        versionName = "16.0.0-rust"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    flavorDimensions += "pkg"
    productFlavors {
        create("snapcam") {
            dimension = "pkg"
            // Qualcomm/vivo/iQOO AUX-camera whitelist package ID (unlocks hidden physical UW/Tele sensors!)
            applicationId = "org.codeaurora.snapcam"
            versionNameSuffix = "-snapcam"
        }
        create("standard") {
            dimension = "pkg"
            applicationId = "com.hncscam.app"
        }
    }

    androidResources {
        noCompress += listOf("tflite", "lite", "hsv3d")
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")

    // Google LiteRT 2.3.2 + Adreno 840 GPU + Qualcomm Hexagon NPU Runtime (SM8850!)
    implementation("com.google.ai.edge.litert:litert:2.3.2")
    implementation("com.google.ai.edge.litert:litert-gpu:2.3.2")
    implementation("com.google.ai.edge.litert:litert-npu-runtime-qualcomm:2.3.2")
}
