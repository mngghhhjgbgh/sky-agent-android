package com.skyagent.app.tools

import kotlin.math.abs
import kotlin.math.hypot

/**
 * v1.2.7-test (code 49): 직접 tap(x, y) 오클릭 가드 + tap_id 라이브 이동 검사 — 순수 Kotlin(Android 의존성 없음).
 *
 * 남아 있던 간헐적 오클릭의 두 구멍을 막는다.
 *  1) 모델이 tap_id 대신 임의 좌표 tap(x, y)를 던질 때: 그 좌표가 작은 클릭 가능 버튼 바로 옆의
 *     빈 여백이면(허용 [tolerancePx] — 짧은 변×[SNAP_TOLERANCE_FRACTION], 18~36px) 그 버튼 중심으로
 *     미세하게 스냅한다. 단
 *     · 좌표가 이미 클릭 요소 안이면 건드리지 않는다(가장 안쪽 요소를 tapped_target 으로 알려만 준다).
 *     · 스냅 가능한(작은 버튼: 최대 변 ≤ 짧은 변×[SNAP_MAX_BOX_FRACTION], 면적 ≤ [SNAP_MAX_AREA_FRACTION],
 *       중심 이동 ≤ 짧은 변×[SNAP_MAX_SHIFT_FRACTION]) 요소가 허용 거리 안에 **정확히 1개**일 때만 스냅한다.
 *       둘 이상이면 모호하므로 스냅하지 않는다(인접 버튼 오클릭 방지).
 *     · 키보드가 올라와 있으면 키보드 위쪽 경계([keyboardTopPx]) 아래의 탭은 키보드 키 입력이므로,
 *       그리고 하단 시스템 내비게이션 바([navBarTopPx]) 아래의 탭은 홈·뒤로 버튼이므로 절대 스냅하지 않는다.
 *     · 접근성 노드가 없는 게임·캔버스 화면은 후보가 없으니 원래 좌표 그대로 통과한다.
 *  2) tap_id(tapById)로 누르기 직전, 번호표를 만든 뒤 화면이 움직였는지 실제 후보를 다시 스캔해
 *     같은 요소의 현재 중심이 스냅샷과 크게 달라졌거나 사라졌으면 누르지 않는다.([checkLiveMove])
 *     · res_id 와 라벨을 **복합 키**로 매칭한다 — 리스트(DM·피드)에서 같은 res_id 를 공유하는 다른 행이
 *       옆자리로 들어와도 라벨이 다르면 다른 요소로 보고 거부한다.
 *     · 박스 크기를 알면 스냅샷 중심이 라이브 박스(+6 norm) 안에 있고 이동이
 *       dx ≤ min(18, 박스폭×0.35), dy ≤ min(14, 박스높이×0.35) 이내일 때만 허용한다(작은 버튼 빗나감 방지).
 *
 * JVM 단위 테스트(TapTargetSnapTest)로 검증한다.
 */
object TapTargetSnap {

    /** 스냅 허용 거리(px)의 기준값 — 실제로는 [tolerancePx] 가 화면 크기에 맞춰 계산한다(FHD+ 1080×2400 ≈ 27px). */
    const val SNAP_TOLERANCE_PX = 24f

    /** 스냅 허용 거리 = 짧은 변 × 이 비율, [SNAP_TOLERANCE_MIN_PX]..[SNAP_TOLERANCE_MAX_PX] 로 clamp. */
    const val SNAP_TOLERANCE_FRACTION = 0.025f
    const val SNAP_TOLERANCE_MIN_PX = 18f
    const val SNAP_TOLERANCE_MAX_PX = 36f

    /** 스냅으로 옮길 수 있는 최대 중심 이동 거리(짧은 변 대비 비율) — FHD+ 1080×2400 ≈ 97px. */
    const val SNAP_MAX_SHIFT_FRACTION = 0.09f

    /** 스냅 대상으로 인정할 박스 최대 변(화면 짧은 변 대비 비율). */
    const val SNAP_MAX_BOX_FRACTION = 0.20f

    /** 스냅 대상으로 인정할 박스 최대 면적(화면 대비 비율). */
    const val SNAP_MAX_AREA_FRACTION = 0.08f

    /** 스냅하지 않을 때 "이 좌표 아래 요소"를 알려 주기 위해 찾아보는 거리(px). */
    const val REPORT_RADIUS_PX = 36f

    /** tap_id 라이브 이동 검사: 가로 이동 허용 상한(0~1000 정규화). */
    const val MAX_MOVE_NORM = 18

    /** tap_id 라이브 이동 검사: 세로 이동 허용 상한(0~1000 정규화) — 세로는 1 norm 이 더 큰 픽셀(2.4px). */
    const val MAX_MOVE_Y_NORM = 14

    /** 라이브 박스 판정: 스냅샷 중심이 라이브 박스 밖으로 벗어나도 이만큼(norm)은 같은 요소로 본다. */
    const val RECT_SLOP_NORM = 6

    /** 라이브 요소 매칭 반경(0~1000 정규화) — 같은 res_id+라벨/라벨 요소를 찾을 때의 최대 거리. */
    const val MATCH_RADIUS_NORM = 120

    /** 라벨도 없거나 res_id 만으로 찾을 때의 근접 매칭 반경(0~1000 정규화). */
    const val BLANK_MATCH_RADIUS_NORM = 28

    /** 라벨 비교 최대 길이(스냅샷 라벨은 40자로 잘려 있다). */
    const val LABEL_MATCH_CHARS = 40

    /** 화면의 클릭·입력 후보 하나(좌표는 화면 픽셀). */
    data class Candidate(
        val label: String = "",
        val resId: String = "",
        val iconHint: String = "",
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0,
        val clickable: Boolean = false,
        val editable: Boolean = false,
        val enabled: Boolean = true
    ) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
        val centerX: Float get() = (left + right) / 2f
        val centerY: Float get() = (top + bottom) / 2f
        val area: Long get() = width.toLong() * height.toLong()
    }

    /** tap 좌표 보정 결과. */
    data class Resolution(
        /** 최종 탭할 화면 픽셀 좌표. */
        val x: Float,
        val y: Float,
        /** 스냅으로 좌표가 바뀌었는지. */
        val snapped: Boolean,
        /** 실제 누른(또는 누르려던) 요소 — 없으면 null. */
        val target: Candidate?,
        /** "inside" | "snapped" | "ambiguous" | "blank" | "ime" | "nav" */
        val reason: String,
        /** 원래 좌표에서 최종 좌표까지 이동한 픽셀 거리. */
        val shiftPx: Float
    )

    /** 라이브 스캔에서 얻은 요소(중심·박스는 0~1000 정규화, 박스를 모르면 0). */
    data class Live(
        val label: String = "",
        val resId: String = "",
        val centerX: Int = 0,
        val centerY: Int = 0,
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0,
        val clickable: Boolean = false,
        val enabled: Boolean = true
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
        /** "res_id+label" | "res_id" | "label" | "proximity" | "res_id_label_mismatch" | "none" */
        val matchBy: String
    )

    /** 화면 크기에 맞춘 스냅 허용 거리(px). 1080×2400 → 27px, 1440×3200 → 36px, 720×1600 → 18px. */
    fun tolerancePx(screenW: Int, screenH: Int): Float {
        if (screenW <= 0 || screenH <= 0) return SNAP_TOLERANCE_MIN_PX
        return (minOf(screenW, screenH) * SNAP_TOLERANCE_FRACTION)
            .coerceIn(SNAP_TOLERANCE_MIN_PX, SNAP_TOLERANCE_MAX_PX)
    }

    /** 화면 크기에 맞춘 최대 중심 이동 거리(px). 1080×2400 → 97px. */
    fun maxShiftPx(screenW: Int, screenH: Int): Float {
        if (screenW <= 0 || screenH <= 0) return 0f
        return minOf(screenW, screenH) * SNAP_MAX_SHIFT_FRACTION
    }

    private fun distToRect(c: Candidate, x: Float, y: Float): Float {
        val dx = maxOf(c.left - x, 0f, x - c.right)
        val dy = maxOf(c.top - y, 0f, y - c.bottom)
        return hypot(dx, dy)
    }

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
     * 요청 픽셀 좌표 (xPx, yPx)를 실제로 누를 좌표로 확정한다.
     * @param tolerancePx <= 0 이면 화면 크기 기준 [tolerancePx] 를 쓴다.
     * @param keyboardTopPx 소프트 키보드 위쪽 경계(px), 없으면 -1 이하.
     * @param navBarTopPx 하단 내비게이션 바 위쪽 경계(px), 없으면 -1 이하.
     */
    fun resolve(
        candidates: List<Candidate>,
        xPx: Float,
        yPx: Float,
        screenW: Int,
        screenH: Int,
        tolerancePx: Float = -1f,
        keyboardTopPx: Int = -1,
        navBarTopPx: Int = -1
    ): Resolution {
        if (screenW <= 0 || screenH <= 0) return Resolution(xPx, yPx, false, null, "blank", 0f)
        // 키보드 영역 탭은 키보드 키 입력이다 — 스냅 금지.
        if (keyboardTopPx > 0 && yPx >= keyboardTopPx) return Resolution(xPx, yPx, false, null, "ime", 0f)
        // 하단 내비게이션 바 영역 탭은 시스템 홈/뒤로 버튼이다 — 스냅 금지.
        if (navBarTopPx > 0 && yPx >= navBarTopPx) return Resolution(xPx, yPx, false, null, "nav", 0f)
        val tol = if (tolerancePx > 0f) tolerancePx else tolerancePx(screenW, screenH)
        val valid = candidates.filter { it.enabled && it.width > 0 && it.height > 0 && (it.clickable || it.editable) }
        // 1) 이미 클릭 요소 안: 가장 작은(안쪽) 요소를 그대로 누른다.
        val inside = valid.filter { xPx >= it.left && xPx <= it.right && yPx >= it.top && yPx <= it.bottom }
        if (inside.isNotEmpty()) {
            val t = inside.minWithOrNull(compareBy<Candidate> { it.area }.thenBy { it.width.toLong() })
            return Resolution(xPx, yPx, false, t, "inside", 0f)
        }
        // 2) 빈 여백: 작은 클릭 버튼이 허용 거리 안에 정확히 하나면 중심으로 스냅.
        val near = valid.filter { isSnapEligible(it, screenW, screenH) && distToRect(it, xPx, yPx) <= tol }
        if (near.size == 1) {
            val t = near[0]
            val cx = t.centerX.coerceIn(0f, (screenW - 1).coerceAtLeast(0).toFloat())
            val cy = t.centerY.coerceIn(0f, (screenH - 1).coerceAtLeast(0).toFloat())
            val shift = hypot(cx - xPx, cy - yPx)
            if (shift <= maxShiftPx(screenW, screenH)) {
                return Resolution(cx, cy, true, t, "snapped", shift)
            }
        }
        // 3) 스냅하지 않음 — 보고용으로 가장 가까운 요소(클릭 여부 무관)를 찾는다.
        val reportable = candidates.filter { it.enabled && it.width > 0 && it.height > 0 }
        val nearest = reportable.minByOrNull { distToRect(it, xPx, yPx) }
        val report = if (nearest != null && distToRect(nearest, xPx, yPx) <= REPORT_RADIUS_PX) nearest else null
        val reason = if (near.size >= 2) "ambiguous" else "blank"
        return Resolution(xPx, yPx, false, report, reason, 0f)
    }

    /**
     * tap_id 스냅샷의 요소(prevLabel/prevResId/prevX/prevY, 정규화 좌표)가 지금 화면에서
     * 어디 있는지 라이브 후보에서 찾아 이동 여부를 판정한다.
     *  - res_id+라벨 복합 키 → (res_id만) → 라벨 → 둘 다 없으면 근접([BLANK_MATCH_RADIUS_NORM]) 순으로 찾는다.
     *    res_id 가 같아도 라벨이 다르면 리스트의 다른 행으로 보고 거부한다(res_id_label_mismatch).
     *  - 찾지 못하면 found=false·moved=true(사라짐 → 누르지 않는다).
     *  - 박스를 알면: 스냅샷 중심이 라이브 박스(+[RECT_SLOP_NORM]) 안에 있고
     *    dx ≤ min(maxMoveNorm, 박스폭×0.35), dy ≤ min([MAX_MOVE_Y_NORM], 박스높이×0.35) 여야 통과.
     */
    fun checkLiveMove(
        prevLabel: String,
        prevResId: String,
        prevX: Int,
        prevY: Int,
        live: List<Live>,
        maxMoveNorm: Int = MAX_MOVE_NORM
    ): MoveVerdict {
        val pool = live.filter { it.enabled && it.clickable }
        fun nearest(predicate: (Live) -> Boolean, radius: Int): Live? =
            pool.asSequence()
                .filter(predicate)
                .map { it to hypot((it.centerX - prevX).toFloat(), (it.centerY - prevY).toFloat()) }
                .filter { it.second <= radius.toFloat() }
                .minByOrNull { it.second }
                ?.first
        val rid = prevResId.trim()
        val lbl = prevLabel.trim().take(LABEL_MATCH_CHARS)
        val sameRes: (Live) -> Boolean = { it.resId.trim().equals(rid, ignoreCase = true) }
        val sameLabel: (Live) -> Boolean = {
            it.label.trim().take(LABEL_MATCH_CHARS).equals(lbl, ignoreCase = true)
        }
        var matchBy = "none"
        var m: Live? = null
        when {
            rid.isNotEmpty() && lbl.isNotEmpty() -> {
                m = nearest({ sameRes(it) && sameLabel(it) }, MATCH_RADIUS_NORM)
                if (m != null) {
                    matchBy = "res_id+label"
                } else {
                    // 같은 res_id 가 근처에 있지만 라벨이 다르다 → 리스트에서 다른 행이 자리를 차지한 것.
                    val other = nearest(sameRes, MATCH_RADIUS_NORM)
                    if (other != null) {
                        return MoveVerdict(false, true, other.centerX, other.centerY, 0, 0, "res_id_label_mismatch")
                    }
                }
            }
            rid.isNotEmpty() -> {
                m = nearest(sameRes, BLANK_MATCH_RADIUS_NORM)
                if (m != null) matchBy = "res_id"
            }
            lbl.isNotEmpty() -> {
                m = nearest(sameLabel, MATCH_RADIUS_NORM)
                if (m != null) matchBy = "label"
            }
            else -> {
                m = nearest({ true }, BLANK_MATCH_RADIUS_NORM)
                if (m != null) matchBy = "proximity"
            }
        }
        val hit = m ?: return MoveVerdict(false, true, -1, -1, 0, 0, "none")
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
