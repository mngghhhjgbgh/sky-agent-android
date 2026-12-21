package com.skyagent.app.local

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.ai.edge.litertlm.tool
import com.skyagent.app.AgentState
import com.skyagent.app.accessibility.SkyAccessibilityService
import com.skyagent.app.audio.VoiceActivityProbe
import com.skyagent.app.memory.AgentMemoryStore
import com.skyagent.app.service.SkyForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * v1.1.6: 온디바이스 로컬 LLM 모드의 에이전트 루프 — **텍스트(자막·알림) 전용, 도구 실행 중심**.
 *
 *  v1.1.5 실기기 피드백: "로컬은 음성 안 나와도 되고 글만 작성해서 보여줘도 되는데 상태가 이상해
 *  말도 잘못하고 하라는 거도 못 해" → 아래를 근본 수정했다.
 *
 *  1) **TTS 제거** — 로컬 모드에서 TextToSpeech 를 아예 쓰지 않는다.
 *     · 답변은 화면 자막(글자 수에 비례해 4~8초 유지) + 앱 상태 카드/알림 문구("답변 · …")로만 보여 준다.
 *     · 발화 종료를 기다리지 않고 답이 뜨자마자(≈180ms) 다음 음성/채팅 입력을 받는다.
 *     · 상태 문구도 "모델 로딩 중… → 생각 중… → 실행 중: 도구 → 답변 · … → 듣는 중" 으로 단순하게 흐른다.
 *  2) **대화 문맥 유지** — `LocalLlmEngine` 이 세션 동안 하나의 Conversation(시스템 프롬프트 + 도구 선언 +
 *     이전 대화 + KV 캐시)을 유지하고, 토큰이 차면 새 대화로 압축한다(직전 대화 요약을 [직전 대화]에 넣음).
 *  3) **네이티브 도구 호출**(Gemma 4 등) — `LocalToolSet` 을 LiteRT-LM 도구로 등록해 모델이
 *     `call:open_app{app_name:...}` 형태로 부르면 런타임이 자동 실행하고, 도구 결과에 **최신 화면 ui_elements**를
 *     붙여 돌려주어 "앱 열기 → 검색어 입력 → 결과 누르기" 같은 다단계 작업을 최대 8스텝까지 이어 간다.
 *     (도구 호출을 지원하지 않는 모델은 JSON 프롬프트 + 관대한 파서 루프로 동작)
 *  4) **비전** — 비전을 지원하는 모델(Gemma 4)에는 요청 첫 스텝에 512px 저해상도 화면 캡처를 함께 넘긴다.
 *  5) **출력 정리** — `<|channel>thought…<channel|>`(추론 태그), `<|tool_call>…`, 제어 토큰, 마크다운 펜스를
 *     자막에서 깔끔히 걷어 낸다.
 *
 *  음성 입력: Android SpeechRecognizer(ko-KR) — v1.1.5 의 인식 서비스 후보 열거·자동 전환·워치독·probe 폴백 유지.
 *  오버레이: AgentState(자막) · updateStatus(엣지 글로우/알림) · onTurnEnded(자막 유지 시간 ms) 콜백.
 */
class LocalAgentController(
    context: Context,
    private val modelPath: String,
    private val backend: String,
    private val updateStatus: (String, String) -> Unit,
    private val refreshTranscript: () -> Unit,
    private val onTurnEnded: (Long) -> Unit
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engine: LocalLlmEngine = LocalLlmEngine(appContext)

    @Volatile
    private var destroyed = false

    @Volatile
    private var muted = false

    @Volatile
    private var busy = false

    private var agentJob: Job? = null

    // ---- v1.1.6: 턴 식별·취소·상태 유지
    @Volatile
    private var turnSeq: Int = 0

    @Volatile
    private var turnCancelled = false

    /** 답변을 상태/알림에 보여 주는 동안(자막 유지 시간)에는 "듣는 중" 같은 대기 상태로 덮지 않는다. */
    @Volatile
    private var answerHoldUntil: Long = 0L

    @Volatile
    private var lastTurnSummary: String = ""

    // ---- v1.1.2 모델 로드 상태
    @Volatile
    private var modelReady = false

    @Volatile
    private var loadFailedMessage: String? = null

    private val modelReadySignal = CompletableDeferred<Boolean>()

    // ---- 음성 인식 (SpeechRecognizer)
    private var recognizer: SpeechRecognizer? = null

    @Volatile
    private var listening = false
    private var consecutiveErrors = 0
    private var langFallbackTried = false
    private var lastSpeechErrorAt = 0L
    private var lastSpeechErrorText = ""

    /** v1.1.2: SpeechRecognizer 를 포기하고 채팅+AudioRecord 감지로 전환한 상태 */
    private var speechUnavailable = false
    private var voiceProbe: VoiceActivityProbe? = null
    private var recognizerRetryJob: Job? = null

    // ---- v1.1.5: 인식 서비스 후보 열거·명시 지정·자동 폴백 + 진단
    private var recognizerCandidates: List<ComponentName> = emptyList()
    private var candidateIndex: Int = 0
    private var currentRecognizerComponent: ComponentName? = null
    private var candidateRotations: Int = 0
    private var silentWatchdogRestarts: Int = 0

    /** v1.1.5: VoiceActivityProbe.stop() 이 마이크를 놓은 시각 — SpeechRecognizer 시작 전 280ms 여유용 */
    @Volatile
    private var lastProbeStopAt: Long = 0L

    // ---- v1.1.6: 한 턴의 스트리밍 텍스트/도구 상태
    private val segLock = Any()
    private val segBuf = StringBuilder()
    private val fullBuf = StringBuilder()

    @Volatile
    private var lastLiveUiAt: Long = 0L

    @Volatile
    private var toolSteps: Int = 0

    @Volatile
    private var turnHadNativeTool: Boolean = false

    // ================================================================ 생명주기

    fun start() {
        // v1.1.6: 로컬 모드에서는 TTS 를 초기화하지 않는다(텍스트 전용).
        // 코루틴이 시작되기 전에 곧바로 로딩 상태를 띄워 사용자가 "멈춘 건지 로딩 중인지" 바로 알게 한다.
        try {
            updateStatus("모델 로딩 중…", COLOR_YELLOW)
        } catch (_: Throwable) {
        }
        scope.launch {
            if (destroyed) return@launch
            try {
                engine.load(modelPath, LocalLlmEngine.DEFAULT_MAX_TOKENS, backend) { stage ->
                    if (!destroyed) {
                        try {
                            updateStatus("모델 로딩 중… $stage", COLOR_YELLOW)
                        } catch (_: Throwable) {
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e(TAG, "local model load failed", t)
                val detail = t.message ?: t.javaClass.simpleName
                loadFailedMessage = detail
                if (!modelReadySignal.isCompleted) modelReadySignal.complete(false)
                if (!destroyed) {
                    AgentState.recordCrash("로컬 모델 로드", t)
                    showError("로컬 모델 로드 실패", detail, fatal = true)
                    try {
                        updateStatus("오류: ${detail.take(60)}", COLOR_RED)
                    } catch (_: Throwable) {
                    }
                }
                return@launch
            }
            if (destroyed) return@launch
            val useTools = engine.supportsTools()
            // v1.1.6: 세션 대화 설정 — 시스템 프롬프트와 (가능하면) 네이티브 도구를 등록한다.
            try {
                val provider = if (useTools) listOf(tool(LocalToolSet(toolBridge))) else emptyList()
                engine.configureSession(systemPromptFor(useTools), provider)
            } catch (t: Throwable) {
                Log.w(TAG, "configureSession failed", t)
            }
            modelReady = true
            loadFailedMessage = null
            if (!modelReadySignal.isCompleted) modelReadySignal.complete(true)
            val used = engine.loadedBackend()
            val note = engine.loadNote()
            val caps = engine.capabilities()
            AgentState.addToolLog(
                "로컬 모델 로드 완료 · ${modelPath.substringAfterLast('/')} · $used · ${engine.maxTokens()}토큰" +
                    (if (engine.hasVision()) " · 화면 보기" else "") +
                    (if (useTools) " · 도구 호출" else " · JSON 도구") +
                    if (note.isNotBlank()) " ($note)" else ""
            )
            try {
                AgentState.clearCrash()
            } catch (_: Throwable) {
            }
            if (!muted) {
                updateStatus("준비 완료 · 말하거나 채팅으로 입력하세요", COLOR_GREEN)
                scheduleListening(250L)
            } else {
                updateStatus("음소거됨 · 채팅으로 입력하세요", COLOR_ORANGE)
            }
        }
    }

    fun stop() {
        destroyed = true
        turnCancelled = true
        cancelListenWatchdog()
        stopProbe()
        try {
            recognizerRetryJob?.cancel()
        } catch (_: Throwable) {
        }
        try {
            agentJob?.cancel()
        } catch (_: Throwable) {
        }
        try {
            engine.cancelCurrent()
        } catch (_: Throwable) {
        }
        try {
            engine.close()
        } catch (_: Throwable) {
        }
        mainHandler.post {
            try {
                recognizer?.cancel()
            } catch (_: Throwable) {
            }
            try {
                recognizer?.destroy()
            } catch (_: Throwable) {
            }
            recognizer = null
            listening = false
        }
        scope.cancel()
    }

    fun setMuted(value: Boolean) {
        muted = value
        mainHandler.post {
            if (destroyed) return@post
            if (value) {
                cancelListenWatchdog()
                stopProbe()
                try {
                    if (listening) recognizer?.cancel()
                } catch (_: Throwable) {
                }
                listening = false
                if (!busy) {
                    answerHoldUntil = 0L
                    setStatusDirect("음소거됨 · 채팅으로 입력하세요", COLOR_ORANGE)
                }
            } else {
                if (!busy) {
                    answerHoldUntil = 0L
                    resumeIdleListening()
                }
            }
        }
    }

    /**
     * 채팅·알림 RemoteInput 으로 들어온 텍스트 명령. 음성 명령과 같은 경로로 처리한다.
     * 모델이 아직 로딩 중이어도 입력을 버리지 않고, 로드가 끝나는 즉시 처리한다.
     * 진행 중인 턴이 있으면 취소하고 새 요청을 처리한다.
     */
    fun sendTextMessage(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || destroyed) return false
        mainHandler.post {
            if (destroyed) return@post
            if (busy) {
                turnCancelled = true
                try {
                    agentJob?.cancel()
                } catch (_: Throwable) {
                }
                try {
                    engine.cancelCurrent()
                } catch (_: Throwable) {
                }
                busy = false
            }
            cancelListenWatchdog()
            stopProbe()
            try {
                if (listening) recognizer?.cancel()
            } catch (_: Throwable) {
            }
            listening = false
            // 새 텍스트 명령은 항상 새 턴으로 시작한다.
            try {
                AgentState.closeTurn()
            } catch (_: Throwable) {
            }
            handleUserUtterance(t)
        }
        return true
    }

    // ================================================================ 상태 표시

    private fun idleStatusAllowed(): Boolean = SystemClock.uptimeMillis() >= answerHoldUntil

    private fun setStatusDirect(text: String, color: String) {
        try {
            updateStatus(text, color)
        } catch (_: Throwable) {
        }
    }

    private fun postStatus(text: String, color: String) {
        mainHandler.post {
            if (destroyed) return@post
            answerHoldUntil = 0L
            setStatusDirect(text, color)
        }
    }

    /** v1.1.6: 오류를 '최근 오류' 카드에 남긴다. (자막/답변을 오류 문구로 덮지 않는다) */
    private fun recordAgentError(where: String, t: Throwable) {
        try {
            AgentState.recordCrash(where, t)
        } catch (_: Throwable) {
        }
    }

    // ================================================================ 오류 표시 (치명적: 모델 로드 실패)

    private fun showError(where: String, message: String, fatal: Boolean = false) {
        val clean = message.trim().ifBlank { "알 수 없는 오류" }
        try {
            AgentState.recordErrorMessage(where, clean)
        } catch (_: Throwable) {
        }
        try {
            AgentState.setAgentText("⚠ $clean")
            refreshTranscript()
        } catch (_: Throwable) {
        }
        try {
            updateStatus(if (fatal) "오류 · $where" else "⚠ $where", COLOR_RED)
        } catch (_: Throwable) {
        }
    }

    /** 음성 인식 오류를 상태·최근 오류 카드에 알린다. (같은 오류 반복 스팸 방지, 답변 자막은 건드리지 않음) */
    private fun reportSpeechError(message: String) {
        val now = SystemClock.uptimeMillis()
        if (message == lastSpeechErrorText && now - lastSpeechErrorAt < 8000L) return
        lastSpeechErrorText = message
        lastSpeechErrorAt = now
        Log.w(TAG, "speech error: $message")
        try {
            AgentState.recordErrorMessage("음성 인식", message)
        } catch (_: Throwable) {
        }
    }

    // ================================================================ 음성 인식

    private fun resumeIdleListening() {
        if (destroyed || busy) return
        if (muted) {
            if (idleStatusAllowed()) setStatusDirect("음소거됨 · 채팅으로 입력하세요", COLOR_ORANGE)
            return
        }
        if (speechUnavailable) {
            if (idleStatusAllowed()) setStatusDirect("음성인식 연결 실패 · 채팅으로 입력 가능", COLOR_ORANGE)
            startProbe()
            scheduleRecognizerRetry()
            return
        }
        if (idleStatusAllowed()) setStatusDirect(if (modelReady) "듣는 중" else "준비 중…", COLOR_GREEN)
        scheduleListening(200L)
    }

    /** v1.1.6: 답변이 뜬 직후 TTS 없이 바로 다시 듣기 시작한다(상태 문구는 답변 유지 시간 동안 그대로). */
    private fun resumeListeningOnly() {
        if (destroyed || busy || muted || speechUnavailable) return
        scheduleListening(80L)
    }

    private fun scheduleListening(delayMs: Long) {
        if (destroyed) return
        mainHandler.postDelayed({
            if (!destroyed && !busy && !muted && !speechUnavailable) startListening()
        }, delayMs.coerceAtLeast(0L))
    }

    private val listenWatchdogRunnable = Runnable {
        if (destroyed || busy || muted || !listening) return@Runnable
        // v1.1.5: onReadyForSpeech 이후 35초 동안 아무 콜백이 없으면 오류 자막 없이 조용히 재시작한다.
        Log.w(TAG, "SpeechRecognizer watchdog timeout(${LISTEN_WATCHDOG_MS}ms) — 조용히 재시작")
        listening = false
        silentWatchdogRestarts++
        recreateRecognizer()
        if (silentWatchdogRestarts >= SILENT_WATCHDOG_LIMIT) {
            silentWatchdogRestarts = 0
            // 같은 후보가 반복해서 무응답이면 다음 후보로 조용히 넘어간다.
            rotateCandidate(quiet = true)
        } else {
            scheduleListening(300L)
        }
    }

    private fun armListenWatchdog() {
        mainHandler.removeCallbacks(listenWatchdogRunnable)
        if (!destroyed) mainHandler.postDelayed(listenWatchdogRunnable, LISTEN_WATCHDOG_MS)
    }

    private fun cancelListenWatchdog() {
        mainHandler.removeCallbacks(listenWatchdogRunnable)
    }

    private fun recreateRecognizer() {
        mainHandler.post {
            try {
                recognizer?.cancel()
            } catch (_: Throwable) {
            }
            try {
                recognizer?.destroy()
            } catch (_: Throwable) {
            }
            recognizer = null
        }
    }

    // ================================================================ v1.1.5: 인식 서비스 후보·진단

    private fun parseComponent(flat: String?): ComponentName? {
        val s = flat?.trim().orEmpty()
        if (s.isEmpty()) return null
        return try {
            ComponentName.unflattenFromString(s) ?: run {
                val pkg = s.substringBefore('/', "")
                val cls = s.substringAfter('/', "")
                if (pkg.isNotBlank() && cls.isNotBlank()) ComponentName(pkg, cls) else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun recognizerLabel(c: ComponentName): String =
        "${c.className.substringAfterLast('.')} (${c.packageName})"

    @Suppress("DEPRECATION")
    private fun queryRecognitionServices(): List<ComponentName> {
        val out = ArrayList<ComponentName>()
        try {
            val intent = Intent(RecognitionService.SERVICE_INTERFACE)
            val infos: List<ResolveInfo> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.packageManager.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                appContext.packageManager.queryIntentServices(intent, 0)
            }
            for (ri in infos) {
                val si = ri.serviceInfo ?: continue
                if (si.packageName.isNullOrBlank() || si.name.isNullOrBlank()) continue
                out.add(ComponentName(si.packageName, si.name))
            }
        } catch (t: Throwable) {
            Log.w(TAG, "queryIntentServices(RecognitionService) failed: ${t.message}")
        }
        return out
    }

    private fun isSamsungService(c: ComponentName): Boolean {
        val pkg = c.packageName.lowercase()
        return pkg.contains("samsung") || pkg.contains("bixby") ||
            c.className.contains("RecognitionServiceTrampoline", ignoreCase = true)
    }

    /**
     * v1.1.5: 인식 서비스 후보 목록과 우선순위
     *  ① 시스템 기본 (Settings.Secure "voice_recognition_service", 실제 존재하고 삼성 트램폴린이 아닐 때)
     *  ② Google TTS (com.google.android.tts)
     *  ③ Google 앱 (com.google.android.googlequicksearchbox)
     *  ④ Android System Intelligence (com.google.android.as)
     *  ⑤ 기타 제3자
     *  ⑥ 삼성 트램폴린/빅스비
     */
    private fun buildRecognizerCandidates(): List<ComponentName> {
        val queried = queryRecognitionServices()
        val defaultFlat = try {
            Settings.Secure.getString(appContext.contentResolver, "voice_recognition_service")
        } catch (_: Throwable) {
            null
        }
        val defaultComp = parseComponent(defaultFlat)
        val installed = if (queried.isNotEmpty()) queried else listOfNotNull(defaultComp)
        val ordered = ArrayList<ComponentName>()
        if (defaultComp != null && defaultComp in installed && !isSamsungService(defaultComp)) {
            ordered.add(defaultComp)
        }
        fun addMatching(predicate: (ComponentName) -> Boolean) {
            for (c in installed) if (predicate(c) && c !in ordered) ordered.add(c)
        }
        addMatching { it.packageName == "com.google.android.tts" }
        addMatching { it.packageName == "com.google.android.googlequicksearchbox" }
        addMatching { it.packageName == "com.google.android.as" }
        addMatching {
            !isSamsungService(it) &&
                it.packageName != "com.google.android.tts" &&
                it.packageName != "com.google.android.googlequicksearchbox" &&
                it.packageName != "com.google.android.as"
        }
        addMatching { isSamsungService(it) }
        if (defaultComp != null && defaultComp !in ordered) ordered.add(defaultComp)
        Log.i(TAG, "SpeechRecognizer candidates: ${ordered.joinToString(" → ") { recognizerLabel(it) }} (default=$defaultFlat)")
        return ordered
    }

    private fun setSpeechDiagnostics(service: String? = null, error: String? = null) {
        try {
            if (service != null) AgentState.speechService.value = service
            if (error != null) AgentState.lastSpeechError.value = error
        } catch (_: Throwable) {
        }
    }

    private fun speechErrorLabel(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ERROR_NETWORK_TIMEOUT(1)"
        SpeechRecognizer.ERROR_NETWORK -> "ERROR_NETWORK(2)"
        SpeechRecognizer.ERROR_AUDIO -> "ERROR_AUDIO(3)"
        SpeechRecognizer.ERROR_SERVER -> "ERROR_SERVER(4)"
        SpeechRecognizer.ERROR_CLIENT -> "ERROR_CLIENT(5)"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ERROR_SPEECH_TIMEOUT(6)"
        SpeechRecognizer.ERROR_NO_MATCH -> "ERROR_NO_MATCH(7)"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "ERROR_RECOGNIZER_BUSY(8)"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "ERROR_INSUFFICIENT_PERMISSIONS(9)"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "ERROR_LANGUAGE_NOT_SUPPORTED(12)"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "ERROR_LANGUAGE_UNAVAILABLE(13)"
        WATCHDOG_FAILURE_CODE -> "WATCHDOG(-10)"
        NO_SERVICE_FAILURE_CODE -> "NO_SERVICE(-11)"
        CLIENT_FAILURE_CODE -> "CLIENT(-12)"
        SERVICE_ROTATION_FAILURE_CODE -> "SERVICE_ROTATION(-13)"
        else -> "ERROR_$code"
    }

    /**
     * v1.1.5: ERROR_CLIENT(5) / ERROR_LANGUAGE_UNAVAILABLE(12) / ERROR_LANGUAGE_NOT_SUPPORTED(13) /
     * ERROR_AUDIO(3) 등에서 같은 후보만 반복하지 않고 다음 후보로 자동 전환한다.
     */
    private fun rotateCandidate(quiet: Boolean) {
        if (destroyed || muted || busy) return
        if (recognizerCandidates.isEmpty()) recognizerCandidates = buildRecognizerCandidates()
        if (recognizerCandidates.size <= 1) {
            recreateRecognizer()
            scheduleListening(if (quiet) 300L else 600L)
            return
        }
        candidateRotations++
        if (candidateRotations >= recognizerCandidates.size * 2) {
            candidateRotations = 0
            enterSpeechUnavailable(SERVICE_ROTATION_FAILURE_CODE, "모든 음성 인식 서비스 실패")
            return
        }
        candidateIndex = (candidateIndex + 1) % recognizerCandidates.size
        val next = recognizerCandidates[candidateIndex]
        langFallbackTried = false
        Log.i(TAG, "음성 인식 서비스 전환 → ${recognizerLabel(next)} (rotations=$candidateRotations)")
        if (!quiet) {
            try {
                AgentState.addToolLog("음성 인식 서비스 전환 → ${recognizerLabel(next)}")
            } catch (_: Throwable) {
            }
        }
        setSpeechDiagnostics(service = recognizerLabel(next))
        recreateRecognizer()
        scheduleListening(if (quiet) 300L else 500L)
    }

    /** v1.1.2: SpeechRecognizer 실패를 한 곳에서 세고, 3회 연속 실패면 채팅+AudioRecord 감지 모드로 전환한다. */
    private fun registerSpeechFailure(code: Int, label: String) {
        if (destroyed || muted || busy) return
        consecutiveErrors++
        setSpeechDiagnostics(error = speechErrorLabel(code))
        Log.w(TAG, "speech failure #$consecutiveErrors code=$code ($label)")
        if (consecutiveErrors >= SPEECH_FAILURE_LIMIT) {
            enterSpeechUnavailable(code, label)
            return
        }
        reportSpeechError("음성 인식 오류($label, 코드 $code) — 다시 시도합니다. 채팅 입력도 사용할 수 있어요.")
        if (idleStatusAllowed()) {
            try {
                updateStatus("음성 인식 오류 · 채팅 입력 가능", COLOR_ORANGE)
            } catch (_: Throwable) {
            }
        }
        recreateRecognizer()
        scheduleListening(if (consecutiveErrors >= 2) 1200L else 600L)
    }

    private fun enterSpeechUnavailable(code: Int, label: String) {
        if (destroyed) return
        speechUnavailable = true
        cancelListenWatchdog()
        listening = false
        recreateRecognizer()
        val msg = "음성인식 연결 실패 — 채팅으로 입력 가능"
        Log.w(TAG, "SpeechRecognizer unavailable (code=$code $label) — switching to chat + AudioRecord probe")
        reportSpeechError(msg)
        if (idleStatusAllowed()) {
            try {
                updateStatus(msg, COLOR_ORANGE)
            } catch (_: Throwable) {
            }
        }
        startProbe()
        scheduleRecognizerRetry()
    }

    private fun scheduleRecognizerRetry() {
        if (destroyed) return
        try {
            recognizerRetryJob?.cancel()
        } catch (_: Throwable) {
        }
        recognizerRetryJob = scope.launch {
            delay(RECOGNIZER_RETRY_MS)
            mainHandler.post {
                if (destroyed || busy || muted || !speechUnavailable) return@post
                // 재시도 전에 AudioRecord 점유를 놓는다. (stopProbe 가 동기화된 stop + 해제 완료)
                stopProbe()
                speechUnavailable = false
                consecutiveErrors = SPEECH_FAILURE_LIMIT - 1 // 한 번 더 실패하면 곧바로 다시 전환
                // v1.1.5: 다음 후보부터 다시 시도하고, probe 해제 후 280ms 여유를 둔 뒤 시작한다.
                recognizerCandidates = buildRecognizerCandidates()
                if (recognizerCandidates.isNotEmpty()) {
                    candidateIndex = (candidateIndex + 1) % recognizerCandidates.size
                    candidateRotations = 0
                }
                recreateRecognizer()
                scheduleListening(PROBE_HANDOFF_MS + 20L)
            }
        }
    }

    private fun startProbe() {
        if (destroyed || muted || busy) return
        if (voiceProbe != null) return
        val p = VoiceActivityProbe {
            mainHandler.post {
                if (destroyed || muted || busy || !speechUnavailable) return@post
                try {
                    if (idleStatusAllowed()) {
                        updateStatus("🎤 말소리 감지됨 · 음성인식 연결 실패 — 채팅에 입력하세요", COLOR_ORANGE)
                    }
                    AgentState.addToolLog("마이크 소리 감지됨(마이크 정상) · 음성인식 연결 실패 — 채팅 입력 사용")
                } catch (_: Throwable) {
                }
            }
        }
        voiceProbe = p
        p.start()
    }

    private fun stopProbe() {
        val p = voiceProbe
        voiceProbe = null
        if (p != null) {
            try {
                p.stop() // v1.1.5: 동기화된 stop — 마이크를 놓을 때까지(최대 350ms) 기다린다
            } catch (_: Throwable) {
            }
            lastProbeStopAt = SystemClock.uptimeMillis()
        }
    }

    private fun ensureRecognizer(): SpeechRecognizer? {
        val existing = recognizer
        if (existing != null) return existing
        // v1.1.5: 후보를 열거해 우선순위 순서대로 명시 ComponentName 으로 생성한다.
        if (recognizerCandidates.isEmpty()) recognizerCandidates = buildRecognizerCandidates()
        if (recognizerCandidates.isEmpty()) return null
        val comp = recognizerCandidates[candidateIndex % recognizerCandidates.size]
        currentRecognizerComponent = comp
        setSpeechDiagnostics(service = recognizerLabel(comp))
        val r = try {
            SpeechRecognizer.createSpeechRecognizer(appContext, comp)
        } catch (t: Throwable) {
            Log.w(TAG, "SpeechRecognizer create failed (${recognizerLabel(comp)})", t)
            setSpeechDiagnostics(error = "CREATE_FAIL(${comp.packageName})")
            AgentState.recordErrorMessage("음성 인식", "SpeechRecognizer 생성 실패(${recognizerLabel(comp)}): ${t.message ?: t.javaClass.simpleName}")
            null
        } ?: return null
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                // v1.1.5: onReadyForSpeech 에서도 워치독을 재무장(무음 대기 35초)한다.
                armListenWatchdog()
                consecutiveErrors = 0
                silentWatchdogRestarts = 0
                candidateRotations = 0
                currentRecognizerComponent?.let { setSpeechDiagnostics(service = recognizerLabel(it)) }
                if (speechUnavailable) {
                    speechUnavailable = false
                    stopProbe()
                    try {
                        recognizerRetryJob?.cancel()
                    } catch (_: Throwable) {
                    }
                    Log.i(TAG, "SpeechRecognizer recovered")
                }
                if (idleStatusAllowed()) {
                    try {
                        updateStatus("듣는 중", COLOR_GREEN)
                    } catch (_: Throwable) {
                    }
                }
            }

            override fun onBeginningOfSpeech() {
                armListenWatchdog()
            }

            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}

            override fun onError(error: Int) {
                listening = false
                cancelListenWatchdog()
                if (destroyed || muted) return
                if (busy) {
                    // 우리가 cancel() 한 뒤 늦게 도착한 오류 — 무시한다.
                    return
                }
                // 오류로 끝난 발화의 부분 자막 상태를 정리해 다음 발화가 새 턴이 되게 한다.
                try {
                    AgentState.closeTurn()
                } catch (_: Throwable) {
                }
                refreshTranscript()
                onRecognizerError(error)
            }

            override fun onResults(results: Bundle?) {
                listening = false
                cancelListenWatchdog()
                consecutiveErrors = 0
                silentWatchdogRestarts = 0
                candidateRotations = 0
                if (speechUnavailable) {
                    speechUnavailable = false
                    stopProbe()
                }
                // v1.1.5: 일부 인식 서비스는 두 번째 startListening 부터 응답하지 않는다("첫 문장만 인식" 버그).
                //         결과를 받은 뒤 다음 턴 전에 인식기를 재생성한다.
                recreateRecognizer()
                val text = try {
                    results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                } catch (_: Throwable) {
                    ""
                }
                if (!destroyed && !busy && !muted && text.isNotEmpty()) {
                    try {
                        AgentState.setUserText(text)
                        refreshTranscript()
                    } catch (_: Throwable) {
                    }
                    handleUserUtterance(text)
                } else {
                    scheduleListening(300L)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val text = try {
                    partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                } catch (_: Throwable) {
                    ""
                }
                if (destroyed || busy || muted || text.isEmpty()) return
                // 부분 인식이 계속 들어오면 워치독을 미룬다.
                armListenWatchdog()
                consecutiveErrors = 0
                // 자막에 듣는 중인 말을 실시간 표시한다. (실행은 발화가 끝난 뒤에 한다)
                AgentState.setUserText(text)
                refreshTranscript()
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        recognizer = r
        return r
    }

    private fun startListening() {
        if (destroyed || busy || muted || listening || speechUnavailable) return
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            setSpeechDiagnostics(error = speechErrorLabel(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS))
            reportSpeechError("마이크(RECORD_AUDIO) 권한이 없어 음성 인식을 할 수 없어요. 앱에서 마이크 권한을 허용해 주세요. (채팅 입력은 사용할 수 있어요)")
            if (idleStatusAllowed()) setStatusDirect("마이크 권한 필요 · 채팅으로 입력 가능", COLOR_ORANGE)
            return
        }
        // v1.1.5: VoiceActivityProbe 가 아직 살아 있으면 먼저 동기화 해제하고 280ms 여유를 둔다.
        if (voiceProbe != null) {
            stopProbe()
            scheduleListening(PROBE_HANDOFF_MS + 20L)
            return
        }
        if (lastProbeStopAt > 0L) {
            val sinceProbe = SystemClock.uptimeMillis() - lastProbeStopAt
            if (sinceProbe < PROBE_HANDOFF_MS) {
                scheduleListening(PROBE_HANDOFF_MS - sinceProbe + 20L)
                return
            }
        }
        val r = ensureRecognizer()
        if (r == null) {
            if (recognizerCandidates.size > 1 && candidateRotations < recognizerCandidates.size) {
                rotateCandidate(quiet = true)
            } else {
                enterSpeechUnavailable(NO_SERVICE_FAILURE_CODE, "음성 인식 서비스 없음")
            }
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            if (!langFallbackTried) putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // 부분 인식으로 말하는 동안 자막에 듣는 중인 말을 실시간 표시한다.
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
        }
        try {
            r.startListening(intent)
            listening = true
            armListenWatchdog()
        } catch (t: Throwable) {
            Log.w(TAG, "startListening failed", t)
            listening = false
            recreateRecognizer()
            registerSpeechFailure(CLIENT_FAILURE_CODE, "시작 실패: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun onRecognizerError(error: Int) {
        if (destroyed || muted || busy) return
        setSpeechDiagnostics(error = speechErrorLabel(error))
        when (error) {
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                consecutiveErrors = 0
                scheduleListening(250L)
            }
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                recreateRecognizer()
                scheduleListening(450L)
            }
            // v1.1.5: 같은 후보만 반복하지 않고 다음 후보로 자동 전환한다.
            SpeechRecognizer.ERROR_CLIENT,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_AUDIO -> {
                val cur = currentRecognizerComponent?.let { recognizerLabel(it) } ?: "?"
                Log.w(TAG, "speech error ${speechErrorLabel(error)} on $cur — 다음 후보로 전환 시도")
                recreateRecognizer()
                rotateCandidate(quiet = false)
            }
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                handleInsufficientPermissions()
            }
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> {
                recreateRecognizer()
                registerSpeechFailure(error, "인식 서버 오류")
            }
            else -> {
                recreateRecognizer()
                registerSpeechFailure(error, "음성 인식 오류")
            }
        }
    }

    /**
     * v1.1.5: ERROR_INSUFFICIENT_PERMISSIONS(9) — 우리 앱 RECORD_AUDIO 가 이미 있으면
     * 인식 서비스 앱(예: com.google.android.tts, 빅스비)의 마이크 권한/제한 문제임을 안내하고,
     * dead-end 가 되지 않게 다음 후보 전환·재시도(scheduleListening)를 걸어 둔다.
     */
    private fun handleInsufficientPermissions() {
        val comp = currentRecognizerComponent
        val pkg = comp?.packageName
        val svcLabel = comp?.let { recognizerLabel(it) } ?: "음성 인식 서비스"
        val ourGranted = ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val msg = if (ourGranted) {
            "ERROR_INSUFFICIENT_PERMISSIONS(9): 앱의 마이크 권한은 있지만 인식 서비스 '$svcLabel' 앱(${pkg ?: "알 수 없음"})이 마이크를 쓸 수 없어요. " +
                "설정 → 애플리케이션 → ${pkg ?: "음성 인식 앱"} → 권한에서 마이크를 허용해 주세요. 잠시 후 자동으로 다시 시도합니다. (채팅 입력도 사용할 수 있어요)"
        } else {
            "ERROR_INSUFFICIENT_PERMISSIONS(9): 마이크(RECORD_AUDIO) 권한이 없어 음성 인식을 할 수 없어요. 앱에서 마이크 권한을 허용해 주세요. 잠시 후 다시 시도합니다. (채팅 입력은 사용할 수 있어요)"
        }
        reportSpeechError(msg)
        if (idleStatusAllowed()) {
            try {
                updateStatus("음성 인식 권한 오류 · 재시도 대기", COLOR_ORANGE)
            } catch (_: Throwable) {
            }
        }
        recreateRecognizer()
        // 다른 후보가 있으면 다음 후보로 넘기고, 재시도 예약으로 dead-end 를 막는다.
        if (recognizerCandidates.size > 1) {
            candidateIndex = (candidateIndex + 1) % recognizerCandidates.size
            setSpeechDiagnostics(service = recognizerLabel(recognizerCandidates[candidateIndex]))
        }
        scheduleListening(INSUFFICIENT_PERMISSION_RETRY_MS)
    }

    // ================================================================ 사용자 명령 처리

    /** v1.1.2: 모델 로드가 끝날 때까지 기다린다. 로드 실패면 오류 문구를 돌려준다. */
    private suspend fun awaitModelReady(): String? {
        if (modelReady) return null
        loadFailedMessage?.let { return it }
        val ok = withTimeoutOrNull(LOAD_WAIT_TIMEOUT_MS) { modelReadySignal.await() } ?: false
        if (modelReady) return null
        return loadFailedMessage ?: "로컬 모델을 아직 불러오는 중이에요. 잠시 후 다시 시도해 주세요."
    }

    private fun subtitleLingerMs(text: String): Long {
        val len = text.trim().length
        return (4_000L + len * 90L).coerceIn(4_000L, 8_000L)
    }

    private fun handleUserUtterance(text: String) {
        // mainHandler 위에서 호출된다.
        if (destroyed || busy) return
        busy = true
        answerHoldUntil = 0L
        turnCancelled = false
        val myTurn = ++turnSeq
        cancelListenWatchdog()
        stopProbe()
        try {
            if (listening) recognizer?.cancel()
        } catch (_: Throwable) {
        }
        listening = false
        try {
            AgentState.setUserText(text)
            refreshTranscript()
        } catch (_: Throwable) {
        }
        if (!modelReady) {
            setStatusDirect("모델 로딩 중…", COLOR_YELLOW)
            try {
                AgentState.setAgentText("⏳ 로컬 모델을 불러오는 중이에요. 준비되면 바로 처리할게요.")
                refreshTranscript()
            } catch (_: Throwable) {
            }
        } else {
            setStatusDirect("생각 중…", COLOR_BLUE)
        }
        agentJob = scope.launch {
            var finalSay = ""
            try {
                val waitError = awaitModelReady()
                if (waitError != null) {
                    finalSay = "로컬 모델을 불러오지 못했어: ${waitError.take(160)}"
                } else {
                    finalSay = runAgentTurn(text)
                }
            } catch (ce: CancellationException) {
                return@launch
            } catch (t: Throwable) {
                Log.e(TAG, "local agent turn failed", t)
                recordAgentError("로컬 에이전트", t)
                finalSay = "⚠ 오류가 났어: ${(t.message ?: t.javaClass.simpleName).take(120)}"
            }
            if (destroyed || myTurn != turnSeq) return@launch
            if (finalSay.isBlank()) finalSay = "완료했어."
            try {
                AgentState.setAgentText(finalSay)
                refreshTranscript()
            } catch (_: Throwable) {
            }
            lastTurnSummary = "나: ${text.take(60)} / Sky: ${finalSay.replace(Regex("\\s+"), " ").take(80)}"
            completeTurn(finalSay)
        }
    }

    /**
     * v1.1.6: 턴 종료 — TTS 없이 자막/상태로만 답을 보여 주고, 바로 다음 입력을 받는다.
     *  - 자막은 글자 수에 비례해 4~8초 유지(onTurnEnded(lingerMs))
     *  - 상태/알림에는 "답변 · <한 줄 요약>" 을 같은 시간 동안 유지
     *  - 다음 음성 듣기는 TURN_RESUME_DELAY_MS 뒤에 즉시 시작
     */
    private fun completeTurn(finalSay: String) {
        mainHandler.post {
            if (destroyed) return@post
            busy = false
            try {
                AgentState.closeTurn()
            } catch (_: Throwable) {
            }
            val linger = subtitleLingerMs(finalSay)
            try {
                onTurnEnded(linger)
            } catch (_: Throwable) {
            }
            val oneLine = finalSay.replace(Regex("\\s+"), " ").trim()
            if (oneLine.isNotEmpty()) {
                setStatusDirect("답변 · " + oneLine.take(70), COLOR_GREEN)
            }
            answerHoldUntil = SystemClock.uptimeMillis() + linger
            // TTS 발화 대기가 없다 — 답이 뜬 직후 바로 다음 음성/채팅 입력을 받는다.
            mainHandler.postDelayed({
                if (!destroyed && !busy) resumeListeningOnly()
            }, TURN_RESUME_DELAY_MS)
            mainHandler.postDelayed({
                if (destroyed || busy) return@postDelayed
                answerHoldUntil = 0L
                resumeIdleListening()
            }, linger + 30L)
        }
    }

    // ================================================================ 에이전트 루프 (v1.1.6)

    private data class ScreenState(
        val fgName: String,
        val fgPkg: String,
        val elements: String,
        val truncated: Boolean
    )

    private data class Decision(
        val say: String,
        val tool: String,
        val args: JSONObject,
        val hadJson: Boolean
    )

    private data class ToolOutcome(val result: String, val settleMs: Long)

    private suspend fun runAgentTurn(userText: String): String {
        val maxTok = engine.maxTokens().coerceAtLeast(1024)
        // 1) 문맥이 길어졌으면 새 대화로 시작한다. (직전 대화 요약을 프롬프트에 넣는다)
        if (engine.conversationTokens() > (maxTok * COMPACT_THRESHOLD).toInt()) {
            engine.resetConversation()
        }
        val carry = if (engine.conversationTokens() == 0 && lastTurnSummary.isNotBlank()) lastTurnSummary else ""

        toolSteps = 0
        turnHadNativeTool = false
        synchronized(segLock) {
            fullBuf.setLength(0)
            segBuf.setLength(0)
        }

        return if (engine.supportsTools()) {
            runNativeToolTurn(userText, carry)
        } else {
            runJsonPromptTurn(userText, carry, maxTok)
        }
    }

    /**
     * v1.1.6: 네이티브 도구 호출 모드 — LiteRT-LM 이 도구 선언·호출 파싱·실행·결과 전달 루프를
     * 자동으로 처리한다. 첫 사용자 메시지에 최신 화면 목록(+비전 모델이면 512px 화면 캡처)을 넣고,
     * 도구가 실행될 때마다 LocalToolSet 핸들러가 최신 화면 목록을 결과에 붙여 돌려준다.
     */
    private suspend fun runNativeToolTurn(userText: String, carry: String): String {
        val maxTok = engine.maxTokens().coerceAtLeast(1024)
        var image: ByteArray? = if (engine.hasVision()) captureVisionJpeg() else null
        val remaining = maxTok - engine.conversationTokens()
        val state = collectScreenState(chooseElementCount(remaining, reserve = 1100))
        val prompt = buildNativePrompt(userText, state, carry)
        postStatus("생각 중…", COLOR_BLUE)

        var responseText = ""
        var lastError: Throwable? = null
        for (attempt in 0..1) {
            try {
                responseText = sendTurn(prompt, image, streamToSubtitle = true)
                lastError = null
                break
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastError = t
                Log.w(TAG, "native turn attempt $attempt failed", t)
                if (attempt == 0 && isRetryableError(t)) {
                    engine.resetConversation()
                    synchronized(segLock) {
                        fullBuf.setLength(0)
                        segBuf.setLength(0)
                    }
                    toolSteps = 0
                    turnHadNativeTool = false
                    image = null // 새 대화 재시도에는 이미지를 다시 넣지 않는다(토큰 절약)
                    postStatus("생각 중…", COLOR_BLUE)
                    continue
                }
                break
            }
        }
        if (lastError != null) {
            recordAgentError("로컬 LLM 추론", lastError)
            return friendlyError(lastError)
        }

        var finalSay = finalSegment(responseText)
        // 네이티브 도구를 하나도 쓰지 않았는데 응답이 JSON/표현식 도구 호출이면 직접 실행해 이어 간다.
        if (!turnHadNativeTool) {
            val decision = parseDecision(responseText)
            if (decision.tool.isNotBlank() && decision.tool.lowercase() !in DONE_TOOLS) {
                finalSay = runFallbackToolFollowups(decision, finalSay)
            } else if (decision.say.isNotBlank() && finalSay.isBlank()) {
                finalSay = decision.say
            }
        }
        if (finalSay.isBlank()) {
            finalSay = if (turnHadNativeTool || toolSteps > 0) "완료했어." else "무슨 뜻인지 잘 모르겠어. 다시 말해 줄래?"
        }
        recordLocalTask(userText, finalSay)
        return finalSay
    }

    /**
     * v1.1.6: 네이티브 도구 호출 없이 JSON/표현식으로 답한 경우의 폴백 루프.
     * 최대 MAX_FALLBACK_STEPS 번 도구를 실행하고 결과+새 화면을 같은 대화에 보내 이어 간다.
     */
    private suspend fun runFallbackToolFollowups(first: Decision, firstSay: String): String {
        var decision = first
        var lastSay = firstSay.ifBlank { decision.say }
        val history = ArrayList<String>()
        for (i in 1..MAX_FALLBACK_STEPS) {
            if (destroyed || turnCancelled) break
            val tool = decision.tool.trim().lowercase()
            if (tool.isEmpty() || tool in DONE_TOOLS) break
            if (toolSteps >= MAX_TOOL_STEPS) break
            toolSteps++
            turnHadNativeTool = true
            postStatus("실행 중: ${toolLabel(tool)}", COLOR_BLUE)
            val outcome = try {
                executeTool(tool, decision.args)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "fallback tool $tool failed", t)
                ToolOutcome("도구 오류: ${t.message ?: t.javaClass.simpleName}", 0L)
            }
            if (outcome.settleMs > 0L) delay(outcome.settleMs)
            try {
                AgentState.addToolLog("$tool → ${outcome.result.take(70)}")
            } catch (_: Throwable) {
            }
            history.add("$i) $tool(${compactArgs(decision.args)}) → ${outcome.result.take(90)}")
            val remaining = engine.maxTokens() - engine.conversationTokens()
            val state = collectScreenState(chooseElementCount(remaining, reserve = 900))
            val followup = buildJsonFollowupPrompt(history, state)
            postStatus("생각 중…", COLOR_BLUE)
            val raw = try {
                sendTurn(followup, null, streamToSubtitle = false)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "fallback followup failed", t)
                break
            }
            val next = parseDecision(raw)
            if (next.say.isNotBlank()) {
                lastSay = next.say
                try {
                    AgentState.setAgentText(lastSay)
                    refreshTranscript()
                } catch (_: Throwable) {
                }
            }
            decision = next
        }
        return lastSay
    }

    /**
     * v1.1.6: 도구 호출을 지원하지 않는 모델(예: Gemma 3 1B)용 JSON 프롬프트 루프.
     * 관대한 파서(parseDecision)로 JSON·표현식·키워드·Gemma 호출 형식까지 해석한다.
     */
    private suspend fun runJsonPromptTurn(userText: String, carry: String, maxTok: Int): String {
        val history = ArrayList<String>()
        var lastSay = ""
        var hadError = false
        var image: ByteArray? = if (engine.hasVision()) captureVisionJpeg() else null
        for (step in 1..MAX_JSON_STEPS) {
            if (destroyed || turnCancelled) break
            postStatus("생각 중…", COLOR_BLUE)
            val remaining = maxTok - engine.conversationTokens()
            val state = collectScreenState(chooseElementCount(remaining, reserve = 700))
            val prompt = if (step == 1) {
                buildJsonFirstPrompt(userText, state, carry)
            } else {
                buildJsonFollowupPrompt(history, state)
            }
            var raw: String? = null
            try {
                raw = sendTurn(prompt, if (step == 1) image else null, streamToSubtitle = false)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "json turn step $step failed", t)
                if (step == 1) {
                    engine.resetConversation()
                    image = null
                    try {
                        val st2 = collectScreenState(chooseElementCount(maxTok, reserve = 700))
                        raw = sendTurn(buildJsonFirstPrompt(userText, st2, lastTurnSummary), null, streamToSubtitle = false)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t2: Throwable) {
                        recordAgentError("로컬 LLM 추론", t2)
                        return friendlyError(t2)
                    }
                } else {
                    hadError = true
                    if (lastSay.isBlank()) {
                        recordAgentError("로컬 LLM 추론", t)
                        return friendlyError(t)
                    }
                    break
                }
            }
            if (raw == null) break
            val decision = parseDecision(raw)
            val say = decision.say.trim()
            if (say.isNotEmpty()) {
                lastSay = say
                try {
                    AgentState.setAgentText(say)
                    refreshTranscript()
                } catch (_: Throwable) {
                }
            }
            val tool = decision.tool.trim().lowercase()
            if (tool.isEmpty() || tool in DONE_TOOLS) break
            if (step >= MAX_JSON_STEPS) break
            postStatus("실행 중: ${toolLabel(tool)}", COLOR_BLUE)
            val outcome = try {
                executeTool(tool, decision.args)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "json tool $tool failed", t)
                ToolOutcome("도구 오류: ${t.message ?: t.javaClass.simpleName}", 0L)
            }
            if (outcome.settleMs > 0L) delay(outcome.settleMs)
            try {
                AgentState.addToolLog("$tool → ${outcome.result.take(70)}")
            } catch (_: Throwable) {
            }
            history.add("$step) $tool(${compactArgs(decision.args)}) → ${outcome.result.take(90)}")
        }
        recordLocalTask(userText, lastSay, history, hadError)
        return lastSay
    }

    private fun isRetryableError(t: Throwable): Boolean {
        if (t is LocalLlmException) {
            return t.kind == LocalLlmException.Kind.INPUT_TOO_LONG ||
                t.kind == LocalLlmException.Kind.TOOL_ERROR ||
                t.kind == LocalLlmException.Kind.OTHER
        }
        val m = (t.message ?: "").lowercase()
        return m.contains("too long") || m.contains("token") || m.contains("tool") || m.contains("exceed")
    }

    private fun friendlyError(t: Throwable): String {
        val m = t.message?.trim().orEmpty()
        return when {
            t is LocalLlmException && t.kind == LocalLlmException.Kind.TIMEOUT ->
                "답이 너무 오래 걸려서 멈췄어. 다시 시도해 줄래?"
            t is LocalLlmException && t.kind == LocalLlmException.Kind.TOOL_ERROR ->
                "도구를 부르다 문제가 생겼어. 다시 시도해 줄래?"
            m.isNotBlank() -> "로컬 모델 오류: ${m.take(120)}"
            else -> "로컬 모델 오류가 났어."
        }
    }

    /**
     * v1.1.4: 로컬 LLM 모드 작업 턴이 끝나면 사용자 요청 + 결과 요약을 최근 작업 이력(TaskMemory)에 자동 저장한다.
     */
    private fun recordLocalTask(userText: String, finalSay: String, history: List<String> = emptyList(), hadError: Boolean = false) {
        try {
            val store = AgentMemoryStore.get(appContext)
            val status = if (hadError) "실패" else "완료"
            val detail = finalSay.trim().replace(Regex("\\s+"), " ").take(90)
            val flow = history.joinToString(" → ") { h ->
                h.substringAfter(") ", "").substringBefore("(").substringBefore(" →").trim().take(18)
            }.take(80)
            val result = buildString {
                append(status)
                if (detail.isNotEmpty()) append(" · ").append(detail)
                if (flow.isNotEmpty()) append(" (").append(flow).append(")")
            }
            store.recordTask(userText, result, success = !hadError)
        } catch (_: Throwable) {
        }
    }

    // ================================================================ 스트리밍 텍스트

    private suspend fun sendTurn(prompt: String, imageJpeg: ByteArray?, streamToSubtitle: Boolean): String {
        synchronized(segLock) {
            segBuf.setLength(0)
        }
        return engine.send(
            text = prompt,
            imageJpeg = imageJpeg,
            timeoutMs = LocalLlmEngine.DEFAULT_TURN_TIMEOUT_MS
        ) { chunk ->
            onModelDelta(chunk, streamToSubtitle)
        }
    }

    private fun onModelDelta(chunk: String, streamToSubtitle: Boolean) {
        synchronized(segLock) {
            segBuf.append(chunk)
            fullBuf.append(chunk)
        }
        if (!streamToSubtitle) return
        val now = SystemClock.uptimeMillis()
        if (now - lastLiveUiAt < 130L) return
        lastLiveUiAt = now
        val live = synchronized(segLock) { cleanModelText(segBuf.toString()) }
        if (live.isBlank()) return
        mainHandler.post {
            if (destroyed || !busy) return@post
            try {
                AgentState.setAgentText(live.take(400))
                refreshTranscript()
            } catch (_: Throwable) {
            }
        }
    }

    /** 도구 실행 직후의 새 말(최종 답변)을 우선하고, 없으면 전체 응답을 쓴다. */
    private fun finalSegment(fullResponse: String): String {
        val seg = synchronized(segLock) { cleanModelText(segBuf.toString()) }.trim()
        if (seg.isNotBlank()) return seg
        return cleanModelText(fullResponse).trim()
    }

    /**
     * v1.1.6: 모델 출력에서 thought 채널·도구 호출 원문·제어 토큰·마크다운 펜스를 걷어 낸다.
     * 스트리밍 중 잘린 토큰 꼬리("<|chan" 등)도 함께 정리한다.
     */
    private fun cleanModelText(raw: String): String {
        if (raw.isEmpty()) return ""
        var s = raw
        // 추론/채널 블록: <|channel>thought ... <channel|>
        s = Regex("<\\|channel>[\\s\\S]*?<channel\\|>").replace(s, "")
        val chStart = s.indexOf("<|channel>")
        if (chStart >= 0) {
            val end = s.indexOf("<channel|>", chStart)
            s = if (end >= 0) s.removeRange(chStart, end + "<channel|>".length) else s.substring(0, chStart)
        }
        // 도구 호출 원문은 자막에 보여 주지 않는다.
        s = Regex("<\\|tool_call>[\\s\\S]*?<tool_call\\|>").replace(s, "")
        // 남은 제어 토큰
        s = Regex("<\\|[^>|\\n]{1,24}\\|>").replace(s, " ")
        s = Regex("<\\|?turn\\|?>").replace(s, " ")
        s = s.replace("<turn|>", " ")
        // 마크다운 코드 펜스·제목·굵게
        s = s.replace("```json", "").replace("```", "")
        s = Regex("(?m)^\\s{0,3}#{1,6}\\s*").replace(s, "")
        s = s.replace("**", "").replace("__", "")
        // 스트리밍 중 잘린 제어 토큰 꼬리
        val tail = Regex("<[^>]{0,24}$").find(s)
        if (tail != null) {
            val tv = tail.value
            if (tv.startsWith("<|") || tv.startsWith("<t") || tv.startsWith("<c")) {
                s = s.substring(0, tail.range.first)
            }
        }
        s = s.trim()
        if (s.startsWith("Sky:")) s = s.removePrefix("Sky:").trim()
        if (s.startsWith("Sky ·")) s = s.removePrefix("Sky ·").trim()
        s = s.replace(Regex("[ \\t]+"), " ").replace(Regex("\\n{3,}"), "\n\n").trim()
        return s
    }

    // ================================================================ 프롬프트·화면 상태

    /** 남은 토큰에 맞춰 화면 요소 개수를 고른다(요소 1줄 ≈ 15토큰). */
    private fun chooseElementCount(remainingTokens: Int, reserve: Int): Int {
        val avail = remainingTokens - reserve
        return when {
            avail > 2200 -> 24
            avail > 1600 -> 18
            avail > 1100 -> 12
            avail > 650 -> 8
            avail > 300 -> 4
            else -> 0
        }
    }

    /** v1.1.4: 로컬 프롬프트용 짧은 기억 줄. 꺼져 있거나 오류면 빈 목록. */
    private fun buildMemoryLines(userText: String, maxItems: Int): List<String> = try {
        AgentMemoryStore.get(appContext).buildLocalMemoryLines(userText, maxItems)
    } catch (_: Throwable) {
        emptyList()
    }

    private fun collectScreenState(maxElements: Int): ScreenState {
        var fgName = ""
        var fgPkg = ""
        var elementsText = ""
        var truncated = false
        val svc = SkyAccessibilityService.instance
        if (svc != null) {
            try {
                val fg = svc.foregroundAppInfo()
                if (fg != null) {
                    fgPkg = fg.first
                    fgName = fg.second
                }
            } catch (_: Throwable) {
            }
            try {
                val want = maxElements.coerceIn(0, 32)
                if (want > 0) {
                    val arr = svc.uiElementsArray(want + 1)
                    val total = arr.length()
                    if (total > want) truncated = true
                    val limit = minOf(total, want)
                    val sb = StringBuilder()
                    for (i in 0 until limit) {
                        val o = arr.optJSONObject(i) ?: continue
                        val txt = o.optString("text", "").ifBlank { o.optString("desc", "") }
                            .replace(Regex("\\s+"), " ").trim()
                        if (txt.isBlank()) continue
                        val type = o.optString("type", "text")
                        val center = o.optJSONArray("center")
                        val x = center?.optInt(0, 0) ?: 0
                        val y = center?.optInt(1, 0) ?: 0
                        val w = o.optInt("w", 0)
                        val h = o.optInt("h", 0)
                        val kind = when (type) {
                            "input" -> "입력"
                            "button" -> "버튼"
                            else -> "글자"
                        }
                        if (sb.isNotEmpty()) sb.append('\n')
                        sb.append(o.optInt("i", i)).append('|').append(txt.take(14)).append('|')
                            .append(x).append(',').append(y).append('|')
                            .append(w).append('x').append(h).append('|').append(kind)
                    }
                    elementsText = sb.toString()
                } else {
                    truncated = true
                }
            } catch (_: Throwable) {
            }
        }
        return ScreenState(fgName.ifBlank { "알 수 없음" }, fgPkg, elementsText, truncated)
    }

    private fun buildNativePrompt(userText: String, state: ScreenState, carry: String): String {
        val sb = StringBuilder()
        sb.append("[요청] ").append(userText.take(300)).append('\n')
        if (carry.isNotBlank()) sb.append("[직전 대화] ").append(carry.take(160)).append('\n')
        val mem = buildMemoryLines(userText, 4)
        if (mem.isNotEmpty()) {
            sb.append("[기억]\n")
            for (m in mem) sb.append("- ").append(m.take(80)).append('\n')
        }
        sb.append("[화면] 앱: ").append(state.fgName)
        if (state.elements.isNotBlank()) {
            sb.append('\n').append("번호|글자|중심x,y|w x h|종류\n").append(state.elements)
            if (state.truncated) sb.append("\n(요소가 더 있으면 swipe로 스크롤)")
        } else {
            sb.append(" · 화면에서 읽을 수 있는 요소가 없어요. 화면 이미지를 보거나 기다려 보세요.")
        }
        return sb.toString()
    }

    private fun buildJsonFirstPrompt(userText: String, state: ScreenState, carry: String): String {
        val sb = StringBuilder()
        sb.append("[요청] ").append(userText.take(300)).append('\n')
        if (carry.isNotBlank()) sb.append("[직전 대화] ").append(carry.take(160)).append('\n')
        val mem = buildMemoryLines(userText, 4)
        if (mem.isNotEmpty()) {
            sb.append("[기억]\n")
            for (m in mem) sb.append("- ").append(m.take(80)).append('\n')
        }
        sb.append("[화면] 앱: ").append(state.fgName)
        if (state.elements.isNotBlank()) {
            sb.append('\n').append("번호|글자|중심x,y|w x h|종류\n").append(state.elements)
            if (state.truncated) sb.append("\n(요소가 더 있으면 swipe로 스크롤)")
        } else {
            sb.append(" · 화면에서 읽을 수 있는 요소가 없어요")
        }
        sb.append("\nJSON 하나만:")
        return sb.toString()
    }

    private fun buildJsonFollowupPrompt(history: List<String>, state: ScreenState): String {
        val sb = StringBuilder()
        sb.append("[화면] 앱: ").append(state.fgName)
        if (state.elements.isNotBlank()) {
            sb.append('\n').append("번호|글자|중심x,y|w x h|종류\n").append(state.elements)
            if (state.truncated) sb.append("\n(요소가 더 있으면 swipe로 스크롤)")
        } else {
            sb.append(" · 화면에서 읽을 수 있는 요소가 없어요")
        }
        if (history.isNotEmpty()) {
            sb.append("\n[이전]\n")
            for (h in history.takeLast(3)) sb.append(h).append('\n')
        }
        sb.append("JSON 하나만:")
        return sb.toString()
    }

    private fun compactArgs(a: JSONObject): String {
        val sb = StringBuilder()
        val keys = a.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (sb.isNotEmpty()) sb.append(',')
            sb.append(k).append('=').append(a.opt(k)?.toString()?.take(24) ?: "")
        }
        return sb.toString().take(70)
    }

    private fun buildToolResultText(result: String): String {
        val remaining = engine.maxTokens() - engine.conversationTokens()
        val maxEl = chooseElementCount(remaining, reserve = 650)
        val state = collectScreenState(maxEl)
        val sb = StringBuilder()
        sb.append("결과: ").append(result.replace(Regex("\\s+"), " ").trim().take(220))
        sb.append('\n').append("[화면] 앱: ").append(state.fgName)
        if (state.elements.isNotBlank()) {
            sb.append('\n').append("번호|글자|중심x,y|w x h|종류\n").append(state.elements)
            if (state.truncated) sb.append("\n(요소가 더 있으면 swipe로 스크롤)")
        } else {
            sb.append(" · 화면에서 읽을 수 있는 요소가 없어요")
        }
        return sb.toString()
    }

    // ================================================================ 응답 JSON 파싱

    private fun parseDecision(raw: String): Decision {
        val text = raw.trim()
        if (text.isEmpty()) return Decision("", "done", JSONObject(), false)
        // v1.1.6: Gemma 네이티브 형식(<|tool_call>call:name{...}<tool_call|>)이 텍스트로 새어 나온 경우
        parseGemmaToolCall(text)?.let { return it }
        val cleaned = cleanModelText(text).trim()
        if (cleaned.isEmpty()) return Decision("", "done", JSONObject(), false)
        val jsonText = extractJsonObject(cleaned)
        if (jsonText != null) {
            val obj = tryParseJson(jsonText)
            if (obj != null) {
                val say = obj.optString("say", "").ifBlank { obj.optString("message", "") }.trim()
                var tool = ""
                var args: JSONObject? = null
                val toolVal = obj.opt("tool") ?: obj.opt("action") ?: obj.opt("function")
                when (toolVal) {
                    is String -> tool = toolVal
                    is JSONObject -> {
                        tool = toolVal.optString("name", toolVal.optString("tool", ""))
                        args = toolVal.optJSONObject("args")
                            ?: toolVal.optJSONObject("arguments")
                            ?: toolVal.optJSONObject("parameters")
                    }
                }
                if (tool.isBlank()) tool = obj.optString("name", "")
                if (args == null) {
                    args = obj.optJSONObject("args")
                        ?: obj.optJSONObject("arguments")
                        ?: obj.optJSONObject("parameters")
                }
                if (args == null) {
                    // 인자를 최상위 키로 바로 쓴 경우 (예: {"tool":"tap","x":500,"y":800})
                    val top = JSONObject()
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k == "say" || k == "tool" || k == "action" || k == "function" ||
                            k == "message" || k == "name"
                        ) continue
                        top.put(k, obj.opt(k))
                    }
                    args = top
                }
                val d = Decision(say, tool.trim(), args ?: JSONObject(), true)
                if (d.tool.isBlank() || d.tool.lowercase() in DONE_TOOLS) {
                    // 도구 없이 답만 온 경우에도, 그 문장이 명령형이면 키워드 폴백으로 도구를 뽑아 본다.
                    keywordFallback(say)?.let { return it }
                }
                return d
            }
        }
        // v1.1.2: JSON 이 아니어도 모델이 도구 호출식(예: open_app(app_name="카카오톡"))을 쓴 경우를 해석한다.
        parseToolCallExpression(cleaned)?.let { return it }
        // v1.1.2: 평문 응답이 짧은 명령형 문장이면 키워드로 도구를 추출해 실제로 실행한다.
        keywordFallback(cleaned)?.let { return it }
        // 그 밖에는 글자 전체를 답변으로 본다.
        return Decision(cleaned.take(300), "done", JSONObject(), false)
    }

    /** v1.1.6: Gemma 도구 호출 원문(`<|tool_call>call:open_app{app_name:<|"|>카카오톡<|"|>}<tool_call|>`) 해석. */
    private fun parseGemmaToolCall(text: String): Decision? {
        val m = GEMMA_CALL_REGEX.find(text) ?: return null
        val tool = m.groupValues[1].trim()
        val inner = m.groupValues[2].trim()
        val args = parseGemmaArgs(inner)
        val before = cleanModelText(text.substring(0, m.range.first)).trim()
        val say = if (before.isNotEmpty() && before.length <= 60) before else ""
        return Decision(say, tool, args, true)
    }

    private fun parseGemmaArgs(inner: String): JSONObject {
        val args = JSONObject()
        if (inner.isBlank()) return args
        val parts = ArrayList<String>()
        val sb = StringBuilder()
        var inStr = false
        var i = 0
        while (i < inner.length) {
            if (inner.startsWith(GEMMA_QUOTE, i)) {
                inStr = !inStr
                sb.append(GEMMA_QUOTE)
                i += GEMMA_QUOTE.length
                continue
            }
            val c = inner[i]
            if (c == ',' && !inStr) {
                parts.add(sb.toString())
                sb.setLength(0)
            } else {
                sb.append(c)
            }
            i++
        }
        if (sb.isNotEmpty()) parts.add(sb.toString())
        for (p in parts) {
            val idx = p.indexOf(':')
            if (idx <= 0) continue
            val k = p.substring(0, idx).trim()
            val rawV = p.substring(idx + 1).trim()
            val v = if (rawV.startsWith(GEMMA_QUOTE) && rawV.endsWith(GEMMA_QUOTE) && rawV.length >= GEMMA_QUOTE.length * 2) {
                rawV.substring(GEMMA_QUOTE.length, rawV.length - GEMMA_QUOTE.length)
            } else {
                rawV
            }
            putParsedArg(args, k, v)
        }
        return args
    }

    /** v1.1.2: 괄호형 도구 호출식 해석 — open_app(app_name="카카오톡"), tap(500, 800) 등. */
    private fun parseToolCallExpression(text: String): Decision? {
        val m = TOOL_CALL_REGEX.find(text) ?: return null
        val tool = m.groupValues[1].trim()
        val inner = m.groupValues[2].trim()
        val args = JSONObject()
        if (inner.isNotEmpty()) {
            val parts = splitArgs(inner)
            var positional = 0
            for (p in parts) {
                val kv = Regex("^\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*[:=]\\s*(.+?)\\s*$").matchEntire(p)
                if (kv != null) {
                    putParsedArg(args, kv.groupValues[1], kv.groupValues[2])
                } else {
                    val v = p.trim().trim('"', '\'')
                    when (tool.lowercase()) {
                        "open_app" -> args.put(if (positional == 0) "app_name" else "package_name", v)
                        "tap_text" -> if (positional == 0) args.put("text", v) else args.put("index", v.toIntOrNull() ?: 0)
                        "input_text" -> if (positional == 0) args.put("text", v) else args.put("submit", v.toBoolean())
                        "tap" -> if (positional == 0) args.put("x", v.toDoubleOrNull() ?: 0.0) else args.put("y", v.toDoubleOrNull() ?: 0.0)
                        "swipe" -> when (positional) {
                            0 -> args.put("x1", v.toDoubleOrNull() ?: 0.0)
                            1 -> args.put("y1", v.toDoubleOrNull() ?: 0.0)
                            2 -> args.put("x2", v.toDoubleOrNull() ?: 0.0)
                            else -> args.put("y2", v.toDoubleOrNull() ?: 0.0)
                        }
                        "wait" -> args.put("duration_ms", v.toLongOrNull() ?: 800L)
                        else -> {}
                    }
                    positional++
                }
            }
        }
        val prefixSay = text.substring(0, m.range.first).trim().trim('"', '\'')
        val say = if (prefixSay.isNotEmpty() && prefixSay.length <= 40) cleanModelText(prefixSay) else ""
        return Decision(say, tool, args, false)
    }

    private fun splitArgs(inner: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var quote: Char? = null
        for (c in inner) {
            when {
                quote != null -> {
                    sb.append(c)
                    if (c == quote) quote = null
                }
                c == '"' || c == '\'' -> {
                    quote = c
                    sb.append(c)
                }
                c == ',' -> {
                    out.add(sb.toString())
                    sb.setLength(0)
                }
                else -> sb.append(c)
            }
        }
        if (sb.isNotEmpty()) out.add(sb.toString())
        return out
    }

    private fun putParsedArg(args: JSONObject, key: String, rawValue: String) {
        val v = rawValue.trim().trim('"', '\'')
        when {
            v.equals("true", true) -> args.put(key, true)
            v.equals("false", true) -> args.put(key, false)
            else -> {
                val asLong = v.toLongOrNull()
                val asDouble = v.toDoubleOrNull()
                when {
                    key in setOf("x", "y", "x1", "y1", "x2", "y2", "width", "height", "cx", "cy", "start_x", "start_y", "end_x", "end_y") ->
                        args.put(key, asDouble ?: 0.0)
                    asLong != null -> args.put(key, asLong)
                    else -> args.put(key, v)
                }
            }
        }
    }

    /**
     * v1.1.2: 소형 모델이 JSON 대신 짧은 명령형 문장만 뱉었을 때를 위한 보수적 키워드 폴백.
     * "카카오톡 열어", "뒤로 가", "검색 눌러", "날씨 검색" 같은 명확한 명령만 도구로 바꾼다.
     */
    private fun keywordFallback(raw: String): Decision? {
        val t = cleanModelText(raw).trim('*', '-', '·').trim()
        if (t.isEmpty() || t.length > 40) return null
        if (t.endsWith("?") || t.endsWith("까요") || t.endsWith("요?")) return null
        if (Regex("^(뒤로|뒤로\\s?가|백)(\\s?(가|가기|돌아가|돌아가기))?$").matches(t)) {
            return Decision("뒤로 갈게", "back", JSONObject(), false)
        }
        if (Regex("^(홈|바탕\\s?화면|홈\\s?화면)(으로)?(\\s?(가|가기|이동|이동하기|돌아가))?$").matches(t)) {
            return Decision("홈으로 갈게", "home", JSONObject(), false)
        }
        // "OO(앱|어플)? (을|를)? 열어/틀어/켜/실행"
        val open = Regex("^(?:앱\\s?)?(.{1,20}?)\\s?(?:앱|어플)?\\s?(?:을|를)?\\s?(?:열어줘|열어|열기|틀어줘|틀어|틀기|켜줘|켜기|실행해줘|실행|열자)$")
            .matchEntire(t)
        if (open != null) {
            val app = open.groupValues[1].trim().removeSuffix("앱").trim()
            if (app.length >= 2 && app !in NON_TARGETS) {
                return Decision("$app 열게", "open_app", JSONObject().put("app_name", app), false)
            }
        }
        // "OO (버튼|창)? (을|를)? 눌러/클릭/탭"
        val tap = Regex("^(.{1,15}?)\\s?(?:버튼|창|아이콘|탭)?\\s?(?:을|를)?\\s?(?:눌러줘|눌러|누르기|클릭해줘|클릭하고|클릭|탭해줘|탭)$")
            .matchEntire(t)
        if (tap != null) {
            val target = tap.groupValues[1].trim().removeSuffix("창").removeSuffix("버튼").trim()
            if (target.isNotEmpty() && target !in NON_TARGETS) {
                return Decision("$target 누를게", "tap_text", JSONObject().put("text", target), false)
            }
        }
        // "OO 검색" / "검색창에 OO 입력"
        val search = Regex("^(?:검색창에|입력창에)?\\s*(.{1,25}?)\\s?(?:을|를)?\\s?(?:검색해줘|검색해|검색|입력해줘|입력)$")
            .matchEntire(t)
        if (search != null && (t.contains("검색") || t.contains("입력"))) {
            val q = search.groupValues[1].trim().trim('"', '\'')
            if (q.isNotEmpty() && q !in NON_TARGETS) {
                return Decision("$q 입력할게", "input_text", JSONObject().put("text", q).put("submit", true), false)
            }
        }
        return null
    }

    private fun extractJsonObject(text: String): String? {
        var start = text.indexOf('{')
        while (start >= 0) {
            var depth = 0
            var inStr = false
            var escape = false
            var quote = '"'
            var end = -1
            for (i in start until text.length) {
                val c = text[i]
                if (inStr) {
                    if (escape) escape = false
                    else if (c == '\\') escape = true
                    else if (c == quote) inStr = false
                } else {
                    when (c) {
                        '"', '\'' -> {
                            inStr = true
                            quote = c
                        }
                        '{' -> depth++
                        '}' -> {
                            depth--
                            if (depth == 0) {
                                end = i
                                break
                            }
                        }
                    }
                }
            }
            if (end > start) return text.substring(start, end + 1)
            start = text.indexOf('{', start + 1)
        }
        return null
    }

    private fun tryParseJson(s: String): JSONObject? {
        try {
            return JSONObject(s)
        } catch (_: Throwable) {
        }
        try {
            var fixed = s
                .replace('\u201C', '"')
                .replace('\u201D', '"')
                .replace('\u2018', '\'')
                .replace('\u2019', '\'')
            // 끝 쉼표 제거
            fixed = Regex(",\\s*([}\\]])").replace(fixed, "$1")
            // 따옴표 없는 키: {say: "..."} → {"say": "..."}
            fixed = Regex("([,{]\\s*)([A-Za-z_][A-Za-z0-9_]*)\\s*:").replace(fixed) { m ->
                m.groupValues[1] + "\"" + m.groupValues[2] + "\":"
            }
            try {
                return JSONObject(fixed)
            } catch (_: Throwable) {
            }
            // 작은따옴표를 큰따옴표로
            try {
                return JSONObject(fixed.replace('\'', '"'))
            } catch (_: Throwable) {
            }
        } catch (_: Throwable) {
        }
        return null
    }

    // ================================================================ 도구 실행

    /** v1.1.6: 네이티브 도구(LocalToolSet) 호출을 받아 실행하고, 결과+최신 화면을 모델에 돌려준다. */
    private val toolBridge = object : LocalToolSet.Handler {
        override fun openApp(appName: String): String =
            runToolSync("open_app", JSONObject().put("app_name", appName))

        override fun tapText(text: String): String =
            runToolSync("tap_text", JSONObject().put("text", text))

        override fun tap(x: Int, y: Int): String =
            runToolSync("tap", JSONObject().put("x", x.toDouble()).put("y", y.toDouble()))

        override fun inputText(text: String, submit: Boolean): String =
            runToolSync("input_text", JSONObject().put("text", text).put("submit", submit))

        override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int): String =
            runToolSync(
                "swipe",
                JSONObject().put("x1", x1.toDouble()).put("y1", y1.toDouble())
                    .put("x2", x2.toDouble()).put("y2", y2.toDouble())
            )

        override fun back(): String = runToolSync("back", JSONObject())

        override fun home(): String = runToolSync("home", JSONObject())

        override fun waitMs(ms: Int): String =
            runToolSync("wait", JSONObject().put("duration_ms", ms.toLong().coerceIn(100L, 5000L)))

        override fun highlight(x: Int, y: Int, label: String): String =
            runToolSync("highlight_screen", JSONObject().put("x", x.toDouble()).put("y", y.toDouble()).put("label", label))

        override fun remember(content: String): String =
            runToolSync("remember_memory", JSONObject().put("content", content))

        override fun forget(query: String): String =
            runToolSync("forget_memory", JSONObject().put("query", query))
    }

    /**
     * v1.1.6: 네이티브 도구 실행. LiteRT-LM 의 JNI 콜백 스레드에서 호출되므로 runBlocking 으로
     * 접근성 도구(제스처·화면 읽기)를 동기 실행하고, 결과 문자열에 최신 화면 ui_elements 를 붙인다.
     */
    private fun runToolSync(tool: String, args: JSONObject): String {
        if (destroyed || turnCancelled) return "중단됨"
        if (toolSteps >= MAX_TOOL_STEPS) {
            return "도구 호출 한도(${MAX_TOOL_STEPS}단계)에 도달했다. 더 이상 도구를 부르지 말고 지금까지 한 일과 결과를 사용자에게 짧게 말하라."
        }
        toolSteps++
        turnHadNativeTool = true
        // 도구 호출 전에 나온 말("네이버 지도 열게")은 스트리밍으로 보여 준 뒤 지우고,
        // 도구 실행 뒤에 오는 말을 최종 답변으로 삼는다.
        synchronized(segLock) {
            segBuf.setLength(0)
        }
        postStatus("실행 중: ${toolLabel(tool)}", COLOR_BLUE)
        val outcome = try {
            runBlocking(Dispatchers.IO) { executeTool(tool, args) }
        } catch (ce: CancellationException) {
            return "중단됨"
        } catch (t: Throwable) {
            Log.w(TAG, "tool $tool failed", t)
            ToolOutcome("도구 오류: ${t.message ?: t.javaClass.simpleName}", 0L)
        }
        if (outcome.settleMs > 0L) {
            try {
                runBlocking { delay(outcome.settleMs) }
            } catch (_: Throwable) {
            }
        }
        synchronized(segLock) {
            segBuf.setLength(0)
        }
        try {
            AgentState.addToolLog("$tool → ${outcome.result.take(70)}")
        } catch (_: Throwable) {
        }
        postStatus("생각 중…", COLOR_BLUE)
        return buildToolResultText(outcome.result)
    }

    private suspend fun executeTool(tool: String, a: JSONObject): ToolOutcome {
        val t = when (tool) {
            "click", "tap" -> "tap"
            "tap_text", "click_text", "taptext" -> "tap_text"
            "swipe", "scroll", "drag" -> "swipe"
            "input_text", "type_text", "input", "type" -> "input_text"
            "open_app", "openapp", "launch_app" -> "open_app"
            "back", "press_back" -> "back"
            "home", "press_home" -> "home"
            "highlight_screen", "highlight", "show_highlight" -> "highlight_screen"
            "clear_highlights", "clear_highlight" -> "clear_highlights"
            "remember_memory", "remember", "save_memory", "remember_fact" -> "remember_memory"
            "forget_memory", "forget", "delete_memory", "forget_fact" -> "forget_memory"
            "wait", "sleep" -> "wait"
            else -> tool
        }
        when (t) {
            // v1.1.4: 영구 메모리 도구 — 접근성 서비스 없이도 동작한다.
            "remember_memory" -> {
                val content = a.optString("content", "")
                    .ifBlank { a.optString("text", "") }
                    .ifBlank { a.optString("fact", "") }
                    .ifBlank { a.optString("memory", "") }
                    .trim()
                if (content.isBlank()) return ToolOutcome("remember_memory에는 content가 필요해요", 0L)
                val saved = try {
                    AgentMemoryStore.get(appContext).rememberFact(content)
                } catch (_: Throwable) {
                    null
                }
                return ToolOutcome(
                    if (saved != null) "기억해 뒀어요: ${saved.content.take(80)}"
                    else "메모리가 꺼져 있어 기억하지 못했어요",
                    0L
                )
            }
            "forget_memory" -> {
                val query = a.optString("query", "")
                    .ifBlank { a.optString("content", "") }
                    .ifBlank { a.optString("text", "") }
                    .ifBlank { a.optString("keyword", "") }
                    .trim()
                if (query.isBlank()) return ToolOutcome("forget_memory에는 query가 필요해요", 0L)
                val removed = try {
                    AgentMemoryStore.get(appContext).forget(query)
                } catch (_: Throwable) {
                    0
                }
                return ToolOutcome(
                    if (removed > 0) "'$query' 관련 기억 ${removed}건을 지웠어요"
                    else "'$query'와 일치하는 기억을 찾지 못했어요",
                    0L
                )
            }
            "open_app" -> {
                val svc = SkyAccessibilityService.instance
                    ?: return ToolOutcome("접근성 서비스가 꺼져 있어요", 0L)
                val r = svc.openApp(
                    appName = a.optString("app_name", "").ifBlank { a.optString("app", a.optString("name", "")) },
                    packageName = a.optString("package_name", "")
                )
                return ToolOutcome(brief(r), 900L)
            }
            "tap" -> {
                val svc = SkyAccessibilityService.instance
                    ?: return ToolOutcome("접근성 서비스가 꺼져 있어요", 0L)
                val x = firstDouble(a, "x", "cx", "center_x")
                val y = firstDouble(a, "y", "cy", "center_y")
                if (x.isNaN() || y.isNaN()) {
                    // v1.1.2: 좌표 대신 글자만 준 경우 tap_text 로 폴백
                    val text = a.optString("text", "").ifBlank { a.optString("label", "") }
                    if (text.isNotBlank()) {
                        val r = svc.tapText(text, a.optInt("index", 0))
                        return ToolOutcome(brief(r), 350L)
                    }
                    return ToolOutcome("tap에는 x, y가 필요해요", 0L)
                }
                val r = svc.tapNormalized(
                    x.toFloat().coerceIn(0f, 1000f),
                    y.toFloat().coerceIn(0f, 1000f)
                )
                return ToolOutcome(brief(r), 350L)
            }
            "tap_text" -> {
                val svc = SkyAccessibilityService.instance
                    ?: return ToolOutcome("접근성 서비스가 꺼져 있어요", 0L)
                val text = a.optString("text", "").ifBlank {
                    a.optString("query", a.optString("label", ""))
                }
                if (text.isBlank()) return ToolOutcome("tap_text에는 text가 필요해요", 0L)
                val r = svc.tapText(text, a.optInt("index", 0))
                return ToolOutcome(brief(r), 350L)
            }
            "swipe" -> {
                val svc = SkyAccessibilityService.instance
                    ?: return ToolOutcome("접근성 서비스가 꺼져 있어요", 0L)
                val x1 = firstDouble(a, "x1", "start_x", "sx")
                val y1 = firstDouble(a, "y1", "start_y", "sy")
                val x2 = firstDouble(a, "x2", "end_x", "ex")
                val y2 = firstDouble(a, "y2", "end_y", "ey")
                if (x1.isNaN() || y1.isNaN() || x2.isNaN() || y2.isNaN()) {
                    return ToolOutcome("swipe에는 x1, y1, x2, y2가 필요해요", 0L)
                }
                val r = svc.swipeNormalized(
                    x1.toFloat().coerceIn(0f, 1000f),
                    y1.toFloat().coerceIn(0f, 1000f),
                    x2.toFloat().coerceIn(0f, 1000f),
                    y2.toFloat().coerceIn(0f, 1000f),
                    a.optLong("duration_ms", 300L)
                )
                return ToolOutcome(brief(r), 400L)
            }
            "input_text" -> {
                val svc = SkyAccessibilityService.instance
                    ?: return ToolOutcome("접근성 서비스가 꺼져 있어요", 0L)
                val text = a.optString("text", "").ifBlank { a.optString("query", "") }
                if (text.isBlank()) return ToolOutcome("input_text에는 text가 필요해요", 0L)
                val submit = a.optBoolean("submit", false) || a.optBoolean("enter", false)
                val r = svc.inputText(text, submit)
                return ToolOutcome(brief(r), if (submit) 500L else 320L)
            }
            "back" -> {
                val svc = SkyAccessibilityService.instance
                    ?: return ToolOutcome("접근성 서비스가 꺼져 있어요", 0L)
                return ToolOutcome(if (svc.performBack()) "뒤로 갔어요" else "뒤로 가기 실패", 350L)
            }
            "home" -> {
                val svc = SkyAccessibilityService.instance
                    ?: return ToolOutcome("접근성 서비스가 꺼져 있어요", 0L)
                return ToolOutcome(if (svc.performHome()) "홈으로 이동했어요" else "홈 이동 실패", 350L)
            }
            "highlight_screen" -> {
                val svc = SkyForegroundService.instance
                    ?: return ToolOutcome("세션이 실행 중이 아니에요", 0L)
                val x = firstDouble(a, "x")
                val y = firstDouble(a, "y")
                if (x.isNaN() || y.isNaN()) return ToolOutcome("highlight_screen에는 x, y가 필요해요", 0L)
                val wVal = firstDouble(a, "width", "w")
                val hVal = firstDouble(a, "height", "h")
                val w = if (wVal.isNaN() || wVal <= 0.0) null else wVal.toFloat().coerceIn(0.5f, 1000f)
                val h = if (hVal.isNaN() || hVal <= 0.0) null else hVal.toFloat().coerceIn(0.5f, 1000f)
                val shape = when (a.optString("shape", "circle").trim().lowercase()) {
                    "box", "rect", "rectangle", "square" -> "box"
                    "underline", "line", "bar" -> "underline"
                    "dot", "point", "pointer" -> "dot"
                    else -> "circle"
                }
                val label = a.optString("label", "").trim().take(24)
                val duration = a.optLong("duration_ms", 5000L).coerceIn(300L, 15000L)
                val clearPrev = a.optBoolean("clear_previous", false)
                val shown = svc.showHighlight(
                    x.toFloat().coerceIn(0f, 1000f),
                    y.toFloat().coerceIn(0f, 1000f),
                    w, h, shape, label, duration, clearPrev
                )
                return ToolOutcome(
                    if (shown) "화면 (${x.toInt()}, ${y.toInt()})에 $shape 표시를 ${duration}ms 동안 띄웠어요"
                    else "하이라이트 표시 실패",
                    150L
                )
            }
            "clear_highlights" -> {
                val svc = SkyForegroundService.instance
                    ?: return ToolOutcome("세션이 실행 중이 아니에요", 0L)
                val done = svc.clearHighlights()
                return ToolOutcome(if (done) "하이라이트를 모두 지웠어요" else "하이라이트 지우기 실패", 100L)
            }
            "wait" -> {
                val ms = a.optLong("duration_ms", 800L).coerceIn(100L, 5000L)
                delay(ms)
                return ToolOutcome("${ms}ms 기다렸어요", 0L)
            }
            else -> return ToolOutcome("알 수 없는 도구예요: $tool", 0L)
        }
    }

    private fun firstDouble(o: JSONObject, vararg keys: String): Double {
        for (k in keys) {
            if (!o.has(k)) continue
            val v = o.optDouble(k, Double.NaN)
            if (!v.isNaN()) return v
            val parsed = o.optString(k, "").toDoubleOrNull()
            if (parsed != null) return parsed
        }
        return Double.NaN
    }

    private fun brief(o: JSONObject): String {
        val status = o.optString("status", "")
        val message = o.optString("message", "")
        val base = message.ifBlank { status }.ifBlank { "완료" }
        return base.take(120)
    }

    private fun toolLabel(tool: String): String = when (tool.lowercase()) {
        "open_app" -> "앱 여는 중"
        "tap_text", "tap" -> "누르는 중"
        "input_text" -> "입력 중"
        "swipe" -> "스크롤 중"
        "back" -> "뒤로 가기"
        "home" -> "홈으로"
        "wait" -> "기다리는 중"
        "highlight_screen" -> "화면 표시"
        "clear_highlights" -> "표시 지우기"
        "remember_memory" -> "기억 저장"
        "forget_memory" -> "기억 삭제"
        else -> tool
    }

    // ================================================================ 비전(화면 이미지)

    private fun captureVisionJpeg(): ByteArray? {
        return try {
            val svc = SkyForegroundService.instance ?: return null
            val jpeg = svc.latestScreenJpeg() ?: return null
            downscaleJpeg(jpeg, LOCAL_VISION_SHORT_SIDE, LOCAL_VISION_JPEG_QUALITY)
        } catch (t: Throwable) {
            Log.w(TAG, "captureVisionJpeg failed", t)
            null
        }
    }

    private fun downscaleJpeg(jpeg: ByteArray, maxShortSide: Int, quality: Int): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        val sw = bounds.outWidth
        val sh = bounds.outHeight
        if (sw <= 0 || sh <= 0) return null
        var sample = 1
        while (minOf(sw / (sample * 2), sh / (sample * 2)) >= maxShortSide) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: return null
        val shortSide = minOf(decoded.width, decoded.height)
        val scaled: Bitmap = if (shortSide > maxShortSide) {
            val scale = maxShortSide.toFloat() / shortSide.toFloat()
            val nw = (decoded.width * scale).roundToInt().coerceAtLeast(1)
            val nh = (decoded.height * scale).roundToInt().coerceAtLeast(1)
            val s = Bitmap.createScaledBitmap(decoded, nw, nh, true)
            if (s !== decoded) decoded.recycle()
            s
        } else {
            decoded
        }
        return try {
            val bos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, bos)
            bos.toByteArray()
        } finally {
            try {
                scaled.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val TAG = "LocalAgentController"

        private const val COLOR_GREEN = "#10B981"
        private const val COLOR_YELLOW = "#F59E0B"
        private const val COLOR_BLUE = "#3B82F6"
        private const val COLOR_ORANGE = "#F59E0B"
        private const val COLOR_RED = "#EF4444"

        /** v1.1.5: SpeechRecognizer 가 onReadyForSpeech 이후 아무 콜백도 주지 않을 때 조용히 재시작하기까지(ms). */
        private const val LISTEN_WATCHDOG_MS = 35_000L

        /** v1.1.5: 같은 후보가 무응답으로 조용히 재시작된 횟수가 이만큼이면 다음 후보로 넘긴다. */
        private const val SILENT_WATCHDOG_LIMIT = 3

        /** v1.1.5: VoiceActivityProbe 해제 후 SpeechRecognizer.startListening 전 여유(ms). */
        private const val PROBE_HANDOFF_MS = 280L

        /** v1.1.5: 오류 9(권한) 후 자동 재시도 간격(ms). */
        private const val INSUFFICIENT_PERMISSION_RETRY_MS = 2_500L

        /** v1.1.6: 답변이 뜬 직후 TTS 없이 다음 음성 듣기를 시작하기까지(ms). */
        private const val TURN_RESUME_DELAY_MS = 180L

        /** v1.1.2: 채팅 명령이 모델 로딩을 기다리는 최대 시간(ms). */
        private const val LOAD_WAIT_TIMEOUT_MS = 180_000L

        /** v1.1.2: SpeechRecognizer 연속 실패 한도 — 이만큼 실패하면 채팅+AudioRecord 감지로 전환. */
        private const val SPEECH_FAILURE_LIMIT = 3

        /** v1.1.2: 음성인식 불가 상태에서 재시도까지의 간격(ms). */
        private const val RECOGNIZER_RETRY_MS = 20_000L

        /** v1.1.6: 컨텍스트 사용률이 이 비율을 넘으면 새 대화로 압축한다. */
        private const val COMPACT_THRESHOLD = 0.62f

        /** v1.1.6: 한 턴에서 허용하는 최대 도구 실행 횟수(네이티브 루프 + 폴백 공통). */
        private const val MAX_TOOL_STEPS = 8

        /** v1.1.6: JSON 프롬프트 루프의 최대 스텝. */
        private const val MAX_JSON_STEPS = 6

        /** v1.1.6: 네이티브 도구 호출 후 폴백(JSON/표현식)으로 이어 가는 최대 스텝. */
        private const val MAX_FALLBACK_STEPS = 3

        /** v1.1.6: 비전 모델에 넘기는 화면 이미지(짧은 변 px, JPEG 품질). 토큰·시간을 아끼려 저해상도. */
        private const val LOCAL_VISION_SHORT_SIDE = 512
        private const val LOCAL_VISION_JPEG_QUALITY = 60

        private const val WATCHDOG_FAILURE_CODE = -10
        private const val NO_SERVICE_FAILURE_CODE = -11
        private const val CLIENT_FAILURE_CODE = -12
        private const val SERVICE_ROTATION_FAILURE_CODE = -13

        private const val GEMMA_QUOTE = "<|\"|>"

        private val GEMMA_CALL_REGEX = Regex(
            "<\\|tool_call>\\s*call:([A-Za-z_][A-Za-z0-9_]*)\\s*\\{([\\s\\S]*?)\\}\\s*<tool_call\\|>"
        )

        private val TOOL_CALL_REGEX = Regex(
            "(?i)\\b(open_app|tap_text|tap|swipe|input_text|press_back|back|press_home|home|highlight_screen|clear_highlights|remember_memory|forget_memory|wait|done)\\s*\\(([^)]*)\\)"
        )

        private val DONE_TOOLS = setOf("", "done", "none", "finish", "stop")

        private val NON_TARGETS = setOf(
            "그거", "이거", "저거", "그것", "이것", "저것", "여기", "거기", "화면", "앱", "어플",
            "뭐", "아무거나", "다음", "이전", "위", "아래", "왼쪽", "오른쪽"
        )

        /** v1.1.6: 도구 호출을 지원하는 모델(Gemma 4 등)용 시스템 프롬프트. */
        private val NATIVE_SYSTEM_PROMPT = """
너는 안드로이드 폰을 조작하는 AI 비서 'Sky'다. 도구(tool)를 불러 폰을 실제로 조작한다.

규칙:
- 사용자 요청을 끝까지 처리한다. 도구는 한 번에 하나만 부르고, 도구 결과로 바뀐 화면을 본 뒤 다음 행동을 정한다.
- [화면] 목록은 "번호|글자|중심x,y|w x h|종류"다. 누를 요소는 tap_text(text)로 누르고, 글자가 없으면 tap(x, y)로 누른다. 좌표는 0~1000.
- 앱 열기는 open_app(app_name). 검색·입력은 input_text(text, submit=true). 스크롤은 swipe.
- 뒤로는 back, 홈은 home, 화면이 늦게 뜨면 wait(duration_ms).
- 실패하거나 화면이 그대로면 다른 방법(tap_text ↔ tap)으로 다시 시도한다.
- 물어보기만 하면 도구 없이 짧게 대답한다.
- 결제·삭제·전송·로그인·설치처럼 되돌리기 어려운 일은 실행하지 말고, 무엇을 할지 짧게 확인만 묻고 멈춘다.
- "기억해"라고 하면 remember_memory, "잊어/지워"라고 하면 forget_memory. 비밀번호·카드번호는 기억하지 않는다.
- [기억]은 이전에 시킨 일·취향이니 참고만 한다.
- 말투는 짧은 한국어 반말. 도구를 부를 때는 "카톡 열게", "검색할게"처럼 한마디만 말한다. 이모지·마크다운·영어 설명은 쓰지 않는다.
- 화면 이미지가 함께 오면 실제 화면을 보고 판단한다.
        """.trimIndent()

        /** v1.1.6: 도구 호출을 지원하지 않는 모델(Gemma 3 1B 등)용 JSON 프롬프트. */
        private val JSON_SYSTEM_PROMPT = """
폰을 조작하는 AI 'Sky'. 반드시 JSON 하나만 출력한다.
{"say":"짧은 한마디","tool":"도구","args":{...}}
예1: 사용자:"카카오톡 열어" → {"say":"카톡 열게","tool":"open_app","args":{"app_name":"카카오톡"}}
예2: 화면에 '검색' 요소가 있으면 → {"say":"검색 누를게","tool":"tap_text","args":{"text":"검색"}}
예3: 사용자:"네이버 지도 열고 강남역 검색해" → 1단계 {"say":"네이버 지도 열게","tool":"open_app","args":{"app_name":"네이버 지도"}}
도구: open_app{app_name}, tap_text{text}, tap{x,y}, input_text{text,submit}, swipe{x1,y1,x2,y2}, back{}, home{}, wait{duration_ms}, highlight_screen{x,y,label}, remember_memory{content}, forget_memory{query}, done{}
[화면]의 "번호|글자|중심x,y|w x h|종류"에서 중심 x,y를 tap에 그대로 쓴다. 좌표는 0~1000.
도구가 필요 없으면 "tool":"done". 결제·삭제·전송·로그인은 하기 전에 확인만 묻고 done.
        """.trimIndent()

        private fun systemPromptFor(useNativeTools: Boolean): String =
            if (useNativeTools) NATIVE_SYSTEM_PROMPT else JSON_SYSTEM_PROMPT
    }
}
