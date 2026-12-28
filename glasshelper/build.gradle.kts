import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.jj.glasshelper"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.jj.glasshelper"
        // 裝在眼鏡上的（眼鏡是 Android 12 左右），所以最低版本放低一點
        minSdk = 26
        targetSdk = 32
        versionCode = 76
        versionName = "0.53.1"
        ndk { abiFilters += "arm64-v8a" }
    }

    // 固定用同一把測試用的簽名：不然每次打包簽名都不同，眼鏡上的舊版蓋不上去，得先移除再裝
    signingConfigs {
        getByName("debug") {
            storeFile = file("helper-debug.jks")
            storePassword = "android"
            keyAlias = "helper"
            keyPassword = "android"
        }
    }

    // 辨識那一塊（sherpa-onnx 2.0.4）的程式庫很大，壓起來放，不然每次更新要傳很久
    packaging { jniLibs { useLegacyPackaging = true } }
    // 0.50.1：報給手機的版本直接用這裡的，不要再手動抄一份（0.50.0 忘了改，手機以為是舊版，選了模型不會換）
    buildFeatures { buildConfig = true }
    androidResources { noCompress += "onnx" }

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
    // 打包時由 ear/fetch.sh 下載好、對過指紋才放進來，不放在程式庫裡
    implementation(files("libs/sherpa-onnx.jar"))
}
