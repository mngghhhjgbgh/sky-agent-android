package com.skyagent.app.live

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.2.6: 에코 자기 발화 전사 필터 단위 테스트. */
class SelfHeardFilterTest {

    @Test
    fun inputMatchingRecentModelSpeechIsDropped() {
        val f = SelfHeardFilter()
        f.recordModelText("유튜브를 열고 검색해 드릴게요.", 1_000)
        assertTrue(f.isSelfHeard("유튜브를 열고", 1_500))
        assertTrue(f.isSelfHeard("검색해 드릴게요", 2_000))
    }

    @Test
    fun inputAfterWindowExpiresIsNotDropped() {
        val f = SelfHeardFilter()
        f.recordModelText("유튜브를 열고 검색해 드릴게요.", 1_000)
        assertFalse(f.isSelfHeard("유튜브를 열고", 1_000 + SelfHeardFilter.DEFAULT_WINDOW_MS + 1))
    }

    @Test
    fun shortControlAnswersAlwaysPass() {
        val f = SelfHeardFilter()
        f.recordModelText("그만 멈춰 스탑 정지", 1_000)
        assertFalse(f.isSelfHeard("그만", 1_200))
        assertFalse(f.isSelfHeard("멈춰", 1_300))
        assertFalse(f.isSelfHeard("스탑", 1_400))
        assertFalse(f.isSelfHeard("stop", 1_500))
    }

    @Test
    fun unrelatedUserSpeechPassesEvenDuringModelSpeech() {
        val f = SelfHeardFilter()
        f.recordModelText("카카오톡에서 검색 결과를 보여 줄게요.", 1_000)
        assertFalse(f.isSelfHeard("설정 앱 열어줘", 1_200))
    }

    @Test
    fun similarAsrVariantIsDroppedByBigramOverlap() {
        val f = SelfHeardFilter()
        f.recordModelText("네이버 지도에서 주변 카페를 찾아볼게요", 1_000)
        // 자모·받침이 약간 다르게 전사된 변형
        assertTrue(f.isSelfHeard("네이버 지도에서 주변 카페를 차자", 1_300))
    }

    @Test
    fun veryShortFragmentIsNotMatched() {
        val f = SelfHeardFilter()
        f.recordModelText("유튜브", 1_000)
        assertFalse(f.isSelfHeard("유튜브", 1_100))
    }

    @Test
    fun recordModelAudioWithoutTextDoesNotDropInput() {
        val f = SelfHeardFilter()
        f.recordModelAudio(1_000)
        assertFalse(f.isSelfHeard("유튜브 열어줘", 1_200))
    }

    @Test
    fun resetClearsHistory() {
        val f = SelfHeardFilter()
        f.recordModelText("검색해 드릴게요", 1_000)
        f.reset()
        assertFalse(f.isSelfHeard("검색해 드릴게요", 1_100))
    }
}
