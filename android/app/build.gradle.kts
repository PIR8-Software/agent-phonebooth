plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.agentphonebooth"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.agentphone"
        minSdk = 28  // Android 9 (Pie) — BCR requirement
        targetSdk = 35
        versionCode = 26
        versionName = "0.1.25"
        val defaultWsUrl = providers.gradleProperty("PHONEBOOTH_WS_URL")
            .getOrElse("ws://127.0.0.1:8765/ws/phone")
        val allowCleartextRemoteWs = providers.gradleProperty("PHONEBOOTH_ALLOW_CLEARTEXT_WS")
            .getOrElse("false")
            .toBoolean()
        buildConfigField("String", "DEFAULT_WS_URL", "\"$defaultWsUrl\"")
        buildConfigField("boolean", "ALLOW_CLEARTEXT_REMOTE_WS", allowCleartextRemoteWs.toString())
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    // WebSocket (OkHttp)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // JSON (Moshi)
    implementation("com.squareup.moshi:moshi:1.15.1")
    implementation("com.squareup.moshi:moshi-kotlin:1.15.1")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // AndroidX
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
