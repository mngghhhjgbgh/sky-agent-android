package com.skyagent.app.tools

/**
 * v1.2.10-test (code 77, Gemini Round 1 F2): tap_id 신선도 판정용 상태 키 정책 — 순수 Kotlin.
 *
 * 왜 필요한가(사용자 제보 2026-12-30: "계속 이상한 행동을 하면서 이상한 클릭"):
 *  - code 48~76 의 `somStateKey` 는 활성 앱의 모든 text/desc+bounds 해시(activeAppFingerprint)를 한 키에 묶어
 *    tap_id 스냅샷과 누르기 직전을 비교했다. 영상 타임라인·릴스 진행바·좋아요 숫자·입력 커서·채팅 타이핑 표시
 *    같은 **내용 변화**만으로도 키가 달라져, 모델이 최신 ui_elements 로 다시 골라도 왕복 수초 사이 또 stale 이 되어
 *    tap_id 가 반복 거부됐다 → 모델이 스크린샷 기준 tap(x,y) 로 도피하거나 배지 없는 스크린샷에 tap_id 를 잘못 짝지어
 *    헛클릭이 났다.
 *
 * 해결 — 상태 키를 두 층으로 나눈다:
 *  - **하드 키(structure key)**: 패키지 · IME 상단 · 포커스 입력창 bounds · 창 구조 요약 · 상단 17% 구조 앵커.
 *    화면 전환·키보드·대화상자·인앱 탭 이동/채팅방 진입처럼 "다른 화면"이면 반드시 달라진다.
 *  - **내용 키(content fingerprint)**: 현행 activeAppFingerprint. 하드 키가 같을 때는 **거부 사유가 아니라**
 *    라이브 요소 대조(`TapTargetSnap.checkLiveMove(strict = contentChanged)`)를 더 엄격하게 하는 신호로만 쓴다.
 *
 * 구조 앵커(topAnchorHash): 상단 영역의 비휘발성 글자(타이틀·탭 라벨)에서 숫자·기호·공백을 지운 문자열만 남긴다.
 *  인스타·유튜브·카톡의 탭 이동·채팅방 진입·바텀시트는 같은 winSummary 안에서도 상단 타이틀이 바뀌므로 잡히고,
 *  영상 시간·좋아요 수·커서·타이핑 표시 변화는 숫자 정규화로 무시된다.
 *
 * JVM 단위 테스트(MisclickGuardCode77Test)로 검증한다.
 */
object SomStatePolicy {

    /** 구조 앵커를 수집할 상단 영역 경계(0~1000 정규화 y). */
    const val TOP_ANCHOR_MAX_NORM_Y = 170

    /** 앵커에 넣는 라벨 최대 개수. */
    const val TOP_ANCHOR_MAX_LABELS = 8

    /** 라벨 하나 정규화 결과 최대 길이. */
    const val ANCHOR_LABEL_MAX_CHARS = 28

    private val PUNCT = Regex("[\\p{Punct}·•…~\\s]+")

    /**
     * 앵커 라벨 정규화: 소문자, 숫자열 → '#', 구두점·공백 제거, 길이 제한.
     *  - "23:41"·"1.2만"·"좋아요 34개"·"02:15" 같은 휘발성 숫자는 모두 '#' 로 뭉개진다.
     */
    fun normalizeAnchorLabel(raw: String): String {
        val lower = raw.trim().lowercase()
        if (lower.isEmpty()) return ""
        val digits = lower.replace(Regex("\\d+"), "#")
        val stripped = digits.replace(PUNCT, "")
        return stripped.take(ANCHOR_LABEL_MAX_CHARS)
    }

    /**
     * 상단 구조 앵커 해시. 라벨이 없으면 "none".
     *  - 순서는 화면 트리 순서(위→아래)를 유지하고, 같은 라벨 중복은 한 번만 센다.
     *  - 창 전체에서 상단 라벨이 통째로 바뀌면 해시가 달라진다.
     */
    fun topAnchorHash(labels: List<String>): String {
        val norm = ArrayList<String>(TOP_ANCHOR_MAX_LABELS)
        for (raw in labels) {
            val n = normalizeAnchorLabel(raw)
            if (n.isEmpty() || n == "#") continue
            if (norm.contains(n)) continue
            norm.add(n)
            if (norm.size >= TOP_ANCHOR_MAX_LABELS) break
        }
        if (norm.isEmpty()) return "none"
        val joined = norm.joinToString("|")
        return Integer.toHexString(joined.hashCode())
    }

    /** 하드 키가 다른가(스냅샷 때와 지금이 다른 화면). 저장 키가 비어 있으면(구버전·테스트) 막지 않는다. */
    fun isHardStale(storedHard: String, currentHard: String): Boolean =
        storedHard.isNotEmpty() && storedHard != currentHard

    /**
     * v1.2.10-test (code 77, Gemini Round 2 P1): 캡처↔스캔 일치(frameSynced)용 레이아웃 앵커.
     *  클릭 가능 요소 중심을 [LAYOUT_CELL] 격자에 양자화해 목록으로 만든다 — 스크롤·리스트 밀림으로 요소들이
     *  옮겨지면 해시가 달라지고, 숫자·시각·커서·타이핑 표시 변화는 중심이 그대로라 해시가 같다.
     *  (하드 키는 tap_id stale 판정에 그대로 두고, frameSyncKey 에만 더한다.)
     */
    const val LAYOUT_CELL = 24

    fun quantizePoint(x: Int, y: Int): String = "${x / LAYOUT_CELL},${y / LAYOUT_CELL}"

    fun layoutHash(points: List<String>): String {
        if (points.isEmpty()) return "none"
        return Integer.toHexString(points.joinToString("|").hashCode())
    }

    /** 구조 앵커 라벨(하단 탭 선택 표시 "~s"·시트/다이얼로그 "#sheet" 포함)을 그대로 받므로 하단 전환도 구분된다. */
    fun frameSyncKey(hardKey: String, layout: String): String = "$hardKey|$layout"

    /** tap_id 신선도 판정 결과. */
    enum class TapFreshness {
        /** 하드 키 일치 + 라이브 요소 일치(또는 내용 변화 없음) → 탭 진행. */
        OK,
        /** 하드 키 불일치 — 화면 전환·키보드·대화상자·인앱 화면 이동. */
        STALE_HARD_KEY,
        /** 내용이 바뀌었는데 라이브 대조를 못 했다(스캔 예외) — 안전하게 거부. */
        STALE_CONTENT_UNVERIFIED,
        /** 요소가 사라졌거나 움직였거나(모호 후보 포함) 같은 요소가 아니다. */
        STALE_MOVED
    }

    /**
     * tap_id 실행 직전 판정(순수 함수 — 서비스는 이 결과에 따라 거부 이유만 매핑한다).
     * @param hardMatches 스냅샷 하드 키 == 현재 하드 키
     * @param contentChanged 스냅샷 내용 키 != 현재 내용 키
     * @param verdictFound 라이브 스캔에서 같은 요소를 찾았는가 (verdict == null 이면 false)
     * @param verdictMoved 라이브 요소가 움직였거나 사라졌거나 모호한가 (verdict == null 이면 false)
     */
    fun evaluateTapFreshness(
        hardMatches: Boolean,
        contentChanged: Boolean,
        verdictFound: Boolean,
        verdictMoved: Boolean
    ): TapFreshness = when {
        !hardMatches -> TapFreshness.STALE_HARD_KEY
        verdictMoved -> TapFreshness.STALE_MOVED
        !verdictFound && contentChanged -> TapFreshness.STALE_CONTENT_UNVERIFIED
        else -> TapFreshness.OK
    }
}
