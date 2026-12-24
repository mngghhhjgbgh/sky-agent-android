package com.skyagent.app.settings

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.skyagent.app.i18n.AppLanguage

/**
 * Gemini API 키와 모델 ID, 그리고 영구 메모리·표시 언어 설정을
 * EncryptedSharedPreferences(AES-256)에 저장한다.
 * v1.1.7: 온디바이스 로컬 모델 기능이 임시 삭제되면서 실행 모드·로컬 모델 설정은 제거했다.
 *         (항상 Gemini Live API 모드로 동작한다)
 *
 * v1.2.8-test (code 59):
 *  - **평문 SharedPreferences 폴백 삭제**: 암호화 저장소를 열지 못하면 절대 평문 파일에 쓰지 않는다.
 *    먼저 손상된 암호화 prefs 를 지우고 한 번 복구를 시도하고, 그래도 실패하면 메모리 전용 저장소를 쓴다
 *    (앱은 죽지 않지만 설정은 이번 실행에만 유지 — UI 에 비저장 상태를 알릴 수 있게 isSecureStorage 노출).
 *  - 이전 버전이 평문 폴백(sky_agent_fallback_prefs)에 저장한 API 키가 있으면 암호화 저장소로 옮기고 평문 파일을 지운다.
 *  - EncryptedSharedPreferences 생성이 매 호출마다 반복되지 않도록 프로세스 내에서 공유한다(Keystore 경합 방지).
 */
class SecureSettings(context: Context) {

    private val appContext = context.applicationContext

    private val prefs: SharedPreferences = obtainPrefs(appContext)

    /** 암호화 저장소(디스크 영속)를 정상적으로 열었는지. false 면 이번 실행 메모리에만 보관된다. */
    val isSecureStorage: Boolean
        get() = prefs !== memoryFallback

    private fun getStringSafe(key: String, def: String): String = try {
        prefs.getString(key, def) ?: def
    } catch (t: Throwable) {
        Log.w(TAG, "secure read failed for $key", t)
        def
    }

    private fun putStringSafe(key: String, value: String) {
        try {
            prefs.edit().putString(key, value).apply()
        } catch (t: Throwable) {
            Log.w(TAG, "secure write failed for $key", t)
        }
    }

    var apiKey: String
        get() = getStringSafe(KEY_API, "")
        set(value) {
            putStringSafe(KEY_API, value.trim())
        }

    var modelId: String
        get() {
            val stored = getStringSafe(KEY_MODEL, DEFAULT_MODEL)
            return stored.trim().ifBlank { DEFAULT_MODEL }
        }
        set(value) {
            putStringSafe(KEY_MODEL, value.trim().ifBlank { DEFAULT_MODEL })
        }

    // ---------------------------------------------------------------- v1.1.11 표시 언어

    /** 앱 표시 언어 설정 (SYSTEM / KO / EN). 기본값 SYSTEM. */
    var appLanguage: AppLanguage
        get() = AppLanguage.fromKey(getStringSafe(KEY_APP_LANGUAGE, AppLanguage.SYSTEM.key))
        set(value) {
            putStringSafe(KEY_APP_LANGUAGE, value.key)
        }

    // ---------------------------------------------------------------- v1.1.4 영구 메모리

    /** 에이전트 영구 메모리(최근 시킨 일·장기 기억) 켜기/끄기. 기본값 true. */
    var memoryEnabled: Boolean
        get() = try {
            prefs.getBoolean(KEY_MEMORY_ENABLED, true)
        } catch (t: Throwable) {
            true
        }
        set(value) {
            try {
                prefs.edit().putBoolean(KEY_MEMORY_ENABLED, value).apply()
            } catch (t: Throwable) {
                Log.w(TAG, "secure write failed for memory_enabled", t)
            }
        }

    // ---------------------------------------------------------------- v1.2.8-test (code 61)

    /** 자막 표시 설정(기본 true). 꺼져 있으면 플로팅 자막만 숰긴다. */
    var captionsEnabled: Boolean
        get() = try {
            prefs.getBoolean(KEY_CAPTIONS_ENABLED, true)
        } catch (_: Throwable) {
            true
        }
        set(value) {
            try {
                prefs.edit().putBoolean(KEY_CAPTIONS_ENABLED, value).apply()
            } catch (_: Throwable) {
            }
        }

    /** v1.2.8-test (code 61): 첫 사용 웰컴 팁 카드를 이미 봤는지(기본 false). "알겠어요" 또는 세션 1회 종료 시 true. */
    var hasSeenOverlayGuide: Boolean
        get() = try {
            prefs.getBoolean(KEY_SEEN_OVERLAY_GUIDE, false)
        } catch (_: Throwable) {
            false
        }
        set(value) {
            try {
                prefs.edit().putBoolean(KEY_SEEN_OVERLAY_GUIDE, value).apply()
            } catch (_: Throwable) {
            }
        }

    companion object {
        private const val TAG = "SkySecureSettings"

        private const val KEY_CAPTIONS_ENABLED = "captions_enabled"
        private const val KEY_SEEN_OVERLAY_GUIDE = "seen_overlay_guide"

        /** v1.2.8 (code 46): 기본 모델 = gemini-4-live (GA). */
        const val DEFAULT_MODEL = "gemini-4-live"

        private const val KEY_API = "gemini_api_key"
        private const val KEY_MODEL = "gemini_model_id"
        private const val KEY_MEMORY_ENABLED = "memory_enabled"
        private const val KEY_APP_LANGUAGE = "app_language"

        private const val ENCRYPTED_PREFS_NAME = "sky_agent_secure_prefs"

        /** v1.2.8-test (code 59): 예전 버전이 조용히 쓰던 평문 폴백 파일 — 마이그레이션 후 삭제한다. */
        private const val LEGACY_PLAINTEXT_PREFS_NAME = "sky_agent_fallback_prefs"

        @Volatile
        private var cachedPrefs: SharedPreferences? = null

        /** 암호화 저장소를 열지 못했을 때만 쓰는 메모리 전용 저장소(디스크에 아무것도 쓰지 않는다). */
        private val memoryFallback: SharedPreferences by lazy { InMemorySharedPreferences() }

        private fun obtainPrefs(ctx: Context): SharedPreferences {
            cachedPrefs?.let { return it }
            synchronized(this) {
                cachedPrefs?.let { return it }
                var prefs = tryCreateEncrypted(ctx)
                if (prefs == null) {
                    // Android 12+ 기기 이전(D2D) 등으로 암호화 prefs 가 깨진 경우:
                    // 파일을 지우고 새 키셋으로 한 번 더 시도한다(data_extraction_rules 로 전송은 막아 두었다).
                    Log.w(TAG, "encrypted prefs unavailable — resetting corrupted store and retrying")
                    try {
                        ctx.deleteSharedPreferences(ENCRYPTED_PREFS_NAME)
                    } catch (_: Throwable) {
                    }
                    prefs = tryCreateEncrypted(ctx)
                }
                val opened = prefs
                val chosen: SharedPreferences = if (opened == null) {
                    // 평문으로 떨어지지 않는다 — 앱이 죽지 않게 메모리 저장소만 쓴다.
                    Log.e(TAG, "encrypted prefs unavailable — using memory-only settings (not persisted)")
                    memoryFallback
                } else {
                    migrateLegacyPlaintext(ctx, opened)
                    opened
                }
                cachedPrefs = chosen
                return chosen
            }
        }

        private fun tryCreateEncrypted(ctx: Context): SharedPreferences? = try {
            val masterKey = MasterKey.Builder(ctx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                ctx,
                ENCRYPTED_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (t: Throwable) {
            Log.w(TAG, "EncryptedSharedPreferences create failed", t)
            null
        }

        /**
         * 이전 버전이 평문 폴백 파일에 저장해 둔 값이 있으면 암호화 저장소로 옮기고 평문 파일을 즉시 지운다.
         * (평문 사본이 기기에 남지 않게 한다)
         */
        private fun migrateLegacyPlaintext(ctx: Context, encrypted: SharedPreferences) {
            try {
                val legacy = ctx.getSharedPreferences(LEGACY_PLAINTEXT_PREFS_NAME, Context.MODE_PRIVATE)
                if (!legacy.all.isEmpty()) {
                    val edit = encrypted.edit()
                    val legacyKey = legacy.getString(KEY_API, "") ?: ""
                    if (legacyKey.isNotBlank() && !encrypted.contains(KEY_API)) {
                        edit.putString(KEY_API, legacyKey.trim())
                    }
                    val legacyModel = legacy.getString(KEY_MODEL, "") ?: ""
                    if (legacyModel.isNotBlank() && !encrypted.contains(KEY_MODEL)) {
                        edit.putString(KEY_MODEL, legacyModel.trim())
                    }
                    edit.apply()
                }
                ctx.deleteSharedPreferences(LEGACY_PLAINTEXT_PREFS_NAME)
            } catch (t: Throwable) {
                Log.w(TAG, "legacy plaintext migration failed", t)
            }
        }
    }
}

/**
 * v1.2.8-test (code 59): 암호화 저장소를 열 수 없을 때만 쓰는 메모리 전용 SharedPreferences.
 * 디스크에 아무것도 쓰지 않으므로 API 키가 평문 파일로 남지 않는다.
 */
private class InMemorySharedPreferences : SharedPreferences {

    private val data = HashMap<String, Any?>()

    override fun getAll(): MutableMap<String, *> = HashMap(data)

    override fun getString(key: String, defValue: String?): String? = data[key] as? String ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
        (data[key] as? Set<String>)?.toMutableSet() ?: defValues

    override fun getInt(key: String, defValue: Int): Int = data[key] as? Int ?: defValue

    override fun getLong(key: String, defValue: Long): Long = data[key] as? Long ?: defValue

    override fun getFloat(key: String, defValue: Float): Float = data[key] as? Float ?: defValue

    override fun getBoolean(key: String, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue

    override fun contains(key: String): Boolean = data.containsKey(key)

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val pending = HashMap<String, Any?>()
        private val removals = HashSet<String>()
        private var clearAll = false

        override fun putString(key: String, value: String?): SharedPreferences.Editor {
            pending[key] = value
            return this
        }

        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor {
            pending[key] = values?.toSet()
            return this
        }

        override fun putInt(key: String, value: Int): SharedPreferences.Editor {
            pending[key] = value
            return this
        }

        override fun putLong(key: String, value: Long): SharedPreferences.Editor {
            pending[key] = value
            return this
        }

        override fun putFloat(key: String, value: Float): SharedPreferences.Editor {
            pending[key] = value
            return this
        }

        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
            pending[key] = value
            return this
        }

        override fun remove(key: String): SharedPreferences.Editor {
            removals.add(key)
            return this
        }

        override fun clear(): SharedPreferences.Editor {
            clearAll = true
            return this
        }

        override fun commit(): Boolean {
            apply()
            return true
        }

        override fun apply() {
            if (clearAll) data.clear()
            for (k in removals) data.remove(k)
            for ((k, v) in pending) {
                if (v == null) data.remove(k) else data[k] = v
            }
        }
    }

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
    }

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
    }
}
