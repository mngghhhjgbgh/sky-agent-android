package com.skyagent.app.tools

import kotlin.math.abs
import kotlin.math.hypot

/**
 * v1.2.7-test (code 52): 동일 모양·라벨·res_id 버튼 구분 — 순수 Kotlin(Android 의존성 없음).
 *
 * 왜 필요한가(실기기 제보):
 *  - 피드·댓글·채팅방·목록·검색결과처럼 같은 모양의 버튼(팔로우·좋아요·더보기·보내기·삭제…)이
 *    여러 행에 반복되는 화면에서, 모델이 "버튼 모양이 똑같으면 같은 버튼"이라고 착각해
 *    엉뚱한 행의 버튼을 누르거나 tap_text 가 첫 번째 일치를 그대로 눌러 버린다.
 *  - 특정 앱 전용 규칙이 아니라 **모든 앱 공통** 구조 신호로 구분한다:
 *      1) `zone` — 화면에서의 영역(top_bar / bottom_bar / left_rail / right_rail / body / sheet_or_dialog)
 *      2) `row_context` — 가장 가까운 의미 있는 행·카드 조상의 짧은 대표 글자(작성자·제목·채팅방 이름·항목명)
 *      3) `same_key_index` / `same_key_count` / `duplicate_group` / `ordinal` — 같은 모양 키(res_id+라벨+icon_hint)가
 *         화면에 2개 이상일 때 읽기 순서 기준 몇 번째인지(예: 2/5, "#2 of 5")
 *      4) `tap_text` 모호성 판정 — 서로 다른 버튼 2개 이상이 비슷한 점수로 매칭되면 첫 번째를 누르지 않고
 *         `ambiguous_target` 으로 후보(tap_id·zone·row_context·center·ordinal)를 돌려준다.
 *
 * 비밀번호·긴 본문은 다루지 않는다(row_context 는 서비스가 60자 이하 유용한 글자만 모아 넘긴다).
 *
 * JVM 단위 테스트(UiDuplicateDisambiguatorTest)로 검증한다.
 */
object UiDuplicateDisambiguator {

    /** row_context 로 쓰는 대표 글자 최대 길이. */
    const val ROW_CONTEXT_MAX_CHARS = 60

    /** 상단 내비게이션 바 경계(0~1000 정규화 중심 y 이하 → top_bar). */
    const val TOP_BAR_MAX_Y = 130

    /** 하단 탭·FAB 경계(0~1000 정규화 중심 y 이상 → bottom_bar). */
    const val BOTTOM_BAR_MIN_Y = 870

    /** 좌우 가장자리 레일 경계(0~1000 정규화 중심 x). */
    const val LEFT_RAIL_MAX_X = 110
    const val RIGHT_RAIL_MIN_X = 890

    const val ZONE_TOP_BAR = "top_bar"
    const val ZONE_BOTTOM_BAR = "bottom_bar"
    const val ZONE_LEFT_RAIL = "left_rail"
    const val ZONE_RIGHT_RAIL = "right_rail"
    const val ZONE_BODY = "body"
    const val ZONE_SHEET = "sheet_or_dialog"

    /**
     * v1.2.9-test (code 67): tap_text 모호 판정 — 1·2위 점수 차가 이 값 이하이고 **정규화 라벨이 같을 때만** ambiguous.
     * (code 52 의 "점수차 < 5" 기준은 다른 라벨끼리도 막아 불필요한 되묻기를 만들었다.)
     */
    const val AMBIGUITY_SCORE_MARGIN = 1

    /** 같은 버튼(래퍼·내부 텍스트 등 겹치는 노드)으로 묶는 박스 IoU 하한. */
    const val SAME_TARGET_IOU = 0.5f

    /** 같은 버튼으로 묶는 중심 근접(0~1000 정규화). */
    const val SAME_TARGET_CENTER_NORM = 3

    /** 라벨 정규화: 소문자·공백 축소·연속 숫자를 '#' 로. */
    fun norm(raw: String): String =
        raw.trim().lowercase().replace(Regex("\\s+"), " ").replace(Regex("\\d+"), "#")

    /**
     * 0~1000 정규화 박스로 영역(zone)을 분류한다.
     * @param modalWindow 상위 SYSTEM 창·작은 대화상자/바텀시트 창에 속한 요소면 true → sheet_or_dialog
     */
    fun zoneOf(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        modalWindow: Boolean = false
    ): String {
        if (modalWindow) return ZONE_SHEET
        val cx = (left + right) / 2
        val cy = (top + bottom) / 2
        return when {
            cy <= TOP_BAR_MAX_Y -> ZONE_TOP_BAR
            cy >= BOTTOM_BAR_MIN_Y -> ZONE_BOTTOM_BAR
            cx <= LEFT_RAIL_MAX_X -> ZONE_LEFT_RAIL
            cx >= RIGHT_RAIL_MIN_X -> ZONE_RIGHT_RAIL
            else -> ZONE_BODY
        }
    }

    /** 같은 모양 키: res_id + 라벨 + icon_hint(모두 정규화). 비어 있으면 그룹핑하지 않는다. */
    fun keyOf(resId: String, label: String, iconHint: String): String {
        val r = resId.trim().lowercase()
        val l = norm(label)
        val i = iconHint.trim().lowercase()
        if (r.isEmpty() && l.isEmpty() && i.isEmpty()) return ""
        return "$r|$l|$i"
    }

    data class Item(
        val resId: String = "",
        val label: String = "",
        val iconHint: String = "",
        val centerX: Int = 0,
        val centerY: Int = 0,
        val zone: String = ZONE_BODY,
        val rowContext: String = ""
    )

    data class Meta(
        val zone: String = ZONE_BODY,
        val rowContext: String = "",
        /** 같은 모양 키 그룹이 2개 이상일 때 1부터 시작하는 순번(읽기 순서). 단독이면 0. */
        val sameKeyIndex: Int = 0,
        /** 같은 모양 키 그룹 크기(단독이면 1). */
        val sameKeyCount: Int = 1,
        /** 같은 모양 키 그룹이 2개 이상일 때만 비어 있지 않은 그룹 이름(라벨/icon_hint/res_id 끝 토큰). */
        val duplicateGroup: String = "",
        /** "#2 of 5" 형태의 사람이 읽는 순번(단독이면 ""). */
        val ordinal: String = ""
    ) {
        val duplicate: Boolean get() = sameKeyCount >= 2
    }

    /** 그룹 이름으로 쓸 짧은 토큰: 라벨 → icon_hint → res_id 마지막 토큰 순. */
    private fun groupNameOf(it: Item): String {
        val l = it.label.trim()
        if (l.isNotEmpty()) return l.take(24)
        val i = it.iconHint.trim()
        if (i.isNotEmpty()) return i.take(24)
        val tokens = it.resId.trim().lowercase().split('_', '-', '/', ' ').filter { t -> t.isNotEmpty() }
        return tokens.lastOrNull()?.take(24) ?: "button"
    }

    /**
     * 요소 목록에 zone·row_context·동일 그룹 순번 메타를 채운다(입력 순서 그대로 결과를 돌려준다).
     * 같은 키 그룹이 2개 이상이면 위→아래·왼→오른쪽 읽기 순서로 1..N 순번을 매긴다.
     */
    fun annotate(items: List<Item>): List<Meta> {
        if (items.isEmpty()) return emptyList()
        val zones = items.map { it.zone.ifBlank { ZONE_BODY } }
        val ctx = items.map { it.rowContext.trim().take(ROW_CONTEXT_MAX_CHARS) }
        val keyIndexes = HashMap<String, MutableList<Int>>()
        for (i in items.indices) {
            val k = keyOf(items[i].resId, items[i].label, items[i].iconHint)
            if (k.isEmpty()) continue
            keyIndexes.getOrPut(k) { ArrayList() }.add(i)
        }
        val idxOut = IntArray(items.size) { 0 }
        val countOut = IntArray(items.size) { 1 }
        val groupOut = Array(items.size) { "" }
        val ordinalOut = Array(items.size) { "" }
        for ((_, members) in keyIndexes) {
            if (members.size < 2) continue
            val ordered = members.sortedWith(
                compareBy<Int> { items[it].centerY }.thenBy { items[it].centerX }.thenBy { it }
            )
            val name = groupNameOf(items[ordered.first()])
            for ((rank, member) in ordered.withIndex()) {
                idxOut[member] = rank + 1
                countOut[member] = members.size
                groupOut[member] = name
                ordinalOut[member] = "#${rank + 1} of ${members.size}"
            }
        }
        return items.indices.map { i ->
            Meta(
                zone = zones[i],
                rowContext = ctx[i],
                sameKeyIndex = idxOut[i],
                sameKeyCount = countOut[i],
                duplicateGroup = groupOut[i],
                ordinal = ordinalOut[i]
            )
        }
    }

    // ------------------------------------------------------------------ tap_text 모호성

    /** tap_text 가 찾은 일치 하나(좌표는 0~1000 정규화 사각형·중심). */
    data class TextMatch(
        val index: Int = 0,
        val label: String = "",
        val resId: String = "",
        val score: Int = 0,
        val clickable: Boolean = false,
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0,
        val centerX: Int = 0,
        val centerY: Int = 0,
        val windowIndex: Int = -1
    ) {
        val hasRect: Boolean get() = right > left && bottom > top
        val area: Long get() = if (hasRect) (right - left).toLong() * (bottom - top).toLong() else 0L
    }

    data class Ambiguity(
        val ambiguous: Boolean,
        /** 서로 다른(겹치지 않는) 버튼 후보 수. */
        val distinctCount: Int,
        val topScore: Int,
        val secondScore: Int,
        /** 점수 내림차순·읽기 순서의 서로 다른 후보 목록(첫 번째가 최고 점수). */
        val distinct: List<TextMatch> = emptyList()
    )

    private fun iou(a: TextMatch, b: TextMatch): Float {
        if (!a.hasRect || !b.hasRect) return 0f
        val iw = minOf(a.right, b.right) - maxOf(a.left, b.left)
        val ih = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        if (iw <= 0 || ih <= 0) return 0f
        val inter = iw.toLong() * ih.toLong()
        val union = a.area + b.area - inter
        return if (union <= 0L) 0f else inter.toFloat() / union.toFloat()
    }

    /** 두 일치가 같은 버튼(겹치는 래퍼·내부 텍스트)인가. 다른 창이면 항상 다른 대상. */
    fun sameTarget(a: TextMatch, b: TextMatch): Boolean {
        if (a.windowIndex >= 0 && b.windowIndex >= 0 && a.windowIndex != b.windowIndex) return false
        if (a.hasRect && b.hasRect) {
            if (iou(a, b) >= SAME_TARGET_IOU) return true
        }
        val d = hypot((a.centerX - b.centerX).toFloat(), (a.centerY - b.centerY).toFloat())
        return d <= SAME_TARGET_CENTER_NORM.toFloat()
    }

    /**
     * 일치 목록을 "서로 다른 버튼" 단위로 합친다(겹치는 노드는 점수 높은 하나만).
     * 정렬: 점수 내림차순 → 읽기 순서(위→아래, 왼→오른쪽).
     */
    fun distinctMatches(matches: List<TextMatch>): List<TextMatch> {
        if (matches.isEmpty()) return emptyList()
        val sorted = matches.sortedWith(
            compareByDescending<TextMatch> { it.score }
                .thenBy { it.top }
                .thenBy { it.left }
                .thenBy { it.index }
        )
        val out = ArrayList<TextMatch>()
        for (m in sorted) {
            if (out.any { sameTarget(it, m) }) continue
            out.add(m)
        }
        return out
    }

    /**
     * tap_text 모호성 판정 — 서로 다른 버튼이 2개 이상이고, 1·2위 점수 차가 [scoreMargin] 이하이면서
     * 정규화 라벨까지 같을 때만 ambiguous=true(첫 번째를 누르지 않는다). 그 밖에는 1위를 바로 실행한다.
     */
    fun ambiguity(matches: List<TextMatch>, scoreMargin: Int = AMBIGUITY_SCORE_MARGIN): Ambiguity {
        val d = distinctMatches(matches)
        if (d.isEmpty()) return Ambiguity(false, 0, 0, 0, emptyList())
        val top = d[0].score
        val second = if (d.size >= 2) d[1].score else Int.MIN_VALUE
        val sameLabel = d.size >= 2 && norm(d[0].label) == norm(d[1].label)
        val ambiguous = d.size >= 2 && sameLabel && (top - second) <= scoreMargin
        return Ambiguity(ambiguous, d.size, top, if (d.size >= 2) second else 0, d)
    }

    /** 후보 하나를 모델 안내용 짧은 설명으로: "보내기 [row: 엄마 · body · 2/3]". */
    fun describe(m: TextMatch, zone: String, rowContext: String, ordinal: String): String {
        val name = m.label.trim().take(24).ifBlank { m.resId.trim().take(24) }
        val parts = ArrayList<String>(3)
        if (rowContext.isNotBlank()) parts.add("row: " + rowContext.trim().take(30))
        if (zone.isNotBlank()) parts.add(zone)
        if (ordinal.isNotBlank()) parts.add(ordinal)
        return if (parts.isEmpty()) name else "$name [${parts.joinToString(" · ")}]"
    }

    /** 두 row_context 가 같은 행을 가리키는가(빈 값은 "모름" → 거짓 충돌로 보지 않는다). */
    fun rowContextCompatible(a: String, b: String): Boolean {
        val na = norm(a)
        val nb = norm(b)
        if (na.isEmpty() || nb.isEmpty()) return true
        return na == nb
    }

    /** 같은 모양 키 후보들 중 prevRowContext 와 가장 잘 맞는 하나를 고른다. 없으면 null. */
    fun <T> pickByRowContext(
        candidates: List<T>,
        prevRowContext: String,
        rowContextOf: (T) -> String
    ): T? {
        val ctx = norm(prevRowContext)
        if (ctx.isEmpty()) return null
        return candidates.firstOrNull { rowContextCompatible(prevRowContext, rowContextOf(it)) && norm(rowContextOf(it)) == ctx }
    }

    /** zone 문자열이 서로 다른 영역인가(빈 값은 모름 → 호환). */
    fun zoneCompatible(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank()) return true
        return a.trim().equals(b.trim(), ignoreCase = true)
    }

    /** 진단용: 두 값 차이의 절댓값. */
    fun absDiff(a: Int, b: Int): Int = abs(a - b)
}
