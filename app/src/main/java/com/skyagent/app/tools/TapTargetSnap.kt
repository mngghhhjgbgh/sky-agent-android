package com.skyagent.app.tools

import kotlin.math.abs
import kotlin.math.hypot

/**
 * v1.2.7-test (code 50): 직접 tap(x, y) 보수적 확인 + tap_id 라이브 이동 검사 — 순수 Kotlin(Android 의존성 없음).
 *
 * code 49 는 빈 여백을 찌른 tap 을 27px 이내 "작은 버튼 정확히 1개"면 **최대 97px까지 그 버튼 중심으로
 * 자동 스냅**했다. 그런데
 *  - 97px 는 1080×2400 기준 약 28~37dp 라서 인접 아이콘(간격 32~48dp)의 전혀 다른 버튼을 눌러 버릴 수 있고,
 *  - 빈 여백 탭(키보드 닫기·팝업 바깥 닫기·영상 컨트롤·포커스 해제)은 정상 조작인데 이를 조용히 다른 버튼
 *    클릭으로 바꿔치기하면 사용자에게는 이유 없는 오클릭으로 보인다.
 *  - 후보가 "라벨 있는 것만"이라 실제로는 무라벨 아이콘 버튼이 둘인데 하나만 세어 "정확히 1개"가 되는 착시도 있었다.
 *
 * v1.2.7-test (code 50) 부터:
 *  1) **자동 좌표 이동(스냅)을 완전히 제거**한다. 탭 좌표는 언제나 모델이 요청한 좌표 그대로다.
 *  2) 요청 점이 어떤 클릭/입력 요소 안에도 없고(빈 여백) 반경 [tolerancePx](짧은 변×0.02 = 1080 기준 21.6px)
 *     안에 작은 클릭 가능 버튼(무라벨 포함)이 있으면 **탭하지 않고** blocked=true 로 돌려준다.
 *     호출부는 status=error · reason=tap_needs_confirm · nearest 후보(label/res_id/icon_hint/center/tap_id) 안내를
 *     돌려주고, 모델은 안내된 tap_id·center 로 다시 누른다. 정말 빈 곳을 눌러야 하면 force=true 로 통과한다.
 *  3) tap_id 라이브 이동 검사(checkLiveMove)는 라벨·res_id 가 둘 다 없는 요소에 한해서만 className 일치 +
 *     반경 [BLANK_MATCH_RADIUS_NORM](14 norm) 근접을 허용한다(28 norm 무조건 근접 폴백 제거).
 *
 * JVM 단위 테스트(TapTargetSnapTest)로 검증한다.
 */
object TapTargetSnap {

    /** 확인(blocked) 반경 기준값 — 실제로는 [tolerancePx] 가 화면 크기에 맞춰 계산한다(FHD+ 1080×2400 ≈ 21.6px). */
    const val CONFIRM_TOLERANCE_PX = 21.6f

    /** 확인 반경 = 짧은 변 × 이 비율, [CONFIRM_TOLERANCE_MIN_PX]..[CONFIRM_TOLERANCE_MAX_PX] 로 clamp. */
    const val CONFIRM_TOLERANCE_FRACTION = 0.02f
    const val CONFIRM_TOLERANCE_MIN_PX = 14f
    const val CONFIRM_TOLERANCE_MAX_PX = 28f

    /** (호환 상수) code 49 자동 스냅의 최대 이동 거리 — 이제 사용하지 않는다(스냅 제거). */
    const val SNAP_MAX_SHIFT_FRACTION = 0.09f

    /** 확인(blocked) 대상으로 인정할 박스 최대 변(화면 짧은 변 대비 비율). */
    const val SNAP_MAX_BOX_FRACTION = 0.20f

    /** 확인(blocked) 대상으로 인정할 박스 최대 면적(화면 대비 비율). */
    const val SNAP_MAX_AREA_FRACTION = 0.08f

    /** 탭하지 않을 때 "이 좌표 아래 요소"를 알려 주기 위해 찾아보는 거리(px). */
    const val REPORT_RADIUS_PX = 36f

    /** tap_id 라이브 이동 검사: 가로 이동 허용 상한(0~1000 정규화). */
    const val MAX_MOVE_NORM = 18

    /** tap_id 라이브 이동 검사: 세로 이동 허용 상한(0~1000 정규화) — 세로는 1 norm 이 더 큰 픽셀(2.4px). */
    const val MAX_MOVE_Y_NORM = 14

    /** 라이브 박스 판정: 스냅샷 중심이 라이브 박스 밖으로 벗어나도 이만큼(norm)은 같은 요소로 본다. */
    const val RECT_SLOP_NORM = 6

    /** 라이브 요소 매칭 반경(0~1000 정규화) — 같은 res_id+라벨/라벨 요소를 찾을 때의 최대 거리. */
    const val MATCH_RADIUS_NORM = 120

    /** 라벨도 res_id 도 없는 요소의 근접 매칭 반경(0~1000 정규화) — code 50: 28 → 14. */
    const val BLANK_MATCH_RADIUS_NORM = 14

    /** 라벨 비교 최대 길이(스냅샷 라벨은 40자로 잘려 있다). */
    const val LABEL_MATCH_CHARS = 40

    /** 화면의 클릭·입력 후보 하나(좌표는 화면 픽셀). */
    data class Candidate(
        val label: String = "",
        val resId: String = "",
        val iconHint: String = "",
        val className: String = "",
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0,
        val clickable: Boolean = false,
        val editable: Boolean = false,
        val enabled: Boolean = true,
        /** v1.2.7-test (code 52): 같은 모양 버튼 구분용 영역·행 맥락. */
        val zone: String = "",
        val rowContext: String = ""
    ) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
        val centerX: Float get() = (left + right) / 2f
        val centerY: Float get() = (top + bottom) / 2f
        val area: Long get() = width.toLong() * height.toLong()
    }

    /** tap 좌표 판정 결과. */
    data class Resolution(
        /** 최종 탭할 화면 픽셀 좌표(자동 이동 없음 — 항상 요청 좌표). */
        val x: Float,
        val y: Float,
        /** (호환 필드) 자동 스냅은 제거됐으므로 항상 false. */
        val snapped: Boolean,
        /** true 면 탭을 실행하지 말고 확인을 요청해야 한다(status=error, reason=tap_needs_confirm). */
        val blocked: Boolean = false,
        /** inside 면 가장 안쪽 요소, 그 밖에는 보고용으로 가장 가까운 요소. */
        val target: Candidate?,
        /** blocked 일 때 모델에게 제안할 가까운 버튼(없으면 null). */
        val suggested: Candidate? = null,
        /** "inside" | "needs_confirm" | "ambiguous" | "blank" | "force" | "ime" | "nav" */
        val reason: String,
        /** (호환 필드) 자동 이동이 없으므로 항상 0. */
        val shiftPx: Float
    )

    /** 라이브 스캔에서 얻은 요소(중심·박스는 0~1000 정규화, 박스를 모르면 0). */
    data class Live(
        val label: String = "",
        val resId: String = "",
        val className: String = "",
        val centerX: Int = 0,
        val centerY: Int = 0,
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0,
        val clickable: Boolean = false,
        val enabled: Boolean = true,
        /** v1.2.7-test (code 52): 같은 모양 버튼 구분용 영역·행 맥락. */
        val zone: String = "",
        val rowContext: String = ""
    ) {
        val hasRect: Boolean get() = right > left && bottom > top
    }

    /** tap_id 라이브 이동 검사 결과. */
    data class MoveVerdict(
        val found: Boolean,
        val moved: Boolean,
        val liveX: Int,
        val liveY: Int,
        val dxNorm: Int,
        val dyNorm: Int,
        /** "res_id+label" | "res_id" | "label" | "class+proximity" | "proximity" | "res_id_label_mismatch" | "none" */
        val matchBy: String
    )

    /** 화면 크기에 맞춘 확인(blocked) 반경(px). 1080×2400 → 21.6px, 1440×3200 → 28px, 720×1600 → 14.4px. */
    fun tolerancePx(screenW: Int, screenH: Int): Float {
        if (screenW <= 0 || screenH <= 0) return CONFIRM_TOLERANCE_MIN_PX
        return (minOf(screenW, screenH) * CONFIRM_TOLERANCE_FRACTION)
            .coerceIn(CONFIRM_TOLERANCE_MIN_PX, CONFIRM_TOLERANCE_MAX_PX)
    }

    /** (호환) code 49 자동 스냅의 최대 이동 거리(px). 이제 스냅에 쓰지 않는다. */
    fun maxShiftPx(screenW: Int, screenH: Int): Float {
        if (screenW <= 0 || screenH <= 0) return 0f
        return minOf(screenW, screenH) * SNAP_MAX_SHIFT_FRACTION
    }

    private fun distToRect(c: Candidate, x: Float, y: Float): Float {
        val dx = maxOf(c.left - x, 0f, x - c.right)
        val dy = maxOf(c.top - y, 0f, y - c.bottom)
        return hypot(dx, dy)
    }

    private fun distToCenter(c: Candidate, x: Float, y: Float): Float =
        hypot(c.centerX - x, c.centerY - y)

    /** 박스가 "작은 버튼"으로 볼 만한 크기인가(넓은 바·리스트 행·컨테이너 제외). */
    fun isSnapEligible(c: Candidate, screenW: Int, screenH: Int): Boolean {
        if (screenW <= 0 || screenH <= 0) return false
        if (c.width <= 0 || c.height <= 0) return false
        val shortSide = minOf(screenW, screenH).toFloat()
        val maxSide = maxOf(c.width, c.height).toFloat()
        if (maxSide > shortSide * SNAP_MAX_BOX_FRACTION) return false
        val frac = c.area.toDouble() / (screenW.toDouble() * screenH.toDouble())
        return frac <= SNAP_MAX_AREA_FRACTION.toDouble()
    }

    /**
     * 요청 픽셀 좌표 (xPx, yPx)를 어떻게 다룰지 확정한다. **좌표를 옮기지 않는다.**
     * @param tolerancePx <= 0 이면 화면 크기 기준 [tolerancePx] 를 쓴다.
     * @param keyboardTopPx 소프트 키보드 위쪽 경계(px), 없으면 -1 이하.
     * @param navBarTopPx 하단 내비게이션 바 위쪽 경계(px), 없으면 -1 이하.
     * @param force true 면 빈 여백+근접 버튼이어도 막지 않고 원래 좌표로 통과한다.
     * @param allowConfirm false 면 blocked 판정을 하지 않는다(tap_id 내부 호출 등).
     */
    fun resolve(
        candidates: List<Candidate>,
        xPx: Float,
        yPx: Float,
        screenW: Int,
        screenH: Int,
        tolerancePx: Float = -1f,
        keyboardTopPx: Int = -1,
        navBarTopPx: Int = -1,
        force: Boolean = false,
        allowConfirm: Boolean = true
    ): Resolution {
        if (screenW <= 0 || screenH <= 0) {
            return Resolution(xPx, yPx, false, false, null, null, "blank", 0f)
        }
        // 키보드 영역 탭은 키보드 키 입력이다 — 확인(blocked)하지 않는다.
        if (keyboardTopPx > 0 && yPx >= keyboardTopPx) {
            return Resolution(xPx, yPx, false, false, null, null, "ime", 0f)
        }
        // 하단 내비게이션 바 영역 탭은 시스템 홈/뒤로 버튼이다 — 확인하지 않는다.
        if (navBarTopPx > 0 && yPx >= navBarTopPx) {
            return Resolution(xPx, yPx, false, false, null, null, "nav", 0f)
        }
        val tol = if (tolerancePx > 0f) tolerancePx else tolerancePx(screenW, screenH)
        val valid = candidates.filter { it.enabled && it.width > 0 && it.height > 0 && (it.clickable || it.editable) }
        // 1) 이미 클릭 요소 안: 가장 작은(안쪽) 요소를 그대로 누른다.
        val inside = valid.filter { xPx >= it.left && xPx <= it.right && yPx >= it.top && yPx <= it.bottom }
        if (inside.isNotEmpty()) {
            val t = inside.minWithOrNull(compareBy<Candidate> { it.area }.thenBy { it.width.toLong() })
            return Resolution(xPx, yPx, false, false, t, null, "inside", 0f)
        }
        // 2) 빈 여백: 가까운(허용 거리 안) 작은 버튼이 있으면 탭하지 않고 확인을 요청한다.
        val near = valid.filter { isSnapEligible(it, screenW, screenH) && distToRect(it, xPx, yPx) <= tol }
        if (near.isNotEmpty()) {
            val nearest = near.minWithOrNull(compareBy<Candidate> { distToRect(it, xPx, yPx) }.thenBy { distToCenter(it, xPx, yPx) })
            if (allowConfirm && !force) {
                val reason = if (near.size >= 2) "ambiguous" else "needs_confirm"
                return Resolution(xPx, yPx, false, true, nearest, nearest, reason, 0f)
            }
            return Resolution(xPx, yPx, false, false, nearest, null, "force", 0f)
        }
        // 3) 어느 버튼 근처도 아닌 빈 곳 — 원래 좌표로 통과. 보고용으로 가장 가까운 요소만 알려 준다.
        val reportable = candidates.filter { it.enabled && it.width > 0 && it.height > 0 }
        val nearest = reportable.minByOrNull { distToRect(it, xPx, yPx) }
        val report = if (nearest != null && distToRect(nearest, xPx, yPx) <= REPORT_RADIUS_PX) nearest else null
        return Resolution(xPx, yPx, false, false, report, null, "blank", 0f)
    }

    /**
     * tap_id 스냅샷의 요소(prevLabel/prevResId/prevClassName/prevX/prevY, 정규화 좌표)가 지금 화면에서
     * 어디 있는지 라이브 후보에서 찾아 이동 여부를 판정한다.
     *  - res_id+라벨 복합 키 → (res_id만) → 라벨 → (둘 다 없을 때만) className 일치 + 근접([BLANK_MATCH_RADIUS_NORM]) 순.
     *  - res_id 가 같아도 라벨이 다르면 리스트의 다른 행으로 보고 거부한다(res_id_label_mismatch).
     *  - 찾지 못하면 found=false·moved=true(사라짐 → 누르지 않는다).
     *  - 박스를 알면: 스냅샷 중심이 라이브 박스(+[RECT_SLOP_NORM]) 안에 있고
     *    dx ≤ min(maxMoveNorm, 박스폭×0.35), dy ≤ min([MAX_MOVE_Y_NORM], 박스높이×0.35) 여야 통과.
     *  - v1.2.7-test (code 52): 같은 res_id·라벨 버튼이 여러 행에 있으면(피드·댓글·목록·채팅)
     *    [prevRowContext]·[prevZone]이 같은 후보를 먼저 고른다. 같은 모양의 **다른 행** 버튼만 근처에 남아 있으면
     *    같은 버튼으로 착각하지 않고 moved=true · matchBy="row_context_mismatch" 로 거부한다.
     */
    fun checkLiveMove(
        prevLabel: String,
        prevResId: String,
        prevX: Int,
        prevY: Int,
        live: List<Live>,
        maxMoveNorm: Int = MAX_MOVE_NORM,
        prevClassName: String = "",
        prevRowContext: String = "",
        prevZone: String = "",
        /** v1.2.10-test (code 77, Gemini Round 1 F2): 내용 지문이 바뀐 화면에서의 엄격 모드. */
        strict: Boolean = false
    ): MoveVerdict {
        val pool = live.filter { it.enabled && it.clickable }
        fun dist(l: Live): Float = hypot((l.centerX - prevX).toFloat(), (l.centerY - prevY).toFloat())
        fun nearestFrom(list: List<Live>): Live? = list.minByOrNull { dist(it) }
        val rid = prevResId.trim()
        val lbl = prevLabel.trim().take(LABEL_MATCH_CHARS)
        val cls = prevClassName.trim()
        // v1.2.10-test (code 77): 내용이 바뀐 화면에서 텍스트·res_id·class 가 모두 없는 익명 노드는
        //  근접 매칭으로 다른 요소를 잡을 수 있다 → 거부.
        if (strict && rid.isEmpty() && lbl.isEmpty()) {
            return MoveVerdict(false, true, -1, -1, 0, 0, "strict_anonymous")
        }
        val sameRes: (Live) -> Boolean = { it.resId.trim().equals(rid, ignoreCase = true) }
        val sameLabel: (Live) -> Boolean = {
            it.label.trim().take(LABEL_MATCH_CHARS).equals(lbl, ignoreCase = true)
        }
        val baseMatchBy = when {
            rid.isNotEmpty() && lbl.isNotEmpty() -> "res_id+label"
            rid.isNotEmpty() -> "res_id"
            lbl.isNotEmpty() -> "label"
            cls.isNotEmpty() -> "class+proximity"
            else -> "proximity"
        }
        // 라벨이 없으면(res_id 만 있거나 무라벨) 14 norm 근접만 허용, 라벨이 있으면 120 norm 까지 찾는다.
        val radius = if (lbl.isEmpty()) BLANK_MATCH_RADIUS_NORM else MATCH_RADIUS_NORM
        val hits: List<Live> = when {
            rid.isNotEmpty() && lbl.isNotEmpty() -> pool.filter { sameRes(it) && sameLabel(it) }
            rid.isNotEmpty() -> pool.filter { sameRes(it) }
            lbl.isNotEmpty() -> pool.filter { sameLabel(it) }
            cls.isNotEmpty() -> pool.filter { it.className.trim().equals(cls, ignoreCase = true) }
            else -> pool.toList()
        }
        val nearHits = hits.filter { dist(it) <= radius.toFloat() }
        val ctx = prevRowContext.trim()
        var matchBy = baseMatchBy
        var m: Live? = null
        var rowMismatch: Live? = null
        if (ctx.isNotEmpty() && (rid.isNotEmpty() || lbl.isNotEmpty())) {
            // 1) 행 맥락이 정확히 같은 후보 → 2) 행 맥락을 모르는 후보 → 3) 다른 행의 같은 버튼만 있으면 거부.
            val exact = nearHits.filter {
                UiDuplicateDisambiguator.norm(it.rowContext) == UiDuplicateDisambiguator.norm(ctx) &&
                    UiDuplicateDisambiguator.zoneCompatible(prevZone, it.zone)
            }
            val compat = nearHits.filter {
                UiDuplicateDisambiguator.rowContextCompatible(ctx, it.rowContext) &&
                    UiDuplicateDisambiguator.zoneCompatible(prevZone, it.zone)
            }
            when {
                exact.isNotEmpty() -> {
                    m = nearestFrom(exact)
                    matchBy = baseMatchBy + "+row"
                }
                compat.isNotEmpty() -> {
                    m = nearestFrom(compat)
                }
                nearHits.isNotEmpty() -> {
                    rowMismatch = nearestFrom(nearHits)
                }
            }
        } else {
            m = nearestFrom(nearHits)
        }
        if (m == null) {
            if (rowMismatch != null) {
                // 같은 모양의 다른 행 버튼이 근처에 있다 — 착각하지 않고 거부한다.
                return MoveVerdict(true, true, rowMismatch!!.centerX, rowMismatch!!.centerY, 0, 0, "row_context_mismatch")
            }
            if (rid.isNotEmpty() && lbl.isNotEmpty()) {
                // 같은 res_id 가 근처에 있지만 라벨이 다르다 → 리스트에서 다른 행이 자리를 차지한 것.
                val other = nearestFrom(pool.filter { sameRes(it) && dist(it) <= MATCH_RADIUS_NORM.toFloat() })
                if (other != null) {
                    return MoveVerdict(false, true, other.centerX, other.centerY, 0, 0, "res_id_label_mismatch")
                }
            }
            return MoveVerdict(false, true, -1, -1, 0, 0, "none")
        }
        val hit = m!!
        // v1.2.10-test (code 77, Gemini Round 1 F2): 엄격 모드 모호성 — 내용이 바뀐 화면에서 허용 반경 안에
        //  같은 의미의 후보가 여러 개(피드의 반복 좋아요·팔로우·더보기 등)이고 행 맥락으로 하나만 정확히
        //  골랐다고 확인되지 않으면, 가까운 것을 찍지 말고 거부한다.
        if (strict) {
            val exactResolved = ctx.isNotEmpty() &&
                UiDuplicateDisambiguator.norm(hit.rowContext) == UiDuplicateDisambiguator.norm(ctx)
            if (!exactResolved) {
                val rival = nearHits.firstOrNull { other ->
                    other !== hit && dist(other) <= radius.toFloat() &&
                        (ctx.isEmpty() || UiDuplicateDisambiguator.rowContextCompatible(ctx, other.rowContext)) &&
                        UiDuplicateDisambiguator.zoneCompatible(hit.zone, other.zone) &&
                        (kotlin.math.abs(other.centerX - hit.centerX) > 4 || kotlin.math.abs(other.centerY - hit.centerY) > 4)
                }
                if (rival != null) {
                    return MoveVerdict(true, true, hit.centerX, hit.centerY, 0, 0, "strict_ambiguous")
                }
            }
        }
        val dx = hit.centerX - prevX
        val dy = hit.centerY - prevY
        val moved = if (hit.hasRect) {
            val wNorm = hit.right - hit.left
            val hNorm = hit.bottom - hit.top
            val insideSnap = prevX >= hit.left - RECT_SLOP_NORM && prevX <= hit.right + RECT_SLOP_NORM &&
                prevY >= hit.top - RECT_SLOP_NORM && prevY <= hit.bottom + RECT_SLOP_NORM
            val allowDx = minOf(maxMoveNorm, maxOf(8, (wNorm * 0.35f).toInt()))
            val allowDy = minOf(MAX_MOVE_Y_NORM, maxOf(8, (hNorm * 0.35f).toInt()))
            !insideSnap || abs(dx) > allowDx || abs(dy) > allowDy
        } else {
            abs(dx) > maxMoveNorm || abs(dy) > MAX_MOVE_Y_NORM
        }
        return MoveVerdict(true, moved, hit.centerX, hit.centerY, dx, dy, matchBy)
    }

    /** 진단 카드·Logcat 용 한 줄 요약: "(요청)→(최종) 라벨(res_id) [snap]". */
    fun diagLine(
        reqX: Int,
        reqY: Int,
        finalX: Int,
        finalY: Int,
        label: String,
        resId: String,
        snapped: Boolean,
        found: Boolean
    ): String {
        val l = label.trim().replace('\n', ' ').take(24)
        val r = resId.trim().replace('\n', ' ').take(28)
        val name = when {
            l.isNotEmpty() && r.isNotEmpty() -> "$l($r)"
            l.isNotEmpty() -> l
            r.isNotEmpty() -> r
            else -> "-"
        }
        val tag = if (snapped) " [snap]" else ""
        val moved = reqX != finalX || reqY != finalY
        val move = if (moved) "($reqX,$reqY)→($finalX,$finalY)" else "($finalX,$finalY)"
        return when {
            !found -> "$move → -$tag"
            moved -> "$move $name$tag"
            else -> "$move → $name$tag"
        }
    }
}
