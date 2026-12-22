package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.5-test: CommandDeduplicator / TextSubmitGate 단위 테스트.
 * 한 번의 사용자 명령이 중복 실행되는 경로를 가짜 시계로 시나리오별 검증한다.
 * (순수 Kotlin 로직이므로 `./gradlew testDebugUnitTest` 에서 실행된다.)
 */
class CommandDeduplicatorTest {

    private val openAppArgs = mapOf("app_name" to "유튜브")
    private val tapArgs = mapOf("x" to 500, "y" to 800)
    private val tapOtherArgs = mapOf("x" to 500, "y" to 200)
    private val typeArgs = mapOf("text" to "안녕", "submit" to true)
    private val scrollDownArgs = mapOf("direction" to "down")

    private fun canon(args: Map<String, Any?>) = CommandDeduplicator.canonicalizeArgs(args)

    // ---- 1) 같은 call.id 중복 수신 / 재연결 후 재수신

    @Test
    fun sameCallIdWhileInFlightIsSkippedThenReplaysCachedResponse() {
        val d = CommandDeduplicator()
        val a = canon(openAppArgs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("call-1", "open_app", a, 1_000))
        // 실행 중 같은 id 가 다시 도착(WebSocket 재수신·세션 재개 재전달) → 실행하지 않는다
        assertEquals(CommandDeduplicator.Decision.SkipInFlight, d.begin("call-1", "open_app", a, 1_010))
        // 완료 후 같은 id 가 또 도착 → 다시 실행하지 않고 기존 응답을 재사용
        d.complete("call-1", "{\"status\":\"ok\"}", 1_200)
        val decision = d.begin("call-1", "open_app", a, 2_500)
        assertTrue(decision is CommandDeduplicator.Decision.Replay)
        assertEquals("{\"status\":\"ok\"}", (decision as CommandDeduplicator.Decision.Replay).response)
    }

    @Test
    fun sameCallIdAfterReconnectWithinTtlStillReplays() {
        val d = CommandDeduplicator()
        val a = canon(tapArgs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("call-2", "tap", a, 10_000))
        d.complete("call-2", "{\"status\":\"ok\",\"n\":1}", 10_400)
        // 60초 뒤 재연결(sessionResumption) 후 같은 id 가 다시 내려옴 → 120초 TTL 안이라 재실행 없음
        val decision = d.begin("call-2", "tap", a, 70_000)
        assertTrue(decision is CommandDeduplicator.Decision.Replay)
        assertEquals("{\"status\":\"ok\",\"n\":1}", (decision as CommandDeduplicator.Decision.Replay).response)
    }

    @Test
    fun sameCallIdAfterTtlExpiresCanExecuteAgain() {
        val d = CommandDeduplicator()
        val a = canon(tapArgs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("call-3", "tap", a, 0))
        d.complete("call-3", "{\"status\":\"ok\"}", 100)
        assertEquals(
            CommandDeduplicator.Decision.Execute,
            d.begin("call-3", "tap", a, 100 + CommandDeduplicator.CALL_ID_TTL_MS + 1)
        )
    }

    @Test
    fun blankCallIdStillGetsSameCommandWindowProtection() {
        val d = CommandDeduplicator()
        val a = canon(openAppArgs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("", "open_app", a, 1_000))
        // 빈 id 는 id 캐시 대상이 아니지만 이름+인자 창(open_app 1500ms)으로 막힌다
        val second = d.begin("", "open_app", a, 1_300)
        assertTrue(second is CommandDeduplicator.Decision.SkipSameCommand)
        val skip = second as CommandDeduplicator.Decision.SkipSameCommand
        assertEquals(1500L, skip.windowMs)
        assertEquals(300L, skip.elapsedMs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("", "open_app", a, 2_501))
    }

    // ---- 2) 다른 call.id 로 같은 도구·같은 인자가 짧은 시간에 재호출 (모델 중복 호출)

    @Test
    fun differentCallIdSameOpenAppWithinWindowIsSuppressed() {
        val d = CommandDeduplicator()
        val a = canon(openAppArgs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("c-1", "open_app", a, 5_000))
        d.complete("c-1", "{\"status\":\"ok\"}", 5_600)
        // 모델이 같은 동작을 새 call.id 로 다시 호출 → 창(1500ms) 안이면 실행하지 않는다
        val dup = d.begin("c-2", "open_app", a, 5_900)
        assertTrue(dup is CommandDeduplicator.Decision.SkipSameCommand)
        // 창이 지나면 정상 실행
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("c-3", "open_app", a, 6_501))
    }

    @Test
    fun tapSameCoordinatesWithin1000msIsSuppressedButDifferentCoordinatesPass() {
        val d = CommandDeduplicator()
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("t-1", "tap", canon(tapArgs), 1_000))
        d.complete("t-1", "{\"status\":\"ok\"}", 1_100)
        assertTrue(
            d.begin("t-2", "tap", canon(tapArgs), 1_400) is CommandDeduplicator.Decision.SkipSameCommand
        )
        // 다른 좌표 tap 은 즉시 허용
        assertEquals(
            CommandDeduplicator.Decision.Execute,
            d.begin("t-3", "tap", canon(tapOtherArgs), 1_450)
        )
        // 1000ms 가 지난 같은 좌표 tap 은 정상 실행
        assertEquals(
            CommandDeduplicator.Decision.Execute,
            d.begin("t-4", "tap", canon(tapArgs), 2_001)
        )
    }

    @Test
    fun typeTextSameTextWithin1500msIsSuppressedButDifferentTextPasses() {
        val d = CommandDeduplicator()
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("i-1", "input_text", canon(typeArgs), 100))
        d.complete("i-1", "{\"status\":\"ok\"}", 500)
        assertTrue(
            d.begin("i-2", "input_text", canon(typeArgs), 1_000) is CommandDeduplicator.Decision.SkipSameCommand
        )
        assertEquals(
            CommandDeduplicator.Decision.Execute,
            d.begin("i-3", "input_text", canon(mapOf("text" to "다른 글", "submit" to true)), 1_100)
        )
        assertEquals(
            CommandDeduplicator.Decision.Execute,
            d.begin("i-4", "input_text", canon(typeArgs), 1_601)
        )
    }

    @Test
    fun pressBackAndPressHomeDuplicateWithin1200msAreSuppressed() {
        val d = CommandDeduplicator()
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("b-1", "press_back", "{}", 0))
        d.complete("b-1", "{}", 100)
        assertTrue(d.begin("b-2", "press_back", "{}", 500) is CommandDeduplicator.Decision.SkipSameCommand)
        assertTrue(d.begin("b-3", "back", "{}", 500) is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("b-4", "press_back", "{}", 1_200))
        d.complete("b-4", "{}", 1_300)

        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("h-1", "press_home", "{}", 2_400))
        // press_back 창(1200ms)이 지난 뒤라 home 과 간섭 없이 허용된다
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("h-2", "press_back", "{}", 2_500))
        assertTrue(d.begin("h-3", "home", "{}", 3_500) is CommandDeduplicator.Decision.SkipSameCommand)
    }

    @Test
    fun normalConsecutiveScrollsAreNotBlocked() {
        val d = CommandDeduplicator()
        val down = canon(scrollDownArgs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("s-1", "scroll", down, 0))
        d.complete("s-1", "{\"status\":\"ok\"}", 400)
        // toolResponse → 최신 화면 확인 → 다시 scroll(down) 까지는 보통 1초 이상 → 800ms 창이 지나 허용
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("s-2", "scroll", down, 1_000))
        // 첫 호출이 아직 끝나지 않은 사이 같은 scroll 이 중복 도착하면 막는다
        assertTrue(d.begin("s-3", "scroll", down, 1_050) is CommandDeduplicator.Decision.SkipSameCommand)
        d.complete("s-2", "{\"status\":\"ok\"}", 1_100)
        // 반대 방향은 같은 시점에도 허용
        assertEquals(
            CommandDeduplicator.Decision.Execute,
            d.begin("s-4", "scroll", canon(mapOf("direction" to "up")), 1_200)
        )
        d.complete("s-4", "{\"status\":\"ok\"}", 1_300)
        // 800ms 창 안(799ms)에는 같은 방향 scroll 을 다시 막는다
        val blocked = d.begin("s-5", "scroll", down, 1_799)
        assertTrue(blocked is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(799L, (blocked as CommandDeduplicator.Decision.SkipSameCommand).elapsedMs)
        // 800ms 경계를 지나면 정상 연속 scroll 허용
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("s-6", "scroll", down, 1_800))
    }

    @Test
    fun sameCommandWhileStillInFlightIsBlockedEvenAfterWindow() {
        val d = CommandDeduplicator()
        val draw = canon(mapOf("points" to listOf(100, 100, 900, 900)))
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("d-1", "draw_path", draw, 0))
        // draw_path 창(1200ms)이 지난 2초 뒤에도 첫 호출이 아직 실행 중이면 같은 호출을 막는다
        val dup = d.begin("d-2", "draw_path", draw, 2_000)
        assertTrue(dup is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(2_000L, (dup as CommandDeduplicator.Decision.SkipSameCommand).elapsedMs)
        // 첫 호출이 끝나면(창은 이미 지남) 다시 허용
        d.complete("d-1", "{}", 2_100)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("d-3", "draw_path", draw, 2_200))
    }

    @Test
    fun aliasesAndCanonicalArgsEquivalentFormsAreTreatedAsSameCommand() {
        val d = CommandDeduplicator()
        // 키 순서·숫자 타입(Int vs Double)·공백 차이
        val first = canon(mapOf("x" to 500, "y" to 800))
        val second = canon(mapOf("y" to 800.0, "x" to 500.0))
        assertEquals(first, second)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("a-1", "tap_text", canon(mapOf("text" to "검색")), 0))
        assertTrue(
            d.begin("a-2", "click_text", canon(mapOf("text" to "  검색 ")), 100) is CommandDeduplicator.Decision.SkipSameCommand
        )
        // 서로 다른 도구는 같은 인자여도 서로 막지 않는다
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("a-3", "tap", canon(mapOf("text" to "검색")), 120))
    }

    @Test
    fun failedToolAllowsImmediateRetryWithNewCallId() {
        val d = CommandDeduplicator()
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("f-1", "tap", canon(tapArgs), 1_000))
        d.complete("f-1", "{\"status\":\"error\"}", 1_200, succeeded = false)
        // 실패한 동작은 새 call.id 로 즉시 재시도할 수 있다
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("f-2", "tap", canon(tapArgs), 1_300))
        // 그러나 같은 call.id 중복은 응답이 error 였어도 계속 막는다
        val sameId = d.begin("f-1", "tap", canon(tapArgs), 1_400)
        assertTrue(sameId is CommandDeduplicator.Decision.Replay)
        assertEquals("{\"status\":\"error\"}", (sameId as CommandDeduplicator.Decision.Replay).response)
    }

    @Test
    fun readOnlyToolsAreNotWindowed() {
        val d = CommandDeduplicator()
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("g-1", "get_screen_elements", "{}", 0))
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("g-2", "get_screen_elements", "{}", 50))
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("g-3", "get_ui_tree", "{}", 100))
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("w-1", "wait", canon(mapOf("duration_ms" to 500)), 150))
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("w-2", "wait", canon(mapOf("duration_ms" to 500)), 180))
    }

    @Test
    fun canonicalArgsHandlesNestedMapsAndListsDeterministically() {
        val a = CommandDeduplicator.canonicalizeArgs(
            mapOf("points" to listOf(1, 2.0, 3), "meta" to mapOf("b" to true, "a" to null, "s" to " x "))
        )
        val b = CommandDeduplicator.canonicalizeArgs(
            mapOf("meta" to mapOf("s" to "x", "a" to null, "b" to true), "points" to listOf(1.0, 2, 3.0001))
        )
        assertEquals(a, b)
        assertEquals("{\"a\":1,\"b\":\"hi\"}", CommandDeduplicator.canonicalizeArgs(mapOf("b" to "hi", "a" to 1)))
        assertEquals("[1,2.5,3]", CommandDeduplicator.canonicalizeArgs(mapOf("v" to listOf(1, 2.5, 3.0)))
            .removePrefix("{\"v\":").removeSuffix("}"))
    }

    // ---- 3) 취소·용량·TTL

    @Test
    fun cancelRemovesInFlightSoCallCanRunAgain() {
        val d = CommandDeduplicator()
        val a = canon(openAppArgs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("c-9", "open_app", a, 1_000))
        d.cancel(listOf("c-9"))
        // 취소된 호출은 in-flight 도, 같은 명령 창도 풀려 다시 실행할 수 있다
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("c-9", "open_app", a, 1_100))
    }

    @Test
    fun completedCacheIsBoundedAndEvictsOldest() {
        val d = CommandDeduplicator(maxEntries = 3)
        for (i in 0 until 5) {
            assertEquals(CommandDeduplicator.Decision.Execute, d.begin("id-$i", "wait", "{}", i.toLong()))
            d.complete("id-$i", "{\"i\":$i}", i.toLong() + 1)
        }
        val (_, completed, _) = d.snapshotCounts()
        assertEquals(3, completed)
        // 가장 오래된 id-0, id-1 은 밀려나 재실행 가능, 최근 id-4 는 Replay
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("id-0", "wait", "{}", 100))
        assertTrue(d.begin("id-4", "wait", "{}", 100) is CommandDeduplicator.Decision.Replay)
    }

    @Test
    fun pruneRemovesExpiredEntries() {
        val d = CommandDeduplicator()
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("p-1", "open_app", canon(openAppArgs), 0))
        d.complete("p-1", "{}", 1_000)
        d.begin("p-2", "tap", canon(tapArgs), 2_000) // in-flight 상태로 둔다
        d.complete("p-2", "{}", 2_100)
        // 아주 먼 미래 시각으로 begin 하면 TTL 지난 캐시·창이 정리된다
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("p-3", "wait", "{}", 200_000))
        val (inflight, completed, windows) = d.snapshotCounts()
        assertEquals(1, inflight)
        assertEquals(0, completed)
        assertEquals(0, windows)
    }

    // ---- 4) 채팅 텍스트 중복 전송 게이트

    @Test
    fun textSubmitGateBlocksSameTextWithinWindowAndAllowsAfter() {
        val gate = TextSubmitGate()
        assertFalse(gate.isDuplicate("유튜브 열어줘", 0))
        gate.record("유튜브 열어줘", 0)
        // 같은 글 연타·이중 이벤트(수 ms~1.5초 안) → 중복
        assertTrue(gate.isDuplicate("유튜브 열어줘", 10))
        assertTrue(gate.isDuplicate("  유튜브 열어줘 ", 1_499))
        // 다른 글은 즉시 허용
        assertFalse(gate.isDuplicate("설정 열어줘", 20))
        // 창이 지나면 같은 글도 다시 허용
        assertFalse(gate.isDuplicate("유튜브 열어줘", 1_500))
        // 빈 문자열은 항상 중복(전송 대상 아님)
        assertTrue(gate.isDuplicate("   ", 0))
    }

    @Test
    fun textSubmitGateOnlyRecordsOnSuccessfulSend() {
        val gate = TextSubmitGate()
        // 전송 실패 시 record 하지 않으면 같은 글을 바로 다시 시도할 수 있다
        assertFalse(gate.isDuplicate("스크롤해", 100))
        assertFalse(gate.isDuplicate("스크롤해", 200))
        gate.record("스크롤해", 200)
        assertTrue(gate.isDuplicate("스크롤해", 300))
        assertFalse(gate.isDuplicate("스크롤해", 1_700))
    }
}
