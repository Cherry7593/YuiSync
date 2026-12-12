pluginManagement {
    repositories {
        maven("https://maven.fabricmc.net/")
        maven("https://maven.kikugie.dev/releases")
        gradlePluginPortal()
        mavenCentral()
        maven("https://maven.aliyun.com/repository/public")
    }
}

plugins {
    id("dev.kikugie.stonecutter") version "0.9.8"
    id("dev.kikugie.loom-back-compat") version "0.4.3"
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven("https://maven.fabricmc.net/")
        maven("https://maven.aliyun.com/repository/public")
    }
}

rootProject.name = "yuisync-client"

// 版本中立纯 Java 核心（Java 21 字节码），可脱离 Minecraft 独立测试。
include("core")

// 极薄 Fabric 适配层：Stonecutter 多版本（1.21.11 / 26.1.2 / 26.2 / 26.3，26.3 为主开发树）。
include("mod")
val minecraftVersions = file("gradle/minecraft-targets.tsv").readLines()
    .filter { it.isNotBlank() && !it.startsWith("#") }
    .map { it.substringBefore('\t') }
stonecutter {
    create(":mod") {
        versions(*minecraftVersions.toTypedArray())
        vcsVersion = "26.3"
    }
}
