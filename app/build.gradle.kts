plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "br.com.baixavideo"
    compileSdk = 34

    defaultConfig {
        applicationId = "br.com.baixavideo"
        minSdk = 29
        targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    // Chave fixa: permite instalar uma versão nova por cima da antiga.
    signingConfigs {
        create("fixa") {
            storeFile = file("baixavideo.keystore")
            storePassword = "baixavideo"
            keyAlias = "baixavideo"
            keyPassword = "baixavideo"
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("fixa")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    // O yt-dlp e o ffmpeg são executados como arquivos, então precisam ser extraídos.
    packaging { jniLibs { useLegacyPackaging = true } }
}

dependencies {
    val ytdl = "0.18.1"
    implementation("io.github.junkfood02.youtubedl-android:library:$ytdl")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:$ytdl")
    // Acha rostos no próprio celular, sem internet.
    implementation("com.google.mlkit:face-detection:16.1.7")
}
