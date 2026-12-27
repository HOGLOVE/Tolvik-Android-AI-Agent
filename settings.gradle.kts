pluginManagement {
    repositories {
        // Maven Central / Google 官方源置顶：KSP 插件 marker 在这两个源可稳定解析
        // （实测 repo.maven.apache.org 返回 200）。阿里云 gradle-plugin 镜像曾对
        // marker 返回 502，作为首位时会导致 Gradle 直接失败而不再尝试后续源，
        // 故降级为加速备选。
        mavenCentral()
        google()
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/central") }
        google()
        mavenCentral()
    }
}

rootProject.name = "MobileAgent"
include(":app")
