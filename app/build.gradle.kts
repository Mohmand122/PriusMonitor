plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.prius.monitor"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.prius.monitor"
        minSdk = 21
        targetSdk = 34
        versionCode = 12
        versionName = "0.10.1-pro"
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

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // USB OBD2 adapters (FTDI, CH340, CP210x, PL2303)
    implementation("com.github.mik3y:usb-serial-for-android:3.8.0")
}
