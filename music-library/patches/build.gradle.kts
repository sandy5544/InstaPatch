import org.jetbrains.kotlin.gradle.dsl.JvmTarget

group = "io.github.sandy5544.music"

patches {
    about {
        name = "Music Library Audio"
        description = "Optional personal-library playback for YouTube Music"
        source = "https://github.com/sandy5544/InstaPatch.git"
        website = "https://github.com/sandy5544/InstaPatch"
        author = "sandy5544"
        contact = ""
        license = "GPL-3.0"
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }
