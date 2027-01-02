import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.jj.glasstalk"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.jj.glasstalk"
        // CXR-L SDK 要求 Android 12 以上
        minSdk = 31
        targetSdk = 34
        versionCode = 309
        versionName = "0.99.81"
        // 他的手機是 arm64；別種手機的程式庫不放，省下來的位置給第二個模型的程式庫
        ndk { abiFilters += "arm64-v8a" }
    }

    // 0.57.1：固定用同一把簽章。
    // 12-24 才發現：之前沒指定，每次打包都是打包機當場產生一把新的，所以每一版的簽章都不一樣
    //（build-183、192、193、194 四版四個憑證）。JJ 的手機照樣蓋得過去所以一直沒發現，
    // 但守門腳本會擋（簽章不同就不裝），沒 root 的手機也更新不了，只能先移除再裝。
    // 金鑰不放在這個公開的程式庫裡：存在 GitHub Actions 的 secrets，打包時才解出來放到 app/signing.p12。
    // 本機沒有那個檔的時候（例如自己在電腦上打包）就照舊用預設的測試簽章。
    val ksFile = file("signing.p12")
    val ksPw = System.getenv("GLASSTALK_KS_PW") ?: ""
    if (ksFile.exists() && ksPw.isNotEmpty()) {
        signingConfigs {
            getByName("debug") {
                storeFile = ksFile
                storeType = "pkcs12"
                storePassword = ksPw
                keyAlias = "glasstalk"
                keyPassword = ksPw
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    packaging {
        // 程式庫壓起來放：守門程式只收 30 MB 以內的安裝檔
        jniLibs { useLegacyPackaging = true }
        resources {
            excludes += setOf("META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/AL2.0", "META-INF/LGPL2.1", "META-INF/*.kotlin_module")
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
    // Rokid CXR-L：只借用它的 AIDL 介面，由 GlassesLink 直接連 Hi Rokid 的服務
    implementation("com.rokid.cxr:client-l:1.1.0")
    // 鏡腿操作：手機用無線偵錯連進眼鏡，聽鏡腿觸控板的訊號（只在自己的區域網路裡）
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    // 練習口令用的第二個模型（ear2/fetch.sh 打包前下載）
    implementation(files("libs/sherpa-onnx.jar"))
}
