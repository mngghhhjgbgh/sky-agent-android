package com.skyagent.app.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Gemini API 키와 모델 ID, 그리고 v1.1.0 실행 모드(로컬 LLM / 로컬 서버) 설정을
 * EncryptedSharedPreferences(AES-256)에 저장한다.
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

    /** "gemini" (Gemini Live API) · "local_llm" (온디바이스 LLM) · "local_server" (Ollama / LM Studio) */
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

    /** 로컬 서버 (Ollama / LM Studio 등 OpenAI 호환) 주소. 예: http://192.168.0.10:11434/v1 */
    var localServerUrl: String
        get() = prefs.getString(KEY_SERVER_URL, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_SERVER_URL, value.trim()).apply()
        }

    /** 로컬 서버 모델 이름. 예: llama3.2-vision, qwen2.5vl, gemma3 */
    var localServerModel: String
        get() = prefs.getString(KEY_SERVER_MODEL, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_SERVER_MODEL, value.trim()).apply()
        }

    /** 로컬 서버 API 키 (선택 — LM Studio 토큰 등) */
    var localServerApiKey: String
        get() = prefs.getString(KEY_SERVER_API_KEY, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_SERVER_API_KEY, value.trim()).apply()
        }

    /** 로컬 서버가 비전 모델일 때 화면 캡처 이미지도 함께 전송할지 여부 */
    var localServerVision: Boolean
        get() = prefs.getBoolean(KEY_SERVER_VISION, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SERVER_VISION, value).apply()
        }

    companion object {
        const val DEFAULT_MODEL = "gemini-live-1"

        const val RUN_MODE_GEMINI = "gemini"
        const val RUN_MODE_LOCAL_LLM = "local_llm"
        const val RUN_MODE_LOCAL_SERVER = "local_server"
        val RUN_MODES = setOf(RUN_MODE_GEMINI, RUN_MODE_LOCAL_LLM, RUN_MODE_LOCAL_SERVER)

        private const val KEY_API = "gemini_api_key"
        private const val KEY_MODEL = "gemini_model_id"
        private const val KEY_RUN_MODE = "run_mode"
        private const val KEY_LOCAL_MODEL_PATH = "local_model_path"
        private const val KEY_LOCAL_MODEL_NAME = "local_model_name"
        private const val KEY_LOCAL_BACKEND = "local_model_backend"
        private const val KEY_SERVER_URL = "local_server_url"
        private const val KEY_SERVER_MODEL = "local_server_model"
        private const val KEY_SERVER_API_KEY = "local_server_api_key"
        private const val KEY_SERVER_VISION = "local_server_vision"
    }
}
