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
        versionCode = 57
        versionName = "1.2.8-test-webrtc"
    }

    // v1.0.1(재빌드): 고정 디버그 서명 키스토어.
    // GitHub Actions ubuntu-latest에서 매번 새 ~/.android/debug.keystore가 만들어지면
    // 기존 설치본과 서명이 달라져 업데이트 설치(INSTALL_FAILED_UPDATE_INCOMPATIBLE)가 실패한다.
    // 저장소에 포함한 고정 키(app/skyagent-debug.p12, 별칭 skyagent)로 항상 같은 디버그 서명을 만든다.
    // (디버그 빌드 전용 키이며, 비밀번호는 공개 디버그 키스토어 표준인 "android"이다.)
    //
    // v1.1.11: 정식 Release 서명 — 키스토어는 저장소에 절대 커밋하지 않는다.
    // CI(GitHub Actions)는 RELEASE_KEYSTORE_PATH / RELEASE_STORE_PASSWORD / RELEASE_KEY_ALIAS /
    // RELEASE_KEY_PASSWORD 환경변수로 서명하고, 환경변수가 없으면 서명 설정 없이(서명되지 않은 APK)
    // assembleRelease를 실행한다.
    val releaseStorePath = System.getenv("RELEASE_KEYSTORE_PATH")?.trim().orEmpty()
    val releaseStorePassword = System.getenv("RELEASE_STORE_PASSWORD")?.trim().orEmpty()
    val releaseKeyAlias = System.getenv("RELEASE_KEY_ALIAS")?.trim().orEmpty().ifBlank { "skyagent" }
    val releaseKeyPassword = System.getenv("RELEASE_KEY_PASSWORD")?.trim().orEmpty()
    val hasReleaseSigning = releaseStorePath.isNotEmpty() &&
        releaseStorePassword.isNotEmpty() &&
        releaseKeyPassword.isNotEmpty() &&
        file(releaseStorePath).isFile

    signingConfigs {
        getByName("debug") {
            storeFile = file("skyagent-debug.p12")
            storePassword = "android"
            keyAlias = "skyagent"
            keyPassword = "android"
            storeType = "PKCS12"
        }
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseStorePath)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                storeType = "PKCS12"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    // v1.2.3: AppLaunchMatcher 등 순수 Kotlin 로직 단위 테스트 (JVM)
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// Kotlin 2.4.0 — kotlinOptions 대신 최신 compilerOptions DSL 을 쓴다.
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// v1.2.6 (code 47): CI 가 assembleRelease 를 돌릴 때 JVM 단위 테스트 전체를 컴파일·실행해
// 모든 순수 로직(도구 상태/전송 검증/체크리스트/클레임 가드/배치/중복 차단/UI 읽기/화면 안정화 등)을 검증한다.
// (테스트 브랜치 전용 includeTestsMatching 필터 훅은 제거됨 — 모든 테스트가 그대로 돈다.)
tasks.matching { it.name == "assembleRelease" }.configureEach {
    dependsOn("testDebugUnitTest")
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
    // v1.2.8-test (code 53): Live Interactions WebRTC — Google WebRTC prebuilt for Android (Maven Central).
    //   org.webrtc.PeerConnection / DataChannel / 비디오 트랙(H.264·VP8 하드웨어 인코더 자동 협상) + 네이티브 .so 포함.
    implementation("io.getstream:stream-webrtc-android:1.3.10")
    // v1.1.7: 온디바이스 로컬 모델(LiteRT-LM) 기능과 의존성을 임시 삭제했다.
    //         (로컬 모델 오류로 인한 임시 삭제 — 순수 Gemini Live API 구성만 남긴다)

    // v1.2.3: 단위 테스트 (AppLaunchMatcherTest)
    testImplementation("junit:junit:4.13.2")
    // v1.2.8-test (code 53): JVM 단위 테스트에서 Live Interactions 프로토콜(org.json)을 실제 구현으로 검증한다.
    testImplementation("org.json:json:20240303")
}
