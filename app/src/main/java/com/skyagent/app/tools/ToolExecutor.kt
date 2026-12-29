package com.skyagent.app.tools

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import com.skyagent.app.SkyAgentApp
import com.skyagent.app.accessibility.SkyAccessibilityService
import com.skyagent.app.accessibility.UiReadPolicy
import com.skyagent.app.memory.AgentMemoryStore
import com.skyagent.app.service.SkyForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Live API toolCall을 백그라운드 코루틴에서 실행하고 결과를 toolResponse 콜백으로 돌려준다.
 * v1.0.1: 도구 실행을 Mutex로 직렬화해, 동시에 dispatchGesture가 나가 서로를 취소(onCancelled)하는 문제를 막는다.
 * toolCallCancellation이 오면 대기/실행 중인 작업을 취소한다.
 *
 * v1.0.5 다단계 작업 완수 개선:
 *  - 도구 실행 후 화면 전환이 반영될 만큼 잠깐 기다린다. 그다음 최신 화면 캡처 1장을 즉시 Live API로 먼저 보내고(onFreshFrame),
 *    그 직후에 toolResponse를 보낸다. → 모델이 방금 바뀐 화면(예: 네이버지도)을 바로 보고 다음 도구를 연달아 호출한다.
 * v1.1.2 속도 개선:
 *  - 고정 대기 시간을 대폭 줄였다(tap·tap_text·back·home 200ms, swipe·input_text 280ms, open_app 550ms).
 *  - 화면 캡처 주기도 700ms 로 줄이고, 도구 실행 직후 requestFreshFrame 으로 최신 프레임을 곧바로 보낸다.
 *  - toolResponse에 next_step_hint 와 foreground_app/foreground_package 를 담아 목표가 실제로 완료될 때까지
 *    멈추지 않고 도구를 계속 호출하도록 안내한다.
 */
class ToolExecutor(
    private val onToolResult: (id: String, name: String, response: JSONObject) -> Unit,
    private val onToolStarted: (name: String) -> Unit,
    private val onToolFinished: (name: String, summary: String) -> Unit,
    /** v1.0.5: 도구 실행 후 최신 화면 프레임 1장을 Live API로 보내고 전송 완료를 기다린다. (성공 시 true) */
    private val onFreshFrame: suspend (toolName: String) -> Boolean = { false },
    /** v1.2.6: 현재 화면 프레임 revision — scroll/swipe 상태 가드와 screen_changed 판정에 쓴다. */
    private val frameRevisionProvider: () -> Long = { -1L },
    /** v1.2.7 (code 45): 화면 안정화 대기 중 즉시 1장 캡처를 요청한다(캡처 스레드가 revision 을 갱신). */
    private val probeScreen: () -> Unit = {},
    /** v1.2.7-test (code 50): 방금 fresh 프레임이 **획득된 시점**의 화면 상태 키 — 캐시 폴백(옛 프레임) 검출에 쓴다. */
    private val freshFrameStateKeyProvider: () -> String = { "" },
    /** v1.2.8 (code 46): 마지막 접근성 UI 이벤트 시각(uptimeMillis, 없으면 0) — 이벤트 기반 화면 안정화 판정용. */
    private val lastUiEventProvider: () -> Long = { 0L },
    /** v1.2.6 (code 47): open_app 스플래시/로딩 판정 — 화면에 상호작용 요소가 준비됐는지 (기본: 준비됨). */
    private val openAppContentReady: () -> Boolean = { true },
    /**
     * v1.2.8-test (code 59) #6: 접근성 이벤트 푸시 대기 — [baselineUptime] 이후 다음 UI 이벤트 시각을 기다린다.
     * 0 이면 타임아웃(이벤트 없음).
     */
    private val awaitUiEvent: suspend (baselineUptime: Long, timeoutMs: Long) -> Long = { _, _ -> 0L },
    /**
     * v1.2.8-test (code 61): 배치(execute_actions) 스텝 진행 콜백 — step 은 1부터, total 은 전체 스텝 수.
     * 배지에 "누르는 중 · 2/4" 처럼 보여 주는 데 쓴다(취소된 다음 스텝은 호출하지 않는다).
     */
    private val onToolProgress: (step: Int, total: Int, stepName: String) -> Unit = { _, _, _ -> },
    /** v1.2.10-test (code 77): 목표·맥락·턴 상태가 바뀌었을 때 서비스가 UI(목표 카드·진단 저널)를 갱신하도록 알린다. */
    private val onContextChanged: () -> Unit = {}
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()

    /** v1.2.8-test (code 61): call.id → 도구 이름 (바지인 시 취소 대상인지 판정용). */
    private val jobNames = ConcurrentHashMap<String, String>()
    private val actionMutex = Mutex()

    /** v1.2.5: 같은 call.id 재수신·같은 도구+인자 단시간 재호출(모델 중복 호출)을 걸러 한 명령이 한 번만 실행되게 한다. */
    private val deduplicator = CommandDeduplicator()

    /** v1.2.6 (code 47): 긴 세션에서 남은 일을 기억하는 로컬 체크리스트 — 모든 toolResponse 상단에 task_progress 로 주입. */
    private val checklist = TaskChecklist()

    /** v1.2.7-test (code 51): 의도-범위 가드·턴 행동 예산·무진전 스톨 트래커. */
    private val scopeGuard = ActionScopeTracker()

    /** v1.2.9-test (code 64): 미완성 발화 조기 실행 방지 — 문장이 이어질 듯하면 도구 호출을 650ms 1회 보류한다. */
    private val incompleteUtterance = IncompleteUtteranceGuard()

    /** v1.2.9-test (code 64): 정정·지시어("그거 말고 두 번째", "위에 거") 참조 해석용 최근 화면 스냅샷. */
    private var resolverSnapshot = CorrectionReferenceResolver.Snapshot()
    private val resolver = CorrectionReferenceResolver()

    /** v1.2.9-test (code 64): 직전 응답의 UI 구조 지문(변화 여부 판정용). */
    private var lastUiFingerprint: Long? = null

    /** v1.2.9-test (code 68): 중복 전송·전송 직후 컴포저 보조 버튼 오클릭 하드 가드. */
    private val sendGuard = SendAttemptGuard()

    /** v1.2.9-test (code 68): 이번 사용자 턴이 명시적 반복 허용("다시 해") 으로 시작됐는가. */
    private var lastRepeatAllowed: Boolean = false

    /** v1.2.9-test (code 66): 동작 직전에 읽어 둔 검증용 스냅샷(전/후 비교 — somMap·tap 스냅샷 불변). */
    private var preActionSnapshot: PostActionVerification.Snapshot? = null

    /**
     * v1.2.10 (code 73): 직전 도구 응답에서 만든 화면 스냅샷 캐시(캡처 시각 = uptimeMillis).
     * 그 뒤로 접근성 UI 이벤트가 없고 신선하면 다음 도구의 '동작 전' 스냅샷으로 재사용해
     * 도구 1회당 전체 트리 스캔(captureVerificationElements)을 한 번은 통째로 줄인다.
     */
    private var cachedScreenSnapshot: PostActionVerification.Snapshot? = null
    private var cachedScreenSnapshotAtMs: Long = 0L

    /** v1.2.10 (code 73): 캐시 스냅샷을 만든 스캔의 UI 이벤트 세대(엄격 동치 비교용, Gemini Round 2 P0). */
    private var cachedScreenSnapshotPreGen: Long = -1L

    /** v1.2.10 (code 73): recheckSnapshotOnce 가 방금 읽은 스캔의 preGen(스캔 중 이벤트가 끼면 -1). */
    private var lastScanPreGen: Long = -1L

    /** v1.2.9-test (code 66): 같은 방향 스크롤 연속 무변화 횟수(목록 바닥 도달 힌트용). */
    private var lastScrollDirection: String = ""
    private var scrollUnchangedStreak: Int = 0

    /** v1.2.7-test (code 51): interrupted/toolCallCancellation 으로 취소된 call.id — 같은 id가 다시 와도 실행하지 않는다. */
    private val cancelledIds = LinkedHashSet<String>()

    /**
     * v1.2.9-test (code 65): 채팅(텍스트) 입력으로 시작된 턴인지.
     *  채팅은 전송 버튼을 누른 완성 문장이므로 IncompleteUtteranceGuard 650ms 보류를 건너뛴다
     *  ("인스타" 같은 단어 하나짜리 채팅 명령이 보류되지 않게).
     */
    private var chatTextTurn: Boolean = false

    /**
     * v1.2.9-test (code 65): call.id 별 toolResponse 1회 전송 불변식 — 타임아웃 워치독과 늦게 끝난 실제 응답이
     * 같은 id 로 두 번 나가지 않게 한다.
     */
    private val respondedIds = LinkedHashSet<String>()

    /** v1.2.9-test (code 65): BLOCKING 도구 응답 타임아웃 워치독 job (call.id → job). */
    private val responseWatchdogs = ConcurrentHashMap<String, Job>()

    /** v1.2.6: 실제로 OS 동작을 실행한 call.id 와, interrupted 로 응답이 폐기된 call.id. */
    private val startedIds = ConcurrentHashMap.newKeySet<String>()
    private val executedIds = ConcurrentHashMap.newKeySet<String>()
    private val staleResponseIds = ConcurrentHashMap.newKeySet<String>()

    /** 단조 시계(테스트·진단용으로 바꿀 수 있게 열어 둔다). */
    private val clock: () -> Long = { SystemClock.elapsedRealtime() }

    /** v1.2.6: 지금 실행 중이거나 대기 중인 도구가 있는지 (GoAway 안전 재연결 판정용). */
    fun isBusy(): Boolean = jobs.isNotEmpty()

    /** v1.2.6: 서비스가 새 사용자 발화/채팅을 받을 때 호출 — 턴 단위 중복 차단의 턴을 올린다. */
    fun onNewUserTurn(repeatAllowed: Boolean, userText: String = "", fromChat: Boolean = false, independent: Boolean = false) {
        // v1.2.9-test (code 65): 채팅 입력 턴이면 미완성 발화 보류를 건너뛴다.
        chatTextTurn = fromChat
        // v1.2.8-test (code 57): "계속해/다시말해봐/하던 거 다시 해/응 해" 같은 이어가기·재개 발화도
        //  이전 명령의 재실행을 허용한다(이전 턴의 의도·부작용 허용은 scopeGuard 가 통째로 상속).
        val resume = try {
            userText.isNotBlank() && !ActionScopeGuard.isPureAck(userText) && ActionScopeGuard.isContinuationRequest(userText)
        } catch (_: Throwable) {
            false
        }
        val allowRepeat = repeatAllowed || resume
        lastRepeatAllowed = allowRepeat
        deduplicator.newUserTurn(allowRepeat)
        // v1.2.9-test (code 64): 새 사용자 턴 — 미완성 발화 보류 한도 초기화 + 발화 활동 알림.
        try {
            incompleteUtterance.resetForNewTurn()
        } catch (_: Throwable) {
        }
        // v1.2.7-test (code 51): 새 사용자 턴의 전체 발화로 의도-범위 가드·예산·스톨을 초기화한다.
        try {
            // v1.2.10-test (code 77): independent=true(빠른 실행 칩)면 질문 답변·정정 후속으로 합치지 않고 독립 새 요청으로 연다.
            scopeGuard.onNewTurn(userText, allowRepeat, independent)
        } catch (_: Throwable) {
        }
        // v1.2.6 (code 47): 전혀 다른 새 요청이 오면 작업 체크리스트를 깔끔하게 리셋한다.
        val reset = try {
            checklist.onUserUtterance(userText)
        } catch (_: Throwable) {
            false
        }
        try {
            onContextChanged()
        } catch (_: Throwable) {
        }
        Log.i(TAG, "new user turn (id=${deduplicator.currentTurnId()}, repeatAllowed=$allowRepeat, independent=$independent, checklistReset=$reset)")
    }

    /**
     * v1.2.8-test (code 57): 재연결(새 세션) 때 setup 컨텍스트에 다시 붙일 목표.
     * v1.2.9-test (code 69): 이제 **실제로 진행 중인 작업(activeGoal)** 일 때만 돌려준다 — 완료·중단·취소·TTL 만료된
     * 이전 요청은 "" 이라 재연결 때 옛 목표(예: 이전 DM 상대)가 새 요청에 흘러들지 않는다.
     */
    fun currentGoalForContext(): String = try {
        scopeGuard.currentGoal()
    } catch (_: Throwable) {
        ""
    }

    /** v1.2.9-test (code 69): 진행 중 작업 상태 이름(EXECUTING/AWAITING_CLARIFY/AWAITING_CONFIRM). 없으면 "". */
    fun currentGoalStatusForContext(): String = try {
        scopeGuard.currentGoalStatus()
    } catch (_: Throwable) {
        ""
    }

    /** v1.2.8-test (code 57): 체크리스트의 현재(또는 다음) 남은 단계 라벨(없으면 빈 문자열). */
    fun currentStepForContext(): String = try {
        checklist.currentStepLabel()
    } catch (_: Throwable) {
        ""
    }

    /** v1.2.10 (code 73): 배치 체크리스트에 아직 끝나지 않은 단계가 남아 있는가(중간 멈춤 감지용). */
    fun hasRemainingChecklistWork(): Boolean = try {
        checklist.hasRemainingWork()
    } catch (_: Throwable) {
        false
    }

    /** v1.2.10 (code 73): 의도-범위 가드가 이번 턴의 행동 도구를 잠갔는가(예산·스톨·반복 차단) — 잠겼으면 넛지로 깨우지 않는다. */
    fun isActionLocked(): Boolean = try {
        scopeGuard.isLocked()
    } catch (_: Throwable) {
        false
    }

    /**
     * v1.2.9-test (code 69): 모델 턴이 정상 종료(turnComplete)되면 호출 — 진행 중 작업 수명주기를 닫는다.
     * 확인 질문·부작용 승인 대기 또는 배치 잔여 단계가 있으면 "진행 중"을 유지한다.
     */
    fun onModelTurnComplete(keepForPendingWork: Boolean = false) {
        val pendingChecklist = try {
            !checklist.isEmpty()
        } catch (_: Throwable) {
            false
        }
        try {
            // v1.2.9-test (code 71 Round 2 P1-2): 허위 완료 정정·예고-멈춤 넛지가 대기 중인 턴은
            //  턴 권한(스코프)을 보존해, 넛지 응답의 도구 호출이 범위 초기화로 오차단되지 않게 한다.
            scopeGuard.onTurnCompleted(keepForPendingWork = pendingChecklist || keepForPendingWork)
        } catch (_: Throwable) {
        }
        try {
            onContextChanged()
        } catch (_: Throwable) {
        }
    }

    /**
     * v1.2.9-test (code 69): 사용자 바지인으로 모델 응답이 중단됐을 때 호출 — 진행 중 작업을 INTERRUPTED 로 둔다(재연결 비주입).
     * v1.2.10-test (code 77, Gemini Round 1 RC-A8): [manual] = 수동 정지(배지 ■·필러 루프 중단),
     *  [modelAskedQuestion] = 그 턴의 모델 출력이 질문이었는가 — 질문 답변 도중 음성 바지인이면 질문 대기를 유지한다.
     */
    fun onModelInterrupted(manual: Boolean = false, modelAskedQuestion: Boolean = false) {
        try {
            scopeGuard.onInterrupted(answerable = modelAskedQuestion, manual = manual)
        } catch (_: Throwable) {
        }
        try {
            onContextChanged()
        } catch (_: Throwable) {
        }
    }

    /**
     * v1.2.10-test (code 76): 모델이 도구 없이 말로 질문하고 턴을 끝냈을 때 호출.
     *  - "사용자 답변 대기(AWAITING_CLARIFY)" 상태로 두어 넛지를 막고, 다음 발화가 원래 요청을 이어서 실행하는
     *    답변 턴("기본 카메라", "인스타", …)으로 열리게 한다.
     */
    fun onModelAskedQuestion() {
        try {
            scopeGuard.onModelAskedQuestion()
            onContextChanged()
        } catch (_: Throwable) {
        }
    }

    /**
     * v1.2.10-test (code 77): 현재 목표·맥락·확인 슬롯·체크리스트를 비운다(메인 화면 '맥락 초기화' 버튼).
     *  - SendAttemptGuard(12초 중복 전송 방어)는 절대 초기화하지 않는다(Gemini Round 1 프라이버시·안전 경계).
     *  - 진행 중 도구 job 취소는 서비스가 onManualBargeIn() 으로 먼저 처리한다.
     */
    fun resetContext(): Boolean {
        return try {
            scopeGuard.reset()
            try {
                checklist.reset()
            } catch (_: Throwable) {
            }
            try {
                resolverSnapshot = CorrectionReferenceResolver.Snapshot()
                lastUiFingerprint = null
            } catch (_: Throwable) {
            }
            onContextChanged()
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * v1.2.10-test (code 77, Gemini Round 2 P0 확인): 맥락 초기화용 일괄 취소.
     *  - 진행 중·전사 보류 중인 모든 도구 job 을 취소하고, 각 call id 마다 cancelled_by_user 응답을
     *    **정확히 1회** deliverToolResult(respondedIds 단일 응답 보장)로 보낸다 — 중복 응답 1007 단절·보류 미응답 교착 둘 다 없게.
     *  - SendAttemptGuard(12초 중복 전송 방어)는 건드리지 않는다.
     */
    fun cancelAllForContextReset(): Int {
        val pending = onManualBargeIn()
        var sent = 0
        val cancelledJson = JSONObject().apply {
            put("status", "cancelled_by_user")
            put("reason", "context_reset")
            put("ok", false)
            put("executed_now", false)
            put("not_done_yet", true)
        }
        for ((id, name) in pending) {
            try {
                deliverToolResult(id, name, cancelledJson)
                sent++
            } catch (_: Throwable) {
            }
        }
        return sent
    }

    /** v1.2.10-test (code 76): 세션 연결·재개 직후 — 턴 권한과 남은 배치를 닫는다(사용자 발화 없이 자발 호출 금지). */
    fun onSessionConnected() {
        try {
            scopeGuard.onSessionConnected()
        } catch (_: Throwable) {
        }
        try {
            checklist.reset()
        } catch (_: Throwable) {
        }
        try {
            onContextChanged()
        } catch (_: Throwable) {
        }
    }

    /** v1.2.10-test (code 76): 이번 턴이 동작 요청 턴인가(완료 클레임 가드·질문 판정의 발동 조건). */
    fun isActionRequestTurn(): Boolean = try {
        scopeGuard.isActionRequestTurn()
    } catch (_: Throwable) {
        false
    }

    fun handleToolCall(id: String, name: String, args: JSONObject) {
        // v1.2.7-test (code 51): interrupted / toolCallCancellation 으로 취소된 call.id 가 다시 와도 실행하지 않는다.
        val cleanId = id.trim()
        if (cleanId.isNotEmpty() && wasCancelled(cleanId)) {
            Log.i(TAG, "toolCall ignored (cancelled id replay): id=$id name=$name")
            return
        }
        // v1.2.5: 중복 판정은 큐에 넣기 전에 동기적으로 한다 — 같은 WebSocket 프레임/연속 프레임으로
        // 들어온 중복은 거의 같은 시각에 도착하므로, 실행이 Mutex 를 기다리는 동안에도 중복을 정확히 잡는다.
        val now = clock()
        val canonicalArgs = CommandDeduplicator.canonicalizeArgs(jsonObjectToMap(args))
        val stateToken = safeFrameRevision()
        // v1.2.7-test (code 52): 같은 라벨·모양의 다른 행 버튼을 같은 명령으로 오차단하지 않게 인스턴스 키를 붙인다.
        val instanceKey = dedupeInstanceKey(name, args)
        when (val decision = deduplicator.begin(id, name, canonicalArgs, now, stateToken, instanceKey)) {
            CommandDeduplicator.Decision.Execute -> {
                // v1.2.9-test (code 68): 전송 관련 하드 가드(중복 재입력·컴포저 보조 버튼 오클릭·깨진 STT 1회 확인) —
                //  모두 실행 전에 동기적으로 막고 합성 응답을 돌려준다(예산·타임아웃 시계 소모 없음).
                val gatedCanonical = CommandDeduplicator.canonicalToolName(name)
                val preBlock: JSONObject? = try {
                    preExecutionSendGate(gatedCanonical, args, now)
                } catch (_: Throwable) {
                    null
                }
                if (preBlock != null) {
                    Log.i(TAG, "toolCall pre-gated id=$id name=$name reason=${preBlock.optString("reason_code", "")}")
                    deduplicator.cancel(listOf(id))
                    deduplicator.rememberSuppressed(id, preBlock.toString(), now)
                    deliverToolResult(id, name, attachTaskProgress(preBlock, ToolStatus.SKIPPED))
                    try {
                        onToolFinished(name, "blocked · " + preBlock.optString("reason_code", ""))
                    } catch (_: Throwable) {
                    }
                    return
                }
                // v1.2.7-test (code 51): 의도-범위 가드·턴 행동 예산·무진전 스톨 — 실행 전에 검사한다.
                val intentArgs = ActionScopeGuard.ToolIntentArgs(
                    appName = args.optString("app_name", ""),
                    packageName = args.optString("package_name", ""),
                    submit = args.optBoolean("submit", false)
                )
                val scopeBlock = try {
                    scopeGuard.checkTool(CommandDeduplicator.canonicalToolName(name), intentArgs)
                } catch (_: Throwable) {
                    null
                }
                if (scopeBlock != null) {
                    // v1.2.10-test (code 76, Gemini Round 2 P1-1): 지연/부분 전사 레이스 — 최근 사용자 음성/전사 활동이 있고
                    //  아직 턴이 열리지 않았거나(TURN_CLOSED) 첫 전사 한 조각(NO_ACTION)만 온 상태면,
                    //  최대 [TRANSCRIPT_HOLD_MS] 동안 비동기로 전사 도착을 기다렸다가 다시 검사한다.
                    val shouldHold = try {
                        ActionScopeGuard.isActionTool(CommandDeduplicator.canonicalToolName(name)) &&
                            scopeGuard.shouldHoldForTranscript(scopeBlock.reasonCode)
                    } catch (_: Throwable) {
                        false
                    }
                    if (shouldHold) {
                        holdToolCallForTranscript(id, name, args, canonicalArgs, stateToken, instanceKey, intentArgs, scopeBlock)
                        return
                    }
                    Log.i(TAG, "toolCall scope-blocked id=$id name=$name reason=${scopeBlock.reasonCode}")
                    deduplicator.cancel(listOf(id))
                    val synth = scopeBlockedResponse(scopeBlock)
                    deduplicator.rememberSuppressed(id, synth.toString(), now)
                    deliverToolResult(id, name, attachTaskProgress(synth, ToolStatus.SKIPPED))
                    try {
                        onToolFinished(name, "blocked · " + scopeBlock.reasonCode)
                    } catch (_: Throwable) {
                    }
                    return
                }
                Log.i(TAG, "toolCall accepted id=$id name=$name turn=${deduplicator.currentTurnId()} state=$stateToken")
                val canonicalName = CommandDeduplicator.canonicalToolName(name)
                val turnId = deduplicator.currentTurnId()
                // v1.2.9-test (code 65): BLOCKING 도구 응답 타임아웃 워치독 무장 — 어떤 경로로도 응답이 안 가면(뮤텍스 대기·
                //  보류·화면 대기 정지 등) 서버가 영원히 기다리지 않게 시간 안에 timeout error toolResponse 를 보낸다.
                armResponseWatchdog(id, name, args)
                // v1.2.9-test (code 64): 문장이 접속어·연결어미로 끝난 직후(미완성 발화 의심)의 첫 행동 도구 호출은
                //  650ms 1회 보류한다. 그 사이 후속 음성 조각이 들어오면 실행하지 않고 보류·취소 응답을 돌려준다.
                //  v1.2.9-test (code 65): 채팅 입력 턴은 완성 문장이므로 보류하지 않는다.
                if (!chatTextTurn && ActionScopeGuard.isActionTool(canonicalName) &&
                    incompleteUtterance.shouldHold(turnId, scopeGuard.currentUtterance())
                ) {
                    Log.i(TAG, "toolCall held (incomplete utterance likely): id=$id name=$name turn=$turnId")
                    holdToolCall(id, name, args, canonicalArgs, stateToken, instanceKey, incompleteUtterance.generation())
                } else {
                    launchToolCall(id, name, args, canonicalArgs, stateToken, instanceKey)
                }
            }

            CommandDeduplicator.Decision.SkipInFlight -> {
                // 원래 요청이 끝나면 같은 id 로 응답하므로 이번 중복은 버린다.
                Log.i(TAG, "duplicate toolCall ignored (in-flight): id=$id name=$name")
            }

            is CommandDeduplicator.Decision.Replay -> {
                // 재연결(sessionResumption) 후 같은 call.id 가 다시 내려온 경우 — 다시 실행하지 않고 기존 응답을 재사용한다.
                // v1.2.6(code 44): 캐시 응답을 그대로 "방금 실행됨"으로 오해하지 않도록 executed_now=false·replayed 와
                // 새 next_step_hint 를 덮어쓴다. (실패 응답을 재전송한 경우 status=error 도 그대로 살아 있다)
                Log.i(TAG, "duplicate toolCall ignored (completed) — replaying cached response: id=$id name=$name")
                val rp = ToolResultPolicy.replay()
                val cached = try {
                    JSONObject(decision.response)
                } catch (_: Throwable) {
                    ok("이미 처리한 작업이에요")
                }
                cached.put("executed_now", rp.executedNow)
                cached.put("replayed", rp.replayed)
                cached.put("completed_action", false)
                cached.put("not_done_yet", true)
                cached.put("next_step_hint", rp.nextStepHint)
                onToolResult(id, name, attachTaskProgress(cached, ToolStatus.SKIPPED))
            }

            is CommandDeduplicator.Decision.SkipSameCommand -> {
                // 다른 call.id 로 같은 동작을 이미 실행한 뒤 다시 호출 — 실행하지 않고 합성 응답으로 모델을 진행시킨다.
                Log.i(
                    TAG,
                    "duplicate $name suppressed (reason=${decision.reason}, elapsed=${decision.elapsedMs}ms, window=${decision.windowMs}ms): id=$id"
                )
                val synth = duplicateSuppressed(name, decision)
                deduplicator.rememberSuppressed(id, synth.toString(), now)
                deliverToolResult(id, name, attachTaskProgress(synth, ToolStatus.SKIPPED))
            }
        }
    }

    /**
     * v1.2.9-test (code 68): 실행 전 전송 관련 하드 가드.
     *  ① input_text + 깨진 STT/내용 없는 발화 → 1회 확인 질문(입력 자체를 안 한다).
     *  ② input_text + 방금 이미 전송 시도한 같은 문구 → 중복 재입력 차단.
     *  ③ tap/tap_id/tap_text + 전송 직후 입력창이 접힌 뒤 같은 턴의 컴포저 보조 버튼(+, 카메라, 마이크…) → 오클릭 차단.
     */
    private fun preExecutionSendGate(tool: String, args: JSONObject, nowMs: Long): JSONObject? {
        val turnId = deduplicator.currentTurnId()
        when (tool) {
            "input_text" -> {
                val text = args.optString("text", "")
                if (text.isBlank()) return null
                val pkg = try {
                    SkyAccessibilityService.instance?.foregroundAppInfo()?.first.orEmpty()
                } catch (_: Throwable) {
                    ""
                }
                val blocked = sendGuard.blockerForRetype(text, pkg, turnId, nowMs, lastRepeatAllowed)
                if (blocked != null) return duplicateSendBlockedResponse(blocked)
                val decision = ClarificationPolicy.evaluateSendText(
                    scopeGuard.currentUtterance(), text, scopeGuard.isSendTextConfirmed(text)
                )
                if (decision.needsConfirm) {
                    scopeGuard.requestSendClarify(text, System.currentTimeMillis())
                    return clarifyNeededResponse(decision, text)
                }
                // v1.2.9-test (code 68.5): 새 문구 입력 → 이전 문구 전송 시도 잠금 해제(R3-03).
                sendGuard.onNewInputText(text, nowMs)
                return null
            }
            "tap", "tap_id", "tap_text" -> {
                // v1.2.10 (code 73): 최근 전송 시도가 없으면 재전송·컴포저 오클릭 하드 가드는 절대 발동하지 않는다.
                //  tap 좌표의 전체 트리 스캔(resolveTapTargetInfo)을 건너뛰어 클릭 지연을 줄인다(전송 흐름에서만 스캔).
                if (!sendGuard.hasRecentAttempt(nowMs)) return null
                // v1.2.9-test (code 68.4): 전송 버튼 재탭이면 재전송 가드, 아니면 컴포저 보조 버튼 오클릭 가드(R2-03).
                val info = resolveTapTargetInfo(tool, args) ?: return null
                val actionKind = info.optString("action_kind", "")
                val label = info.optString("label", "")
                val desc = info.optString("desc", "")
                val resId = info.optString("res_id", "")
                val iconHint = info.optString("icon_hint", "")
                val isSendTarget = actionKind == "send" || iconHint == "send" || UiReadPolicy.sendScore(label, desc) > 0
                if (isSendTarget) {
                    val pkg = try {
                        SkyAccessibilityService.instance?.foregroundAppInfo()?.first.orEmpty()
                    } catch (_: Throwable) {
                        ""
                    }
                    val prior = sendGuard.blockerForResendTap(turnId, pkg, nowMs, lastRepeatAllowed)
                    return if (prior != null) resendTapBlockedResponse(prior) else null
                }
                return composerMisclickBlock(tool, args, turnId, nowMs, info)
            }
            else -> return null
        }
    }

    private fun duplicateSendBlockedResponse(attempt: SendAttemptGuard.Attempt): JSONObject = JSONObject()
        .put("status", ToolStatus.SKIPPED)
        .put("ok", false)
        .put("action_performed", false)
        .put("executed_now", false)
        .put("completed_action", false)
        .put("not_done_yet", true)
        .put("retryable", false)
        .put("duplicate_suppressed", true)
        .put("duplicate_send_blocked", true)
        .put("prior_verified", attempt.sentVerified)
        .put("reason_code", "DUPLICATE_SEND_BLOCKED")
        .put("reason", SendAttemptGuard.REASON_DUPLICATE_SEND)
        .put("message", SendAttemptGuard.duplicateSendMessage(attempt))
        .put("next_step_hint", SendAttemptGuard.duplicateSendHint(attempt))

    /** v1.2.9-test (code 68.4): 전송 직후 같은 메시지의 전송 버튼을 다시 누르려는 탭 차단 응답. */
    private fun resendTapBlockedResponse(attempt: SendAttemptGuard.Attempt): JSONObject = JSONObject()
        .put("status", ToolStatus.SKIPPED)
        .put("ok", false)
        .put("action_performed", false)
        .put("executed_now", false)
        .put("completed_action", false)
        .put("not_done_yet", true)
        .put("retryable", false)
        .put("duplicate_suppressed", true)
        .put("duplicate_send_blocked", true)
        .put("resend_tap_blocked", true)
        .put("prior_verified", attempt.sentVerified)
        .put("reason_code", "DUPLICATE_SEND_BLOCKED")
        .put("reason", SendAttemptGuard.REASON_DUPLICATE_SEND)
        .put("message", SendAttemptGuard.resendTapMessage(attempt))
        .put("next_step_hint", SendAttemptGuard.resendTapHint(attempt))

    private fun clarifyNeededResponse(decision: ClarificationPolicy.SendDecision, text: String): JSONObject = JSONObject()
        .put("status", ToolStatus.SKIPPED)
        .put("ok", false)
        .put("action_performed", false)
        .put("executed_now", false)
        .put("completed_action", false)
        .put("not_done_yet", true)
        .put("retryable", true)
        .put("clarify_required", true)
        .put("clarify_reason", decision.reason)
        .put("clarify_text", text.take(60))
        .put("clarify_question", decision.questionKo)
        .put("reason_code", "CLARIFY_SEND_TEXT")
        .put("reason", "clarify_send_text")
        .put(
            "message",
            "발화가 정확하지 않아 글자를 입력하지 않았어요. 사용자에게 딱 한 번 짧게 확인하세요: \"${decision.questionKo}\""
        )
        .put("next_step_hint", ClarificationPolicy.clarifyNextStepHint(decision))
        .put("next_action_hint", decision.questionKo)

    /** tap·tap_id·tap_text 의 대상 라벨·res_id·icon_hint·action_kind 를 서비스에서 읽어 온다(오클릭 가드용). */
    private fun resolveTapTargetInfo(tool: String, args: JSONObject): JSONObject? = when (tool) {
        "tap_text" -> {
            val q = args.optString("text", "").trim()
            if (q.isEmpty()) null
            else JSONObject().put("label", q).put("desc", "").put("res_id", "").put("icon_hint", "").put("action_kind", "")
        }
        "tap_id" -> {
            val raw = args.opt("id") ?: args.opt("tap_id")
            val id = when (raw) {
                is Number -> raw.toInt()
                is String -> raw.trim().toIntOrNull() ?: -1
                else -> -1
            }
            if (id <= 0) null else SkyAccessibilityService.instance?.somTargetInfo(id)
        }
        "tap" -> {
            val nx = args.optDouble("x", Double.NaN)
            val ny = args.optDouble("y", Double.NaN)
            if (nx.isNaN() || ny.isNaN()) null
            else SkyAccessibilityService.instance?.targetInfoAtNormalized(nx.toFloat(), ny.toFloat())
        }
        else -> null
    }

    /**
     * v1.2.9-test (code 68): 방금 전송으로 입력창이 접힌 뒤(같은 사용자 턴) 전송 버튼이 사라진 자리의
     * 첨부·카메라·마이크·스티커·`+` 같은 컴포저 보조 버튼을 누르려는지 판정한다.
     */
    private fun composerMisclickBlock(
        tool: String,
        args: JSONObject,
        turnId: Long,
        nowMs: Long,
        info: JSONObject
    ): JSONObject? {
        // v1.2.10 (code 74): 전송 직후 오클릭 가드는 같은 앱(같은 패키지) 안에서만 — 다른 앱(카메라 셔터 등)은 차단하지 않는다.
        // foregroundAppInfo() 는 자기 패키지·기본 IME 패키지·시스템 UI(com.android.systemui/android)를 제외한 활성 앱 패키지만 돌려주고(그 외엔 null),
        // 기록(foreground_package)과 같은 출처다. null·공백이면 SendAttemptGuard 가 Fail-Closed(종전처럼 차단)로 처리한다.
        val pkg = try {
            SkyAccessibilityService.instance?.foregroundAppInfo()?.first.orEmpty()
        } catch (_: Throwable) {
            ""
        }
        val attempt = sendGuard.lastClearedAttemptSameTurn(turnId, nowMs, pkg) ?: return null
        val label = info.optString("label", "")
        val desc = info.optString("desc", "")
        val resId = info.optString("res_id", "")
        val iconHint = info.optString("icon_hint", "")
        if (!SendAttemptGuard.isComposerExtra(label, desc, resId, iconHint)) return null
        return JSONObject()
            .put("status", ToolStatus.SKIPPED)
            .put("ok", false)
            .put("action_performed", false)
            .put("executed_now", false)
            .put("completed_action", false)
            .put("not_done_yet", true)
            .put("retryable", false)
            .put("duplicate_suppressed", true)
            .put("send_just_completed", true)
            .put("blocked_target", label.take(60))
            .put("reason_code", "SEND_JUST_COMPLETED_COMPOSER_BUTTON")
            .put("reason", SendAttemptGuard.REASON_COMPOSER_AFTER_SEND)
            .put("message", SendAttemptGuard.composerAfterSendMessage(label))
            .put("next_step_hint", SendAttemptGuard.composerAfterSendHint(attempt))
    }

    /** v1.2.9-test (code 68): send_checked=true 응답을 중복 전송 가드에 기록한다. */
    private fun recordSendAttempt(response: JSONObject) {
        try {
            if (!response.optBoolean("send_checked", false)) return
            val status = response.optString("status", "")
            if (ToolStatus.normalize(status) == ToolStatus.TYPED_NOT_SENT) return
            var text = response.optString("send_text", "")
            if (text.isBlank()) text = response.optString("text", "")
            if (text.isBlank()) return
            val cleared = if (response.has("field_cleared")) response.optBoolean("field_cleared", false) else null
            val verified = response.optBoolean("sent_verified", false)
            val resendAllowed = response.optBoolean("resend_allowed", false) || (cleared == false && !verified)
            sendGuard.record(
                SendAttemptGuard.Attempt(
                    text = text,
                    packageName = response.optString("foreground_package", ""),
                    atMs = clock(),
                    fieldCleared = cleared,
                    sentVerified = verified,
                    resendAllowed = resendAllowed,
                    turnId = deduplicator.currentTurnId()
                )
            )
        } catch (_: Throwable) {
        }
    }

    private fun safeFrameRevision(): Long = try {
        frameRevisionProvider()
    } catch (_: Throwable) {
        -1L
    }

    /**
     * v1.2.7-test (code 52): 중복 판정 키에 붙일 대상 인스턴스 키.
     *  - tap_text: 마지막 ui_elements 스냅샷에서 그 라벨과 정확히 1개만 매칭되면 그 요소의 zone|row_context|위치.
     *              같은 라벨이 여러 개면 "" — tapText 모호 오류가 먼저 안내하고, 성공하기 전엔 중복 기록이 지워진다.
     *  - tap_id: 번호표 요소의 라벨·res_id·row_context·zone·중심 — 같은 id 라도 다른 행이면 키가 달라진다.
     *  - tap(x,y)·그 외: 인자에 위치가 이미 있으므로 "".
     */
    private fun dedupeInstanceKey(name: String, args: JSONObject): String {
        return try {
            val tool = CommandDeduplicator.canonicalToolName(name)
            val svc = SkyAccessibilityService.instance ?: return ""
            when (tool) {
                "tap_text" -> {
                    val text = args.optString("text", "").trim()
                    when {
                        text.isEmpty() -> ""
                        args.has("index") -> "idx=" + args.optInt("index", 0)
                        else -> "text=" + text + "#" + svc.snapshotInstanceKeyForText(text)
                    }
                }
                "tap_id" -> {
                    val raw = args.opt("id") ?: args.opt("tap_id")
                    val id = when (raw) {
                        is Number -> raw.toInt()
                        is String -> raw.trim().toIntOrNull() ?: -1
                        else -> -1
                    }
                    if (id <= 0) "" else "id=" + id + "#" + svc.somInstanceKey(id)
                }
                else -> ""
            }
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * v1.2.10-test (code 76, Gemini Round 2 P1-1): scope 차단이 지연/부분 전사 때문일 수 있을 때,
     * 메인·WS 스레드를 막지 않고 코루틴에서 최대 [TRANSCRIPT_HOLD_MS] 동안 턴이 열리기를 기다렸다가
     * 다시 검사한다. 열리면 정상 실행하고, 아니면 원래 차단 응답을 보낸다.
     */
    private fun holdToolCallForTranscript(
        id: String,
        name: String,
        args: JSONObject,
        canonicalArgs: String,
        stateToken: Long,
        instanceKey: String,
        intentArgs: ActionScopeGuard.ToolIntentArgs,
        initialBlock: ActionScopeGuard.Block
    ) {
        val canonical = CommandDeduplicator.canonicalToolName(name)
        val job = scope.launch {
            val deadline = SystemClock.uptimeMillis() + TRANSCRIPT_HOLD_MS
            var opened = false
            while (!opened && SystemClock.uptimeMillis() < deadline) {
                try {
                    delay(TRANSCRIPT_HOLD_POLL_MS)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                }
                opened = try {
                    scopeGuard.isTurnOpenForAction()
                } catch (_: Throwable) {
                    false
                }
            }
            if (opened) {
                val recheck = try {
                    scopeGuard.checkTool(canonical, intentArgs)
                } catch (_: Throwable) {
                    initialBlock
                }
                if (recheck == null) {
                    Log.i(TAG, "toolCall transcript-hold released id=$id name=$name (turn opened)")
                    if (!jobs.containsKey(id) || jobs[id] === coroutineContext[Job]) {
                        launchToolCall(id, name, args, canonicalArgs, stateToken, instanceKey)
                    }
                    return@launch
                }
                deliverScopeBlock(id, name, recheck, clock())
                return@launch
            }
            Log.i(TAG, "toolCall transcript-hold expired id=$id name=$name reason=${initialBlock.reasonCode}")
            deliverScopeBlock(id, name, initialBlock, clock())
        }
        if (id.isNotBlank()) {
            jobNames[id] = name
            jobs[id] = job
            job.invokeOnCompletion {
                if (jobs[id] === job) jobs.remove(id)
                if (jobNames[id] == name && jobs[id] == null) jobNames.remove(id)
            }
        }
    }

    private fun deliverScopeBlock(id: String, name: String, block: ActionScopeGuard.Block, nowMs: Long) {
        try {
            deduplicator.cancel(listOf(id))
            val synth = scopeBlockedResponse(block)
            deduplicator.rememberSuppressed(id, synth.toString(), nowMs)
            deliverToolResult(id, name, attachTaskProgress(synth, ToolStatus.SKIPPED))
            onToolFinished(name, "blocked · " + block.reasonCode)
        } catch (_: Throwable) {
        }
    }

    /** v1.2.10-test (code 76): 사용자 음성/전사 활동 신호 — 서비스 마이크·전사 경로가 호출한다. */
    fun noteUserSpeechActivity() {
        try {
            scopeGuard.noteUserSpeechActivity()
        } catch (_: Throwable) {
        }
    }

    private fun launchToolCall(id: String, name: String, args: JSONObject, canonicalArgs: String, stateToken: Long, instanceKey: String = "") {
        val commandKey = CommandDeduplicator.commandKey(name, canonicalArgs, stateToken, instanceKey)
        try {
            DiagnosticJournal.onToolCall(CommandDeduplicator.canonicalToolName(name), args)
        } catch (_: Throwable) {
        }
        val job = scope.launch {
            onToolStarted(name)
            val revBefore = safeFrameRevision()
            // v1.2.8 (code 46): 도구 총 소요 시간(tool_total_ms) 계측 시작.
            val toolStartAt = SystemClock.elapsedRealtime()
            val response = try {
                actionMutex.withLock {
                    if (id.isNotBlank() && staleResponseIds.contains(id)) {
                        throw CancellationException("tool call interrupted before execution")
                    }
                    if (id.isNotBlank()) startedIds.add(id)
                    // v1.2.8 (code 46): 이벤트 기반 안정화 판정의 기준 시각(액션 시작 전 uptimeMillis).
                    val actionEventBaseline = SystemClock.uptimeMillis()
                    // v1.2.9-test (code 66): 사후 검증용 동작 전 스냅샷(읽기 전용 — 번호표·탭 스냅샷 불변).
                    preActionSnapshot = capturePreActionSnapshot(name)
                    val actionStartAt = SystemClock.elapsedRealtime()
                    val result = execute(name, args)
                    val actionMs = SystemClock.elapsedRealtime() - actionStartAt
                    // v1.2.6: OS 동작이 실제로 실행됐음을 표시 — 이후 인터럽트/취소에서 중복 재실행을 막는다.
                    if (id.isNotBlank()) executedIds.add(id)
                    deduplicator.markExecuted(id)
                    // 화면 반영 대기 → 최신 프레임 전송 → toolResponse 순서를 보장한다.
                    postProcess(name, args, result, revBefore, actionMs, toolStartAt, actionEventBaseline)
                }
            } catch (ce: CancellationException) {
                // toolCallCancellation / interrupted — 응답하지 않고 취소 상태만 정리한다.
                deduplicator.cancel(listOf(id))
                startedIds.remove(id)
                executedIds.remove(id)
                staleResponseIds.remove(id)
                try {
                    onToolFinished(name, "cancelled")
                } catch (_: Throwable) {
                }
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "tool $name failed", t)
                error("도구 실행 중 오류: ${t.message ?: t.javaClass.simpleName}", retryable = true)
            }
            // v1.2.7-test (code 51): 결과를 의도-범위 트래커에 기록(실행 수·화면 변화·차단).
            try {
                noteScopeGuardResult(name, response)
            } catch (_: Throwable) {
            }
            // v1.2.9-test (code 68): 전송 시도(send_checked)를 중복 전송·오클릭 하드 가드에 기록.
            recordSendAttempt(response)
            // v1.2.5: 응답을 보내기 전에 완료 캐시에 저장해, 곧바로 같은 id 가 다시 와도 재실행 없이 같은 응답을 재사용한다.
            //  실패(status=error)면 같은 명령 기록을 지워 모델이 바로 재시도할 수 있게 한다.
            //  v1.2.6 (code 47): ToolStatus 호환 헬퍼로 판정한다(ok·typed_not_sent 만 실행 성공으로 기록).
            deduplicator.complete(id, response.toString(), clock(), ToolStatus.isExecSucceeded(response.optString("status", "")), commandKey)
            startedIds.remove(id)
            executedIds.remove(id)
            val stale = id.isNotBlank() && staleResponseIds.remove(id)
            if (stale) {
                // v1.2.6: 이미 실행된 뒤 인터럽트된 호출 — 서버는 이전 턴을 버렸으므로 stale toolResponse 를 보내지 않는다.
                Log.i(TAG, "stale toolResponse suppressed after interrupted: id=$id name=$name")
            } else {
                deliverToolResult(id, name, response)
            }
            onToolFinished(name, response.optString("status", "?") + " · " + response.optString("message", ""))
        }
        if (id.isNotBlank()) {
            jobNames[id] = name
            jobs[id] = job
            job.invokeOnCompletion {
                jobs.remove(id, job)
                jobNames.remove(id, name)
            }
        }
    }

    /**
     * v1.2.9-test (code 65): 한 call.id 에 toolResponse 를 정확히 1회만 보낸다(타임아웃 워치독·지연 응답 중복 방지).
     * 타임아웃 워치독이 먼저 응답하면 늦게 끝난 실제 응답은 조용히 버려진다.
     */
    private fun deliverToolResult(id: String, name: String, response: JSONObject) {
        val key = id.trim()
        if (key.isNotEmpty()) {
            val duplicate = synchronized(respondedIds) {
                if (respondedIds.contains(key)) {
                    true
                } else {
                    respondedIds.add(key)
                    while (respondedIds.size > MAX_TRACKED_RESPONSE_IDS) {
                        val it = respondedIds.iterator()
                        if (!it.hasNext()) break
                        it.next()
                        it.remove()
                    }
                    false
                }
            }
            if (duplicate) {
                Log.i(TAG, "duplicate toolResponse suppressed (already responded): id=$id name=$name")
                return
            }
            cancelResponseWatchdog(key)
        }
        try {
            DiagnosticJournal.onToolResult(CommandDeduplicator.canonicalToolName(name), response)
        } catch (_: Throwable) {
        }
        onToolResult(id, name, response)
    }

    private fun armResponseWatchdog(id: String, name: String, args: JSONObject) {
        val key = id.trim()
        if (key.isEmpty()) return
        val tool = CommandDeduplicator.canonicalToolName(name)
        val budgetMs = responseTimeoutMs(tool, args)
        val job = scope.launch {
            try {
                delay(budgetMs)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
            }
            val already = synchronized(respondedIds) { respondedIds.contains(key) }
            if (already) return@launch
            // BLOCKING 도구 호출에 응답이 시간 안에 안 가면 서버가 영원히 기다린다(stall).
            //  같은 call.id 로 timeout error toolResponse 를 보내 모델을 진행시키고, 늦게 끝난 실제 응답은 deliverToolResult 가 버린다.
            Log.w(TAG, "toolResponse timeout watchdog fired: id=$id name=$name budget=${budgetMs}ms")
            try {
                deduplicator.rememberSuppressed(id, timeoutResponse(budgetMs).toString(), clock())
            } catch (_: Throwable) {
            }
            try {
                onToolFinished(name, "timeout · ${budgetMs}ms")
            } catch (_: Throwable) {
            }
            val stuck = jobs.remove(key)
            jobNames.remove(key, name)
            try {
                stuck?.cancel(CancellationException("tool_response_timeout: $name"))
            } catch (_: Throwable) {
            }
            deliverToolResult(id, name, attachTaskProgress(timeoutResponse(budgetMs), ToolStatus.SKIPPED))
        }
        val prev = responseWatchdogs.put(key, job)
        prev?.cancel()
    }

    private fun cancelResponseWatchdog(id: String) {
        responseWatchdogs.remove(id)?.cancel()
    }

    /** v1.2.9-test (code 65): 도구별 응답 타임아웃 예산 — 정상 실행 중 오탐으로 timeout 응답이 나가지 않게 도구 특성을 반영한다. */
    private fun responseTimeoutMs(tool: String, args: JSONObject): Long = when (tool) {
        "open_app" -> 6_000L
        // v1.2.9-test (code 68): 전송 탭·제출은 말풍선 반영을 최대 1.2초 폴링하므로 예산을 넓힌다.
        "tap", "tap_id", "tap_text", "input_text" -> 6_000L
        "wait" -> {
            val ms = args.optLong("duration_ms", 800L).coerceIn(0L, 5_000L)
            ms + 3_000L
        }
        "wait_for_text" -> args.optLong("timeout_ms", 1_500L).coerceIn(0L, 8_000L) + 3_000L
        "execute_actions" -> 15_000L
        else -> 4_000L
    }

    /** v1.2.9-test (code 65): 응답 타임아웃 시 모델에게 돌려주는 합성 응답. */
    private fun timeoutResponse(budgetMs: Long): JSONObject = JSONObject()
        .put("status", ToolStatus.ERROR)
        .put("ok", false)
        .put("action_performed", false)
        .put("executed_now", false)
        .put("completed_action", false)
        .put("not_done_yet", true)
        .put("retryable", true)
        .put("reason", "timeout")
        .put("reason_code", "TOOL_RESPONSE_TIMEOUT")
        .put("timeout_ms", budgetMs)
        .put("message", "도구 응답이 ${budgetMs}ms 안에 오지 않아 이번 호출은 확인하지 못했어요.")
        .put("next_step_hint", "아직 실행 여부를 확인하지 못했어요. 같은 동작을 다시 시도하거나 사용자에게 상황을 짧게 알려 주세요.")

    /** v1.2.7-test (code 51): 같은 턴 자막이 누적될 때마다 전체 발화로 의도-범위 프로파일을 갱신한다. */
    fun onUserUtterance(userText: String) {
        // v1.2.9-test (code 64): 같은 발화가 더 이어지고 있다 — 보류 중이던 도구 호출을 취소하게 만든다.
        try {
            incompleteUtterance.noteSpeechActivity()
        } catch (_: Throwable) {
        }
        try {
            scopeGuard.onUtterance(userText)
        } catch (_: Throwable) {
        }
        try {
            onContextChanged()
        } catch (_: Throwable) {
        }
    }

    /** v1.2.10-test (code 77): 목표·맥락 카드용 — 현재 목표 텍스트(진행 중이 아니어도 최근 완료·백업 포함은 비공개). */
    fun contextSummary(): String = try {
        val (goal, code) = scopeGuard.contextGoal()
        if (goal.isBlank()) "" else "$goal|$code"
    } catch (_: Throwable) {
        ""
    }

    /**
     * v1.2.9-test (code 64): 문장이 이어질 가능성이 높을 때 행동 도구 호출을 [IncompleteUtteranceGuard.holdMs] 동안
     * 보류한다. 그 사이 새 음성 전사가 들어오면 실행하지 않고 `held_cancelled` 응답을 돌려준다.
     */
    private fun holdToolCall(
        id: String,
        name: String,
        args: JSONObject,
        canonicalArgs: String,
        stateToken: Long,
        instanceKey: String,
        generationAtStart: Long
    ) {
        val job = scope.launch {
            try {
                delay(incompleteUtterance.holdMs())
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
            }
            if (incompleteUtterance.generation() != generationAtStart) {
                val synth = heldCancelledResponse()
                val now = clock()
                try {
                    deduplicator.cancel(listOf(id))
                    if (id.isNotBlank()) deduplicator.rememberSuppressed(id, synth.toString(), now)
                } catch (_: Throwable) {
                }
                try {
                    onToolFinished(name, "held_cancelled")
                } catch (_: Throwable) {
                }
                deliverToolResult(id, name, attachTaskProgress(synth, ToolStatus.SKIPPED))
                return@launch
            }
            if (!jobs.containsKey(id) || jobs[id] === coroutineContext[Job]) {
                launchToolCall(id, name, args, canonicalArgs, stateToken, instanceKey)
            }
        }
        if (id.isNotBlank()) {
            jobNames[id] = name
            jobs[id] = job
            job.invokeOnCompletion {
                if (jobs[id] === job) jobs.remove(id)
                if (jobNames[id] == name && jobs[id] == null) jobNames.remove(id)
            }
        }
    }

    /** v1.2.9-test (code 64): 미완성 발화 보류로 실행되지 않았을 때의 응답. */
    private fun heldCancelledResponse(): JSONObject = JSONObject()
        .put("status", ToolStatus.SKIPPED)
        .put("ok", false)
        .put("action_performed", false)
        .put("executed_now", false)
        .put("completed_action", false)
        .put("not_done_yet", true)
        .put("retryable", true)
        .put("hold_reason", "incomplete_utterance_likely")
        .put("reason_code", "INCOMPLETE_UTTERANCE")
        .put("reason", "incomplete_utterance_likely")
        .put("message", "사용자가 말을 이어 가고 있어(문장이 끝나지 않은 듯) 실행을 잠시 보류했어요. 이번 호출은 실행되지 않았습니다.")
        .put(
            "next_step_hint",
            "The user's last sentence looked unfinished (it ended with a connective) and they kept speaking, " +
                "so this call did NOT run. Wait for their complete request / the latest transcription, check the fresh screen, " +
                "then act on the full instruction. Do not report anything as done."
        )

    fun cancel(ids: List<String>) {
        rememberCancelled(ids)
        deduplicator.cancel(ids)
        for (id in ids) {
            staleResponseIds.remove(id)
            startedIds.remove(id)
            executedIds.remove(id)
            jobs.remove(id)?.cancel()
            // v1.2.9-test (code 65): 취소된 호출의 타임아웃 워치독도 정리한다.
            cancelResponseWatchdog(id.trim())
        }
    }

    /**
     * v1.2.6: serverContent.interrupted=true — 아직 실행 전인 대기 도구는 취소하고,
     * 실행을 시작한 도구는 끝나더라도 stale toolResponse 를 보내지 않게 표시한다.
     *
     * v1.2.8-test (code 61): 묶음 실행(execute_actions)·대기(wait/wait_for_text)는 이미 시작했더라도
     * job 을 실제로 취소해 남은 스텝이 계속 실행되지 않게 한다(Stale barge-in 제거).
     * 단발 제스처는 기존처럼 원자적으로 끝나게 두고 응답만 폐기(stale)한다.
     * @return 이번 인터럽트로 실제로 취소(cancel)된 작업이 하나 이상 있었는지.
     */
    fun onInterrupted(): Boolean {
        var cancelledAny = false
        // v1.2.8-test (code 62): 바지인/정지 시 draw-in 중이던 잉크 획은 150ms 페이드로 정리(완성된 그림은 유지).
        try {
            SkyForegroundService.instance?.cancelInkDrawIn()
        } catch (_: Throwable) {
        }
        try {
            rememberCancelled(jobs.keys.toList())
        } catch (_: Throwable) {
        }
        for ((id, job) in jobs) {
            val toolName = jobNames[id].orEmpty()
            if (startedIds.contains(id)) {
                // 이미 OS 동작을 시작했으면 중복 재실행을 막기 위해 명령 기록을 남기고 응답만 폐기한다.
                staleResponseIds.add(id)
                if (ToolCancelPolicy.shouldCancelOnBargeIn(toolName)) {
                    // 남은 스텝을 즉시 멈춘다 — 응답은 stale 이므로 보내지 않는다.
                    deduplicator.cancel(listOf(id))
                    job.cancel(CancellationException("barge_in: $toolName"))
                    cancelledAny = true
                }
            } else {
                deduplicator.cancel(listOf(id))
                staleResponseIds.add(id)
                job.cancel(CancellationException("barge_in"))
                cancelledAny = true
            }
        }
        return cancelledAny
    }

    /**
     * v1.2.8-test (code 61): 배지 정지 버튼·수동 바지인 전용 취소.
     *  - 서버는 이 정지를 모르므로, BLOCKING 함수 호출 모드에서 서버가 toolResponse 를 영원히 기다리지 않게
     *    이번에 취소한 모든 호출 id/name 을 돌려준다 → 서비스가 즉시 cancelled_by_user 응답을 보낸다.
     *  - 응답은 stale 로도 표시해 잔향으로 돌아오는 원래 응답은 폐기한다.
     */
    fun onManualBargeIn(): List<Pair<String, String>> {
        val pending = ArrayList<Pair<String, String>>()
        try {
            rememberCancelled(jobs.keys.toList())
        } catch (_: Throwable) {
        }
        for ((id, job) in jobs) {
            val name = jobNames[id].orEmpty()
            if (id.isNotBlank()) {
                staleResponseIds.add(id)
                pending.add(id to name)
                deduplicator.cancel(listOf(id))
                cancelResponseWatchdog(id)
            }
            job.cancel(CancellationException("manual_barge_in: $name"))
        }
        return pending
    }

    /** v1.2.5: 중복 명령을 건너뛰었을 때 모델에게 돌려주는 합성 응답. (v1.2.6 code 44: executed_now=false 등 미완료 표시) */
    private fun duplicateSuppressed(name: String, decision: CommandDeduplicator.Decision.SkipSameCommand): JSONObject {
        val s = ToolResultPolicy.suppressed(decision.reason, decision.windowMs, decision.elapsedMs)
        return JSONObject()
            .put("status", s.status)
            .put("ok", s.ok)
            .put("action_performed", false)
            .put("executed_now", s.executedNow)
            .put("completed_action", s.completedAction)
            .put("not_done_yet", s.notDoneYet)
            .put("duplicate_suppressed", s.duplicateSuppressed)
            .put("already_executed", s.alreadyExecuted)
            .put("reason", s.reason)
            .put("window_ms", s.windowMs)
            .put("elapsed_ms", s.elapsedMs)
            .put("retryable", false)
            .put("announce", false)
            .put("message", s.message)
            .put("instruction", s.instruction)
            .put("next_step_hint", s.nextStepHint)
    }

    /** JSONObject 를 순수 Kotlin Map/List 값으로 바꿔 인자 정규화 키를 만든다. */
    private fun jsonObjectToMap(json: JSONObject): Map<String, Any?> {
        val out = HashMap<String, Any?>(json.length())
        for (key in json.keys()) out[key] = jsonValueToPlain(json.opt(key))
        return out
    }

    private fun jsonValueToPlain(v: Any?): Any? = when (v) {
        null, JSONObject.NULL -> null
        is JSONObject -> jsonObjectToMap(v)
        is JSONArray -> (0 until v.length()).map { jsonValueToPlain(v.opt(it)) }
        is Number, is Boolean, is String -> v
        else -> v.toString()
    }

    fun shutdown() {
        jobs.clear()
        startedIds.clear()
        executedIds.clear()
        staleResponseIds.clear()
        try {
            sendGuard.clear()
        } catch (_: Throwable) {
        }
        for (w in responseWatchdogs.values) {
            try {
                w.cancel()
            } catch (_: Throwable) {
            }
        }
        responseWatchdogs.clear()
        synchronized(respondedIds) { respondedIds.clear() }
        chatTextTurn = false
        try {
            scopeGuard.reset()
        } catch (_: Throwable) {
        }
        synchronized(cancelledIds) { cancelledIds.clear() }
        scope.cancel()
    }

    private fun rememberCancelled(ids: Collection<String>) {
        synchronized(cancelledIds) {
            for (raw in ids) {
                val id = raw.trim()
                if (id.isEmpty()) continue
                cancelledIds.remove(id)
                cancelledIds.add(id)
                while (cancelledIds.size > ActionScopeGuard.MAX_CANCELLED_IDS) {
                    val it = cancelledIds.iterator()
                    if (!it.hasNext()) break
                    it.next()
                    it.remove()
                }
            }
        }
    }

    private fun wasCancelled(id: String): Boolean = synchronized(cancelledIds) { cancelledIds.contains(id) }

    /** v1.2.7-test (code 51): 범위 가드 차단 응답(모델이 우회하지 못하게 stop_turn·reason_code를 담는다). */
    private fun scopeBlockedResponse(b: ActionScopeGuard.Block): JSONObject {
        val o = JSONObject()
            .put("status", ToolStatus.ERROR)
            .put("ok", false)
            .put("action_performed", false)
            .put("executed_now", false)
            .put("completed_action", false)
            .put("not_done_yet", true)
            .put("retryable", false)
            .put("retry_allowed", !b.stopTurn)
            .put("scope_blocked", true)
            .put("blocked", true)
            .put("stop_turn", b.stopTurn)
            .put("reason_code", b.reasonCode)
            .put("reason", b.reasonCode.lowercase())
            .put("next_action", b.nextAction)
            .put("message", b.message)
            .put("next_step_hint", b.nextStepHint)
            .put("hint", if (b.reasonCode == ActionScopeGuard.REASON_SIDE_EFFECT) {
                "부작용 확인이 필요해 막았어요. 짧게 한 번만 \"진행할까요?\"라고 묻고, 사용자가 긍정하면 같은 도구를 바로 다시 실행하세요. 다른 버튼이나 스와이프로 우회하지 마세요."
            } else {
                "멈추고 최신 화면 기준으로 요청한 일만 이어서 하거나, 안 되면 한 줄로 짧게 보고하세요. 되묻지 마세요."
            })
        if (b.blockedTarget.isNotBlank()) o.put("blocked_target", b.blockedTarget.take(60))
        if (b.category.isNotBlank()) o.put("category", b.category)
        return o
    }

    /** v1.2.7-test (code 51): 도구 결과를 의도-범위 트래커에 기록한다. */
    private fun noteScopeGuardResult(name: String, response: JSONObject) {
        val tool = CommandDeduplicator.canonicalToolName(name)
        if (response.optBoolean("scope_blocked", false)) {
            // execute_actions 스텝의 차단은 루프 안에서 이미 기록했다(중복 카운트 방지).
            if (tool != "execute_actions") {
                // v1.2.9-test (code 64): 확인 대기 슬롯을 위해 카테고리·대상도 넘긴다.
                scopeGuard.noteBlocked(
                    response.optString("reason_code", ""),
                    response.optBoolean("stop_turn", false),
                    response.optString("category", ""),
                    response.optString("blocked_target", "")
                )
            }
            return
        }
        val changed = response.optBoolean("screen_changed", false)
        if (!ActionScopeGuard.isActionTool(tool)) {
            scopeGuard.noteReadOnlyResult(changed)
            return
        }
        if (tool == "execute_actions") return
        val status = response.optString("status", "")
        val executed = response.optBoolean("executed_now", false) &&
            !response.optBoolean("duplicate_suppressed", false) &&
            ToolStatus.isExecSucceeded(status)
        // v1.2.8-test (code 62): 화면에 잉크를 그리는 도구는 앱 화면을 바꾸지 않는 것이 정상이다.
        //  (code 51 무진전 스톨 잠금이 그림 두 번 그린 뒤 턴을 잠그던 오회귀 방지)
        val overlayArt = tool == "draw_path" || tool == "draw_shape"
        scopeGuard.noteExecuted(executed, changed || overlayArt)
    }

    private suspend fun execute(name: String, args: JSONObject): JSONObject {
        // v1.0.7: 화면 하이라이트 표시는 오버레이 창만 쓰므로 접근성 서비스가 없어도 동작한다.
        when (name) {
            "highlight_screen", "highlight", "show_highlight" -> return handleHighlight(args)
            "clear_highlights", "clear_highlight", "clear_drawings", "clear_ink" -> {
                // v1.2.8-test (code 62): 하이라이트와 함께 draw_path/draw_shape 로 그린 잉크도 지운다.
                val cleared = try {
                    SkyForegroundService.instance?.clearHighlights() ?: false
                } catch (_: Throwable) {
                    false
                }
                return if (cleared) ok("화면에 표시 중인 하이라이트와 그린 그림을 모두 지웠어요")
                else error("하이라이트와 그림을 지울 수 없어요. 세션이 실행 중인지 확인해 주세요", retryable = false)
            }
            // v1.1.4: 영구 메모리 도구 — 접근성 서비스 없이도 동작한다.
            "remember_memory", "remember", "save_memory" -> return handleRememberMemory(args)
            "forget_memory", "forget", "delete_memory" -> return handleForgetMemory(args)
            // v1.2.8 (code 46): 묶음 실행(fail-fast) — 스텝마다 execute() 가 필요한 서비스를 스스로 확인한다.
            "execute_actions", "execute_action_batch" -> return handleExecuteActions(args)
        }

        val service = SkyAccessibilityService.instance
            ?: return error(
                "접근성 서비스가 꺼져 있어요. 설정 > 접근성에서 'Sky Agent 화면 제어'를 켜 주세요",
                retryable = true
            )

        return when (name) {
            "open_app" -> service.openApp(
                appName = args.optString("app_name", ""),
                packageName = args.optString("package_name", "")
            )

            "tap" -> {
                val nx = args.optDouble("x", Double.NaN)
                val ny = args.optDouble("y", Double.NaN)
                if (nx.isNaN() || ny.isNaN()) {
                    error("tap에는 x, y(0~1000 정규화 좌표)가 필요해요. 예: 화면 정중앙은 x=500, y=500", retryable = true)
                } else {
                    // 0~1000 정규화 좌표 → 서비스에서 실제 화면 픽셀로 변환·clamp 후 탭
                    // v1.2.7-test (code 50): force=true 면 빈 여백+근접 버튼 확인(tap_needs_confirm)을 건너뛰고 그대로 탭한다.
                    service.tapNormalized(
                        nx.toFloat(), ny.toFloat(),
                        force = args.optBoolean("force", false),
                        scopeProfile = scopeGuard.currentProfile()
                    )
                }
            }

            "tap_text", "click_text" -> {
                val text = args.optString("text", "")
                if (text.isBlank()) error("tap_text에는 text가 필요해요", retryable = false)
                else service.tapText(
                    text,
                    // v1.2.7-test (code 52): index 를 지정하지 않으면 -1 — 동일 라벨 버튼이 여럿일 때 ambiguity 검사를 거친다.
                    if (args.has("index")) args.optInt("index", 0) else -1,
                    scopeProfile = scopeGuard.currentProfile()
                )
            }

            // v1.2.8 (code 46): Set-of-Mark 번호표(tap_id)로 최신 ui_elements 의 요소를 즉시 누른다.
            //  없는 번호이거나 만료된 id 는 ok=false, executed_now=false 로 명확히 돌려준다.
            "tap_id" -> {
                val rawId = args.opt("id") ?: args.opt("tap_id")
                val tapId = when (rawId) {
                    is Number -> rawId.toInt()
                    is String -> rawId.trim().toIntOrNull() ?: -1
                    else -> -1
                }
                if (tapId <= 0) {
                    error("tap_id에는 최신 ui_elements의 tap_id(1 이상 정수)가 필요해요. 예: tap_id(id=3)", retryable = true)
                } else {
                    service.tapById(tapId, scopeProfile = scopeGuard.currentProfile())
                }
            }

            "swipe" -> {
                val x1 = args.optDouble("x1", Double.NaN)
                val y1 = args.optDouble("y1", Double.NaN)
                val x2 = args.optDouble("x2", Double.NaN)
                val y2 = args.optDouble("y2", Double.NaN)
                if (x1.isNaN() || y1.isNaN() || x2.isNaN() || y2.isNaN()) {
                    error("swipe에는 x1, y1, x2, y2(0~1000 정규화 좌표)가 필요해요", retryable = true)
                } else {
                    // v1.2.4: 안전 영역 안으로 clamp. allow_edge=true일 때만 화면 가장자리에서 시작하는 의도적 제스처 허용
                    service.swipeNormalized(
                        x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(),
                        args.optLong("duration_ms", 300L),
                        args.optBoolean("allow_edge", false)
                    )
                }
            }

            // v1.2.4: 스크롤 전용 — 시스템 제스처 안전 밴드(세로 24~76%, 가로 14~86%)에서 한 번 스크롤
            "scroll" -> {
                val direction = args.optString("direction", "")
                if (direction.isBlank()) {
                    error("scroll에는 direction(\"down\"|\"up\"|\"left\"|\"right\")이 필요해요", retryable = true)
                } else {
                    service.scrollNormalized(direction, args.optLong("duration_ms", 300L))
                }
            }

            // v1.2.2: 자유 그리기 — 대각선·자유 곡선·닫힌 윤곽선·다중 획(draw_path) / 도형 윤곽선(draw_shape)
            "draw_path", "draw_paths", "draw", "free_draw", "draw_strokes" -> service.drawPathNormalized(args)

            "draw_shape", "draw_shape_outline" -> service.drawShapeNormalized(args)

            "input_text", "type_text" -> service.inputText(
                text = args.optString("text", ""),
                submit = args.optBoolean("submit", false)
            )

            "press_back", "back" -> if (service.performBack()) ok("뒤로 갔어요") else error("뒤로 가기에 실패했어요", retryable = true)

            "press_home", "home" -> if (service.performHome()) ok("홈으로 이동했어요") else error("홈 이동에 실패했어요", retryable = true)

            "wait" -> {
                val ms = args.optLong("duration_ms", 800L).coerceIn(100L, 5000L)
                ok("${ms}ms 기다렸어요")
            }

            // v1.2.8-test (code 59) #12: 로컬 조건 대기 스텝 — 화면에 그 글자가 나타날 때까지 기다린다.
            "wait_for_text" -> {
                val text = args.optString("text", "").ifBlank { args.optString("query", "") }
                if (text.isBlank()) error("wait_for_text에는 text가 필요해요", retryable = true)
                else service.waitForText(text, args.optLong("timeout_ms", 1500L))
            }

            "get_ui_tree" -> service.getUiTree(args.optInt("max_nodes", 100))

            // v1.0.6: 누를 수 있는 버튼·입력창의 정확한 0~1000 정규화 중심 좌표 목록
            // v1.2.6(code 44): 기본 24 → 30개 (입력창 → 전송 버튼 → 버튼 → 글자 순)
            "get_screen_elements" -> service.dumpUiElements(args.optInt("max_elements", 30))

            else -> error("알 수 없는 도구예요: $name", retryable = false)
        }
    }

    /** v1.1.4: AI가 대화 중 장기 기억을 스스로 저장한다. (remember_memory) */
    private fun handleRememberMemory(args: JSONObject): JSONObject {
        val content = args.optString("content", "")
            .ifBlank { args.optString("text", "") }
            .ifBlank { args.optString("fact", "") }
            .ifBlank { args.optString("memory", "") }
            .trim()
        if (content.isBlank()) {
            return error("remember_memory에는 content(기억할 내용)가 필요해요", retryable = true)
        }
        val store = try {
            AgentMemoryStore.get(SkyAgentApp.instance)
        } catch (t: Throwable) {
            Log.w(TAG, "remember_memory store unavailable", t)
            return error("메모리 저장소를 열지 못했어요", retryable = false)
        }
        val saved = store.rememberFact(content)
            ?: return error("메모리가 꺼져 있어 저장하지 못했어요. 설정에서 '영구 메모리'를 켜 주세요.", retryable = false)
        return ok("기억해 뒀어요: ${saved.content.take(80)}")
            .put("memory", saved.content)
            .put("total_count", store.totalCount())
    }

    /** v1.1.4: AI가 대화 중 장기 기억·최근 작업 기록을 지운다. (forget_memory) */
    private fun handleForgetMemory(args: JSONObject): JSONObject {
        val query = args.optString("query", "")
            .ifBlank { args.optString("content", "") }
            .ifBlank { args.optString("text", "") }
            .ifBlank { args.optString("keyword", "") }
            .trim()
        if (query.isBlank()) {
            return error("forget_memory에는 query(찾을 내용)가 필요해요", retryable = true)
        }
        val removed = try {
            AgentMemoryStore.get(SkyAgentApp.instance).forget(query)
        } catch (t: Throwable) {
            Log.w(TAG, "forget_memory failed", t)
            0
        }
        return if (removed > 0) {
            ok("'$query' 관련 기억 ${removed}건을 지웠어요").put("removed", removed)
        } else {
            ok("'$query'와 일치하는 기억을 찾지 못했어요").put("removed", 0)
        }
    }

    /**
     * v1.0.10: highlight_screen — 화면의 특정 버튼·위치·항목을 누르지 않고 빛나는 도형으로 표시한다.
     *  - shape: "circle"(동그라미/타원 링) · "box"(둥근 박스) · "underline"(밑줄 바) · "dot"(작은 포인터 점)
     *  - (x, y)는 항상 표시 도형의 중심(0~1000 정규화). width·height 는 0~1000 정규화 크기 그대로 반영한다.
     *    · ui_elements의 center [x, y]와 w·h를 그대로 넣으면 요소에 딱 맞는다.
     *    · circle·dot 은 하나만 주면 화면 픽셀 기준 정원(세로로 늘어나지 않음), 둘 다 주면 타원/박스 크기.
     *  - clear_previous(기본 false): 기존 표시를 유지한 채 최대 6개까지 동시에 쌓는다. true 면 기존 표시를 모두 지우고 새로 표시.
     *  - 좌표는 tap·swipe 와 같은 0~1000 정규화 좌표. duration_ms 후 자동 사라짐(기본 5초, 최대 15초).
     */
    private fun handleHighlight(args: JSONObject): JSONObject {
        val svc = SkyForegroundService.instance
            ?: return error("세션이 실행 중이 아니어서 화면에 표시할 수 없어요", retryable = false)
        val nx = args.optDouble("x", Double.NaN)
        val ny = args.optDouble("y", Double.NaN)
        if (nx.isNaN() || ny.isNaN()) {
            return error(
                "highlight_screen에는 x, y(0~1000 정규화 좌표)가 필요해요. 예: 화면 정중앙은 x=500, y=500",
                retryable = true
            )
        }
        // v1.0.10: 세밀한 크기 지정 — 0보다 큰 값이면 그대로 반영한다. (화면 px 변환·모양별 정원/타원·최소 8dp 보장은 OverlayController)
        val widthNorm = args.optDouble("width", Double.NaN)
            .takeIf { !it.isNaN() && it > 0.0 }?.toFloat()?.coerceIn(0.5f, 1000f)
        val heightNorm = args.optDouble("height", Double.NaN)
            .takeIf { !it.isNaN() && it > 0.0 }?.toFloat()?.coerceIn(0.5f, 1000f)
        val shape = canonicalHighlightShape(args.optString("shape", "circle"))
        val label = args.optString("label", "").trim().take(24)
        val durationMs = args.optLong("duration_ms", 5000L).coerceIn(300L, 15000L)
        val clearPrevious = args.optBoolean("clear_previous", false)
        val x = nx.toFloat().coerceIn(0f, 1000f)
        val y = ny.toFloat().coerceIn(0f, 1000f)
        val shown = try {
            svc.showHighlight(x, y, widthNorm, heightNorm, shape, label, durationMs, clearPrevious)
        } catch (t: Throwable) {
            Log.w(TAG, "showHighlight failed", t)
            false
        }
        if (!shown) {
            return error("화면에 표시하지 못했어요. 세션이 실행 중인지 확인해 주세요", retryable = false)
        }
        val keepNote = if (clearPrevious) "기존 표시는 지우고 새로 표시했어요."
            else "기존 표시는 유지되며, 최대 6개까지 동시에 표시할 수 있어요."
        val result = ok(
            "화면 ($nx, $ny) 위치를 중심으로 ${shape} 하이라이트를 ${durationMs}ms 동안 표시했어요. $keepNote"
        )
            .put("x", x.toInt())
            .put("y", y.toInt())
            .put("shape", shape)
            .put("label", label)
            .put("duration_ms", durationMs)
            .put("clear_previous", clearPrevious)
            .put("hint", "사라질 때까지 기다리지 말고 바로 사용자에게 어디를 표시했는지 짧게 말해 주세요. 크기를 다시 조절할 필요가 없으면 ui_elements의 center [x, y]와 w·h를 그대로 width·height에 넣으세요. 더 표시할 곳이 있으면 clear_previous=false로 highlight_screen을 연달아 호출하세요. 모두 지우려면 clear_highlights를 쓰세요.")
        if (widthNorm != null) result.put("width", widthNorm.toInt())
        if (heightNorm != null) result.put("height", heightNorm.toInt())
        return result
    }

    /** highlight_screen 의 shape 문자열을 circle·box·underline·dot 중 하나로 정규화한다. */
    private fun canonicalHighlightShape(raw: String): String = when (raw.trim().lowercase()) {
        "box", "rect", "rectangle", "square" -> "box"
        "underline", "line", "bar" -> "underline"
        "dot", "point", "pointer" -> "dot"
        "circle", "ring", "oval", "ellipse" -> "circle"
        else -> "circle"
    }

    /**
     * v1.2.8 (code 46): 화면이 자리를 잡을 때까지 기다리고 실제 대기 시간(ms)을 돌려준다.
     *  1) 이벤트 기반(우선): 액션 시작([eventBaselineUptime]) 이후 접근성 UI 이벤트가 들어오고
     *     [ScreenSettlePolicy.EVENT_QUIET_MS](150ms) 동안 추가 변화가 없으면 즉시 종료한다.
     *  2) 이벤트가 전혀 오지 않는 앱(게임·캔버스 등): v1.2.7 의 revision 폴백 — 최소 대기 뒤
     *     probeScreen() 으로 1장 캡처하고 [ScreenSettlePolicy.POLL_MS](200ms) 간격으로 revision 을
     *     지켜보다 연속 [ScreenSettlePolicy.STABLE_CHECKS]회 변하지 않으면 종료, 최대 maxMs 에서 그대로 진행.
     *  3) wait 도구는 지정 시간 그대로 쉰다(추가 안정화 없음).
     */
    private suspend fun awaitScreenSettle(name: String, args: JSONObject, eventBaselineUptime: Long): Long {
        val spec = ScreenSettlePolicy.specFor(
            name,
            submit = args.optBoolean("submit", false),
            waitMs = args.optLong("duration_ms", 800L)
        )
        if (!spec.enabled) return 0L
        val startedAt = SystemClock.uptimeMillis()
        if (spec.pollMs <= 0L || spec.stableChecks <= 0) {
            // wait 도구: 지정 시간 그대로 쉰다.
            try {
                delay(spec.minMs)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
            }
            return (SystemClock.uptimeMillis() - startedAt).coerceAtLeast(0L)
        }
        val revs = ArrayList<Long>()
        while (true) {
            val now = SystemClock.uptimeMillis()
            val elapsed = now - startedAt
            if (elapsed >= spec.maxMs) break
            val lastEvent = safeLastUiEvent()
            val sawUiEvent = lastEvent > eventBaselineUptime && lastEvent <= now
            if (sawUiEvent) {
                val sinceLastEvent = now - lastEvent
                // v1.2.6 (code 47): open_app 은 스플래시/로딩 과도기에 끝나지 않도록 상호작용 요소 준비도 확인한다.
                val contentReady = if (spec.requireContentReady) safeOpenAppContentReady() else true
                if (ScreenSettlePolicy.isSettledByEvents(spec, elapsed, true, sinceLastEvent, contentReady = contentReady)) break
                // v1.2.8-test (code 59) #6: 40ms 폴링 대신 다음 이벤트(또는 조용 시간·maxMs 도달)까지 푸시로 잔다.
                val remaining = (spec.maxMs - elapsed).coerceAtLeast(1L)
                if (contentReady) {
                    val quietWait = (ScreenSettlePolicy.EVENT_QUIET_MS - sinceLastEvent).coerceAtLeast(1L)
                    safeAwaitUiEvent(lastEvent, minOf(remaining, quietWait))
                    continue
                } else {
                    // 상호작용 요소가 아직 부족(스플래시): 다음 이벤트를 기다리고, 없으면 100ms 뒤 다시 확인한다.
                    val woke = safeAwaitUiEvent(now, minOf(remaining, OPEN_APP_READY_POLL_MS))
                    if (woke <= 0L) {
                        try {
                            delay(20L)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            break
                        }
                    }
                    continue
                }
            }
            if (elapsed >= spec.minMs) {
                // 이벤트가 오지 않는 앱: 기존 revision 폴백 (probe → poll → revision 비교).
                try {
                    probeScreen()
                } catch (_: Throwable) {
                }
                try {
                    delay(spec.pollMs)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    break
                }
                // poll 대기 중 UI 이벤트가 들어왔으면 다음 루프에서 이벤트 판정을 먼저 본다.
                val lastEventAfterPoll = safeLastUiEvent()
                if (lastEventAfterPoll > eventBaselineUptime && lastEventAfterPoll <= SystemClock.uptimeMillis()) {
                    continue
                }
                revs.add(safeFrameRevision())
                val totalElapsed = spec.minMs + (SystemClock.uptimeMillis() - startedAt)
                if (ScreenSettlePolicy.isSettled(spec, totalElapsed, revs)) break
            } else {
                // 최소 대기 전: 다음 이벤트가 오거나 최소 대기 경계까지 잔다(폴링 제거).
                val waitMs = minOf(spec.minMs - elapsed, EVENT_POLL_MS).coerceAtLeast(1L)
                val woke = safeAwaitUiEvent(eventBaselineUptime, waitMs)
                if (woke <= 0L) {
                    try {
                        delay(EVENT_POLL_MS)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        break
                    }
                }
            }
        }
        return (SystemClock.uptimeMillis() - startedAt).coerceAtLeast(0L)
    }

    private suspend fun safeAwaitUiEvent(baseline: Long, timeoutMs: Long): Long = try {
        awaitUiEvent(baseline, timeoutMs)
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        0L
    }

    private fun safeLastUiEvent(): Long = try {
        lastUiEventProvider()
    } catch (_: Throwable) {
        0L
    }

    private fun safeOpenAppContentReady(): Boolean = try {
        openAppContentReady()
    } catch (_: Throwable) {
        true
    }

    /**
     * v1.0.5: 도구 실행 후처리.
     *  1) 화면 전환이 반영되도록 잠깐 대기
     *  2) 최신 화면 캡처 1장을 즉시 Live API로 먼저 전송 (onFreshFrame → GeminiLiveClient.sendVideoFrame)
     *  3) toolResponse에 다음 단계 안내(next_step_hint)·현재 포그라운드 앱(foreground_app)을 담는다.
     */
    private suspend fun postProcess(
        name: String,
        args: JSONObject,
        response: JSONObject,
        revBefore: Long,
        actionMs: Long,
        toolStartAtElapsed: Long,
        eventBaselineUptime: Long
    ): JSONObject {
        // v1.1.4: 메모리 도구는 화면을 바꾸지 않으므로 화면 대기·재캡처 없이 바로 돌려준다.
        if (isMemoryTool(name)) {
            try {
                response.put(
                    "next_step_hint",
                    "Check the newly updated screen and continue calling tools until the user's entire multi-step request is completed."
                )
                attachPerf(response, name, actionMs, 0L, 0L, toolStartAtElapsed)
            } catch (_: Throwable) {
            }
            return attachTaskProgress(response, response.optString("status", ""))
        }
        // v1.2.8 (code 46): 이벤트 기반 안정화(무변화) 우선, 없으면 revision 폴백. 대기 시간(settle_ms)을 잰다.
        // v1.2.7-test (code 49): EVENT_QUIET_MS 150→240ms — 페이지 전환 중간 프레임 캡처 방지.
        val settleMs = awaitScreenSettle(name, args, eventBaselineUptime)
        val captureStartAt = SystemClock.elapsedRealtime()
        // v1.2.7-test (code 49): 캡처↔UI 스캔 일관성 — 화면이 아직 애니메이션·스크롤 중이면 찍은 JPEG(T1)와
        //  ui_elements/배지 좌표(T2)가 서로 다른 순간에서 나와 "배지가 엉뚱한 요소 위에" 그려진다.
        //  캡처 전 화면 상태 키(stateBefore)와 uiElementsArray 스냅샷 키가 다르면 잠시 쉬고 다시 캡처·재스캔한다.
        val svcForScan = try {
            SkyAccessibilityService.instance
        } catch (_: Throwable) {
            null
        }
        var frameSent = false
        var snapshot: SkyAccessibilityService.UiSnapshot? = null
        var captureRetries = 0
        var stateBefore = ""
        var snapshotKey = ""
        var frameKey = ""
        while (true) {
            stateBefore = try {
                svcForScan?.screenStateKey() ?: ""
            } catch (_: Throwable) {
                ""
            }
            // v1.2.8-test (code 59) #4: 화면 캡처(onFreshFrame)와 UI 트리 단일 스캔을 async 로 병렬 수행한다.
            // captureUiSnapshot() 1회 결과로 ui_elements·action_buttons·foregroundApp·som_rev 를 함께 만든다.
            val parallel = coroutineScope {
                val frameDeferred = async {
                    try {
                        onFreshFrame(name)
                    } catch (t: Throwable) {
                        Log.w(TAG, "fresh frame failed after $name", t)
                        false
                    }
                }
                val snapDeferred = async(Dispatchers.IO) {
                    try {
                        svcForScan?.captureUiSnapshot(UI_ELEMENTS_IN_RESULT)
                    } catch (t: Throwable) {
                        Log.w(TAG, "ui snapshot failed after $name", t)
                        null
                    }
                }
                frameDeferred.await() to snapDeferred.await()
            }
            frameSent = parallel.first
            snapshot = parallel.second
            frameKey = try {
                freshFrameStateKeyProvider()
            } catch (_: Throwable) {
                ""
            }
            snapshotKey = snapshot?.stateKey ?: ""
            if (svcForScan == null || snapshot == null || !frameSent) break
            // v1.2.7-test (code 50): 캡처 프레임이 획득된 시점의 상태 키(frameKey)와 스캔 상태 키(snapshotKey)도 대조한다.
            //  (cache 폴백으로 옛 JPEG 이 온 경우 stateBefore·snapshotKey 는 둘 다 새 화면이라 같아도 frameKey 가 달라 잡힌다)
            if (!ScreenSettlePolicy.shouldRetryCapture(captureRetries, stateBefore, snapshotKey) &&
                !ScreenSettlePolicy.shouldRetryCapture(captureRetries, frameKey, snapshotKey)
            ) break
            captureRetries++
            Log.i(TAG, "capture/scan mismatch after $name — retry $captureRetries")
            try {
                delay(ScreenSettlePolicy.CAPTURE_RETRY_DELAY_MS)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                break
            }
        }
        // v1.2.7-test (code 50): 재시도 후에도 캡처와 스캔이 다른 화면이면 screen_synced=false (배지 그림 생략).
        val frameSynced = ScreenSettlePolicy.captureConsistent(stateBefore, snapshotKey) &&
            ScreenSettlePolicy.captureConsistent(frameKey, snapshotKey)
        val captureMs = (SystemClock.elapsedRealtime() - captureStartAt).coerceAtLeast(0L)
        val revAfter = safeFrameRevision()
        val screenChanged = revBefore >= 0L && revAfter > revBefore
        try {
            response.put("screen_updated", frameSent)
            response.put("screen_changed", screenChanged)
            // v1.2.7-test (code 50): 캡처 프레임과 ui_elements 스캔이 같은 화면 상태인지(아니면 배지를 그리지 않는다).
            response.put("screen_synced", frameSynced)
            // v1.2.6(code 44): 탭·스와이프 등은 도구 성공이 목표 달성 증거가 아니므로 화면 확인을 요구한다.
            if (ToolResultPolicy.requiresScreenVerification(name)) {
                response.put("verify_on_screen", true)
            }
            // v1.2.6(code 44): 도구가 직접 넣은 next_step_hint(input_text 미전송 안내·errorJson 의 미완료 안내 등)는
            // 덮어쓰지 않는다. 예전에는 여기서 일반 문구로 바꿔 "입력만 됨" 안내가 사라졌다.
            val hasToolHint = response.optString("next_step_hint", "").isNotBlank()
            if (!hasToolHint) {
                response.put(
                    "next_step_hint",
                    if (revBefore >= 0L && !screenChanged) ToolResultPolicy.unchangedScreenHint()
                    else ToolResultPolicy.nextStepHint()
                )
            }
            // v1.2.2: 현재 좌표 매핑(디스플레이·캡처 영역·원점)을 항상 최신 값으로 싣는다.
            // 회전·해상도 변경·단일 앱 공유 감지 시에도 모델이 즉시 바른 좌표를 계산할 수 있다.
            try {
                val svc = SkyForegroundService.instance
                if (svc != null) {
                    val info = svc.coordinateInfoJson()
                    info.keys().forEach { key ->
                        if (key != "capture_warning" || !response.has(key)) response.put(key, info.opt(key))
                    }
                }
            } catch (_: Throwable) {
            }
            // v1.2.8-test (code 59) #4: 병렬 단일 스캔(snapshot)의 결과를 그대로 싣는다.
            val snap = snapshot
            val fgPkg = snap?.foregroundPackage.orEmpty()
            val fgApp = snap?.foregroundApp.orEmpty()
            if (fgApp.isNotBlank() || fgPkg.isNotBlank()) {
                response.put("foreground_package", fgPkg)
                response.put("foreground_app", fgApp.ifBlank { fgPkg })
            }
            // v1.0.6: 지금 막 갱신된 화면의 조작 가능 UI 요소를 toolResponse에 함께 넣어
            // 모델이 눈대중 없이 정확한 center [x, y]로 바로 다음 tap을 할 수 있게 한다.
            // v1.2.6(code 44): 14 → 24개(입력창 → 전송 버튼 → 버튼 → 글자 순) + 전송/제출 버튼 후보 action_buttons.
            // v1.2.7-test (code 48): get_screen_elements/get_ui_tree 도 예외 없이 **fresh 캡처 뒤에** 다시 스캔한다.
            // v1.2.7-test (code 49): 그 스캔을 캡처↔스캔 일관성 루프 안에서 수행한다(위 while).
            try {
                val scanElements = snapshot?.elements
                if (scanElements != null && scanElements.length() > 0) {
                    response.put("ui_elements", scanElements)
                    if (response.has("count")) response.put("count", scanElements.length())
                }
                if (snapshot != null) response.put("som_rev", snapshot.somRevision)
                else if (svcForScan != null) response.put("som_rev", svcForScan.somRevision())
                if (!response.has("action_buttons")) {
                    val actions = snapshot?.actionButtons
                    if (actions != null && actions.length() > 0) {
                        response.put("action_buttons", actions)
                    }
                }
                if (captureRetries > 0) response.put("capture_retries", captureRetries)
            } catch (_: Throwable) {
            }
            // v1.2.8 (code 46): 단계별 ms 계측(action_ms/settle_ms/capture_ms/som_count/tool_total_ms)을
            //  응답의 perf 와 Logcat(SkyPerf)에 남긴다.
            attachPerf(response, name, actionMs, settleMs, captureMs, toolStartAtElapsed, captureRetries)
        } catch (_: Throwable) {
            try {
                attachPerf(response, name, actionMs, settleMs, captureMs, toolStartAtElapsed, captureRetries)
            } catch (_: Throwable) {
            }
        }
        // v1.2.9-test (code 64): target_match·ui_fingerprint_changed 검증 신호, 정정·지시어 해석 힌트.
        try {
            enrichVerification(name, args, response, snapshot, eventBaselineUptime, toolStartAtElapsed)
        } catch (_: Throwable) {
        }
        // v1.2.6 (code 47): 모든 toolResponse 최상단에 컴팩트 task_progress 를 자동 주입한다.
        return attachTaskProgress(response, response.optString("status", ""))
    }

    /**
     * v1.2.9-test (code 64): 도구 결과에 검증 신호와 정정·지시어 해석 힌트를 더한다.
     *  - target_match: tap_text 의 요청 글자와 실제로 눌린 요소(tapped_target)의 일치 정도.
     *  - ui_fingerprint_changed: 상위 20개 ui_elements + foreground_app + 포커스 입력창 길이의 구조 해시 변화.
     *  - ambiguous_target 이면 "두 번째/위에 거" 같은 지시어를 후보 목록에서 해석해 recommand(단일)·되묻기 힌트(모호)를 붙인다.
     *  - 오탭(MISMATCH) 또는 탭 후 UI 구조 그대로면 next_step_hint 끝에 짧은 경고를 동적으로 붙인다.
     */
    private suspend fun enrichVerification(
        name: String,
        args: JSONObject,
        response: JSONObject,
        snapshot: SkyAccessibilityService.UiSnapshot?,
        eventBaselineUptime: Long,
        toolStartAtElapsed: Long
    ) {
        val tool = CommandDeduplicator.canonicalToolName(name)
        if (tool == "input_text" && response.optBoolean("ok", false)) {
            // v1.2.9-test (code 67): 같은/직전 턴 같은 앱에서 입력 직후의 전송 버튼은 전송 맥락으로 즉시 허용.
            try {
                scopeGuard.recordInputText(response.optString("foreground_package", ""))
            } catch (_: Throwable) {
            }
        }
        val jsElements = snapshot?.elements
        val elements = ArrayList<CorrectionReferenceResolver.Candidate>()
        val fpElements = ArrayList<ActionVerificationReport.Element>()
        var focusedInputLen = 0
        if (jsElements != null) {
            for (i in 0 until jsElements.length()) {
                val o = jsElements.optJSONObject(i) ?: continue
                val center = o.optJSONArray("center")
                val cx = center?.optInt(0, 0) ?: 0
                val cy = center?.optInt(1, 0) ?: 0
                val label = o.optString("text", "").ifBlank { o.optString("desc", "") }
                elements.add(
                    CorrectionReferenceResolver.Candidate(
                        tapId = o.optInt("tap_id", 0),
                        label = label,
                        zone = o.optString("zone", ""),
                        rowContext = o.optString("row_context", ""),
                        cx = cx,
                        cy = cy,
                        ordinal = o.optString("ordinal", "")
                    )
                )
                fpElements.add(
                    ActionVerificationReport.Element(
                        text = o.optString("text", ""),
                        desc = o.optString("desc", ""),
                        zone = o.optString("zone", "")
                    )
                )
                if (o.optBoolean("focused", false) && o.optBoolean("editable", false)) {
                    focusedInputLen = o.optString("text", "").length
                }
            }
        }
        val candidates = ArrayList<CorrectionReferenceResolver.Candidate>()
        response.optJSONArray("candidates")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val center = o.optJSONArray("center")
                candidates.add(
                    CorrectionReferenceResolver.Candidate(
                        tapId = o.optInt("tap_id", 0),
                        label = o.optString("label", ""),
                        zone = o.optString("zone", ""),
                        rowContext = o.optString("row_context", ""),
                        cx = center?.optInt(0, 0) ?: 0,
                        cy = center?.optInt(1, 0) ?: 0,
                        ordinal = o.optString("ordinal", "")
                    )
                )
            }
        }
        val tappedJson = response.optJSONObject("tapped_target")
        val tappedFound = tappedJson != null && tappedJson.optBoolean("found", false)
        val tappedCandidate = if (tappedFound) {
            val c = tappedJson?.optJSONArray("center")
            CorrectionReferenceResolver.Candidate(
                tapId = 0,
                label = tappedJson?.optString("label", "").orEmpty(),
                cx = c?.optInt(0, 0) ?: 0,
                cy = c?.optInt(1, 0) ?: 0
            )
        } else null
        resolverSnapshot = CorrectionReferenceResolver.Snapshot(
            lastTapped = tappedCandidate ?: resolverSnapshot.lastTapped,
            candidates = when {
                candidates.isNotEmpty() -> candidates
                tool == "tap_text" || tool == "tap_id" -> emptyList()
                else -> resolverSnapshot.candidates
            },
            elements = if (elements.isNotEmpty()) elements else resolverSnapshot.elements
        )
        // 정정·지시어 해석: ambiguous_target 결과에만 힌트를 붙인다.
        if (response.optBoolean("ambiguous", false) && response.optString("reason", "") == "ambiguous_target") {
            val res = resolver.resolve(scopeGuard.currentUtterance(), resolverSnapshot)
            if (res.resolved.size == 1) {
                val pick = res.resolved[0]
                response.put(
                    "reference_resolved",
                    JSONObject()
                        .put("tap_id", pick.tapId)
                        .put("label", pick.label.take(60))
                        .put("zone", pick.zone)
                        .put("row_context", pick.rowContext.take(60))
                        .put("reason", "reference_to_${res.targetPhrase.take(24)}")
                )
            } else if (res.clarify) {
                val (ko, en) = resolver.clarifyMesages(res)
                response.put("clarify_message", ko)
                response.put("clarify_prompt_hint", en)
            }
        }
        // target_match (tap_text / tap_id)
        var targetMatch = ""
        if (tool == "tap_text") {
            val requested = args.optString("text", "")
            val label = tappedJson?.optString("label", "").orEmpty()
            val resId = tappedJson?.optString("res_id", "").orEmpty()
            if (tappedFound && (label.isNotEmpty() || resId.isNotEmpty())) {
                targetMatch = ActionVerificationReport.targetMatch(requested, label, resId)
            } else if (response.optBoolean("ok", false)) {
                targetMatch = ActionVerificationReport.UNVERIFIED
            }
            if (targetMatch.isNotEmpty()) response.put("target_match", targetMatch)
        } else if (tool == "tap_id") {
            if (tappedFound) {
                targetMatch = ActionVerificationReport.EXACT
                response.put("target_match", targetMatch)
            } else if (response.optBoolean("ok", false)) {
                targetMatch = ActionVerificationReport.UNVERIFIED
                response.put("target_match", targetMatch)
            }
        }
        // ui 구조 지문(요소가 있을 때만)
        var changed: Boolean? = null
        if (fpElements.isNotEmpty()) {
            val fg = response.optString("foreground_app", "")
            val fp = ActionVerificationReport.uiFingerprint(fpElements, fg, focusedInputLen)
            changed = ActionVerificationReport.fingerprintChanged(lastUiFingerprint, fp)
            if (changed != null) response.put("ui_fingerprint_changed", changed)
            lastUiFingerprint = fp
        }
        // 경고 주입 — 화면 반영 확인이 필요한 탭·뒤로·홈에서만(스크롤·스와이프는 자체 screen_changed 가드가 있다).
        if (tool in setOf("tap", "tap_text", "tap_id", "press_back", "press_home")) {
            val warn = ActionVerificationReport.warningFor(targetMatch, changed)
            if (warn.isNotBlank()) {
                val base = response.optString("next_step_hint", "")
                if (!base.contains("WARNING:")) response.put("next_step_hint", base + warn)
            }
        }
        // ---- v1.2.9-test (code 66): 도구별 사후 완료 검증(Post-Action Verification) ----
        if (tool == "execute_actions" || !PostActionVerification.isSupported(tool)) return
        val afterSnap = verificationSnapshotOf(snapshot)
        val afterSnapPreGen = snapshot?.scanPreGen ?: -1L
        var recheckSnap: PostActionVerification.Snapshot? = null
        var recheckPreGen: Long = -1L
        val status = response.optString("status", "")
        val sendChecked = response.optBoolean("send_checked", false)
        val submitFlag = args.optBoolean("submit", false) || tool == "send"
        val scrollDir = args.optString("direction", "").trim().lowercase()
        val sameDir = scrollDir.isNotEmpty() && scrollDir == lastScrollDirection
        val errorToastTexts = errorToastTextsSince(
            eventBaselineUptime,
            preActionSnapshot?.foregroundPackage.orEmpty(),
            afterSnap?.foregroundPackage.orEmpty()
        )
        val searchContext = if (tool == "input_text" && submitFlag) {
            looksLikeSearchContext(args, response, preActionSnapshot, afterSnap)
        } else false
        // v1.2.9-test (code 68): 도구 응답이 미확인이어도 최신 스냅샷의 비입력창 글자(말풍선)에 보낸 문구가 보이면
        //  실제 전송 성공으로 구제한다(트리 지연으로 인한 False Negative).
        val fieldClearedVal = if (response.has("field_cleared")) response.optBoolean("field_cleared", false) else null
        val normStatus = ToolStatus.normalize(status)
        val sendPath = (submitFlag && normStatus != ToolStatus.TYPED_NOT_SENT) ||
            (sendChecked && normStatus != ToolStatus.TYPED_NOT_SENT) || tool == "send"
        val sendTextForCheck = response.optString("send_text", "")
            .ifBlank { if (tool == "input_text") args.optString("text", "") else "" }
        val sentTextSeenVal = if (sendPath) {
            PostActionVerification.sentTextSeen(preActionSnapshot, afterSnap, sendTextForCheck, fieldClearedVal)
        } else null
        val inputs = PostActionVerification.Inputs(
            tool = tool,
            ok = response.optBoolean("ok", false),
            status = status,
            executedNow = response.optBoolean("executed_now", true),
            before = preActionSnapshot,
            after = afterSnap,
            openAppPackage = response.optString("package", "").ifBlank { args.optString("package_name", "") },
            openAppName = response.optString("app", "").ifBlank { args.optString("app_name", "") },
            homeLaunchers = if (tool == "press_home") homeLauncherPackages() else emptySet(),
            requestedText = args.optString("text", ""),
            targetMatch = targetMatch,
            tappedLabel = tappedJson?.optString("label", "").orEmpty(),
            tappedResId = tappedJson?.optString("res_id", "").orEmpty(),
            tappedFound = tappedFound,
            submit = submitFlag,
            textVerified = if (response.has("text_verified")) response.optBoolean("text_verified", false) else null,
            sentVerified = if (response.has("sent_verified")) response.optBoolean("sent_verified", false) else null,
            sendChecked = sendChecked,
            fieldCleared = fieldClearedVal,
            errorShown = response.optBoolean("send_error_shown", false),
            failedChecks = stringList(response.optJSONArray("failed_checks")),
            sentTextSeen = sentTextSeenVal,
            scrollDirection = scrollDir,
            sameDirectionUnchangedStreak = if (sameDir) scrollUnchangedStreak + 1 else 1,
            found = response.optBoolean("found", false),
            errorToastTexts = errorToastTexts,
            searchContext = searchContext,
            screenChanged = response.optBoolean("screen_changed", false),
            uiFingerprintChanged = changed
        )
        var verdict = PostActionVerification.evaluate(inputs)
        // v1.2.9-test (code 66.2): 애니메이션 지연·Compose 100ms 배지으로 생기는 일시 unverified 에 한해
        //  경량 트리·이벤트만 1회 다시 읽어 재평가한다(스크린샷·JPEG·SoM 생산 없음).
        // v1.2.9-test (code 66.3): BLOCKING 응답 워치독 잔여 예산이 waitMs + 500ms 미만이면 재확인을 건너뛴다.
        if (PostActionVerification.shouldRecheck(verdict)) {
            val waitMs = if (tool == "open_app" || tool == "press_home") RECHECK_WAIT_MS_APP else RECHECK_WAIT_MS_DEFAULT
            val budgetMs = try {
                responseTimeoutMs(tool, args)
            } catch (_: Throwable) {
                0L
            }
            val elapsed = SystemClock.elapsedRealtime() - toolStartAtElapsed
            val remainingWatchdogMs = budgetMs - elapsed
            if (remainingWatchdogMs >= waitMs + 500L) {
                val after2 = recheckSnapshotOnce(waitMs, afterSnap?.capturedAtMs ?: eventBaselineUptime)
                if (after2 != null) {
                    recheckSnap = after2
                    recheckPreGen = lastScanPreGen
                    try {
                        verdict = PostActionVerification.evaluate(
                            inputs.copy(
                                after = after2,
                                errorToastTexts = errorToastTextsSince(
                                    eventBaselineUptime,
                                    preActionSnapshot?.foregroundPackage.orEmpty(),
                                    after2.foregroundPackage
                                ),
                                sentTextSeen = if (sendPath) {
                                    PostActionVerification.sentTextSeen(preActionSnapshot, after2, sendTextForCheck, fieldClearedVal)
                                } else null,
                                uiFingerprintChanged = null,
                                screenChanged = false
                            )
                        )
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        // v1.2.10 (code 73): 검증 통과(verified)한 최종 스냅샷만 다음 도구의 '동작 전' 캐시로 보관한다(Gemini Round 2 P0/P1).
        try {
            val snapForCache = recheckSnap ?: afterSnap
            val genForCache = if (recheckSnap != null) recheckPreGen else afterSnapPreGen
            if (verdict.verified) storeScreenSnapshot(snapForCache, genForCache)
            else if (verdict.unverified || verdict.failed) clearCachedScreenSnapshot()
        } catch (_: Throwable) {
        }
        if (!verdict.applicable) return
        response.put("verification", verificationJson(verdict))
        if (tool == "scroll" || tool == "swipe") {
            when {
                verdict.unverified -> {
                    scrollUnchangedStreak = if (sameDir) scrollUnchangedStreak + 1 else 1
                    if (scrollDir.isNotEmpty()) lastScrollDirection = scrollDir
                }
                verdict.verified -> scrollUnchangedStreak = 0
            }
        }
        val baseHint = response.optString("next_step_hint", "")
        if (verdict.warning.isNotBlank() && !baseHint.contains("WARNING:")) {
            response.put("next_step_hint", baseHint + verdict.warning)
        }
    }

    /** v1.2.9-test (code 66): JSON 배열에서 비어 있지 않은 문자열만 꺼낸다. */
    private fun stringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "")
            if (s.isNotBlank()) out.add(s)
        }
        return out
    }

    /** v1.2.9-test (code 66): 동작 직전 스냅샷(읽기 전용 — somMap·lastTapSnapshot 을 건드리지 않는다). */
    private fun capturePreActionSnapshot(name: String): PostActionVerification.Snapshot? {
        val tool = CommandDeduplicator.canonicalToolName(name)
        if (!PostActionVerification.isSupported(tool) || tool == "execute_actions") return null
        // v1.2.10 (code 73): 직전 응답 스냅샷을 재사용하되, Gemini Round 2 P0 완화책을 따른다.
        //  - 시간 비교가 아니라 UI 이벤트 세대(uiEventGen) 엄격 동치일 때만 재사용(스캔 중 이벤트·무이벤트 변화 차단)
        //  - TTL 2000ms, 입력·전송류(input_text/send)는 강제 새 스캔, 직전 검증이 verified였을 때만 store
        //  - 캐시 트리에 WebView/SurfaceView 등 동적 서피스가 있으면 재사용하지 않는다.
        val forceFresh = tool == "input_text" || tool == "send"
        if (!forceFresh) {
            try {
                val svc0 = SkyAccessibilityService.instance
                val cached = cachedScreenSnapshot
                if (svc0 != null && cached != null && cachedScreenSnapshotPreGen > 0L) {
                    val nowUp = SystemClock.uptimeMillis()
                    val age = nowUp - cachedScreenSnapshotAtMs
                    if (age in 0..SNAPSHOT_REUSE_MAX_AGE_MS &&
                        svc0.uiEventGen() == cachedScreenSnapshotPreGen &&
                        !snapshotHasDynamicSurface(cached)
                    ) {
                        return cached
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return try {
            val svc = SkyAccessibilityService.instance ?: return null
            val preGen = svc.uiEventGen()
            val elements = svc.captureVerificationElements(UI_ELEMENTS_IN_RESULT)
            val fg = svc.foregroundAppInfo()
            val snap = VerificationSnapshots.fromUiElements(
                elements = elements,
                foregroundPackage = fg?.first.orEmpty(),
                foregroundApp = fg?.second.orEmpty(),
                capturedAtMs = SystemClock.uptimeMillis()
            )
            // 스캔 중 UI 이벤트가 끼지 않았을 때만 이 스냅샷을 다음 재사용 후보로 보관한다.
            if (svc.uiEventGen() == preGen) storeScreenSnapshot(snap, preGen) else clearCachedScreenSnapshot()
            snap
        } catch (_: Throwable) {
            null
        }
    }

    /** v1.2.10 (code 73): 스냅 대신 검증 통과한 스냅샷만, 스캔 시작 전 세대와 함께 보관한다. */
    private fun storeScreenSnapshot(snap: PostActionVerification.Snapshot?, preGen: Long) {
        if (snap == null || preGen <= 0L) return
        cachedScreenSnapshot = snap
        cachedScreenSnapshotAtMs = snap.capturedAtMs
        cachedScreenSnapshotPreGen = preGen
    }

    private fun clearCachedScreenSnapshot() {
        cachedScreenSnapshot = null
        cachedScreenSnapshotAtMs = 0L
        cachedScreenSnapshotPreGen = -1L
    }

    /** v1.2.10 (code 73): WebView·서피스 등 접근성 이벤트 없이 변하는 동적 서피스가 있는 스냅샷인가. */
    private fun snapshotHasDynamicSurface(snap: PostActionVerification.Snapshot): Boolean {
        for (el in snap.elements) {
            val c = el.className
            if (c.isEmpty()) continue
            if (c.contains("WebView") || c.contains("SurfaceView") || c.contains("TextureView") ||
                c.contains("FlutterView") || c.contains("MapView")
            ) return true
        }
        return false
    }

    /** v1.2.9-test (code 66): postProcess 스냅샷 → 검증용 Snapshot. */
    private fun verificationSnapshotOf(snap: SkyAccessibilityService.UiSnapshot?): PostActionVerification.Snapshot? {
        if (snap == null) return null
        return try {
            VerificationSnapshots.fromUiElements(
                snap.elements, snap.foregroundPackage, snap.foregroundApp, SystemClock.uptimeMillis()
            )
        } catch (_: Throwable) {
            null
        }
    }

    /** v1.2.9-test (code 66): 홈 런처 패키지(CATEGORY_HOME) — press_home 검증용. */
    private fun homeLauncherPackages(): Set<String> {
        return try {
            val svc = SkyAccessibilityService.instance ?: return emptySet()
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val list = svc.packageManager.queryIntentActivities(intent, 0)
            val out = LinkedHashSet<String>()
            for (ri in list) {
                val p = ri.activityInfo?.packageName
                if (!p.isNullOrBlank()) out.add(p)
            }
            out
        } catch (_: Throwable) {
            emptySet()
        }
    }

    /**
     * v1.2.9-test (code 66.2): 1회 제한 재확인(bounded recheck) — [waitMs] 대기 후 경량 트리만 다시 읽는다.
     *  취소되면 CancellationException 을 그대로 전파한다.
     */
    private suspend fun recheckSnapshotOnce(waitMs: Long, eventBaselineUptime: Long = 0L): PostActionVerification.Snapshot? {
        // v1.2.10 (code 73): Gemini Round 2 P1-1 — 기준 시각은 '마지막 스냅샷 시각(또는 액션 시작)'이어야 한다.
        //  (스냅샷·판정 사이에 이미 도착한 지연 이벤트를 놓치지 않도록 '지금'을 기준으로 삼지 않는다)
        //  기온 뒤 정착은 Compose 100ms 스로틀을 피해서 100ms(RECHECK_EVENT_SETTLE_MS), 남은 waitMs 한도를 넘지 않는다.
        lastScanPreGen = -1L
        try {
            val baseline = if (eventBaselineUptime > 0L) eventBaselineUptime else 0L
            val woke = if (baseline > 0L) safeAwaitUiEvent(baseline, waitMs) else 0L
            if (woke > 0L) {
                kotlinx.coroutines.delay(RECHECK_EVENT_SETTLE_MS.coerceAtMost(waitMs))
            } else {
                kotlinx.coroutines.delay(waitMs)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return null
        }
        return try {
            val svc = SkyAccessibilityService.instance ?: return null
            val preGen = svc.uiEventGen()
            val elements = svc.captureVerificationElements(UI_ELEMENTS_IN_RESULT)
            val fg = svc.foregroundAppInfo()
            lastScanPreGen = if (svc.uiEventGen() == preGen) preGen else -1L
            VerificationSnapshots.fromUiElements(
                elements, fg?.first.orEmpty(), fg?.second.orEmpty(), SystemClock.uptimeMillis()
            )
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * v1.2.9-test (code 66): [baselineUptime] 이후 이벤트 링버퍼에서 오류 문구가 있는 짧은 글만 추린다(최대 3건).
     * v1.2.9-test (code 66.2/66.3): 백그라운드 앱 푸시·화면 본문 오탐을 막고 토스트 누락을 줄이기 위해
     *  - 토스트(/스냅바) 성격의 이벤트만 허용(TYPE_NOTIFICATION_STATE_CHANGED·TYPE_ANNOUNCEMENT),
     *    className 에 Toast 또는 Snackbar 가 있고 Notification 클래스는 제외,
     *    패키지는 전경(before/after)·android·com.android.systemui 만.
     *  - WINDOW_CONTENT/WINDOW_STATE_CHANGED 는 전경 앱의 Toast/Snackbar 클래스만.
     *  - 일반 채팅 본문·웹 문서의 "실패/오류" 문구를 도구 실패로 오인하지 않는다.
     */
    private fun errorToastTextsSince(baselineUptime: Long, beforePkg: String, afterPkg: String): List<String> {
        return try {
            val svc = SkyAccessibilityService.instance ?: return emptyList()
            val out = ArrayList<String>()
            for (ev in svc.recentUiEvents(baselineUptime)) {
                val t = ev.text.trim()
                if (t.isEmpty() || t.length > 80) continue
                val cls = ev.className
                val inForeground = ev.pkg.isNotEmpty() && (
                    (beforePkg.isNotEmpty() && ev.pkg == beforePkg) || (afterPkg.isNotEmpty() && ev.pkg == afterPkg)
                )
                val systemPkg = ev.pkg.isEmpty() || ev.pkg == "android" || ev.pkg == "com.android.systemui"
                val toastLike = cls.contains("Toast", ignoreCase = true) || cls.contains("Snackbar", ignoreCase = true)
                val notNotification = !cls.contains("Notification", ignoreCase = true)
                val isToastEvent = (ev.type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED ||
                    ev.type == AccessibilityEvent.TYPE_ANNOUNCEMENT) && toastLike && notNotification && (inForeground || systemPkg)
                val isInAppToast = (ev.type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                    ev.type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) && inForeground && toastLike && notNotification
                if (!isToastEvent && !isInAppToast) continue
                if (!SendVerificationPolicy.containsErrorSign(listOf(t))) continue
                val clsShort = if (cls.isNotBlank()) cls.substringAfterLast('.').take(24) + ":" else ""
                val label = clsShort + t.take(60)
                if (label !in out && out.size < 3) out.add(label)
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /**
     * v1.2.9-test (code 66): 검색 제출 맥락인지 — **포커스된 입력창 자체**의 hint·desc·res_id 에만
     * 검색·찾기·search·query·돋보기·magnif 가 있을 때만 인정한다.
     * v1.2.9-test (code 66.3): 제출 직후 포커스가 바로 풀리거나 결과 화면으로 바뀔 수 있으므로
     *  before·after 스냅샷 둘 다의 포커스된 editable 입력창을 검사한다.
     */
    private fun looksLikeSearchContext(
        args: JSONObject,
        response: JSONObject,
        before: PostActionVerification.Snapshot?,
        after: PostActionVerification.Snapshot?
    ): Boolean {
        return try {
            val words = listOf("검색", "찾기", "search", "query", "돋보기", "magnif")
            for (s in listOfNotNull(before, after)) {
                for (e in s.elements) {
                    if (e.focused && e.editable) {
                        val t = (e.hint + " " + e.desc + " " + e.resId).lowercase()
                        if (words.any { it in t }) return true
                    }
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    /** v1.2.9-test (code 66): 응답에 싣는 구조화 verification 블록. */
    private fun verificationJson(v: PostActionVerification.Verdict): JSONObject {
        val o = JSONObject()
            .put("result", v.result)
            .put("action", v.action)
            .put("claim_allowed", v.claimAllowed)
        val ev = JSONArray()
        for (e in v.evidence) ev.put(e)
        o.put("evidence", ev)
        if (v.failedChecks.isNotEmpty()) {
            val fc = JSONArray()
            for (f in v.failedChecks) fc.put(f)
            o.put("failed_checks", fc)
        }
        if (!v.verified && v.reasonCode.isNotBlank()) o.put("reason_code", v.reasonCode)
        if (!v.verified) {
            val ra = PostActionVerification.recoveryAction(v)
            if (ra.isNotBlank()) o.put("recovery_action", ra)
        }
        if (v.nextStepHint.isNotBlank()) o.put("next_step_hint", v.nextStepHint)
        if (v.toggleChanged) o.put("toggle_changed", true)
        return o
    }

    /** v1.2.9-test (code 66): 배치 스텝 1개의 검증 결과 JSON. */
    private fun stepVerificationJson(step: Int, action: String, v: PostActionVerification.Verdict): JSONObject {
        val o = JSONObject()
            .put("step", step)
            .put("action", action)
            .put("result", if (v.applicable) v.result else PostActionVerification.VERIFIED)
        val ev = JSONArray()
        for (e in v.evidence) ev.put(e)
        o.put("evidence", ev)
        if (v.failedChecks.isNotEmpty()) {
            val fc = JSONArray()
            for (f in v.failedChecks) fc.put(f)
            o.put("failed_checks", fc)
        }
        if (v.nextStepHint.isNotBlank()) o.put("next_step_hint", v.nextStepHint)
        return o
    }

    /** v1.2.9-test (code 66): execute_actions 스텝 하나의 사후 검증(전/후 스냅샷 + 응답 신호). */
    private suspend fun evaluateBatchStep(
        stepName: String,
        stepArgs: JSONObject,
        res: JSONObject,
        before: PostActionVerification.Snapshot?,
        eventBaselineUptime: Long,
        canRecheck: () -> Boolean = { true }
    ): PostActionVerification.Verdict {
        val tool = CommandDeduplicator.canonicalToolName(stepName)
        if (!PostActionVerification.isSupported(tool)) {
            return PostActionVerification.Verdict(PostActionVerification.NOT_APPLICABLE, tool)
        }
        var afterSnapPreGen: Long = -1L
        val afterSnap = try {
            val svc = SkyAccessibilityService.instance
            if (svc == null) null else {
                val preGen = svc.uiEventGen()
                val fg = svc.foregroundAppInfo()
                val snap = VerificationSnapshots.fromUiElements(
                    svc.captureVerificationElements(UI_ELEMENTS_IN_RESULT),
                    fg?.first.orEmpty(), fg?.second.orEmpty(), SystemClock.uptimeMillis()
                )
                afterSnapPreGen = if (svc.uiEventGen() == preGen) preGen else -1L
                snap
            }
        } catch (_: Throwable) {
            null
        }
        val tt = res.optJSONObject("tapped_target")
        val tappedFound = tt?.optBoolean("found", false) == true
        val label = tt?.optString("label", "").orEmpty()
        val resId = tt?.optString("res_id", "").orEmpty()
        val targetMatch = when (tool) {
            "tap_text" -> if (tappedFound && (label.isNotEmpty() || resId.isNotEmpty())) {
                ActionVerificationReport.targetMatch(stepArgs.optString("text", ""), label, resId)
            } else ActionVerificationReport.UNVERIFIED
            "tap_id" -> if (tappedFound) ActionVerificationReport.EXACT else ActionVerificationReport.UNVERIFIED
            else -> ""
        }
        val bFieldCleared = if (res.has("field_cleared")) res.optBoolean("field_cleared", false) else null
        val bStatus = ToolStatus.normalize(res.optString("status", ""))
        val bSendPath = (stepArgs.optBoolean("submit", false) && bStatus != ToolStatus.TYPED_NOT_SENT) ||
            (res.optBoolean("send_checked", false) && bStatus != ToolStatus.TYPED_NOT_SENT) || tool == "send"
        val bSendText = res.optString("send_text", "")
            .ifBlank { if (tool == "input_text") stepArgs.optString("text", "") else "" }
        val bSentTextSeen = if (bSendPath) PostActionVerification.sentTextSeen(before, afterSnap, bSendText, bFieldCleared) else null
        val inputs = PostActionVerification.Inputs(
            tool = tool,
            ok = res.optBoolean("ok", false),
            status = res.optString("status", ""),
            executedNow = res.optBoolean("executed_now", true),
            before = before,
            after = afterSnap,
            openAppPackage = res.optString("package", "").ifBlank { stepArgs.optString("package_name", "") },
            openAppName = res.optString("app", "").ifBlank { stepArgs.optString("app_name", "") },
            homeLaunchers = if (tool == "press_home") homeLauncherPackages() else emptySet(),
            requestedText = stepArgs.optString("text", ""),
            targetMatch = targetMatch,
            tappedLabel = label,
            tappedResId = resId,
            tappedFound = tappedFound,
            submit = stepArgs.optBoolean("submit", false),
            textVerified = if (res.has("text_verified")) res.optBoolean("text_verified", false) else null,
            sentVerified = if (res.has("sent_verified")) res.optBoolean("sent_verified", false) else null,
            sendChecked = res.optBoolean("send_checked", false),
            fieldCleared = bFieldCleared,
            errorShown = res.optBoolean("send_error_shown", false),
            failedChecks = stringList(res.optJSONArray("failed_checks")),
            sentTextSeen = bSentTextSeen,
            scrollDirection = stepArgs.optString("direction", "").trim().lowercase(),
            sameDirectionUnchangedStreak = 1,
            found = res.optBoolean("found", false),
            errorToastTexts = errorToastTextsSince(
                eventBaselineUptime,
                before?.foregroundPackage.orEmpty(),
                afterSnap?.foregroundPackage.orEmpty()
            ),
            searchContext = if (tool == "input_text" && stepArgs.optBoolean("submit", false)) {
                looksLikeSearchContext(stepArgs, res, before, afterSnap)
            } else false,
            screenChanged = false,
            uiFingerprintChanged = null
        )
        var verdict = PostActionVerification.evaluate(inputs)
        var recheckSnap: PostActionVerification.Snapshot? = null
        var recheckPreGen: Long = -1L
        // v1.2.9-test (code 66.2/66.3): 호출자가 넘긴 예산·횟수 상한(배치 경과 9s 미만, 배치 전체 최대 2회) 안에서만 재확인.
        if (PostActionVerification.shouldRecheck(verdict) && canRecheck()) {
            val waitMs = if (tool == "open_app" || tool == "press_home") RECHECK_WAIT_MS_APP else RECHECK_WAIT_MS_DEFAULT
            val after2 = recheckSnapshotOnce(waitMs, afterSnap?.capturedAtMs ?: eventBaselineUptime)
            if (after2 != null) {
                recheckSnap = after2
                recheckPreGen = lastScanPreGen
                try {
                    verdict = PostActionVerification.evaluate(
                        inputs.copy(
                            after = after2,
                            errorToastTexts = errorToastTextsSince(
                                eventBaselineUptime,
                                before?.foregroundPackage.orEmpty(),
                                after2.foregroundPackage
                            ),
                            sentTextSeen = if (bSendPath) PostActionVerification.sentTextSeen(before, after2, bSendText, bFieldCleared) else null,
                            uiFingerprintChanged = null,
                            screenChanged = false
                        )
                    )
                } catch (_: Throwable) {
                }
            }
        }
        // v1.2.10 (code 73): 스텝 검증이 verified 일 때만 최종 스냅샷을 다음 스텝·도구의 '동작 전' 캐시로 보관한다.
        try {
            val snapForCache = recheckSnap ?: afterSnap
            val genForCache = if (recheckSnap != null) recheckPreGen else afterSnapPreGen
            if (verdict.verified) storeScreenSnapshot(snapForCache, genForCache)
            else if (verdict.unverified || verdict.failed) clearCachedScreenSnapshot()
        } catch (_: Throwable) {
        }
        return verdict
    }

    /**
     * v1.2.6 (code 47): 체크리스트 스냅샷을 응답 최상단(task_progress 키)으로 옮긴 새 JSONObject 를 돌려준다.
     * 체크리스트가 비어 있으면 원본을 그대로 돌려준다.
     */
    private fun attachTaskProgress(response: JSONObject, status: String): JSONObject {
        val progress = try {
            checklist.progressFor(status)
        } catch (_: Throwable) {
            null
        } ?: return response
        val pj = try {
            JSONObject()
                .put("total", progress.total)
                .put("completed", progress.completed)
                .apply {
                    progress.current?.let { put("current", stepViewJson(it)) }
                    val arr = JSONArray()
                    for (r in progress.remaining) arr.put(stepViewJson(r))
                    put("remaining", arr)
                    put("verified", progress.verified)
                    put("unverified", progress.unverified)
                    if (progress.failedVerify > 0) put("failed_verify", progress.failedVerify)
                    if (progress.lastVerifiedState.isNotBlank()) put("last_verified_state", progress.lastVerifiedState)
                    if (progress.allDone) put("all_done", true)
                }
        } catch (_: Throwable) {
            return response
        }
        val out = JSONObject().put("task_progress", pj)
        try {
            for (key in response.keys()) {
                if (key == "task_progress") continue
                out.put(key, response.get(key))
            }
            return out
        } catch (_: Throwable) {
            return response
        }
    }

    private fun stepViewJson(v: TaskChecklist.StepView): JSONObject = JSONObject()
        .put("step", v.step)
        .put("action", v.action)
        .put("label", v.label)
        .put("state", v.state)
        .put("verify", v.verify)

    /** execute_actions 스텝을 체크리스트 라벨 문자열로 요약한다. */
    private fun describeStep(action: String, args: JSONObject?): String {
        if (args == null) return action
        val detail = when (action) {
            "tap_id" -> args.opt("id")?.let { "id=$it" } ?: ""
            "tap" -> if (args.has("x") && args.has("y")) "(${args.opt("x")},${args.opt("y")})" else ""
            "tap_text" -> args.optString("text", "").trim().take(30)
            "input_text" -> {
                val t = args.optString("text", "").trim().take(30)
                if (args.optBoolean("submit", false)) "text=\"$t\" submit=true" else "text=\"$t\""
            }
            "swipe" -> if (args.has("x1") && args.has("y1") && args.has("x2") && args.has("y2")) {
                "(${args.opt("x1")},${args.opt("y1")})→(${args.opt("x2")},${args.opt("y2")})"
            } else ""
            "scroll" -> args.optString("direction", "")
            "wait" -> args.opt("duration_ms")?.toString() ?: ""
            "wait_for_text" -> args.optString("text", "").trim().take(30)
            "open_app" -> args.optString("app_name", "").ifBlank { args.optString("package_name", "") }
            else -> ""
        }
        val d = detail.trim()
        return if (d.isBlank()) action else "$action $d"
    }

    /** v1.2.8 (code 46): 응답의 perf(ms 계측)를 붙이고 Logcat SkyPerf 로 기록한다. */
    private fun attachPerf(
        response: JSONObject,
        name: String,
        actionMs: Long,
        settleMs: Long,
        captureMs: Long,
        toolStartAtElapsed: Long,
        captureRetries: Int = 0
    ) {
        val somCount = countTapIds(response.optJSONArray("ui_elements"))
        val totalMs = (SystemClock.elapsedRealtime() - toolStartAtElapsed).coerceAtLeast(0L)
        val perf = JSONObject()
            .put("action_ms", actionMs)
            .put("settle_ms", settleMs)
            .put("capture_ms", captureMs)
            .put("som_count", somCount)
            .put("capture_retries", captureRetries)
            .put("tool_total_ms", totalMs)
        response.put("perf", perf)
        Log.i(
            PERF_TAG,
            "tool=$name action_ms=$actionMs settle_ms=$settleMs capture_ms=$captureMs som_count=$somCount " +
                "capture_retries=$captureRetries tool_total_ms=$totalMs"
        )
    }

    private fun countTapIds(elements: JSONArray?): Int {
        if (elements == null) return 0
        var count = 0
        for (i in 0 until elements.length()) {
            val o = elements.optJSONObject(i) ?: continue
            if (o.optInt("tap_id", 0) > 0) count++
        }
        return count
    }

    /**
     * v1.2.6 (code 46/47): 묶음 실행 도구 `execute_actions(steps)` — 서버 왕복 1회로 앱 안에서 최대
     * [ActionBatchPolicy.MAX_STEPS]개 스텝을 순서대로 실행한다.
     *
     * v1.2.6 (code 47):
     *  - 스텝을 [TaskChecklist] 에 등록하고 완료/일시정지/실패를 기록한다 → task_progress 자동 주입.
     *  - `input_text(submit=false)`(typed_not_sent)는 다음 스텝으로 계속 진행한다.
     *  - 스텝 사이에 화면 지문이 바뀌었고 다음 스텝이 tap/tap_id 면 `paused_screen_changed` 로 멈추고
     *    remaining_steps 와 최신 ui_elements·스크린샷을 돌려준다(오클릭 방지).
     *  - 전송 미확인(send_uncertain)이면 `send_uncertain` 으로 일시정지한다.
     *  - 그 밖의 실패·ambiguous·미완료는 즉시 중단(fail-fast).
     */
    private suspend fun handleExecuteActions(args: JSONObject): JSONObject {
        val steps = args.optJSONArray("steps")
            ?: return error("execute_actions에는 steps 배열이 필요해요", retryable = true)
        if (steps.length() <= 0) return error("execute_actions의 steps가 비어 있어요", retryable = true)
        if (steps.length() > ActionBatchPolicy.MAX_STEPS) {
            return error(
                "execute_actions는 한 번에 최대 ${ActionBatchPolicy.MAX_STEPS}스텝까지예요(요청 ${steps.length()}스텝)",
                retryable = true
            )
        }
        // v1.2.6 (code 47): 배치 스텝을 로컬 체크리스트에 등록 — 남은 일이 모든 toolResponse 의 task_progress 에 담긴다.
        val plan = ArrayList<TaskChecklist.StepInput>(steps.length())
        for (i in 0 until steps.length()) {
            val s = steps.optJSONObject(i)
            val raw = if (s != null) s.optString("action", "").ifBlank { s.optString("tool", "") } else ""
            val act = ActionBatchPolicy.canonicalAction(raw)
            val sa = if (s != null) stepArgsOf(s) else null
            plan.add(TaskChecklist.StepInput(action = act.ifBlank { "?" }, label = describeStep(act, sa)))
        }
        checklist.registerBatch(plan)

        val service = try {
            SkyAccessibilityService.instance
        } catch (_: Throwable) {
            null
        }
        val completed = JSONArray()
        // v1.2.9-test (code 66): 스텝별 사후 검증 기록(verified / unverified / failed).
        val stepVerifications = JSONArray()
        var failedStep = -1
        var failedAction = ""
        var failureReason = ""
        var failureResult: JSONObject? = null
        var pausedStep = -1
        var pausedAction = ""
        var pausedReason = ""
        var pausedResult: JSONObject? = null
        var lastCompletedAction = ""
        // v1.2.8-test (code 59): 배치 시작 전 화면 지문을 1회만 고정 캡처한다.
        // 예전에는 스텝이 끝날 때마다 prevFp 를 덮어써서, 앞 스텝이 화면을 바꿔도 다음 반복에서
        // prevFp == curFp 가 되어 안전 정지(paused_screen_changed)가 한 번도 걸리지 않았다.
        val batchInitialFp = try {
            service?.screenFingerprint() ?: -1L
        } catch (_: Throwable) {
            -1L
        }
        // v1.2.9-test (code 66.2): 배치 경과 시간 — 소프트 데드라인 잔여 예산이 부족하면 사후 재확인을 건너뛴다.
        val batchStartElapsed = SystemClock.elapsedRealtime()
        // v1.2.9-test (code 66.3): 배치 전체 재확인 횟수 상한(2회) — 반응 없는 화면에서 스텝마다 지연 누적 방지.
        var batchRecheckLeft = 2
        // v1.2.10 (code 73): 스텝 직후 지문을 기억해 (a) 다음 스텝의 stale 검사·(b) 스텝별 진행 판정에 재사용한다.
        //  (code 59~72 는 진행 판정도 batchInitialFp 와 비교해, 첫 화면 변화 뒤에는 모든 스텝을 '변화 있음'으로 셌다)
        var prevStepFp = batchInitialFp
        var settledFpKnown = false
        var settledFp = -1L
        var settledFpAtUptime = 0L
        // v1.2.10 (code 73): 최근 완료 스텝 지문(최대 6개) — A→B→A→B 2스텝 핑폴 루프 감지용(Gemini Round 2 P1-3).
        val recentStepFps = ArrayDeque<Long>()
        for (i in 0 until steps.length()) {
            // v1.2.8-test (code 61): 바지인·수동 정지로 job 이 취소되면 다음 스텝으로 넘어가지 않는다.
            coroutineContext.ensureActive()
            val step = steps.optJSONObject(i)
            if (step == null) {
                failedStep = i
                failedAction = "?"
                failureReason = "invalid_step"
                failureResult = error("${i}번째 스텝이 객체가 아니에요", retryable = true)
                checklist.markFailed(i, failureReason)
                break
            }
            val rawName = step.optString("action", "").ifBlank { step.optString("tool", "") }
            val stepName = ActionBatchPolicy.canonicalAction(rawName)
            if (!ActionBatchPolicy.isAllowed(stepName)) {
                failedStep = i
                failedAction = rawName.ifBlank { "?" }
                failureReason = "not_allowed"
                failureResult = error(
                    "${i}번째 스텝 '$rawName'은(는) execute_actions에서 허용되지 않아요. 허용: " +
                        ActionBatchPolicy.ALLOWED_ACTIONS.joinToString(", "),
                    retryable = false
                )
                checklist.markFailed(i, failureReason)
                break
            }
            // v1.2.6 (code 47): 앞 스텝이 화면을 바꿨는데 이 스텝이 tap_id/tap(x,y) 라면 stale 위험 → 안전 일시정지.
            if (ActionBatchPolicy.requiresFreshScreen(stepName)) {
                val curFp = try {
                    // v1.2.10 (code 73): 직전 스텝 정착 뒤 UI 이벤트가 없으면 그 지문을 그대로 쓴다(전체 해시 순회 1회 절약).
                    val evSince = SkyAccessibilityService.instance?.lastUiEventAt() ?: 0L
                    if (settledFpKnown && evSince <= settledFpAtUptime) settledFp
                    else service?.screenFingerprint() ?: -1L
                } catch (_: Throwable) {
                    -1L
                }
                if (ActionBatchPolicy.batchPauseForStaleScreen(i, stepName, batchInitialFp, curFp)) {
                    pausedStep = i
                    pausedAction = stepName
                    pausedReason = ToolStatus.PAUSED_SCREEN_CHANGED
                    checklist.markPaused(i, ToolStatus.PAUSED_SCREEN_CHANGED)
                    break
                }
            }
            val stepArgs = stepArgsOf(step)
            // v1.2.9-test (code 68): 배치 스텝의 input_text 에도 전송 전 하드 가드(중복 재입력·깨진 STT 1회 확인)를 적용한다.
            if (stepName == "input_text") {
                val preBlock = try {
                    preExecutionSendGate(stepName, stepArgs, clock())
                } catch (_: Throwable) {
                    null
                }
                if (preBlock != null) {
                    failedStep = i
                    failedAction = stepName
                    failureReason = preBlock.optString("reason", "pre_gate_blocked")
                    failureResult = preBlock
                    checklist.markFailed(i, failureReason)
                    break
                }
            }
            // v1.2.7-test (code 51): 배치 스텝도 같은 의도-범위 가드·턴 예산·스톨 검사를 거친다.
            val stepBlock = try {
                scopeGuard.checkTool(
                    stepName,
                    ActionScopeGuard.ToolIntentArgs(
                        appName = stepArgs.optString("app_name", ""),
                        packageName = stepArgs.optString("package_name", ""),
                        submit = stepArgs.optBoolean("submit", false)
                    )
                )
            } catch (_: Throwable) {
                null
            }
            if (stepBlock != null) {
                failedStep = i
                failedAction = stepName
                failureReason = "scope_blocked:" + stepBlock.reasonCode
                failureResult = scopeBlockedResponse(stepBlock)
                checklist.markFailed(i, stepBlock.reasonCode)
                break
            }
            coroutineContext.ensureActive()
            // v1.2.8-test (code 61): 배지에 스텝 진행을 보여 준다(취소된 다음 스텝 번호는 깜박이지 않는다).
            try {
                onToolProgress(i + 1, steps.length(), stepName)
            } catch (_: Throwable) {
            }
            val stepStartUptime = SystemClock.uptimeMillis()
            // v1.2.9-test (code 66): 스텝 실행 직전의 검증용 스냅샷(읽기 전용).
            val stepBefore = capturePreActionSnapshot(stepName)
            val res = try {
                execute(stepName, stepArgs)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "execute_actions step $i ($stepName) failed", t)
                error("스텝 실행 중 오류: ${t.message ?: t.javaClass.simpleName}", retryable = true)
            }
            // v1.2.7-test (code 51): 서비스(대상 검사)가 차단한 스텝이면 트래커에도 기록한다.
            if (stepName == "input_text" && res.optBoolean("ok", false)) {
                try {
                    scopeGuard.recordInputText(res.optString("foreground_package", ""))
                } catch (_: Throwable) {
                }
            }
            // v1.2.9-test (code 68): 배치 스텝의 전송 시도도 중복 전송 가드에 기록한다.
            try {
                recordSendAttempt(res)
            } catch (_: Throwable) {
            }
            if (res.optBoolean("scope_blocked", false)) {
                try {
                    scopeGuard.noteBlocked(
                        res.optString("reason_code", ""),
                        res.optBoolean("stop_turn", false),
                        res.optString("category", ""),
                        res.optString("blocked_target", "")
                    )
                } catch (_: Throwable) {
                }
            }
            val verdict = ActionBatchPolicy.evaluateStep(
                status = res.optString("status", ""),
                ok = res.optBoolean("ok", false),
                ambiguous = res.optBoolean("ambiguous", false),
                notDoneYet = res.optBoolean("not_done_yet", false),
                completedAction = res.optBoolean("completed_action", false),
                executedNow = res.optBoolean("executed_now", false)
            )
            when (verdict.decision) {
                ToolStatus.BatchDecision.STOP -> {
                    failedStep = i
                    failedAction = stepName
                    failureReason = verdict.reason
                    failureResult = res
                    checklist.markFailed(i, verdict.reason)
                    stepVerifications.put(
                        JSONObject().put("step", i).put("action", stepName)
                            .put("result", PostActionVerification.FAILED)
                            .put("failed_checks", JSONArray().put(verdict.reason))
                    )
                    break
                }
                ToolStatus.BatchDecision.PAUSE_FOR_MODEL -> {
                    pausedStep = i
                    pausedAction = stepName
                    pausedReason = verdict.reason
                    pausedResult = res
                    checklist.markPaused(i, verdict.reason)
                    stepVerifications.put(
                        JSONObject().put("step", i).put("action", stepName)
                            .put("result", PostActionVerification.UNVERIFIED)
                            .put("failed_checks", JSONArray().put(verdict.reason))
                    )
                    break
                }
                ToolStatus.BatchDecision.CONTINUE -> {
                    // 다음 스텝(또는 최종 스크린샷) 전에 화면이 자리 잡을 때까지 기다린다 — 이벤트 기반은 ≈150ms.
                    awaitScreenSettle(stepName, stepArgs, stepStartUptime)
                    val curFp = try {
                        service?.screenFingerprint() ?: -1L
                    } catch (_: Throwable) {
                        -1L
                    }
                    settledFpKnown = true
                    settledFp = curFp
                    settledFpAtUptime = SystemClock.uptimeMillis()
                    // v1.2.9-test (code 66): 스텝별 사후 검증 — 미확인이면 일시정지, 실패면 중단하고 정직하게 보고한다.
                    val stepVerdict = evaluateBatchStep(
                        stepName, stepArgs, res, stepBefore, stepStartUptime,
                        canRecheck = {
                            val okBudget = SystemClock.elapsedRealtime() - batchStartElapsed < BATCH_SOFT_DEADLINE_MS - 2000L
                            if (okBudget && batchRecheckLeft > 0) {
                                batchRecheckLeft--
                                true
                            } else false
                        }
                    )
                    if (stepVerdict.applicable) {
                        stepVerifications.put(stepVerificationJson(i, stepName, stepVerdict))
                    }
                    if (stepVerdict.failed) {
                        failedStep = i
                        failedAction = stepName
                        failureReason = "verification_failed"
                        try {
                            res.put("verification", verificationJson(stepVerdict))
                        } catch (_: Throwable) {
                        }
                        failureResult = res
                        checklist.markFailed(i, failureReason)
                        break
                    }
                    if (stepVerdict.unverified) {
                        pausedStep = i
                        pausedAction = stepName
                        pausedReason = ToolStatus.PAUSED_UNVERIFIED
                        try {
                            res.put("verification", verificationJson(stepVerdict))
                        } catch (_: Throwable) {
                        }
                        pausedResult = res
                        checklist.markPaused(i, ToolStatus.PAUSED_UNVERIFIED)
                        break
                    }
                    val stepSummary = JSONObject()
                        .put("step", i)
                        .put("action", stepName)
                        .put("ok", true)
                        .put("status", res.optString("status", "ok"))
                        .put("message", res.optString("message", "").take(120))
                    if (stepVerdict.applicable) {
                        stepSummary.put("verification_result", stepVerdict.result)
                        val evArr = JSONArray()
                        for (e in stepVerdict.evidence) evArr.put(e)
                        stepSummary.put("evidence", evArr)
                    }
                    completed.put(stepSummary)
                    checklist.markStepDone(i, res.optString("status", "ok"), TaskChecklist.VerifyState.VERIFIED)
                    lastCompletedAction = stepName
                    try {
                        // v1.2.10 (code 73): A→B→A→B 핑폴(토글 반복 등)은 '진진'으로 세지 않는다 — 36회 예산 폭주 방지.
                        val pingPong = ActionBatchPolicy.isPingPongCycle(recentStepFps.toList(), curFp)
                        var stepChanged = ActionBatchPolicy.screenChanged(prevStepFp, curFp)
                        if (pingPong) stepChanged = false
                        scopeGuard.noteExecuted(ToolStatus.isExecSucceeded(res.optString("status", "ok")), stepChanged)
                        recentStepFps.addLast(curFp)
                        while (recentStepFps.size > 6) recentStepFps.removeFirst()
                        prevStepFp = curFp
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        val total = steps.length()
        val completedCount = completed.length()
        val doneAll = failedStep < 0 && pausedStep < 0
        val out: JSONObject = when {
            doneAll -> ok("${total}개 스텝을 순서대로 모두 실행했어요. 결과는 최신 화면·ui_elements에서 확인하세요.")
                .put("completed_steps", completedCount)
                .put("total_steps", total)
                .put("failed_step", -1)
                .put("not_done_yet", false)
            pausedStep >= 0 -> pausedResponse(
                pausedReason, pausedStep, pausedAction, completedCount, total, steps, pausedResult
            )
            else -> error(
                "${completedCount}개 스텝까지 성공했고 ${failedStep}번째 스텝($failedAction)에서 멈췄어요($failureReason). " +
                    "아직 ${total - completedCount}개 스텝은 실행하지 않았어요.",
                retryable = failureResult?.optBoolean("retryable", false) ?: false
            )
                .put("completed_steps", completedCount)
                .put("total_steps", total)
                .put("failed_step", failedStep)
                .put("failed_action", failedAction)
                .put("failure_reason", failureReason)
                .put("remaining_steps", remainingStepsJson(steps, failedStep))
                .put("not_done_yet", true)
                .put("completed_action", false)
        }
        out.put("completed_actions", completed)
        if (lastCompletedAction.isNotBlank()) out.put("last_completed_action", lastCompletedAction)
        if (failedStep >= 0 && failureResult != null) out.put("failed_result", failureResult)
        if (pausedStep >= 0 && pausedResult != null) out.put("paused_result", pausedResult)
        // v1.2.9-test (code 66): 배치 전체의 사후 검증 요약 — 일부만 됐는데 전체 완료로 보고하지 못하게 한다.
        val verifiedSteps = if (doneAll) total else countStepVerifications(stepVerifications, PostActionVerification.VERIFIED)
        val batchResult = when {
            doneAll -> PostActionVerification.VERIFIED
            failedStep >= 0 -> PostActionVerification.FAILED
            else -> PostActionVerification.UNVERIFIED
        }
        val batchHint = when (batchResult) {
            PostActionVerification.VERIFIED ->
                "All steps were verified on the fresh screen. Report briefly; do not repeat them."
            PostActionVerification.FAILED ->
                "At least one step failed (verification.result=failed) — the request is NOT complete. " +
                    "Do NOT say it is done. Check the fresh screen and continue with remaining_steps or tell the user honestly."
            else ->
                "The batch paused before all steps were verified (verification.result=unverified) — the request is NOT complete. " +
                    "Do NOT say the whole request is done. Check the fresh screen and continue with remaining_steps or tell the user honestly."
        }
        out.put(
            "verification",
            JSONObject()
                .put("result", batchResult)
                .put("action", "execute_actions")
                .put("steps", stepVerifications)
                .put("verified_steps", verifiedSteps)
                .put("total_steps", total)
                .put("next_step_hint", batchHint)
        )
        if (batchResult != PostActionVerification.VERIFIED) {
            val h = out.optString("next_step_hint", "")
            if (!h.contains("verification.result=")) out.put("next_step_hint", h + " " + batchHint)
        }
        // v1.2.7-test (code 51): 스텝 또는 스텝앞 가드가 범위 위반으로 막혔으면 최상위 응답에도 표시한다.
        val fr = failureResult
        if (fr != null && fr.optBoolean("scope_blocked", false)) {
            out.put("scope_blocked", true)
            out.put("blocked", true)
            out.put("stop_turn", fr.optBoolean("stop_turn", false))
            out.put("reason_code", fr.optString("reason_code", ""))
            out.put("next_action", fr.optString("next_action", ""))
            out.put("next_step_hint", fr.optString("next_step_hint", out.optString("next_step_hint", "")))
        }
        return out
    }

    /** v1.2.9-test (code 66): steps 검증 배열에서 특정 결과의 개수를 센다. */
    private fun countStepVerifications(steps: JSONArray, result: String): Int {
        var n = 0
        for (i in 0 until steps.length()) {
            val o = steps.optJSONObject(i) ?: continue
            if (o.optString("result", "") == result) n++
        }
        return n
    }

    /** v1.2.6 (code 47): 배치 일시정지(paused_screen_changed · send_uncertain · paused_unverified) 응답. */
    private fun pausedResponse(
        reason: String,
        pausedStep: Int,
        pausedAction: String,
        completedCount: Int,
        total: Int,
        steps: JSONArray,
        pausedResult: JSONObject?
    ): JSONObject {
        val isSend = reason == ToolStatus.SEND_UNCERTAIN
        val isUnverified = reason == ToolStatus.PAUSED_UNVERIFIED
        val remaining = remainingStepsJson(steps, pausedStep)
        val message = if (isSend) {
            "${completedCount}개 스텝 뒤 ${pausedStep}번째 스텝($pausedAction)에서 전송을 확인하지 못해 일시정지했어요(send_uncertain). " +
                "아직 전송되지 않았을 수 있으니 최신 화면을 확인하세요."
        } else if (isUnverified) {
            "${completedCount}개 스텝 뒤 ${pausedStep}번째 스텝($pausedAction)은 실행했지만 화면에서 결과를 확인하지 못해 일시정지했어요(attempted_unverified). " +
                "아직 전체 요청이 끝난 것이 아니에요. 최신 화면에서 결과를 확인한 뒤 남은 스텝을 이어가거나 다시 시도하세요."
        } else {
            "${completedCount}개 스텝 뒤 화면이 바뀌어 ${pausedStep}번째 스텝($pausedAction)부터 안전하게 일시정지했어요(paused_screen_changed). " +
                "최신 ui_elements의 새 tap_id/center 로 남은 스텝을 이어가세요."
        }
        val hint = if (isSend) {
            "The batch paused because a send could NOT be verified (status=send_uncertain, sent_verified=false) — a checkpoint, NOT completion. " +
                "Do not speak a pause message or end the turn. Read the latest ui_elements/action_buttons on the attached screen: if the text is still in the input field, " +
                "tap the Send button (tap_id / tap_text / tap) and check sent_verified=true; or tell the user plainly it is not sent yet. " +
                "remaining_steps lists what is left."
        } else if (isUnverified) {
            "The batch paused because step $pausedStep ($pausedAction) could NOT be verified on the fresh screen " +
                "(status=paused_unverified, verification.result=unverified) — a checkpoint, NOT completion. Do NOT say the whole request is done and do not speak a pause line. " +
                "Check the latest screen/ui_elements: if it took effect, immediately continue with remaining_steps; if not, retry with a fresh target; " +
                "otherwise tell the user honestly what is not done yet. remaining_steps lists what is left."
        } else {
            "The screen changed after an earlier step, so this step stopped safely before using a stale tap_id/tap coordinate " +
                "(status=paused_screen_changed) — a checkpoint, NOT completion. Do not stop or speak a pause line: the remaining steps were NOT executed. " +
                "Immediately call the next tool using the fresh ui_elements tap_id / center on the attached screen for remaining_steps. " +
                "Do not reuse old ids or coordinates."
        }
        val nextInstruction = if (isSend || isUnverified) {
            "Checkpoint only — the user's request is NOT finished. Do not speak; inspect the fresh screen and immediately invoke the next tool to finish the remaining_steps."
        } else {
            "Checkpoint only — the user's request is NOT finished and remaining_steps were NOT executed. Do not speak; inspect fresh ui_elements and immediately invoke the next tool for the remaining_steps."
        }
        return JSONObject()
            .put("status", reason)
            .put("ok", !isSend && !isUnverified)
            .put("executed_now", true)
            .put("completed_action", false)
            .put("not_done_yet", true)
            .put("retryable", true)
            .put("continuation_required", true)
            .put("stop_turn_allowed", false)
            .put("next_instruction", nextInstruction)
            .put("completed_steps", completedCount)
            .put("total_steps", total)
            .put("paused_step", pausedStep)
            .put("paused_action", pausedAction)
            .put("pause_reason", reason)
            .put("failed_step", -1)
            .put("remaining_steps", remaining)
            .put("message", message)
            .put("next_step_hint", hint)
            .put("next_action_hint", hint)
    }

    /** v1.2.6 (code 47): fromIndex 부터 끝까지 남은 스텝을 응답용 JSON 배열로 만든다. */
    private fun remainingStepsJson(steps: JSONArray, fromIndex: Int): JSONArray {
        val arr = JSONArray()
        for (j in fromIndex.coerceAtLeast(0) until steps.length()) {
            val s = steps.optJSONObject(j) ?: continue
            val raw = s.optString("action", "").ifBlank { s.optString("tool", "") }
            val act = ActionBatchPolicy.canonicalAction(raw)
            val o = JSONObject()
                .put("step", j)
                .put("action", act)
            val a = stepArgsOf(s)
            for (key in a.keys()) o.put(key, a.opt(key))
            arr.put(o)
        }
        return arr
    }

    /** execute_actions 스텝 객체에서 action/tool/args 키를 뺀 인자 JSONObject 를 만든다. */
    private fun stepArgsOf(step: JSONObject): JSONObject {
        val out = JSONObject()
        val nested = step.optJSONObject("args")
        if (nested != null) {
            for (key in nested.keys()) out.put(key, nested.opt(key))
        }
        for (key in step.keys()) {
            if (key == "action" || key == "tool" || key == "args") continue
            out.put(key, step.opt(key))
        }
        return out
    }

    private fun isMemoryTool(name: String): Boolean = when (name) {
        "remember_memory", "remember", "save_memory", "forget_memory", "forget", "delete_memory" -> true
        else -> false
    }

    private fun ok(message: String): JSONObject {
        val s = ToolResultPolicy.success()
        return JSONObject()
            .put("status", ToolResultPolicy.STATUS_OK)
            .put("ok", s.ok)
            .put("executed_now", s.executedNow)
            .put("completed_action", s.completedAction)
            .put("not_done_yet", s.notDoneYet)
            .put("retryable", false)
            .put("message", message)
    }

    private fun error(message: String, retryable: Boolean = false): JSONObject {
        val f = ToolResultPolicy.failure(retryable)
        return JSONObject()
            .put("status", ToolResultPolicy.STATUS_ERROR)
            .put("ok", f.ok)
            .put("executed_now", f.executedNow)
            .put("completed_action", f.completedAction)
            .put("not_done_yet", f.notDoneYet)
            .put("retryable", retryable)
            .put("message", message)
            .put("hint", f.hint)
            .put("next_step_hint", f.nextStepHint)
    }

    companion object {
        /** v1.2.9-test (code 65): 응답 완료 id 기억 상한. */
        private const val MAX_TRACKED_RESPONSE_IDS = 512
        private const val TAG = "SkyToolExecutor"
        /** v1.2.10-test (code 76, Gemini Round 2 P1-1): 지연·부분 전사 보류 창(ms)과 재검사 주기. */
        private const val TRANSCRIPT_HOLD_MS = 280L
        private const val TRANSCRIPT_HOLD_POLL_MS = 20L
        /** v1.2.8 (code 46): 단계별 ms 계측 로그 태그. */
        private const val PERF_TAG = "SkyPerf"
        /** v1.2.8-test (code 60): code 59 의 16 → 24 복원 — 배지 상한(20) 전체가 ui_elements 에 매핑되게 한다. */
        private const val UI_ELEMENTS_IN_RESULT = 24
        /** v1.2.8-test (code 59) #6: 이벤트 기반 화면 안정화 확인 간격(ms). */
        private const val EVENT_POLL_MS = 40L

        /** v1.2.8-test (code 59) #6: open_app 상호작용 요소 준비 재확인 간격(ms). */
        private const val OPEN_APP_READY_POLL_MS = 100L

        /** v1.2.9-test (code 66.2): 1회 제한 재확인 대기(터치·입력 일반 / 앱 전환·홈) 및 배치 소프트 데드라인. */
        private const val RECHECK_WAIT_MS_DEFAULT = 350L
        private const val RECHECK_WAIT_MS_APP = 500L
        private const val BATCH_SOFT_DEADLINE_MS = 11_000L

        /** v1.2.10 (code 73): 재확인 이벤트 기반 early-exit — 이벤트가 온 뒤 정착 대기(ms, Compose 100ms 스로틀 반영). */
        private const val RECHECK_EVENT_SETTLE_MS = 100L

        /** v1.2.10 (code 73): 직전 응답 스냅샷을 '동작 전' 스냅샷으로 재사용하는 최대 나이(ms, Gemini Round 2 P0: 4000→2000). */
        private const val SNAPSHOT_REUSE_MAX_AGE_MS = 2_000L

    }
}
