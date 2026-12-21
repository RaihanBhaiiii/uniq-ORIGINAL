import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

val telegramApiId: Int = (
    localProps.getProperty("TELEGRAM_API_ID")
        ?: System.getenv("TELEGRAM_API_ID")
        ?: "0"
).trim().toIntOrNull() ?: 0

val telegramApiHash: String = (
    localProps.getProperty("TELEGRAM_API_HASH")
        ?: System.getenv("TELEGRAM_API_HASH")
        ?: ""
).trim()

android {
    namespace = "com.uniqbrowser"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.uniqbrowser"
        minSdk = 26
        targetSdk = 36
        versionCode = 17
        versionName = "1.6.6"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        buildConfigField("int", "TELEGRAM_API_ID", telegramApiId.toString())
        buildConfigField("String", "TELEGRAM_API_HASH", "\"$telegramApiHash\"")
    }

    buildFeatures {
        buildConfig = true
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
    implementation("io.github.tdlib-android:core:0.1.6")
    implementation("io.github.tdlib-android:ktx:0.1.6")
    // R8: okio references javax.annotation.Nullable; jsr305 provides it.
    implementation("com.google.code.findbugs:jsr305:3.0.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
