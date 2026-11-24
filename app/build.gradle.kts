plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.uniqbrowser"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.uniqbrowser"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    // Release builds are split per CPU architecture and never ship a universal APK, so a
    // download only carries the Gecko engine build the device can actually run.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    buildTypes {
        release {
            // Gecko looks up its own Java classes from native code by name, so shrinking or
            // renaming them kills the engine while it starts. The download is dominated by
            // libxul.so anyway, so release builds leave the DEX side alone.
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    // Compress the engine's native libraries inside the APK. Uncompressed libraries make the
    // download ~140 MB per architecture; compressed they are less than half that, and Android
    // unpacks them once at install time instead.
    packaging { jniLibs.useLegacyPackaging = true }
}

dependencies {
    // Gecko 143 engine. One ABI per split APK keeps each download as small as possible.
    implementation("org.mozilla.geckoview:geckoview:143.0.20251003115653")
}
