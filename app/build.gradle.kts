plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.skyagent.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.skyagent.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 21
        versionName = "1.1.4"

        // v1.1.0: 온디바이스 LLM(MediaPipe tasks-genai) 네이티브 라이브러리는 64비트 ARM(arm64-v8a)만 포함한다.
        // (AAR 자체는 arm64-v8a · armeabi-v7a · x86 · x86_64 를 모두 담고 있으며 16KB 페이지 크기를 지원한다)
        ndk {
            abiFilters.add("arm64-v8a")
        }
    }

    // v1.0.1(재빌드): 고정 서명 키스토어.
    // GitHub Actions ubuntu-latest에서 매번 새 ~/.android/debug.keystore가 만들어지면
    // 기존 설치본과 서명이 달라져 업데이트 설치(INSTALL_FAILED_UPDATE_INCOMPATIBLE)가 실패한다.
    // 저장소에 포함한 고정 키(app/skyagent-debug.p12, 별칭 skyagent)로 항상 같은 서명을 만든다.
    // (디버그 빌드 전용 키이며, 비밀번호는 공개 디버그 키스토어 표준인 "android"이다.)
    signingConfigs {
        getByName("debug") {
            storeFile = file("skyagent-debug.p12")
            storePassword = "android"
            keyAlias = "skyagent"
            keyPassword = "android"
            storeType = "PKCS12"
        }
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
        compose = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // v1.1.0: 온디바이스 LLM 엔진 — MediaPipe Tasks GenAI (Google Maven 최신 안정 0.10.35, 2026-04-27)
    //  · AAR minSdk 21(앱 minSdk 26 과 호환), targetSdk 34
    //  · 네이티브: jni/arm64-v8a/libllm_inference_engine_jni.so · OpenCL uses-native-library 선언 포함
    //  · API: LlmInference / LlmInferenceSession / ProgressListener (0.10.35 기준 확인)
    implementation("com.google.mediapipe:tasks-genai:0.10.35")
}
