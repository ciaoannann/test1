import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.jj.rokidprobe"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.jj.rokidprobe"
        minSdk = 31
        targetSdk = 34
        versionCode = 3
        versionName = "0.3.0"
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
    // 手機直接跟眼鏡講 ADB（偵錯協定）用的函式庫，只走區域網路
    implementation("dev.mobile:dadb:1.2.7")
}
