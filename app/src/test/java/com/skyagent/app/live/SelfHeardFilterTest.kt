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

    @Test
    fun userCommandWithSameWordsAsModelSpeechIsNotDropped() {
        // AI 가 방금 "인스타그램에 디엠 보내는 방법" 을 말했어도 사용자가 "…보내줘" 라고 명령하면 사용자 말이다.
        val f = SelfHeardFilter()
        f.recordModelAudio(1_000)
        f.recordModelText("인스타그램에 디엠 보내는 방법을 알려줄게요", 1_000)
        assertFalse(f.isSelfHeard("인스타그램에 디엠 보내줘", 1_200))
        assertFalse(f.isSelfHeard("다음", 1_200))
        assertFalse(f.isSelfHeard("눌러줘", 1_200))
        assertFalse(f.isSelfHeard("검색해줘", 1_200))
    }

    @Test
    fun audioTailIsStrictButLaterOnlyLongEchoIsDropped() {
        val f = SelfHeardFilter()
        f.recordModelAudio(1_000)
        f.recordModelText("유튜브를 열고 검색해 드릴게요", 1_000)
        // 오디오가 막 끝난 직후(AUDIO_TAIL_MS 안)에는 짧은 조각도 엄격하게 버린다.
        assertTrue(f.isSelfHeard("유튜브를 열고", 1_500))
        // 오디오가 끝나고 AUDIO_TAIL_MS 가 지난 뒤에는 긴 문장이 통째로 그대로 겹칠 때만 버린다.
        val later = 1_000 + SelfHeardFilter.AUDIO_TAIL_MS + 1
        assertFalse(f.isSelfHeard("유튜브를 열고", later))
        assertTrue(f.isSelfHeard("유튜브를 열고 검색해 드릴게요", later))
    }
}
