plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.skyagent.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.skyagent.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 24
        versionName = "1.1.6"

        // v1.1.5: 온디바이스 LLM(LiteRT-LM 0.21.0 + LiteRT) 네이티브 라이브러리는 64비트 ARM(arm64-v8a)만 포함한다.
        // (AAR 자체는 여러 ABI 를 담고 있으며 arm64 네이티브는 16KB 페이지 정렬을 지원한다)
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

    buildFeatures {
        compose = true
    }
}

// v1.1.5: Kotlin 2.4.0 (litertlm-android 0.21.0 / kotlin-reflect 2.4.0 호환)
// kotlinOptions 대신 최신 compilerOptions DSL 을 쓴다.
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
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
    // v1.1.5: 온디바이스 LLM 엔진 — LiteRT-LM (Google Maven 최신 0.21.0, 2026-12-17)
    //  · 기존 MediaPipe tasks-genai:0.10.35 의 내장 LiteRT-LM 런타임이 Gemma 4(.litertlm, min_runtime_version 0.20.0)를
    //    열지 못해 네이티브 SIGSEGV/SIGABRT 로 강제종료되던 문제를 근본 해결한다.
    //  · AAR minSdk 24(앱 minSdk 26 과 호환), 네이티브 jni/arm64-v8a/liblitertlm_jni.so (16KB 페이지 정렬)
    //  · 전이 의존성: litert-ynnpack 2.5.0 · litert-gpu 2.5.0 · gson 2.14.0 · kotlin-reflect 2.4.0 · coroutines 1.11.0
    //  · API: Engine(EngineConfig) → initialize() → createConversation(ConversationConfig) → sendMessage/sendMessageStream → close()
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.21.0")
}
