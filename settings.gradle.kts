pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Rokid 官方公開 Maven 倉庫（CXR-L SDK）
        maven { url = uri("https://maven.rokid.com/repository/maven-public/") }
        // 會配對的 ADB 函式庫（libadb-android）放在這裡
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "GlassTalk"
include(":app")
include(":probe")
include(":glasshelper")
