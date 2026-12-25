package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 64): CorrectionReferenceResolver — 정정·지시어("아니 그거 말고 두 번째", "거기 말고 위에 거")
 * 해석 단위 테스트.
 */
class CorrectionReferenceResolverTest {

    private val r = CorrectionReferenceResolver()

    private fun cand(tapId: Int, label: String, cx: Int, cy: Int, zone: String = "feed", row: String = "") =
        CorrectionReferenceResolver.Candidate(tapId = tapId, label = label, zone = zone, rowContext = row, cx = cx, cy = cy)

    @Test
    fun correctionAndCancelTriggers() {
        for (u in listOf("아니 그거 말고 두 번째", "아냐 그게 아니라 카톡으로", "거기 말고 위에 거", "그게 아니라 유튜브", "말고 옆에 거", "틀렸어 다시"))
            assertTrue("[$u] is correction", r.isCorrection(u))
        for (u in listOf("카톡 열어줘", "두 번째 눌러", "위에 거 눌러")) assertFalse("[$u] is not correction", r.isCorrection(u))
        for (u in listOf("아니야 취소", "아니 취소", "취소", "됐어", "그만", "그만해", "하지 마", "멈춰")) assertTrue("[$u] pure cancel", r.isPureCancel(u))
        assertFalse(r.isPureCancel("취소 버튼 눌러"))
    }

    @Test
    fun ordinalPickFromLastCandidates() {
        val snap = CorrectionReferenceResolver.Snapshot(
            candidates = listOf(cand(11, "A", 500, 300), cand(12, "B", 500, 500), cand(13, "C", 500, 700))
        )
        val second = r.resolve("아니 그거 말고 두 번째", snap)
        assertTrue(second.isCorrection && !second.clarify)
        assertEquals(listOf("B"), second.resolved.map { it.label })
        assertEquals(listOf("A"), r.resolve("아니 첫 번째", snap).resolved.map { it.label })
        assertEquals(listOf("C"), r.resolve("말고 마지막 거", snap).resolved.map { it.label })
        assertEquals("두 번째", second.targetPhrase)
    }

    @Test
    fun ordinalFallsBackToElementsInReadingOrder() {
        val snap = CorrectionReferenceResolver.Snapshot(
            elements = listOf(
                cand(2, "아래버튼", 500, 800),
                cand(1, "위버튼", 500, 200),
                cand(3, "가운데", 500, 500)
            )
        )
        assertEquals(listOf("가운데"), r.resolve("아니 두 번째 눌러", snap).resolved.map { it.label })
    }

    @Test
    fun relativePositionUpResolvesNearestSameColumnAboveLastTapped() {
        val tapped = cand(0, "탭한것", 500, 520)
        val snap = CorrectionReferenceResolver.Snapshot(
            lastTapped = tapped,
            elements = listOf(
                cand(1, "맨위", 500, 120),
                cand(2, "바로위", 510, 410),
                cand(3, "옆다른열", 820, 500),
                cand(4, "아래", 500, 700)
            )
        )
        val res = r.resolve("거기 말고 위에 거", snap)
        assertTrue(res.isCorrection)
        assertFalse(res.clarify)
        assertEquals(listOf("바로위"), res.resolved.map { it.label })
    }

    @Test
    fun relativePositionDownAndSideResolve() {
        val tapped = cand(0, "탭한것", 500, 520)
        val snap = CorrectionReferenceResolver.Snapshot(
            lastTapped = tapped,
            elements = listOf(
                cand(1, "위", 500, 200),
                cand(2, "바로아래", 500, 640),
                cand(3, "아주아래", 500, 900),
                cand(4, "오른옆", 760, 530),
                cand(5, "왼옆", 200, 520)
            )
        )
        assertEquals(listOf("바로아래"), r.resolve("아니 아래 거", snap).resolved.map { it.label })
        assertEquals(listOf("오른옆"), r.resolve("말고 옆에 거", snap).resolved.map { it.label })
        assertEquals(listOf("왼옆"), r.resolve("아니 왼쪽 거", snap).resolved.map { it.label })
    }

    @Test
    fun tiedRelativeCandidatesAskOneShortQuestion() {
        val tapped = cand(0, "탭한것", 500, 520)
        val snap = CorrectionReferenceResolver.Snapshot(
            lastTapped = tapped,
            elements = listOf(
                cand(1, "댓글1", 500, 400),
                cand(2, "댓글1", 510, 410) // 거의 같은 높이 → 동률
            )
        )
        val res = r.resolve("거기 말고 위에 거", snap)
        assertTrue(res.clarify)
        assertEquals(2, res.resolved.size)
        val (ko, en) = r.clarifyMesages(res)
        assertTrue(ko.contains("핵심 1개만"))
        assertTrue(en.contains("one short clarifying question"))
        assertTrue(en.contains("댓글1"))
    }

    @Test
    fun noCandidateOrNoAnchorAsksInsteadOfGuessing() {
        val empty = CorrectionReferenceResolver.Snapshot(lastTapped = cand(0, "x", 500, 500))
        assertTrue(r.resolve("거기 말고 위에 거", empty).clarify)
        val noAnchor = CorrectionReferenceResolver.Snapshot(elements = listOf(cand(1, "a", 500, 200)))
        assertTrue(r.resolve("아니 위에 거", noAnchor).clarify)
    }

    @Test
    fun targetReplacementKeepsTailPhrase() {
        val res = r.resolve("그게 아니라 카톡으로", CorrectionReferenceResolver.Snapshot())
        assertTrue(res.isCorrection)
        assertEquals("카톡으로", res.targetPhrase)
        assertFalse(res.isPureCancel)
    }

    @Test
    fun pureCancelIsFlaggedWithoutResolving() {
        val res = r.resolve("아니야 취소", CorrectionReferenceResolver.Snapshot(candidates = listOf(cand(1, "A", 0, 0))))
        assertTrue(res.isCorrection)
        assertTrue(res.isPureCancel)
        assertTrue(res.resolved.isEmpty())
        assertFalse(res.clarify)
    }
}
