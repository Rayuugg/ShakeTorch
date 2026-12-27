pluginManagement {
    repositories {
        maven { url = uri("https://aliyun.com") }
        maven { url = uri("https://aliyun.com") }
        maven { url = uri("https://aliyun.com") }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven { url = uri("https://aliyun.com") }
        maven { url = uri("https://aliyun.com") }
        google()
        mavenCentral()
        maven { url = uri("https://api.xposed.info") }
        maven { url = uri("https://jitpack.io") }
    }
}
rootProject.name = "ShakeTorch"
include(":app")
