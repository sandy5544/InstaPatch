pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
        maven("https://jitpack.io")
    }
}

plugins {
    id("software.morphe.patches") version "2.3.0"
}

rootProject.name = "music-library"

settings {
    extensions {
        defaultNamespace = "io.github.sandy5544.music"
        proguardFiles(rootDir.resolve("extensions/keep.pro").absolutePath)
    }
}
