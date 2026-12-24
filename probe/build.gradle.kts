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
        versionCode = 44
        versionName = "0.34.0"
    }

    packaging {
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
    // 無線偵錯（要配對碼、連線有加密）用的函式庫，和它需要的加密元件
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    // 手機直接跟眼鏡講 ADB（偵錯協定）用的函式庫，只走區域網路
    implementation("dev.mobile:dadb:1.2.7") {
        // 這個函式庫把測試用的套件也帶進來了，App 裡用不到
        exclude(group = "org.junit.jupiter")
        exclude(group = "org.junit.platform")
        exclude(group = "org.junit.vintage")
        exclude(group = "junit")
    }
}
