plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.amlouwu7.toff"
    compileSdk = 34
    // NDK para la librería nativa (dr_flac + motor USB isócrono). Debe coincidir
    // con el instalado en .github/workflows/build-apk-private.yml.
    ndkVersion = "26.1.10909125"

    defaultConfig {
        applicationId = "com.amlouwu7.toff"
        minSdk = 26
        targetSdk = 34
        // 140 > 130 (versionCode de "1.3-apk") para poder instalar encima sin
        // INSTALL_FAILED_VERSION_DOWNGRADE.
        versionCode = 140
        versionName = "1.0"
        ndk {
            // Solo arm64: el motor usa atomics de 64 bits (atomic_long) que en
            // 32-bit requerirían libatomic; los DAC USB objetivo son arm64.
            abiFilters += listOf("arm64-v8a")
        }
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
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    // Librería nativa toff_usb_audio: decodificador FLAC bit-exacto (dr_flac) +
    // motor USB audio exclusivo (usbdevfs isócrono UAC1/UAC2).
    externalNativeBuild {
        cmake {
            path("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.media:media:1.7.0")
}
