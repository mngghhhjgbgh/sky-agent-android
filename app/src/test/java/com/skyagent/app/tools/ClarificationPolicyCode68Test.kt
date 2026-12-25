package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 68): 행동 우선 vs 못 알아들었을 때 1회 확인의 균형 테스트.
 *  - 깨진 STT("사랑래라보내줘" → "사랑해")·내용 없는 "보내줘" → 딱 한 번 확인 질문.
 *  - 명확한 발화·문맥 지시어("아까 그거")·이미 확인된 경우 → 바로 실행.
 */
class ClarificationPolicyCode68Test {

    @Test
    fun garbledSttNearMatchAsksOnceForSend() {
        val d = ClarificationPolicy.evaluateSendText("사랑래라보내줘", "사랑해")
        assertTrue(d.needsConfirm)
        assertEquals(ClarificationPolicy.REASON_GARBLED_STT, d.reason)
        assertTrue(d.questionKo.contains("사랑해"))
        assertTrue(d.questionKo.contains("보내면 될까요?"))
        // 힌트는 "아직 입력/전송하지 않았고" 한 번만 묻도록 말한다
        val hint = ClarificationPolicy.clarifyNextStepHint(d)
        assertTrue(hint.contains("ONE short yes/no question"))
        assertTrue(hint.contains("Nothing was typed or sent yet"))
    }

    @Test
    fun clearlyDictatedTextIsSentWithoutAsking() {
        assertFalse(ClarificationPolicy.evaluateSendText("사랑해라고 보내줘", "사랑해").needsConfirm)
        assertFalse(ClarificationPolicy.evaluateSendText("엄마한테 사랑해 보내줘", "사랑해!").needsConfirm)
        assertFalse(ClarificationPolicy.evaluateSendText("디엠으로 잘 자라고 보내줘", "잘 자").needsConfirm)
        assertFalse(ClarificationPolicy.evaluateSendText("", "사랑해").needsConfirm)
        assertFalse(ClarificationPolicy.evaluateSendText("사랑래라보내줘", "").needsConfirm)
    }

    @Test
    fun alreadyConfirmedCallPassesThrough() {
        assertFalse(ClarificationPolicy.evaluateSendText("사랑래라보내줘", "사랑해", alreadyConfirmed = true).needsConfirm)
    }

    @Test
    fun contextReferenceAllowsUsingContextText() {
        for (u in listOf("아까 그거 보내줘", "방금 그 문자 보내줘", "위에 거 보내줘", "그대로 보내줘", "전에 말한 거 답장해줘")) {
            assertTrue("[$u] context reference", ClarificationPolicy.isContextReference(u))
            assertFalse("[$u] no confirm", ClarificationPolicy.evaluateSendText(u, "사랑해").needsConfirm)
        }
    }

    @Test
    fun contentlessSendCommandAsksOnce() {
        val d = ClarificationPolicy.evaluateSendText("인스타로 디엠 보내줘", "사랑해")
        assertTrue(d.needsConfirm)
        assertEquals(ClarificationPolicy.REASON_CONTENT_MISSING, d.reason)
        assertTrue(d.questionKo.contains("라고 보낼까요?"))
        assertTrue(ClarificationPolicy.evaluateSendText("문자 보내줘", "안녕").needsConfirm)
    }

    @Test
    fun paraphraseWithRealContentIsAllowed() {
        // 발화에 내용이 있고 깨진 STT 근접 일치가 아니면 모델이 다듬은 문구를 그대로 허용한다(과잉 질문 금지).
        assertFalse(ClarificationPolicy.evaluateSendText("엄마한테 생일 축하한다고 문자 보내줘", "생일 축하해요").needsConfirm)
        assertFalse(ClarificationPolicy.evaluateSendText("엄마한테 늦게 간다고 전해줘", "오늘 늦게 들어가요").needsConfirm)
    }

    @Test
    fun indirectSpeechConjugationsAreNotTreatedAsGarbled() {
        // R2-04: 정상적인 간접화법 어미 변화는 1회 확인을 걸지 않는다.
        assertFalse(ClarificationPolicy.evaluateSendText("미안하다고 보내줘", "미안해").needsConfirm)
        assertFalse(ClarificationPolicy.evaluateSendText("밥 먹었냐고 보내줘", "밥 먹었어").needsConfirm)
        assertFalse(ClarificationPolicy.evaluateSendText("집에 간다고 보내줘", "집에 가").needsConfirm)
        // 음운 오인식은 여전히 확인 대상(어미 활용 쌍이 아니다)
        assertTrue(ClarificationPolicy.evaluateSendText("사랑래라보내줘", "사랑해").needsConfirm)
    }

    @Test
    fun unrepairedGarbledQuoteTailAsksOnce() {
        // R2-04: 모델이 STT 를 복원하지 않고 깨진 구간을 그대로 보내려는 경우도 1회 확인
        val bareRa = ClarificationPolicy.evaluateSendText("사랑래라보내줘", "사랑래라")
        assertTrue(bareRa.needsConfirm)
        assertEquals(ClarificationPolicy.REASON_GARBLED_STT, bareRa.reason)
        val abbrev = ClarificationPolicy.evaluateSendText("사랑래라보내줘", "사랑래")
        assertTrue(abbrev.needsConfirm)
        // 정상 인용(~라고 보내줘)이나 정상 명사 + 보내줘는 통과
        assertFalse(ClarificationPolicy.evaluateSendText("사랑해라고 보내줘", "사랑해").needsConfirm)
        assertFalse(ClarificationPolicy.evaluateSendText("사랑해라고 보내줘", "사랑해라고").needsConfirm)
        assertFalse(ClarificationPolicy.evaluateSendText("콜라 보내줘", "콜라").needsConfirm)
        assertFalse(ClarificationPolicy.evaluateSendText("카메라 보내줘", "카메라").needsConfirm)
    }

    @Test
    fun editDistanceHelpers() {
        assertTrue(ClarificationPolicy.editDistanceAtMost("사랑해", "사랑래", 1))
        assertFalse(ClarificationPolicy.editDistanceAtMost("사랑해", "안녕하", 1))
        assertTrue(ClarificationPolicy.nearMatchInUtterance("사랑해", "사랑래라보내줘"))
        assertFalse(ClarificationPolicy.nearMatchInUtterance("생일축하해요", "엄마한테안부전해줘"))
    }

    @Test
    fun confirmReplyDetectionReusesPendingConfirmationVocabulary() {
        assertTrue(ClarificationPolicy.isConfirmReply("응"))
        assertTrue(ClarificationPolicy.isConfirmReply("어 맞아"))
        assertTrue(ClarificationPolicy.isDenyReply("아니"))
        assertFalse(ClarificationPolicy.isConfirmReply("그만"))
        assertTrue(ClarificationPolicy.sameText("사랑해!", " 사랑해 "))
        assertFalse(ClarificationPolicy.sameText("사랑해", "싫어"))
        assertFalse(ClarificationPolicy.sameText("", ""))
    }
}
