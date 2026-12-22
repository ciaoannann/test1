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
        // 無線偵錯函式庫（鏡腿操作用）
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "GlassTalk"
include(":app")
