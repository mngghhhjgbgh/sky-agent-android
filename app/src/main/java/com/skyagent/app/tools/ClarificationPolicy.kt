package com.skyagent.app.tools

/**
 * v1.2.9-test (code 68): **행동 우선(Action-First)과 1회 되묻기(Clarify-Once)의 균형** — 순수 Kotlin 정책.
 *
 * 사용자 제보: `"시킨걸 못알아들으면 한번 물어보는거지"` — code 67 에서 되묻기를 너무 세게 조여
 * 깨진 STT(`"사랑래라보내줘"` = "사랑해라고 보내줘")·모호한 대상·불명확한 의도에서도 추측 실행·재시도를 했다.
 *
 *  - 명확한 요청(대상·동작·보낼 문구가 발화에 그대로 있음): 되묻지 않는다.
 *  - 진짜 못 알아들은 발화(깨진 STT 근접 오타, 내용 없는 "보내줘", 지시어 없이 모델이 지어낸 문구):
 *    되돌릴 수 없는 전송(input_text/send) 전에 **딱 한 번** 짧게 확인 질문을 하도록 막는다.
 *      예: `"사랑해"라고 보내면 될까요?`
 *  - 사용자가 긍정(응/어/맞아)하면 같은 호출이 1회 통과한다(ActionScopeTracker 의 확인 슬롯).
 *  - 앱·상대 이름 하드코딩 없이 일반 규칙(편집 거리·지시어·내용 토큰)으로만 판정한다.
 *
 * Android 의존성이 없어 JVM 단위 테스트(ClarificationPolicyCode68Test)로 검증한다.
 */
object ClarificationPolicy {

    /** 확인이 필요한 이유 코드. */
    const val REASON_GARBLED_STT = "garbled_stt_near_match"
    const val REASON_CONTENT_MISSING = "send_content_missing"

    data class SendDecision(
        val needsConfirm: Boolean,
        val reason: String = "",
        /** 사용자에게 그대로 물어볼 짧은 한국어 질문(모델이 말로 읽는다). */
        val questionKo: String = "",
        val questionEn: String = ""
    ) {
        companion object {
            val ALLOW = SendDecision(false)
        }
    }

    private fun norm(s: String): String = s.trim().lowercase().replace(Regex("\\s+"), " ")

    /** 소문자·공백 제거 + 문장부호·이모지 제거(글자·숫자만 비교). "사랑해!" 와 "사랑해" 를 같게 본다. */
    private fun compact(s: String): String =
        norm(UtteranceNormalizer.normalize(s)).replace(" ", "").replace(Regex("[^\\p{L}\\p{N}]"), "")

    /** 보낼 문구가 발화에 그대로 들어 있으면 사용자가 직접 말한 것 → 되묻지 않는다. */
    fun dictatedExplicitly(utterance: String, text: String): Boolean {
        val u = compact(utterance)
        val t = compact(text)
        if (u.isEmpty() || t.length < 1) return false
        return u.contains(t)
    }

    /**
     * 같은 길이 부근의 부분문자열 중 편집 거리 1 이하이고 **규칙적 어미 활용이 아닌** 것이 있으면 STT 근접 오인식으로 본다.
     * v1.2.9-test (code 68.4): Round 2 리뷰 반영 — 간접화법 어미 변화("미안하다고"→"미안해", "밥 먹었냐고"→"밥 먹었어",
     *  "집에 간다고"→"집에 가")를 오인식으로 오차단하지 않도록 같은 길이 부분문자열만 보고,
     *  어미 활용 쌍은 예외로 둔다. ("사랑래"↔"사랑해" 는 어미 활용이 아닌 음운 오인식으로 남긴다)
     */
    fun nearMatchInUtterance(text: String, utterance: String): Boolean {
        val t = compact(text)
        val u = compact(utterance)
        if (t.length < 2 || u.isEmpty()) return false
        val maxDist = 1
        val len = t.length
        if (len > u.length) return false
        var i = 0
        while (i + len <= u.length) {
            val sub = u.substring(i, i + len)
            if (editDistanceAtMost(t, sub, maxDist) && !isRegularInflection(t, sub, u, i + len)) return true
            i++
        }
        return false
    }

    /**
     * 규칙적 활용(간접화법 어미·받침 변화) 쌍 — STT 오인식으로 보지 않는다.
     * v1.2.9-test (code 70): 실사용에서 놓치던 좁은 활용 쌍만 보강(오↔와, 봐↔보, 줘↔주, 써↔쓰, 가↔갈, 해↔할).
     */
    private val INFLECTION_LAST_PAIRS: List<Pair<Char, Char>> = listOf(
        '하' to '해', '냐' to '어', '냐' to '아', '냐' to '지', '다' to '어', '다' to '아', '다' to '야',
        '다' to '지', '간' to '가', '온' to '와', '한' to '해', '할' to '해', '든' to '들', '은' to '어', '는' to '어',
        '는' to '아', '야' to '아', '자' to '자',
        // code 70 Round 2: '자'↔'요' 는 2글자 명사("피자"↔"피요") 오인식을 통과시키므로 넣지 않는다 — 규칙 B(길이≥3+문맥)가 처리한다.
        '오' to '와', '봐' to '보', '줘' to '주', '써' to '쓰', '가' to '갈', '해' to '할'
    )

    /** 간접화법 인용 표지 — 매칭 구간 바로 뒤에 이어지면 인용문을 자연스럽게 바꾼 활용으로 본다. */
    private val QUOTE_MARKERS: List<String> = listOf("고", "라고", "다고", "자고", "냐고")

    /** 발화 쪽 인용 종결어미(최소 3글자 구문에서만). */
    private val CITATION_ENDINGS: Set<Char> = setOf('자', '다', '냐', '니', '라')

    /** 보낼 문구 쪽 대화 종결어미(요/어/아/…). '해·한·할·하' 는 넣지 않는다 — "사랑래"↔"사랑해" 오인식을 계속 검출하기 위해서다. */
    private val SPEECH_ENDINGS: Set<Char> = setOf('요', '어', '아', '여', '지', '네', '죠', '야', '게', '자', '까')

    /**
     * v1.2.9-test (code 70): 활용/인용 변환을 방향성·문맥으로 판정한다(평면 어미 집합 금지 — "사랑라"↔"사랑해", "바다"↔"바라" 오통과 방지).
     *  - 규칙 C: 마지막 글자 1개 쌍(위 표) — 기존 동작 유지.
     *  - 규칙 A: 인용 표지 경계 + 존댓말(요) 변환 — 앞부분(len-1) 완전 일치, text.last()=='요',
     *           발화 매칭 구간 바로 뒤에 인용 표지(고/라고/다고/자고/냐고)가 이어짐. ("사랑해라"→"사랑해요")
     *  - 규칙 B: 방향성 종결어미 치환 — 길이 3+ 에서 발화 끝 글자가 인용 종결어미{자,다,냐,니,라}이고
     *           바로 뒤가 '고' 이거나 발화 끝일 때, text 끝 글자가 대화 종결어미면 활용. ("만나자"→"만나요")
     */
    private fun isRegularInflection(text: String, sub: String, utterance: String, matchEnd: Int): Boolean {
        if (text.length != sub.length || text.length < 2) return false
        if (text.dropLast(1) == sub.dropLast(1)) {
            val a = text.last()
            val b = sub.last()
            if (INFLECTION_LAST_PAIRS.any { (x, y) -> (a == x && b == y) || (a == y && b == x) }) return true
        }
        if (text.length >= 3 && text.last() == '요' && text.dropLast(1) == sub.dropLast(1)) {
            // code 70 Round 2: matchEnd 는 sub 를 잘라낸 문자열(정규화된 u) 기준 인덱스 — 경계 밖이면 빈 꼬리.
            val tail = if (matchEnd in 0..utterance.length) utterance.substring(matchEnd) else ""
            if (QUOTE_MARKERS.any { tail.startsWith(it) }) return true
        }
        if (text.length >= 3) {
            val uChar = sub.last()
            val tChar = text.last()
            if (uChar in CITATION_ENDINGS && tChar in SPEECH_ENDINGS) {
                val after = utterance.getOrNull(matchEnd)
                if (after == '고' || matchEnd >= utterance.length) return true
            }
        }
        return false
    }

    /**
     * v1.2.9-test (code 68.4): 모델이 STT 를 복원하지 않고 "사랑래라" 같은 깨진 인용 꼬리를 그대로 보내려는 경우
     *  — 발화에 그대로 포함돼 있어도 "'고'가 탈락한 축약 인용 꼬리(…라 + 보내/전송)"면 1회 확인한다(R2-04).
     */
    /**
     * v1.2.9-test (code 68.4): 모델이 STT 를 복원하지 않고 "사랑래라" 같은 깨진 인용 꼬리를 그대로 보내려는 경우
     *  — 발화에 그대로 포함돼 있어도 1회 확인한다.
     * v1.2.9-test (code 68.5 — R3-04): 원문에서 **공백 없이 붙여 쓴 "라보내/라전송"** 바로 앞부분과 이어질 때만 감지한다.
     *  ("콜라 보내줘"·"카메라 보내줘" 같은 정상 명사 + 보내줘 오탐 방지)
     */
    fun looksTruncatedQuoteTail(utterance: String, text: String): Boolean {
        val t = compact(text)
        if (t.length < 2) return false
        val raw = utterance.trim()
        if (raw.isEmpty()) return false
        val idx = when {
            raw.contains("라보내") -> raw.indexOf("라보내")
            raw.contains("라전송") -> raw.indexOf("라전송")
            else -> -1
        }
        if (idx < 0) return false
        val head = raw.substring(0, idx + 1).replace(Regex("\\s+"), "")
        if (head.endsWith(t)) return true
        if (head.endsWith(t + "라")) return true
        return false
    }

    /** 편집 거리가 [max] 이하인가(밴드 계산, 길이 차가 max 를 넘으면 즉시 false). */
    fun editDistanceAtMost(a: String, b: String, max: Int): Boolean {
        if (kotlin.math.abs(a.length - b.length) > max) return false
        if (a == b) return true
        val prev = IntArray(b.length + 1) { it }
        val cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            var rowMin = cur[0]
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                if (cur[j] < rowMin) rowMin = cur[j]
            }
            if (rowMin > max) return false
            System.arraycopy(cur, 0, prev, 0, cur.size)
        }
        return prev[b.length] <= max
    }

    /** "그거/아까/방금/위에/전에 말한" 같은 문맥 지시어 — 모델이 문맥에서 문구를 가져온 경우. */
    private val CONTEXT_REFERENCES: List<String> = listOf(
        "그거", "그것", "그걸", "그문자", "그메시지", "그말", "그내용", "아까", "방금", "전에", "위에", "저거", "이거",
        "그대로", "답장", "대답", "아까그", "전에보낸", "아까말한", "방금말한", "아까한", "그사람", "걔한테", "걔",
        "that", "this one", "the one", "above", "earlier", "same message", "same text", "reply"
    )

    fun isContextReference(utterance: String): Boolean {
        val u = compact(utterance)
        if (u.isEmpty()) return false
        return CONTEXT_REFERENCES.any { u.contains(it) }
    }

    /** 보내기 동사·조사·앱/매체 이름 같은 "내용 없는 명령 토큰". 남는 내용 음절이 2개 미만이면 내용 누락. */
    private val COMMAND_FILLERS: List<String> = listOf(
        "보내줘", "보내줘요", "보내주세요", "보내라", "보내봐", "전송해줘", "전송해", "전송", "발송해", "발송",
        "문자", "문자해", "메시지", "메세지", "메시지해", "디엠", "dm", "카톡", "카톡해", "인스타", "인스타그램",
        "좀", "빨리", "지금", "그냥", "한번", "다시", "라고", "하고", "한테", "에게", "께", "로", "으로", "에", "만",
        "해줘", "해줘요", "해주세요", "줘", "해", "요", "please", "send", "message", "text", "to", "it", "the"
    )

    /** 명령·수신자 이름을 뺀 "보낼 내용"이 사실상 비어 있는가. */
    fun looksContentless(utterance: String): Boolean {
        var u = compact(utterance)
        if (u.isEmpty()) return false
        // 긴 토큰부터 지워 짧은 토큰이 긴 단어를 망가뜨리지 않게 한다.
        for (tok in COMMAND_FILLERS.sortedByDescending { it.length }) {
            val c = compact(tok)
            if (c.isNotEmpty()) u = u.replace(c, "")
        }
        // 조사·어미 잔여물(1글자 이하)만 남으면 내용 없음으로 본다. 수신자 이름(2글자 이상)은 내용으로 취급하지 않는다.
        return u.length < 2
    }

    /**
     * `input_text`(또는 전송 직전 입력)로 보낼 문구 [text] 를 실행하기 전에 1회 확인이 필요한가.
     * @param utterance 이번 사용자 턴의 발화(음성 자막 또는 채팅 명령)
     * @param alreadyConfirmed 이번 요청에 대해 이미 확인 질문을 하고 긍정 답을 받았는가
     */
    fun evaluateSendText(utterance: String, text: String, alreadyConfirmed: Boolean = false): SendDecision {
        val t = text.trim()
        if (t.isEmpty() || alreadyConfirmed) return SendDecision.ALLOW
        val u = compact(utterance)
        if (u.isEmpty()) return SendDecision.ALLOW
        if (dictatedExplicitly(utterance, t)) {
            // 발화 그대로라도 "…라 + 보내" 축약 인용 꼬리(깨진 STT 무복원)는 1회 확인한다.
            if (looksTruncatedQuoteTail(utterance, t)) {
                return SendDecision(
                    needsConfirm = true,
                    reason = REASON_GARBLED_STT,
                    questionKo = "\u201c${t.take(40)}\u201d라고 보내면 될까요?",
                    questionEn = "Should I send \u201c${t.take(40)}\u201d?"
                )
            }
            return SendDecision.ALLOW
        }
        if (isContextReference(utterance)) return SendDecision.ALLOW
        if (nearMatchInUtterance(t, utterance)) {
            return SendDecision(
                needsConfirm = true,
                reason = REASON_GARBLED_STT,
                questionKo = "\u201c${t.take(40)}\u201d라고 보내면 될까요?",
                questionEn = "Should I send \u201c${t.take(40)}\u201d?"
            )
        }
        if (looksContentless(utterance)) {
            return SendDecision(
                needsConfirm = true,
                reason = REASON_CONTENT_MISSING,
                questionKo = "\u201c${t.take(40)}\u201d라고 보낼까요?",
                questionEn = "Should I send \u201c${t.take(40)}\u201d?"
            )
        }
        return SendDecision.ALLOW
    }

    /** 사용자의 답변이 확인 질문에 대한 긍정인가(기존 1회 확인 정책의 수락 판정을 재사용). */
    fun isConfirmReply(text: String): Boolean = PendingConfirmationPolicy.isAffirmative(text)

    /** 사용자의 답변이 부정인가. */
    fun isDenyReply(text: String): Boolean = PendingConfirmationPolicy.isDenial(text)

    /**
     * v1.2.9-test (code 68.5.3): 확인 질문에 대한 부정 응답 판정 — "아니 보내지 마"처럼 부정어로 시작하는
     * 긴 취소·정정 발화까지 포함한다(기존 isDenial 어휘는 짧은 거절만 잡았다).
     */
    fun isClarifyDenyReply(text: String): Boolean {
        if (isDenyReply(text)) return true
        val c = compact(text)
        if (c.isEmpty()) return false
        return listOf("아니", "아냐", "그게아니", "말고", "틀려", "하지마", "됐어").any { c.startsWith(it) }
    }

    /** 확인 대기 슬롯에 저장할 정규화 키. */
    fun normalizedForConfirm(text: String): String = compact(text)

    /** 확인된 문구와 다시 호출된 문구가 같은 말인가. */
    fun sameText(a: String, b: String): Boolean {
        val x = compact(a)
        val y = compact(b)
        return x.isNotEmpty() && x == y
    }

    /** 확인 대기 TTL(ms) — 사용자가 답하기 전까지 기억한다. */
    const val CONFIRM_TTL_MS = 45_000L

    /** 확인 질문을 던질 때 모델에 주는 다음 단계 힌트(영문). */
    fun clarifyNextStepHint(decision: SendDecision): String =
        "Nothing was typed or sent yet. The user's words look unclear/garbled, so ask the user ONE short yes/no question first " +
            "(Korean: ${decision.questionKo} / English: ${decision.questionEn}). Do not call other tools or guess. " +
            "When the user replies yes (응/어/맞아/보내), call input_text again with the same text — it will run. " +
            "If they correct the wording, use the corrected wording."
}
