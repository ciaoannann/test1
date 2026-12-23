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
        versionCode = 102
        versionName = "0.42.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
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
    // Rokid CXR-L：只借用它的 AIDL 介面，由 GlassesLink 直接連 Hi Rokid 的服務
    implementation("com.rokid.cxr:client-l:1.1.0")
    // 鏡腿操作：手機用無線偵錯連進眼鏡，聽鏡腿觸控板的訊號（只在自己的區域網路裡）
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
}
