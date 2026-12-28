package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 65): ActionScopeGuard — 채팅 단일 앱 이름("인스타") 허용 + 한영 별칭 양방향 매칭 테스트.
 *
 * 실기기 제보: 마이크 음소거 + 채팅 "인스타" → open_app 이 실행되지 않고 필러 루프.
 *  - code 64 에서 "인스타" 같은 단일 앱 이름은 BROAD_EXECUTION(allowsOpenApp=true)이라 차단되지 않는다(회귀 없음 확인).
 *  - 다만 TAP_TARGET 발화("인스타 디엠 눌러" — '에서' 없음)에서 모델이 open_app(app_name="Instagram") 로 부르면
 *    한글 발화 ↔ 영문 인자 매칭 실패로 차단되던 구멍을 별칭 묶음으로 막는다.
 */
class ActionScopeGuardCode65Test {

    @Test
    fun singleAppNounChatCommandAllowsOpenApp() {
        val p = ActionScopeGuard.analyze("인스타")
        assertFalse("chat '인스타' must not be observe-only", p.observeOnly)
        assertTrue("chat '인스타' allows open_app", p.allowsOpenApp)
        assertEquals(ActionScopeGuard.Intent.EXECUTE, p.intent)
        val args = ActionScopeGuard.ToolIntentArgs(appName = "인스타그램", packageName = "com.instagram.android")
        assertNull(ActionScopeGuard.violationForTool(p, "open_app", args))
    }

    @Test
    fun englishOpenAppArgsMatchKoreanUtteranceViaAliasGroup() {
        val profile = ActionScopeGuard.analyze("인스타 디엠 눌러")
        assertEquals(ActionScopeGuard.Intent.EXECUTE, profile.intent)
        assertTrue("code 67 EXECUTE allows open_app", profile.allowsOpenApp)
        val englishArgs = ActionScopeGuard.ToolIntentArgs(appName = "Instagram", packageName = "com.instagram.android")
        assertTrue("'인스타' utterance must match Instagram arg", ActionScopeGuard.mentionsApp(profile.normalized, englishArgs))
        assertNull("open_app(Instagram) must not be blocked for '인스타 디엠 눌러'",
            ActionScopeGuard.violationForTool(profile, "open_app", englishArgs))
        // 영문 패키지 조각만 있어도 같은 앱으로 인식
        val pkgOnly = ActionScopeGuard.ToolIntentArgs(packageName = "com.instagram.android")
        assertTrue(ActionScopeGuard.mentionsApp(profile.normalized, pkgOnly))
    }

    @Test
    fun aliasMatchingIsBidirectionalAcrossLanguages() {
        // 한국어 인자 + 영문 발화
        assertTrue(
            ActionScopeGuard.mentionsApp(
                "open instagram please",
                ActionScopeGuard.ToolIntentArgs(appName = "인스타")
            )
        )
        // 줄임말 인자
        assertTrue(
            ActionScopeGuard.mentionsApp(
                "인스타그램 열어",
                ActionScopeGuard.ToolIntentArgs(appName = "insta")
            )
        )
        assertTrue(
            ActionScopeGuard.mentionsApp(
                "카톡 친구 눌러",
                ActionScopeGuard.ToolIntentArgs(appName = "KakaoTalk", packageName = "com.kakao.talk")
            )
        )
        assertTrue(
            ActionScopeGuard.mentionsApp(
                "유튭 열어",
                ActionScopeGuard.ToolIntentArgs(appName = "YouTube", packageName = "com.google.android.youtube")
            )
        )
    }

    @Test
    fun unrelatedAppIsNoLongerScopeBlockedInExecuteTurn() {
        // v1.2.10-test (code 76): 발화가 지목한 앱("인스타")이 아닌 다른 앱(유튜브)을 여는 open_app 은 범위 밖으로 차단한다.
        val profile = ActionScopeGuard.analyze("인스타 디엠 눌러")
        val youtube = ActionScopeGuard.ToolIntentArgs(appName = "YouTube", packageName = "com.google.android.youtube")
        assertFalse(ActionScopeGuard.mentionsApp(profile.normalized, youtube))
        val blocked = ActionScopeGuard.violationForTool(profile, "open_app", youtube)
        assertNotNull("open_app to another app than the named one is blocked", blocked)
        assertEquals(ActionScopeGuard.REASON_OTHER_APP, blocked!!.reasonCode)
        assertFalse(blocked.stopTurn)
        // 발화가 지목한 앱은 열 수 있다.
        assertNull(
            ActionScopeGuard.violationForTool(
                profile, "open_app",
                ActionScopeGuard.ToolIntentArgs(appName = "인스타그램", packageName = "com.instagram.android")
            )
        )
        // 발화가 앱을 지목하지 않으면("사진 찍어줘" → 카메라) 허용한다.
        assertNull(
            ActionScopeGuard.violationForTool(
                ActionScopeGuard.analyze("사진 찍어줘"), "open_app",
                ActionScopeGuard.ToolIntentArgs(appName = "카메라")
            )
        )
        // DRAW 턴에서는 여전히 open_app 이 막힌다.
        val draw = ActionScopeGuard.analyze("동그라미 그려줘")
        assertNotNull(ActionScopeGuard.violationForTool(draw, "open_app", youtube))
    }

    @Test
    fun chatSingleNounIsNotIncompleteUtterance() {
        val guard = IncompleteUtteranceGuard()
        guard.resetForNewTurn()
        assertFalse("'인스타' must not be held as incomplete", guard.shouldHold(1L, "인스타"))
    }

    @Test
    fun scopeBlockedResponseCarriesRetryAllowedFlag() {
        val blocked = ActionScopeGuard.violationForTool(
            ActionScopeGuard.analyze("동그라미 그려줘"),
            "open_app",
            ActionScopeGuard.ToolIntentArgs(appName = "YouTube", packageName = "com.google.android.youtube")
        )
        assertNotNull(blocked)
        assertFalse(blocked!!.stopTurn)
    }
}
