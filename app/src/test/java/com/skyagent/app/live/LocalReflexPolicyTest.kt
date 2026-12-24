package com.skyagent.app.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** v1.2.8-test (code 59) #14: 온디바이스 로컬 고속 라우터 매칭 테스트(보수적 완전 일치). */
class LocalReflexPolicyTest {

    @Test
    fun clearSingleNavCommandsMatch() {
        assertEquals(LocalReflexPolicy.Action.BACK, LocalReflexPolicy.match("뒤로 가")?.action)
        assertEquals(LocalReflexPolicy.Action.BACK, LocalReflexPolicy.match("뒤로")?.action)
        assertEquals(LocalReflexPolicy.Action.BACK, LocalReflexPolicy.match("이전 화면으로 가")?.action)
        assertEquals(LocalReflexPolicy.Action.HOME, LocalReflexPolicy.match("홈으로")?.action)
        assertEquals(LocalReflexPolicy.Action.HOME, LocalReflexPolicy.match("홈으로 가")?.action)
        assertEquals(LocalReflexPolicy.Action.HOME, LocalReflexPolicy.match("바탕화면으로")?.action)
        assertEquals(LocalReflexPolicy.Action.SCROLL_UP, LocalReflexPolicy.match("위로 올려")?.action)
        assertEquals(LocalReflexPolicy.Action.SCROLL_DOWN, LocalReflexPolicy.match("아래로 내려")?.action)
        assertEquals(LocalReflexPolicy.Action.SCROLL_DOWN, LocalReflexPolicy.match("스크롤 내려줘")?.action)
    }

    @Test
    fun openAppShortCommandsMatch() {
        val yt = LocalReflexPolicy.match("유튜브 열어줘")
        assertEquals(LocalReflexPolicy.Action.OPEN_APP, yt?.action)
        assertEquals("유튜브", yt?.appQuery)
        val kakao = LocalReflexPolicy.match("카톡 켜줘")
        assertEquals(LocalReflexPolicy.Action.OPEN_APP, kakao?.action)
        assertEquals("카톡", kakao?.appQuery)
    }

    @Test
    fun longerSentencesAndQuestionsNeverMatch() {
        assertNull(LocalReflexPolicy.match("뒤로 가지마"))
        assertNull(LocalReflexPolicy.match("홈 화면에 뭐가 있어?"))
        assertNull(LocalReflexPolicy.match("인스타에서 디엠 눌러"))
        assertNull(LocalReflexPolicy.match("유튜브 열어서 강아지 영상 찾아줘"))
        assertNull(LocalReflexPolicy.match(""))
        assertNull(LocalReflexPolicy.match("열어줘"))
        assertNull(LocalReflexPolicy.match("아 그냥"))
    }
}
