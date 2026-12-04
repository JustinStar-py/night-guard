plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ir.yazd.guard"
    compileSdk = 36

    defaultConfig {
        applicationId = "ir.yazd.guard"
        minSdk = 29
        targetSdk = 36
        versionCode = 2
        versionName = "0.2.0-beta"
    }

    buildTypes {
        release { isMinifyEnabled = false }
        debug { isDebuggable = true }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    // Pure Kotlin app: no native libraries, Rust, JNI or NDK required.
}
