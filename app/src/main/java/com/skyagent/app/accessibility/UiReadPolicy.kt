package com.skyagent.app.accessibility

import com.skyagent.app.tools.SendVerificationPolicy
import com.skyagent.app.tools.ToolStatus

/**
 * v1.2.6(code 44): 화면 텍스트·버튼 읽기와 input_text 결과 판정을 담당하는 순수 Kotlin 정책.
 *
 * v1.2.6(code 47) 개선:
 *  - 라벨 없는 아이콘 전용 버튼(종이비행기·뒤로·돋보기·⋮·하트)도 `clickableSelf`·`checkable`·
 *    `longClickable` 이고 화면 내 유효 크기이면 후보에 포함한다(화면 전체를 덮는 컨테이너는 제외).
 *  - `viewIdResourceName`(축약 res_id)을 `idActionKind`·`iconHint` 로 활용한다:
 *    예) `row_thread_composer_button_send` → action="send", icon_hint="send".
 *  - 직접 라벨이 없는 스위치·체크박스·버튼은 같은 행/부모의 형제·자식 텍스트에서
 *    가장 짧은 대표 라벨을 `neighborLabel` 로 보강한다(수집은 SkyAccessibilityService).
 *  - `planInputText`: 전송 3중 검증([SendVerificationPolicy])을 사용해
 *      · submit=false → status `typed_not_sent`
 *      · 전송 시도 후 확인 실패 → status `send_uncertain`
 *      · 검증 통과 시에만 sent=true·sent_verified=true·completed_action=true
 *  - 대신 `FOCUS_INPUT` 폴백 제거는 SkyAccessibilityService.readFieldText 쪽에서 처리한다.
 *
 * Android 의존성이 없어 JVM 단위 테스트(UiReadPolicyTest)에서 그대로 검증된다.
 */
object UiReadPolicy {

    /** 요소 text/desc 최대 길이 — 대화 한 줄·버튼 이름이 잘리지 않는 선. */
    const val MAX_TEXT_CHARS = 200

    /** 액션 버튼 라벨로 인정할 최대 길이(긴 대화 본문이 '검색'을 포함해 걸리는 것을 막는다). */
    const val MAX_LABEL_CHARS = 60

    /** 같은 요소(중심 3px 이내) 중복 제거. */
    const val DEDUPE_PX = 3

    const val MAX_ACTION_BUTTONS = 6
    const val DEFAULT_ELEMENT_LIMIT = 30
    const val MAX_ELEMENT_LIMIT = 40

    /** v1.2.6 (code 47): 라벨 없는 버튼도 포함하되 이보다 작은 찌꺼기 노드는 제외(px). */
    const val MIN_ELEMENT_PX = 8

    /** v1.2.7-test (code 48): 라벨 없는 클릭 노드가 화면 면적에서 차지할 수 있는 최대 비율(큰 컨테이너 제외). */
    const val MAX_UNLABELED_AREA_FRACTION = 0.15f

    /** v1.2.7-test (code 48): 라벨 없는 일반 레이아웃 래퍼를 유지하는 최대 면적 비율(≈ 작은 단일 아이콘 버튼). */
    const val COMPACT_ICON_WRAPPER_MAX_AREA_FRACTION = 0.02f

    /** v1.2.7-test (code 48): 라벨·아이콘 힌트가 없을 때 빈 컨테이너로 볼 일반 레이아웃 클래스. */
    val GENERIC_LAYOUT_CLASSES: Set<String> = setOf(
        "ViewGroup", "FrameLayout", "LinearLayout", "RelativeLayout", "ConstraintLayout"
    )

    /** 라벨이 없으면 버튼이 아니라 스크롤 컨테이너로 보는 클래스. */
    val SCROLL_CONTAINER_CLASSES: Set<String> = setOf(
        "RecyclerView", "ScrollView", "HorizontalScrollView", "NestedScrollView", "ListView", "ViewPager", "ViewPager2"
    )

    /** v1.2.7-test (code 48): 이웃 라벨로 쓰면 안 되는 상태어(채팅의 '읽음·전송됨' 등). */
    val NEIGHBOR_STATUS_WORDS: Set<String> = setOf(
        "읽음", "전송됨", "수신됨", "seen", "delivered", "sent", "read", "now", "지금", "방금"
    )

    /** 전송(보내기) 버튼 라벨 키워드. */
    val SEND_KEYWORDS: List<String> = listOf(
        "보내기", "전송", "보냄", "전송하기", "send"
    )

    /** 제출·검색·게시 등 입력 후 확정하는 버튼 라벨 키워드. */
    val SUBMIT_KEYWORDS: List<String> = listOf(
        "검색", "찾기", "search", "제출", "submit", "게시", "올리기", "등록", "답글", "댓글",
        "reply", "comment", "post", "확인", "완료", "done", "go", "enter", "이동", "다음", "next",
        "저장", "save"
    )

    /** v1.2.6 (code 47): viewId(res_id) 토큰으로 보는 전송 버튼 키워드. */
    val SEND_ID_KEYWORDS: List<String> = listOf("send", "submit", "post", "reply", "comment")

    /** v1.2.6 (code 47): viewId(res_id) 토큰으로 보는 제출·검색 버튼 키워드. */
    val SUBMIT_ID_KEYWORDS: List<String> = listOf("search", "go", "done", "next", "enter", "confirm")

    /**
     * v1.2.6 (code 47): 흔한 아이콘 버튼의 res_id 키워드 → icon_hint 매핑.
     * 앞쪽 규칙이 우선한다(예: "menu_more" 는 more, "close" 는 close).
     *
     * v1.2.7-test (code 51): 일반 한/영 UI 별칭 확장(앱 하드코딩 아님) —
     *  - "dm": dm/direct/inbox/message/messenger/chat (메시지함·DM 탭 아이콘)
     *  - "repost" 를 share 에서 분리(리포스트와 공유는 다른 부작용 동작)
     *  - save·delete·follow·comment·block·report 추가
     */
    private val ICON_HINT_RULES: List<Pair<String, List<String>>> = listOf(
        "send" to listOf("send", "submit", "paperplane", "paper_plane"),
        "search" to listOf("search", "magnify"),
        "more" to listOf("more", "overflow", "ellipsis"),
        "close" to listOf("close", "cancel", "dismiss", "exit"),
        "back" to listOf("back", "navigate_up", "arrow"),
        "dm" to listOf("dm", "direct", "inbox", "message", "messenger", "chat"),
        "repost" to listOf("repost", "reblog", "retweet"),
        "like" to listOf("like", "favorite", "heart", "love"),
        "share" to listOf("share", "forward"),
        "comment" to listOf("comment", "reply", "replies"),
        "save" to listOf("save", "bookmark", "bookmarks", "collection"),
        "delete" to listOf("delete", "remove", "trash", "erase", "discard"),
        "follow" to listOf("follow", "following", "subscribe", "friend_add"),
        "block" to listOf("block", "report", "mute"),
        "menu" to listOf("menu", "drawer", "hamburger"),
        "settings" to listOf("settings", "preference", "gear"),
        "camera" to listOf("camera", "photo", "image", "picture"),
        "attach" to listOf("attach", "clip", "paperclip", "attach"),
        "mic" to listOf("mic", "voice", "record"),
        "emoji" to listOf("emoji", "smiley", "sticker"),
        "profile" to listOf("profile", "avatar", "account"),
        "home" to listOf("home"),
        "call" to listOf("call", "phone", "dial"),
        "video" to listOf("video", "reel", "play")
    )

    /**
     * v1.2.7-test (code 51): tap_text 한/영 별칭 그룹 — 일반 UI 라벨의 동의어(특정 앱 하드코딩 아님).
     * 예: "디엠" 으로 "DM"·"Direct"·"메시지"·"inbox" res_id 를 찾을 수 있다.
     * v1.2.8-test (code 54): 음성 인식 구어·오타("다엠", "디엠창", "메세지", "대화창", "종이비행기")까지
     *  일반적인 메시지함/DM 표현으로 확장한다.
     */
    val ALIAS_GROUPS: List<List<String>> = listOf(
        listOf(
            "dm", "디엠", "다엠", "디앰", "다앰", "다이렉트", "다이렉트메시지", "direct", "쪽지",
            "메시지", "메세지", "메시지함", "메세지함", "대화", "대화창", "대화방", "채팅", "채팅창",
            "채팅방", "인박스", "종이비행기", "비행기", "inbox", "message", "messages", "messenger",
            "chat", "chats", "paperplane", "paper_plane"
        ),
        listOf("search", "검색", "찾기", "돋보기"),
        listOf("settings", "설정", "환경설정", "톱니"),
        listOf("back", "뒤로", "뒤로가기", "이전"),
        listOf("close", "닫기", "닫아", "나가기"),
        listOf("more", "더보기", "메뉴"),
        listOf("like", "좋아요", "하트", "추천"),
        listOf("share", "공유", "공유하기", "퍼가기"),
        listOf("repost", "리포스트", "재게시"),
        listOf("comment", "댓글", "댓글쓰기", "답글"),
        listOf("send", "보내기", "전송", "보내"),
        listOf("save", "저장", "북마크", "보관"),
        listOf("profile", "프로필", "내정보"),
        listOf("home", "홈", "바탕화면"),
        listOf("call", "전화", "통화"),
        listOf("follow", "팔로우", "친구추가", "구독")
    )

    /** v1.2.8-test (code 54): 한국어 검색어 뒤에 붙는 흔한 대상 접미사(창·아이콘 등). */
    private val QUERY_SUFFIXES: List<String> = listOf(
        "아이콘", "버튼", "메뉴", "목록", "화면", "창", "방", "함", "탭"
    )

    /**
     * v1.2.8-test (code 54): 구어 검색어 정규화 — 공백·기호 제거, 흔한 STT 오타 보정, 대상 접미사 제거.
     * 예: "다엠창" → "디엠", "메세지" → "메시지", "종이비행기 아이콘" → "종이비행기".
     */
    fun normalizeQueryToken(raw: String): String {
        var s = raw.trim().lowercase().replace(Regex("[\\s_\\-]+"), "")
        if (s.isEmpty()) return ""
        s = s.replace("다엠", "디엠")
            .replace("디앰", "디엠")
            .replace("다앰", "디엠")
            .replace("메세지", "메시지")
            .replace("멧세지", "메시지")
        for (suffix in QUERY_SUFFIXES) {
            if (s.length > suffix.length + 1 && s.endsWith(suffix)) {
                s = s.removeSuffix(suffix)
                break
            }
        }
        return s
    }

    /**
     * v1.2.7-test (code 51): tap_text 검색어의 별칭 변형 목록. 원래 검색어(정규화)가 맨 앞에 온다.
     * 정확히 같은 별칭이거나(1글자 포함) 2글자 이상 접두 관계면 그룹 전체를 함께 찾는다.
     * v1.2.8-test (code 54): 원문 q 와 구어 정규화 토큰(normalizeQueryToken) 둘 다로 그룹을 찾는다.
     */
    fun queryVariants(query: String): List<String> {
        val q = normalize(query)
        if (q.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        out.add(q)
        val qn = normalizeQueryToken(query)
        if (qn.isNotEmpty()) out.add(qn)
        val probes = if (qn.isNotEmpty() && qn != q) listOf(q, qn) else listOf(q)
        for (g in ALIAS_GROUPS) {
            val hit = probes.any { p ->
                g.any { it == p } || (p.length >= 2 && g.any { it.startsWith(p) || p.startsWith(it) })
            }
            if (hit) out.addAll(g)
        }
        return out.toList()
    }

    data class UiCandidate(
        val index: Int = 0,
        val text: String = "",
        val desc: String = "",
        val hint: String = "",
        val stateDesc: String = "",
        val viewId: String = "",
        val className: String = "",
        val editable: Boolean = false,
        val clickableSelf: Boolean = false,
        val clickableAncestor: Boolean = false,
        val enabled: Boolean = true,
        val focused: Boolean = false,
        val selected: Boolean = false,
        val checked: Boolean = false,
        val scrollable: Boolean = false,
        val visible: Boolean = true,
        val password: Boolean = false,
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0,
        /** v1.2.6 (code 47): 체크 가능한 위젯(스위치·체크박스). */
        val checkable: Boolean = false,
        /** v1.2.6 (code 47): 길게 누르기 가능한 위젯. */
        val longClickable: Boolean = false,
        /** v1.2.6 (code 47): 직접 라벨이 없을 때 같은 행/부모의 형제·자식 텍스트에서 추론한 라벨. */
        val neighborLabel: String = "",
        /** v1.2.7-test (code 48): 초안이 든 입력창 오른쪽 같은 행의 작은 버튼 → 전송 버튼으로 판정. */
        val composerSend: Boolean = false,
        /** v1.2.7-test (code 48): 직접 자식 수(빈 레이아웃 컨테이너 판정용). */
        val childCount: Int = 0,
        /** v1.2.7-test (code 48): 직접 자식 중 클릭/입력/체크 가능한 자식이 있는가. */
        val childClickable: Boolean = false,
        /** v1.2.7-test (code 52): 이 후보가 속한 창 index(다중 창 구분용). */
        val windowIndex: Int = -1,
        /** v1.2.7-test (code 52): 동일 모양 버튼 구분 — 영역(top_bar/bottom_bar/left_rail/right_rail/body/sheet_or_dialog). */
        val zone: String = "",
        /** v1.2.7-test (code 52): 가장 가까운 행·카드 조상의 짧은 대표 글자(작성자·제목·항목명, 최대 60자). */
        val rowContext: String = "",
        /** v1.2.7-test (code 52): 같은 모양 키(res_id+라벨+icon_hint) 그룹이 2개 이상일 때 읽기 순서 순번(1..N). */
        val sameKeyIndex: Int = 0,
        /** v1.2.7-test (code 52): 같은 모양 키 그룹 크기(단독이면 1). */
        val sameKeyCount: Int = 1,
        /** v1.2.7-test (code 52): 같은 모양 키 그룹 이름(2개 이상일 때만). */
        val duplicateGroup: String = "",
        /** v1.2.7-test (code 52): "#2 of 5" 형태의 사람이 읽는 순번(2개 이상일 때만). */
        val ordinal: String = "",
        /** v1.2.9-test (code 68.5): 중심이 차폐된 경우의 안전 탭 좌표(px). -1 이면 미설정(rect 중심 사용). */
        val tapCenterX: Int = -1,
        val tapCenterY: Int = -1
    ) {
        /** v1.2.7-test (code 52): 화면에 같은 모양 키 요소가 2개 이상인가. */
        val duplicate: Boolean get() = sameKeyCount >= 2
        val width: Int get() = right - left
        val height: Int get() = bottom - top
        /** v1.2.9-test (code 68.5): 중심이 실제 모달에 덮이면 잔여 가시 영역 안의 안전 좌표를 돌려준다(R2-02). */
        val centerX: Int get() = if (tapCenterX >= 0) tapCenterX else (left + right) / 2
        val centerY: Int get() = if (tapCenterY >= 0) tapCenterY else (top + bottom) / 2
        val interactive: Boolean get() = editable || clickableSelf || clickableAncestor
    }

    fun normalize(s: String): String = s.trim().replace(Regex("\\s+"), " ").lowercase()

    private fun scoreLabel(raw: String, keywords: List<String>): Int {
        val label = normalize(raw)
        if (label.isEmpty() || label.length > MAX_LABEL_CHARS) return 0
        var best = 0
        for (k in keywords) {
            val v = when {
                label == k -> 100
                label.startsWith(k) -> 70
                label.contains(k) && label.length <= k.length + 12 -> 50
                else -> 0
            }
            if (v > best) best = v
        }
        return best
    }

    fun sendScore(vararg labels: String): Int =
        labels.maxOfOrNull { scoreLabel(it, SEND_KEYWORDS) } ?: 0

    fun submitScore(vararg labels: String): Int =
        maxOf(sendScore(*labels), labels.maxOfOrNull { scoreLabel(it, SUBMIT_KEYWORDS) } ?: 0)

    // ------------------------------------------------------------ v1.2.6 (code 47): res_id · icon_hint

    /** res_id 토큰 목록(소문자). 예: "row_thread_composer_button_send" → [row, thread, composer, button, send]. */
    fun idTokens(viewId: String): List<String> =
        viewId.trim().lowercase().split('_', '-', '/', ' ').filter { it.isNotEmpty() }

    /** res_id 로 본 액션 종류: "send" | "submit" | "". */
    fun idActionKind(viewId: String): String {
        val id = viewId.trim().lowercase()
        if (id.isEmpty()) return ""
        val tokens = idTokens(id)
        if (tokens.any { t -> SEND_ID_KEYWORDS.any { k -> t == k || t == k + "btn" || t == k + "button" || t.startsWith(k) } }) {
            return "send"
        }
        if (tokens.any { t -> SUBMIT_ID_KEYWORDS.any { k -> t == k || t.startsWith(k) } }) {
            return "submit"
        }
        if (id.contains("send") || id.contains("submit")) return "send"
        if (id.contains("search")) return "submit"
        return ""
    }

    /** res_id 로 추론한 아이콘 이름(예: send / back / search / more / close / like / share / menu …). */
    fun iconHint(viewId: String): String {
        val id = viewId.trim().lowercase()
        if (id.isEmpty()) return ""
        val tokens = idTokens(id)
        for ((hint, keys) in ICON_HINT_RULES) {
            if (tokens.any { tok -> keys.any { k -> tok == k || tok.startsWith(k) } }) return hint
        }
        return ""
    }

    /** 라벨 목록(text·desc·hint·neighborLabel) — 표시용. */
    fun candidateLabels(c: UiCandidate): List<String> =
        listOf(c.text, c.desc, c.hint, c.neighborLabel).map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * v1.2.7-test (code 48): 액션 판정(sendScore·submitScore·actionKind)에는 **직접 라벨**(text·desc·hint)만
     * 쓴다 — neighborLabel 은 채팅의 '읽음'·'오전 12:41' 같은 형제 텍스트가 섞일 수 있어 제외한다.
     */
    fun directLabels(c: UiCandidate): List<String> =
        listOf(c.text, c.desc, c.hint).map { it.trim() }.filter { it.isNotEmpty() }

    fun sendScore(c: UiCandidate): Int {
        val labelScore = sendScore(*directLabels(c).toTypedArray())
        val idScore = when {
            c.composerSend -> 90
            idActionKind(c.viewId) == "send" -> 80
            iconHint(c.viewId) == "send" -> 80
            else -> 0
        }
        return maxOf(labelScore, idScore)
    }

    fun submitScore(c: UiCandidate): Int {
        val labelScore = submitScore(*directLabels(c).toTypedArray())
        val idScore = when {
            idActionKind(c.viewId) == "send" -> 80
            idActionKind(c.viewId) == "submit" -> 60
            c.composerSend -> 50
            else -> 0
        }
        return maxOf(labelScore, idScore)
    }

    /** 직접 라벨(text/desc/hint)이 있는가. */
    fun hasLabel(c: UiCandidate): Boolean =
        c.text.isNotBlank() || c.desc.isNotBlank() || c.hint.isNotBlank()

    /** 직접 라벨 또는 이웃 라벨/아이콘 힌트가 있는가. */
    fun hasAnyLabel(c: UiCandidate): Boolean =
        hasLabel(c) || c.neighborLabel.isNotBlank() || iconHint(c).isNotBlank()

    /** 아이콘 힌트 — res_id 기반, 컴포저 전송 버튼으로 판정됐으면 "send". */
    fun iconHint(c: UiCandidate): String {
        val byId = iconHint(c.viewId)
        if (byId.isNotEmpty()) return byId
        return if (c.composerSend) "send" else ""
    }

    fun displayLabel(c: UiCandidate): String =
        c.text.trim()
            .ifBlank { c.desc.trim() }
            .ifBlank { c.hint.trim() }
            .ifBlank { c.neighborLabel.trim() }
            .ifBlank { iconHint(c) }

    /** "send" | "submit" | "" — 전송 라벨/res_id/컴포저 앵커가 제출보다 우선한다. */
    fun actionKind(c: UiCandidate): String {
        val labels = directLabels(c)
        val idKind = idActionKind(c.viewId)
        val labelArr = labels.toTypedArray()
        if (labels.isNotEmpty() && sendScore(*labelArr) > 0) return "send"
        if (c.composerSend) return "send"
        if (idKind == "send" || iconHint(c.viewId) == "send") return "send"
        if (labels.isNotEmpty() && submitScore(*labelArr) > 0) return "submit"
        if (idKind == "submit") return "submit"
        return ""
    }

    /** v1.2.6 (code 47): 이 요소가 전송 버튼인가(라벨·res_id·icon_hint·컴포저 앵커 기준). */
    fun isSendSuspect(c: UiCandidate): Boolean =
        actionKind(c) == "send" || isSendSuspectId(c.viewId) ||
            isSendSuspectLabel(c.text) || isSendSuspectLabel(c.desc)

    /**
     * v1.2.7-test (code 48): inferNeighborLabel 후보로 쓸 만한 문자열인가.
     *  - 타임스탬프("오전 12:41", "12:41"), 숫자만("1", "3분"), 상태어("읽음", "전송됨"), 한 글자·이모지 제외.
     */
    fun isUsefulNeighborLabel(raw: String): Boolean {
        val s = raw.trim()
        if (s.isEmpty() || s.length > MAX_LABEL_CHARS) return false
        if (s.codePointCount(0, s.length) <= 1) return false
        if (Regex("^[0-9\\s:./~\\-]+$").matches(s)) return false
        if (Regex("^(오전|오후|AM|PM)\\s*\\d{1,2}:\\d{2}").containsMatchIn(s)) return false
        if (s.lowercase() in NEIGHBOR_STATUS_WORDS) return false
        if (Regex("^\\d+\\s*(분|시간|일|초|주|개월|년|m|h|d|s|w)$", RegexOption.IGNORE_CASE).matches(s)) return false
        return true
    }

    /**
     * v1.2.7-test (code 48): 인스타 DM 같은 화면에서 **초안이 든 입력창과 같은 행 오른쪽 끝**의 작은 버튼을
     * 전송 버튼으로 표시한다. (EditText 가 비어 있으면 절대 적용하지 않아 하트·마이크·스티커 오탐을 막는다.)
     * 조건: 입력창 text 비어 있지 않음(text != hint) + 버튼이 입력창 오른쪽 + 세로 overlap/하단 정렬 + 소형.
     */
    fun markComposerSend(cands: List<UiCandidate>): List<UiCandidate> {
        val edits = cands.filter { c ->
            c.visible && c.enabled && !c.password && c.editable &&
                c.text.isNotBlank() && c.text.trim() != c.hint.trim() &&
                c.width > 0 && c.height > 0
        }
        if (edits.isEmpty()) return cands
        val edit = edits.maxByOrNull { it.bottom } ?: return cands
        val editH = edit.height.coerceAtLeast(1)
        var best = -1
        var bestX = Int.MIN_VALUE
        for (i in cands.indices) {
            val c = cands[i]
            if (c.editable || c.password || !c.visible || !c.enabled) continue
            if (!(c.clickableSelf || c.clickableAncestor)) continue
            if (c.width <= 0 || c.height <= 0) continue
            val overlap = minOf(c.bottom, edit.bottom) - maxOf(c.top, edit.top)
            val sameRow = overlap > 0 || kotlin.math.abs(c.centerY - edit.centerY) <= editH * 3 / 4 ||
                kotlin.math.abs(c.bottom - edit.bottom) <= 30
            val toRight = c.centerX >= 780 && c.left >= edit.right - 30
            val compact = c.width <= (editH * 2).coerceAtLeast(160) && c.height <= (editH * 2).coerceAtLeast(160)
            if (sameRow && toRight && compact && c.centerX > bestX) {
                best = i
                bestX = c.centerX
            }
        }
        if (best < 0) return cands
        return cands.mapIndexed { i, c -> if (i == best) c.copy(composerSend = true) else c }
    }

    fun isSendSuspectLabel(raw: String): Boolean = sendScore(raw) > 0

    fun isSendSuspectId(viewId: String): Boolean = idActionKind(viewId) == "send"

    /**
     * 상한에 걸려 잘려 나가지 않도록 중요한 요소를 앞에 둔다.
     *  0: 입력창(editable — 아직 보내지 않은 초안이 든 곳)
     *  1: 전송 버튼(보내기/전송/Send 또는 res_id send·컴포저 앵커) — DM·문자·댓글의 마지막 단계라 절대 잘리면 안 된다
     *  2: 글자·이웃라벨·아이콘 힌트가 있는 클릭 가능한 버튼/항목
     *  3: 화면에 보이는 글자(이미 보낸 메시지·검색 결과 등)
     *  4: 라벨도 iconHint도 없는 순수 무라벨 클릭/체크/롱클릭 뷰 — 라벨 버튼을 밀어내지 못하게 뒤로 민다
     * 99: 제외
     */
    fun rank(c: UiCandidate): Int = when {
        c.editable -> 0
        c.interactive && actionKind(c) == "send" -> 1
        (c.interactive || c.checkable || c.longClickable) &&
            (hasLabel(c) || c.neighborLabel.isNotBlank() || iconHint(c).isNotEmpty()) -> 2
        hasLabel(c) || c.neighborLabel.isNotBlank() -> 3
        c.clickableSelf || c.checkable || c.longClickable -> 4
        else -> 99
    }

    fun isOnScreen(c: UiCandidate, screenW: Int, screenH: Int): Boolean =
        c.width > 0 && c.height > 0 &&
            c.right > 0 && c.bottom > 0 && c.left < screenW && c.top < screenH &&
            c.centerX in 0 until screenW && c.centerY in 0 until screenH

    fun shouldInclude(c: UiCandidate, screenW: Int, screenH: Int): Boolean {
        if (!c.visible) return false
        // 비밀번호 입력창의 글자는 절대 모델에 보내지 않는다.
        if (c.password) return false
        if (!isOnScreen(c, screenW, screenH)) return false
        if (c.width < MIN_ELEMENT_PX || c.height < MIN_ELEMENT_PX) return false
        val iconLike = c.clickableSelf || c.checkable || c.longClickable
        val labeled = hasLabel(c) || c.neighborLabel.isNotBlank() || iconHint(c).isNotEmpty()
        if (!labeled && !c.editable && !c.focused) {
            // v1.2.7-test (code 48): 라벨·iconHint 없는 클릭/체크/롱클릭 노드는 보수적으로만 포함한다.
            if (!iconLike) return false
            val areaFrac = if (screenW > 0 && screenH > 0) {
                c.width.toDouble() * c.height.toDouble() / (screenW.toDouble() * screenH.toDouble())
            } else {
                0.0
            }
            val cls = c.className.trim()
            val hasIdClue = c.viewId.isNotBlank()
            if (cls in SCROLL_CONTAINER_CLASSES && !hasIdClue) return false
            if (cls in GENERIC_LAYOUT_CLASSES && !hasIdClue) {
                // 인스타(Litho)는 clickable FrameLayout + 비클릭 ImageView 1개 구조를 많이 쓴다.
                // 작은 단일 아이콘 래퍼(≤2% 면적, 자식 1~2개·클릭 자식 없음)만 유지하고 나머지 빈 컨테이너는 제외.
                if (areaFrac > COMPACT_ICON_WRAPPER_MAX_AREA_FRACTION.toDouble()) return false
                if (c.childClickable) return false
                if (c.childCount !in 1..2) return false
            } else if (areaFrac > MAX_UNLABELED_AREA_FRACTION.toDouble()) {
                return false
            }
        }
        return rank(c) < 99
    }

    /**
     * 후보를 우선순위 → (라벨 있는 요소 먼저) → 읽기 순서(위→아래, 왼→오른쪽)로 정렬하고,
     * 중심 3px 이내 중복을 제거한 뒤 limit 개를 남긴다.
     */
    fun sortAndLimit(cands: List<UiCandidate>, limit: Int, screenW: Int, screenH: Int): List<UiCandidate> {
        val lim = limit.coerceIn(5, MAX_ELEMENT_LIMIT)
        val kept = cands.filter { shouldInclude(it, screenW, screenH) }
            .sortedWith(
                compareBy<UiCandidate> { rank(it) }
                    .thenBy { if (hasLabel(it) || it.editable || it.neighborLabel.isNotBlank()) 0 else 1 }
                    .thenBy { it.top }
                    .thenBy { it.left }
                    .thenBy { it.width.toLong() * it.height.toLong() }
            )
        val out = ArrayList<UiCandidate>()
        val centers = ArrayList<Pair<Int, Int>>()
        for (c in kept) {
            var dup = false
            for (p in centers) {
                if (kotlin.math.abs(p.first - c.centerX) <= DEDUPE_PX &&
                    kotlin.math.abs(p.second - c.centerY) <= DEDUPE_PX
                ) {
                    dup = true
                    break
                }
            }
            if (dup) continue
            centers.add(c.centerX to c.centerY)
            out.add(c)
            if (out.size >= lim) break
        }
        return out
    }

    /**
     * 화면에서 누를 수 있는 전송/제출 버튼 후보.
     *  - kind == "send": 보내기/전송/Send 라벨 또는 res_id send
     *  - kind == "submit": 검색/제출 라벨(전송 라벨 제외)
     *  - kind == null: 둘 다
     * 클릭 가능(자신 또는 부모)·활성·화면 안·편집창 아님 조건. 점수 높은 순 → 화면 아래쪽 → 오른쪽 순.
     */
    fun actionButtons(
        cands: List<UiCandidate>,
        screenW: Int,
        screenH: Int,
        kind: String? = null,
        max: Int = MAX_ACTION_BUTTONS
    ): List<UiCandidate> {
        val filtered = cands.filter { c ->
            if (!c.visible || c.editable || c.password || !c.enabled) return@filter false
            if (!(c.clickableSelf || c.clickableAncestor)) return@filter false
            val ak = actionKind(c)
            if (ak.isEmpty()) return@filter false
            if (!isOnScreen(c, screenW, screenH)) return@filter false
            when (kind) {
                "send" -> ak == "send"
                "submit" -> ak == "submit"
                else -> true
            }
        }
        val sorted = filtered.sortedWith(
            compareByDescending<UiCandidate> { sendScore(it) * 10 + submitScore(it) }
                .thenByDescending { it.top }
                .thenByDescending { it.left }
        )
        val out = ArrayList<UiCandidate>()
        val centers = ArrayList<Pair<Int, Int>>()
        for (c in sorted) {
            var dup = false
            for (p in centers) {
                if (kotlin.math.abs(p.first - c.centerX) <= DEDUPE_PX &&
                    kotlin.math.abs(p.second - c.centerY) <= DEDUPE_PX
                ) {
                    dup = true
                    break
                }
            }
            if (dup) continue
            centers.add(c.centerX to c.centerY)
            out.add(c)
            if (out.size >= max.coerceAtLeast(1)) break
        }
        return out
    }

    /**
     * v1.2.6 (code 47): 0~1000 정규화 좌표 (x, y)에 닿는 후보 하나를 찾는다(tap 좌표가 전송 버튼인지 판정용).
     * 후보 박스를 tolerance 만큼 넓혀 보고, 클릭/입력 가능한 요소를 우선하고, 그다음 중심이 가까운 순으로 고른다.
     */
    fun candidateAtNormalizedPoint(
        cands: List<UiCandidate>,
        x: Int,
        y: Int,
        screenW: Int,
        screenH: Int,
        tolerance: Int = 20
    ): UiCandidate? {
        if (screenW <= 0 || screenH <= 0) return null
        var best: UiCandidate? = null
        var bestScore = Long.MAX_VALUE
        for (c in cands) {
            if (!c.visible || c.password) continue
            if (c.width <= 0 || c.height <= 0) continue
            val left = c.left.toLong() * 1000L / screenW
            val top = c.top.toLong() * 1000L / screenH
            val right = c.right.toLong() * 1000L / screenW
            val bottom = c.bottom.toLong() * 1000L / screenH
            if (x < left - tolerance || x > right + tolerance || y < top - tolerance || y > bottom + tolerance) continue
            val cx = (left + right) / 2L
            val cy = (top + bottom) / 2L
            var score = kotlin.math.abs(cx - x) + kotlin.math.abs(cy - y)
            if (c.clickableSelf || c.editable || c.checkable) score -= 1000L
            if (rank(c) < 99) score -= 10L
            if (score < bestScore) {
                bestScore = score
                best = c
            }
        }
        return best
    }

    // ------------------------------------------------------------ 필드 텍스트 검증 · input_text 결과 판정

    enum class FieldVerify { MATCH, CONTAINS, MISMATCH, EMPTY, UNAVAILABLE }

    /** ACTION_SET_TEXT 후 입력창에서 다시 읽은 글자가 요청한 글자와 같은지 판정한다. */
    fun verifyFieldText(fieldText: String?, requested: String): FieldVerify {
        val req = requested.trim()
        if (req.isEmpty()) return FieldVerify.MATCH
        val actual = fieldText?.trim()
        if (actual == null) return FieldVerify.UNAVAILABLE
        if (actual.isEmpty()) return FieldVerify.EMPTY
        if (actual == req) return FieldVerify.MATCH
        if (actual.contains(req)) return FieldVerify.CONTAINS
        return FieldVerify.MISMATCH
    }

    /** 전송 후 입력창이 비었는지. null 이면 읽지 못함(모름). */
    fun isFieldCleared(fieldText: String?): Boolean? = fieldText?.let { it.trim().isEmpty() }

    data class InputTextPlan(
        val ok: Boolean,
        val status: String,
        val textEntered: Boolean,
        val textVerified: Boolean,
        val verification: String,
        val sent: Boolean,
        val sentVerified: Boolean = false,
        val submitted: Boolean,
        val fieldCleared: Boolean?,
        val completedAction: Boolean,
        val notDoneYet: Boolean,
        val remainingStep: String,
        val failedChecks: List<String> = emptyList(),
        val message: String,
        val nextStepHint: String,
        val nextActionHint: String = ""
    )

    /**
     * input_text 결과를 만든다.
     *  - submit=false: 글자는 입력창에만 있다 → status=typed_not_sent, sent=false, sent_verified=false,
     *    completed_action=false, not_done_yet=true, next_action_hint 부여.
     *  - submit=true: 전송 시도 뒤 [SendVerificationPolicy] 3중 검증(입력창 비움 + 화면/내용 변화 + 오류 없음).
     *      · 모두 충족 → status=ok, sent=true, sent_verified=true, completed_action=true, not_done_yet=false
     *      · 하나라도 미충족/확인 불가 → status=send_uncertain, sent=false, sent_verified=false, not_done_yet=true
     *      · 전송 버튼을 찾지 못해 아무것도 누르지 못함 → status=typed_not_sent (입력만 됨)
     */
    fun planInputText(
        submit: Boolean,
        requested: String,
        fieldText: String?,
        submitMethod: String = "",
        fieldCleared: Boolean? = null,
        hasActionButton: Boolean = false,
        evidence: SendVerificationPolicy.Evidence? = null
    ): InputTextPlan {
        val v = verifyFieldText(fieldText, requested)
        val verified = v == FieldVerify.MATCH || v == FieldVerify.CONTAINS
        val verification = v.name.lowercase()
        val note = when (v) {
            FieldVerify.MISMATCH -> " 입력창의 글자가 요청한 글자와 달라요(field_text 확인)."
            FieldVerify.EMPTY -> " 입력 직후 입력창이 비어 있었어요(앱이 입력을 거부했거나 다른 입력창일 수 있어요)."
            FieldVerify.UNAVAILABLE -> " 입력된 글자를 다시 읽지 못했어요(화면에서 직접 확인 필요)."
            else -> ""
        }
        if (!submit) {
            val hint = buildString {
                append("Text was entered into the input field ONLY — it is NOT sent/submitted yet ")
                append("(status=typed_not_sent, sent=false, sent_verified=false, completed_action=false, not_done_yet=true). ")
                append("If the user asked to send/post/search it, you MUST now tap the send/submit button ")
                append("(see action_buttons / ui_elements; the button labelled Send/Submit/Search) with tap, tap_id or tap_text, ")
                append("then verify the input field is empty and the sent text appears on screen. ")
                append("Do NOT say it was sent or done before that.")
                if (!hasActionButton) {
                    append(" No send/submit button was found in the UI tree — check the latest screenshot/ui_elements ")
                    append("for an icon button (content description / res_id may be the Send label) or call input_text(submit=true).")
                }
            }
            return InputTextPlan(
                ok = true,
                status = ToolStatus.TYPED_NOT_SENT,
                textEntered = true,
                textVerified = verified,
                verification = verification,
                sent = false,
                sentVerified = false,
                submitted = false,
                fieldCleared = null,
                completedAction = false,
                notDoneYet = true,
                remainingStep = "send",
                message = "입력창에 글자를 넣었어요 — 아직 보내지 않았어요(입력만 됨, status=typed_not_sent).$note",
                nextStepHint = hint,
                nextActionHint = "Tap the Send/Submit button (action_buttons / ui_elements tap_id / tap_text) or call input_text(submit=true), then require sent_verified=true."
            )
        }
        if (submitMethod.isBlank()) {
            return InputTextPlan(
                ok = true,
                status = ToolStatus.TYPED_NOT_SENT,
                textEntered = true,
                textVerified = verified,
                verification = verification,
                sent = false,
                sentVerified = false,
                submitted = false,
                fieldCleared = fieldCleared,
                completedAction = false,
                notDoneYet = true,
                remainingStep = "send",
                message = "글자는 넣었지만 전송/검색 버튼을 찾지 못했어요 — 아직 전송되지 않았어요(status=typed_not_sent).$note",
                nextStepHint = "Text is in the field, but no IME enter or send/submit button was pressed — NOT sent. " +
                    "Use action_buttons/ui_elements to find the Send/Submit/Search button (icon buttons carry res_id/icon_hint) " +
                    "and tap it with tap(x,y), tap_id or tap_text, then verify sent_verified=true. Do NOT say it was sent yet.",
                nextActionHint = "Tap the Send/Submit button from action_buttons/ui_elements (tap_id / tap_text) and verify sent_verified=true."
            )
        }
        val ev = evidence ?: SendVerificationPolicy.Evidence(
            fieldCleared = fieldCleared,
            screenChanged = false,
            contentChanged = false,
            sendButtonStateChanged = false,
            errorShown = false
        )
        val verdict = SendVerificationPolicy.verify(ev)
        if (verdict.sentVerified) {
            return InputTextPlan(
                ok = true,
                status = ToolStatus.OK,
                textEntered = true,
                textVerified = verified,
                verification = verification,
                sent = true,
                sentVerified = true,
                submitted = true,
                fieldCleared = ev.fieldCleared,
                completedAction = true,
                notDoneYet = false,
                remainingStep = "",
                failedChecks = emptyList(),
                message = "입력 후 전송/제출($submitMethod)을 눌렀고 입력창이 비었어요(sent_verified=true). " +
                    "화면에서 전송 결과도 확인됐어요. 최신 화면에서 한 번 더 눈으로 확인한 뒤 짧게 보고하세요.$note",
                nextStepHint = "Send verified (sent_verified=true, submit=$submitMethod, field_cleared=true, content/screen change observed). " +
                    "Tell the user briefly that it was sent. Do not repeat the send.",
                nextActionHint = verdict.nextActionHint
            )
        }
        val failed = verdict.failedChecks.joinToString(",")
        // v1.2.9-test (code 68): 입력창에 글이 남아 있을 때(resend_allowed)만 "Send 한 번 더"를 안내한다.
        //  비었거나 못 읽었으면 재전송을 유도하지 않는다(이미 전송됐을 수 있음 → 중복 발송 방지).
        val uncMessage = if (verdict.resendAllowed) {
            "전송/제출($submitMethod)을 시도했지만 아직 확인되지 않았어요(send_uncertain: $failed). " +
                "입력창에 글이 남아 있으니 전송 버튼을 한 번 더 눌러 보세요(다시 입력하지 마세요).$note"
        } else {
            "전송/제출($submitMethod)을 시도했지만 전송 여부를 확인하지 못했어요(send_uncertain: $failed). " +
                "이미 전송됐을 수 있으니 같은 문구를 재입력·재전송하지 말고 최신 화면에서 보낸 글을 확인하세요.$note"
        }
        val uncHint = if (verdict.resendAllowed) {
            "A send/submit action ($submitMethod) was attempted and NOT verified yet " +
                "(status=send_uncertain, sent=false, sent_verified=false, failed=$failed), but the text is still in the input field. " +
                "Tap the Send/Submit button once more (tap/tap_id/tap_text) and check sent_verified=true — do NOT retype the text."
        } else {
            "A send/submit action ($submitMethod) was attempted and NOT confirmed " +
                "(status=send_uncertain, sent=false, sent_verified=false, failed=$failed). The draft is no longer readable in the input, " +
                "so do NOT type or send the same message again — it may already have been sent. Check the latest screen/ui_elements: " +
                "if the sent text is visible in the conversation, it WAS sent — report it briefly and stop. If an error is shown report it; " +
                "otherwise tell the user plainly it could not be confirmed and ask before retrying."
        }
        return InputTextPlan(
            ok = false,
            status = ToolStatus.SEND_UNCERTAIN,
            textEntered = true,
            textVerified = verified,
            verification = verification,
            sent = false,
            sentVerified = false,
            submitted = false,
            fieldCleared = ev.fieldCleared,
            completedAction = false,
            notDoneYet = true,
            remainingStep = "send",
            failedChecks = verdict.failedChecks,
            message = uncMessage,
            nextStepHint = uncHint,
            nextActionHint = verdict.nextActionHint
        )
    }
}
