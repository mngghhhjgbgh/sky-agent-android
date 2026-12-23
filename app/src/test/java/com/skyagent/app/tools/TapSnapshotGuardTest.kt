package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.7-test (code 50): TapSnapshotGuard 단위 테스트.
 *  - tap(x,y) 실행 직전 스냅샷과 라이브 스캔을 같은 지점에서 대조한다.
 */
class TapSnapshotGuardTest {

    private fun el(
        label: String = "",
        resId: String = "",
        className: String = "",
        l: Int, t: Int, r: Int, b: Int,
        clickable: Boolean = true,
        tapId: Int = 0
    ) = TapSnapshotGuard.El(label, resId, className, l, t, r, b, clickable, false, tapId)

    private val sendSnap = el("보내기", "composer_send", "ImageButton", 880, 900, 960, 960, tapId = 4)
    private val textSnap = el("오늘 뭐 해?", "", "TextView", 100, 300, 600, 360, clickable = false)

    @Test
    fun sameElementPasses() {
        val snap = listOf(sendSnap, textSnap)
        val live = listOf(sendSnap.copy(tapId = 2), el("새 메시지", "", "TextView", 100, 600, 600, 660, clickable = false))
        val r = TapSnapshotGuard.compare(920, 930, snap, live)
        assertTrue(r.ok)
        assertEquals(TapSnapshotGuard.Verdict.OK, r.verdict)
        assertEquals(2, r.liveTapId)
    }

    @Test
    fun resIdMatchingSurvivesDynamicLabelChange() {
        // 좋아요 수·재생 시간처럼 라벨 숫자만 바뀌어도 res_id 가 같으면 같은 요소.
        val snap = listOf(el("좋아요 12", "like_button", "ImageButton", 800, 1500, 880, 1580))
        val live = listOf(el("좋아요 13", "like_button", "ImageButton", 800, 1500, 880, 1580))
        val r = TapSnapshotGuard.compare(840, 1540, snap, live)
        assertTrue(r.ok)
        // res_id 가 없으면 정규화 라벨(숫자→#)로 같은 요소.
        val snap2 = listOf(el("0:04 / 0:30", "", "TextView", 10, 10, 300, 60, clickable = false))
        val live2 = listOf(el("0:05 / 0:30", "", "TextView", 10, 10, 300, 60, clickable = false))
        assertTrue(TapSnapshotGuard.compare(100, 30, snap2, live2).ok)
    }

    @Test
    fun blankToBlankPasses() {
        val snap = listOf(sendSnap)
        val live = listOf(sendSnap)
        val r = TapSnapshotGuard.compare(500, 1500, snap, live)
        assertTrue(r.ok)
        assertEquals("blank", r.reason)
    }

    @Test
    fun elementGoneIsStaleTargetGone() {
        val r = TapSnapshotGuard.compare(920, 930, listOf(sendSnap), emptyList())
        assertFalse(r.ok)
        assertEquals(TapSnapshotGuard.Verdict.STALE_TARGET_GONE, r.verdict)
        assertEquals("stale_target_gone", r.reason)
        assertEquals("composer_send", r.snapshotEl?.resId)
        assertNull(r.liveEl)
    }

    @Test
    fun newElementAtBlankPointIsStaleNewTarget() {
        // 스냅샷에서 빈 여백이던 (920, 1800) 지점에 라이브에서는 새 버튼이 생겼다.
        val live = listOf(el("광고 닫기", "ad_close", "Button", 880, 1760, 960, 1840, tapId = 7))
        val r = TapSnapshotGuard.compare(920, 1800, listOf(sendSnap, textSnap), live)
        assertFalse(r.ok)
        assertEquals(TapSnapshotGuard.Verdict.STALE_NEW_TARGET, r.verdict)
        assertEquals(7, r.liveTapId)
        assertNull(r.snapshotEl)
    }

    @Test
    fun differentElementAtPointIsStaleTargetChanged() {
        val live = listOf(el("삭제", "delete_btn", "Button", 880, 900, 960, 960))
        val r = TapSnapshotGuard.compare(920, 930, listOf(sendSnap), live)
        assertFalse(r.ok)
        assertEquals(TapSnapshotGuard.Verdict.STALE_TARGET_CHANGED, r.verdict)
        assertEquals("composer_send", r.snapshotEl?.resId)
        assertEquals("delete_btn", r.liveEl?.resId)
    }

    @Test
    fun packageOrImeChangeIsStaleScreen() {
        val snap = listOf(textSnap)
        val live = listOf(textSnap)
        assertEquals(
            TapSnapshotGuard.Verdict.STALE_SCREEN,
            TapSnapshotGuard.compare(200, 330, snap, live, samePackage = false).verdict
        )
        assertEquals(
            TapSnapshotGuard.Verdict.STALE_SCREEN,
            TapSnapshotGuard.compare(200, 330, snap, live, imeTopDeltaPx = TapSnapshotGuard.IME_TOLERANCE_PX + 1).verdict
        )
        assertTrue(TapSnapshotGuard.compare(200, 330, snap, live, imeTopDeltaPx = TapSnapshotGuard.IME_TOLERANCE_PX).ok)
    }

    @Test
    fun emptySnapshotNeverBlocks() {
        val r = TapSnapshotGuard.compare(500, 500, emptyList(), listOf(sendSnap))
        assertTrue(r.ok)
        assertEquals("no_snapshot", r.reason)
    }

    @Test
    fun atPointPicksSmallestContainingElement() {
        val parent = el("행", "row", "FrameLayout", 0, 800, 1000, 1000)
        val child = el("버튼", "btn", "Button", 800, 850, 900, 950)
        val hit = TapSnapshotGuard.atPoint(listOf(parent, child), 850, 900)
        assertEquals("btn", hit?.resId)
        assertNull(TapSnapshotGuard.atPoint(listOf(parent, child), 500, 100))
    }

    @Test
    fun sameElementUsesIouWhenLabelsDiffer() {
        val a = el("좋아요", "", "ImageButton", 800, 1500, 880, 1580)
        val b = el("좋아요 취소", "", "ImageButton", 800, 1500, 880, 1580)
        assertTrue(TapSnapshotGuard.sameElement(a, b))
        val c = el("공유", "", "ImageButton", 700, 1500, 780, 1580)
        assertFalse(TapSnapshotGuard.sameElement(a, c))
    }

    @Test
    fun sameResIdAndLabelAtSameSpotButDifferentRowIsStale() {
        // v1.2.7-test (code 52): 리스트가 한 행 밀려 같은 지점에 다른 행의 똑같은 버튼이 왔다 → 같은 요소가 아니다.
        val snapRow = TapSnapshotGuard.El(
            label = "삭제", resId = "row_delete", className = "Button", left = 800, top = 500, right = 960, bottom = 560,
            clickable = true, editable = false, tapId = 5, zone = "body", rowContext = "첫 댓글"
        )
        val liveSameRow = snapRow.copy(tapId = 3)
        assertTrue(TapSnapshotGuard.compare(880, 530, listOf(snapRow), listOf(liveSameRow)).ok)
        val liveOtherRow = snapRow.copy(tapId = 6, rowContext = "둘째 댓글")
        val r = TapSnapshotGuard.compare(880, 530, listOf(snapRow), listOf(liveOtherRow))
        assertFalse(r.ok)
        assertEquals(TapSnapshotGuard.Verdict.STALE_TARGET_CHANGED, r.verdict)
        assertEquals("stale_target_changed", r.reason)
        // 한쪽 row_context 를 모르면(빈 값) 예전처럼 res_id 로 같은 요소로 본다.
        assertTrue(TapSnapshotGuard.compare(880, 530, listOf(snapRow), listOf(liveOtherRow.copy(rowContext = ""))).ok)
    }

    @Test
    fun sameButtonInDifferentZoneIsStale() {
        val snap = TapSnapshotGuard.El(
            label = "더보기", resId = "action_more", className = "ImageButton", left = 900, top = 70, right = 980, bottom = 130,
            clickable = true, editable = false, tapId = 2, zone = "top_bar", rowContext = ""
        )
        val liveBody = snap.copy(zone = "body")
        val r = TapSnapshotGuard.compare(940, 100, listOf(snap), listOf(liveBody))
        assertFalse(r.ok)
        assertEquals(TapSnapshotGuard.Verdict.STALE_TARGET_CHANGED, r.verdict)
    }
}
