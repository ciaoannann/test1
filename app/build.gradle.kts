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
        versionCode = 40
        versionName = "0.20.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
}
