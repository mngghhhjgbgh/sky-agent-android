package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.8 (code 46): ScreenSettlePolicy 단위 테스트.
 *  - 도구별 최소/최대 대기 규격(입력창 도구는 중복 대기 축소, tap_id 추가, execute_actions 는 자체 대기)
 *  - revision 이 연속 STABLE_CHECKS 회 그대로일 때만(그리고 최소 대기 뒤에만) '자리 잡음' 판정(기존 폴백)
 *  - 이벤트 기반 판정: UI 이벤트가 들어온 뒤 150ms 조용하면 즉시 완료, 이벤트가 없으면 판정하지 않는다
 */
class ScreenSettlePolicyTest {

    @Test
    fun specsCoverMainTools() {
        val open = ScreenSettlePolicy.specFor("open_app")
        assertEquals(500L, open.minMs)
        assertEquals(2000L, open.maxMs)

        val tap = ScreenSettlePolicy.specFor("tap")
        // v1.2.10 (code 73): 고정 최소 대기 250→120ms(이벤트 판정 우선·revision 폴백 POLL_MS 120ms)
        assertEquals(120L, tap.minMs)
        assertEquals(1200L, tap.maxMs)

        // v1.2.8 (code 46): tap_id 는 tap 과 같은 규격.
        val tapId = ScreenSettlePolicy.specFor("tap_id")
        assertEquals(120L, tapId.minMs)
        assertEquals(1200L, tapId.maxMs)

        val swipe = ScreenSettlePolicy.specFor("swipe")
        assertEquals(900L, swipe.maxMs)

        // v1.2.8 (code 46): input_text 는 자체 검증(text_verified/field_cleared)이 있어 뒤따르는 안정화 대기를 줄였다.
        val typeOnly = ScreenSettlePolicy.specFor("input_text", submit = false)
        val submit = ScreenSettlePolicy.specFor("input_text", submit = true)
        assertEquals(80L, typeOnly.minMs)
        assertEquals(500L, typeOnly.maxMs)
        assertEquals(100L, submit.minMs)
        assertEquals(900L, submit.maxMs)

        val draw = ScreenSettlePolicy.specFor("draw_path")
        assertEquals(80L, draw.minMs)
        assertEquals(600L, draw.maxMs)

        val wait = ScreenSettlePolicy.specFor("wait", waitMs = 1234L)
        assertEquals(1234L, wait.minMs)
        assertEquals(1234L, wait.maxMs)
        assertEquals(0L, wait.pollMs)
        assertEquals(0, wait.stableChecks)

        // execute_actions 는 스텝마다 ToolExecutor 가 따로 대기하므로 추가 대기 없음.
        assertFalse(ScreenSettlePolicy.specFor("execute_actions").enabled)
        assertFalse(ScreenSettlePolicy.specFor("get_ui_tree").enabled)
        assertFalse(ScreenSettlePolicy.specFor("highlight_screen").enabled)
        assertEquals("type_text alias", 900L, ScreenSettlePolicy.specFor("type_text", submit = true).maxMs)
    }

    @Test
    fun waitSpecIsAlwaysSettledAfterDelay() {
        val wait = ScreenSettlePolicy.specFor("wait", waitMs = 500L)
        // pollMs/stableChecks 가 0인 wait 는 호출자가 delay(max) 만 하고 끝낸다.
        assertTrue(ScreenSettlePolicy.isSettled(wait, 0L, emptyList()))
    }

    @Test
    fun notSettledBeforeMinWait() {
        val spec = ScreenSettlePolicy.specFor("tap")
        assertFalse(ScreenSettlePolicy.isSettled(spec, 100L, listOf(5L, 5L)))
    }

    @Test
    fun notSettledWithoutEnoughSamples() {
        val spec = ScreenSettlePolicy.specFor("tap")
        assertFalse(ScreenSettlePolicy.isSettled(spec, 400L, listOf(5L)))
        assertFalse(ScreenSettlePolicy.isSettled(spec, 400L, emptyList()))
    }

    @Test
    fun settledWhenLastSamplesAreStable() {
        val spec = ScreenSettlePolicy.specFor("tap")
        // 중간에 화면이 바뀌었어도 마지막 2회가 같으면 자리 잡은 것.
        assertTrue(ScreenSettlePolicy.isSettled(spec, 550L, listOf(4L, 5L, 5L)))
        assertFalse(ScreenSettlePolicy.isSettled(spec, 550L, listOf(4L, 5L, 6L)))
    }

    @Test
    fun openAppWaitsForMinimumTimeAndContentReadiness() {
        val open = ScreenSettlePolicy.specFor("open_app")
        assertEquals(500L, open.eventMinMs)
        assertTrue(open.requireContentReady)
        // 이벤트가 조용해도 이벤트 최소 시간(500ms) 전에는 완료하지 않는다
        assertFalse(
            ScreenSettlePolicy.isSettledByEvents(
                open, elapsedMs = 300L, sawUiEvent = true, sinceLastEventMs = 300L, contentReady = true
            )
        )
        // 500ms 이후에도 상호작용 요소가 없으면(스플래시/로딩) 아직 완료하지 않는다
        assertFalse(
            ScreenSettlePolicy.isSettledByEvents(
                open, elapsedMs = 600L, sawUiEvent = true, sinceLastEventMs = 300L, contentReady = false
            )
        )
        // 500ms 이후 + 내용 준비 + 이벤트 조용 → 완료
        assertTrue(
            ScreenSettlePolicy.isSettledByEvents(
                open, elapsedMs = 700L, sawUiEvent = true, sinceLastEventMs = 260L, contentReady = true
            )
        )
        // 일반 도구는 기본값 그대로(contentReady 기본 true, eventMinMs 0)
        val tap = ScreenSettlePolicy.specFor("tap")
        assertEquals(0L, tap.eventMinMs)
        assertFalse(tap.requireContentReady)
        assertTrue(ScreenSettlePolicy.isSettledByEvents(tap, 300L, sawUiEvent = true, sinceLastEventMs = 240L))
        // 상호작용 요소 수 판정: 2개 미만은 스플래시, 알 수 없음(-1)은 막지 않는다
        assertFalse(ScreenSettlePolicy.openAppContentReady(0))
        assertFalse(ScreenSettlePolicy.openAppContentReady(1))
        assertTrue(ScreenSettlePolicy.openAppContentReady(2))
        assertTrue(ScreenSettlePolicy.openAppContentReady(-1))
    }

    @Test
    fun eventQuietPeriodSettlesImmediately() {
        // v1.2.8-test (code 60): code 59 의 96ms → 240ms 복원 — 전환 애니메이션(250~300ms) 중 캡처 방지.
        assertEquals(240L, ScreenSettlePolicy.EVENT_QUIET_MS)
        val spec = ScreenSettlePolicy.specFor("tap")
        // UI 이벤트가 들어온 뒤 240ms 동안 변화가 없으면 최소 대기와 무관하게 즉시 자리 잡음.
        assertFalse(ScreenSettlePolicy.isSettledByEvents(spec, 100L, sawUiEvent = true, sinceLastEventMs = 239L))
        assertTrue(ScreenSettlePolicy.isSettledByEvents(spec, 100L, sawUiEvent = true, sinceLastEventMs = 240L))
        assertTrue(ScreenSettlePolicy.isSettledByEvents(spec, 160L, sawUiEvent = true, sinceLastEventMs = 260L))
        // 이벤트가 없으면 false — 호출자는 기존 revision 폴백을 계속 쓴다.
        assertFalse(ScreenSettlePolicy.isSettledByEvents(spec, 400L, sawUiEvent = false, sinceLastEventMs = 999L))
        // wait·execute_actions·읽기 전용 도구처럼 probe 가 없는 규격은 항상 완료.
        val wait = ScreenSettlePolicy.specFor("wait", waitMs = 300L)
        assertTrue(ScreenSettlePolicy.isSettledByEvents(wait, 0L, sawUiEvent = false, sinceLastEventMs = 0L))
        assertTrue(ScreenSettlePolicy.isSettledByEvents(ScreenSettlePolicy.specFor("get_ui_tree"), 0L, false, 0L))
        assertTrue(ScreenSettlePolicy.isSettledByEvents(ScreenSettlePolicy.specFor("execute_actions"), 0L, false, 0L))
    }

    @Test
    fun captureConsistencyRetriesOnlyWhenStateKeyDiffers() {
        assertEquals(100L, ScreenSettlePolicy.CAPTURE_RETRY_DELAY_MS)
        assertEquals(2, ScreenSettlePolicy.CAPTURE_MAX_RETRIES)
        // 같은 화면 상태 키면 한 번에 통과.
        assertTrue(ScreenSettlePolicy.captureConsistent("pkg|ime|focus|123", "pkg|ime|focus|123"))
        assertFalse(ScreenSettlePolicy.captureConsistent("pkg|ime|focus|123", "pkg|ime|focus|456"))
        // 키를 모르면(빈 문자열) 막지 않는다.
        assertTrue(ScreenSettlePolicy.captureConsistent("", "pkg|ime|focus|456"))
        assertTrue(ScreenSettlePolicy.captureConsistent("pkg|ime|focus|123", ""))
        // 재시도는 최대 CAPTURE_MAX_RETRIES 회까지만.
        assertTrue(ScreenSettlePolicy.shouldRetryCapture(0, "a", "b"))
        assertTrue(ScreenSettlePolicy.shouldRetryCapture(1, "a", "b"))
        assertFalse(ScreenSettlePolicy.shouldRetryCapture(2, "a", "b"))
        assertFalse(ScreenSettlePolicy.shouldRetryCapture(0, "a", "a"))
    }
}
