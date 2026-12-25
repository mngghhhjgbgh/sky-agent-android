package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 70): ClarificationPolicy 활용 오탐 제거 테스트.
 *
 * code 68 의 `isRegularInflection` 은 마지막 글자 1개 쌍 목록만 봐서, 모델이 인용문을 자연스러운
 * 말투로 활용한 정상 경우("만나자고"→"만나요", "고마워라고"→"고마워요", "사랑해라고"→"사랑해요")를
 * STT 오인식으로 오판해 `clarify_required` + "…라고 보내면 될까요?" 질문을 강제했다.
 *  - 방향성·문맥 규칙(인용 표지 경계 + 존댓말 요 / 인용 종결어미→대화 종결어미, 길이 3+)으로 고친다.
 *  - 평면 어미 집합은 쓰지 않는다 — "사랑라"↔"사랑해", "바다"↔"바라" 같은 오인식은 계속 검출한다.
 */
class ClarificationPolicyCode70Test {

    @Test
    fun naturalConjugationsOfQuotedSpeechAreNotGarbled() {
        assertFalse(ClarificationPolicy.evaluateSendText("수연이한테 10시에 만나자고 보내줘", "10시에 만나요").needsConfirm)
        assertFalse(ClarificationPolicy.evaluateSendText("엄마한테 고마워라고 보내줘", "고마워요").needsConfirm)
        assertFalse(ClarificationPolicy.evaluateSendText("수연이한테 사랑해라고 보내줘", "사랑해요").needsConfirm)
        assertFalse(ClarificationPolicy.evaluateSendText("수연이한테 나 오늘 바빠라고 보내줘", "나 오늘 바빠요").needsConfirm)
        assertFalse(ClarificationPolicy.evaluateSendText("수연이한테 오늘 늦어라고 보내줘", "오늘 늦어요").needsConfirm)
        // 기존 간접화법 활용 예외도 그대로
        assertFalse(ClarificationPolicy.evaluateSendText("미안하다고 보내줘", "미안해").needsConfirm)
        assertFalse(ClarificationPolicy.evaluateSendText("밥 먹었냐고 보내줘", "밥 먹었어").needsConfirm)
        assertFalse(ClarificationPolicy.evaluateSendText("집에 간다고 보내줘", "집에 가").needsConfirm)
    }

    @Test
    fun garbledSttIsStillDetected() {
        // 음운 오인식(비어미)은 계속 1회 확인 대상
        assertTrue(ClarificationPolicy.evaluateSendText("사랑래라보내줘", "사랑해").needsConfirm)
        assertTrue(ClarificationPolicy.evaluateSendText("사랑래라보내줘", "사랑래라").needsConfirm)
        assertTrue(ClarificationPolicy.evaluateSendText("사랑래라보내줘", "사랑래").needsConfirm)
        // '라' 는 인용 종결어미지만 보낼 문구 쪽 '해' 는 대화 종결어미가 아니다 → 활용으로 통과시키지 않는다
        assertTrue(ClarificationPolicy.evaluateSendText("사랑라 보내줘", "사랑해").needsConfirm)
        // "사랑래라"→"사랑해라" 는 끝 글자가 아니라 3번째 글자가 다르다 → 검출
        assertTrue(ClarificationPolicy.nearMatchInUtterance("사랑해라", "사랑래라보내줘"))
    }

    @Test
    fun nounLastSyllableIsNotWaivedAsInflection() {
        // 평면 어미 집합 방식이 놓쳤을 2글자 명사 끝글자 오인식을 잡는다(길이 3+ 규칙 B 보호).
        assertTrue(ClarificationPolicy.evaluateSendText("바다 보내줘", "바라").needsConfirm)
        assertTrue(ClarificationPolicy.evaluateSendText("지아한테 보내줘", "지하").needsConfirm)
    }

    @Test
    fun nonQuotedEndingsAreStillHandledByNarrowPairs() {
        // 인용 표지(고) 없이 문장이 끝나거나, 기존 쌍(하↔해 등)으로 처리되는 경우
        assertTrue(ClarificationPolicy.nearMatchInUtterance("사랑해", "사랑래"))
        assertFalse(ClarificationPolicy.nearMatchInUtterance("생일축하해요", "엄마한테안부전해줘"))
        // 확인 질문 문구 자체는 종전 체계 유지(게이트가 실제로 막았을 때만 쓰인다)
        val d = ClarificationPolicy.evaluateSendText("사랑래라보내줘", "사랑해")
        assertEquals(ClarificationPolicy.REASON_GARBLED_STT, d.reason)
        assertTrue(d.questionKo.contains("보내면 될까요?"))
    }
}
