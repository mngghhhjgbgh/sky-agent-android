package com.skyagent.app.tools

import kotlin.math.abs
import kotlin.math.hypot

/**
 * v1.2.7-test (code 50): 직접 `tap(x, y)` 의 스냅샷 대조 가드 — 순수 Kotlin(Android 의존성 없음).
 *
 * 왜 필요한가:
 *  - code 49 까지 `tap_id` 에는 stateKey 비교 + 라이브 이동 검사가 있었지만, 프롬프트 3·4순위로 허용된
 *    `tap(x, y)` 에는 검증이 하나도 없었다. 모델이 화면을 보고 좌표를 정한 뒤 응답·추론 왕복(수백 ms~수초)
 *    사이에 피드 로딩·광고·토스트·화면 전환이 일어나면, 그 좌표에는 전혀 다른 요소가 들어와 있다.
 *  - 해결: 마지막 `uiElementsArray` 가 모델에게 준 스냅샷(요소 목록 + 패키지 + IME 상단)을 보관하고,
 *    tap 실행 직전 라이브 스캔 결과와 **같은 지점**에서 비교한다.
 *      · 패키지가 바뀌었거나 IME 상단이 [IME_TOLERANCE_PX] 넘게 달라짐 → stale_screen
 *      · 스냅샷에 있던 요소가 지금 없음 → stale_target_gone
 *      · 같은 자리에 다른 요소가 들어옴 → stale_target_changed
 *      · 스냅샷에는 빈 곳이었는데 지금 요소가 생김 → stale_new_target_appeared
 *      · 둘 다 빈 곳이면 통과(캔버스·게임·빈 여백 탭)
 *    같은 요소 판정: 양쪽 res_id 가 있으면 res_id 일치 우선(라벨이 숫자 등으로 바뀌어도 같은 요소),
 *    없으면 className + 정규화 라벨(숫자→#) 일치, 또는 IoU ≥ 0.7 / 중심 거리 ≤ 3 norm.
 *
 * JVM 단위 테스트(TapSnapshotGuardTest)로 검증한다.
 */
object TapSnapshotGuard {

    /** IME 상단 y(px) 차이가 이보다 크면 키보드가 열리거나 닫힌 것 → stale. */
    const val IME_TOLERANCE_PX = 20

    /** 같은 요소로 보는 두 박스의 IoU 하한. */
    const val SAME_IOU = 0.70f

    /** 라벨이 한쪽만 비어 있을 때 같은 요소로 보는 중심 거리(0~1000 정규화). */
    const val SAME_CENTER_NORM = 3

    /** 0~1000 정규화 사각형을 가진 스냅샷/라이브 요소 하나. */
    data class El(
        val label: String = "",
        val resId: String = "",
        val className: String = "",
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0,
        val clickable: Boolean = false,
        val editable: Boolean = false,
        val tapId: Int = 0,
        /** v1.2.7-test (code 52): 같은 res_id+라벨 버튼이 여러 행에 있을 때 행·영역 구분. */
        val zone: String = "",
        val rowContext: String = ""
    ) {
        val hasRect: Boolean get() = right > left && bottom > top
        val area: Long get() = if (hasRect) (right - left).toLong() * (bottom - top).toLong() else 0L
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
        fun contains(nx: Int, ny: Int): Boolean = hasRect && nx in left..right && ny in top..bottom
    }

    enum class Verdict {
        OK,
        STALE_SCREEN,
        STALE_TARGET_GONE,
        STALE_TARGET_CHANGED,
        STALE_NEW_TARGET
    }

    data class Result(
        val ok: Boolean,
        val verdict: Verdict,
        val reason: String,
        val snapshotEl: El? = null,
        val liveEl: El? = null,
        val liveTapId: Int = 0
    ) {
        val stale: Boolean get() = !ok
    }

    /** 라벨 정규화: 소문자·공백 축소·연속 숫자를 '#' 로(재생 시간·좋아요 수 같은 동적 텍스트 흡수). */
    fun normalizeLabel(raw: String): String {
        val s = raw.trim().lowercase().replace(Regex("\\s+"), " ")
        return s.replace(Regex("\\d+"), "#")
    }

    /** 그 지점을 덮는 요소 중 **면적이 가장 작은(가장 안쪽)** 요소. 없으면 null. */
    fun atPoint(elements: List<El>, nx: Int, ny: Int): El? =
        elements.asSequence()
            .filter { it.contains(nx, ny) }
            .minWithOrNull(compareBy<El> { it.area }.thenBy { it.clickable })

    private fun iou(a: El, b: El): Float {
        if (!a.hasRect || !b.hasRect) return 0f
        val iw = minOf(a.right, b.right) - maxOf(a.left, b.left)
        val ih = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        if (iw <= 0 || ih <= 0) return 0f
        val inter = iw.toLong() * ih.toLong()
        val union = a.area + b.area - inter
        return if (union <= 0L) 0f else inter.toFloat() / union.toFloat()
    }

    /** 두 요소가 같은 요소인가. */
    fun sameElement(a: El, b: El): Boolean {
        // v1.2.7-test (code 52): 같은 지점이라도 행 맥락이 다르면 리스트가 한 행 밀린 것이다 → 다른 요소.
        //  (row_context 를 한쪽만 모르면 빈 값 = 모름이므로 예전처럼 res_id/라벨로 판정한다)
        if (!UiDuplicateDisambiguator.rowContextCompatible(a.rowContext, b.rowContext)) return false
        if (!UiDuplicateDisambiguator.zoneCompatible(a.zone, b.zone)) return false
        val ra = a.resId.trim()
        val rb = b.resId.trim()
        if (ra.isNotEmpty() && rb.isNotEmpty()) {
            return ra.equals(rb, ignoreCase = true)
        }
        val ca = a.className.trim()
        val cb = b.className.trim()
        if (ca.isNotEmpty() && cb.isNotEmpty() && !ca.equals(cb, ignoreCase = true)) return false
        val la = normalizeLabel(a.label)
        val lb = normalizeLabel(b.label)
        if (la.isNotEmpty() && lb.isNotEmpty()) {
            if (la == lb) return true
            // 라벨이 다르면 박스가 거의 같을 때만 같은 요소(문자만 갱신된 경우 등)로 본다.
            return a.hasRect && b.hasRect && iou(a, b) >= SAME_IOU
        }
        if (a.hasRect && b.hasRect) {
            if (iou(a, b) >= SAME_IOU) return true
            val d = hypot((a.centerX - b.centerX).toFloat(), (a.centerY - b.centerY).toFloat())
            return d <= SAME_CENTER_NORM.toFloat()
        }
        return abs(a.left - b.left) <= SAME_CENTER_NORM && abs(a.top - b.top) <= SAME_CENTER_NORM &&
            abs(a.right - b.right) <= SAME_CENTER_NORM && abs(a.bottom - b.bottom) <= SAME_CENTER_NORM
    }

    /**
     * 요청 지점 (nx, ny)(0~1000 정규화)에서 마지막 스냅샷과 라이브 스캔을 대조한다.
     * @param samePackage 스냅샷 때와 지금의 전경 패키지가 같은가
     * @param imeTopDeltaPx IME 상단 y(px) 변화량의 절댓값
     */
    fun compare(
        nx: Int,
        ny: Int,
        snapshot: List<El>,
        live: List<El>,
        samePackage: Boolean = true,
        imeTopDeltaPx: Int = 0
    ): Result {
        if (!samePackage || abs(imeTopDeltaPx) > IME_TOLERANCE_PX) {
            return Result(false, Verdict.STALE_SCREEN, "stale_screen", null, null)
        }
        if (snapshot.isEmpty()) return Result(true, Verdict.OK, "no_snapshot", null, null)
        val snapEl = atPoint(snapshot, nx, ny)
        val liveEl = atPoint(live, nx, ny)
        if (snapEl == null && liveEl == null) {
            return Result(true, Verdict.OK, "blank", null, null)
        }
        if (snapEl != null && liveEl == null) {
            return Result(false, Verdict.STALE_TARGET_GONE, "stale_target_gone", snapEl, null)
        }
        if (snapEl == null && liveEl != null) {
            return Result(
                false, Verdict.STALE_NEW_TARGET, "stale_new_target_appeared",
                null, liveEl, liveEl.tapId
            )
        }
        val s = snapEl!!
        val l = liveEl!!
        if (sameElement(s, l)) {
            return Result(true, Verdict.OK, "same_element", s, l, l.tapId)
        }
        return Result(false, Verdict.STALE_TARGET_CHANGED, "stale_target_changed", s, l, l.tapId)
    }
}
