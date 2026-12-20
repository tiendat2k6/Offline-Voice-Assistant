import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    id("com.google.gms.google-services")
}

android {
    namespace = "com.example.trolyao"
    compileSdk = 35

    // --- CẤU HÌNH ĐỂ SHERPA-ONNX ĐỌC MODEL TRỰC TIẾP KHÔNG GIẢI NÉN ---
    @Suppress("UnstableApiUsage")
    androidResources {
        noCompress.addAll(listOf("onnx", "txt", "vocab", "json"))
    }

    packaging {
        jniLibs {
            pickFirsts.add("lib/*/libonnxruntime.so")
        }
    }

    defaultConfig {
        applicationId = "com.example.trolyao"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters.add("arm64-v8a")
        }

        val properties = Properties()
        val localPropertiesFile = project.rootProject.file("local.properties")
        if (localPropertiesFile.exists()) {
            properties.load(localPropertiesFile.inputStream())
        }
        val authToken = properties.getProperty("JARVIS_AUTH_TOKEN") ?: ""
        val pcUrl = properties.getProperty("JARVIS_PC_URL") ?: "https://da-an-roi-nha.hihi"
        buildConfigField("String", "AUTH_TOKEN", "\"$authToken\"")
        buildConfigField("String", "PC_COMMAND_URL", "\"$pcUrl\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = true // Bật để app nhẹ hơn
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
        buildConfig = true
    }
}

dependencies {
    // --- ANDROID CORE ---
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.constraintlayout)

    // --- SHERPA-ONNX (SILERO VAD + ZIPFORMER-VI FALLBACK) ---
    implementation(files("libs/sherpa-onnx-1.12.20.aar"))

    // --- ONNX RUNTIME (CUSTOM TRAINED KWS CLASSIFIER) ---
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.17.1")

    // --- FIREBASE CLOUD MESSAGING (EXTENSIBLE COMMAND BUS) ---
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-messaging-ktx")

    // --- AUDIO & UTILS ---
    implementation("androidx.media:media:1.7.0")

    // --- TEST ---
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}