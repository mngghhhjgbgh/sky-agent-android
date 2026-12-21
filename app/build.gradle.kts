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
        versionCode = 28
        versionName = "1.1.10"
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

// Kotlin 2.4.0 — kotlinOptions 대신 최신 compilerOptions DSL 을 쓴다.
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
    // v1.1.7: 온디바이스 로컬 모델(LiteRT-LM) 기능과 의존성을 임시 삭제했다.
    //         (로컬 모델 오류로 인한 임시 삭제 — 순수 Gemini Live API 구성만 남긴다)
}
