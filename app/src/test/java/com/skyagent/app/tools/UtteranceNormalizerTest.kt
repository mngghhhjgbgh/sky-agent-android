package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 64): UtteranceNormalizer — 음성 오인식 보정(정책 입력 전용) 테스트.
 */
class UtteranceNormalizerTest {

    @Test
    fun misheardCommandEndingsAreFixed() {
        assertEquals("디엠 열어줘", UtteranceNormalizer.normalize("다엠 열어조"))
        assertEquals("디엠 열어줘", UtteranceNormalizer.normalize("디앰 열어죠"))
        assertEquals("카톡 눌러줘", UtteranceNormalizer.normalize("까톡 눌러조"))
        assertEquals("유튜브 틀어줘", UtteranceNormalizer.normalize("유투브 틀어조"))
        assertEquals("인스타그램 열어줘", UtteranceNormalizer.normalize("인스타그람 열어줘"))
        assertEquals("스크롤 해줘", UtteranceNormalizer.normalize("스클로 해죠"))
        assertEquals("와이파이 켜줘", UtteranceNormalizer.normalize("와이파리 켜조"))
        assertEquals("블루투스 켜줘", UtteranceNormalizer.normalize("블루투수 켜줘"))
    }

    @Test
    fun punctuationAndQuestionMarkArePreserved() {
        assertEquals("카톡 열어줘?", UtteranceNormalizer.normalize("  카톡   열어줘?  "))
        assertTrue(UtteranceNormalizer.normalize("결제 버튼 있어?").endsWith("?"))
    }

    @Test
    fun ordinaryWordsAreNotOverCorrected() {
        assertEquals("유튜버 구독", UtteranceNormalizer.normalize("유튜버 구독"))
        assertEquals("", UtteranceNormalizer.normalize("   "))
        assertEquals("인스타 열어", UtteranceNormalizer.normalize("인스타 열어"))
    }

    @Test
    fun guardUsesNormalizedInputForCueMatching() {
        // "다엠해줘" → "디엠해줘" → SEND 허용이 잡혀야 한다(정규화 전에는 "디엠해"가 아니었다).
        val p = ActionScopeGuard.analyze("다엠해줘")
        assertTrue("normalized utterance opens SEND", p.allowedSideEffects.contains(ActionScopeGuard.SideEffect.SEND))
    }
}
