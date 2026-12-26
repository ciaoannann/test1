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
        versionCode = 58
        versionName = "0.45.1"
    }

    // 12-25：探測之前沒指定簽章，每次都是打包機臨時產生的，probe-216 換了一把，手機上的舊版就蓋不過去。
    // 改成跟 GlassTalk 用同一把固定金鑰：存在 GitHub Actions 的 secrets，打包時才解出來放到 probe/signing.p12，不進程式庫。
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
