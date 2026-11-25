import java.net.URL

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.orthodoxmuslim.clipper"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.orthodoxmuslim.clipper"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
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

    kotlinOptions {
        jvmTarget = "17"
    }
}

val downloadAppIcon by tasks.registering {
    doLast {
        val icons = listOf(
            "mipmap-xxxhdpi/ic_launcher.png" to "https://orthodoxclipper.pages.dev/icons/icon-512.png",
            "mipmap-xxxhdpi/ic_launcher_round.png" to "https://orthodoxclipper.pages.dev/icons/icon-512.png",
            "mipmap-xxhdpi/ic_launcher.png" to "https://orthodoxclipper.pages.dev/icons/icon-192.png",
            "mipmap-xxhdpi/ic_launcher_round.png" to "https://orthodoxclipper.pages.dev/icons/icon-192.png"
        )
        for ((relPath, iconUrl) in icons) {
            val outFile = file("src/main/res/$relPath")
            outFile.parentFile.mkdirs()
            if (!outFile.exists()) {
                URL(iconUrl).openStream().use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                }
            }
        }
    }
}

tasks.named("preBuild") {
    dependsOn(downloadAppIcon)
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    val media3 = "1.5.1"
    implementation("androidx.media3:media3-transformer:$media3")
    implementation("androidx.media3:media3-effect:$media3")
    implementation("androidx.media3:media3-common:$media3")
}
