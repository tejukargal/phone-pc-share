plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.pcshare.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.pcshare.app"
        minSdk = 29
        targetSdk = 35
        versionCode = 2
        versionName = "2.0"
        // WebRTC ships native code per CPU type; real phones are ARM (64-bit, plus 32-bit for older phones).
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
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
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    implementation("io.getstream:stream-webrtc-android:1.3.10")
    implementation("com.squareup.okhttp3:okhttp:4.12.1")
}
