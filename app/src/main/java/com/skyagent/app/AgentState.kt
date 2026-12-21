package com.skyagent.app

import com.skyagent.app.i18n.L
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * 한 번의 대화 턴(내 말 + 에이전트 답변).
 * 같은 턴 동안 도착하는 자막 조각은 userText / agentText에 이어 붙고,
 * 새 턴이 시작되면 새 DialogTurn이 추가된다.
 */
data class DialogTurn(
    val id: Long,
    val userText: String = "",
    val agentText: String = ""
)

/**
 * v1.2.0: 안전 가드레일 상태.
 *  - passwordProtected: 비밀번호 입력창이 보여 화면 전송·자동 조작을 멈춘 상태
 *  - sensitivePackage: 보호 중인 금융·인증 앱 패키지(비어 있지 않으면 보호 중)
 *  - confirmPending: 고위험 동작 확인 카드를 띄우고 사용자의 승인/취소를 기다리는 상태
 */
data class GuardStatus(
    val passwordProtected: Boolean = false,
    val sensitivePackage: String = "",
    val sensitiveAppLabel: String = "",
    val confirmPending: Boolean = false,
    val confirmReason: String = ""
) {
    /** 화면 캡처·자동 조작을 멈춰야 하는 상태 */
    val blocked: Boolean get() = passwordProtected || sensitivePackage.isNotEmpty()

    val active: Boolean get() = blocked || confirmPending

    /** 화면 상단 보호 배지 문구 (보호 중이 아니면 null) */
    fun badgeText(): String? = when {
        passwordProtected -> L.guardPasswordBadge()
        sensitivePackage.isNotEmpty() -> L.guardSensitiveBadge(sensitiveAppLabel.ifBlank { sensitivePackage })
        else -> null
    }

    /** 상태 카드·알림에 표시할 짧은 보호 상태 문구 */
    fun statusText(): String? = when {
        passwordProtected -> L.guardPasswordStatus()
        sensitivePackage.isNotEmpty() -> L.guardSensitiveStatus(sensitiveAppLabel.ifBlank { sensitivePackage })
        else -> null
    }
}

/**
 * 서비스(세션)와 Compose UI · 오버레이가 상태를 공유하는 전역 홀더.
 *
 * 자막 규칙:
 *  - 같은 턴에서 오는 inputTranscription / outputTranscription 조각은 그대로 이어 붙인다.
 *  - turnComplete로 턴이 닫히면 다음 조각은 새 턴을 만든다. (단, 툴 호출 뒤 이어지는
 *    에이전트 답변처럼 '내 말만 있고 답변이 비어 있는' 직전 턴은 짧은 시간 안에 이어 붙인다.)
 *  - 최근 MAX_TURNS개 턴을 유지해 메인 화면에 구분해 보여 주고, 오버레이는 최신 턴을 보여 준다.
 */
object AgentState {
    val running = MutableStateFlow(false)
    val muted = MutableStateFlow(false)
    val status = MutableStateFlow(L.t("대기 중", "Idle"))

    /** v1.1.11: 현재 활성 모델 ID. 할당량 초과로 자동 전환되면 즉시 갱신되어 UI에 보인다. */
    val activeModel = MutableStateFlow("")
    val turns = MutableStateFlow<List<DialogTurn>>(emptyList())
    val toolLog = MutableStateFlow<List<String>>(emptyList())
    val accessibilityConnected = MutableStateFlow(false)

    /** v1.0.4: 마지막으로 잡은 오류/크래시 요약. 메인 화면에 보여 줘 원인을 바로 알 수 있게 한다. */
    val lastCrash = MutableStateFlow("")

    /** v1.0.5: MainActivity가 onResume될 때마다 증가 — 권한 설정 화면에서 돌아오면 상태를 즉시 갱신한다. */
    val resumeTick = MutableStateFlow(0)

    /** v1.2.0: 안전 가드레일 상태 (비밀번호 입력창 보호 · 민감 앱 보호 · 확인 카드 대기) */
    val guardStatus = MutableStateFlow(GuardStatus())

    /** v1.1.3: 웨이크 워드 대기 서비스가 호출 이름을 듣고 있는지 */
    val wakeWordListening = MutableStateFlow(false)

    /** v1.1.3: 현재 세션에 화면 공유(MediaProjection) 캡처가 붙어 있는지 */
    val screenCaptureActive = MutableStateFlow(false)

    /** v1.1.3: 알림의 '화면 공유 허용'을 눌러 MainActivity에 화면 공유 동의 요청이 들어오면 증가한다. */
    val screenShareRequestTick = MutableStateFlow(0)

    /** v1.1.4: 웨이크 워드로 화면 공유 동의 창을 띄울 때 — 동의 즉시 자동 시작 여부·첫 명령·웨이크 워드 여부 */
    @Volatile
    var autoStartAfterShare: Boolean = false

    @Volatile
    var pendingInitialText: String = ""

    @Volatile
    var pendingFromWakeWord: Boolean = false

    /** v1.1.4: MainActivity에 화면 공유 동의 요청을 보관하고 tick을 올린다. */
    @Synchronized
    fun requestScreenShare(autoStart: Boolean, initialText: String, fromWakeWord: Boolean) {
        autoStartAfterShare = autoStart
        pendingInitialText = initialText.trim()
        pendingFromWakeWord = fromWakeWord
        screenShareRequestTick.value = screenShareRequestTick.value + 1
    }

    fun recordCrash(where: String, t: Throwable) {
        val sw = java.io.StringWriter()
        t.printStackTrace(java.io.PrintWriter(sw))
        val trace = sw.toString().lineSequence().take(10).joinToString("\n")
        lastCrash.value = "[$where] ${t.javaClass.name}: ${t.message ?: ""}\n$trace".trim()
    }

    /** v1.1.1: 예외 객체 없이 사람이 읽을 수 있는 오류 문구를 '최근 오류' 카드에 남긴다. */
    fun recordErrorMessage(where: String, message: String) {
        val text = message.trim()
        if (text.isEmpty()) return
        lastCrash.value = "[$where] $text"
    }

    @Volatile
    var crashFileCleaner: (() -> Unit)? = null

    fun clearCrash() {
        lastCrash.value = ""
        try {
            crashFileCleaner?.invoke()
        } catch (_: Throwable) {
        }
    }

    private const val MAX_TURNS = 8
    private const val TURN_MERGE_WINDOW_MS = 45_000L

    private var nextTurnId: Long = 1L
    private var currentTurnClosed: Boolean = false
    private var lastUpdatedAt: Long = 0L

    /**
     * 내 말(inputTranscription) 조각을 현재 턴에 이어 붙인다. 닫힌 턴이면 새 턴을 연다.
     * v1.1.7: 조각에서 제어 토큰·제어문자·깨진 유니코드를 걸러 내고, 영문 조각 사이 공백을 보정한다.
     */
    @Synchronized
    fun appendUserText(delta: String) {
        val clean = TranscriptSanitizer.cleanDelta(delta)
        if (clean.isEmpty()) return
        val list = turns.value.toMutableList()
        val last = list.lastOrNull()
        if (last == null || currentTurnClosed) {
            list.add(DialogTurn(id = nextTurnId++, userText = clean.trimStart()))
            currentTurnClosed = false
        } else {
            list[list.lastIndex] = last.copy(
                userText = TranscriptSanitizer.joinDelta(last.userText, clean)
            )
        }
        lastUpdatedAt = System.currentTimeMillis()
        turns.value = list.takeLast(MAX_TURNS)
    }

    /**
     * v1.1.1: 현재 턴의 사용자 말(inputTranscription 누적·SpeechRecognizer 부분 인식 등)을 통째로 교체한다.
     * 닫힌 턴이거나 턴이 없으면 새 턴을 연다.
     */
    @Synchronized
    fun setUserText(text: String) {
        val list = turns.value.toMutableList()
        val last = list.lastOrNull()
        if (last == null || currentTurnClosed) {
            list.add(DialogTurn(id = nextTurnId++, userText = text))
            currentTurnClosed = false
        } else {
            list[list.lastIndex] = last.copy(userText = text)
        }
        lastUpdatedAt = System.currentTimeMillis()
        turns.value = list.takeLast(MAX_TURNS)
    }

    /**
     * 제미나이 답변(outputTranscription) 조각을 현재 턴에 이어 붙인다.
     * v1.1.7: 조각에서 제어 토큰·제어문자·깨진 유니코드를 걸러 내고, 영문 조각 사이 공백을 보정한다.
     */
    @Synchronized
    fun appendAgentText(delta: String) {
        val clean = TranscriptSanitizer.cleanDelta(delta)
        if (clean.isEmpty()) return
        val list = turns.value.toMutableList()
        val last = list.lastOrNull()
        val now = System.currentTimeMillis()
        if (last == null) {
            list.add(DialogTurn(id = nextTurnId++, agentText = clean.trimStart()))
            currentTurnClosed = false
        } else if (currentTurnClosed) {
            val continueEmptyAnswer = last.userText.isNotEmpty() &&
                last.agentText.isEmpty() &&
                now - lastUpdatedAt <= TURN_MERGE_WINDOW_MS
            if (continueEmptyAnswer) {
                // 툴 호출로 턴이 닫힌 뒤 돌아온 답변은 같은 턴에 이어 붙인다.
                list[list.lastIndex] = last.copy(agentText = clean.trimStart())
                currentTurnClosed = false
            } else {
                list.add(DialogTurn(id = nextTurnId++, agentText = clean.trimStart()))
                currentTurnClosed = false
            }
        } else {
            list[list.lastIndex] = last.copy(
                agentText = TranscriptSanitizer.joinDelta(last.agentText, clean)
            )
        }
        lastUpdatedAt = now
        turns.value = list.takeLast(MAX_TURNS)
    }

    /**
     * v1.1.0: 현재 턴의 AI 답변 텍스트를 통째로 교체한다. (로컬 LLM처럼 턴 중간에 완성된 문장을
     * 한 번에 받아 자막에 바로 반영할 때 사용)
     */
    @Synchronized
    fun setAgentText(text: String) {
        if (text.isEmpty()) return
        val list = turns.value.toMutableList()
        val last = list.lastOrNull()
        if (last == null || currentTurnClosed) {
            list.add(DialogTurn(id = nextTurnId++, agentText = text))
            currentTurnClosed = false
        } else {
            list[list.lastIndex] = last.copy(agentText = text)
        }
        lastUpdatedAt = System.currentTimeMillis()
        turns.value = list.takeLast(MAX_TURNS)
    }

    /**
     * v1.2.0: 시스템 안내(세션 재개·확인 카드 결과 등)를 자막용 새 턴으로 끼워 넣는다.
     * 직전 대화 답변을 덮어쓰지 않도록 항상 새 턴을 만들고 닫는다.
     */
    @Synchronized
    fun addNoticeTurn(text: String) {
        val clean = TranscriptSanitizer.cleanDelta(text)
        if (clean.isBlank()) return
        val list = turns.value.toMutableList()
        list.add(DialogTurn(id = nextTurnId++, agentText = clean.trim()))
        currentTurnClosed = true
        lastUpdatedAt = System.currentTimeMillis()
        turns.value = list.takeLast(MAX_TURNS)
    }

    /** turnComplete 수신: 현재 턴을 닫아 다음 자막이 새 턴으로 구분되게 한다. 표시 내용은 유지. */
    @Synchronized
    fun closeTurn() {
        if (turns.value.isNotEmpty()) currentTurnClosed = true
    }

    fun currentTurn(): DialogTurn? = turns.value.lastOrNull()

    fun currentUserText(): String = currentTurn()?.userText.orEmpty()

    fun currentAgentText(): String = currentTurn()?.agentText.orEmpty()

    fun addToolLog(line: String) {
        val current = toolLog.value
        val next = (current + line).takeLast(6)
        toolLog.value = next
    }

    @Synchronized
    fun resetTranscript() {
        turns.value = emptyList()
        toolLog.value = emptyList()
        nextTurnId = 1L
        currentTurnClosed = false
        lastUpdatedAt = 0L
    }
}
