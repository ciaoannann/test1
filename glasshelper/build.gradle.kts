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
        versionCode = 4
        versionName = "0.4.0"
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
