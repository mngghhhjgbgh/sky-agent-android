package com.skyagent.app.tools

/**
 * v1.2.9-test (code 64): 부작용 버튼 확인 교착 해소 — 순수 Kotlin 정책.
 * v1.2.9-test (code 67): **1단계 단회 확인**으로 통일(권위: "시키는 일을 바로 하지 않고 계속 질문" 제보).
 *
 *  - 결제·삭제·전화·차단/신고·비구술 전송이 막히면 그 카테고리·대상을 1슬롯(TTL 45초)에 기억한다.
 *  - 다음 발화가 짧은 긍정("응/어/해/눌러/그래/그걸로/아 그거/ㅇㅋ")이면 **고위험 4종도 즉시 CONFIRMED**
 *    — 그 카테고리 1회 허용, 잠금 해제. 두 번째 질문(KEPT_PENDING)은 없다.
 *  - 길이 ≤ 30자(공백 제외). 그보다 긴 발화는 새 요청으로 본다.
 *  - 다른 게이트 부작용을 명시한 발화("삭제해")는 확인이 아니라 새 요청 → NONE.
 *  - 부정·취소("아니/취소/하지마/말고")는 DENIED. TTL 만료·무관 발화는 NONE(호출쪽이 슬롯 해제·잠금 상속 금지).
 */
object PendingConfirmationPolicy {

    /** 대기 중 확인의 유효 시간(ms). (code 67: 20초 → 45초) */
    const val TTL_MS = 45_000L

    /** 확인 답변으로 인정하는 최대 글자 수(compact, 공백 제외). (code 67: 16 → 30) */
    const val MAX_REPLY_CHARS = 30

    /** 대기 중인 확인 요청 1건(단일 슬롯). */
    data class Pending(
        val category: ActionScopeGuard.SideEffect,
        val targetLabel: String = "",
        val toolName: String = "",
        val createdAtMs: Long = 0L,
        val turnId: Long = 0L
    )

    enum class Outcome { NONE, CONFIRMED, DENIED }

    /** 판정 결과. grantedEffect 는 CONFIRMED 일 때만 채워진다. */
    data class Decision(
        val outcome: Outcome,
        val remaining: Pending? = null,
        val grantedEffect: ActionScopeGuard.SideEffect? = null
    )

    /** 되돌리기 어렵거나 바깥 효과가 큰 4종(이제도 확인 없이는 막지만, 확인은 1회로 끝난다). */
    val HIGH_RISK: Set<ActionScopeGuard.SideEffect> = setOf(
        ActionScopeGuard.SideEffect.PURCHASE,
        ActionScopeGuard.SideEffect.DELETE,
        ActionScopeGuard.SideEffect.BLOCK_REPORT,
        ActionScopeGuard.SideEffect.CALL
    )

    fun isHighRisk(effect: ActionScopeGuard.SideEffect): Boolean = effect in HIGH_RISK

    /** 차단 응답의 category 문자열(예: "send")을 부작용 enum 으로 되돌린다. */
    fun categoryOf(id: String): ActionScopeGuard.SideEffect? {
        val k = id.trim().lowercase()
        if (k.isEmpty()) return null
        return ActionScopeGuard.SideEffect.values().firstOrNull { it.id == k }
    }

    /** 순수 맞장구(공백 제거·소문자). */
    private val PURE_ACKS: Set<String> = ActionScopeGuard.PURE_ACKS
        .map { it.lowercase().replace(" ", "") }
        .toSet() + setOf("ㅇㅇ", "ㅇㅋ", "굿")

    /** 수동적 추임새 — 확인 긍정으로 치지 않는다("아", "음", "오"). */
    private val PASSIVE: Set<String> = ActionScopeGuard.PASSIVE_BACKCHANNELS
        .map { it.lowercase().replace(" ", "") }
        .toSet()

    /** 부정·취소 표현(공백 제거). 하나라도 들어 있으면 확인 거부로 본다. */
    private val DENIAL_CUES: List<String> = listOf(
        "아니", "아냐", "아니야", "아니요", "취소", "하지마", "하지말", "그만", "됐어", "됐다", "말고",
        "멈춰", "스탑", "중지", "중단", "취소해", "하지마요", "하지마세요",
        "no", "nope", "cancel", "stop", "dont", "don't"
    )

    /**
     * Round 3 리뷰 반영: 수락 판정을 **정확 토큰**과 **한국어 동사형 부분 문자열**로 분리했다.
     *  - ACCEPT_EXACT: 공백 제거 후 전체가 정확히 이 토큰일 때만(단음절·영문·"콜/고고/ok/go…" 의 부분 문자열 오매칭 방지:
     *    "open tiktok" 의 "ok", "콜라 담아줘" 의 "콜" 등).
     *  - ACCEPT_SUBSTR: 한국어 동사형 어미가 붙는 표현("눌러/해줘/보내/결제해/그걸로…")만. 비게이트 동작
     *    (좋아요·공유·팔로우·저장·검색)은 넣지 않는다 — 화제를 돌린 발화가 결제·삭제 확인을 승인하지 않게.
     */
    private val ACCEPT_EXACT: Set<String> = setOf(
        "콜", "고고", "ㅇㅋ", "ㅇㅇ", "굿", "오케이", "그래", "그래그래", "맞아", "맞아요", "좋아", "좋아요", "그거", "그걸로",
        "아그거", "그거해", "해", "해줘", "해봐", "해라", "해줘요", "해주세요", "눌러", "눌러줘", "진행", "진행해", "가자",
        "ok", "okay", "yes", "yeah", "yep", "sure", "go", "goahead", "doit", "tapit", "proceed", "sendit", "deleteit"
    )

    private val ACCEPT_SUBSTR: List<String> = listOf(
        "눌러", "보내", "전송", "삭제", "결제", "전화", "신고", "차단", "진행", "시작", "실행",
        "오케이", "그래", "맞아", "그거", "그걸로", "아그거", "좋아"
    )

    private fun compact(text: String): String = text.trim().lowercase().replace(Regex("\\s+"), "")

    private fun stripTailPunct(text: String): String = text.trim().trimEnd('.', '!', '?', '~', '…', ',')

    /** 부정·취소 답변인가. ("아니 취소", "하지 마", "됐어" …) */
    fun isDenial(text: String): Boolean {
        val c = compact(stripTailPunct(text))
        if (c.isEmpty()) return false
        return DENIAL_CUES.any { cue -> c.contains(cue) }
    }

    /** 순수 맞장구인가. ("어", "응", "네", "그래", "맞아", "ok" …) */
    fun isPureAck(text: String): Boolean {
        val c = compact(stripTailPunct(text))
        if (c.isEmpty()) return false
        return c in PURE_ACKS
    }

    /** 질문·관찰 형태인가("결제 버튼 어디 있어?", "뭐야?") — 확인 긍정으로 보지 않는다. */
    private fun looksLikeQuestion(t: String, c: String): Boolean =
        t.endsWith("?") || t.contains("?") ||
            listOf("어디", "뭐야", "뭐지", "뭐임", "뭔데", "무슨", "설명", "읽어", "있어", "있나").any { c.contains(it) }

    /**
     * 확인(긍정) 답변인가. — 짧은 발화여야 하고(≤ [MAX_REPLY_CHARS]) 부정·수동 추임새·질문이 아니어야 한다.
     * 정확 토큰(ACCEPT_EXACT/PURE_ACKS) · 이어가기 · 한국어 동사형 수락 표현을 인정한다.
     */
    fun isAffirmative(text: String): Boolean {
        val t = stripTailPunct(text)
        val c = compact(t)
        if (c.isEmpty() || c.length > MAX_REPLY_CHARS) return false
        if (isDenial(t)) return false
        if (c in PASSIVE) return false
        if (c in PURE_ACKS) return true
        if (c in ACCEPT_EXACT) return true
        if (looksLikeQuestion(text.trim(), c)) return false
        if (ActionScopeGuard.isContinuationRequest(t)) return true
        return ACCEPT_SUBSTR.any { c.contains(it) }
    }

    /**
     * 고위험 4종의 "명시 수락" 판정(진단·테스트용 보조). code 67 evaluate() 는 1단계 단회 확인이라
     * 이 함수를 요구하지 않는다.
     */
    fun isExplicitAcceptance(pending: Pending, text: String): Boolean {
        val t = stripTailPunct(text)
        val c = compact(t)
        if (c.isEmpty() || c.length > MAX_REPLY_CHARS) return false
        if (isDenial(t)) return false
        val stems = when (pending.category) {
            ActionScopeGuard.SideEffect.PURCHASE -> listOf("결제", "구매", "지불", "송금", "이체", "사줘", "주문", "pay", "buy", "purchase", "order")
            ActionScopeGuard.SideEffect.DELETE -> listOf("삭제", "지워", "지우", "제거", "없애", "delete", "remove", "erase")
            ActionScopeGuard.SideEffect.BLOCK_REPORT -> listOf("신고", "차단", "블락", "block", "report", "mute")
            ActionScopeGuard.SideEffect.CALL -> listOf("전화", "통화", "걸어", "call", "dial")
            else -> emptyList()
        }
        if (stems.any { c.contains(it) }) return true
        val label = compact(pending.targetLabel)
        val verbs = listOf("눌러", "누르", "해줘", "해라", "해봐", "해", "진행", "실행", "go", "press", "do", "please")
        return label.length >= 2 && c.contains(label) && verbs.any { c.contains(it) }
    }

    /**
     * 다음 사용자 발화로 대기 중 확인을 판정한다.
     *  - pending 없음 / TTL 만료 → NONE
     *  - 거부·취소 → DENIED
     *  - 짧은 긍정(≤30자, 수동 추임새 제외) → 다른 게이트 부작용을 새로 명시하지 않았으면 카테고리 무관 CONFIRMED
     *  - 그 밖의 무관한 발화 → NONE
     */
    fun evaluate(pending: Pending?, text: String, nowMs: Long): Decision {
        if (pending == null) return Decision(Outcome.NONE)
        if (pending.createdAtMs > 0L && nowMs - pending.createdAtMs > TTL_MS) {
            return Decision(Outcome.NONE)
        }
        val t = stripTailPunct(text)
        if (t.isEmpty()) return Decision(Outcome.NONE)
        if (isDenial(t)) return Decision(Outcome.DENIED)
        // 원문(물음표 포함)을 넘겨 질문형 답변("이거 진짜 결제야?")이 긍정으로 오인되지 않게 한다.
        if (isAffirmative(text)) {
            // Round 3: 다른 부작용(게이트 여부 무관)을 언급한 발화는 확인이 아니라 새 요청으로 본다.
            //  ("유튜브 검색해", "좋아요 눌러" 가 대기 중 결제·삭제를 승인하지 않게)
            val mentioned = ActionScopeGuard.sideEffectsMentioned(t)
            if (mentioned.any { it != pending.category }) {
                return Decision(Outcome.NONE)
            }
            return Decision(Outcome.CONFIRMED, grantedEffect = pending.category)
        }
        return Decision(Outcome.NONE)
    }
}
