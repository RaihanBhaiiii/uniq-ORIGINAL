plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.uniqbrowser"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.uniqbrowser"
        minSdk = 24
        targetSdk = 36
        versionCode = 17
        versionName = "1.6.6"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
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
    packaging { jniLibs.useLegacyPackaging = false }
}

dependencies {
    implementation("androidx.core:core:1.16.0")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.webkit:webkit:1.16.0")
    implementation("androidx.dynamicanimation:dynamicanimation:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("com.airbnb.android:lottie:6.6.7")
    implementation("com.google.zxing:core:3.5.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // Telegram MTProto via TDLib (prebuilt AAR, minSdk 23, 4 ABIs).
    implementation("com.github.capullo-tech:lib-tdlib-android:b6fd0e9ba0f0ec1f16253a1df3fab4dd5b7bc9c5")
    // R8: okio references javax.annotation.Nullable; jsr305 provides it.
    implementation("com.google.code.findbugs:jsr305:3.0.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
