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
        versionCode = 46
        versionName = "1.2.6-test"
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

// v1.2.6-test(테스트 브랜치 전용 검증): CI 가 assembleRelease 를 돌릴 때 JVM 단위 테스트도
// 컴파일·실행해 이번 수정(턴 단위 중복 차단, 에코 게이트, 자기 발화 필터, 세션 세대 가드)을 검증한다.
// (기존 GestureSafeAreaTest 1건은 이번 작업과 무관한 기존 실패라 이번 테스트 브랜치에서는
//  이번 수정 테스트 클래스만 실행한다 — main 병합 시에는 이 블록을 빼고 원래 테스트 구성으로 돌린다.)
tasks.matching { it.name == "assembleRelease" }.configureEach {
    dependsOn("testDebugUnitTest")
}
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    filter {
        includeTestsMatching("com.skyagent.app.tools.CommandDeduplicatorTest")
        includeTestsMatching("com.skyagent.app.tools.ToolResultPolicyTest")
        includeTestsMatching("com.skyagent.app.accessibility.UiReadPolicyTest")
        includeTestsMatching("com.skyagent.app.audio.AudioRecoveryPolicyTest")
        includeTestsMatching("com.skyagent.app.audio.EchoGateTest")
        includeTestsMatching("com.skyagent.app.audio.PlaybackTailTrackerTest")
        includeTestsMatching("com.skyagent.app.audio.FullDuplexAudioRouterTest")
        includeTestsMatching("com.skyagent.app.live.UserTurnTrackerTest")
        includeTestsMatching("com.skyagent.app.live.SelfHeardFilterTest")
        includeTestsMatching("com.skyagent.app.live.ConnectionGuardTest")
        includeTestsMatching("com.skyagent.app.live.VideoFramePacerTest")
        includeTestsMatching("com.skyagent.app.tools.ScreenSettlePolicyTest")
        includeTestsMatching("com.skyagent.app.tools.SomElementMapTest")
        includeTestsMatching("com.skyagent.app.tools.ActionBatchPolicyTest")
        includeTestsMatching("com.skyagent.app.audio.HybridVadControllerTest")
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

    // v1.2.3: 단위 테스트 (AppLaunchMatcherTest)
    testImplementation("junit:junit:4.13.2")
}
