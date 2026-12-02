plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.fourwsevenw.recorder"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.fourwsevenw.recorder"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1-experimental"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}
