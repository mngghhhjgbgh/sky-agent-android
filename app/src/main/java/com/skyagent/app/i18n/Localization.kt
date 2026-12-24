package com.skyagent.app.i18n

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.skyagent.app.settings.SecureSettings
import java.util.Locale

/**
 * v1.1.11: 앱 표시 언어 설정.
 *  - SYSTEM: 기기 로케일이 한국어(ko)면 한국어, 그 외에는 모두 English 로 자동 적용한다.
 *  - KO / EN: 사용자가 직접 선택한 언어.
 */
enum class AppLanguage(val key: String) {
    SYSTEM("system"),
    KO("ko"),
    EN("en");

    companion object {
        fun fromKey(key: String?): AppLanguage =
            entries.firstOrNull { it.key == key?.trim()?.lowercase() } ?: SYSTEM
    }
}

/** 실제 적용되는 표시 언어 (SYSTEM 은 기기 로케일로 해석된 결과) */
enum class Lang { KO, EN }

/**
 * v1.1.11: Compose UI · 오버레이 · 포그라운드 서비스 · 알림이 함께 쓰는 공용 로컬라이제이션 헬퍼.
 *
 *  - [setting] 은 Compose 상태(mutableStateOf)라서 설정에서 언어를 바꾸면 화면이 즉시 재구성된다.
 *  - [t](한국어, English) 로 문구를 고른다. 한국어 UI 기본값은 기존 문구 그대로다.
 */
object L {

    /** 저장된 언어 설정. Compose 가 읽으면 변경 시 자동 재구성된다. */
    var setting: AppLanguage by mutableStateOf(AppLanguage.SYSTEM)
        private set

    /** 실제 표시 언어. SYSTEM 이면 기기 로케일의 언어가 ko 인지에 따라 결정한다. */
    val lang: Lang
        get() = when (setting) {
            AppLanguage.KO -> Lang.KO
            AppLanguage.EN -> Lang.EN
            AppLanguage.SYSTEM ->
                if (Locale.getDefault().language.equals("ko", ignoreCase = true)) Lang.KO else Lang.EN
        }

    val isKo: Boolean get() = lang == Lang.KO

    val isEnglish: Boolean get() = !isKo

    /** 현재 언어에 맞는 문구를 돌려준다. */
    fun t(ko: String, en: String): String = if (isKo) ko else en

    /** 앱 시작 시 저장된 언어 설정을 불러온다. */
    fun init(context: Context) {
        try {
            setting = SecureSettings(context.applicationContext).appLanguage
        } catch (_: Throwable) {
            setting = AppLanguage.SYSTEM
        }
    }

    /** 언어 설정을 바꾸고 저장한다. 화면은 즉시 새 언어로 재구성된다. */
    fun apply(context: Context, language: AppLanguage) {
        setting = language
        try {
            SecureSettings(context.applicationContext).appLanguage = language
        } catch (_: Throwable) {
        }
    }

    /** 설정 화면의 언어 선택지 라벨. */
    fun languageLabel(language: AppLanguage): String = when (language) {
        AppLanguage.SYSTEM -> t("시스템 기본", "System default")
        AppLanguage.KO -> "한국어"
        AppLanguage.EN -> "English"
    }

    /**
     * 상태 문자열이 '말하는 중 / 실행 중'에 해당하는지 (엣지 글로우 활성 강도 판별).
     * v1.2.8-test (code 61): 내부 도구 이름 대신 사람 말 진행 문구(누르는 중·입력하는 중 등)를 쓰므로
     * 활동 문구도 활성으로 인식한다.
     */
    fun isActiveStatus(text: String): Boolean {
        if (text.contains("말하는") || text.startsWith("실행 중") ||
            text.contains("Speaking", ignoreCase = true) || text.startsWith("Running", ignoreCase = true)
        ) return true
        return ACTIVITY_ACTIVE_KO.any { text.contains(it) } || ACTIVITY_ACTIVE_EN.any { text.contains(it) }
    }

    private val ACTIVITY_ACTIVE_KO = listOf(
        "누르는 중", "입력하는 중", "화면 넘기는 중", "앱 여는 중", "화면 읽는 중", "기다리는 중",
        "그리는 중", "표시하는 중", "작업 실행 중", "화면 이동 중", "기억 정리 중", "작업 중",
        "잠시 생각 중", "응답 기다리는 중"
    )

    private val ACTIVITY_ACTIVE_EN = listOf(
        "Tapping", "Typing", "Scrolling", "Opening app", "Reading screen", "Waiting", "Drawing",
        "Highlighting", "Running task", "Navigating", "Updating memory", "Working",
        "Still thinking", "Waiting for reply"
    )

    /** 상태 문자열이 오류/실패에 해당하는지 (상태 점 색상 판별). */
    fun isErrorStatus(text: String): Boolean {
        val s = text.lowercase()
        return text.contains("실패") || text.contains("오류") ||
            s.contains("error") || s.contains("fail") || s.contains("stopped")
    }

    // ---------------------------------------------------------------- v1.2.0 세션 재개 문구

    fun sessionResumedNotice(): String = t("세션을 이어서 연결했어요", "Session resumed seamlessly")

    fun sessionFreshNotice(): String =
        t("새 세션으로 연결했어요. 대화와 기억을 이어갑니다", "Started a new session — your conversation and memory carry over")

    /** 상태 문자열이 경고(연결 중·준비 중·전환·음소거)에 해당하는지 (알림 점 색상 판별). */
    fun isWarnStatus(text: String): Boolean {
        val s = text.lowercase()
        return text.contains("연결 중") || text.contains("준비 중") || text.contains("전환") ||
            text.contains("음소거") || text.contains("대기") ||
            s.contains("connecting") || s.contains("preparing") || s.contains("switch") ||
            s.contains("muted") || s.contains("waiting")
    }
}
