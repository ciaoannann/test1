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
        versionCode = 23
        versionName = "0.16.0"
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
