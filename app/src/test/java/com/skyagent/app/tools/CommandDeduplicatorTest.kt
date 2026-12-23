package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.6: CommandDeduplicator / TextSubmitGate 단위 테스트.
 * call.id 캐시, 사용자 턴 단위 중복 차단, 교차 턴 쿨다운, scroll/swipe 화면 상태 가드,
 * 취소 전/후 구분, 반복 요청 허용을 가짜 시계로 시나리오별 검증한다.
 */
class CommandDeduplicatorTest {

    private val openAppArgs = mapOf("app_name" to "유튜브")
    private val tapArgs = mapOf("x" to 500, "y" to 800)
    private val tapOtherArgs = mapOf("x" to 500, "y" to 200)
    private val typeArgs = mapOf("text" to "안녕", "submit" to true)
    private val scrollDownArgs = mapOf("direction" to "down")

    private fun canon(args: Map<String, Any?>) = CommandDeduplicator.canonicalizeArgs(args)

    private fun skipReason(d: CommandDeduplicator.Decision): String =
        (d as CommandDeduplicator.Decision.SkipSameCommand).reason

    // ---- 1) 같은 call.id 중복 수신 / 재연결 후 재수신

    @Test
    fun sameCallIdWhileInFlightIsSkippedThenReplaysCachedResponse() {
        val d = CommandDeduplicator()
        val a = canon(openAppArgs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("call-1", "open_app", a, 1_000))
        assertEquals(CommandDeduplicator.Decision.SkipInFlight, d.begin("call-1", "open_app", a, 1_010))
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
    fun blankCallIdStillGetsCooldownAndCompletesCleanly() {
        val d = CommandDeduplicator()
        val a = canon(openAppArgs)
        val key = CommandDeduplicator.commandKey("open_app", a)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("", "open_app", a, 1_000))
        val second = d.begin("", "open_app", a, 1_300)
        assertTrue(second is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(CommandDeduplicator.REASON_IN_FLIGHT, skipReason(second))
        // 빈 id 여도 complete 에 commandKey 를 넘겨야 in-flight 가 풀린다 (v1.2.5 버그 수정)
        d.complete("", "{\"status\":\"ok\"}", 1_400, true, key)
        d.newUserTurn(false)
        val third = d.begin("", "open_app", a, 3_000)
        assertTrue(third is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(CommandDeduplicator.REASON_COOLDOWN, skipReason(third))
        assertEquals(5000L, (third as CommandDeduplicator.Decision.SkipSameCommand).windowMs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("", "open_app", a, 6_001))
    }

    // ---- 2) 사용자 턴 단위 중복 차단 + 교차 턴 쿨다운

    @Test
    fun sameCommandInSameTurnAndSameStateIsSuppressedOnlyWithinShortTtl() {
        val d = CommandDeduplicator()
        val a = canon(openAppArgs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("c-1", "open_app", a, 5_000, stateToken = 100))
        d.complete("c-1", "{\"status\":\"ok\"}", 5_600)
        // 같은 턴·같은 화면 상태(TTL 12000ms) 안 → SAME_TURN
        val early = d.begin("c-2", "open_app", a, 5_900, stateToken = 100)
        assertTrue(early is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(CommandDeduplicator.REASON_SAME_TURN, skipReason(early))
        assertEquals(12_000L, CommandDeduplicator.SAME_STATE_TURN_TTL_MS)
        assertEquals(
            CommandDeduplicator.SAME_STATE_TURN_TTL_MS,
            (early as CommandDeduplicator.Decision.SkipSameCommand).windowMs
        )
        // v1.2.7-test (code 48): 4초 완화 → 12초 보강 — 9초 뒤에도 같은 화면·같은 턴이면 여전히 SAME_TURN
        val mid = d.begin("c-3", "open_app", a, 9_001, stateToken = 100)
        assertTrue(mid is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(CommandDeduplicator.REASON_SAME_TURN, skipReason(mid))
        assertEquals(12_000L, (mid as CommandDeduplicator.Decision.SkipSameCommand).windowMs)
        // 12초가 지나면 같은 턴이어도 다시 허용
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("c-4", "open_app", a, 17_001, stateToken = 100))
    }

    @Test
    fun screenChangeAllowsSameCommandRepeatedInSameTurn() {
        val d = CommandDeduplicator()
        // 같은 턴에서 press_back 두 번 — 화면이 바뀌어 stateToken 이 다르면 바로 허용된다.
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("b-1", "press_back", "{}", 1_000, stateToken = 10))
        d.complete("b-1", "{\"status\":\"ok\"}", 1_200)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("b-2", "press_back", "{}", 1_500, stateToken = 11))
        d.complete("b-2", "{\"status\":\"ok\"}", 1_600)
        // 그러나 같은 화면 상태에서 연타하면 여전히 막힌다
        val spam = d.begin("b-3", "press_back", "{}", 1_800, stateToken = 11)
        assertTrue(spam is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(CommandDeduplicator.REASON_SAME_TURN, skipReason(spam))
        // 같은 좌표 tap 도 다음 페이지(stateToken 변경)에서는 허용된다
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("t-1", "tap", canon(tapArgs), 2_000, stateToken = 20))
        d.complete("t-1", "{\"status\":\"ok\"}", 2_100)
        assertTrue(d.begin("t-2", "tap", canon(tapArgs), 2_200, stateToken = 20) is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("t-3", "tap", canon(tapArgs), 2_300, stateToken = 21))
    }

    @Test
    fun tapIdSameIdSameScreenIsSuppressedButDifferentIdOrScreenChangePasses() {
        val d = CommandDeduplicator()
        assertEquals(2500L, CommandDeduplicator.DEFAULT_COOLDOWNS_MS["tap_id"])
        assertTrue("tap_id" in CommandDeduplicator.DEFAULT_TURN_SCOPED_TOOLS)
        val a7 = canon(mapOf("id" to 7))
        val a8 = canon(mapOf("id" to 8))
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("i-1", "tap_id", a7, 1_000, stateToken = 30))
        d.complete("i-1", "{\"status\":\"ok\"}", 1_400)
        // 같은 화면·같은 번호표 재호출 → 억제(같은 턴 12초 TTL) — 엉뚱한 버튼 연속 오클릭 방지
        val again = d.begin("i-2", "tap_id", a7, 2_000, stateToken = 30)
        assertTrue(again is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(CommandDeduplicator.REASON_SAME_TURN, skipReason(again))
        // 다른 번호표는 즉시 허용
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("i-3", "tap_id", a8, 2_100, stateToken = 30))
        d.complete("i-3", "{\"status\":\"ok\"}", 2_400)
        // 같은 번호표라도 화면이 바뀌면(새 stateToken) 즉시 허용
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("i-4", "tap_id", a7, 2_500, stateToken = 31))
    }

    @Test
    fun newTurnStillEnforcesCrossTurnCooldown() {
        val d = CommandDeduplicator()
        val a = canon(openAppArgs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("c-1", "open_app", a, 5_000))
        d.complete("c-1", "{\"status\":\"ok\"}", 5_600)
        d.newUserTurn(false)
        val blocked = d.begin("c-2", "open_app", a, 6_000)
        assertTrue(blocked is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(CommandDeduplicator.REASON_COOLDOWN, skipReason(blocked))
        assertEquals(5000L, (blocked as CommandDeduplicator.Decision.SkipSameCommand).windowMs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("c-3", "open_app", a, 10_001))
    }

    @Test
    fun repeatAllowedNewTurnClearsCommandRecords() {
        val d = CommandDeduplicator()
        val a = canon(tapArgs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("t-1", "tap", a, 1_000))
        d.complete("t-1", "{\"status\":\"ok\"}", 1_100)
        // 새 턴이지만 반복 요청이 아니면 쿨다운에 막힌다
        d.newUserTurn(false)
        assertTrue(d.begin("t-2", "tap", a, 1_500) is CommandDeduplicator.Decision.SkipSameCommand)
        // "다시 눌러" 같은 명시적 반복 요청 턴에서는 바로 실행
        d.newUserTurn(true)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("t-3", "tap", a, 1_600))
    }

    @Test
    fun explicitRepeatOnlyBypassesOnceThenSameTurnGuardAppliesAgain() {
        val d = CommandDeduplicator()
        val a = canon(tapArgs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("t-1", "tap", a, 1_000))
        d.complete("t-1", "{\"status\":\"ok\"}", 1_100)
        d.newUserTurn(true)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("t-2", "tap", a, 1_600))
        d.complete("t-2", "{\"status\":\"ok\"}", 1_700)
        // 같은 반복 턴 안에서 또 같은 tap 을 반복 호출하면 다시 막는다
        val again = d.begin("t-3", "tap", a, 1_900)
        assertTrue(again is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(CommandDeduplicator.REASON_SAME_TURN, skipReason(again))
    }

    @Test
    fun tapSameCoordinatesWithinCooldownIsSuppressedButDifferentCoordinatesPass() {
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
        d.complete("t-3", "{\"status\":\"ok\"}", 1_500)
        // 2500ms 가 지나고 새 턴이면 정상 실행
        d.newUserTurn(false)
        assertEquals(
            CommandDeduplicator.Decision.Execute,
            d.begin("t-4", "tap", canon(tapArgs), 3_501)
        )
    }

    @Test
    fun typeTextSameTextWithin4000msIsSuppressedButDifferentTextPasses() {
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
        d.newUserTurn(false)
        assertTrue(
            d.begin("i-4", "input_text", canon(typeArgs), 4_000) is CommandDeduplicator.Decision.SkipSameCommand
        )
        assertEquals(
            CommandDeduplicator.Decision.Execute,
            d.begin("i-5", "input_text", canon(typeArgs), 4_101)
        )
    }

    @Test
    fun pressBackAndPressHomeDuplicatesAreSuppressedAndAliasesMatch() {
        val d = CommandDeduplicator()
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("b-1", "press_back", "{}", 0))
        d.complete("b-1", "{}", 100)
        assertTrue(d.begin("b-2", "press_back", "{}", 500) is CommandDeduplicator.Decision.SkipSameCommand)
        assertTrue(d.begin("b-3", "back", "{}", 500) is CommandDeduplicator.Decision.SkipSameCommand)
        d.newUserTurn(false)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("b-4", "press_back", "{}", 3_000))
        d.complete("b-4", "{}", 3_100)

        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("h-1", "press_home", "{}", 3_200))
        d.complete("h-1", "{}", 3_300)
        assertTrue(d.begin("h-3", "home", "{}", 3_500) is CommandDeduplicator.Decision.SkipSameCommand)
        // 새 턴에서 쿨다운(3000ms)이 지나면 back 도 정상 실행
        d.newUserTurn(false)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("h-2", "back", "{}", 6_100))
    }

    // ---- 3) scroll/swipe 상태 기반 가드

    @Test
    fun scrollConsecutiveIsAllowedWhenScreenChangedButBlockedWhenUnchanged() {
        val d = CommandDeduplicator()
        val down = canon(scrollDownArgs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("s-1", "scroll", down, 0, stateToken = 10))
        d.complete("s-1", "{\"status\":\"ok\"}", 400)
        // 기본 쿨다운 1200ms 안
        val early = d.begin("s-2", "scroll", down, 500, stateToken = 10)
        assertTrue(early is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(CommandDeduplicator.REASON_COOLDOWN, skipReason(early))
        // 화면이 그대로면 4000ms 동안 같은 scroll 을 반복하지 않는다
        val unchanged = d.begin("s-3", "scroll", down, 1_300, stateToken = 10)
        assertTrue(unchanged is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(CommandDeduplicator.REASON_SCREEN_UNCHANGED, skipReason(unchanged))
        assertEquals(4000L, (unchanged as CommandDeduplicator.Decision.SkipSameCommand).windowMs)
        // 화면이 바뀌었으면 정상 연속 스크롤 허용
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("s-4", "scroll", down, 1_300, stateToken = 11))
        d.complete("s-4", "{\"status\":\"ok\"}", 1_400)
        // 반대 방향은 같은 시점에도 허용
        assertEquals(
            CommandDeduplicator.Decision.Execute,
            d.begin("s-5", "scroll", canon(mapOf("direction" to "up")), 1_500, stateToken = 11)
        )
        d.complete("s-5", "{\"status\":\"ok\"}", 1_600)
        // 같은 상태(11)로 다시 down → cooldown 뒤에는 상태 가드
        val sameState = d.begin("s-6", "scroll", down, 2_600, stateToken = 11)
        assertTrue(sameState is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(CommandDeduplicator.REASON_SCREEN_UNCHANGED, skipReason(sameState))
        // 상태가 또 바뀌면 허용
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("s-7", "scroll", down, 2_600, stateToken = 12))
    }

    @Test
    fun scrollWithoutStateTokenUsesOnlyBaseCooldown() {
        val d = CommandDeduplicator()
        val down = canon(scrollDownArgs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("s-1", "scroll", down, 0))
        d.complete("s-1", "{\"status\":\"ok\"}", 400)
        assertTrue(d.begin("s-2", "scroll", down, 800) is CommandDeduplicator.Decision.SkipSameCommand)
        // 토큰이 없으면(-1) 상태 가드 없이 기본 쿨다운(1200ms)이 지나면 허용
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("s-3", "scroll", down, 1_200))
    }

    @Test
    fun swipeUsesStateGuardAndCooldown() {
        val d = CommandDeduplicator()
        val swipe = canon(mapOf("x1" to 500, "y1" to 700, "x2" to 500, "y2" to 300))
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("w-1", "swipe", swipe, 0, stateToken = 5))
        d.complete("w-1", "{\"status\":\"ok\"}", 300)
        assertTrue(d.begin("w-2", "swipe", swipe, 1_000, stateToken = 5) is CommandDeduplicator.Decision.SkipSameCommand)
        // 1500ms 가 지나도 화면이 그대로면 같은 swipe 반복 차단
        val sameState = d.begin("w-3", "swipe", swipe, 1_500, stateToken = 5)
        assertTrue(sameState is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(CommandDeduplicator.REASON_SCREEN_UNCHANGED, skipReason(sameState))
        // 화면이 바뀌었으면 허용
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("w-4", "swipe", swipe, 1_500, stateToken = 6))
    }

    // ---- 4) 실행 중·취소·실패

    @Test
    fun sameCommandWhileStillInFlightIsBlockedEvenAfterCooldown() {
        val d = CommandDeduplicator()
        val draw = canon(mapOf("points" to listOf(100, 100, 900, 900)))
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("d-1", "draw_path", draw, 0))
        // draw_path 쿨다운(3000ms)이 지난 4초 뒤에도 첫 호출이 아직 실행 중이면 같은 호출을 막는다
        val dup = d.begin("d-2", "draw_path", draw, 4_000)
        assertTrue(dup is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(CommandDeduplicator.REASON_IN_FLIGHT, skipReason(dup))
        d.complete("d-1", "{}", 4_100)
        d.newUserTurn(false)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("d-3", "draw_path", draw, 4_200))
    }

    @Test
    fun aliasesAndCanonicalArgsEquivalentFormsAreTreatedAsSameCommand() {
        val d = CommandDeduplicator()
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
    fun readOnlyToolsAreNotWindowedOrTurnScoped() {
        val d = CommandDeduplicator()
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("g-1", "get_screen_elements", "{}", 0))
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("g-2", "get_screen_elements", "{}", 50))
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("g-3", "get_ui_tree", "{}", 100))
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("w-1", "wait", canon(mapOf("duration_ms" to 500)), 150))
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("w-2", "wait", canon(mapOf("duration_ms" to 500)), 180))
    }

    @Test
    fun cancelBeforeExecutionAllowsRerun() {
        val d = CommandDeduplicator()
        val a = canon(openAppArgs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("c-9", "open_app", a, 1_000))
        d.cancel(listOf("c-9"))
        // 아직 실행 전이었으면 취소 뒤 같은 명령·같은 id 가 다시 실행될 수 있다
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("c-9", "open_app", a, 1_100))
    }

    @Test
    fun cancelAfterExecutionKeepsDuplicateBlocked() {
        val d = CommandDeduplicator()
        val a = canon(openAppArgs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("c-10", "open_app", a, 1_000))
        d.markExecuted("c-10")
        d.cancel(listOf("c-10"))
        // 이미 실행된 뒤 취소된 호출 — 다른 id 로 재발행돼도 같은 턴에서는 다시 실행하지 않는다
        val dup = d.begin("c-11", "open_app", a, 1_500)
        assertTrue(dup is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(CommandDeduplicator.REASON_SAME_TURN, skipReason(dup))
    }

    @Test
    fun rememberSuppressedStoresSyntheticResponseForSameIdRepeats() {
        val d = CommandDeduplicator()
        val a = canon(tapArgs)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("x-1", "tap", a, 0))
        d.complete("x-1", "{\"status\":\"ok\"}", 100)
        assertTrue(d.begin("x-2", "tap", a, 200) is CommandDeduplicator.Decision.SkipSameCommand)
        d.rememberSuppressed("x-2", "{\"duplicate_suppressed\":true}", 200)
        val replay = d.begin("x-2", "tap", a, 300)
        assertTrue(replay is CommandDeduplicator.Decision.Replay)
        assertEquals("{\"duplicate_suppressed\":true}", (replay as CommandDeduplicator.Decision.Replay).response)
    }

    // ---- 5) 용량·TTL·정규화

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
        assertEquals(
            "[1,2.5,3]",
            CommandDeduplicator.canonicalizeArgs(mapOf("v" to listOf(1, 2.5, 3.0)))
                .removePrefix("{\"v\":").removeSuffix("}")
        )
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
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("id-0", "wait", "{}", 100))
        assertTrue(d.begin("id-4", "wait", "{}", 100) is CommandDeduplicator.Decision.Replay)
    }

    @Test
    fun pruneRemovesExpiredEntries() {
        val d = CommandDeduplicator()
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("p-1", "open_app", canon(openAppArgs), 0))
        d.complete("p-1", "{}", 1_000)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("p-2", "tap", canon(tapArgs), 2_000))
        d.complete("p-2", "{}", 2_100)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("p-3", "wait", "{}", 200_000))
        val (inflight, completed, _) = d.snapshotCounts()
        assertEquals(1, inflight)
        assertEquals(0, completed)
    }

    // ---- 6) 채팅 텍스트 중복 전송 게이트

    @Test
    fun textSubmitGateBlocksSameTextWithinWindowAndAllowsAfter() {
        val gate = TextSubmitGate()
        assertFalse(gate.isDuplicate("유튜브 열어줘", 0))
        gate.record("유튜브 열어줘", 0)
        assertTrue(gate.isDuplicate("유튜브 열어줘", 10))
        assertTrue(gate.isDuplicate("  유튜브 열어줘 ", 1_499))
        assertFalse(gate.isDuplicate("설정 열어줘", 20))
        assertFalse(gate.isDuplicate("유튜브 열어줘", 1_500))
        assertTrue(gate.isDuplicate("   ", 0))
    }

    @Test
    fun textSubmitGateOnlyRecordsOnSuccessfulSend() {
        val gate = TextSubmitGate()
        assertFalse(gate.isDuplicate("스크롤해", 100))
        assertFalse(gate.isDuplicate("스크롤해", 200))
        gate.record("스크롤해", 200)
        assertTrue(gate.isDuplicate("스크롤해", 300))
        assertFalse(gate.isDuplicate("스크롤해", 1_700))
    }

    // ---- 7) v1.2.6(code 44): input_text 뒤의 전송 버튼 tap / tap_text 를 막지 않는다

    @Test
    fun tapOnSendButtonAfterInputTextIsNotBlocked() {
        val d = CommandDeduplicator()
        val inputArgs = mapOf("text" to "안녕", "submit" to false)
        val focusTapArgs = mapOf("x" to 400, "y" to 800)
        val sendTapArgs = mapOf("x" to 940, "y" to 830)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("c-input", "input_text", canon(inputArgs), 1_000))
        d.complete("c-input", "{\"status\":\"ok\",\"sent\":false}", 1_300)
        // 입력창 포커스용 tap 은 이전에 실행됐어도, 전송 버튼의 다른 좌표 tap 은 실행된다.
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("c-focus", "tap", canon(focusTapArgs), 1_400))
        d.complete("c-focus", "{\"status\":\"ok\"}", 1_600)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("c-send", "tap", canon(sendTapArgs), 1_700))
    }

    @Test
    fun tapTextSendAfterInputTextIsNotBlocked() {
        val d = CommandDeduplicator()
        val inputArgs = mapOf("text" to "안녕", "submit" to false)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("c-input2", "input_text", canon(inputArgs), 1_000))
        d.complete("c-input2", "{\"status\":\"ok\",\"sent\":false}", 1_300)
        val tapField = mapOf("text" to "메시지")
        val tapSend = mapOf("text" to "보내기")
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("c-field", "tap_text", canon(tapField), 1_400))
        d.complete("c-field", "{\"status\":\"ok\"}", 1_600)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("c-sendtxt", "tap_text", canon(tapSend), 1_700))
    }

    @Test
    fun secondTapOnSameSendCoordinateInSameTurnIsSuppressedWithReason() {
        val d = CommandDeduplicator()
        val sendTapArgs = mapOf("x" to 940, "y" to 830)
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("s-1", "tap", canon(sendTapArgs), 1_000))
        d.complete("s-1", "{\"status\":\"ok\"}", 1_200)
        val again = d.begin("s-2", "tap", canon(sendTapArgs), 2_000)
        assertTrue(again is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(CommandDeduplicator.REASON_SAME_TURN, (again as CommandDeduplicator.Decision.SkipSameCommand).reason)
    }

    @Test
    fun differentRowSameButtonInstanceIsAllowedWhileSameInstanceStaysBlocked() {
        // v1.2.7-test (code 52): 같은 라벨 버튼(예: "삭제")이라도 다른 행 인스턴스면 연달아 눌러도 돼야 한다.
        val d = CommandDeduplicator()
        val args = canon(mapOf("text" to "삭제"))
        val rowA = "text=삭제#body|첫 댓글|800,250"
        val rowB = "text=삭제#body|둘째 댓글|800,550"
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("r-1", "tap_text", args, 1_000, 42L, rowA))
        d.complete("r-1", "{\"status\":\"ok\"}", 1_200)
        // 다른 행 인스턴스 → 같은 턴·같은 화면 상태여도 허용.
        assertEquals(CommandDeduplicator.Decision.Execute, d.begin("r-2", "tap_text", args, 1_400, 42L, rowB))
        d.complete("r-2", "{\"status\":\"ok\"}", 1_600)
        // 같은 행 인스턴스 반복 → 같은 턴 같은 화면에서 차단.
        val again = d.begin("r-3", "tap_text", args, 1_800, 42L, rowB)
        assertTrue(again is CommandDeduplicator.Decision.SkipSameCommand)
        assertEquals(CommandDeduplicator.REASON_SAME_TURN, (again as CommandDeduplicator.Decision.SkipSameCommand).reason)
        // 인스턴스 키가 비어 있으면 예전처럼 도구+인자 만으로 막힌다.
        val d2 = CommandDeduplicator()
        assertEquals(CommandDeduplicator.Decision.Execute, d2.begin("n-1", "tap_text", args, 2_000, 7L, ""))
        d2.complete("n-1", "{\"status\":\"ok\"}", 2_100)
        assertTrue(d2.begin("n-2", "tap_text", args, 2_200, 7L, "") is CommandDeduplicator.Decision.SkipSameCommand)
        // commandKey 는 인스턴스 키가 있을 때만 |inst= 를 붙인다.
        assertEquals(
            CommandDeduplicator.commandKey("tap_text", args, 5L, ""),
            CommandDeduplicator.commandKey("tap_text", args, 5L)
        )
        assertTrue(CommandDeduplicator.commandKey("tap_text", args, 5L, rowA).endsWith("|inst=$rowA"))
        assertTrue(CommandDeduplicator.commandKey("tap_text", args, 5L, rowA) != CommandDeduplicator.commandKey("tap_text", args, 5L, rowB))
    }
}
