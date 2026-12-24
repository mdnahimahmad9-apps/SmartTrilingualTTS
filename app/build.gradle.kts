plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// URL used by the "Download Starter Models" button.
// Override with: ./gradlew assembleDebug -PstarterModelsUrl="https://.../starter-models.zip"
val starterModelsUrl: String =
    (project.findProperty("starterModelsUrl") as String?)
        ?: "https://github.com/mdnahimahmad9-apps/SmartTrilingualTTS/releases/latest/download/starter-models.zip"

android {
    namespace = "com.smarttrilingual.tts"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.smarttrilingual.tts"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        // Only arm64-v8a keeps the APK small and the native library fast to load.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        buildConfigField("String", "STARTER_MODELS_URL", "\"$starterModelsUrl\"")
    }

    buildFeatures {
        buildConfig = true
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

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // sherpa-onnx v1.13.8 (JitPack). DO NOT upgrade to v2.0.0+:
    // v2.0.0 removed the built-in espeak-ng phonemizer (dataDir),
    // which standard Piper VITS models need.
    //
    // The top-level artifact is an aggregator POM. The Android AAR is
    // `com.github.k2-fsa.sherpa-onnx:sherpa-onnx`. Its JVM / desktop native
    // libraries are not needed on Android, so they are excluded.
    implementation("com.github.k2-fsa:sherpa-onnx:v1.13.8") {
        exclude(group = "com.github.k2-fsa.sherpa-onnx", module = "sherpa-onnx-jvm")
        exclude(group = "com.github.k2-fsa.sherpa-onnx", module = "sherpa-onnx-native-lib-linux-aarch64")
        exclude(group = "com.github.k2-fsa.sherpa-onnx", module = "sherpa-onnx-native-lib-linux-x64")
        exclude(group = "com.github.k2-fsa.sherpa-onnx", module = "sherpa-onnx-native-lib-osx-aarch64")
        exclude(group = "com.github.k2-fsa.sherpa-onnx", module = "sherpa-onnx-native-lib-osx-x64")
        exclude(group = "com.github.k2-fsa.sherpa-onnx", module = "sherpa-onnx-native-lib-win-arm64")
        exclude(group = "com.github.k2-fsa.sherpa-onnx", module = "sherpa-onnx-native-lib-win-x64")
    }
}
