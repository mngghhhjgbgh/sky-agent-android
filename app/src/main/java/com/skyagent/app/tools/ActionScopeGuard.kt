package com.skyagent.app.tools

import com.skyagent.app.accessibility.UiReadPolicy

/**
 * v1.2.7-test (code 51): 의도-범위 가드(Intent/Scope Guard) + 턴 행동 예산·무진전 스톨 추적 — 순수 Kotlin.
 * v1.2.9-test (code 67): **Action-First 전환** — "시키는 일을 바로 하지 않고 계속 질문" 제보 대응.
 *
 *  - 의도 분류를 3종(OBSERVE_ONLY / DRAW / EXECUTE)으로 단순화한다. 기존 TAP_TARGET·NAVIGATE_SCROLL·
 *    SYSTEM_NAV·INPUT_TEXT 처럼 서로의 도구를 막던 세분류는 폐지하고, 명령형 요청은 모두 EXECUTE 로 넓게 허용한다.
 *  - OBSERVE_ONLY 는 **순수 화면 읽기 질문**("이 화면 뭐야", "무슨 뜻이야", "어디 있어?")만 남긴다.
 *    "보여줘/알려" 같은 실행 요청, 요청형 의문문("~해줄 수 있어?", "~해도 돼?")은 EXECUTE 로 처리한다.
 *  - 부작용 게이트는 **되돌리기 어렵거나 바깥 효과가 큰 최소 5종**(결제·삭제·전화·차단/신고 + 비구술 전송)만 남긴다.
 *    좋아요·리포스트·공유·팔로우·저장·검색은 기본 허용(프롬프트의 "시키지 않은 행동 금지" 규칙으로 통제).
 *  - 부작용 차단은 턴 전체를 잠그지 않는다(stopTurn=false). 1회 확인 슬롯만 열고, 사용자가 "응/어/눌러/그걸로"로
 *    답하면 그 카테고리 1회 허용으로 즉시 이어간다.
 *  - 무진전 잠금은 2→3연속으로 완화. 잠금·예산 힌트는 질문 유도 없이 "다른 방법 1회 후 1줄 보고".
 *
 * Android 의존성이 없어 JVM 단위 테스트(ActionScopeGuardTest 등)에서 그대로 검증한다.
 */
object ActionScopeGuard {

    /**
     * 한 사용자 턴에서 실제로 실행할 수 있는 행동 도구 호출 수(execute_actions 각 스텝도 1회로 센다).
     * v1.2.10 (code 73): 12 → 36. 사용자가 한 발화에 여러 일을 시키면(“A 하고 B 하고 C”) 12회 예산이
     *  중간에 소진되어 정상적인 멀티태스크가 TURN_BUDGET_EXCEEDED 로 멈췄다. 하위 작업 3개분(12×3)을
     *  기본으로 주고, 상한은 그대로 두어 폭주 루프는 막는다.
     */
    const val MAX_ACTIONS_PER_TURN = 36

    /** v1.2.10 (code 73): 단일 작업(멀티태스크 발화가 아닐 때) 기본 예산 — Gemini Round 2 P1-3 2단 상한. */
    const val SINGLE_TASK_ACTIONS_PER_TURN = 16

    /** 화면 변화가 없는 실행이 이만큼 연속되면 턴을 잠그고 보고만 하게 한다. (code 67: 2 → 3) */
    const val MAX_NO_PROGRESS_STREAK = 3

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

    // v1.2.10-test (code 76): "시키지 않은 작업" 차단 — 비동작 발화·턴 종료 후 잔존 권한·중지 발화·비요청 소셜 부작용·다른 앱 열기.
    const val REASON_NO_ACTION_REQUEST = "NO_ACTION_REQUESTED"
    const val REASON_TURN_CLOSED = "TURN_CLOSED"
    const val REASON_CANCEL_STOP = "CANCEL_STOP_TURN"
    const val REASON_UNREQUESTED_SIDE_EFFECT = "UNREQUESTED_SIDE_EFFECT"
    const val REASON_OTHER_APP = "OTHER_APP_OUT_OF_SCOPE"

    const val NEXT_STOP_REPORT = "STOP_AND_REPORT_TO_USER"
    const val NEXT_FIND_TARGET = "FIND_REQUESTED_TARGET_OR_REPORT"
    const val NEXT_USE_SUBMIT_FALSE = "USE_INPUT_TEXT_SUBMIT_FALSE_OR_ASK_USER"
    const val NEXT_ANSWER_ONLY = "ANSWER_FROM_SCREEN_WITHOUT_ACTION"
    const val NEXT_CONFIRM_ONCE = "CONFIRM_ONCE_THEN_RETRY"
    const val NEXT_REPLY_ONLY = "REPLY_WITHOUT_ACTION"
    const val NEXT_DO_REQUESTED_ONLY = "CONTINUE_REQUESTED_ONLY_OR_REPORT"

    /**
     * v1.2.10-test (code 76): 발화에 없으면 **질문 없이 조용히 차단**하는 사회적 부작용 4종.
     *  - 좋아요·리포스트·공유·팔로우: 남에게 보이거나 바깥 효과가 생기는 동작이라 "요청하지 않았으면" 누르지 않는다.
     *  - SAVE(저장/북마크)는 설정 화면의 저장 버튼처럼 정상 흐름의 일부일 수 있어 넣지 않는다.
     *  - SEARCH 는 탐색(되돌리기 쉬움)이라 넣지 않는다.
     */
    val UNREQUESTED_SOCIAL_4: Set<SideEffect> = setOf(
        SideEffect.LIKE,
        SideEffect.REPOST,
        SideEffect.SHARE,
        SideEffect.FOLLOW
    )

    /** v1.2.9-test (code 67): 의도 3분류. EXECUTE 가 기본(모든 동작 허용 + 부작용 게이트·예산·스톨). */
    enum class Intent { OBSERVE_ONLY, DRAW, EXECUTE }

    /** 상태를 바꾸거나 바깥 효과가 생기는 동작. */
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

    /**
     * v1.2.9-test (code 67): 확인(1회 질문)이 필요한 최소 게이트.
     *  - 결제·삭제·전화·차단/신고(되돌리기 어렵거나 바깥 효과가 큼) + SEND(비구술 전송).
     *  - 좋아요·리포스트·공유·팔로우·저장·검색은 게이트하지 않는다(기본 허용).
     */
    val GATED_SIDE_EFFECTS: Set<SideEffect> = setOf(
        SideEffect.PURCHASE,
        SideEffect.DELETE,
        SideEffect.CALL,
        SideEffect.BLOCK_REPORT,
        SideEffect.SEND
    )

    /** v1.2.9-test (code 67): 고위험 4종 — 짧은 긍정 응답이 이어가기로 상속될 때 제거한다. */
    val GATED_HIGH_RISK_4: Set<SideEffect> = setOf(
        SideEffect.PURCHASE,
        SideEffect.DELETE,
        SideEffect.CALL,
        SideEffect.BLOCK_REPORT
    )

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
        val intent: Intent = Intent.EXECUTE,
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
        val allowedSideEffects: Set<SideEffect> = emptySet(),
        /** v1.2.9-test (code 67): 같은/직전 턴에 input_text 가 있었거나 전송 맥락이면 true — SEND 즉시 허용. */
        val sendContextUnlocked: Boolean = false,
        /** v1.2.10-test (code 76): 이번 발화가 기기 동작을 요청한 턴인가(명령·요청형만 true). */
        val actionRequest: Boolean = false,
        /** v1.2.10-test (code 76): 동작 요청이 아닌 발화(잡담·평서문·상태 질문·잡음) — ACTION_TOOLS 전부 차단. */
        val noActionRequest: Boolean = false,
        /** v1.2.10-test (code 76): 중지·취소 발화("그만/하지마/취소") — ACTION_TOOLS 전부 차단. */
        val cancelStop: Boolean = false,
        /** v1.2.10-test (code 76): 대상 없는 순수 탭·승인("그거 눌러줘/그걸로/응 어") — 비요청 소셜 부작용 탭만 예외 허용. */
        val genericTapApproval: Boolean = false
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

    /**
     * v1.2.9-test (code 67): OBSERVE_ONLY 는 **순수 화면 읽기 질문**만.
     * "보여줘/알려", "어디/어떻게" 같은 실행 의도로도 쓰이는 말은 제거했다.
     */
    private val OBSERVE_CUES = listOf(
        "뭐야", "뭐지", "뭐임", "뭔데", "뭐라고", "무슨 뜻", "무슨 의미", "무슨 소리", "무슨소리",
        "설명해", "설명", "읽어줘", "읽어 줘", "읽어", "뭔지", "궁금",
        // v1.2.10-test (code 76, Gemini Round 2 P1-2): 물음표 없는 상태 질문도 관찰 전용으로 선차단한다.
        "켜져 있", "꺼져 있", "몇이야", "몇 시야", "몇시야", "왜 이래",
        "what is", "what's", "what does", "read this", "read the", "read it", "read aloud", "explain"
    )

    private val LOCATION_QUESTION_CUES = listOf(
        "어디 있어", "어디있어", "어디야", "어디에 있", "어디에있", "어디 쯤", "어디쯤",
        "where is", "where's"
    )

    /**
     * v1.2.9-test (code 67): 요청형 의문문("~해줄 수 있어?", "~할래?", "can you ...?")은
     * 질문이 아니라 **실행 요청**으로 본다.
     * v1.2.9-test (code 67.1, Round 3): "~해도 돼?/~해도 될까?" 는 **조언·허락 질문**으로 분리했다.
     *  - 결제·삭제·전화·차단/신고·전송 같은 게이트 부작용이 함께 언급되면 실행하지 않고 OBSERVE_ONLY 로 답만 한다.
     *  - 부작용 없는 "설정 들어가도 돼?" 는 일반 실행 요청(EXECUTE)으로 처리한다.
     */
    private val REQUEST_QUESTION_CUES = listOf(
        "해줄 수 있", "해 줄 수 있", "해줄수있", "할 수 있", "할수있",
        "줄래", "줄 수 있", "줄수있", "가능해", "가능한가", "can you", "could you", "would you", "will you"
    )

    private val ADVICE_QUESTION_CUES = listOf(
        "해도 돼", "해도 되", "해도 될까", "해도 괜찮", "해도괜찮", "해도돼", "해도될까"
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

    /**
     * Round 3: 강한 실행 동사 판정에 쓰는 입력 큐 — 명사 "검색" 때문에 "여기 검색 버튼 있어?" 가
     * EXECUTE 로 오판되지 않도록 동사형만 넣는다(관찰 질문이 아니면 어차피 EXECUTE 다).
     */
    private val INPUT_STRONG_CUES = listOf(
        "입력해", "입력하", "입력해줘", "적어", "적어줘", "써줘", "써 줘", "쳐줘", "타이핑",
        "검색해", "검색하", "찾아줘", "찾아 줘", "type", "write", "search it", "search for", "find it"
    )

    private val BACK_CUES = listOf(
        "뒤로", "back", "나가", "돌아가", "이전", "취소", "그만", "멈춰", "cancel",
        "됐어", "그만해", "스탑", "중지", "중단", "하지마", "하지 마", "그만둬"
    )

    private val HOME_CUES = listOf(
        "홈", "home", "바탕화면", "나가", "나와", "앱꺼", "꺼줘", "닫아", "종료", "메인", "처음",
        "이전", "돌아가"
    )

    private val CLOSE_CUES = listOf("닫아", "닫기", "닫어", "close", "나와")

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

    /**
     * v1.2.9-test (code 67): 부작용 명사를 **동사로 요청한** 형태만 모은다(강한 실행 동사 판정용).
     * "여기 결제 버튼 있어?" 같은 관찰 질문에 결제 명사가 들어 있어도 실행으로 오판하지 않도록
     * "결제해/삭제해/보내/저장해…" 같은 요청형만 넣는다.
     */
    private val SIDE_EFFECT_REQUEST_VERBS = listOf(
        "삭제해", "삭제할", "지워", "지울", "지우", "제거해", "없애",
        "보내", "전송해", "발송해", "게시해", "등록해", "제출해", "답장해", "댓글 달", "댓글달", "답글 달", "답글달",
        "저장해", "저장할", "공유해", "퍼가", "좋아요 눌", "하트 눌", "리포스트해", "재게시", "팔로우해", "구독해",
        "검색해", "찾아줘", "찾아 줘", "전화해", "전화 걸", "전화걸", "통화해", "결제해", "구매해", "주문해", "사줘", "사 줘",
        "신고해", "차단해", "숨겨",
        // Round 3: 영문은 명령형 구문만(단어 "delete/call/pay" 가 명사로 쓰인 "where is the call button?" 오판 방지)
        "send it", "delete it", "delete this", "remove it", "share it", "save it", "follow him", "follow her",
        "search for", "call him", "call her", "call now", "pay now", "buy it", "buy now", "order it"
    )

    /**
     * v1.2.10 (code 74): 사진·촬영 요청 큐 — "사진 찍어줘"가 강한 실행 동사 목록에 없어서
     * PreToolSpeechGate(행동 요청 턴)와 ActionStallNudge(예고-멈춤)가 작동하지 않았고,
     * 모델이 "카메라 권한/도구가 없다"며 거절·정지하면 아무도 깨우지 못했다.
     *  - analyze()의 관찰 질문 판정(hasStrongAction)에는 넣지 않는다: "사진 찍어놓은 거 뭐야?" 같은
     *    순수 관찰 질문은 그대로 OBSERVE_ONLY 로 남긴다.
     *  - isExplicitActionRequest() 에만 합쳐, 사진·촬영 요청을 행동 요청 턴으로 취급한다.
     */
    private val PHOTO_ACTION_CUES: List<String> = listOf(
        // v1.2.10 (code 74, Gemini Round 1 P1): "찍어"·"사진 찍" 같은 자유 부분문자열은
        // "사진 찍어놓은 거 뭐야"·"아까 찍어둔 영수증 읽어줘" 같은 과거·관찰 발화에도 매칭되므로
        // 요청·명령형 어미가 닫힌 표현만 둔다.
        // v1.2.10 (code 74, Gemini Round 2 P1): "촬영해" 단독은 "아까 촬영해둔 거 뭐야?"에 접두사로 걸려
        // "촬영해줘/촬영해 봐/촬영해라/촬영해주세요"로 닫았다. STRONG_ACTION_CUES 에 합쳐
        // 관찰어+촬영 명령 복합 발화("설명해주고 사진 찍어줘")가 OBSERVE_ONLY 로 오차단되지 않게 한다.
        "찍어줘", "찍어 줘", "찍어봐", "찍어 봐", "찍어라", "찍어주세요", "찍을래", "찍자",
        "촬영해줘", "촬영해 줘", "촬영해봐", "촬영해 봐", "촬영해라", "촬영해주세요", "촬영할래",
        "take a photo", "take photo", "take a picture", "take picture", "take a selfie", "take selfie",
        "snap a photo", "capture a photo"
    )

    /** 강한 실행 동사 — 이게 있으면 질문 표지가 있어도 OBSERVE_ONLY 로 보지 않는다. */
    private val STRONG_ACTION_CUES: List<String> get() =
        TAP_CUES + OPEN_CUES + SCROLL_CUES + INPUT_STRONG_CUES + BACK_CUES + HOME_CUES + DRAW_CUES + SIDE_EFFECT_REQUEST_VERBS + PHOTO_ACTION_CUES

    /**
     * v1.2.10-test (code 76): 동작 요청 판정(isActionRequestUtterance)에만 쓰는 보강 큐.
     *  - "켜/꺼/바꿔/줄여/올려/캡처" 처럼 STRONG_ACTION_CUES 에 없던 짧은 명령.
     *  - 관찰 질문 판정(hasStrongAction)에는 넣지 않는다 — "와이파이 켜져 있어?" 같은 상태 질문은 그대로 OBSERVE_ONLY.
     */
    private val EXTRA_REQUEST_CUES: List<String> = listOf(
        // v1.2.10-test (code 76, Gemini Round 2 P1-2): 단일 음절 "켜"/"꺼"는 부분문자열 오탐("지켜보고 있어"·"내 꺼야")이
        //  커서 여기서 빼고 SHORT_PRIMITIVE_CUES(문장 끝 앵커)로 옮겼다. 요청 어미 결합형만 여기 둔다.
        "켜줘", "켜 줘", "켜라", "켜봐", "꺼줘", "꺼 줘", "꺼라", "꺼봐", "틀어줘", "틀어 줘", "세워", "멈춰줘",
        "일시정지", "재생해", "다음 곡", "이전 곡", "음소거", "잠가", "올려", "내려", "줄여", "늘려", "낮춰", "높여",
        "바꿔", "맞춰", "캡처", "스크린샷", "녹화해", "녹음해",
        // Gemini Round 1 F1: 교정·전환 구문·기억 지시
        "그게 아니라", "그게아니라", "말고", "대신", "기억해", "잊어",
        "turn on", "turn off", "switch on", "switch off", "mute", "unmute", "volume up", "volume down",
        "screenshot", "go back", "go home", "play it", "pause it"
    )

    /**
     * v1.2.10-test (code 76, Gemini Round 1 F1): 짧은 UI 제어·탐색 명령 — **문장 끝**에 올 때만 요청으로 본다
     *  ("재생 중이야"·"설정이 어렵다" 같은 상태·잡담 부분문자열 오탐 방지).
     *  v1.2.10-test (code 76, Gemini Round 2 P1-2): "불 켜"·"와이파이 꺼" 같은 단독 제어도 여기(끝 앵커)로 받는다.
     */
    private val SHORT_PRIMITIVE_CUES: List<String> = listOf(
        "열어", "닫아", "뒤로", "홈으로", "위로", "아래로", "넘겨", "새로고침", "복사", "붙여넣기", "지워", "삭제", "재생",
        "첫 번째", "두 번째", "세 번째", "맨 위", "맨 아래", "스크롤", "스와이프", "켜", "꺼"
    )

    /** v1.2.10-test (code 76): 제어 대상 명사 — **짧은 발화**(compact ≤ 8자)의 단독 호출("와이파이", "알람 꺼")만 요청으로 본다. */
    private val TARGET_NOUN_CUES: List<String> = listOf(
        "와이파이", "블루투스", "볼륨", "밝기", "알람", "타이머", "손전등", "플래시", "설정", "메모", "갤러리", "카메라"
    )

    /** v1.2.10-test (code 76): 영문 요청 구문 보강(동작 요청 판정에만 사용). */
    private val ENGLISH_REQUEST_CUES: List<String> = listOf(
        "send a", "send the", "send message", "send dm", "delete the", "call ", "dial ", "pay ", "buy ", "order ",
        "follow ", "share ", "like the", "like this", "save the", "search ", "look up", "type ", "write ",
        "find ", "tap ", "press ", "click ", "open ", "close ", "swipe", "take a", "record", "set an alarm",
        "set a timer", "play ", "pause", "go to", "switch to", "next ", "previous ", "copy ", "paste ", "refresh", "capture"
    )

    /** v1.2.10-test (code 76): 영문 한 단어 명령. */
    private val ENGLISH_SINGLE_COMMANDS: Set<String> = setOf(
        "back", "home", "next", "previous", "copy", "paste", "delete", "refresh", "capture", "screenshot",
        "play", "pause", "mute", "unmute", "scroll", "swipe", "tap", "click", "press", "open", "close",
        "stop", "cancel", "go"
    )

    /**
     * v1.2.10-test (code 76): APP_ALIAS_GROUPS 중 "앱 이름"으로 쓸 때만 의미 있는 브랜드 묶음만 본다.
     *  - "설정"·"카메라"·"메시지"·"전화" 같은 일반명사는 발화에 들어가도 "다른 앱 지목"으로 보지 않는다
     *    ("알람 설정해줘"에서 시계 앱 열기를 막으면 안 된다).
     */
    private val GENERIC_APP_GROUPS: Set<String> = setOf(
        "설정", "카메라", "갤러리", "계산기", "시계", "메시지", "전화", "캘린더", "지도", "문서", "포토", "파일", "노트", "구글", "드라이브"
    )

    /** v1.2.10-test (code 76): 발화에 언급된 브랜드 앱 별칭 묶음(일반명사 묶음 제외). */
    fun strongAppGroupsMentioned(normalizedUtterance: String): List<List<String>> {
        val c = compact(normalizedUtterance)
        if (c.isEmpty()) return emptyList()
        val out = ArrayList<List<String>>()
        for (g in APP_ALIAS_GROUPS) {
            if (g.first() in GENERIC_APP_GROUPS) continue
            if (g.any { a -> compact(a).let { it.length >= 2 && c.contains(it) } }) out.add(g)
        }
        return out
    }

    /** v1.2.10-test (code 76): open_app 인자(app_name·package_name)가 이 앱 별칭 묶음의 앱인가. */
    fun argsMatchAliasGroup(group: List<String>, args: ToolIntentArgs?): Boolean {
        if (args == null) return false
        val tokens = ArrayList<String>()
        val app = compact(args.appName)
        if (app.isNotEmpty()) tokens.add(app)
        for (p in args.packageName.lowercase().split('.', '_', '-', ' ')) {
            val cp = compact(p)
            if (cp.length >= 2) tokens.add(cp)
        }
        if (tokens.isEmpty()) return false
        return group.any { alias ->
            val ca = compact(alias)
            // v1.2.10-test (code 76, Gemini Round 2): 3자 stem 매칭을 빼서 "카카오톡" 그룹이 "카카오맵"을,
            //  "네이버"가 "네이버지도"를 통과시키는 패밀리 교차 매칭을 막는다.
            ca.length >= 2 && tokens.any { tok -> tok == ca || tok.contains(ca) || ca.contains(tok) }
        }
    }

    /** v1.2.10-test (code 76): 이 발화가 실제로 기기 동작을 요청하는가(명령·요청형). */
    fun isActionRequestUtterance(normalized: String): Boolean {
        val norm = normalize(normalized)
        if (norm.isBlank()) return false
        // v1.2.10-test (code 76, Gemini Round 2 P1-2): "비켜"처럼 "켜"로 끝나는 잡담 단어는 단독 제어 명령이 아니다.
        if (compact(norm) == "비켜") return false
        if (hasAny(norm, STRONG_ACTION_CUES)) return true
        if (hasAny(norm, REQUEST_QUESTION_CUES)) return true
        if (endsWithAnyCompact(norm, IMPERATIVE_TAILS)) return true
        if (endsWithAnyCompact(norm, SHORT_PRIMITIVE_CUES)) return true
        if (hasAny(norm, EXTRA_REQUEST_CUES)) return true
        if (hasAny(norm, ENGLISH_REQUEST_CUES)) return true
        val trimmed = norm.trim().trimEnd('.', '!', '?', '~', ',')
        if (trimmed in ENGLISH_SINGLE_COMMANDS) return true
        if (strongAppGroupsMentioned(norm).isNotEmpty()) return true
        val c = compact(norm)
        if (c.length <= 8 && TARGET_NOUN_CUES.any { c.contains(it) }) return true
        return false
    }

    /**
     * v1.2.10-test (code 76): 대상 없는 순수 탭·승인 발화인가("그거 눌러줘", "두 번째 눌러", "그걸로", "응 해").
     *  - 요청하지 않은 좋아요·리포스트·공유·팔로우 탭의 예외 허용에만 쓴다.
     *  - "인스타에서 디엠 눌러"처럼 대상을 지목한 발화는 해당하지 않는다(나머지 글자가 남는다).
     */
    fun isGenericTapApproval(normalized: String): Boolean {
        val c = compact(normalized)
        if (c.isEmpty()) return false
        // v1.2.10-test (code 77, Gemini Round 1 P0): 탭 동사가 하나도 없으면 "대상 없는 순수 탭·승인"이 아니다.
        //  code 76 은 "어/그걸로/첫 번째" 같은 단순 긍정·지시어만으로도 true 를 돌려줬고, 답변 턴(onUtterance answerTurn)
        //  이 그 값을 그대로 실어 좋아요·공유 차단(F6)이 통째로 풀렸다. 동사(눌러/클릭/탭/선택/골라)가 있을 때만 인정한다.
        var verbFound = false
        var rest = c
        for (tok in GENERIC_TAP_VERBS.sortedByDescending { it.length }) {
            val ct = compact(tok)
            if (ct.isNotEmpty() && rest.contains(ct)) {
                verbFound = true
                rest = rest.replace(ct, "")
            }
        }
        if (!verbFound) return false
        for (tok in GENERIC_TAP_FILLERS.sortedByDescending { it.length }) {
            val ct = compact(tok)
            if (ct.isNotEmpty()) rest = rest.replace(ct, "")
        }
        return rest.isEmpty()
    }

    /** code 77: 순수 지시 탭 승인에 반드시 있어야 하는 탭 동사. */
    private val GENERIC_TAP_VERBS: List<String> = listOf(
        "눌러주세요", "눌러줘", "눌러봐", "눌러라", "눌러", "누르세요", "누르", "클릭해", "클릭", "탭해", "탭", "터치해", "터치",
        "선택해", "선택", "골라줘", "골라"
    )

    /** code 77: 탭 동사와 함께면 지울 수 있는 지시어·순번·긍정 필러. */
    private val GENERIC_TAP_FILLERS: List<String> = listOf(
        "그거", "이거", "저거", "그것", "이것", "저것", "그걸로", "이걸로", "저걸로",
        "그걸", "그건", "이건", "저건", "그부분", "여기", "저기", "부분", "버튼", "두번째", "첫번째", "세번째", "마지막",
        "응", "어", "그래", "그래그래", "맞아", "오케이", "네", "예", "굿", "ㅇㅋ", "ㅇㅇ", "해줘요", "해주세요",
        "해줘", "해봐", "해라", "해요", "하세요", "해", "줘", "줘요", "주세요", "그럼", "그리고", "좀", "빨리", "얼른",
        "ok", "okay", "yes", "go", "please", "it", "that", "this"
    )

    // ------------------------------------------------------------ v1.2.10-test (code 77): 후속 지시어(방향·위치·순번)

    /** code 77: 정정 접두 없이도 직전 목표의 후속 클릭으로 이어지는 닫힌 지시어 집합. */
    private val DEICTIC_FOLLOWUP_TOKENS: Set<String> = setOf(
        "왼쪽", "오른쪽", "위", "아래", "위쪽", "아래쪽", "위에", "밑에", "아래에", "밑", "옆", "옆에",
        "저쪽", "이쪽", "반대쪽", "맨위", "맨아래",
        "첫번째", "두번째", "세번째", "네번째",
        "그거", "이거", "저거", "그것", "이것", "저것", "그쪽", "여기", "저기", "거기"
    )

    private val DEICTIC_SUFFIXES: List<String> = listOf(
        "쪽으로", "쪽에", "쪽의", "걸로", "것을", "거야", "거요", "버튼", "쪽", "거", "것", "으로", "로", "에", "의", "이요", "예요"
    )

    /**
     * v1.2.10-test (code 77, Gemini Round 1 RC-A9): "첫 번째 거"·"밑에 거"·"왼쪽 거"·"위에 거" 같은
     * 방향·위치·순번 단문 후속 지시어인가. 조사·접미(거/것/쪽/으로/에…) 하나만 떼고 정확히 닫힌 집합과 비교한다.
     *  - 이 발화 자체는 동작 요청이 아니지만, 직전 목표가 활성·방금 완료(AWAITING/EXECUTING/INTERRUPTED/40초 내 완료)일 때만
     *    후속 턴으로 열린다(ActionScopeTracker 쪽 판정). 유휴 초기 상태에서는 기존처럼 NO_ACTION_REQUESTED 로 막힌다.
     */
    fun isDeicticFollowUp(text: String): Boolean {
        var c = compact(text).trimEnd('.', '!', '?', '~', ',')
        if (c.isEmpty() || c.length > 16) return false
        for (s in DEICTIC_SUFFIXES.sortedByDescending { it.length }) {
            if (c.length > s.length && c.endsWith(s)) {
                c = c.removeSuffix(s)
                break
            }
        }
        return c in DEICTIC_FOLLOWUP_TOKENS
    }

    /** code 77: "아니"·"아니야" 같은 부정 접두만 있고 내용이 아직 없는 조각(부분 전사) — 곧 정정·취소가 이어진다. */
    fun isBareDenialPrefix(text: String): Boolean {
        val c = compact(text).trimEnd('.', '!', '?', '~', ',')
        return c in setOf("아니", "아니야", "아냐", "아니요", "아뇨", "그게아니라", "그게아니야")
    }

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

    /** 짧은 긍정/맞장구 — 이전 턴의 프로파일과 허용을 이어받는 말. */
    val PURE_ACKS: Set<String> = setOf(
        "어", "응", "아", "네", "예", "그래", "그래그래", "맞아", "맞아요", "좋아", "오케이", "오케이요",
        "ok", "okay", "yes", "yeah", "yep", "uh", "um", "음", "흠", "응응", "어어"
    )

    /**
     * v1.2.9-test (code 67): 수동적 추임새 — 관찰 답변을 들은 뒤의 감탄("아/음/오/아하/그렇구나")은
     * 실행 승격하지 않고 observeOnly 만 유지한다(불필요한 후속 탭 방지).
     */
    val PASSIVE_BACKCHANNELS: Set<String> = setOf(
        "아", "아아", "오", "오오", "호오", "음", "흠", "아하", "그렇구나", "그렇군", "그렇네", "그렇지", "와", "어머", "오호"
    )

    /** v1.2.9-test (code 67): 능동 긍정 — 확인 질문·잠금 뒤 "응/어/해/눌러/그걸로"는 실행 승격·잠금 해제를 한다. */
    val ACTIVE_AFFIRMATIVES: Set<String> = setOf(
        "어", "응", "응응", "어어", "네", "예", "그래", "그래그래", "맞아", "맞아요", "좋아", "오케이", "오케이요",
        "ok", "okay", "yes", "yeah", "yep", "ㅇㅋ", "ㅇㅇ", "굿", "해", "해줘", "해봐", "해라", "눌러", "눌러줘",
        "진행", "진행해", "고고", "콜", "그거", "그걸로", "그거해", "가자"
    )

    fun isPureAck(text: String): Boolean {
        val n = normalize(text).trimEnd('.', '!', '?', '~')
        if (n.isEmpty()) return true
        return n in PURE_ACKS
    }

    fun isPassiveBackchannel(text: String): Boolean {
        val n = normalize(text).replace(" ", "").trimEnd('.', '!', '?', '~', ',')
        return n.isNotEmpty() && n in PASSIVE_BACKCHANNELS
    }

    fun isActiveAffirmative(text: String): Boolean {
        val n = normalize(text).replace(" ", "").trimEnd('.', '!', '?', '~', ',')
        if (n.isEmpty()) return false
        return n in ACTIVE_AFFIRMATIVES
    }

    // ------------------------------------------------------------------ 이어가기·재개 발화 (code 57)

    private val CONTINUATION_TOKENS: Set<String> = setOf(
        "계속", "계속해", "계속해줘", "계속해봐", "이어", "이어서", "이어해", "이어해줘", "이어가", "이어가줘",
        "하던", "거", "것", "다시", "한번", "한번더", "다시한번", "해", "해줘", "해봐", "해라",
        "마저", "그거", "그것", "진행", "진행해", "진행해줘", "진행해봐", "빨리", "얼른",
        "말해", "말해봐", "말해줘", "응", "어", "그래", "네", "예", "맞아", "좋아", "고고", "어서",
        "continue", "keep", "going", "go", "ahead", "do", "it", "resume", "retry", "again", "on", "proceed", "please"
    )

    private val CONTINUATION_FILLERS: Set<String> = setOf("거", "것", "on", "please")

    private const val MAX_CONTINUATION_CHARS = 30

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
                "댓글 달", "댓글달", "댓글 쓰", "댓글쓰", "댓글 써", "댓글써", "답글 달", "답글달", "답글 써", "답글써",
                "문자해", "카톡해", "메시지해", "디엠해", "메일", "답해",
                // v1.2.9-test (code 70): 구어 활용 누락 보강 — 명확한 전송 지시가 SIDE_EFFECT_NOT_REQUESTED 로 막히지 않게.
                "남겨", "날려", "전해", "메시지 써", "메시지써", "한마디 해", "한마디해"
            )
        )
    )

    private val NAV_ENTRY_LABELS: Set<String> = setOf(
        "메시지 보내기", "메시지보내기", "새 메시지", "새메시지", "메시지함", "대화창", "대화방",
        "send message", "new message", "direct message", "direct messages", "new chat", "messages"
    )

    /**
     * 타깃 요소가 어떤 부작용 카테고리인지 판정한다(없으면 null).
     * 대상 버튼 자신의 라벨·설명·res_id·icon_hint 만 본다(zone·row_context 미사용).
     */
    fun classifyTarget(target: Target): SideEffect? {
        val labels = listOf(target.label, target.desc).map { normalize(it) }.filter { it.isNotEmpty() }
        if (labels.any { it in NAV_ENTRY_LABELS }) return null
        val tokens = UiReadPolicy.idTokens(target.resId)
        val hint = normalize(target.iconHint)
        val idKind = UiReadPolicy.idActionKind(target.resId)
        for (spec in SIDE_EFFECT_SPECS) {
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

    /** 이 발화가 언급한 부작용 카테고리(확인 답변 판정용). */
    fun sideEffectsMentioned(text: String): Set<SideEffect> =
        allowedSideEffectsOf(normalize(UtteranceNormalizer.normalize(text)))

    /**
     * v1.2.9-test (code 68.4): 확인 질문 뒤 "아니 <새 문구>" 처럼 **부정어 + 새 내용**이 있는 정정 발화인가.
     *  부정 단어만 지우고 남는 글자가 2자 이상이면 정정으로 보고 작업을 종료하지 않는다(R2-04).
     */
    private val CORRECTION_DENIALS: List<String> = listOf(
        "그게아니라", "그게아니야", "아니야", "아니고", "아니", "아냐", "말고", "틀려", "그거말고"
    )

    /** v1.2.9-test (code 68.5): 부정어 뒤에 남은 내용이 "취소·거절" 표현이면 정정이 아니라 중단이다(R3-01). */
    private val CANCEL_MARKERS: List<String> = listOf(
        "취소", "그만", "됐어", "됐다", "괜찮아", "괜찮아요", "하지마", "하지말", "보내지마", "보내지말", "안보내", "안보낼",
        "안할래", "필요없어", "필요없", "놔둬", "멈춰", "스톱", "안돼", "안돼요", "중지", "관둬"
    )

    fun isCorrectionPayload(text: String): Boolean {
        var c = normalize(UtteranceNormalizer.normalize(text))
            .replace(Regex("[\\s\\p{Punct}~…]"), "")
        if (c.isEmpty()) return false
        for (d in CORRECTION_DENIALS.sortedByDescending { it.length }) c = c.replace(d, "")
        if (c.length < 2) return false
        // "아니 보내지 마", "아니야 취소해", "아니 됐어" → 정정이 아니라 중단
        if (CANCEL_MARKERS.any { c.contains(it) } && c.length <= 8) return false
        return true
    }

    /**
     * v1.2.10-test (code 77): 발화에 실제 정정 표지(아니/말고/그게 아니라/틀려/대신)가 있는가.
     *  isCorrectionPayload 는 부정어를 지우고 남은 내용만 보기 때문에 "첫 번째 거" 같은 일반 문구도 true 가 된다 —
     *  후속 문맥 판정에서는 이 표지까지 함께 요구해 정정과 방향·순번 지시어를 가른다.
     */
    fun hasCorrectionMarker(text: String): Boolean {
        val c = normalize(UtteranceNormalizer.normalize(text))
            .replace(Regex("[\\s\\p{Punct}~…]"), "")
        if (c.isEmpty()) return false
        if (CORRECTION_DENIALS.any { c.contains(it) }) return true
        return c.contains("대신") || c.contains("그게아니")
    }

    // ------------------------------------------------------------------ 의도 분석 (code 67: 3분류)

    fun analyze(utterance: String): Profile {
        val raw = UtteranceNormalizer.normalize(utterance.trim())
        val norm = normalize(raw)
        val sideEffects = allowedSideEffectsOf(norm)
        if (norm.isEmpty()) {
            return Profile(raw = raw, normalized = "", intent = Intent.EXECUTE, empty = true, allowedSideEffects = emptySet())
        }
        // v1.2.10-test (code 76): 중지·취소 발화("그만/하지마/취소/멈춰")는 조작 권한을 전부 닫는다(늦게 온 toolCall 포함 차단).
        if (isHardCancelRequest(norm)) {
            return Profile(
                raw = raw, normalized = norm, intent = Intent.EXECUTE, empty = false,
                allowedSideEffects = sideEffects, actionRequest = false, cancelStop = true
            )
        }
        val observeCue = hasAny(norm, OBSERVE_CUES) || hasAny(norm, LOCATION_QUESTION_CUES)
        val imperativeTail = endsWithAnyCompact(norm, IMPERATIVE_TAILS)
        val requestQuestion = hasAny(norm, REQUEST_QUESTION_CUES)
        val adviceQuestion = hasAny(norm, ADVICE_QUESTION_CUES)
        val questionMark = norm.endsWith("?") && !imperativeTail && !requestQuestion
        val questionTail = endsWithAnyCompact(norm, QUESTION_TAILS) && !requestQuestion
        // Round 3: 명시적 관찰 표지("읽어/설명해/뭐야")는 요청형 의문문보다 우선한다("이 글 읽어줄 수 있어?" → OBSERVE).
        val hasObserve = observeCue || ((questionMark || questionTail) && !requestQuestion)
        // 조언·허락 질문("지금 결제해도 돼?", "이거 삭제해도 될까?")에 게이트 부작용이 언급되면 실행하지 않고 답만 한다.
        val gatedMentioned = sideEffects.any { it in GATED_SIDE_EFFECTS }
        val hasStrongAction = if (adviceQuestion && gatedMentioned) false else hasAny(norm, STRONG_ACTION_CUES)
        if ((hasObserve && !hasStrongAction) || (adviceQuestion && gatedMentioned)) {
            return Profile(
                raw = raw, normalized = norm, intent = Intent.OBSERVE_ONLY, empty = false, observeOnly = true,
                allowsTap = false, allowsScroll = false, allowsSwipe = false, allowsOpenApp = false,
                allowsBack = false, allowsHome = false, allowsInput = false, allowsDraw = false,
                allowedSideEffects = emptySet()
            )
        }
        val tapCue = hasAny(norm, TAP_CUES)
        val openCue = hasAny(norm, OPEN_CUES)
        val scrollCue = hasAny(norm, SCROLL_CUES)
        val backCue = hasAny(norm, BACK_CUES)
        val homeCue = hasAny(norm, HOME_CUES)
        val drawPhraseCue = hasAny(norm, DRAW_PHRASE_CUES)
        val drawCue = drawPhraseCue || (hasAny(norm, DRAW_CUES) && !norm.contains("그리고"))
        val inputCue = hasAny(norm, INPUT_CUES) && !(drawCue && !hasAny(norm, STRICT_INPUT_CUES))
        val sideVerb = hasAny(norm, SIDE_EFFECT_REQUEST_VERBS)
        val nonDrawAction = tapCue || openCue || scrollCue || backCue || homeCue || inputCue || sideVerb
        if (drawCue && !nonDrawAction) {
            return Profile(
                raw = raw, normalized = norm, intent = Intent.DRAW, empty = false,
                allowsTap = false, allowsScroll = false, allowsSwipe = false,
                allowsOpenApp = false, allowsBack = true, allowsHome = false,
                allowsInput = false, allowsDraw = true,
                allowedSideEffects = sideEffects, actionRequest = true
            )
        }
        // v1.2.10-test (code 76): 동작 요청이 아닌 발화(잡담·평서문·상태 질문·배경음·깨진 STT)는 조작 도구 전부 차단.
        val actionRequest = hasStrongAction || requestQuestion || imperativeTail || isActionRequestUtterance(norm)
        if (!actionRequest) {
            return Profile(
                raw = raw, normalized = norm, intent = Intent.EXECUTE, empty = false,
                allowsTap = false, allowsScroll = false, allowsSwipe = false, allowsOpenApp = false,
                allowsBack = false, allowsHome = false, allowsInput = false, allowsDraw = false,
                allowedSideEffects = emptySet(), actionRequest = false, noActionRequest = true
            )
        }
        // EXECUTE — 동작 요청: 모든 동작 도구 허용(부작용 게이트·예산·스톨·요청 범위는 별도 적용).
        return Profile(
            raw = raw, normalized = norm, intent = Intent.EXECUTE, empty = false,
            allowedSideEffects = sideEffects, actionRequest = true, genericTapApproval = isGenericTapApproval(norm)
        )
    }

    // ------------------------------------------------------------------ 보조 판정/프로파일

    /**
     * 이 (정규화된) 발화에 명시적 실행 동사가 있는가(거부·취소 뒤 폴스루 판정 등).
     * v1.2.10 (code 74): PHOTO_ACTION_CUES 가 STRONG_ACTION_CUES 에 포함되므로 사진·촬영 요청도 행동 요청이다.
     * v1.2.10 (code 74, Gemini Round 2 P1): analyze() 를 다시 부르지 않는다(순환 의존 제거).
     * 관찰 질문("사진 찍어놓은 거 뭐야?")은 닫힌 명령형 큐에 걸리지 않고, analyze() 의 hasStrongAction 이
     * STRONG_ACTION_CUES 를 그대로 보므로 복합 발화("설명해주고 사진 찍어줘")는 EXECUTE 로 남는다.
     */
    fun isExplicitActionRequest(normalized: String): Boolean = hasAny(normalized, STRONG_ACTION_CUES)

    /** 취소·중지·뒤로 같은 멈춤 발화인가. */
    fun isCancelOrStopRequest(normalized: String): Boolean = hasAny(normalized, BACK_CUES)

    /**
     * v1.2.9-test (code 69): "그만/취소/하지마"처럼 작업 자체를 끝내는 순수 취소 발화.
     * 진행 중 목표(activeGoal)를 닫아 재연결 컨텍스트에 남지 않게 한다(뒤로/이전 같은 화면 이동 명령과 구분).
     * v1.2.9-test (code 69.1): "아니 취소", "아니야 그만", "아니 보내지 마" 같은 부정 접두/취소 어미도 포함.
     */
    fun isHardCancelRequest(text: String): Boolean {
        var c = compact(text).trimEnd('.', '!', '?', '~', ',')
        if (c.isEmpty()) return false
        for (p in listOf("아니야", "아니", "아냐")) {
            if (c.startsWith(p)) c = c.removePrefix(p)
        }
        if (c.isEmpty()) return false
        // v1.2.10-test (code 76, Gemini Round 1 F2): 후속 동작 절이 붙은 명령("이거 취소하고 다시 검색해줘", "그거 말고 ")
        //  은 중지가 아니라 새 요청·교정이다.
        if (COMPOUND_CLAUSE_MARKERS.any { c.contains(it) }) return false
        // 미디어·알람·주문 등 대상 제어 명령("음악 멈춰줘", "타이머 취소해", "알람 꺼")은 에이전트 중지가 아니다.
        if (CONTROLLED_TARGET_NOUNS.any { c.contains(it) }) return false
        val cues = listOf(
            "취소", "그만", "그만해", "그만해줘", "그만둬", "하지마", "하지마요", "하지마세요", "하지말",
            "중지", "중지해", "중단", "멈춰", "멈춰줘", "됐어", "됐어요", "됐다", "스탑", "stop", "cancel",
            "보내지마", "안보낼", "안돼", "안돼요", "놔둬", "관둬"
        )
        return cues.any { cue -> c == cue || c == cue + "해" || c == cue + "해줘" || c == cue + "해주세요" }
    }

    /** v1.2.10-test (code 76): 중지 뒤에 이어지는 복합 절 표지. */
    private val COMPOUND_CLAUSE_MARKERS: List<String> = listOf("하고", "말고", "대신", "그리고", "해서", "후에", "다음에", "그후")

    /** v1.2.10-test (code 76): 에이전트 중지와 구분해야 하는 대상 제어 명사(음악 끄기·타이머 취소 등). */
    private val CONTROLLED_TARGET_NOUNS: List<String> = listOf(
        "음악", "노래", "영상", "동영상", "타이머", "알람", "녹음", "주문", "구독", "결제", "재생", "플레이", "통화"
    )

    /**
     * v1.2.9-test (code 69.1 — Gemini Round 2 P0-1): "계속/다시/이어/하던/마저" 같은 **명시적 재개·재시도** 표현.
     * 완료(IDLE)된 작업을 되살릴 때는 단순 긍정("응/어/그래")이 아니라 이 표현이 있어야만 한다.
     */
    fun isExplicitResumeRequest(text: String): Boolean {
        val c = compact(text).trimEnd('.', '!', '?', '~', ',')
        if (c.isEmpty()) return false
        val cues = listOf("계속", "이어", "다시", "하던", "마저", "한번더", "진행")
        return cues.any { cue -> cue.isNotEmpty() && c.contains(cue) }
    }

    /** 조작을 막는 관찰 전용 프로파일(거부 뒤 멈춤 등). */
    fun observeOnlyProfile(raw: String): Profile {
        val norm = normalize(raw)
        return Profile(
            raw = raw, normalized = norm, intent = Intent.OBSERVE_ONLY, empty = norm.isEmpty(), observeOnly = true,
            allowsTap = false, allowsScroll = false, allowsSwipe = false, allowsOpenApp = false,
            allowsBack = false, allowsHome = false, allowsInput = false, allowsDraw = false,
            allowedSideEffects = emptySet(), actionRequest = false
        )
    }

    // ------------------------------------------------------------------ 도구 범위 판정

    val ACTION_TOOLS: Set<String> = linkedSetOf(
        "tap", "tap_id", "tap_text", "swipe", "scroll", "press_back", "press_home",
        "open_app", "input_text", "draw_path", "draw_shape", "execute_actions"
    )

    fun isActionTool(tool: String): Boolean = CommandDeduplicator.canonicalToolName(tool) in ACTION_TOOLS

    /** 열려는 앱 이름/패키지가 사용자 발화에 언급됐는지. */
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
            val group = aliasGroupOf(n) ?: aliasGroupOf(compact(raw).take(5))
            if (group != null && group.any { alias -> compact(alias).isNotEmpty() && c.contains(compact(alias)) }) return true
        }
        return false
    }

    val APP_ALIAS_GROUPS: List<List<String>> = listOf(
        listOf("인스타그램", "인스타", "instagram", "insta"),
        listOf("카카오톡", "카톡", "kakaotalk", "kakao"),
        listOf("유튜브", "유튭", "youtube"),
        listOf("유튜브뮤직", "유튜브 뮤직", "유튭뮤직", "youtubemusic"),
        listOf("배달의민족", "배민", "baemin", "baedal"),
        listOf("당근마켓", "당근", "karrot"),
        listOf("쿠팡", "coupang"),
        listOf("토스", "toss"),
        listOf("네이버", "naver"),
        listOf("디스코드", "디코", "discord"),
        listOf("크롬", "chrome"),
        listOf("지메일", "gmail"),
        listOf("틱톡", "tiktok"),
        listOf("넷플릭스", "넷플", "netflix"),
        listOf("카카오맵", "카맵", "kakaomap"),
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
        listOf("네이버지도", "네이버 지도", "네맵", "navermap"),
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
        listOf("페북", "페이스북", "facebook"),
        listOf("쿠팡플레이", "쿠플", "coupangplay"),
        listOf("챗지피티", "챗gpt", "chatgpt", "openai")
    )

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
        if (name in ACTION_TOOLS) {
            // v1.2.10-test (code 76): 중지 발화 · 비동작 발화 · 관찰 질문은 조작 도구 전부 차단.
            if (profile.cancelStop) return cancelStopBlock()
            if (profile.observeOnly) return observeOnlyBlock()
            if (profile.noActionRequest) return noActionBlock()
        }
        return when (name) {
            "tap", "tap_id", "tap_text" -> if (!profile.allowsTap) outOfScope("탭") else null
            "swipe" -> if (!profile.allowsSwipe) outOfScope("스와이프") else null
            "scroll" -> if (!profile.allowsScroll) outOfScope("스크롤") else null
            "input_text" -> {
                if (!profile.allowsInput) outOfScope("입력")
                else if (args?.submit == true &&
                    SideEffect.SEND !in profile.allowedSideEffects &&
                    SideEffect.SEARCH !in profile.allowedSideEffects &&
                    !profile.sendContextUnlocked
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
            "open_app" -> {
                if (!profile.allowsOpenApp && !mentionsApp(profile.normalized, args) &&
                    !hasAppContext(profile.normalized)
                ) {
                    outOfScope("앱 열기")
                } else if (profile.actionRequest && mentionsOtherAppOnly(profile.normalized, args)) {
                    // v1.2.10-test (code 76): 발화가 브랜드 앱을 지목했는데 다른 앱을 열려는 경우 차단.
                    otherAppBlock()
                } else null
            }
            "press_back" -> if (!profile.allowsBack) outOfScope("뒤로 가기") else null
            "press_home" -> if (!profile.allowsHome) outOfScope("홈 이동") else null
            "draw_path", "draw_shape" -> if (!profile.allowsDraw) outOfScope("그리기") else null
            else -> null
        }
    }

    /** v1.2.10-test (code 76): 발화가 브랜드 앱 A 를 지목했는데 open_app 인자가 A 가 아닐 때만 true. */
    private fun mentionsOtherAppOnly(normalizedUtterance: String, args: ToolIntentArgs?): Boolean {
        if (args == null) return false
        if (args.appName.isBlank() && args.packageName.isBlank()) return false
        val groups = strongAppGroupsMentioned(normalizedUtterance)
        if (groups.isEmpty()) return false
        if (groups.any { argsMatchAliasGroup(it, args) }) return false
        if (mentionsApp(normalizedUtterance, args)) return false
        return true
    }

    private fun outOfScope(what: String): Block = Block(
        reasonCode = REASON_OUT_OF_SCOPE,
        message = "이번 요청은 ${what}이 아니라 다른 동작만 요청했어요. 요청한 대상만 찾고, 없으면 짧게 알려 주세요.",
        nextAction = NEXT_FIND_TARGET,
        stopTurn = false,
        nextStepHint = "This action is outside what the user asked for in this turn. Do not improvise unrelated actions. Look at the latest ui_elements for the requested target; if it is not there, try one normal approach or tell the user in one short sentence — do not ask follow-up questions."
    )

    /** 탭 대상 하나에 대한 최종 검사(발화 문자열 버전) — 테스트·편의용. */
    fun evaluateTargetTap(utterance: String, target: Target): Block? = evaluateTargetTap(analyze(utterance), target)

    /**
     * 탭 대상 하나에 대한 최종 검사(부작용 게이트 + 관찰 전용 + DRAW 턴 탭 금지).
     * v1.2.9-test (code 67): 게이트는 GATED_SIDE_EFFECTS 5종만. 차단은 stopTurn=false(턴 잠금 없음).
     * v1.2.10-test (code 76): 중지·비동작·관찰 전용 차단 + 요청하지 않은 좋아요·리포스트·공유·팔로우 4종은
     *  **질문 없이** 차단(UNREQUESTED_SIDE_EFFECT). 요청했거나 대상 없는 순수 탭·승인이면 허용.
     */
    fun evaluateTargetTap(profile: Profile, target: Target): Block? {
        if (profile.empty) return null
        val blockedLabel = target.label
        if (profile.cancelStop) return cancelStopBlock().copy(blockedTarget = blockedLabel)
        if (profile.observeOnly) {
            return observeOnlyBlock().copy(blockedTarget = blockedLabel)
        }
        if (profile.noActionRequest) return noActionBlock().copy(blockedTarget = blockedLabel)
        if (!profile.allowsTap) {
            return outOfScope("탭").copy(blockedTarget = target.label)
        }
        val cat = classifyTarget(target) ?: return null
        if (cat in UNREQUESTED_SOCIAL_4) {
            if (cat in profile.allowedSideEffects) return null
            if (profile.genericTapApproval) return null
            return unrequestedSideEffectBlock(target, cat)
        }
        if (cat !in GATED_SIDE_EFFECTS) return null
        if (cat in profile.allowedSideEffects) return null
        if (cat == SideEffect.SEND && profile.sendContextUnlocked) return null
        val name = target.label.ifBlank { target.resId.ifBlank { target.iconHint } }.take(60)
        return Block(
            reasonCode = REASON_SIDE_EFFECT,
            message = ToolResultPolicy.sideEffectConfirmMessage(name, cat.id),
            nextAction = NEXT_CONFIRM_ONCE,
            stopTurn = false,
            nextStepHint = ToolResultPolicy.sideEffectConfirmHint(name, cat.id),
            blockedTarget = name,
            category = cat.id
        )
    }

    private fun observeOnlyBlock(): Block = Block(
        reasonCode = REASON_OBSERVE_ONLY,
        message = "화면 읽기 질문이라 조작하지 않았어요. 최신 화면·ui_elements를 읽어 바로 답하거나 highlight_screen만 쓰세요.",
        nextAction = NEXT_ANSWER_ONLY,
        stopTurn = true,
        nextStepHint = "This was a screen-reading question. Do NOT tap, swipe, scroll, or open apps. Answer immediately from the visible screen/ui_elements (highlight_screen is allowed). Do not ask the user back."
    )

    /** v1.2.10-test (code 76): 중지·취소 발화 뒤 어떤 조작도 차단. */
    fun cancelStopBlock(): Block = Block(
        reasonCode = REASON_CANCEL_STOP,
        message = "사용자가 멈추거나 취소했어요 — 어떤 동작도 하지 않았어요. 짧게 확인만 하고 새 요청을 기다리세요.",
        nextAction = NEXT_STOP_REPORT,
        stopTurn = true,
        nextStepHint = "The user told you to stop or cancel. Do NOT call any action tool. Reply with one short sentence acknowledging the stop and wait for the next request."
    )

    /** v1.2.10-test (code 76): 동작 요청이 아닌 발화(잡담·평서문·상태 질문·잡음) — 조작 없이 말로만 답한다. */
    fun noActionBlock(): Block = Block(
        reasonCode = REASON_NO_ACTION_REQUEST,
        message = "동작 요청이 아니에요 — 조작하지 않았어요. 누르거나 열지 말고 말로만 짧게 답하세요.",
        nextAction = NEXT_REPLY_ONLY,
        stopTurn = true,
        nextStepHint = "This turn did not ask for any device action (chatter, statement, question, or noise). Do NOT call action tools. Answer briefly in words from the visible screen if it is a screen question; act only after the user asks for an action."
    )

    /** v1.2.10-test (code 76): 이미 끝난 요청 뒤 새 요청 없이 들어온 toolCall — 잔존 권한으로 실행하지 않는다. */
    fun turnClosedBlock(): Block = Block(
        reasonCode = REASON_TURN_CLOSED,
        message = "지금은 사용자 요청이 진행 중이 아니에요 — 새 요청 없이 동작하지 않았어요. 방금 말한 요청이 있다면 그 전사가 도착한 뒤 그 요청만 처리하고, 없으면 짧게 결과만 말하거나 기다리세요.",
        nextAction = NEXT_STOP_REPORT,
        stopTurn = false,
        nextStepHint = "No user request is active right now (session just started, the previous request already ended, or it was interrupted). Do NOT call action tools on your own and do not guess. If the user has just spoken, wait for their complete transcript and act only on what they actually asked; otherwise reply with one short line about the result or wait for the next request."
    )

    /** v1.2.10-test (code 76): 요청하지 않은 좋아요·리포스트·공유·팔로우 탭 — 질문 없이 차단. */
    private fun unrequestedSideEffectBlock(target: Target, cat: SideEffect): Block {
        val name = target.label.ifBlank { target.resId.ifBlank { target.iconHint } }.take(60)
        return Block(
            reasonCode = REASON_UNREQUESTED_SIDE_EFFECT,
            message = "'$name'은(는) 요청하지 않은 동작이에요 — 누르지 않았어요. 사용자가 말한 동작만 하세요.",
            nextAction = NEXT_DO_REQUESTED_ONLY,
            stopTurn = false,
            nextStepHint = "This '$name' button is an unrequested ${cat.id} action — it did NOT run. Never tap like/repost/share/follow buttons the user did not ask for, and do not ask about them. Continue only with what the user actually asked, or stop and report in one short sentence.",
            blockedTarget = name,
            category = cat.id
        )
    }

    /** v1.2.10-test (code 76): 발화가 지목한 앱이 아닌 다른 앱 열기 차단. */
    private fun otherAppBlock(): Block = Block(
        reasonCode = REASON_OTHER_APP,
        message = "요청에 없는 다른 앱은 열지 않았어요. 사용자가 말한 앱만 여세요.",
        nextAction = NEXT_DO_REQUESTED_ONLY,
        stopTurn = false,
        nextStepHint = "open_app was blocked: the user named a different app in this request. Do not open another app — open only the app the user named, or continue with what the user asked. Do not ask follow-up questions."
    )

    // ------------------------------------------------------------------ 차단 응답 문구

    fun budgetBlock(limit: Int = MAX_ACTIONS_PER_TURN): Block = Block(
        reasonCode = REASON_BUDGET,
        message = "이번 요청에서 이미 ${limit}번 동작해서 더 이상 조작하지 않아요. 지금까지의 결과를 한두 문장으로 정직하게 말하세요.",
        nextAction = NEXT_STOP_REPORT,
        stopTurn = true,
        nextStepHint = "Turn action budget ($limit actions) is exhausted. Do not call more action tools. Give the user one short honest line about what is done and what is not — do not ask follow-up questions."
    )

    fun stallBlock(): Block = Block(
        reasonCode = REASON_STALL,
        message = "최근 ${MAX_NO_PROGRESS_STREAK}번 연속으로 화면이 바뀌지 않아 조작을 멈췄어요. 다른 버튼을 찍지 말고 실제 상태를 한 줄로 알리세요.",
        nextAction = NEXT_STOP_REPORT,
        stopTurn = true,
        nextStepHint = "No screen progress after $MAX_NO_PROGRESS_STREAK consecutive actions. STOP acting. Do not tap other buttons or swipe. Report the honest current state in one short sentence — do not ask follow-up questions."
    )

    fun lockedBlock(): Block = Block(
        reasonCode = REASON_LOCKED,
        message = "이번 요청의 조작은 이미 멈췄어요(잠금). 화면 정보만 읽고 현재 상태를 한 줄로 보고하세요.",
        nextAction = NEXT_STOP_REPORT,
        stopTurn = true,
        nextStepHint = "This turn's action tools are locked after a budget/stall/scope limit. Do NOT call action tools again in this turn. Reply with the actual state in one short sentence — do not ask follow-up questions."
    )

    fun repeatedBlockedBlock(messageSuffix: String): Block = Block(
        reasonCode = REASON_BLOCKED_STREAK,
        message = "막힌 동작이 반복돼 이번 요청의 조작을 멈췄어요. $messageSuffix",
        nextAction = NEXT_STOP_REPORT,
        stopTurn = true,
        nextStepHint = "The blocked call repeated $MAX_BLOCKED_ATTEMPTS times in this turn, so action tools are locked. STOP and report the actual state in one short sentence — do not ask follow-up questions."
    )
}

/**
 * v1.2.7-test (code 51): 한 사용자 턴의 상태(발화·의도·행동 수·무진전 연속·차단 연속·잠금)를 추적하는
 * 순수 Kotlin 트래커. ToolExecutor 가 toolCall 진입과 결과 처리에서 호출한다.
 *
 * v1.2.9-test (code 67): 수동적 추임새와 능동 긍정을 분리하고, 잠금/OBSERVE_ONLY 상속 교착을 없앴다.
 */
class ActionScopeTracker(
    private val maxActionsPerTurn: Int = ActionScopeGuard.MAX_ACTIONS_PER_TURN,
    private val maxNoProgressStreak: Int = ActionScopeGuard.MAX_NO_PROGRESS_STREAK,
    private val maxBlockedAttempts: Int = ActionScopeGuard.MAX_BLOCKED_ATTEMPTS,
    /** 확인 대기 TTL 판정용 시계(테스트에서 주입). */
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    private var utterance: String = ""
    private var profile: ActionScopeGuard.Profile = ActionScopeGuard.analyze("")
    private var actionsUsed: Int = 0
    private var noProgressStreak: Int = 0
    private var blockedStreak: Int = 0
    private var locked: Boolean = false
    private var inheritedProfile: Boolean = false
    /**
     * v1.2.9-test (code 69): 진행 중 작업(activeGoal)의 수명주기.
     *  - v1.2.8(code 57)은 마지막 발화를 `lastGoal` 에 무기한 보관해, 완료된 작업("아니몬한테 디엠 보내줘")이
     *    재연결(GoAway/폴백)마다 setup 프롬프트의 `[진행 중인 요청]` 으로 다시 주입됐다 → 다음 새 요청이 옛 목표를 이어받음.
     *  - 이제 `lastGoal` 텍스트는 로컬 이어가기("계속해") 해석용으로만 두고, 프롬프트/재연결 컨텍스트에는
     *    `goalStatus` 가 EXECUTING·AWAITING_CLARIFY·AWAITING_CONFIRM 인 동안만 노출한다(activeGoal).
     *    정상 턴 완료(onTurnCompleted)·바지인(onInterrupted)·취소·TTL 만료되면 IDLE 이 되어 주입되지 않는다.
     */
    private var lastGoal: String = ""
    /** v1.2.10-test (code 77): 부분 전사로 목표가 먼저 지워져도 정정·후속을 잇기 위한 직전 목표 백업(45초 후속 창). */
    private var lastGoalBackup: String = ""
    private var lastGoalBackupAtMs: Long = 0L
    /** v1.2.10-test (code 77): 정상 완료(onTurnCompleted→IDLE) 시각 — 완료 직후 40초 안의 후속 지시어("첫 번째 거" 등) 판정용. */
    private var goalCompletedAtMs: Long = 0L
    private var goalStatus: GoalStatus = GoalStatus.IDLE
    private var goalTurnId: Long = -1L
    private var goalUpdatedAtMs: Long = 0L
    /** 새 턴의 첫 조각이 맞장구였는지 — 다음 조각에서 진짜 요청이 이어지면 새 턴으로 초기화한다. */
    private var ackInherited: Boolean = false
    /** v1.2.10-test (code 76): 이번 사용자 턴의 조작 권한이 열려 있는가. 초기·턴 종료·인터럽트 뒤에는 닫힘(true). */
    private var turnClosed: Boolean = true
    /** v1.2.10-test (code 76): 모델이 던진 질문(AWAITING_CLARIFY)의 답으로 시작된 턴인가 — 원래 목표를 유지하고 EXECUTE 로 연다. */
    private var answerTurn: Boolean = false
    /** v1.2.10-test (code 76): 답변 턴이 이어서 처리할 원래 요청 텍스트. */
    private var answerGoalText: String = ""
    /** v1.2.10-test (code 76, Gemini Round 2 P1-1): 최근 실제 사용자 음성/전사 활동 시각(지연 전사 보류 판정용). */
    @Volatile private var lastUserSpeechAtMs: Long = 0L
    /** v1.2.10-test (code 76): 이번 턴 첫 전사가 들어온 시각. */
    @Volatile private var turnFirstTranscriptAtMs: Long = 0L
    /** 부작용 차단 뒤 대기 중인 확인 요청(단일 슬롯, TTL 45초). */
    private var pendingConfirmation: PendingConfirmationPolicy.Pending? = null
    /** 확인으로 1회 허용된 카테고리(그 턴 동안만 유지). */
    private var confirmedGrant: ActionScopeGuard.SideEffect? = null
    private var turnCounter: Long = 0L

    /** v1.2.9-test (code 67): input_text 가 성공한 턴과 그 패키지 — SEND 즉시 허용(전송 맥락) 판정. */
    private var lastInputTurnId: Long = -1L
    private var lastInputPackage: String = ""
    /** SEND 를 직접 발화("보내/전송…")로 허용한 마지막 턴 — "응/어" 이어가기에서도 1턴만 유지한다(Round 3). */
    private var sendRequestTurnId: Long = -1L

    /** v1.2.9-test (code 68): 못 알아들은 전송 문구 1회 확인 질문 대기 슬롯 / 확정된 문구. */
    private var clarifyPending: ClarifyRequest? = null
    private var clarifyConfirmedText: String = ""
    private var clarifyConfirmedTurnId: Long = -1L

    /** v1.2.9-test (code 68): 전송 전 1회 확인을 기다리는 문구(단일 슬롯). */
    data class ClarifyRequest(
        val text: String,
        val createdAtMs: Long,
        val turnId: Long
    )

    /** v1.2.9-test (code 69): 진행 중 작업의 상태 — 재연결 컨텍스트 주입 문구를 가른다. */
    enum class GoalStatus { IDLE, EXECUTING, AWAITING_CLARIFY, AWAITING_CONFIRM, INTERRUPTED }

    /** v1.2.9-test (code 69): 재연결 setup 에 조건부로만 주입되는 진행 중 작업. */
    data class ActiveGoal(
        val text: String,
        val status: GoalStatus,
        val turnId: Long,
        val updatedAtMs: Long
    )

    private fun setGoalExecutingLocked(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        lastGoal = t.take(240)
        goalStatus = GoalStatus.EXECUTING
        goalTurnId = turnCounter
        goalUpdatedAtMs = clock()
        // v1.2.10-test (code 77): 부분 전사("아니" → "아니 왼쪽")로 목표가 먼저 지워져도 정정·후속을 이어 갈 수 있게
        //  직전 목표 텍스트를 짧은 후속 창(FOLLOWUP_GOAL_TTL_MS) 동안 백업해 둔다.
        lastGoalBackup = lastGoal
        lastGoalBackupAtMs = goalUpdatedAtMs
        goalCompletedAtMs = 0L
    }

    private fun refreshGoalLocked() {
        val st = goalStatus
        if (st == GoalStatus.EXECUTING || st == GoalStatus.AWAITING_CLARIFY || st == GoalStatus.AWAITING_CONFIRM) {
            goalUpdatedAtMs = clock()
            if (lastGoal.isNotBlank()) {
                lastGoalBackup = lastGoal
                lastGoalBackupAtMs = goalUpdatedAtMs
            }
        }
    }

    /**
     * 이어가기 발화 — 최근 작업이면 다시 EXECUTING 으로 연다.
     *  - INTERRUPTED(바지인 직후)는 INTERRUPTED_GOAL_TTL_MS(40초) 안에서만, 완료(IDLE) 후 복원은 RESUME_GOAL_WINDOW_MS 이내만.
     */
     private fun resumeGoalLocked(): Boolean {
        if (lastGoal.isBlank()) return false
        val window = when (goalStatus) {
            GoalStatus.INTERRUPTED -> INTERRUPTED_GOAL_TTL_MS
            GoalStatus.AWAITING_CLARIFY, GoalStatus.AWAITING_CONFIRM -> AWAITING_GOAL_TTL_MS
            GoalStatus.EXECUTING -> ACTIVE_GOAL_TTL_MS
            else -> RESUME_GOAL_WINDOW_MS
        }
        if (goalUpdatedAtMs > 0L && clock() - goalUpdatedAtMs > window) {
            clearGoalLocked()
            return false
        }
        goalStatus = GoalStatus.EXECUTING
        goalTurnId = turnCounter
        goalUpdatedAtMs = clock()
        goalCompletedAtMs = 0L
        if (lastGoal.isNotBlank()) {
            lastGoalBackup = lastGoal
            lastGoalBackupAtMs = goalUpdatedAtMs
        }
        return true
    }

    /**
     * v1.2.9-test (code 69.1 — P0-1): 이어가기·긍정 발화에서 목표를 되살릴지 판정.
     *  - EXECUTING·AWAITING_*·INTERRUPTED: 같은 작업의 연속이므로 되살린다.
     *  - IDLE(이미 완료): 단순 긍정("응/어/그래")으로는 절대 되살리지 않고, "계속/다시/이어" 같은 명시적 재개 발화만 허용.
     *  - v1.2.10-test (code 76): 되살렸으면 true — true 일 때만 그 턴의 조작 권한을 연다.
     */
    private fun maybeResumeGoalLocked(t: String): Boolean {
        val explicit = ActionScopeGuard.isExplicitResumeRequest(t)
        return when (goalStatus) {
            GoalStatus.EXECUTING -> resumeGoalLocked()
            GoalStatus.AWAITING_CLARIFY, GoalStatus.AWAITING_CONFIRM -> resumeGoalLocked()
            // v1.2.10-test (code 76, Gemini Round 2 P2): 바지인(INTERRUPTED) 직후 우발적 "어/응" 추임새로는 되살리지 않는다.
            GoalStatus.INTERRUPTED -> if (explicit) resumeGoalLocked() else false
            GoalStatus.IDLE -> if (explicit) resumeGoalLocked() else false
        }
    }

    /**
     * 진행 중 목표를 비운다.
     * v1.2.10-test (code 77): [keepBackupForFollowUp] = true 면 직전 목표 텍스트를 45초 후속 창에 남긴다
     *  (승인 질문에 대한 "아니"가 부분 전사로 먼저 온 뒤 "왼쪽"으로 이어지는 경우, 관찰 질문 뒤가 아니라 중단·취소 뒤가 아닐 때만).
     */
    private fun clearGoalLocked(keepBackupForFollowUp: Boolean = false) {
        lastGoal = ""
        goalStatus = GoalStatus.IDLE
        goalTurnId = -1L
        goalUpdatedAtMs = 0L
        if (!keepBackupForFollowUp) lastGoalBackupAtMs = 0L
    }

    private fun activeGoalLocked(nowMs: Long): ActiveGoal? {
        val st = goalStatus
        if (st == GoalStatus.IDLE || lastGoal.isBlank()) return null
        val ttl = when (st) {
            GoalStatus.AWAITING_CLARIFY, GoalStatus.AWAITING_CONFIRM -> AWAITING_GOAL_TTL_MS
            GoalStatus.INTERRUPTED -> INTERRUPTED_GOAL_TTL_MS
            else -> ACTIVE_GOAL_TTL_MS
        }
        if (goalUpdatedAtMs > 0L && nowMs - goalUpdatedAtMs > ttl) {
            clearGoalLocked(keepBackupForFollowUp = true)
            return null
        }
        // 바지인 직후에는 재연결 컨텍스트로 주입하지 않는다(사용자가 중단/수정하려는 상황).
        if (st == GoalStatus.INTERRUPTED) return null
        return ActiveGoal(lastGoal, st, goalTurnId, goalUpdatedAtMs)
    }

    // ------------------------------------------------------------ v1.2.10-test (code 77): 후속 문맥(질문 답변·정정·지시어) 단일 경로

    /** 후속 판정에 쓰는 직전 목표 참조(활성 목표 우선, 없으면 45초 백업). */
    private data class FollowUpRef(val text: String, val atMs: Long, val awaitingQuestion: Boolean)

    private fun followUpRefLocked(nowMs: Long): FollowUpRef? {
        if (lastGoal.isNotBlank()) {
            return FollowUpRef(lastGoal, maxOf(goalUpdatedAtMs, goalCompletedAtMs), goalStatus == GoalStatus.AWAITING_CLARIFY)
        }
        if (lastGoalBackup.isNotBlank() && lastGoalBackupAtMs > 0L &&
            nowMs - lastGoalBackupAtMs <= ActionScopeTracker.BACKUP_GOAL_TTL_MS
        ) {
            return FollowUpRef(lastGoalBackup, lastGoalBackupAtMs, false)
        }
        return null
    }

    /** 발화가 스스로 새 브랜드 앱 + 강한 동작 동사를 가진 독립 새 요청인가("아니 유튜브 열어줘"). */
    private fun isIndependentNewCommand(p: ActionScopeGuard.Profile): Boolean =
        p.actionRequest && ActionScopeGuard.isExplicitActionRequest(p.normalized) &&
            ActionScopeGuard.strongAppGroupsMentioned(p.normalized).isNotEmpty()

    /**
     * v1.2.10-test (code 77): 짧은 답·정정·지시어를 직전 목표의 연장으로 여는 단일 경로.
     *  - [kind] = "answer": 모델이 질문(AWAITING_CLARIFY)하고 턴을 끝낸 뒤의 답변 — 원 요청 권한(고위험 4종 제외) 승계.
     *  - [kind] = "correction": "아니 왼쪽"/"그거 말고 위에 거" 정정 — 고위험 4종·SEND 비승계(Gemini Round 1).
     *  - [kind] = "deictic": "첫 번째 거"/"밑에 거" — 고위험 4종·SEND 비승계.
     *  genericTapApproval 은 항상 false(승인으로 좋아요·공유 차단이 풀리지 않게).
     */
    private fun openFollowUpLocked(t: String, p: ActionScopeGuard.Profile, ref: FollowUpRef, kind: String) {
        val now = clock()
        val prevUsable = !profile.empty && profile.actionRequest && !profile.observeOnly && !profile.noActionRequest
        val base = if (prevUsable) profile else ActionScopeGuard.analyze(ref.text)
        val opened = allAllowed(base)
        var kept = opened.allowedSideEffects - ActionScopeGuard.GATED_HIGH_RISK_4
        if (kind != "answer") kept = kept - ActionScopeGuard.SideEffect.SEND
        val merged = kept + p.allowedSideEffects
        val combined = (ref.text + " " + t).trim().take(240)
        answerGoalText = ref.text
        utterance = combined
        profile = opened.copy(
            raw = t,
            normalized = ActionScopeGuard.normalize(combined),
            allowedSideEffects = merged,
            sendContextUnlocked = sendContextNow() || (kind == "answer" && p.sendContextUnlocked) ||
                ActionScopeGuard.SideEffect.SEND in p.allowedSideEffects,
            genericTapApproval = false
        )
        if (ActionScopeGuard.SideEffect.SEND in merged) sendRequestTurnId = turnCounter
        inheritedProfile = true
        ackInherited = false
        answerTurn = true
        goalStatus = GoalStatus.EXECUTING
        goalTurnId = turnCounter
        goalUpdatedAtMs = now
        if (lastGoal.isBlank()) lastGoal = ref.text.take(240)
        goalCompletedAtMs = 0L
        turnClosed = false
    }

    /**
     * 후속 문맥 판정·적용(단일 지점) — onNewTurn 과 onUtterance(누적 자막) 가 공유한다.
     *  - 모델 질문 답변(AWAITING_CLARIFY, TTL 45초) / 정정("아니 왼쪽", 활성·완료·백업 45초) / 방향·순번 지시어(활성·40초 완료).
     *  - 관찰 질문·중지·독립 새 명령("아니 유튜브 열어줘")은 후속으로 가로채지 않는다.
     * @return true 면 후속 턴으로 열었으므로 일반 분류를 건너뛴다.
     */
    private fun tryOpenFollowUpLocked(t: String, p: ActionScopeGuard.Profile, independent: Boolean): Boolean {
        if (independent || p.empty || p.observeOnly || p.cancelStop) return false
        if (ActionScopeGuard.isHardCancelRequest(t)) return false
        if (isIndependentNewCommand(p)) return false
        val now = clock()
        val ref = followUpRefLocked(now) ?: return false
        // 1) 모델의 질문(AWAITING_CLARIFY)에 대한 답 — 원 요청·권한 유지(code 76 F4 그대로, TTL 만 45초).
        if (ref.awaitingQuestion && goalStatus == GoalStatus.AWAITING_CLARIFY && clarifyPending == null &&
            lastGoal.isNotBlank() && (goalUpdatedAtMs <= 0L || now - goalUpdatedAtMs <= AWAITING_GOAL_TTL_MS)
        ) {
            openFollowUpLocked(t, p, ref, "answer")
            return true
        }
        // 2) 정정("아니 왼쪽", "그거 말고 위에 거") — 정정 표지가 있고 활성·완료 목표 45초(백업은 같은 턴 복구용 5초) 안일 때만.
        val refWindow = if (lastGoal.isBlank()) BACKUP_GOAL_TTL_MS else FOLLOWUP_GOAL_TTL_MS
        val refFresh = ref.atMs > 0L && now - ref.atMs <= refWindow
        if (refFresh && ActionScopeGuard.hasCorrectionMarker(t) && ActionScopeGuard.isCorrectionPayload(t)) {
            openFollowUpLocked(t, p, ref, "correction")
            return true
        }
        // 3) 방향·위치·순번 지시어("첫 번째 거", "밑에 거") — 활성·방금 완료 목표(45초)일 때만. 백업은 읽지 않는다(중단 제외).
        if (ActionScopeGuard.isDeicticFollowUp(t)) {
            val activeRecent = (goalStatus == GoalStatus.EXECUTING || goalStatus == GoalStatus.AWAITING_CLARIFY ||
                goalStatus == GoalStatus.AWAITING_CONFIRM) && goalUpdatedAtMs > 0L &&
                now - goalUpdatedAtMs <= AWAITING_GOAL_TTL_MS
            val completedRecent = goalCompletedAtMs > 0L && now - goalCompletedAtMs <= FOLLOWUP_GOAL_TTL_MS
            if (activeRecent || completedRecent) {
                openFollowUpLocked(t, p, ref, "deictic")
                return true
            }
        }
        return false
    }

    /** v1.2.9-test (code 68): 발화가 불명확해 모델이 확인 질문을 하도록 막을 때 호출 — 대기 슬롯을 연다. */
    @Synchronized
    fun requestSendClarify(text: String, nowMs: Long) {
        clarifyPending = ClarifyRequest(text = text.trim().take(80), createdAtMs = nowMs, turnId = turnCounter)
        clarifyConfirmedText = ""
        clarifyConfirmedTurnId = -1L
        // v1.2.9-test (code 69): 확인 질문을 한 턴은 "사용자 답변 대기" 상태다(대기 전용 문구만 주입).
        // v1.2.9-test (code 69.1 — P0-1): lastGoal 이 비어 있으면 현재 발화(utterance)로 폴백한다.
        val goalText = lastGoal.ifBlank { utterance }.trim()
        if (goalText.isNotEmpty()) {
            if (lastGoal.isBlank()) lastGoal = goalText.take(240)
            goalStatus = GoalStatus.AWAITING_CLARIFY
            goalTurnId = turnCounter
            goalUpdatedAtMs = nowMs
        }
    }

    /** v1.2.9-test (code 68): 이 문구로의 전송 호출이 이미 확인 질문으로 허락됐는가(대기 중이면 false). */
    @Synchronized
    fun isSendTextConfirmed(text: String): Boolean {
        if (clarifyPending != null) return false
        if (clarifyConfirmedText.isEmpty()) return false
        if (clarifyConfirmedTurnId >= 0L && turnCounter - clarifyConfirmedTurnId > 1L) return false
        return ClarificationPolicy.sameText(clarifyConfirmedText, text)
    }

    @Synchronized
    fun pendingClarifyValue(): ClarifyRequest? = clarifyPending

    private fun applyClarifyConfirmed(cq: ClarifyRequest, t: String) {
        clarifyPending = null
        clarifyConfirmedText = cq.text
        clarifyConfirmedTurnId = turnCounter
        locked = false
        actionsUsed = 0
        noProgressStreak = 0
        blockedStreak = 0
        val base = if (profile.empty) ActionScopeGuard.analyze("") else profile
        val wasObserve = base.observeOnly || base.intent == ActionScopeGuard.Intent.OBSERVE_ONLY
        var kept = base.allowedSideEffects - ActionScopeGuard.GATED_HIGH_RISK_4
        val keepSend = sendContextNow() || (turnCounter - sendRequestTurnId) <= 1L
        if (!keepSend) kept = kept - ActionScopeGuard.SideEffect.SEND
        val next = if (wasObserve) allAllowed(base) else base
        profile = next.copy(
            raw = t,
            normalized = ActionScopeGuard.normalize(t),
            allowedSideEffects = kept,
            sendContextUnlocked = true
        )
        inheritedProfile = true
        ackInherited = false
        turnClosed = false
        answerTurn = false
        answerGoalText = ""
        // v1.2.9-test (code 69): 확인 후 실행 단계로 복귀.
        if (lastGoal.isNotBlank()) {
            goalStatus = GoalStatus.EXECUTING
            goalTurnId = turnCounter
            goalUpdatedAtMs = clock()
        }
    }

    private fun sendContextNow(): Boolean = (turnCounter - lastInputTurnId) in 0L..1L

    /** v1.2.9-test (code 67): input_text 성공 기록 — 같은/직전 턴의 SEND(전송 버튼)를 전송 맥락으로 허용한다. */
    @Synchronized
    fun recordInputText(packageName: String = "") {
        lastInputTurnId = turnCounter
        if (packageName.isNotBlank()) lastInputPackage = packageName.trim()
        profile = profile.copy(sendContextUnlocked = true)
        // v1.2.9-test (code 68): 확인 문구 1회 허용은 한 번 쓰면 소모된다.
        clarifyConfirmedText = ""
        clarifyPending = null
        // v1.2.9-test (code 69): 다단계 작업 중 도구가 진행됐으니 진행 중 목표의 TTL 을 갱신한다.
        refreshGoalLocked()
    }

    @Synchronized
    fun isSendContextUnlocked(packageName: String = ""): Boolean {
        if (!sendContextNow()) return false
        val pkg = packageName.trim()
        if (pkg.isEmpty() || lastInputPackage.isEmpty()) return true
        return pkg.equals(lastInputPackage, ignoreCase = true)
    }

    private fun allAllowed(p: ActionScopeGuard.Profile): ActionScopeGuard.Profile = p.copy(
        intent = ActionScopeGuard.Intent.EXECUTE, observeOnly = false,
        noActionRequest = false, cancelStop = false, actionRequest = true,
        // v1.2.10-test (code 76, Gemini Round 2 P0-1): 승인·이어가기에서 genericTapApproval 을 열지 않는다 —
        //  열면 F6(소셜 4종 차단)이 통째로 무력화된다. 순수 지시 탭("그거 눌러줘") 판정만 true.
        genericTapApproval = false,
        allowsTap = true, allowsScroll = true, allowsSwipe = true, allowsOpenApp = true,
        allowsBack = true, allowsHome = true, allowsInput = true, allowsDraw = true
    )

    /**
     * 새 사용자 턴.
     *  1) 대기 중 확인이 있으면 먼저 판정한다(긍정 1회 → 그 카테고리 허용 + 잠금 해제).
     *  2) 수동적 추임새("아/음/오/아하") → 잠금·카운터만 해제, 프로파일(observeOnly 포함) 유지.
     *  3) 능동 긍정("응/어/해/눌러/그걸로")·이어가기 → 잠금·카운터 해제, observeOnly→EXECUTE 승격,
     *     고위험 4종 권한은 상속에서 제거.
     *  4) 일반 발화 → 새로 분석.
     */
    @Synchronized
    fun onNewTurn(text: String, repeatAllowed: Boolean = false, independent: Boolean = false) {
        val t = text.trim()
        turnCounter += 1L
        if (t.isNotEmpty()) {
            val nowSpeech = clock()
            lastUserSpeechAtMs = nowSpeech
            turnFirstTranscriptAtMs = nowSpeech
        }
        // v1.2.10-test (code 77, Gemini Round 2 P1): 빠른 실행 칩(independent)은 항상 독립 새 요청이다 —
        //  승인·확인·질문 대기 슬롯과 직전 목표·백업·답변 문맥을 먼저 전부 폐기해 옛 작업을 승인하거나 답으로 소비하지 않는다.
        if (independent) {
            pendingConfirmation = null
            confirmedGrant = null
            clarifyPending = null
            clarifyConfirmedText = ""
            clarifyConfirmedTurnId = -1L
            lastGoal = ""
            lastGoalBackup = ""
            lastGoalBackupAtMs = 0L
            goalStatus = GoalStatus.IDLE
            goalCompletedAtMs = 0L
            goalUpdatedAtMs = 0L
            answerTurn = false
            answerGoalText = ""
            inheritedProfile = false
            ackInherited = false
        }
        val pending = pendingConfirmation
        if (pending != null) {
            // Round 3: STT 첫 조각이 "음/아" 같은 수동 추임새만이면 대기 슬롯을 보존한다(뒤 조각이 "음, 응 눌러" 로 이어진다).
            if (ActionScopeGuard.isPassiveBackchannel(t)) {
                locked = false
                actionsUsed = 0
                noProgressStreak = 0
                blockedStreak = 0
                ackInherited = false
                return
            }
            val decision = PendingConfirmationPolicy.evaluate(pending, t, clock())
            when (decision.outcome) {
                PendingConfirmationPolicy.Outcome.CONFIRMED -> {
                    applyConfirmed(decision.grantedEffect, t)
                    return
                }
                PendingConfirmationPolicy.Outcome.DENIED -> {
                    pendingConfirmation = null
                    confirmedGrant = null
                    val analyzed = ActionScopeGuard.analyze(t)
                    // v1.2.10-test (code 77): "아니 왼쪽" 같은 리다이렉트 정정은 확인 거부로 닫지 않고
                    //  아래 후속 정정 경로에서 처리한다(승인 슬롯은 이미 폐기 — 고위험 권한 비승계).
                    val redirectCorrection = !independent && !analyzed.observeOnly &&
                        ActionScopeGuard.hasCorrectionMarker(t) && ActionScopeGuard.isCorrectionPayload(t) &&
                        !ActionScopeGuard.isHardCancelRequest(t) &&
                        followUpRefLocked(clock()) != null
                    // 거부("아니/취소/하지마")는 새 실행 요청이 아니면 조작을 막고 멈춘다(폴스루로 다른 버튼을 누르지 않게).
                    if (!redirectCorrection && (!ActionScopeGuard.isExplicitActionRequest(analyzed.normalized) ||
                            ActionScopeGuard.isCancelOrStopRequest(analyzed.normalized))
                    ) {
                        utterance = t
                        actionsUsed = 0
                        noProgressStreak = 0
                        blockedStreak = 0
                        locked = false
                        profile = ActionScopeGuard.observeOnlyProfile(t).copy(sendContextUnlocked = sendContextNow())
                        inheritedProfile = false
                        ackInherited = false
                        turnClosed = false
                        answerTurn = false
                        answerGoalText = ""
                        // v1.2.9-test (code 69): 거부된 작업은 진행 중 목표가 아니다.
                        // v1.2.10-test (code 77): 단독 "아니"는 부분 전사일 수 있어 직전 목표를 45초 백업으로 남긴다("아니"→"아니 왼쪽").
                        clearGoalLocked(keepBackupForFollowUp = ActionScopeGuard.isBareDenialPrefix(t))
                        return
                    }
                    // "아니 그거 말고 두 번째 눌러"·"아니 왼쪽" 처럼 새 내용이 있으면 아래로 계속.
                }
                PendingConfirmationPolicy.Outcome.NONE -> {
                    pendingConfirmation = null
                    confirmedGrant = null
                    // 무관한 새 발화 → 일반 분류로 진행(잠금 상속 금지).
                }
            }
        } else {
            confirmedGrant = null
        }
        // 2) 수동적 추임새 — observeOnly 유지, 잠금만 해제.
        if (ActionScopeGuard.isPassiveBackchannel(t)) {
            locked = false
            actionsUsed = 0
            noProgressStreak = 0
            blockedStreak = 0
            ackInherited = false
            return
        }
        // 1.5) v1.2.9-test (code 68): 못 알아들은 전송 문구에 대한 1회 확인 질문의 답변 처리.
        //  v1.2.9-test (code 68.4): "아니 <새 내용>" 정정은 종료하지 않고 SEND 맥락을 유지한 새 요청으로 보낸다(R2-04).
        var clarifyCorrection = false
        val cq = clarifyPending
        if (cq != null) {
            val expired = cq.createdAtMs > 0L && clock() - cq.createdAtMs > ClarificationPolicy.CONFIRM_TTL_MS
            if (!expired) {
                val clarifyMentions = ActionScopeGuard.sideEffectsMentioned(ActionScopeGuard.normalize(t))
                val otherSideEffect = clarifyMentions.any { it != ActionScopeGuard.SideEffect.SEND }
                if (!otherSideEffect && ClarificationPolicy.isConfirmReply(t)) {
                    applyClarifyConfirmed(cq, t)
                    return
                }
                if (ClarificationPolicy.isClarifyDenyReply(t)) {
                    clarifyPending = null
                    clarifyConfirmedText = ""
                    if (ActionScopeGuard.isCorrectionPayload(t)) {
                        clarifyCorrection = true
                    } else {
                        utterance = t
                        actionsUsed = 0
                        noProgressStreak = 0
                        blockedStreak = 0
                        locked = false
                        profile = ActionScopeGuard.observeOnlyProfile(t).copy(sendContextUnlocked = sendContextNow())
                        inheritedProfile = false
                        ackInherited = false
                        turnClosed = false
                        answerTurn = false
                        answerGoalText = ""
                        // v1.2.9-test (code 69): 확인 질문을 거부한 작업은 닫는다.
                        // v1.2.10-test (code 77): 단독 "아니"는 부분 전사일 수 있어 백업을 남긴다.
                        clearGoalLocked(keepBackupForFollowUp = ActionScopeGuard.isBareDenialPrefix(t))
                        return
                    }
                }
            }
            if (!clarifyCorrection) {
                // 만료됐거나 무관한 새 발화 → 대기 슬롯만 해제하고 일반 분류로 진행.
                clarifyPending = null
                clarifyConfirmedText = ""
            }
        }
        // 3) 능동 긍정·이어가기 — 이전 프로파일을 이어받되 observeOnly 는 EXECUTE 로 승격, 고위험 4종은 제거.
        //    SEND 는 전송 맥락(input_text 직후) 또는 SEND 발화 직후 1턴까지만 유지한다(Round 3: 무기한 상속 방지).
        //    v1.2.10-test (code 76): 진행 중인 작업(EXECUTING/AWAITING/INTERRUPTED TTL)이나 명시적 재개
        //    ("계속/다시/이어/하던/마저/한번더/진행", 완료 후 180초)일 때만 권한을 연다 — 완료된 턴 뒤의
        //    "어/응"·추임새·깨진 STT 는 맞장구로만 두고 어떤 도구도 열지 않는다.
        //    v1.2.10-test (code 77): independent(빠른 실행 칩)는 질문 답변·정정으로 합치지 않고 항상 독립 새 요청으로 연다.
        if (!independent && (ActionScopeGuard.isActiveAffirmative(t) || ActionScopeGuard.isContinuationRequest(t) || ActionScopeGuard.isPureAck(t))) {
            locked = false
            actionsUsed = 0
            noProgressStreak = 0
            blockedStreak = 0
            val resuming = maybeResumeGoalLocked(t)
            if (!resuming) {
                // 활동 중인 작업 없음: 맞장구는 기존 프로파일·turnClosed 를 그대로 둔다(권한 열지 않음).
                ackInherited = true
                inheritedProfile = false
                answerTurn = false
                return
            }
            val base = if (profile.empty) ActionScopeGuard.analyze("") else profile
            val wasObserve = base.observeOnly || base.intent == ActionScopeGuard.Intent.OBSERVE_ONLY
            var kept = base.allowedSideEffects - ActionScopeGuard.GATED_HIGH_RISK_4
            val keepSend = sendContextNow() || (turnCounter - sendRequestTurnId) <= 1L
            if (!keepSend) kept = kept - ActionScopeGuard.SideEffect.SEND
            val next = if (wasObserve) allAllowed(base) else base
            profile = next.copy(
                raw = t,
                normalized = ActionScopeGuard.normalize(t),
                allowedSideEffects = kept,
                sendContextUnlocked = sendContextNow(),
                cancelStop = false,
                noActionRequest = false,
                actionRequest = true,
                genericTapApproval = ActionScopeGuard.isGenericTapApproval(ActionScopeGuard.normalize(t)) || base.genericTapApproval
            )
            inheritedProfile = true
            ackInherited = true
            turnClosed = false
            // v1.2.9-test (code 69.1 — P0-1): 진행 중·인터럽트된 작업만 이어가기로 되살리고, 완료(IDLE)된 작업은
            //  "계속/다시/이어" 같은 명시적 재개 발화일 때만 복원한다(단순 "응/어"로 옛 목표 부활 금지).
            return
        }
        // 4) 일반 새 요청.
        ackInherited = false
        actionsUsed = 0
        noProgressStreak = 0
        blockedStreak = 0
        locked = false
        val prev = profile
        val p = ActionScopeGuard.analyze(t)
        // 4-pre) v1.2.10-test (code 77): 후속 문맥 단일 경로 — 모델 질문 답변(AWAITING_CLARIFY, TTL 45초),
        //        정정("아니 왼쪽"/"그거 말고 위에 거", 45초), 방향·순번 지시어("첫 번째 거"/"밑에 거", 40초)를
        //        원 요청·허용을 유지한 채 이어서 실행한다. 고위험 4종·정정 시 SEND 는 승계하지 않고 genericTapApproval=false.
        if (!clarifyCorrection && tryOpenFollowUpLocked(t, p, independent)) return
        answerTurn = false
        answerGoalText = ""
        utterance = t
        val keepEffects = !prev.empty && repeatAllowed && p.actionRequest && p.allowedSideEffects.isEmpty() && prev.allowedSideEffects.isNotEmpty()
        profile = when {
            clarifyCorrection -> allAllowed(p).copy(
                allowedSideEffects = (p.allowedSideEffects + prev.allowedSideEffects) - ActionScopeGuard.GATED_HIGH_RISK_4,
                sendContextUnlocked = true
            )
            keepEffects -> p.copy(allowedSideEffects = prev.allowedSideEffects - ActionScopeGuard.GATED_HIGH_RISK_4)
            else -> p
        }.copy(sendContextUnlocked = sendContextNow() || clarifyCorrection)
        if (clarifyCorrection || ActionScopeGuard.SideEffect.SEND in profile.allowedSideEffects) sendRequestTurnId = turnCounter
        inheritedProfile = keepEffects || clarifyCorrection
        // v1.2.10-test (code 76): 발화가 비어 있으면(전사 없음 → empty 프로파일) 권한을 열지 않는다.
        turnClosed = p.empty
        // v1.2.9-test (code 69): 새 독립 요청은 지금 진행 중인 작업으로 등록(이전 작업은 대체).
        //  - 반복 요청(keepEffects)은 직전 목표 텍스트를 유지하고 TTL 만 갱신.
        //  - 순수 취소("그만/취소/하지마")·비동작 발화·관찰 질문은 진행 중 작업을 닫는다(권한은 profile 이 막는다).
        //  - v1.2.10-test (code 77): 단독 "아니" 부분 전사·관찰 질문은 clearGoalLocked(keepBackup=false) 로 백업을 끊는다.
        when {
            p.cancelStop || ActionScopeGuard.isHardCancelRequest(t) -> clearGoalLocked()
            !clarifyCorrection && (p.noActionRequest || p.observeOnly) -> clearGoalLocked(
                keepBackupForFollowUp = p.noActionRequest && ActionScopeGuard.isBareDenialPrefix(t)
            )
            clarifyCorrection || !keepEffects -> setGoalExecutingLocked(t)
            else -> refreshGoalLocked()
        }
    }

    /** 확인(CONFIRMED) 결과를 한 턴 상태에 반영한다(onNewTurn·onUtterance 공용). */
    private fun applyConfirmed(grant: ActionScopeGuard.SideEffect?, t: String) {
        pendingConfirmation = null
        confirmedGrant = grant
        utterance = t
        actionsUsed = 0
        noProgressStreak = 0
        blockedStreak = 0
        locked = false
        val effects = if (grant != null) profile.allowedSideEffects + grant else profile.allowedSideEffects
        profile = allAllowed(profile).copy(
            raw = t,
            normalized = ActionScopeGuard.normalize(t),
            allowedSideEffects = effects,
            sendContextUnlocked = sendContextNow()
        )
        inheritedProfile = true
        ackInherited = false
        turnClosed = false
        answerTurn = false
        answerGoalText = ""
        // v1.2.9-test (code 69): 승인됨 — 진행 중 작업으로 복귀.
        if (lastGoal.isNotBlank()) {
            goalStatus = GoalStatus.EXECUTING
            goalTurnId = turnCounter
            goalUpdatedAtMs = clock()
        }
    }

    /** 같은 턴의 자막이 누적될 때마다 전체 발화로 프로파일을 갱신한다(카운터·잠금은 유지). */
    @Synchronized
    fun onUtterance(text: String) {
        val t = text.trim()
        if (t.isEmpty() || ActionScopeGuard.isPureAck(t) || ActionScopeGuard.isPassiveBackchannel(t)) return
        lastUserSpeechAtMs = clock()
        // v1.2.9-test (code 68): 확인 질문 대기 중 누적 자막이 이어지면 여기서 답을 판정한다("음" 첫 조각 뒤 "음, 응").
        val cq = clarifyPending
        if (cq != null) {
            val expired = cq.createdAtMs > 0L && clock() - cq.createdAtMs > ClarificationPolicy.CONFIRM_TTL_MS
            if (!expired) {
                val clarifyMentions = ActionScopeGuard.sideEffectsMentioned(ActionScopeGuard.normalize(t))
                val otherSideEffect = clarifyMentions.any { it != ActionScopeGuard.SideEffect.SEND }
                if (!otherSideEffect && ClarificationPolicy.isConfirmReply(t)) {
                    applyClarifyConfirmed(cq, t)
                    return
                }
                if (ClarificationPolicy.isClarifyDenyReply(t)) {
                    clarifyPending = null
                    clarifyConfirmedText = ""
                    if (ActionScopeGuard.isCorrectionPayload(t)) {
                        // 정정 발화: SEND 맥락을 유지한 새 요청으로 반영한다(종료 금지).
                        utterance = t
                        val prevEffects = profile.allowedSideEffects
                        val p = ActionScopeGuard.analyze(t)
                        profile = allAllowed(p).copy(
                            allowedSideEffects = (p.allowedSideEffects + prevEffects) - ActionScopeGuard.GATED_HIGH_RISK_4,
                            sendContextUnlocked = true
                        )
                        sendRequestTurnId = turnCounter
                        inheritedProfile = true
                        ackInherited = false
                        setGoalExecutingLocked(t)
                        return
                    }
                    utterance = t
                    profile = ActionScopeGuard.observeOnlyProfile(t)
                    inheritedProfile = false
                    ackInherited = false
                    clearGoalLocked()
                    return
                }
            }
            clarifyPending = null
            clarifyConfirmedText = ""
        }
        // Round 3: 확인 대기 중 누적 자막이 이어지면 여기서 다시 판정한다("음" 첫 조각으로 슬롯이 살아남은 뒤 "음, 응 눌러").
        val pend = pendingConfirmation
        if (pend != null) {
            val d = PendingConfirmationPolicy.evaluate(pend, t, clock())
            when (d.outcome) {
                PendingConfirmationPolicy.Outcome.CONFIRMED -> {
                    applyConfirmed(d.grantedEffect, t)
                    return
                }
                PendingConfirmationPolicy.Outcome.DENIED -> {
                    pendingConfirmation = null
                    confirmedGrant = null
                    clearGoalLocked()
                }
                PendingConfirmationPolicy.Outcome.NONE -> {
                    // 아직 추임새·미완성 조각이면 대기 유지, 내용이 있는 무관한 발화면 새 요청으로 넘긴다.
                    pendingConfirmation = null
                    confirmedGrant = null
                }
            }
        }
        utterance = t
        if (answerTurn) {
            // v1.2.10-test (code 76): 모델 질문의 답이 누적되는 중 — 원래 요청 텍스트·허용을 유지한 채 구체화한다.
            val analyzedAnswer = ActionScopeGuard.analyze(t)
            if (analyzedAnswer.cancelStop || ActionScopeGuard.isHardCancelRequest(t)) {
                answerTurn = false
                answerGoalText = ""
                profile = analyzedAnswer.copy(sendContextUnlocked = sendContextNow())
                turnClosed = false
                clearGoalLocked()
                return
            }
            if (!analyzedAnswer.observeOnly) {
                val opened = allAllowed(profile)
                val merged = (opened.allowedSideEffects - ActionScopeGuard.GATED_HIGH_RISK_4) + analyzedAnswer.allowedSideEffects
                val combined = (answerGoalText + " " + t).trim().take(240)
                utterance = combined
                profile = opened.copy(
                    raw = t,
                    normalized = ActionScopeGuard.normalize(combined),
                    allowedSideEffects = merged,
                    sendContextUnlocked = sendContextNow() || profile.sendContextUnlocked,
                    // v1.2.10-test (code 77, Gemini Round 1 P0): 답변 자막("어"/"그걸로")으로 genericTapApproval 을 열지 않는다.
                    genericTapApproval = false
                )
                turnClosed = false
                inheritedProfile = true
                return
            }
            answerTurn = false
            answerGoalText = ""
        }
        if (inheritedProfile && ActionScopeGuard.isContinuationRequest(t)) {
            // 아직 이어가기·재개 발화가 누적 중 — 상속한 이전 프로파일을 유지한다(raw/normalized만 갱신).
            profile = profile.copy(raw = t, normalized = ActionScopeGuard.normalize(t), sendContextUnlocked = sendContextNow())
            confirmedGrant?.let { g ->
                if (g !in profile.allowedSideEffects) {
                    profile = profile.copy(allowedSideEffects = profile.allowedSideEffects + g)
                }
            }
            maybeResumeGoalLocked(t)
            return
        }
        if (ackInherited) {
            // 첫 조각이 "어"였고 뒤이어 실제 요청이 이어졌다 — 이전 턴 잠금이 새 요청을 막지 않게 초기화.
            ackInherited = false
            actionsUsed = 0
            noProgressStreak = 0
            blockedStreak = 0
            locked = false
            inheritedProfile = false
        }
        val analyzed = ActionScopeGuard.analyze(t)
        // v1.2.10-test (code 77): 부분 전사("아니" → "아니 왼쪽")로 목표가 닫힌 뒤 누적 자막이 정정·지시어가 되면 후속으로 잇는다.
        if (!inheritedProfile && tryOpenFollowUpLocked(t, analyzed, independent = false)) return
        val hadSendCtx = profile.sendContextUnlocked && sendContextNow()
        val grant = confirmedGrant
        profile = if (grant != null) {
            // Round 3: 확인으로 허용된 카테고리는 누적 발화가 조금 바뀌어도 합집합으로 유지한다.
            val merged = (profile.allowedSideEffects - ActionScopeGuard.GATED_HIGH_RISK_4 - setOfNotNull(grant)) +
                analyzed.allowedSideEffects + setOfNotNull(grant)
            analyzed.copy(allowedSideEffects = merged, sendContextUnlocked = hadSendCtx)
        } else {
            analyzed.copy(sendContextUnlocked = hadSendCtx)
        }
        inheritedProfile = false
        turnClosed = analyzed.empty
        if (analyzed.actionRequest && !analyzed.observeOnly && !analyzed.cancelStop && !analyzed.noActionRequest) {
            // v1.2.10-test (code 76): 같은 턴 누적 자막이 실제 동작 요청으로 확정되면, 앞선 비동작·관찰 차단으로
            //  잠긴 잠금을 풀고 질문-답변 턴 표시를 지운다(요청은 정상 실행되게).
            if (profile.observeOnly.not() && profile.noActionRequest.not()) {
                locked = false
            }
            answerTurn = false
            answerGoalText = ""
        }
        // v1.2.9-test (code 69): 같은 턴 안의 누적 발화가 확정되면 그 문장을 진행 중 요청으로 반영한다.
        // v1.2.10-test (code 76): 중지·비동작·관찰 발화는 목표를 닫는다(프로파일이 조작을 막는다).
        when {
            analyzed.cancelStop || ActionScopeGuard.isHardCancelRequest(t) -> clearGoalLocked()
            analyzed.noActionRequest || analyzed.observeOnly -> clearGoalLocked(
                keepBackupForFollowUp = analyzed.noActionRequest && ActionScopeGuard.isBareDenialPrefix(t)
            )
            else -> setGoalExecutingLocked(t)
        }
    }

    @Synchronized fun currentUtterance(): String = utterance

    /**
     * v1.2.9-test (code 69): 재연결 setup 컨텍스트에 넣을 수 있는 **지금 진행 중인 작업의 텍스트**.
     * 완료·중단·취소·TTL 만료된 작업은 "" — 이전 요청이 새 요청의 목표로 재주입되지 않는다.
     */
    @Synchronized fun currentGoal(nowMs: Long = clock()): String = activeGoalLocked(nowMs)?.text.orEmpty()

    /** v1.2.9-test (code 69): 진행 중 작업의 상태 이름(EXECUTING/AWAITING_CLARIFY/AWAITING_CONFIRM). 없으면 "". */
    @Synchronized fun currentGoalStatus(nowMs: Long = clock()): String = activeGoalLocked(nowMs)?.status?.name.orEmpty()

    /** 현재 진행 중인(재연결 컨텍스트로 주입할 수 있는) 작업. 없으면 null. */
    @Synchronized fun activeGoalValue(nowMs: Long = clock()): ActiveGoal? = activeGoalLocked(nowMs)

    /**
     * v1.2.10-test (code 77): 목표·맥락 카드용 — 지금 기억하고 있는 목표와 상태 코드.
     *  - 활성 목표(EXECUTING/AWAITING_*): 그대로. INTERRUPTED: 45초 안이면 중단된 목표 표시.
     *  - IDLE 이지만 방금 완료(45초 안): 같은 목표를 DONE 으로 표시. 그 밖의 복구 백업(45초)도 text 로 보인다.
     *  - 아무것도 없으면 ("", "") — UI 는 카드에 "기억 중인 목표 없음"을 표시한다.
     */
    @Synchronized
    fun contextGoal(nowMs: Long = clock()): Pair<String, String> {
        val text = when {
            goalStatus != GoalStatus.IDLE && lastGoal.isNotBlank() -> lastGoal
            goalCompletedAtMs > 0L && lastGoal.isNotBlank() && nowMs - goalCompletedAtMs <= FOLLOWUP_GOAL_TTL_MS -> lastGoal
            lastGoalBackupAtMs > 0L && lastGoalBackup.isNotBlank() && nowMs - lastGoalBackupAtMs <= FOLLOWUP_GOAL_TTL_MS -> lastGoalBackup
            else -> ""
        }
        if (text.isBlank()) return "" to ""
        val code = when {
            goalStatus == GoalStatus.IDLE && lastGoal.isBlank() -> "INTERRUPTED"
            goalStatus == GoalStatus.IDLE -> "DONE"
            else -> goalStatus.name
        }
        return text to code
    }

    /**
     * v1.2.9-test (code 69): 모델 턴이 정상 종료(turnComplete)됐을 때 호출.
     *  - 확인 질문(clarifyPending)·부작용 승인(pendingConfirmation) 대기 중이거나 배치 체크리스트에 남은 단계가 있으면
     *    "진행 중"을 유지한다(사용자 답을 기다리는 상태).
     *  - 그 밖에는 작업이 끝난 것이므로 IDLE — 재연결 때 이전 작업이 다시 주입되지 않는다.
     */
    @Synchronized
    fun onTurnCompleted(keepForPendingWork: Boolean = false) {
        val awaiting = clarifyPending != null || pendingConfirmation != null
        if (goalStatus != GoalStatus.IDLE) {
            if (awaiting || keepForPendingWork) {
                if (goalStatus == GoalStatus.EXECUTING) {
                    goalStatus = if (pendingConfirmation != null) GoalStatus.AWAITING_CONFIRM
                    else if (clarifyPending != null) GoalStatus.AWAITING_CLARIFY
                    else GoalStatus.EXECUTING
                }
                goalUpdatedAtMs = clock()
            } else {
                goalStatus = GoalStatus.IDLE
                // v1.2.10-test (code 77): 정상 완료 시각 — 완료 직후 40초 안의 후속 지시어("첫 번째 거"·"밑에 거") 판정용.
                goalCompletedAtMs = clock()
            }
        }
        // v1.2.10-test (code 76, Gemini Round 1 RC-10): 턴 정상 종료 — 조작 권한을 닫는다.
        //  사용자 답을 기다리는 AWAITING_*(질문·승인·확인 슬롯)에서도 닫는다: 답이 오면 onNewTurn 의 승인·답변 경로가 연다.
        //  keepForPendingWork(클라이언트 넛지·정정·배치 잔여)만 같은 요청의 연속으로 보고 권한을 유지한다.
        if (!keepForPendingWork) {
            turnClosed = true
            answerTurn = false
            answerGoalText = ""
        }
    }

    /**
     * v1.2.10-test (code 76, Gemini Round 2 P1-1): 마이크에서 실제 사용자 음성이 감지됐을 때 서비스가 알린다.
     *  - 지연/부분 전사 레이스에서 toolCall 이 먼저 와도 잠시(최대 [ActionScopeGuard] 보류 창) 기다릴 수 있게 한다.
     */
    fun noteUserSpeechActivity() {
        lastUserSpeechAtMs = clock()
    }

    /** v1.2.10-test (code 76, Gemini Round 2 P1-1): 지금 동작 요청 턴이 열려 있는가(보류된 toolCall 재검사용). */
    @Synchronized
    fun isTurnOpenForAction(): Boolean =
        !turnClosed && profile.actionRequest && !profile.observeOnly && !profile.noActionRequest && !profile.cancelStop

    /**
     * v1.2.10-test (code 76, Gemini Round 2 P1-1): scope 차단을 잠시 보류할지 판정한다.
     *  - 최근 3초 내 실제 사용자 음성/전사 활동이 있고
     *  - TURN_CLOSED(소리·전사가 먼저 왔는데 턴은 아직 안 열림) 이거나
     *  - NO_ACTION_REQUEST 인데 첫 전사 후 400ms 미만(부분 전사 한 조각만 먼저 들어온 상태) 이면 true.
     *  - 재연결·유휴·SelfHeardFilter 로 전사가 안 들어오면 lastUserSpeechAtMs 가 오래돼 false (지연 없이 바로 차단).
     */
    @Synchronized
    fun shouldHoldForTranscript(reasonCode: String, nowMs: Long = clock()): Boolean {
        if (isTurnOpenForAction()) return false
        val speech = lastUserSpeechAtMs
        if (speech <= 0L || nowMs - speech > 3_000L) return false
        return when (reasonCode) {
            ActionScopeGuard.REASON_TURN_CLOSED -> true
            ActionScopeGuard.REASON_NO_ACTION_REQUEST -> {
                val first = turnFirstTranscriptAtMs
                first > 0L && nowMs - first < 400L
            }
            else -> false
        }
    }

    /**
     * v1.2.10-test (code 76): 세션 시작·재연결 완료 — 조작 권한을 닫는다.
     *  - [진행 중인 작업] 문맥은 F8 안내용으로만 남고(goalStatus 유지), 사용자가 말하기 전에는 도구를 호출할 수 없다.
     */
    @Synchronized
    fun onSessionConnected() {
        turnClosed = true
        answerTurn = false
        answerGoalText = ""
    }

    /**
     * v1.2.10-test (code 76): 지금 프로파일이 "동작 요청 턴"인가 — CompletionClaimGuard·질문 판정의 발동 조건.
     *  잡담·상태 질문·관찰·중지·비동작 턴이면 false.
     */
    @Synchronized
    fun isActionRequestTurn(): Boolean =
        profile.actionRequest && !profile.cancelStop && !profile.observeOnly && !profile.noActionRequest

    /**
     * v1.2.10-test (code 76): 모델이 도구 없이 말로 질문하고 턴을 끝냈을 때 호출 — "답변 대기" 상태로 둔다.
     *  - 기존 AWAITING_CLARIFY 상태(20초 TTL·재연결 "사용자 답변 대기 중" 문구·넛지 금지)를 재사용한다.
     *  - 다음 사용자 발화는 원래 요청을 이어서 실행하는 답변 턴으로 열린다("기본 카메라", "인스타", …).
     */
    @Synchronized
    fun onModelAskedQuestion(nowMs: Long = clock()) {
        val goalText = lastGoal.ifBlank { utterance }.trim()
        if (goalText.isEmpty()) return
        if (lastGoal.isBlank()) lastGoal = goalText.take(240)
        goalStatus = GoalStatus.AWAITING_CLARIFY
        goalTurnId = turnCounter
        goalUpdatedAtMs = nowMs
        turnClosed = true
        answerTurn = false
        answerGoalText = ""
    }

    /**
     * v1.2.9-test (code 69): 사용자가 말로 끼어들어 모델 응답이 중단(onInterrupted)됐을 때 호출.
     * v1.2.10-test (code 77, Gemini Round 1 RC-A8):
     *  - 음성 바지인([manual] = false)이 이미 질문·승인 대기 중(AWAITING_CLARIFY / AWAITING_CONFIRM)에 들어오면
     *    그 바지인은 질문에 대한 **답의 시작**이다 — 전사 판정과 무관하게 대기 상태를 유지한다.
     *    (모델이 질문을 말하는 도중이면 outputTranscription 이 200~500ms 늦게 와 질문 어미가 아직 없을 수 있다.)
     *  - 모델이 질문을 말하던 중이었거나([answerable]) 실행 중이었으면 질문 대기(AWAITING_CLARIFY)로 올려 답을 받는다.
     *  - 수동 정지 버튼([manual] = true)과 그 밖의 바지인은 종전대로 INTERRUPTED(명시 재개어만 허용).
     */
    @Synchronized
    fun onInterrupted(answerable: Boolean = false, manual: Boolean = false) {
        // v1.2.10-test (code 76): 바지인·필러 중단 직후 잔존 권한으로 toolCall 이 실행되지 않게 권한을 닫는다.
        turnClosed = true
        answerTurn = false
        answerGoalText = ""
        if (goalStatus == GoalStatus.IDLE) return
        val now = clock()
        if (!manual && (goalStatus == GoalStatus.AWAITING_CLARIFY || goalStatus == GoalStatus.AWAITING_CONFIRM)) {
            goalUpdatedAtMs = now
            return
        }
        if (!manual && answerable && goalStatus == GoalStatus.EXECUTING && lastGoal.isNotBlank()) {
            goalStatus = GoalStatus.AWAITING_CLARIFY
            goalUpdatedAtMs = now
            return
        }
        goalStatus = GoalStatus.INTERRUPTED
        goalUpdatedAtMs = now
        if (lastGoal.isNotBlank()) {
            lastGoalBackup = lastGoal
            lastGoalBackupAtMs = now
        }
    }

    @Synchronized fun currentProfile(): ActionScopeGuard.Profile = profile
    @Synchronized fun isLocked(): Boolean = locked
    @Synchronized fun actionsUsed(): Int = actionsUsed
    @Synchronized fun noProgressStreakValue(): Int = noProgressStreak
    @Synchronized fun blockedStreakValue(): Int = blockedStreak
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
        turnClosed = true
        answerTurn = false
        answerGoalText = ""
        lastGoal = ""
        lastGoalBackup = ""
        lastGoalBackupAtMs = 0L
        goalCompletedAtMs = 0L
        goalStatus = GoalStatus.IDLE
        goalTurnId = -1L
        goalUpdatedAtMs = 0L
        pendingConfirmation = null
        confirmedGrant = null
        lastInputTurnId = -1L
        lastInputPackage = ""
        sendRequestTurnId = -1L
        clarifyPending = null
        clarifyConfirmedText = ""
        clarifyConfirmedTurnId = -1L
    }

    /**
     * 도구 호출 직전 검사. 액션 도구면 예산을 1 소비한다(execute_actions 자체는 스텝에서 소비).
     * 읽기 전용 도구는 항상 null(통과).
     */
    @Synchronized
    fun checkTool(tool: String, args: ActionScopeGuard.ToolIntentArgs? = null): ActionScopeGuard.Block? {
        val name = CommandDeduplicator.canonicalToolName(tool)
        // v1.2.10-test (code 76): 장기 기억 쓰기·삭제는 비동작·중지·턴 종료 뒤·배경음 에코 턴에서 막는다(기억 오염·임의 삭제 방지).
        if (name == "remember_memory" || name == "forget_memory") {
            if (profile.cancelStop) return ActionScopeGuard.cancelStopBlock()
            if (profile.noActionRequest) return ActionScopeGuard.noActionBlock()
            if (turnClosed) return ActionScopeGuard.turnClosedBlock()
            return null
        }
        if (!ActionScopeGuard.isActionTool(name)) return null
        // v1.2.10-test (code 76): 사용자 요청이 열려 있지 않으면(세션 시작·턴 종료·사용자 대기·바레인 뒤) 조작 도구를 차단한다.
        //  registerBlocked 를 부르지 않는다(잠금·반복 카운트 없이 거절만) — 전사가 늦게 도착해 턴이 열리면 바로 이어갈 수 있게.
        if (turnClosed) return ActionScopeGuard.turnClosedBlock()
        if (locked) return ActionScopeGuard.lockedBlock()
        // v1.2.10 (code 73): 2단 상한 — 멀티태스크 발화만 36회, 단일 작업은 16회(Gemini Round 2 P1-3).
        val cap = if (ActionStallNudgePolicy.isMultiTaskUtterance(utterance)) {
            maxActionsPerTurn
        } else {
            minOf(maxActionsPerTurn, ActionScopeGuard.SINGLE_TASK_ACTIONS_PER_TURN)
        }
        if (actionsUsed >= cap) {
            locked = true
            return ActionScopeGuard.budgetBlock(cap)
        }
        if (noProgressStreak >= maxNoProgressStreak) {
            locked = true
            return ActionScopeGuard.stallBlock()
        }
        val violation = ActionScopeGuard.violationForTool(profile, name, args)
        if (violation != null) return registerBlocked(violation)
        if (name != "execute_actions") actionsUsed++
        // v1.2.9-test (code 69): 다단계 작업 중 도구 호출이 이어지면 진행 중 목표의 TTL 을 갱신한다.
        refreshGoalLocked()
        return null
    }

    /** 서비스(대상 검사)나 배치 스텝에서 돌려받은 차단을 기록한다. */
    @Synchronized
    fun noteBlocked(reasonCode: String, stopTurn: Boolean, category: String = "", targetLabel: String = "") {
        blockedStreak++
        if (reasonCode == ActionScopeGuard.REASON_SIDE_EFFECT) {
            val eff = PendingConfirmationPolicy.categoryOf(category)
            if (eff != null) {
                pendingConfirmation = PendingConfirmationPolicy.Pending(
                    category = eff,
                    targetLabel = targetLabel.take(60),
                    createdAtMs = clock(),
                    turnId = turnCounter
                )
                // v1.2.9-test (code 69): 부작용 승인 대기 — 승인 전까지 "대기" 상태로만 주입한다.
                if (lastGoal.isNotBlank()) {
                    goalStatus = GoalStatus.AWAITING_CONFIRM
                    goalUpdatedAtMs = clock()
                }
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
            // Round 3: 화면이 실제로 바뀌었으면 직전 부작용 확인 슬롯은 이제 무의미하다(유령 승인 방지).
            pendingConfirmation = null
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
        if (b.reasonCode == ActionScopeGuard.REASON_SIDE_EFFECT) {
            val eff = PendingConfirmationPolicy.categoryOf(b.category)
            if (eff != null) {
                pendingConfirmation = PendingConfirmationPolicy.Pending(
                    category = eff,
                    targetLabel = b.blockedTarget.take(60),
                    createdAtMs = clock(),
                    turnId = turnCounter
                )
                // v1.2.9-test (code 69): 부작용 승인 대기 — 승인 전까지 "대기" 상태로만 주입한다.
                if (lastGoal.isNotBlank()) {
                    goalStatus = GoalStatus.AWAITING_CONFIRM
                    goalUpdatedAtMs = clock()
                }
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

    companion object {
        /** v1.2.9-test (code 69): 진행 중 작업 컨텍스트 TTL — 마지막 사용자 발화·도구 활동으로부터 120초. */
        const val ACTIVE_GOAL_TTL_MS = 120_000L

        /**
         * 확인 질문(clarify)·부작용 승인 대기 상태를 재연결 프롬프트에 주입하는 최대 시간.
         * v1.2.9-test (code 70): 45초 → 20초. 승인/확인 슬롯 자체의 유효시간(45초)은 그대로 두고,
         * 오래된 "대기 중" 문구가 새 요청을 막고 되묻게 만드는 창만 줄인다.
         * v1.2.10-test (code 77): 20초 → 45초. 사용자 제보 "말 맥락을 이해 못 함" — 질문을 듣고 20초 넘게
         * 생각하면 짧은 답("어", "그거", "기본 카메라")이 일반 비동작 발화로 떨어져 차단되고 목표까지 지워졌다.
         * 슬롯 유효시간(45초)과 같게 맞춰 답변 문맥이 질문 창 전체에서 유지되게 한다.
         */
        const val AWAITING_GOAL_TTL_MS = 45_000L

        /** v1.2.10-test (code 77, Gemini Round 1): 정정·후속 지시어 연결 창 — 활성·완료 목표에서 45초. */
        const val FOLLOWUP_GOAL_TTL_MS = 45_000L

        /**
         * v1.2.10-test (code 77, Gemini Round 2 P1): 부분 전사("아니" → "아니 왼쪽") 복구용 직전 목표 백업 창.
         *  같은 턴 안 누적 자막이 이어질 시간만 짧게(5초) 둔다 — 거부·완료된 옛 목표가 지시어("첫 번째 거")로
         *  한참 뒤 부활하지 않게 deictic 경로는 백업을 읽지 않는다.
         */
        const val BACKUP_GOAL_TTL_MS = 5_000L

        /** 바지인 직후 이어가기("계속해")를 받아 줄 수 있는 보존 시간. */
        const val INTERRUPTED_GOAL_TTL_MS = 40_000L

        /** 완료 후에도 로컬 lastGoal 을 "계속해/다시" 로 복원할 수 있는 최대 시간. */
        const val RESUME_GOAL_WINDOW_MS = 180_000L
    }
}
