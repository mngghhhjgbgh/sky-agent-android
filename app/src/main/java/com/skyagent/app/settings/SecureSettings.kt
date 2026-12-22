package com.skyagent.app.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.skyagent.app.i18n.AppLanguage

/**
 * Gemini API 키와 모델 ID, 그리고 영구 메모리·표시 언어 설정을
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

    // ---------------------------------------------------------------- v1.1.11 표시 언어

    /** 앱 표시 언어 설정 (SYSTEM / KO / EN). 기본값 SYSTEM. */
    var appLanguage: AppLanguage
        get() = AppLanguage.fromKey(prefs.getString(KEY_APP_LANGUAGE, AppLanguage.SYSTEM.key))
        set(value) {
            prefs.edit().putString(KEY_APP_LANGUAGE, value.key).apply()
        }

    // ---------------------------------------------------------------- v1.1.4 영구 메모리

    /** 에이전트 영구 메모리(최근 시킨 일·장기 기억) 켜기/끄기. 기본값 true. */
    var memoryEnabled: Boolean
        get() = prefs.getBoolean(KEY_MEMORY_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_MEMORY_ENABLED, value).apply()
        }

    companion object {
        /** v1.2.8 (code 46): 기본 모델 = gemini-4-live (GA). */
        const val DEFAULT_MODEL = "gemini-4-live"

        private const val KEY_API = "gemini_api_key"
        private const val KEY_MODEL = "gemini_model_id"
        private const val KEY_MEMORY_ENABLED = "memory_enabled"
        private const val KEY_APP_LANGUAGE = "app_language"
    }
}
