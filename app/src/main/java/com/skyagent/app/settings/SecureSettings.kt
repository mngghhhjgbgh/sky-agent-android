package com.skyagent.app.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Gemini API 키와 모델 ID, 그리고 v1.1.0 실행 모드(로컬 LLM 온디바이스) 설정을
 * EncryptedSharedPreferences(AES-256)에 저장한다.
 * v1.1.1: 로컬 서버(Ollama / LM Studio) 모드와 그 설정 필드는 완전히 삭제했다.
 */
class SecureSettings(context: Context) {

    private val appContext = context.applicationContext

    private val prefs: SharedPreferences = try {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            appContext,
            "sky_agent_secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (t: Throwable) {
        // Keystore 문제 등으로 암호화 저장소를 만들지 못하면 앱이 죽지 않게만 처리한다.
        appContext.getSharedPreferences("sky_agent_fallback_prefs", Context.MODE_PRIVATE)
    }

    var apiKey: String
        get() = prefs.getString(KEY_API, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_API, value.trim()).apply()
        }

    var modelId: String
        get() {
            val stored = prefs.getString(KEY_MODEL, DEFAULT_MODEL) ?: DEFAULT_MODEL
            return stored.trim().ifBlank { DEFAULT_MODEL }
        }
        set(value) {
            prefs.edit().putString(KEY_MODEL, value.trim().ifBlank { DEFAULT_MODEL }).apply()
        }

    // ---------------------------------------------------------------- v1.1.0 실행 모드

    /** "gemini" (Gemini Live API) · "local_llm" (온디바이스 LLM). v1.1.1: 로컬 서버 모드 삭제. */
    var runMode: String
        get() {
            val stored = prefs.getString(KEY_RUN_MODE, RUN_MODE_GEMINI) ?: RUN_MODE_GEMINI
            return if (stored in RUN_MODES) stored else RUN_MODE_GEMINI
        }
        set(value) {
            prefs.edit().putString(KEY_RUN_MODE, if (value in RUN_MODES) value else RUN_MODE_GEMINI).apply()
        }

    /** 온디바이스 LLM 모델 파일의 절대 경로 (filesDir/local_models/...) */
    var localModelPath: String
        get() = prefs.getString(KEY_LOCAL_MODEL_PATH, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_LOCAL_MODEL_PATH, value.trim()).apply()
        }

    /** 온디바이스 LLM 모델 표시 이름 */
    var localModelName: String
        get() = prefs.getString(KEY_LOCAL_MODEL_NAME, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_LOCAL_MODEL_NAME, value.trim()).apply()
        }

    /** 온디바이스 추론 백엔드: "CPU" 또는 "GPU" */
    var localModelBackend: String
        get() {
            val stored = prefs.getString(KEY_LOCAL_BACKEND, "CPU") ?: "CPU"
            return if (stored == "GPU") "GPU" else "CPU"
        }
        set(value) {
            prefs.edit().putString(KEY_LOCAL_BACKEND, if (value == "GPU") "GPU" else "CPU").apply()
        }

    // ---------------------------------------------------------------- v1.1.3 웨이크 워드

    /** 호출 이름이 인식되면 에이전트를 바로 시작할지 (웨이크 워드 대기 켜기/끄기) */
    var wakeWordEnabled: Boolean
        get() = prefs.getBoolean(KEY_WAKE_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_WAKE_ENABLED, value).apply()
        }

    /** 호출 이름 목록 원문 (쉼표로 구분, 기본값 "스카이") */
    var wakeWordNames: String
        get() {
            val stored = prefs.getString(KEY_WAKE_NAMES, DEFAULT_WAKE_NAMES) ?: DEFAULT_WAKE_NAMES
            return stored.trim().ifBlank { DEFAULT_WAKE_NAMES }
        }
        set(value) {
            prefs.edit().putString(KEY_WAKE_NAMES, value.trim().ifBlank { DEFAULT_WAKE_NAMES }).apply()
        }

    // ---------------------------------------------------------------- v1.1.4 영구 메모리

    /** 에이전트 영구 메모리(최근 시킨 일·장기 기억) 켜기/끄기. 기본값 true. */
    var memoryEnabled: Boolean
        get() = prefs.getBoolean(KEY_MEMORY_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_MEMORY_ENABLED, value).apply()
        }

    // ---------------------------------------------------------------- v1.1.5 느린 인터넷 절약 모드

    /**
     * 느린 인터넷 절약 모드. true 면 Gemini Live 화면 스트리밍을 항상 저대역폭
     * (540px · JPEG 품질 45 · 2.2초 간격)으로 보내고, false(기본)면 회선 상태를 감지해 자동으로 전환·복귀한다.
     */
    var slowInternetMode: Boolean
        get() = prefs.getBoolean(KEY_SLOW_INTERNET, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SLOW_INTERNET, value).apply()
        }

    companion object {
        const val DEFAULT_MODEL = "gemini-live-1"

        const val RUN_MODE_GEMINI = "gemini"
        const val RUN_MODE_LOCAL_LLM = "local_llm"
        val RUN_MODES = setOf(RUN_MODE_GEMINI, RUN_MODE_LOCAL_LLM)

        /** v1.1.3: 기본 호출 이름 */
        const val DEFAULT_WAKE_NAMES = "스카이"

        /** "스카이, 구름아" 처럼 쉼표·줄바꿈으로 구분된 호출 이름을 목록으로 바꾼다. */
        fun parseWakeNames(raw: String): List<String> =
            raw.split(',', '，', ';', '\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()

        private const val KEY_API = "gemini_api_key"
        private const val KEY_MODEL = "gemini_model_id"
        private const val KEY_RUN_MODE = "run_mode"
        private const val KEY_LOCAL_MODEL_PATH = "local_model_path"
        private const val KEY_LOCAL_MODEL_NAME = "local_model_name"
        private const val KEY_LOCAL_BACKEND = "local_model_backend"
        private const val KEY_WAKE_ENABLED = "wake_word_enabled"
        private const val KEY_WAKE_NAMES = "wake_word_names"
        private const val KEY_MEMORY_ENABLED = "memory_enabled"
        private const val KEY_SLOW_INTERNET = "slow_internet_mode"
    }
}
