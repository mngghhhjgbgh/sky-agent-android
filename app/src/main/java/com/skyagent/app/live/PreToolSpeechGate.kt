package com.skyagent.app.live

import com.skyagent.app.tools.ActionScopeGuard
import com.skyagent.app.tools.CommandDeduplicator
import com.skyagent.app.tools.QuestionMarkerPolicy

/**
 * v1.2.9-test (code 71): "행동 먼저, 말은 나중" — 행동 요청 턴에서 모델이 toolCall을 보내기 전에 내는
 * 사전 예고·중간 중계(오디오·출력 전사)를 잠시 붙잡아 두는 **상한 있는 사전 발화 게이트**(순수 Kotlin).
 *
 * 왜 필요한가(사용자 제보 2026-12-26):
 *  - `"Ai가 너무 모든 작업을 말로 설명을하는거같아 답답하고 그리고 행동을 먼저하고 말을하면 좋겠어"`
 *  - Gemini Live 네이티브 오디오 모델은 toolCall 직전에 0.5~1.5초짜리 예고 발화를 내는 습성이 강하고,
 *    WS 프로토콜에서는 그 오디오·전사(serverContent)가 toolCall 메시지보다 먼저 도착한다.
 *    앱이 도착 즉시 재생하므로 프롬프트만으로는 100% 막을 수 없다.
 *
 * 동작(WS 계열 전송에서만 — WebRTC 네이티브 오디오 트랙은 이 경로를 타지 않아 항상 BYPASS):
 *  - `beginUserTurn()` → 사용자 발화 전사가 쌓이는 동안 `updateEligibility()` 로 행동 요청 여부를 갱신(BYPASS/ARMED).
 *  - ARMED 상태에서 첫 모델 출력(오디오/전사)이 오면 HOLDING — 버퍼에 쌓기만 하고 스피커·자막·가드로 내보내지 않는다.
 *  - HOLDING 중 `onToolCall()` 이 오면 버퍼를 통째로 폐기(사전 예고·중간 중계가 사용자에게 도달하지 않음).
 *  - HOLDING 중 `onTurnCompleteIdle()` / `poll(now)` 타임아웃(1100ms) / PCM 용량 상한(96,000B ≈ 2.0초) 중 먼저 오는
 *    시점에 버퍼를 1회 플러시(drainFlush)하고, 남은 세그먼트는 지연 없이 PASS_THROUGH.
 *  - `turnComplete(IN_PROGRESS)` 는 HOLDING 을 유지하되 타이머를 리셋하지 않는다(무한 대기 방지).
 *  - `cancel()`(인터럽트·수동 정지·필러 억제·재연결·종료)은 버퍼를 완전히 폐기하고 BYPASS.
 *  - `armAfterToolResponse(...)` — toolResponse 실제 전송 직후 다음 생성 세그먼트를 위해 ARMED 재장전.
 *    `highlight_screen`·`draw_path`·`draw_shape` 같은 종결 시각 답변 도구 뒤, 또는 도구 응답이
 *    확인 질문·승인 대기(AWAITING_CLARIFY/AWAITING_CONFIRM)를 만들었을 때는 BYPASS.
 *
 * 동시성(Round 2 P1-1): WS 리스너 스레드와 서비스의 1100ms Handler 타이머가 같은 인스턴스를 동시에 만질 수 있으므로
 *  - 모든 공개 메서드는 `@Synchronized`(원자적 drain: pendingFlush 를 꺼내며 1회만 반환),
 *  - `holdEpoch` 는 HOLDING 진입·이탈마다 증가하며, 서비스 타이머는 예약 시점 토큰과 비교해 낡은 콜백을 무시한다.
 *
 * 순수 Kotlin — `nowMs` 는 호출자가 넘긴다(단위 테스트 결정론).
 */
class PreToolSpeechGate(
    private val holdTimeoutMs: Long = HOLD_TIMEOUT_MS,
    private val maxHoldPcmBytes: Int = MAX_HOLD_PCM_BYTES
) {

    enum class State { BYPASS, ARMED, HOLDING, PASS_THROUGH }

    /** 오디오·전사 청크 처리 결과 — PASS 는 즉시 하위 처리, HELD 는 게이트 버퍼에만 적재. */
    enum class Feed { PASS, HELD }

    data class Flush(val pcmChunks: List<ByteArray>, val transcript: String, val holdMs: Long = 0L) {
        val pcmBytes: Int get() = pcmChunks.sumOf { it.size }
        val isEmpty: Boolean get() = pcmChunks.isEmpty() && transcript.isEmpty()
    }

    data class Dropped(
        val pcmBytes: Int,
        val transcriptChars: Int,
        val holdMs: Long = 0L,
        /** v1.2.10-test (code 75): 읽기 전용 도구가 함께 왔고 보류분이 질문이어서 폐기 대신 플러시함. */
        val questionFlushed: Boolean = false,
        /** v1.2.10-test (code 75): 질문이었는데 액션 도구가 함께 와 폐기됨(프롬프트 위반 계측용). */
        val questionDropped: Boolean = false
    ) {
        val isEmpty: Boolean get() = pcmBytes == 0 && transcriptChars == 0
    }

    @Volatile
    var state: State = State.BYPASS
        private set

    /** 이번 사용자 턴이 행동 요청 턴(=게이트 대상)인가. */
    @Volatile
    var eligible: Boolean = false
        private set

    /** 이번 사용자 턴에 모델 출력이 이미 시작됐는가 — 시작 후에는 eligibility 를 바꾸지 않는다. */
    @Volatile
    var modelOutputSeen: Boolean = false
        private set

    /** HOLDING 진입·이탈마다 증가하는 세대 토큰 — 서비스 타이머의 낡은 콜백 무시용. */
    @Volatile
    var holdEpoch: Long = 0L
        private set

    private var holdingSinceMs: Long = 0L
    private var heldPcmBytes: Int = 0
    private val heldPcm = ArrayList<ByteArray>()
    private val heldTranscript = StringBuilder()
    private var pendingFlush: Flush? = null

    /** 누적 진단 지표(테스트·로그용). */
    var droppedSegments: Int = 0
        private set
    var droppedPcmBytesTotal: Long = 0L
        private set
    var droppedTranscriptCharsTotal: Long = 0L
        private set
    var flushedSegments: Int = 0
        private set
    var timeoutFlushes: Int = 0
        private set
    var capacityFlushes: Int = 0
        private set

    val isHolding: Boolean
        @Synchronized get() = state == State.HOLDING

    /** 새 사용자 턴 시작 — 모든 상태·버퍼 초기화(대기 중 flush 도 버린다). */
    @Synchronized
    fun beginUserTurn() {
        eligible = false
        modelOutputSeen = false
        state = State.BYPASS
        holdingSinceMs = 0L
        clearBuffers()
        pendingFlush = null
        holdEpoch += 1
    }

    /**
     * 사용자 발화 전사가 쌓이는 동안(모델 출력 전)만 호출한다.
     * 모델 출력이 이미 시작된 뒤에는 무시한다(그 턴의 판정은 첫 출력 시점에 고정).
     */
    @Synchronized
    fun updateEligibility(actionRequestTurn: Boolean) {
        if (modelOutputSeen) return
        eligible = actionRequestTurn
        state = if (actionRequestTurn) State.ARMED else State.BYPASS
    }

    /** 오디오 청크(PCM). */
    @Synchronized
    fun feedAudio(pcm: ByteArray, nowMs: Long): Feed {
        if (!enterHoldingIfNeeded(nowMs)) {
            if (state == State.HOLDING) {
                heldPcm.add(pcm)
                heldPcmBytes += pcm.size
                if (heldPcmBytes >= maxHoldPcmBytes) {
                    capacityFlushes += 1
                    flushNow(State.PASS_THROUGH, nowMs)
                }
                return Feed.HELD
            }
            return Feed.PASS
        }
        // 방금 ARMED → HOLDING 으로 들어왔다: 이번 청크부터 버퍼에 넣는다.
        heldPcm.add(pcm)
        heldPcmBytes += pcm.size
        if (heldPcmBytes >= maxHoldPcmBytes) {
            capacityFlushes += 1
            flushNow(State.PASS_THROUGH, nowMs)
        }
        return Feed.HELD
    }

    /** 출력 전사 조각. */
    @Synchronized
    fun feedTranscript(text: String, nowMs: Long): Feed {
        if (!enterHoldingIfNeeded(nowMs)) {
            if (state == State.HOLDING) {
                heldTranscript.append(text)
                return Feed.HELD
            }
            return Feed.PASS
        }
        heldTranscript.append(text)
        return Feed.HELD
    }

    /**
     * ARMED→HOLDING 전이 및 fixed eligibility 판정.
     * @return true 면 이번 호출로 HOLDING 에 새로 진입(방금 시작) — 호출자가 청크를 버퍼에 넣어야 한다.
     *         false 면 이미 HOLDING 이었거나(계속 버퍼), BYPASS/PASS_THROUGH.
     */
    private fun enterHoldingIfNeeded(nowMs: Long): Boolean {
        if (!modelOutputSeen) modelOutputSeen = true
        return when (state) {
            State.ARMED -> {
                state = State.HOLDING
                holdingSinceMs = nowMs
                heldPcm.clear()
                heldTranscript.setLength(0)
                heldPcmBytes = 0
                holdEpoch += 1
                true
            }
            else -> false
        }
    }

    /** HOLDING 중 경과 시간이 상한을 넘었으면 플러시한다. 서비스가 청크마다·타이머로 호출. */
    @Synchronized
    fun poll(nowMs: Long) {
        if (state != State.HOLDING) return
        if (nowMs - holdingSinceMs >= holdTimeoutMs) {
            timeoutFlushes += 1
            flushNow(State.PASS_THROUGH, nowMs)
        }
    }

    /**
     * toolCall 수신 — 보류 중이던 사전 발화(오디오·전사)를 처리한다.
     *
     * v1.2.10-test (code 75): 보류분이 **질문**이면(예: ④ 경로 딜레마 선택지 확인) 경우에 따라 살린다.
     *  - [readOnlyTool] = 읽기 전용 조회 도구(get_ui_tree·get_screen_elements)가 함께 왔으면
     *    모델이 화면을 확인하려고 질문 직후 조회를 부른 것 → 폐기하지 않고 즉시 플러시(state=ARMED).
     *    (예전에는 질문 음성·전사가 통째로 사라져 사용자가 아무것도 못 들었다 — "고친거 질문 안하던데")
     *  - 상태 변경 액션 도구(open_app·tap·execute_actions 등)와 함께 온 질문은 "묻는 동시에 실행"이 되어
     *    모순이므로 종전처럼 폐기하되 [Dropped.questionDropped] 로 표시해 서비스가 위반율을 로깅·계측한다.
     *  - 비질문 사전 예고("인스타그램 열어볼게요")는 도구 종류와 무관하게 종전처럼 폐기한다(code 71 자산).
     */
    @Synchronized
    fun onToolCall(nowMs: Long, readOnlyTool: Boolean = false): Dropped {
        if (state != State.HOLDING) {
            // PASS_THROUGH 에서 늦게 toolCall 이 온 경우에도 세그먼트를 닫고, 다음 세그먼트는
            // toolResponse 뒤 재장전(armAfterToolResponse)에서 정한다.
            if (state == State.PASS_THROUGH) {
                state = if (eligible) State.ARMED else State.BYPASS
                holdEpoch += 1
            }
            // ARMED/BYPASS — 그대로 둔다.
            return Dropped(0, 0)
        }
        val holdMs = if (holdingSinceMs > 0L) (nowMs - holdingSinceMs).coerceAtLeast(0L) else 0L
        val question = try {
            // Gemini Round 2 P1: 넓은 hasQuestionMarker 대신 엄격한 직접 질문 판정 — 진행형 예고 오플러시 방지.
            QuestionMarkerPolicy.isStrictDirectQuestion(heldTranscript.toString())
        } catch (_: Throwable) {
            false
        }
        if (question && readOnlyTool) {
            // 질문 + 읽기 전용 조회 도구: 즉시 플러시한다.
            // Gemini Round 2 P1: 플러시 뒤 상태는 BYPASS — 같은 발화의 꼬리 PCM 턍크가 다시 HOLDING 에 잡혀
            //  질문 끝 음절이 1.1초 끊기거나 폐기되는 것을 막는다. 재장전은 armAfterToolResponse 가 한다.
            flushNow(State.BYPASS, nowMs)
            return Dropped(0, 0, holdMs, questionFlushed = true)
        }
        val dropped = Dropped(heldPcmBytes, heldTranscript.length, holdMs, questionDropped = question)
        if (!dropped.isEmpty) {
            droppedSegments += 1
            droppedPcmBytesTotal += dropped.pcmBytes
            droppedTranscriptCharsTotal += dropped.transcriptChars
        }
        heldPcm.clear()
        heldTranscript.setLength(0)
        heldPcmBytes = 0
        holdingSinceMs = 0L
        holdEpoch += 1
        // toolCall 이후 모델은 toolResponse 를 기다린다. 다음 세그먼트 준비는 armAfterToolResponse 가 한다.
        state = if (eligible) State.ARMED else State.BYPASS
        return dropped
    }

    /**
     * toolResponse 를 실제로 전송한 직후 호출 — 다음 모델 생성 세그먼트를 위해 재장전한다.
     * @param terminalVisual `highlight_screen`·`draw_path`·`draw_shape` 처럼 시각 답변 자체가 종결인 도구면 true
     *                       (그 뒤의 설명 발화는 그대로 통과시킨다).
     * @param awaitingUserAnswer 도구 응답이 확인 질문·승인 대기(AWAITING_CLARIFY/AWAITING_CONFIRM)를 만들었으면 true
     *                           — 허용된 1회 확인 질문이 1.1초 보류로 유실되지 않게 BYPASS 로 전이한다(Round 2 P1-4).
     */
    @Synchronized
    fun armAfterToolResponse(terminalVisual: Boolean, awaitingUserAnswer: Boolean = false) {
        clearBuffers()
        pendingFlush = null
        holdingSinceMs = 0L
        holdEpoch += 1
        state = when {
            !eligible -> State.BYPASS
            terminalVisual -> State.BYPASS
            awaitingUserAnswer -> State.BYPASS
            else -> State.ARMED
        }
    }

    /** turnComplete(interactionStatus=IN_PROGRESS) — 배경 추론 중간 세그먼트. HOLDING 유지, 타이머 리셋 없음. */
    @Synchronized
    fun onTurnCompleteInProgress() {
        // 의도적으로 아무것도 하지 않는다: HOLDING 이면 계속 보류(상한 타이머가 무한 대기 방지).
    }

    /**
     * turnComplete(IDLE 등 최종) — HOLDING 이면 누적분을 1회 플러시 대상으로 넘기고 턴 상태를 초기화한다.
     * 플러시분은 `drainFlush()` 로 꺼낸다(서비스가 전사·오디오를 먼저 처리).
     */
    @Synchronized
    fun onTurnCompleteIdle(nowMs: Long = 0L) {
        if (state == State.HOLDING) {
            flushNow(State.BYPASS, nowMs)
        }
        eligible = false
        modelOutputSeen = false
        state = State.BYPASS
        holdingSinceMs = 0L
        heldPcm.clear()
        heldTranscript.setLength(0)
        heldPcmBytes = 0
        holdEpoch += 1
    }

    /** 인터럽트·수동 정지·필러 억제·재연결·세션 종료 — 버퍼 완전 폐기 + BYPASS. */
    @Synchronized
    fun cancel() {
        eligible = false
        modelOutputSeen = false
        state = State.BYPASS
        holdingSinceMs = 0L
        clearBuffers()
        pendingFlush = null
        holdEpoch += 1
    }

    /** 플러시할 누적분이 있으면 꺼낸다(한 번 꺼내면 비워진다 — 원자적 1회 반환). */
    @Synchronized
    fun drainFlush(): Flush? {
        val f = pendingFlush ?: return null
        pendingFlush = null
        return f
    }

    private fun flushNow(nextState: State, nowMs: Long) {
        val holdMs = if (holdingSinceMs > 0L && nowMs > 0L) (nowMs - holdingSinceMs).coerceAtLeast(0L) else 0L
        val pcm = ArrayList<ByteArray>(heldPcm)
        val text = heldTranscript.toString()
        pendingFlush = Flush(pcm, text, holdMs)
        flushedSegments += 1
        heldPcm.clear()
        heldTranscript.setLength(0)
        heldPcmBytes = 0
        holdingSinceMs = 0L
        holdEpoch += 1
        state = nextState
    }

    private fun clearBuffers() {
        heldPcm.clear()
        heldPcmBytes = 0
        heldTranscript.setLength(0)
    }

    companion object {
        /** 보류 상한(ms) — 1.1초 넘게 toolCall 없이 말하고 있으면 실제 설명·확인 질문일 가능성이 높다. */
        const val HOLD_TIMEOUT_MS = 1_100L

        /** PCM 보류 상한(byte, 24kHz 16bit mono ≈ 2.0초) — 메모리 보호·장문 답변 지연 방지. */
        const val MAX_HOLD_PCM_BYTES = 96_000

        /**
         * 종결 시각 답변 도구 — 응답 직후 게이트는 BYPASS(표시에 대한 설명은 통과).
         * v1.2.9-test (code 71 Round 2): `clear_highlights` 는 "표시 지우고 인스타 열어줘"처럼 중간 단계로도
         * 쓰이므로 ARMED 유지로 둔다(단독 "지워줘"도 IDLE 에서 0.3~0.5초 내 정상 재생).
         */
        fun isTerminalVisualTool(toolName: String): Boolean = when (toolName.trim().lowercase()) {
            "highlight_screen", "draw_path", "draw_shape" -> true
            else -> false
        }

        /**
         * v1.2.10-test (code 75): 화면을 바꾸지 않는 읽기 전용 조회 도구인가.
         * 질문 직후 이 도구가 오면 질문을 폐기하지 않고 플러시한다(non-readonly 는 폐기 + 위반 로깅).
         */
        fun isReadOnlyQueryTool(toolName: String): Boolean = when (CommandDeduplicator.canonicalToolName(toolName)) {
            "get_ui_tree", "get_screen_elements" -> true
            else -> false
        }

        /** 사용자 발화의 행동 요청 여부와 관찰 전용(OBSERVE_ONLY) 여부. */
        data class TurnIntent(val actionRequest: Boolean, val observeOnly: Boolean)

        /** 발화 하나를 분석해 "명시적 행동 요청인가 / 순수 관찰 질문인가"를 돌려준다. */
        fun analyzeActionRequestTurn(utterance: String): TurnIntent {
            if (utterance.isBlank()) return TurnIntent(false, false)
            val profile = try {
                ActionScopeGuard.analyze(utterance)
            } catch (_: Throwable) {
                return TurnIntent(false, false)
            }
            val strong = try {
                ActionScopeGuard.isExplicitActionRequest(profile.normalized)
            } catch (_: Throwable) {
                false
            }
            // v1.2.10-test (code 77): "아니 왼쪽"·"그거 말고 위에 거" 같은 정정도 직전 목표를 이어가는 행동 턴이다
            //  (정정 표지가 있어야 하고 중지·관찰 질문은 제외). 사전 발화 게이트·예고-멈춤 넛지가 정정 턴에서도 작동한다.
            //  isCorrectionPayload 는 표지가 없어도 참이 되므로("사진 찍어" 등) 표지까지 함께 요구한다.
            val correction = try {
                !profile.observeOnly && !ActionScopeGuard.isHardCancelRequest(utterance) &&
                    ActionScopeGuard.hasCorrectionMarker(utterance) &&
                    ActionScopeGuard.isCorrectionPayload(utterance)
            } catch (_: Throwable) {
                false
            }
            return TurnIntent(actionRequest = strong || correction, observeOnly = profile.observeOnly)
        }

        /**
         * 이번 사용자 발화가 게이트 대상 "행동 요청 턴"인가.
         *  - WS 계열 전송일 것(WebRTC 네이티브 트랙이면 false)
         *  - 진행 중 작업이 확인 질문·승인 대기 상태가 아닐 것
         *  - 순수 화면 읽기(OBSERVE_ONLY)가 아닐 것
         *  - 강한 실행 동사(STRONG_ACTION_CUES)가 있을 것
         */
        fun isActionRequestTurn(utterance: String, goalStatus: String, webSocketTransport: Boolean): Boolean {
            if (!webSocketTransport) return false
            val st = goalStatus.trim().uppercase()
            if (st == "AWAITING_CLARIFY" || st == "AWAITING_CONFIRM") return false
            val intent = analyzeActionRequestTurn(utterance)
            return intent.actionRequest && !intent.observeOnly
        }
    }
}
