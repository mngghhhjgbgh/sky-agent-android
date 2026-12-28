package com.skyagent.app.tools

import com.skyagent.app.live.PreToolSpeechGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.10-test (code 74): "경로 딜레마 선택지 1회 질문 → 답변 즉시 실행" 흐름의 코드 경로 검증.
 *
 * 사용자 제보(2026-12-28): 인스타에서 "사진 찍어줘" → 모델이 인앱 카메라를 임의로 열었고,
 * 다른 때는 "카메라로 사진 찍으라니까 할 수 없다"며 거절했다. 사용자는 "이런 딜레마 상황이 나올 때는
 * 어떤 걸로 할지 선택지를 물어보게 해", "다른 딜레마 상황에서도 작동되게"라고 요청했다.
 *
 * 이 파일은 프롬프트 계약이 실제 가드·정책에서 막힘 없이 통과하는지 확인한다:
 *  A) 딜레마 선택지 답변("기본 카메라", "일반", "인스타", "지금 거", …)이 ActionScopeGuard/ScopeTracker 에서
 *     오차단 없이 EXECUTE 로 통과하고, 어느 카메라 화면의 카메라/셔터 버튼도 부작용 게이트에 걸리지 않는다.
 *  B) 사진·촬영 요청("사진 찍어줘")이 행동 요청 턴으로 인식되어(code 71 PreToolSpeechGate·StallNudge) 작동하고,
 *     모델의 딜레마 질문에는 예고-멈춤 넛지가 발동하지 않는다.
 *  C) SendAttemptGuard 의 전송 직후 컴포저 오클릭 가드는 같은 앱 안에서만 작동하고,
 *     다른 앱(카메라 셔터 "사진 찍기" 등)이나 다른 턴의 사진 촬영을 오차단하지 않는다.
 *  D) PendingConfirmationPolicy(부작용 확인 대기)는 딜레마 답변을 승인·거부로 오판하지 않고 NONE 으로 넘긴다.
 */
class DilemmaChoiceCode74Test {

    private val choiceReplies = listOf(
        "기본 카메라", "일반", "인스타", "지금 거", "인스타 카메라로",
        "기본 카메라로 찍어", "일반 카메라로", "인스타로 찍어줘", "그걸로"
    )

    private fun shutterTargets(): List<ActionScopeGuard.Target> = listOf(
        // 기본 카메라 앱 셔터 — 라벨이 "사진 찍기"/"촬영"이고 contentDescription 이 "사진 찍기"인 경우가 흔하다.
        ActionScopeGuard.Target(label = "사진 찍기", desc = "사진 찍기", resId = "com.sec.android.app.camera:id/shutter", iconHint = "camera"),
        ActionScopeGuard.Target(label = "촬영", desc = "촬영", resId = "com.android.camera2:id/shutter_button", iconHint = "camera"),
        // 인스타 인앱 카메라의 카메라 진입 버튼과 촬영 버튼
        ActionScopeGuard.Target(label = "카메라", desc = "카메라", resId = "com.instagram.android:id/camera_outline", iconHint = "camera"),
        ActionScopeGuard.Target(label = "캡처", desc = "사진 찍기", resId = "com.instagram.android:id/capture_btn", iconHint = "camera")
    )

    @Test
    fun choiceRepliesPassScopeGuardAndTrackerWithoutBlockingCameraActions() {
        for (reply in choiceReplies) {
            // v1.2.10-test (code 76): 단독 발화로는 동작 요청이 아니므로 analyze() 는 조작 금지 프로파일 —
            //  원래 요청("사진 찍어줘")과 권한은 트래커가 질문-답변 상태기계로 유지한다.
            val p = ActionScopeGuard.analyze(reply)
            assertFalse("$reply must not be OBSERVE_ONLY", p.observeOnly)

            val t = ActionScopeTracker(clock = { 10_000L })
            t.onNewTurn("사진 찍어줘")
            assertNull(t.checkTool("open_app", ActionScopeGuard.ToolIntentArgs(appName = "카메라")))
            // 모델이 딜레마 질문만 하고 턴을 끝냄(도구 0회) → 답변 대기(AWAITING_CLARIFY)
            t.onTurnCompleted(keepForPendingWork = false)
            t.onModelAskedQuestion()
            assertEquals("AWAITING_CLARIFY", t.currentGoalStatus())
            assertEquals("사진 찍어줘", t.currentGoal())
            // 선택지 답변 턴
            t.onNewTurn(reply)
            assertFalse("$reply must not lock the turn", t.isLocked())
            assertNull("$reply tap blocked", t.checkTool("tap", null))
            // "인스타 카메라로"는 카메라라는 단어도 들어 있어 기본 카메라 허용과 경합한다 — 이름만 지목한 답에서만 다른 앱 차단을 고정한다.
            val namesInstagramOnly = reply.contains("인스타") && !reply.contains("카메라")
            if (namesInstagramOnly) {
                // 인스타를 고른 답이니 기본 카메라 앱을 여는 open_app 은 범위 밖으로 막는다(code 76 다른 앱 열기 차단).
                val other = t.checkTool("open_app", ActionScopeGuard.ToolIntentArgs(appName = "카메라"))
                assertNotNull("$reply: default camera is not the named app", other)
                assertEquals(ActionScopeGuard.REASON_OTHER_APP, other!!.reasonCode)
                assertNull("$reply open_app Instagram blocked", t.checkTool("open_app", ActionScopeGuard.ToolIntentArgs(appName = "인스타그램")))
            } else {
                assertNull("$reply open_app blocked", t.checkTool("open_app", ActionScopeGuard.ToolIntentArgs(appName = "카메라")))
                assertNull("$reply open_app Instagram blocked", t.checkTool("open_app", ActionScopeGuard.ToolIntentArgs(appName = "인스타그램")))
            }
            for (target in shutterTargets()) {
                assertNull("$reply shutter blocked: ${target.label}", ActionScopeGuard.evaluateTargetTap(t.currentProfile(), target))
            }
        }
    }

    @Test
    fun photoRequestIsExplicitActionRequestButObservationStaysObserveOnly() {
        // Gemini Round 1 P1: 요청·명령형 어미가 닫힌 큐만 행동 요청으로 인식한다.
        for (u in listOf("사진 찍어줘", "사진 좀 찍어줘", "셀카 찍어줘", "촬영해줘", "찍어봐", "사진 찍어 봐", "take a photo", "take a picture", "take a selfie")) {
            val profile = ActionScopeGuard.analyze(u)
            assertTrue("$u explicit action", ActionScopeGuard.isExplicitActionRequest(profile.normalized))
            assertFalse("$u not observe", profile.observeOnly)
            // code 71: 행동 요청 턴으로 인식 → PreToolSpeechGate 사전 발화 억제 대상
            assertTrue("$u gated action turn", PreToolSpeechGate.isActionRequestTurn(u, "", true))
        }
        // 자유 부분문자열("찍어"·"사진 찍")은 뺐다 — 과거·관찰 발화가 행동 요청으로 오분류되지 않는다.
        val bare = ActionScopeGuard.analyze("사진 찍어")
        assertFalse("bare '사진 찍어' must not be gated", ActionScopeGuard.isExplicitActionRequest(bare.normalized))
        assertFalse(PreToolSpeechGate.isActionRequestTurn("사진 찍어", "", true))
        // 관찰 질문은 OBSERVE_ONLY 이고, isExplicitActionRequest 도 false 다(닫힌 명령형 큐 + strong-action 공유).
        for (q in listOf("이 사진 뭐야?", "사진 찍어놓은 거 뭐야?", "아까 찍어둔 영수증 읽어줘", "아까 촬영해둔 거 뭐야?", "이 화면 뭐야?")) {
            val profile = ActionScopeGuard.analyze(q)
            assertTrue("$q observeOnly", profile.observeOnly)
            assertFalse("$q not explicit action", ActionScopeGuard.isExplicitActionRequest(profile.normalized))
            assertFalse("$q not action turn", PreToolSpeechGate.isActionRequestTurn(q, "", true))
        }
        // Gemini Round 2 P1: 관찰어 + 촬영 명령 복합 발화는 OBSERVE_ONLY 로 오차단되지 않는다(EXECUTE·행동 요청).
        for (u in listOf("화면에 뭐가 있는지 설명해주고 사진 찍어줘", "이 화면 읽어주고 사진 찍어줘")) {
            val profile = ActionScopeGuard.analyze(u)
            assertFalse("$u not observeOnly", profile.observeOnly)
            assertEquals("$u EXECUTE", ActionScopeGuard.Intent.EXECUTE, profile.intent)
            assertTrue("$u explicit action", ActionScopeGuard.isExplicitActionRequest(profile.normalized))
            assertTrue("$u gated action turn", PreToolSpeechGate.isActionRequestTurn(u, "", true))
        }
        // 선택지 답변("일반 카메라")은 강한 동사가 없어 게이트 대상이 아니다(답변 턴 승격은 code 74 에서 하지 않음 — Gemini Q6).
        assertFalse(PreToolSpeechGate.isActionRequestTurn("일반 카메라", "", true))
        assertFalse(PreToolSpeechGate.isActionRequestTurn("일반 카메라로 찍어", "", true))
        // 경로를 명시한 발화("인스타에서 사진 찍어줘")도 행동 요청으로 잡힌다(즉시 실행 대상, 질문 아님).
        assertTrue(PreToolSpeechGate.isActionRequestTurn("인스타에서 사진 찍어줘", "", true))
    }

    @Test
    fun stallNudgeSilentOnDilemmaQuestionButFiresOnPhotoPreamble() {
        val p = ActionStallNudgePolicy()
        val koQuestion = "기본 카메라로 찍을까요, 인스타 카메라로 찍을까요?"
        val enQuestion = "Default camera or the Instagram camera?"
        // 1) 딜레마 질문(도구 0회, 질문 표지 있음) → 넛지 금지(허용된 1회 질문을 방해하지 않는다).
        assertNull(p.decide(ActionStallNudgePolicy.Input(actionRequestTurn = true, toolCallsThisTurn = 0, outputTranscript = koQuestion)))
        assertNull(p.decide(ActionStallNudgePolicy.Input(actionRequestTurn = true, toolCallsThisTurn = 0, outputTranscript = enQuestion)))
        // 물음표가 전사에서 빠진 경우에도 예고 표지가 없으면 Mode A 는 발동하지 않는다.
        assertNull(p.decide(ActionStallNudgePolicy.Input(actionRequestTurn = true, toolCallsThisTurn = 0, outputTranscript = "Default camera or the Instagram camera")))
        // 2) "사진 찍을게요" 예고만 하고 도구 0회 → 예고-멈춤 넛지 1회.
        val d = p.decide(ActionStallNudgePolicy.Input(actionRequestTurn = true, toolCallsThisTurn = 0, outputTranscript = "사진 찍을게요."))
        assertNotNull(d)
        assertEquals(ActionStallNudgePolicy.KIND_INTENT_ONLY, d!!.kind)
        // 3) "거절/할 수 없음" 문구는 질문·미발견 표지로 넛지하지 않는다(기존 동작 보존).
        val p2 = ActionStallNudgePolicy()
        assertNull(p2.decide(ActionStallNudgePolicy.Input(actionRequestTurn = true, toolCallsThisTurn = 0, outputTranscript = "카메라 권한이 없어서 찍을 수 없어요.")))
        // 3.5) Gemini Round 2: 멀티태스크(code 73 Mode B) × 딜레마 질문 교차 — 1차 작업 뒤 딜레마 질문으로 끝나면 넛지 0회.
        val p4 = ActionStallNudgePolicy()
        assertNull(
            "multi-task Mode B must not nudge a dilemma question",
            p4.decide(
                ActionStallNudgePolicy.Input(
                    actionRequestTurn = true, toolCallsThisTurn = 1,
                    outputTranscript = "기본 카메라로 할까요, 인스타 카메라로 할까요?",
                    unfinishedWork = false, multiTaskTurn = true
                )
            )
        )
        // 4) 일반 요청의 조용한 완료(예고·질문·미완료 없음)는 넛지하지 않는다(과잉 질문·잔소리 회귀 방지).
        val p3 = ActionStallNudgePolicy()
        assertNull(p3.decide(ActionStallNudgePolicy.Input(actionRequestTurn = true, toolCallsThisTurn = 2, outputTranscript = "사진 찍었어요.", unfinishedWork = false, multiTaskTurn = false)))
        assertNull(p3.decide(ActionStallNudgePolicy.Input(actionRequestTurn = true, toolCallsThisTurn = 0, outputTranscript = "")))
    }

    @Test
    fun sendAttemptGuardComposerBlockIsScopedToSameAppAndKeepsOriginalPurpose() {
        val g = SendAttemptGuard()
        g.record(
            SendAttemptGuard.Attempt(
                text = "사랑해", packageName = "com.instagram.android", atMs = 1_000L,
                fieldCleared = true, sentVerified = true, turnId = 7L
            )
        )
        // 같은 앱·같은 턴 → 종전대로 차단(전송 직후 컴포저 보조 버튼 오클릭 방지 본래 목적 유지).
        assertNotNull(g.lastClearedAttemptSameTurn(7L, 3_000L, "com.instagram.android"))
        // 패키지 미지정 호출은 이전과 동일하게 동작(하위 호환) — 빈 패키지는 Fail-Closed(종전처럼 차단).
        assertNotNull(g.lastClearedAttemptSameTurn(7L, 3_000L))
        assertNotNull(g.lastClearedAttemptSameTurn(7L, 3_000L, ""))
        // 다른 앱(카메라) 같은 턴 → 차단하지 않는다(셔터 "사진 찍기" 오차단 방지).
        assertNull(g.lastClearedAttemptSameTurn(7L, 3_000L, "com.sec.android.app.camera"))
        assertNull(g.lastClearedAttemptSameTurn(7L, 3_000L, "com.android.camera2"))
        // 기록 당시 패키지가 비어 있으면(Fail-Closed) 다른 앱이라도 종전처럼 차단한다.
        val gBlank = SendAttemptGuard()
        gBlank.record(
            SendAttemptGuard.Attempt(
                text = "사랑해", packageName = "", atMs = 1_000L,
                fieldCleared = true, sentVerified = true, turnId = 7L
            )
        )
        assertNotNull(gBlank.lastClearedAttemptSameTurn(7L, 3_000L, "com.sec.android.app.camera"))
        // 다음 턴(새 사진 요청) → 같은 앱이어도 차단하지 않는다.
        assertNull(g.lastClearedAttemptSameTurn(8L, 3_000L, "com.instagram.android"))
        // TTL(12s) 경과 → 차단하지 않는다.
        assertNull(g.lastClearedAttemptSameTurn(7L, 1_000L + 12_001L, "com.instagram.android"))

        // 셔터 라벨은 컴포저 보조 버튼 이름과 겹친다 — 그래서 패키지 필터가 필요하다.
        assertTrue(SendAttemptGuard.isComposerExtra("사진 찍기"))
        assertTrue(SendAttemptGuard.isComposerExtra("카메라"))
        assertFalse(SendAttemptGuard.isComposerExtra("촬영"))
        assertFalse(SendAttemptGuard.isComposerExtra("보내기", resId = "com.instagram.android:id/send"))

        // 재전송 탭 가드(전송 버튼 재탭)는 다른 앱을 이미 패키지로 구분한다.
        assertNotNull(g.blockerForResendTap(turnId = 7L, packageName = "com.instagram.android", nowMs = 3_000L))
        assertNull(g.blockerForResendTap(turnId = 7L, packageName = "com.sec.android.app.camera", nowMs = 3_000L))
    }

    @Test
    fun pendingConfirmationDoesNotMisreadDilemmaReplies() {
        val pending = PendingConfirmationPolicy.Pending(
            category = ActionScopeGuard.SideEffect.SEND,
            targetLabel = "보내기",
            toolName = "tap_id",
            createdAtMs = 1_000L,
            turnId = 3L
        )
        for (reply in listOf("기본 카메라", "일반", "인스타", "지금 거")) {
            val d = PendingConfirmationPolicy.evaluate(pending, reply, 2_000L)
            assertEquals("$reply must be NONE", PendingConfirmationPolicy.Outcome.NONE, d.outcome)
        }
        // 트래커: 부작용 차단 대기 중 선택지 답변이 와도 승인으로 오판하지 않고 일반 EXECUTE 로 진행한다.
        val t = ActionScopeTracker(clock = { 10_000L })
        t.onNewTurn("인스타로 디엠 보내줘")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "send", targetLabel = "보내기")
        assertNotNull(t.pendingConfirmationValue())
        t.onNewTurn("인스타")
        assertNull(t.pendingConfirmationValue())
        assertFalse(t.isLocked())
        assertEquals(ActionScopeGuard.Intent.EXECUTE, t.currentProfile().intent)
        assertNull(t.checkTool("tap", null))
        assertNull(t.checkTool("open_app", ActionScopeGuard.ToolIntentArgs(appName = "인스타그램")))
    }
}
