package com.skyagent.app.tools

/**
 * v1.2.9-test (code 64): 부작용 버튼 확인 교착 해소 — 순수 Kotlin 정책.
 *
 * 왜 필요한가(실기기 흐름):
 *  - 사용자가 말하지 않은 부작용 버튼(좋아요·공유·전송·삭제·결제…)을 누르려 하면 ActionScopeGuard 가 막고,
 *    모델은 "정말 누를까요? 한 번만 말해 주세요."라고 묻는다.
 *  - 그런데 사용자가 "어" 또는 "눌러"라고 답해도
 *      (a) "어"는 맞장구로 처리되어 턴 잠금이 그대로 유지되고,
 *      (b) "눌러"에는 부작용 허용 낱말이 없어 여전히 차단됐다 → 확인 질문 뒤 아무것도 못 하는 교착.
 *  - 이 정책은 차단 당시의 카테고리·대상을 1슬롯(TTL 20초)으로 기억하고, 다음 발화가 확인이면
 *    그 카테고리만 1회 허용하도록 판정한다.
 *
 * 안전장치:
 *  - 고위험 4종(결제·삭제·신고/차단·전화)은 1음절 맞장구("어/응/네/그래/맞아")만으로는 열지 않는다.
 *    "응 결제해", "삭제해", "눌러줘"처럼 동작/수락 낱말이 함께 있는 2음절 이상 표현일 때만 1회 허용.
 *  - 일반 7종(좋아요·리포스트·공유·팔로우·저장·검색·전송)은 "어/응/눌러/해" 같은 짧은 수락으로 1회 허용.
 *  - TTL(20초)이 지나면 만료. 부정·취소("아니/취소/하지마/말고")는 폐기. 무관한 새 발화도 폐기.
 *  - 허용은 그 카테고리 1개·그 1회뿐(다른 부작용은 계속 차단).
 */
object PendingConfirmationPolicy {

    /** 대기 중 확인의 유효 시간(ms). */
    const val TTL_MS = 20_000L

    /** 확인 답변으로 인정하는 최대 글자 수(compact, 공백 제외). 이보다 길면 새 요청으로 본다. */
    const val MAX_REPLY_CHARS = 16

    /** 대기 중인 확인 요청 1건(단일 슬롯). */
    data class Pending(
        val category: ActionScopeGuard.SideEffect,
        val targetLabel: String = "",
        val toolName: String = "",
        val createdAtMs: Long = 0L,
        val turnId: Long = 0L
    )

    enum class Outcome { NONE, CONFIRMED, KEPT_PENDING, DENIED }

    /** 판정 결과. grantedEffect 는 CONFIRMED 일 때만 채워진다. */
    data class Decision(
        val outcome: Outcome,
        val remaining: Pending? = null,
        val grantedEffect: ActionScopeGuard.SideEffect? = null
    )

    /** 2단계 정책: 1음절 맞장구만으로는 열어 주지 않는 고위험 카테고리. */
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

    /** 부정·취소 표현(공백 제거). 하나라도 들어 있으면 확인 거부로 본다. */
    private val DENIAL_CUES: List<String> = listOf(
        "아니", "아냐", "아니야", "아니요", "취소", "하지마", "하지말", "그만", "됐어", "됐다", "말고",
        "멈춰", "스탑", "중지", "중단", "취소해", "하지마요", "하지마세요",
        "no", "nope", "cancel", "stop", "dont", "don't"
    )

    /**
     * 수락·실행 낱말(공백 제거). 단음절 "해/어/응/네" 는 넣지 않는다 — 아무 짧은 명령("인스타 열어")에
     * 우연히 들어 있는 글자로 확인을 오인하지 않게 하기 위해서다(단독 "해"는 이어가기 판정이 처리).
     */
    private val ACCEPT_CUES: List<String> = listOf(
        "눌러", "눌러줘", "눌러봐", "눌러라", "해줘", "해봐", "해라", "해줘요", "해주세요",
        "보내", "보내줘", "전송", "전송해", "삭제해", "삭제", "결제해", "결제", "전화해", "전화",
        "신고해", "신고", "차단해", "차단", "공유해", "공유", "좋아요", "팔로우", "팔로우해", "저장해", "저장",
        "검색해", "검색", "진행", "진행해", "시작", "시작해", "실행", "실행해", "오케이", "콜", "그래",
        "맞아",
        "yes", "ok", "okay", "sure", "go", "doit", "send", "delete", "pay", "call", "share", "please"
    )

    /** 고위험 카테고리별 "그 동작을 이름으로 말한" 어간(예: 결제·구매 / 삭제·지워 / 신고·차단 / 전화·통화). */
    private val CATEGORY_STEMS: Map<ActionScopeGuard.SideEffect, List<String>> = mapOf(
        ActionScopeGuard.SideEffect.PURCHASE to listOf("결제", "구매", "지불", "송금", "이체", "사줘", "주문", "pay", "buy", "purchase", "order"),
        ActionScopeGuard.SideEffect.DELETE to listOf("삭제", "지워", "지우", "제거", "없애", "delete", "remove", "erase"),
        ActionScopeGuard.SideEffect.BLOCK_REPORT to listOf("신고", "차단", "블락", "block", "report", "mute"),
        ActionScopeGuard.SideEffect.CALL to listOf("전화", "통화", "걸어", "call", "dial")
    )

    /** 고위험에서 "대상 + 동작" 조합을 인정할 때의 동작 낱말. */
    private val HIGH_RISK_VERBS: List<String> = listOf(
        "눌러", "누르", "해줘", "해라", "해봐", "해줘요", "해주세요", "해", "진행", "실행", "go", "press", "do", "please"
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

    /**
     * 확인(긍정) 답변인가. — 짧은 발화여야 하고(≤ [MAX_REPLY_CHARS]) 부정이 아니어야 한다.
     * 맞장구 · 이어가기("계속해/다시 해/그거 해") · 수락 낱말("눌러/해줘/보내")을 포함한다.
     */
    fun isAffirmative(text: String): Boolean {
        val t = stripTailPunct(text)
        val c = compact(t)
        if (c.isEmpty() || c.length > MAX_REPLY_CHARS) return false
        if (isDenial(t)) return false
        if (c in PURE_ACKS) return true
        if (ActionScopeGuard.isContinuationRequest(t)) return true
        return ACCEPT_CUES.any { c.contains(it) }
    }

    /**
     * 고위험 4종(결제·삭제·신고/차단·전화)의 "명시 수락" 판정 — Gemini Round 2 합의(더 엄격).
     *
     *  1) 그 카테고리의 동작을 이름으로 말함: "결제해", "응 결제해", "삭제해", "차단해줘", "전화해"
     *  2) 대기 중 대상(targetLabel, 2자 이상) + 동작 낱말: "결제하기 눌러", "삭제 버튼 눌러줘"
     *
     *  "어/응/네/그래/맞아" 같은 맞장구 단독, 그리고 대상·동작 이름이 없는 범용 실행어("응 해", "눌러", "해줘")는
     *  고위험에서는 부족하다 → KEPT_PENDING(잠금·대기 유지 → 모델이 동작 이름을 말해 달라고 한 번 더 묻는다).
     */
    fun isExplicitAcceptance(pending: Pending, text: String): Boolean {
        val t = stripTailPunct(text)
        val c = compact(t)
        if (c.isEmpty() || c.length > MAX_REPLY_CHARS) return false
        if (isDenial(t)) return false
        if (c in PURE_ACKS) return false
        val stems = CATEGORY_STEMS[pending.category].orEmpty()
        if (stems.any { c.contains(it) }) return true
        val label = compact(pending.targetLabel)
        if (label.length >= 2 && c.contains(label) && HIGH_RISK_VERBS.any { c.contains(it) }) return true
        return false
    }

    /**
     * 다음 사용자 발화로 대기 중 확인을 판정한다.
     *  - pending 없음 → NONE
     *  - TTL 만료(createdAtMs>0 이고 now-createdAt > TTL) → NONE
     *  - 거부·취소 → DENIED (호출쪽이 슬롯을 비움)
     *  - 고위험이고 명시 수락이 아니면 → KEPT_PENDING (잠금·대기 유지)
     *  - 긍정 답변 → CONFIRMED(그 카테고리 1회 허용)
     *  - 그 밖의 무관한 발화 → NONE(호출쪽이 슬롯을 비움)
     */
    fun evaluate(pending: Pending?, text: String, nowMs: Long): Decision {
        if (pending == null) return Decision(Outcome.NONE)
        if (pending.createdAtMs > 0L && nowMs - pending.createdAtMs > TTL_MS) {
            return Decision(Outcome.NONE)
        }
        val t = stripTailPunct(text)
        if (t.isEmpty()) return Decision(Outcome.KEPT_PENDING, pending)
        if (isDenial(t)) return Decision(Outcome.DENIED)
        if (isAffirmative(t)) {
            // 다른 부작용을 새로 요청하는 말("삭제해" 등)이면 확인이 아니라 새 요청으로 본다.
            val mentioned = ActionScopeGuard.sideEffectsMentioned(t)
            if (mentioned.any { it != pending.category }) return Decision(Outcome.NONE)
            if (isHighRisk(pending.category) && !isExplicitAcceptance(pending, t)) {
                return Decision(Outcome.KEPT_PENDING, pending)
            }
            return Decision(Outcome.CONFIRMED, grantedEffect = pending.category)
        }
        return Decision(Outcome.NONE)
    }
}
