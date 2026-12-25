package com.skyagent.app.tools

import com.skyagent.app.accessibility.UiReadPolicy

/**
 * v1.2.7-test (code 51): 의도-범위 가드(Intent/Scope Guard) + 턴 행동 예산·무진전 스톨 추적 — 순수 Kotlin.
 *
 * 왜 필요한가(실기기 제보):
 *  - "계속 쓸데없는 클릭이나 시키지 않은 행동을 한다", "인스타에서 디엠을 누르라는데 디엠을 안 누르고 옆으로
 *    스와이프하거나 갑자기 리포스트를 하거나"
 *  - code 48~50 은 "잘못된 좌표(오클릭)"을 막았지만, 모델이 목표를 못 찾았을 때 스스로 **다른 행동**을 고르는
 *    문제는 막지 못했다. 이 파일은 특정 앱 이름을 하드코딩하지 않고, **모든 앱 공통**으로
 *      (1) 사용자 발화의 요청 종류(의도)를 분류해 범위 밖 도구를 차단하고,
 *      (2) 상태를 바꾸는 부작용 버튼(좋아요·리포스트·공유·팔로우·삭제·저장·결제·전송·검색·신고/차단·전화)은
 *          사용자가 그 동작을 명시했을 때만 누르게 하고,
 *      (3) 한 사용자 턴의 행동 예산([MAX_ACTIONS_PER_TURN])과 무진전 스톨([MAX_NO_PROGRESS_STREAK])로
 *          "진전 없이 마구 찍어 보는" 폭주를 멈춘다.
 *
 * 오탐 최소화 원칙:
 *  - 전사가 비었거나 짧은 맞장구("어/응")이면 기존 프로파일을 유지하고 아무것도 차단하지 않는다.
 *  - 애매하면 BROAD_EXECUTION(전체 허용 + 부작용 게이트 + 예산/스톨)으로 폴백한다.
 *  - 차단은 "사용자가 명시하지 않은 부작용 버튼" 또는 "요청 종류와 정반대 도구"처럼 근거가 분명할 때만 한다.
 *
 * Android 의존성이 없어 JVM 단위 테스트(ActionScopeGuardTest)에서 그대로 검증한다.
 */
object ActionScopeGuard {

    /** 한 사용자 턴에서 실제로 실행할 수 있는 행동 도구 호출 수(execute_actions 각 스텝도 1회로 센다). */
    const val MAX_ACTIONS_PER_TURN = 12

    /** 화면 변화가 없는 실행이 이만큼 연속되면 턴을 잠그고 보고만 하게 한다. */
    const val MAX_NO_PROGRESS_STREAK = 2

    /** 범위 위반으로 차단된 호출이 이만큼 연속되면 턴을 잠근다. */
    const val MAX_BLOCKED_ATTEMPTS = 3

    /** 취소된 call.id 기억 상한. */
    const val MAX_CANCELLED_IDS = 200

    /** 부작용 분류에 쓰는 라벨 최대 길이(긴 본문에 우연히 들어간 단어는 무시). */
    const val MAX_SIDE_EFFECT_LABEL_CHARS = 24

    const val REASON_OBSERVE_ONLY = "OBSERVE_ONLY_TURN"
    const val REASON_OUT_OF_SCOPE = "OUT_OF_SCOPE_ACTION"
    const val REASON_SIDE_EFFECT = "SIDE_EFFECT_NOT_REQUESTED"
    const val REASON_SUBMIT = "SUBMIT_NOT_REQUESTED"
    const val REASON_BUDGET = "TURN_BUDGET_EXCEEDED"
    const val REASON_STALL = "NO_PROGRESS_STALL"
    const val REASON_LOCKED = "TURN_LOCKED"
    const val REASON_BLOCKED_STREAK = "REPEATED_BLOCKED_ACTIONS"
    const val REASON_STALE_CANCELLED = "STALE_TURN_CANCELLED"

    const val NEXT_STOP_REPORT = "STOP_AND_REPORT_TO_USER"
    const val NEXT_FIND_TARGET = "FIND_REQUESTED_TARGET_OR_REPORT"
    const val NEXT_USE_SUBMIT_FALSE = "USE_INPUT_TEXT_SUBMIT_FALSE_OR_ASK_USER"
    const val NEXT_ANSWER_ONLY = "ANSWER_FROM_SCREEN_WITHOUT_ACTION"

    enum class Intent { OBSERVE_ONLY, TAP_TARGET, NAVIGATE_SCROLL, INPUT_TEXT, SYSTEM_NAV, DRAW, BROAD_EXECUTION }

    /** 상태를 바꾸거나 바깥 효과가 생기는 동작 — 사용자가 명시하지 않으면 누르지 않는다. */
    enum class SideEffect(val id: String) {
        DELETE("delete"),
        BLOCK_REPORT("block_report"),
        PURCHASE("purchase"),
        CALL("call"),
        REPOST("repost"),
        SHARE("share"),
        LIKE("like"),
        FOLLOW("follow"),
        SAVE("save"),
        SEARCH("search"),
        SEND("send")
    }

    /** 탭 대상 요소의 의미 정보(라벨·설명·res_id·icon_hint). */
    data class Target(
        val label: String = "",
        val desc: String = "",
        val resId: String = "",
        val iconHint: String = "",
        /**
         * v1.2.7-test (code 52): 버튼이 속한 영역·행 맥락. 대상을 구분해 설명·진단에만 쓰고
         * **부작용 분류(classifyTarget)에는 절대 쓰지 않는다** — 행 맥락 글자(예: 캡션의 "삭제")가
         * 버튼의 부작용으로 오분류되지 않게 하기 위해서다.
         */
        val zone: String = "",
        val rowContext: String = ""
    )

    /** 도구 인자 중 범위 판정에 필요한 값. */
    data class ToolIntentArgs(
        val appName: String = "",
        val packageName: String = "",
        val submit: Boolean = false
    )

    /** 사용자 발화 하나의 의도 분석 결과. */
    data class Profile(
        val raw: String = "",
        val normalized: String = "",
        val intent: Intent = Intent.BROAD_EXECUTION,
        val empty: Boolean = true,
        val observeOnly: Boolean = false,
        val allowsTap: Boolean = true,
        val allowsScroll: Boolean = true,
        val allowsSwipe: Boolean = true,
        val allowsOpenApp: Boolean = true,
        val allowsBack: Boolean = true,
        val allowsHome: Boolean = true,
        val allowsInput: Boolean = true,
        val allowsDraw: Boolean = true,
        val allowedSideEffects: Set<SideEffect> = emptySet()
    )

    /** 차단 결과. */
    data class Block(
        val reasonCode: String,
        val message: String,
        val nextAction: String,
        val stopTurn: Boolean,
        val nextStepHint: String,
        val blockedTarget: String = "",
        val category: String = ""
    )

    // ------------------------------------------------------------------ 문자열 정규화

    /** 소문자·공백 축소 정규화. */
    fun normalize(raw: String): String = raw.trim().lowercase().replace(Regex("\\s+"), " ")

    private fun compact(raw: String): String = normalize(raw).replace(" ", "")

    private fun hasAny(text: String, cues: List<String>): Boolean {
        if (text.isEmpty()) return false
        val c = compact(text)
        for (cue in cues) {
            val cc = compact(cue)
            if (cc.isNotEmpty() && c.contains(cc)) return true
        }
        return false
    }

    // ------------------------------------------------------------------ 의도 큐(한/영 공통)

    private val OBSERVE_CUES = listOf(
        "뭐야", "뭐지", "뭐임", "뭔데", "무슨", "뭐라고", "어디", "어떻게", "어떤", "왜",
        "설명", "알려", "보여줘", "보여 줘", "읽어", "뭔지", "궁금",
        "what is", "what's", "where is", "where's", "how do", "how to", "why", "explain",
        "show me", "tell me", "read the", "read this", "read it", "read aloud"
    )

    private val TAP_CUES = listOf(
        "눌러", "누르", "클릭", "탭", "선택", "터치", "틀어", "재생", "tap", "click", "press", "select"
    )

    private val OPEN_CUES = listOf(
        "열어", "열기", "열어줘", "열어봐", "열어라", "오픈", "실행", "런치", "launch", "open", "start", "들어가"
    )

    private val SCROLL_CUES = listOf(
        "스크롤", "스와이프", "밀어", "내려", "내려줘", "올려서", "올려가", "위로", "아래로", "좌로", "우로",
        "옆으로", "넘겨", "당겨", "scroll", "swipe", "slide", "fling"
    )

    private val INPUT_CUES = listOf(
        "입력", "적어", "써줘", "써 줘", "쳐줘", "타이핑", "검색", "찾아", "type", "write", "search", "find"
    )

    private val BACK_CUES = listOf(
        "뒤로", "back", "나가", "돌아가", "이전", "취소", "그만", "멈춰", "cancel",
        // v1.2.9-test (code 64): 구어 취소·중단 표현 보강("됐어", "그만해", "스탑", "중지", "하지마").
        "됐어", "그만해", "스탑", "중지", "중단", "하지마", "하지 마", "그만둬"
    )

    /**
     * v1.2.9-test (code 64): 관찰(질문) 판정용 — "실제로 화면을 조작해 달라"는 동작 동사만 모은다.
     * "좋아요·공유·결제·삭제·신고" 같은 부작용 **명사**는 여기 넣지 않는다(질문문에 들어 있어도 조작으로 보지 않는다).
     */
    private val STRONG_VERB_CUES: List<String>
        get() = TAP_CUES + OPEN_CUES + SCROLL_CUES + INPUT_STRONG_CUES +
            BACK_CUES + HOME_CUES + DRAW_CUES

    /** 입력 중 진짜 타이핑·검색 동사("검색"·"찾아"는 부작용 명사로도 쓰여 제외). */
    private val INPUT_STRONG_CUES: List<String> = listOf("입력", "적어", "써줘", "써 줘", "쳐줘", "타이핑", "type", "write")

    /** 문장 끝이 명령형이면 "?"가 붙어도 질문(관찰)으로 보지 않는다. */
    private val IMPERATIVE_TAILS: List<String> = listOf(
        "해줘", "해 줘", "해줘요", "해주세요", "해봐", "해라", "해 줄래", "줘", "줘요", "주세요", "할래", "할래요", "보여줘"
    )

    /** 물음표가 없어도 질문으로 보는 끝맺음("있어", "돼", "뭐야" …). */
    private val QUESTION_TAILS: List<String> = listOf(
        "있어", "있어요", "있나", "있나요", "있음", "보여", "보여요", "보이나", "될까", "될까요",
        "돼", "돼요", "맞아", "맞아요", "맞나", "얼마", "얼마야", "얼마예요", "뭐야", "뭐지", "뭔데"
    )

    private fun endsWithAnyCompact(norm: String, tails: List<String>): Boolean {
        val c = norm.replace(" ", "").trimEnd('?', '!', '~', '.', ',')
        return tails.any { c.endsWith(it.replace(" ", "")) }
    }

    /**
     * v1.2.8-test (code 59): "나가라니까 홈화면으로 못 가게 돼 있어요" 제보 수정 —
     * 나가기·닫기·종료·바탕화면·메인/처음으로 같은 발화는 홈 이동(press_home)도 허용한다.
     */
    private val HOME_CUES = listOf(
        "홈", "home", "바탕화면", "나가", "나와", "앱꺼", "꺼줘", "닫아", "종료", "메인", "처음",
        "이전", "돌아가"
    )

    private val CLOSE_CUES = listOf("닫아", "닫기", "닫어", "close", "나와")

    /**
     * v1.2.8-test (code 62): 화면 그림 그리기(DRAW) 큐 보강 — "동그라미 쳐줘", "밑줄 쳐줘"처럼
     * "쳐"가 INPUT_CUES("쳐줘"=타자)와 겹쳐 그리기가 차단되던 문제를 해결한다(제미나이 Round 5).
     *  - DRAW_PHRASE_CUES: 드로잉 명사+동사 조합을 INPUT 판정보다 먼저 본다.
     *  - "highlight/mark/point" 같은 큐는 넣지 않는다(탭 범위를 좁혀 버튼 조작을 막을 수 있음).
     */
    private val DRAW_PHRASE_CUES = listOf(
        "동그라미 쳐", "동그라미쳐", "원 쳐", "원쳐", "밑줄 쳐", "밑줄쳐", "줄 쳐", "선 쳐",
        "네모 쳐", "박스 쳐", "별표 쳐", "체크 쳐", "화살표 그", "화살표로", "그림 그"
    )

    private val DRAW_CUES = listOf(
        "그려", "그리기", "그어", "그리라", "그릴", "그리면", "스케치", "낙서", "도형", "화살표", "밑줄", "동그라미",
        "draw", "sketch", "doodle", "arrow", "underline", "circle"
    )

    /** 타이핑·검색을 확실히 뜻하는 입력 큐 — 이 단어가 있으면 "쳐줘" 를 그리기보다 입력으로 본다. */
    private val STRICT_INPUT_CUES = listOf(
        "입력", "적어", "써줘", "써 줘", "타이핑", "검색", "찾아", "type", "write", "search", "find"
    )

    /** 실행 동사(관찰 전용 판정에서 "실행 요청"으로 보는 문구). */
    private val ACTION_CUES = listOf(
        "눌러", "누르", "클릭", "탭", "선택", "터치", "틀어", "재생", "tap", "click", "press", "select",
        "열어", "열기", "오픈", "실행", "launch", "open", "start", "들어가",
        "스크롤", "스와이프", "밀어", "내려", "올려", "넘겨", "당겨", "scroll", "swipe", "slide",
        "입력", "적어", "써줘", "쳐줘", "type", "write", "검색", "찾아", "search", "find",
        "보내", "전송", "발송", "send", "submit", "게시", "등록", "제출", "답장", "댓글",
        "지워", "삭제", "제거", "delete", "remove", "저장", "save", "켜", "꺼",
        "뒤로", "홈", "home", "back", "닫아", "close", "취소", "cancel", "그려", "draw",
        "그리기", "그어", "스케치", "낙서", "화살표", "밑줄", "동그라미", "circle", "arrow", "sketch", "doodle",
        "나가", "나와", "이전", "이전화면", "돌아가", "바탕화면", "종료", "꺼줘", "메인", "처음",
        "좋아요", "리포스트", "공유", "팔로우", "구독", "결제", "구매", "주문", "전화", "신고", "차단"
    )

    /** 짧은 긍정/맞장구 — 이전 턴의 프로파일과 잠금 상태를 그대로 유지한다. */
    val PURE_ACKS: Set<String> = setOf(
        "어", "응", "아", "네", "예", "그래", "그래그래", "맞아", "맞아요", "좋아", "오케이", "오케이요",
        "ok", "okay", "yes", "yeah", "yep", "uh", "um", "음", "흠", "응응", "어어"
    )

    fun isPureAck(text: String): Boolean {
        val n = normalize(text).trimEnd('.', '!', '?', '~')
        if (n.isEmpty()) return true
        return n in PURE_ACKS
    }

    // ------------------------------------------------------------------ 이어가기·재개 발화 (code 57)

    /**
     * v1.2.8-test (code 57): 짧은 이어가기·재개·확인·재촉 표현의 낱말 조각.
     * 공백을 지운 발화 전체가 이 조각들로만 나뉘면(새 대상·새 동작 요청이 없으면) 이전 턴의
     * 의도와 부작용 허용(SHARE·SEND·SEARCH …)을 그대로 상속한다.
     * 예: "계속해", "하던 거 다시 해", "다시말해봐", "응 해", "그거 해", "keep going", "do it again".
     */
    private val CONTINUATION_TOKENS: Set<String> = setOf(
        "계속", "계속해", "계속해줘", "계속해봐", "이어", "이어서", "이어해", "이어해줘", "이어가", "이어가줘",
        "하던", "거", "것", "다시", "한번", "한번더", "다시한번", "해", "해줘", "해봐", "해라",
        "마저", "그거", "그것", "진행", "진행해", "진행해줘", "진행해봐", "빨리", "얼른",
        "말해", "말해봐", "말해줘", "응", "어", "그래", "네", "예", "맞아", "좋아", "고고", "어서",
        "continue", "keep", "going", "go", "ahead", "do", "it", "resume", "retry", "again", "on", "proceed", "please"
    )

    /** 이것만으로는 이어가기라고 보지 않는 채움말(예: 맨 단독 "거"). */
    private val CONTINUATION_FILLERS: Set<String> = setOf("거", "것", "on", "please")

    private const val MAX_CONTINUATION_CHARS = 30

    /**
     * v1.2.8-test (code 57): 짧은 이어가기·재개·확인·재촉 발화인가.
     *  - "계속해", "계속", "이어서", "이어해", "하던 거", "하던거", "다시해", "다시 해", "다시말해봐", "다시 말해봐",
     *    "마저 해", "그거 해", "그거", "진행해", "응", "어", "그래", "네", "해", "해줘", "빨리",
     *    "continue", "keep going", "go ahead", "do it", "resume", "retry", "again" 등.
     *  - 새 대상·새 동작이 들어 있으면("다시 공유해줘", "인스타 열어", "지금 몇 시야?") false.
     */
    fun isContinuationRequest(text: String): Boolean {
        val n = normalize(text).trimEnd('.', '!', '?', '~', ',')
        if (n.isEmpty()) return true
        if (n in PURE_ACKS) return true
        val compact = n.replace(" ", "")
        if (compact.isEmpty() || compact.length > MAX_CONTINUATION_CHARS) return false
        val size = compact.length
        val canEnd = BooleanArray(size + 1)
        val hasReal = BooleanArray(size + 1)
        canEnd[size] = true
        for (i in size - 1 downTo 0) {
            for (j in i + 1..minOf(size, i + 12)) {
                val tok = compact.substring(i, j)
                if (tok in CONTINUATION_TOKENS && canEnd[j]) {
                    canEnd[i] = true
                    if (tok !in CONTINUATION_FILLERS || hasReal[j]) hasReal[i] = true
                }
            }
        }
        return canEnd[0] && hasReal[0]
    }

    // ------------------------------------------------------------------ 부작용 카테고리 정의

    private data class SideEffectSpec(
        val effect: SideEffect,
        val labelKeys: List<String> = emptyList(),
        val idTokens: List<String> = emptyList(),
        val iconHints: List<String> = emptyList(),
        val userCues: List<String>
    )

    /**
     * 분류 우선순위(앞이 먼저). 사용자 허용 키워드([userCues])는 카테고리별로 따로 둔다 —
     * "좋아요 눌러"가 리포스트·공유까지 허용하면 안 된다.
     */
    private val SIDE_EFFECT_SPECS: List<SideEffectSpec> = listOf(
        SideEffectSpec(
            SideEffect.DELETE,
            labelKeys = listOf("삭제", "지우기", "지워", "제거", "없애", "delete", "remove", "erase", "trash", "discard"),
            idTokens = listOf("delete", "remove", "trash", "erase", "discard"),
            iconHints = listOf("delete"),
            userCues = listOf("삭제", "지워", "지우", "제거", "없애", "delete", "remove", "erase", "trash", "discard")
        ),
        SideEffectSpec(
            SideEffect.BLOCK_REPORT,
            labelKeys = listOf("차단", "신고", "숨기기", "관심없음", "관심 없음", "block", "report", "mute"),
            idTokens = listOf("block", "report", "mute"),
            iconHints = listOf("block", "report"),
            userCues = listOf("차단", "신고", "숨기", "관심없음", "관심 없음", "block", "report", "mute")
        ),
        SideEffectSpec(
            SideEffect.PURCHASE,
            labelKeys = listOf("구매", "결제", "주문", "구입", "buy", "purchase", "pay", "order", "checkout"),
            idTokens = listOf("checkout", "purchase", "buy"),
            iconHints = emptyList(),
            userCues = listOf("구매", "결제", "주문", "구입", "사줘", "사 줘", "사자", "buy", "purchase", "pay", "order", "checkout")
        ),
        SideEffectSpec(
            SideEffect.CALL,
            labelKeys = listOf("전화", "통화", "call", "dial"),
            idTokens = listOf("dial"),
            iconHints = listOf("call"),
            userCues = listOf("전화", "통화", "call", "dial", "영상통화")
        ),
        SideEffectSpec(
            SideEffect.REPOST,
            labelKeys = listOf("리포스트", "재게시", "repost", "retweet", "reblog"),
            idTokens = listOf("repost", "reblog", "retweet"),
            iconHints = listOf("repost"),
            userCues = listOf("리포스트", "재게시", "repost", "retweet", "reblog", "인용")
        ),
        SideEffectSpec(
            SideEffect.SHARE,
            labelKeys = listOf("공유", "공유하기", "퍼가", "share", "forward"),
            idTokens = listOf("share", "forward"),
            iconHints = listOf("share"),
            userCues = listOf("공유", "퍼가", "share", "forward")
        ),
        SideEffectSpec(
            SideEffect.LIKE,
            labelKeys = listOf("좋아요", "하트", "추천", "like", "heart", "favorite", "favourite"),
            idTokens = listOf("like", "heart", "favorite", "favourite"),
            iconHints = listOf("like"),
            userCues = listOf("좋아요", "하트", "추천", "like", "heart", "favorite", "favourite")
        ),
        SideEffectSpec(
            SideEffect.FOLLOW,
            labelKeys = listOf("팔로우", "친구추가", "친구 추가", "구독", "follow", "subscribe"),
            idTokens = listOf("follow", "subscribe"),
            iconHints = listOf("follow"),
            userCues = listOf("팔로우", "친구추가", "친구 추가", "구독", "follow", "subscribe")
        ),
        SideEffectSpec(
            SideEffect.SAVE,
            labelKeys = listOf("저장", "북마크", "보관", "save", "bookmark"),
            idTokens = listOf("save", "bookmark"),
            iconHints = listOf("save"),
            userCues = listOf("저장", "북마크", "보관", "save", "bookmark")
        ),
        SideEffectSpec(
            SideEffect.SEARCH,
            labelKeys = listOf("검색", "찾기", "search"),
            idTokens = listOf("search"),
            iconHints = listOf("search"),
            userCues = listOf("검색", "찾아", "찾기", "search", "find")
        ),
        SideEffectSpec(
            SideEffect.SEND,
            labelKeys = listOf(
                "보내기", "전송", "전송하기", "발송", "보냄", "게시", "게시하기", "등록", "올리기", "제출",
                "답글", "댓글 달", "댓글달", "댓글 쓰", "댓글쓰", "답장",
                "send", "submit", "reply", "post"
            ),
            idTokens = listOf("send", "submit"),
            iconHints = listOf("send"),
            userCues = listOf(
                "보내", "전송", "발송", "send", "submit", "게시", "올려", "등록", "제출", "답장",
                "댓글 달", "댓글달", "댓글 쓰", "댓글쓰", "답글 달", "답글달", "문자해", "카톡해",
                "메시지해", "디엠해", "메일", "답해"
            )
        )
    )

    /**
     * v1.2.8-test (code 54): DM·메시지함 "입구" 라벨. 이런 버튼은 메시지를 보내는(SEND) 버튼이 아니라
     * 메시지 화면으로 들어가는 탐색 버튼이라 부작용으로 보지 않는다(인스타 상단 DM 아이콘의 접근성 라벨이
     * "메시지 보내기"·"Send message"·"새 메시지" 인 경우가 있어서).
     */
    private val NAV_ENTRY_LABELS: Set<String> = setOf(
        "메시지 보내기", "메시지보내기", "새 메시지", "새메시지", "메시지함", "대화창", "대화방",
        "send message", "new message", "direct message", "direct messages", "new chat", "messages"
    )

    /**
     * 타깃 요소가 어떤 부작용 카테고리인지 판정한다(없으면 null).
     * v1.2.7-test (code 52): 대상 버튼 **자신의** 라벨·설명·res_id·icon_hint 만 본다(zone·row_context 미사용).
     * v1.2.8-test (code 54): 종이비행기(paperplane) 아이콘은 res_id 에 send/submit 이 있을 때만 전송(SEND)로 본다.
     *  상단 DM 입구인 종이비행기 아이콘을 부작용 버튼으로 오인해 차단하던 문제를 고친다.
     */
    fun classifyTarget(target: Target): SideEffect? {
        val labels = listOf(target.label, target.desc).map { normalize(it) }.filter { it.isNotEmpty() }
        if (labels.any { it in NAV_ENTRY_LABELS }) return null
        val tokens = UiReadPolicy.idTokens(target.resId)
        val hint = normalize(target.iconHint)
        val idKind = UiReadPolicy.idActionKind(target.resId)
        for (spec in SIDE_EFFECT_SPECS) {
            // icon_hint 가 "send" 여도 res_id 에 send/submit 토큰이 없으면(예: paperplane 별칭만) 전송으로 단정하지 않는다.
            val hintAllowed = !(spec.effect == SideEffect.SEND && idKind != "send")
            if (hintAllowed && hint.isNotEmpty() && spec.iconHints.any { it == hint }) return spec.effect
            if (tokens.any { tok -> spec.idTokens.any { k -> tok == k } }) return spec.effect
            for (label in labels) {
                if (label.length > MAX_SIDE_EFFECT_LABEL_CHARS) continue
                for (k in spec.labelKeys) {
                    val kk = normalize(k)
                    if (kk.isEmpty()) continue
                    if (label == kk || label.startsWith(kk) || label.endsWith(kk) ||
                        (label.contains(kk) && label.length <= kk.length + 12)
                    ) {
                        return spec.effect
                    }
                }
            }
        }
        return null
    }

    private fun allowedSideEffectsOf(text: String): Set<SideEffect> {
        val out = LinkedHashSet<SideEffect>()
        for (spec in SIDE_EFFECT_SPECS) {
            if (hasAny(text, spec.userCues)) out.add(spec.effect)
        }
        return out
    }

    /** v1.2.9-test (code 64): 이 발화가 언급한 부작용 카테고리(확인 답변 판정용). */
    fun sideEffectsMentioned(text: String): Set<SideEffect> =
        allowedSideEffectsOf(normalize(UtteranceNormalizer.normalize(text)))

    // ------------------------------------------------------------------ 의도 분석

    fun analyze(utterance: String): Profile {
        // v1.2.9-test (code 64): 흔한 음성 오인식("다엠"→"디엠", "눌러조"→"눌러줘" …)을 정책 입력 직전에만 보정한다.
        val raw = UtteranceNormalizer.normalize(utterance.trim())
        val norm = normalize(raw)
        val sideEffects = allowedSideEffectsOf(norm)
        if (norm.isEmpty()) {
            return Profile(raw = raw, normalized = "", intent = Intent.BROAD_EXECUTION, empty = true, allowedSideEffects = emptySet())
        }
        // v1.2.9-test (code 64): 관찰/실행 경계 정교화.
        //  - 강한 조작 동사(눌러·열어·스크롤·입력·뒤로·그려…)가 없으면 질문·존재 확인("결제 버튼 있어?", "삭제 메뉴 보여?",
        //    "이거 삭제해도 돼?")은 OBSERVE_ONLY — 부작용 명사가 들어 있어도 부작용 허용을 열지 않는다.
        //  - 명령형 끝맺음("공유해줘?", "눌러줘?")은 "?"가 붙어도 질문으로 보지 않는다.
        //  - 명시적 관찰 큐("설명해줘", "알려줘")는 그대로 관찰이다.
        val observeCue = hasAny(norm, OBSERVE_CUES)
        val imperativeTail = endsWithAnyCompact(norm, IMPERATIVE_TAILS)
        val questionMark = norm.endsWith("?") && !imperativeTail
        val questionTail = endsWithAnyCompact(norm, QUESTION_TAILS)
        val hasObserve = observeCue || questionMark || questionTail
        val hasStrongAction = hasAny(norm, STRONG_VERB_CUES)
        if (hasObserve && !hasStrongAction) {
            return Profile(
                raw = raw, normalized = norm, intent = Intent.OBSERVE_ONLY, empty = false, observeOnly = true,
                allowsTap = false, allowsScroll = false, allowsSwipe = false, allowsOpenApp = false,
                allowsBack = false, allowsHome = false, allowsInput = false, allowsDraw = false,
                // v1.2.9-test (code 64): 질문문 안의 부작용 낱말은 허용을 열지 않는다.
                allowedSideEffects = emptySet()
            )
        }
        val hasAction = hasAny(norm, ACTION_CUES)

        val tapCue = hasAny(norm, TAP_CUES)
        val openCue = hasAny(norm, OPEN_CUES)
        val scrollCue = hasAny(norm, SCROLL_CUES)
        val backCue = hasAny(norm, BACK_CUES)
        val homeCue = hasAny(norm, HOME_CUES)
        val closeCue = hasAny(norm, CLOSE_CUES)
        // v1.2.8-test (code 62): 그리기 큐를 먼저 판정한다 — "동그라미 쳐줘" 의 "쳐줘" 는 타자가 아니라 그리기다.
        val drawPhraseCue = hasAny(norm, DRAW_PHRASE_CUES)
        val drawCue = drawPhraseCue || hasAny(norm, DRAW_CUES)
        val inputCue = hasAny(norm, INPUT_CUES) && !(drawCue && !hasAny(norm, STRICT_INPUT_CUES))

        val kindTapOpen = tapCue || openCue
        val kindNav = backCue || homeCue || closeCue
        val kinds = listOf(kindTapOpen, scrollCue, inputCue, kindNav, drawCue).count { it }

        if (kinds == 0) {
            // 동사가 없거나(예: "설정에서 와이파이") 복합·모호 → 넓게 허용하되 부작용 게이트·예산·스톨은 그대로 적용.
            return Profile(
                raw = raw, normalized = norm, intent = Intent.BROAD_EXECUTION, empty = false,
                allowedSideEffects = sideEffects
            )
        }
        if (kinds >= 2) {
            return Profile(
                raw = raw, normalized = norm, intent = Intent.BROAD_EXECUTION, empty = false,
                allowedSideEffects = sideEffects
            )
        }
        return when {
            // v1.2.8-test (code 54): "OO 열어/눌러/들어가" 목표 탐색에서는 같은 화면 재확인과 정상 경로의
            // 스크롤·뒤로 1회를 허용한다(상단바가 접혔거나 상세 화면에서 DM 아이콘을 찾지 못해 멈추던 문제).
            // 무진전 2회 스톨 잠금·턴 예산·부작용 게이트·스와이프 금지는 그대로 유지된다.
            kindTapOpen -> Profile(
                raw = raw, normalized = norm, intent = Intent.TAP_TARGET, empty = false,
                allowsTap = true, allowsScroll = true, allowsSwipe = false,
                allowsOpenApp = openCue, allowsBack = true, allowsHome = false,
                allowsInput = false, allowsDraw = false,
                allowedSideEffects = sideEffects
            )
            // v1.2.8-test (code 59): 스크롤·입력·그리기 턴에서도 기본 화면 이동(뒤로)은 막지 않는다.
            scrollCue -> Profile(
                raw = raw, normalized = norm, intent = Intent.NAVIGATE_SCROLL, empty = false,
                allowsTap = false, allowsScroll = true, allowsSwipe = true,
                allowsOpenApp = false, allowsBack = true, allowsHome = false,
                allowsInput = false, allowsDraw = false,
                allowedSideEffects = sideEffects
            )
            // v1.2.8-test (code 54): "찾아/검색" 으로 화면 밖 대상을 찾을 때도 정상 경로 스크롤 1회를 허용한다.
            inputCue -> Profile(
                raw = raw, normalized = norm, intent = Intent.INPUT_TEXT, empty = false,
                allowsTap = true, allowsScroll = true, allowsSwipe = false,
                allowsOpenApp = false, allowsBack = true, allowsHome = false,
                allowsInput = true, allowsDraw = false,
                allowedSideEffects = sideEffects
            )
            // v1.2.8-test (code 59): 나가기·닫기·종료·홈·바탕화면·메인·처음·이전 같은 발화는
            // 뒤로(press_back)와 홈(press_home) 모두 허용한다 — 기본 화면 이동은 부작용이 아니다.
            kindNav -> Profile(
                raw = raw, normalized = norm, intent = Intent.SYSTEM_NAV, empty = false,
                allowsTap = closeCue, allowsScroll = false, allowsSwipe = false,
                allowsOpenApp = false, allowsBack = true, allowsHome = homeCue || closeCue,
                allowsInput = false, allowsDraw = false,
                allowedSideEffects = sideEffects
            )
            else -> Profile(
                raw = raw, normalized = norm, intent = Intent.DRAW, empty = false,
                allowsTap = false, allowsScroll = false, allowsSwipe = false,
                allowsOpenApp = false, allowsBack = true, allowsHome = false,
                allowsInput = false, allowsDraw = true,
                allowedSideEffects = sideEffects
            )
        }
    }

    // ------------------------------------------------------------------ 도구 범위 판정

    val ACTION_TOOLS: Set<String> = linkedSetOf(
        "tap", "tap_id", "tap_text", "swipe", "scroll", "press_back", "press_home",
        "open_app", "input_text", "draw_path", "draw_shape", "execute_actions"
    )

    fun isActionTool(tool: String): Boolean = CommandDeduplicator.canonicalToolName(tool) in ACTION_TOOLS

    /** 열려는 앱 이름/패키지가 사용자 발화에 언급됐는지(예: "인스타에서 디엠 눌러" → open_app("인스타그램") 허용). */
    fun mentionsApp(normalizedUtterance: String, args: ToolIntentArgs?): Boolean {
        if (args == null) return false
        val c = compact(normalizedUtterance)
        if (c.isEmpty()) return false
        val candidates = ArrayList<String>()
        candidates.add(args.appName)
        val parts = args.packageName.lowercase().split('.', '_', '-', ' ')
        for (p in parts) {
            if (p.length >= 3 && p !in setOf("com", "org", "net", "android", "app", "co", "kr", "mobile")) {
                candidates.add(p)
            }
        }
        for (raw in candidates) {
            val n = compact(raw)
            if (n.length < 2) continue
            if (c.contains(n)) return true
            val stem = n.take(3)
            if (stem.length >= 2 && c.contains(stem)) return true
            // v1.2.9-test (code 65): 한영 별칭 양방향 매칭 — open_app(app_name="Instagram", package_name="com.instagram.android")
            //  호출이 한국어 발화("인스타 디엠 눌러")와도 같은 앱으로 인식되게 한다(예전에는 영문 인자 ↔ 한글 발화가
            //  접두 3글자 매칭에서 실패해 TAP_TARGET 발화의 open_app 이 차단됐다).
            val group = aliasGroupOf(n) ?: aliasGroupOf(compact(raw).take(5))
            if (group != null && group.any { alias -> compact(alias).isNotEmpty() && c.contains(compact(alias)) }) return true
        }
        return false
    }

    /**
     * v1.2.9-test (code 65): 같은 앱을 가리키는 한글·영문·줄임말 별칭 묶음.
     * 발화-인자 간 언어가 달라도 같은 앱이면 mentionsApp 이 true 가 되게 한다.
     */
    val APP_ALIAS_GROUPS: List<List<String>> = listOf(
        listOf("인스타그램", "인스타", "instagram", "insta"),
        listOf("카카오톡", "카톡", "kakaotalk", "kakao"),
        listOf("유튜브", "유튭", "youtube"),
        listOf("유튜브뮤직", "유튜브 뮤직", "youtubemusic"),
        listOf("배달의민족", "배민", "baemin", "baedal"),
        listOf("당근마켓", "당근", "karrot"),
        listOf("쿠팡", "coupang"),
        listOf("토스", "toss"),
        listOf("네이버", "naver"),
        listOf("디스코드", "디코", "discord"),
        listOf("크롬", "chrome"),
        listOf("지메일", "gmail"),
        listOf("틱톡", "tiktok"),
        listOf("넷플릭스", "netflix"),
        listOf("카카오맵", "kakaomap"),
        listOf("티맵", "tmap"),
        listOf("플레이스토어", "playstore", "play store"),
        listOf("설정", "settings"),
        listOf("카메라", "camera"),
        listOf("갤러리", "gallery"),
        listOf("계산기", "calculator"),
        listOf("시계", "clock"),
        listOf("메시지", "messages", "messaging"),
        listOf("전화", "phone", "dialer"),
        listOf("캘린더", "calendar"),
        listOf("듀오링고", "duolingo"),
        listOf("CGV", "씨지브이"),
        listOf("메가박스", "megabox"),
        listOf("롯데시네마", "lottecinema", "lotte"),
        listOf("스포티파이", "spotify"),
        listOf("멜론", "melon"),
        listOf("카카오뱅크", "kakaobank"),
        listOf("카카오페이", "kakaopay"),
        listOf("네이버지도", "navermap"),
        listOf("구글", "google"),
        listOf("드라이브", "drive"),
        listOf("지도", "maps"),
        listOf("문서", "docs"),
        listOf("포토", "photos"),
        listOf("파일", "files"),
        listOf("노트", "notes"),
        listOf("카카오스토리", "kakaostory"),
        listOf("디시", "디시인사이드", "dcinside"),
        listOf("스레드", "threads"),
        listOf("페북", "페이스북", "facebook")
    )

    /** 인자 조각(compact)이 어떤 별칭 묶음에 속하는지 찾는다. 정확 일치 또는 4자 이상 접두 일치. */
    private fun aliasGroupOf(token: String): List<String>? {
        if (token.length < 2) return null
        return APP_ALIAS_GROUPS.firstOrNull { g ->
            g.any { a ->
                val ca = compact(a)
                ca == token ||
                    (token.length >= 4 && ca.startsWith(token)) ||
                    (ca.length >= 3 && token.startsWith(ca))
            }
        }
    }

    /** "인스타에서…"처럼 앱 맥락이 있는 발화인가(패키지명만으로 open_app 할 때의 보조 허용). */
    fun hasAppContext(normalizedUtterance: String): Boolean {
        val c = compact(normalizedUtterance)
        val n = normalize(normalizedUtterance)
        return c.contains("에서") || c.contains("어플") || c.contains("앱") || c.contains("app") || n.contains(" in ")
    }

    /**
     * 도구 호출이 이번 사용자 요청의 범위를 벗어나는지 판정한다(도구 이름만으로 판정 가능한 것).
     * null 이면 통과.
     */
    fun violationForTool(profile: Profile, tool: String, args: ToolIntentArgs?): Block? {
        if (profile.empty) return null
        val name = CommandDeduplicator.canonicalToolName(tool)
        if (profile.observeOnly && name in ACTION_TOOLS) {
            return Block(
                reasonCode = REASON_OBSERVE_ONLY,
                message = "질문·관찰 요청이라 조작하지 않았어요. 최신 화면·ui_elements를 읽어 답하거나 highlight_screen만 쓰세요.",
                nextAction = NEXT_ANSWER_ONLY,
                stopTurn = true,
                nextStepHint = "This was a question/observation request. Do NOT tap, swipe, scroll, or open apps. Answer from the visible screen/ui_elements only (highlight_screen is allowed)."
            )
        }
        return when (name) {
            "tap", "tap_id", "tap_text" -> if (!profile.allowsTap) outOfScope("탭", NEXT_FIND_TARGET) else null
            "swipe" -> if (!profile.allowsSwipe) outOfScope("스와이프", NEXT_FIND_TARGET) else null
            "scroll" -> if (!profile.allowsScroll) outOfScope("스크롤", NEXT_FIND_TARGET) else null
            "input_text" -> {
                if (!profile.allowsInput) outOfScope("입력", NEXT_FIND_TARGET)
                else if (args?.submit == true &&
                    SideEffect.SEND !in profile.allowedSideEffects &&
                    SideEffect.SEARCH !in profile.allowedSideEffects
                ) {
                    Block(
                        reasonCode = REASON_SUBMIT,
                        message = "전송/검색을 요청하지 않았어요 — 입력만 되게 submit=false로 호출하세요.",
                        nextAction = NEXT_USE_SUBMIT_FALSE,
                        stopTurn = false,
                        nextStepHint = "The user did not ask to send or submit. Call input_text with submit=false (type only) and do not tap any Send/Search button unless the user asked."
                    )
                } else null
            }
            "open_app" -> if (!profile.allowsOpenApp && !mentionsApp(profile.normalized, args) &&
                !hasAppContext(profile.normalized)
            ) {
                outOfScope("앱 열기", NEXT_FIND_TARGET)
            } else null
            "press_back" -> if (!profile.allowsBack) outOfScope("뒤로 가기", NEXT_FIND_TARGET) else null
            "press_home" -> if (!profile.allowsHome) outOfScope("홈 이동", NEXT_FIND_TARGET) else null
            "draw_path", "draw_shape" -> if (!profile.allowsDraw) outOfScope("그리기", NEXT_FIND_TARGET) else null
            else -> null
        }
    }

    private fun outOfScope(what: String, nextAction: String): Block = Block(
        reasonCode = REASON_OUT_OF_SCOPE,
        message = "이번 요청 범위 밖이라 ${what}을(를) 실행하지 않았어요. 요청한 대상만 찾고, 없으면 멈추고 짧게 알려 주세요.",
        nextAction = nextAction,
        stopTurn = false,
        // v1.2.8-test (code 59): "홈 화면으로 못 가게 돼 있어요" 같은 로봇 거부문을 그대로 읊지 않게 한다.
        nextStepHint = "This action is outside what the user asked for. Do not improvise swipes, taps, Back/Home, or app switches. Look at the latest ui_elements for the requested target; if it is not there, stop and tell the user naturally in one short sentence that you could not find it — never repeat internal restriction wording such as 'not allowed to go home'."
    )

    /**
     * 탭 대상 하나에 대한 최종 검사(발화 문자열 버전) — 테스트·편의용.
     * 서비스는 이미 계산된 [Profile] 을 넘기는 오버로드를 쓴다(이어가기 턴의 상속된 허용 집합 유지).
     */
    fun evaluateTargetTap(utterance: String, target: Target): Block? = evaluateTargetTap(analyze(utterance), target)

    /**
     * 탭 대상 하나에 대한 최종 검사(부작용 카테고리 + 관찰 전용 + 탭 범위).
     * 서비스에서 탭 제스처/ACTION_CLICK 직전에 호출한다. null 이면 통과.
     */
    fun evaluateTargetTap(profile: Profile, target: Target): Block? {
        if (profile.empty) return null
        if (profile.observeOnly) {
            return Block(
                reasonCode = REASON_OBSERVE_ONLY,
                message = "질문·관찰 요청이라 누르지 않았어요. 화면 정보로 답하거나 highlight_screen만 쓰세요.",
                nextAction = NEXT_ANSWER_ONLY,
                stopTurn = true,
                nextStepHint = "This was a question/observation request. Do NOT tap. Answer from the visible screen/ui_elements (highlight_screen is allowed).",
                blockedTarget = target.label
            )
        }
        if (!profile.allowsTap) {
            return outOfScope("탭", NEXT_FIND_TARGET).copy(blockedTarget = target.label)
        }
        val cat = classifyTarget(target) ?: return null
        if (cat in profile.allowedSideEffects) return null
        val name = target.label.ifBlank { target.resId.ifBlank { target.iconHint } }.take(60)
        return Block(
            reasonCode = REASON_SIDE_EFFECT,
            message = ToolResultPolicy.sideEffectConfirmMessage(name, cat.id),
            nextAction = NEXT_STOP_REPORT,
            stopTurn = true,
            nextStepHint = ToolResultPolicy.sideEffectConfirmHint(name, cat.id) + if (cat in PendingConfirmationPolicy.HIGH_RISK) {
                " HIGH-RISK ($name): after you ask, a bare \"어/응\" is NOT enough. The user's next turn is accepted only if they name the action " +
                    "(e.g. 결제해 / 삭제해 / 차단해 / 전화해) or the target + a verb (e.g. $name 눌러). If they only say a short yes, ask them once to say the action word."
            } else {
                " When the user answers \"어/응/눌러\", call this same tap again right away — the confirmation unlocks it once."
            },
            blockedTarget = name,
            category = cat.id
        )
    }

    // ------------------------------------------------------------------ 차단 응답 문구

    fun budgetBlock(): Block = Block(
        reasonCode = REASON_BUDGET,
        message = "이번 요청에서 이미 ${MAX_ACTIONS_PER_TURN}번 동작해서 더 이상 조작하지 않아요. 지금까지의 결과를 사용자에게 정직하게 말하세요.",
        nextAction = NEXT_STOP_REPORT,
        stopTurn = true,
        nextStepHint = "Turn action budget ($MAX_ACTIONS_PER_TURN actions) is exhausted for this user request. STOP calling action tools. Tell the user honestly what is done so far and what is not; ask them how to continue."
    )

    fun stallBlock(): Block = Block(
        reasonCode = REASON_STALL,
        message = "최근 ${MAX_NO_PROGRESS_STREAK}번 연속으로 화면이 바뀌지 않아 조작을 멈췄어요. 다른 버튼을 찍지 말고 사용자에게 실제 상태를 말하세요.",
        nextAction = NEXT_STOP_REPORT,
        stopTurn = true,
        nextStepHint = "No screen progress after $MAX_NO_PROGRESS_STREAK consecutive actions. STOP acting. Do not tap other buttons or swipe. Tell the user honestly that the screen did not respond and what they can try."
    )

    fun lockedBlock(): Block = Block(
        reasonCode = REASON_LOCKED,
        message = "이번 요청의 조작은 이미 멈췄어요(잠금). 화면 정보만 읽고 사용자에게 상태를 보고하세요.",
        nextAction = NEXT_STOP_REPORT,
        stopTurn = true,
        nextStepHint = "This turn's action tools are locked after a stop/budget/stall/scope block. Do NOT call action tools again in this turn. Reply to the user with the actual state and ask how to proceed."
    )

    fun repeatedBlockedBlock(messageSuffix: String): Block = Block(
        reasonCode = REASON_BLOCKED_STREAK,
        message = "범위 밖 동작이 반복돼 이번 요청의 조작을 멈췄어요. $messageSuffix",
        nextAction = NEXT_STOP_REPORT,
        stopTurn = true,
        nextStepHint = "Blocked actions repeated $MAX_BLOCKED_ATTEMPTS times in this turn, so action tools are locked. STOP and report to the user honestly."
    )
}

/**
 * v1.2.7-test (code 51): 한 사용자 턴의 상태(발화·의도·행동 수·무진전 연속·차단 연속·잠금)를 추적하는
 * 순수 Kotlin 트래커. ToolExecutor 가 toolCall 진입과 결과 처리에서 호출한다.
 */
class ActionScopeTracker(
    private val maxActionsPerTurn: Int = ActionScopeGuard.MAX_ACTIONS_PER_TURN,
    private val maxNoProgressStreak: Int = ActionScopeGuard.MAX_NO_PROGRESS_STREAK,
    private val maxBlockedAttempts: Int = ActionScopeGuard.MAX_BLOCKED_ATTEMPTS,
    /** v1.2.9-test (code 64): 확인 대기 TTL 판정용 시계(테스트에서 주입). */
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    private var utterance: String = ""
    private var profile: ActionScopeGuard.Profile = ActionScopeGuard.analyze("")
    private var actionsUsed: Int = 0
    private var noProgressStreak: Int = 0
    private var blockedStreak: Int = 0
    private var locked: Boolean = false
    private var inheritedProfile: Boolean = false
    /** v1.2.8-test (code 57): 이어가기·맞장구로도 유지되는 마지막 실제 사용자 목표(재연결 컨텍스트용). */
    private var lastGoal: String = ""
    /** 새 턴의 첫 조각이 "어/응" 같은 맞장구였는지 — 다음 조각에서 진짜 요청이 이어지면 새 턴으로 초기화한다. */
    private var ackInherited: Boolean = false
    /** v1.2.9-test (code 64): 부작용 차단 뒤 대기 중인 확인 요청(단일 슬롯, TTL 20초). */
    private var pendingConfirmation: PendingConfirmationPolicy.Pending? = null
    /** v1.2.9-test (code 64): 확인으로 1회 허용된 카테고리(그 턴 동안만 유지). */
    private var confirmedGrant: ActionScopeGuard.SideEffect? = null
    private var turnCounter: Long = 0L

    /**
     * 새 사용자 턴.
     *  - 짧은 맞장구("어/응/네")는 이전 프로파일·잠금을 그대로 유지한다.
     *  - "계속해/하던 거 다시 해/다시말해봐/응 해/그거 해" 같은 이어가기·재개 발화는 새 턴 카운터·잠금은 풀되
     *    이전 턴의 의도(intent·allows*)와 부작용 허용(allowedSideEffects)을 그대로 상속한다(v1.2.8-test code 57).
     */
    @Synchronized
    fun onNewTurn(text: String, repeatAllowed: Boolean = false) {
        val t = text.trim()
        turnCounter += 1L
        // v1.2.9-test (code 64): 부작용 차단 뒤의 확인 질문("정말 누를까요? 한 번만 말해 주세요.")에 대한 답을
        //  기존 "맞장구=잠금 유지" 규칙보다 먼저 판정한다.
        val pending = pendingConfirmation
        if (pending != null) {
            val decision = PendingConfirmationPolicy.evaluate(pending, t, clock())
            when (decision.outcome) {
                PendingConfirmationPolicy.Outcome.CONFIRMED -> {
                    pendingConfirmation = null
                    val grant = decision.grantedEffect
                    confirmedGrant = grant
                    utterance = t
                    actionsUsed = 0
                    noProgressStreak = 0
                    blockedStreak = 0
                    locked = false
                    val effects = if (grant != null) profile.allowedSideEffects + grant else profile.allowedSideEffects
                    profile = profile.copy(
                        raw = t,
                        normalized = ActionScopeGuard.normalize(t),
                        allowedSideEffects = effects
                    )
                    inheritedProfile = true
                    ackInherited = false
                    return
                }
                PendingConfirmationPolicy.Outcome.KEPT_PENDING -> {
                    // 고위험 카테고리에 1음절 맞장구만 — 잠금과 대기를 그대로 둔다.
                    return
                }
                PendingConfirmationPolicy.Outcome.DENIED -> {
                    pendingConfirmation = null
                    confirmedGrant = null
                }
                PendingConfirmationPolicy.Outcome.NONE -> {
                    pendingConfirmation = null
                    confirmedGrant = null
                }
            }
        } else {
            confirmedGrant = null
        }
        if (ActionScopeGuard.isPureAck(t)) {
            ackInherited = true
            return
        }
        ackInherited = false
        utterance = t
        actionsUsed = 0
        noProgressStreak = 0
        blockedStreak = 0
        locked = false
        val prev = profile
        val p = ActionScopeGuard.analyze(t)
        val continuation = ActionScopeGuard.isContinuationRequest(t)
        val inheritWhole = !prev.empty && continuation
        val keepEffects = !prev.empty && repeatAllowed && p.allowedSideEffects.isEmpty() && prev.allowedSideEffects.isNotEmpty()
        profile = when {
            inheritWhole -> prev.copy(raw = t, normalized = ActionScopeGuard.normalize(t))
            keepEffects -> p.copy(allowedSideEffects = prev.allowedSideEffects)
            else -> p
        }
        inheritedProfile = inheritWhole || keepEffects
        if (!inheritWhole && !keepEffects) lastGoal = t
    }

    /** 같은 턴의 자막이 누적될 때마다 전체 발화로 프로파일을 갱신한다(카운터·잠금은 유지). */
    @Synchronized
    fun onUtterance(text: String) {
        val t = text.trim()
        if (t.isEmpty() || ActionScopeGuard.isPureAck(t)) return
        utterance = t
        if (ackInherited) {
            // 첫 조각이 "어"였고 뒤이어 실제 요청이 이어졌다 — 이전 턴 잠금이 새 요청을 막지 않게 초기화.
            ackInherited = false
            actionsUsed = 0
            noProgressStreak = 0
            blockedStreak = 0
            locked = false
            inheritedProfile = false
        }
        if (inheritedProfile && ActionScopeGuard.isContinuationRequest(t)) {
            // 아직 이어가기·재개 발화가 누적 중 — 상속한 이전 프로파일을 유지한다(raw/normalized만 갱신).
            profile = profile.copy(raw = t, normalized = ActionScopeGuard.normalize(t))
            confirmedGrant?.let { g ->
                if (g !in profile.allowedSideEffects) {
                    profile = profile.copy(allowedSideEffects = profile.allowedSideEffects + g)
                }
            }
            return
        }
        // 발화가 실제 새 요청으로 자랐으니 새로 분석한다(이전 턴의 허용을 덮어쓴다).
        // 단 확인으로 1회 허용된 카테고리는 이 턴이 이어지는 동안 유지한다("어" → "어 눌러" 분할 전사).
        profile = ActionScopeGuard.analyze(t)
        confirmedGrant?.let { g ->
            if (g !in profile.allowedSideEffects) {
                profile = profile.copy(allowedSideEffects = profile.allowedSideEffects + g)
            }
        }
        inheritedProfile = false
        lastGoal = t
    }

    @Synchronized fun currentUtterance(): String = utterance
    @Synchronized fun currentGoal(): String = lastGoal
    @Synchronized fun currentProfile(): ActionScopeGuard.Profile = profile
    @Synchronized fun isLocked(): Boolean = locked
    @Synchronized fun actionsUsed(): Int = actionsUsed
    @Synchronized fun noProgressStreakValue(): Int = noProgressStreak
    @Synchronized fun blockedStreakValue(): Int = blockedStreak

    /** v1.2.9-test (code 64): 대기 중인 확인 요청(없으면 null) — 진단·테스트용. */
    @Synchronized fun pendingConfirmationValue(): PendingConfirmationPolicy.Pending? = pendingConfirmation

    @Synchronized
    fun reset() {
        utterance = ""
        profile = ActionScopeGuard.analyze("")
        actionsUsed = 0
        noProgressStreak = 0
        blockedStreak = 0
        locked = false
        inheritedProfile = false
        ackInherited = false
        lastGoal = ""
        pendingConfirmation = null
        confirmedGrant = null
    }

    /**
     * 도구 호출 직전 검사. 액션 도구면 예산을 1 소비한다(execute_actions 자체는 스텝에서 소비).
     * 읽기 전용 도구는 항상 null(통과).
     */
    @Synchronized
    fun checkTool(tool: String, args: ActionScopeGuard.ToolIntentArgs? = null): ActionScopeGuard.Block? {
        val name = CommandDeduplicator.canonicalToolName(tool)
        if (!ActionScopeGuard.isActionTool(name)) return null
        if (locked) return ActionScopeGuard.lockedBlock()
        if (actionsUsed >= maxActionsPerTurn) {
            locked = true
            return ActionScopeGuard.budgetBlock()
        }
        if (noProgressStreak >= maxNoProgressStreak) {
            locked = true
            return ActionScopeGuard.stallBlock()
        }
        val violation = ActionScopeGuard.violationForTool(profile, name, args)
        if (violation != null) return registerBlocked(violation)
        if (name != "execute_actions") actionsUsed++
        return null
    }

    /** 서비스(대상 검사)나 배치 스텝에서 돌려받은 차단을 기록한다. */
    @Synchronized
    fun noteBlocked(reasonCode: String, stopTurn: Boolean, category: String = "", targetLabel: String = "") {
        blockedStreak++
        // v1.2.9-test (code 64): 부작용 차단이면 확인 대기 슬롯에 카테고리·대상을 기억한다.
        if (reasonCode == ActionScopeGuard.REASON_SIDE_EFFECT) {
            val eff = PendingConfirmationPolicy.categoryOf(category)
            if (eff != null) {
                pendingConfirmation = PendingConfirmationPolicy.Pending(
                    category = eff,
                    targetLabel = targetLabel.take(60),
                    createdAtMs = clock(),
                    turnId = turnCounter
                )
            }
        }
        if (stopTurn) {
            locked = true
        } else if (blockedStreak >= maxBlockedAttempts) {
            locked = true
        }
    }

    /** 실행된 행동의 결과를 기록한다. 화면이 바뀌지 않은 연속이 한도에 닿으면 턴을 잠근다. */
    @Synchronized
    fun noteExecuted(succeeded: Boolean, screenChanged: Boolean) {
        if (!succeeded) return
        blockedStreak = 0
        if (screenChanged) {
            noProgressStreak = 0
        } else {
            noProgressStreak++
            if (noProgressStreak >= maxNoProgressStreak) locked = true
        }
    }

    /** 읽기 전용 도구(wait·get_*) 결과에서 늦게라도 화면이 바뀌었으면 무진전 연속을 끊는다. */
    @Synchronized
    fun noteReadOnlyResult(screenChanged: Boolean) {
        if (screenChanged) noProgressStreak = 0
    }

    private fun registerBlocked(b: ActionScopeGuard.Block): ActionScopeGuard.Block {
        blockedStreak++
        // v1.2.9-test (code 64): 부작용 차단이면 확인 대기 슬롯에 카테고리·대상을 기억한다.
        if (b.reasonCode == ActionScopeGuard.REASON_SIDE_EFFECT) {
            val eff = PendingConfirmationPolicy.categoryOf(b.category)
            if (eff != null) {
                pendingConfirmation = PendingConfirmationPolicy.Pending(
                    category = eff,
                    targetLabel = b.blockedTarget.take(60),
                    createdAtMs = clock(),
                    turnId = turnCounter
                )
            }
        }
        if (b.stopTurn) {
            locked = true
            return b
        }
        if (blockedStreak >= maxBlockedAttempts) {
            locked = true
            return ActionScopeGuard.repeatedBlockedBlock(b.message)
        }
        return b
    }
}
