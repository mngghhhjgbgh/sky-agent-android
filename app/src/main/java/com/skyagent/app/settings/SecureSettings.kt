package com.skyagent.app.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.skyagent.app.i18n.AppLanguage
import com.skyagent.app.i18n.L

/**
 * Gemini API 키와 모델 ID, 그리고 웨이크 워드·영구 메모리 설정을
 * EncryptedSharedPreferences(AES-256)에 저장한다.
 * v1.1.7: 온디바이스 로컬 모델 기능이 임시 삭제되면서 실행 모드·로컬 모델 설정은 제거했다.
 *         (항상 Gemini Live API 모드로 동작한다)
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

    // ---------------------------------------------------------------- v1.1.3 웨이크 워드

    /** 호출 이름이 인식되면 에이전트를 바로 시작할지 (웨이크 워드 대기 켜기/끄기) */
    var wakeWordEnabled: Boolean
        get() = prefs.getBoolean(KEY_WAKE_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_WAKE_ENABLED, value).apply()
        }

    /** 호출 이름 목록 원문 (쉼표로 구분, 기본값: 한국어 UI "스카이" / English UI "Sky") */
    var wakeWordNames: String
        get() {
            val fallback = defaultWakeNames()
            val stored = prefs.getString(KEY_WAKE_NAMES, fallback) ?: fallback
            return stored.trim().ifBlank { fallback }
        }
        set(value) {
            prefs.edit().putString(KEY_WAKE_NAMES, value.trim().ifBlank { defaultWakeNames() }).apply()
        }

    // ---------------------------------------------------------------- v1.1.11 표시 언어

    /** 앱 표시 언어 설정 (SYSTEM / KO / EN). 기본값 SYSTEM. */
    var appLanguage: AppLanguage
        get() = AppLanguage.fromKey(prefs.getString(KEY_APP_LANGUAGE, AppLanguage.SYSTEM.key))
        set(value) {
            prefs.edit().putString(KEY_APP_LANGUAGE, value.key).apply()
        }

    /** 언어 설정에 맞는 기본 호출 이름. 사용자가 직접 저장한 이름이 없을 때만 쓰인다. */
    fun defaultWakeNames(): String = if (L.isKo) DEFAULT_WAKE_NAMES else "Sky"

    // ---------------------------------------------------------------- v1.1.4 영구 메모리

    /** 에이전트 영구 메모리(최근 시킨 일·장기 기억) 켜기/끄기. 기본값 true. */
    var memoryEnabled: Boolean
        get() = prefs.getBoolean(KEY_MEMORY_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_MEMORY_ENABLED, value).apply()
        }

    // ---------------------------------------------------------------- v1.2.0 안전 가드레일

    /** 안전 가드레일 전체 토글 (확인 카드 + 비밀번호 입력창 보호 + 민감 앱 보호). 기본값 true. */
    var guardrailsEnabled: Boolean
        get() = prefs.getBoolean(KEY_GUARDRAILS_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_GUARDRAILS_ENABLED, value).apply()
        }

    /** 민감 앱(금융·인증·결제) 보호 토글. 기본값 true. */
    var sensitiveAppGuardEnabled: Boolean
        get() = prefs.getBoolean(KEY_SENSITIVE_GUARD, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SENSITIVE_GUARD, value).apply()
        }

    /** 기본 보호 목록 중 사용자가 해제한 패키지 (쉼표 구분). */
    var sensitiveAppsDisabled: String
        get() = prefs.getString(KEY_SENSITIVE_DISABLED, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_SENSITIVE_DISABLED, value.trim()).apply()
        }

    /** 기본 보호 목록에 추가로 보호할 패키지 (쉼표 구분). */
    var sensitiveAppsExtra: String
        get() = prefs.getString(KEY_SENSITIVE_EXTRA, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_SENSITIVE_EXTRA, value.trim()).apply()
        }

    companion object {
        const val DEFAULT_MODEL = "gemini-live-1"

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
        private const val KEY_WAKE_ENABLED = "wake_word_enabled"
        private const val KEY_WAKE_NAMES = "wake_word_names"
        private const val KEY_MEMORY_ENABLED = "memory_enabled"
        private const val KEY_APP_LANGUAGE = "app_language"
        private const val KEY_GUARDRAILS_ENABLED = "guardrails_enabled"
        private const val KEY_SENSITIVE_GUARD = "sensitive_app_guard_enabled"
        private const val KEY_SENSITIVE_DISABLED = "sensitive_apps_disabled"
        private const val KEY_SENSITIVE_EXTRA = "sensitive_apps_extra"
    }
}
