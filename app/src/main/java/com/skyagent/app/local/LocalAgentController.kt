package com.skyagent.app.local

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.media.AudioAttributes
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
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.core.content.ContextCompat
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
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * v1.1.0 / v1.1.1 / v1.1.2 / v1.1.3: 온디바이스 로컬 LLM 모드의 에이전트 루프.
 *
 *  음성 입력  : Android SpeechRecognizer (ko-KR) — 부분 인식(onPartialResults)은 자막에 듣는 중인 말을
 *               실시간으로 보여 주는 데만 쓰고, 명령 실행은 발화가 끝난 뒤 전체 문장을 받아 처리한다.
 *               (v1.1.3: 말 끝나기 전 선제 실행 삭제)
 *               응답 생성·TTS 중에는 완전히 멈춘다. TTS 발화 중(onStart~onDone) + 종료 후 400ms 쿨다운 동안에는 절대 듣지 않는다(에코 방지).
 *               v1.1.2: 연속 3회 실패하면 SpeechRecognizer 를 잠시 포기하고 AudioRecord 기반
 *               VoiceActivityProbe 로 전환해 "음성인식 연결 실패 — 채팅으로 입력 가능"을 명확히 알리고,
 *               채팅/알림 RemoteInput 입력은 로딩 중·오류 상태와 무관하게 항상 로컬 LLM 으로 들어간다.
 *  음성 출력  : Android TextToSpeech (한국어, USAGE_MEDIA / CONTENT_TYPE_SPEECH — 통화 모드 없음).
 *  화면 인식  : 접근성 서비스의 ui_elements(텍스트 + 0~1000 정규화 중심 좌표 + w·h)와 포그라운드 앱.
 *  도구 실행  : 모델이 JSON 하나({"say":…,"tool":…,"args":{…}})를 출력하면 파싱해 실행하고,
 *               결과와 새 화면 상태를 다시 모델에 넣어 최대 8단계까지 이어서 완수한다.
 *  v1.1.2 수정:
 *               · 모델 로드 시작~완료/실패까지 상태 배지("모델 로딩 중…" → "준비 완료 · 말씀하세요" / "오류: …") 실시간 표시.
 *               · 프롬프트를 초경량(1줄 지시 + 예시 1개)으로 줄이고, JSON 이 아닌 도구 호출식·키워드도 도구로 해석.
 *               · 도구 실행 후 대기 시간을 대폭 줄여 작은 모델에서도 연속 동작이 빠르게 이어진다.
 *  오버레이   : AgentState(자막) · updateStatus(엣지 글로우/알림) · onTurnEnded(자막 유지 타이머) 콜백.
 */
class LocalAgentController(
    context: Context,
    private val modelPath: String,
    private val backend: String,
    private val updateStatus: (String, String) -> Unit,
    private val refreshTranscript: () -> Unit,
    private val onTurnEnded: () -> Unit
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

    // ---- 음성 출력 (TextToSpeech) + 에코 방지
    private var tts: TextToSpeech? = null
    private var ttsInitDone = false
    private var ttsReady = false
    private var pendingSpeech: String? = null
    private var speechCounter = 0
    private val speechDone = AtomicBoolean(true)

    @Volatile
    private var ttsSpeaking = false

    @Volatile
    private var lastTtsEndAt = 0L

    // ================================================================ 생명주기

    fun start() {
        mainHandler.post {
            if (!destroyed && tts == null) initTts()
        }
        // v1.1.2: 코루틴이 시작되기 전에 곧바로 로딩 상태를 띄워 사용자가 "멈춘 건지 로딩 중인지" 바로 알게 한다.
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
            modelReady = true
            loadFailedMessage = null
            if (!modelReadySignal.isCompleted) modelReadySignal.complete(true)
            val used = engine.loadedBackend()
            val note = engine.loadNote()
            AgentState.addToolLog(
                "로컬 모델 로드 완료 · ${modelPath.substringAfterLast('/')} · $used" +
                    if (note.isNotBlank()) " ($note)" else ""
            )
            try {
                AgentState.clearCrash()
            } catch (_: Throwable) {
            }
            if (!muted) {
                updateStatus("준비 완료 · 말씀하세요", COLOR_GREEN)
                scheduleListening(250L)
            } else {
                updateStatus("음소거됨", COLOR_ORANGE)
            }
        }
    }

    fun stop() {
        destroyed = true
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
            ttsSpeaking = false
            try {
                tts?.stop()
            } catch (_: Throwable) {
            }
            try {
                tts?.shutdown()
            } catch (_: Throwable) {
            }
            tts = null
            ttsInitDone = false
            ttsReady = false
            pendingSpeech = null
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
                if (busy && !speechDone.get()) {
                    // 말하는 도중 음소거하면 발화를 멈추고 턴을 마친다.
                    try {
                        tts?.stop()
                    } catch (_: Throwable) {
                    }
                    finishSpeech()
                } else if (!busy) {
                    updateStatus("음소거됨", COLOR_ORANGE)
                }
            } else {
                if (!busy) {
                    resumeIdleListening()
                }
            }
        }
    }

    /**
     * 채팅·알림 RemoteInput 으로 들어온 텍스트 명령. 음성 명령과 같은 경로로 처리한다.
     * v1.1.2: 모델이 아직 로딩 중이어도 입력을 버리지 않고, 로드가 끝나는 즉시 처리한다.
     */
    fun sendTextMessage(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || destroyed) return false
        mainHandler.post {
            if (destroyed) return@post
            if (busy) {
                // 진행 중인 턴을 취소하고 새 요청을 처리한다.
                try {
                    agentJob?.cancel()
                } catch (_: Throwable) {
                }
                try {
                    tts?.stop()
                } catch (_: Throwable) {
                }
                speechDone.set(true)
                ttsSpeaking = false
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
            AgentState.closeTurn()
            handleUserUtterance(t)
        }
        return true
    }

    // ================================================================ 오류 표시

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

    /** 음성 인식 오류를 상태·자막·최근 오류 카드에 알린다. (같은 오류 반복 스팸 방지) */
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
        try {
            AgentState.setAgentText("⚠ $message")
            refreshTranscript()
        } catch (_: Throwable) {
        }
    }

    // ================================================================ 음성 인식

    private fun resumeIdleListening() {
        if (destroyed) return
        if (muted) {
            updateStatus("음소거됨", COLOR_ORANGE)
            return
        }
        if (speechUnavailable) {
            updateStatus("음성인식 연결 실패 · 채팅으로 입력 가능", COLOR_ORANGE)
            startProbe()
            scheduleRecognizerRetry()
            return
        }
        updateStatus("듣는 중", COLOR_GREEN)
        scheduleListening(200L)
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
        try {
            updateStatus("음성 인식 오류 · 채팅 입력 가능", COLOR_ORANGE)
        } catch (_: Throwable) {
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
        try {
            AgentState.setAgentText("⚠ $msg")
            refreshTranscript()
        } catch (_: Throwable) {
        }
        try {
            updateStatus(msg, COLOR_ORANGE)
        } catch (_: Throwable) {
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
                    updateStatus("🎤 말소리 감지됨 · 음성인식 연결 실패 — 채팅에 입력하세요", COLOR_ORANGE)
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
                try {
                    updateStatus("듣는 중", COLOR_GREEN)
                } catch (_: Throwable) {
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
                    AgentState.setUserText(text)
                    refreshTranscript()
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
        // v1.1.1: TTS 가 말하는 중·직후 400ms 에는 절대 듣지 않는다(폰 스피커 소리가 마이크로 들어가는 에코 방지).
        if (ttsSpeaking) {
            scheduleListening(TTS_ECHO_COOLDOWN_MS)
            return
        }
        val sinceTts = SystemClock.uptimeMillis() - lastTtsEndAt
        if (lastTtsEndAt > 0L && sinceTts < TTS_ECHO_COOLDOWN_MS) {
            scheduleListening(TTS_ECHO_COOLDOWN_MS - sinceTts + 20L)
            return
        }
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            setSpeechDiagnostics(error = speechErrorLabel(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS))
            reportSpeechError("마이크(RECORD_AUDIO) 권한이 없어 음성 인식을 할 수 없어요. 앱에서 마이크 권한을 허용해 주세요. (채팅 입력은 사용할 수 있어요)")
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
        try {
            updateStatus("음성 인식 권한 오류 · 재시도 대기", COLOR_ORANGE)
        } catch (_: Throwable) {
        }
        recreateRecognizer()
        // 다른 후보가 있으면 다음 후보로 넘기고, 재시도 예약으로 dead-end 를 막는다.
        if (recognizerCandidates.size > 1) {
            candidateIndex = (candidateIndex + 1) % recognizerCandidates.size
            setSpeechDiagnostics(service = recognizerLabel(recognizerCandidates[candidateIndex]))
        }
        scheduleListening(INSUFFICIENT_PERMISSION_RETRY_MS)
    }

    // ================================================================ 음성 출력

    private fun initTts() {
        if (tts != null) return
        try {
            tts = TextToSpeech(appContext) { status ->
                mainHandler.post {
                    ttsInitDone = true
                    if (status == TextToSpeech.SUCCESS) {
                        try {
                            val res = tts?.setLanguage(Locale.KOREAN)
                            ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
                        } catch (_: Throwable) {
                            ttsReady = false
                        }
                        try {
                            tts?.setSpeechRate(1.05f)
                        } catch (_: Throwable) {
                        }
                        try {
                            // 통화 오디오가 아닌 일반 미디어/스피치 경로로 재생한다(전화 중 표시 없음).
                            tts?.setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build()
                            )
                        } catch (_: Throwable) {
                        }
                        try {
                            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                                override fun onStart(utteranceId: String?) {
                                    ttsSpeaking = true
                                }

                                override fun onDone(utteranceId: String?) {
                                    finishSpeech()
                                }

                                @Deprecated("Deprecated in Java")
                                override fun onError(utteranceId: String?) {
                                    finishSpeech()
                                }

                                override fun onError(utteranceId: String?, errorCode: Int) {
                                    finishSpeech()
                                }
                            })
                        } catch (_: Throwable) {
                        }
                    } else {
                        ttsReady = false
                    }
                    val pending = pendingSpeech
                    if (pending != null) {
                        pendingSpeech = null
                        if (ttsReady) speakNow(pending) else finishTurnAndResume()
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "TextToSpeech init failed", t)
            tts = null
            ttsInitDone = true
            ttsReady = false
        }
    }

    /** 응답을 말한 뒤(또는 말할 수 없으면 바로) 턴을 마치고 다시 듣는다. */
    private fun speakAndResume(text: String) {
        mainHandler.post {
            if (destroyed) return@post
            val clean = text.trim()
            if (clean.isEmpty() || muted) {
                finishTurnAndResume()
                return@post
            }
            // v1.1.1: TTS 재생 전에 마이크 입력(SpeechRecognizer)을 확실히 끊는다.
            cancelListenWatchdog()
            stopProbe()
            try {
                if (listening) recognizer?.cancel()
            } catch (_: Throwable) {
            }
            listening = false
            updateStatus("말하는 중", COLOR_GREEN)
            pendingSpeech = clean
            if (tts == null) initTts()
            if (ttsInitDone) {
                val p = pendingSpeech
                pendingSpeech = null
                if (ttsReady && p != null) speakNow(p) else finishTurnAndResume()
            } else {
                // TTS 초기화가 끝날 때까지 잠시 기다린다(콜백이 오지 않을 경우를 대비한 안전 타이머).
                mainHandler.postDelayed({
                    if (pendingSpeech == clean) {
                        pendingSpeech = null
                        if (ttsReady) speakNow(clean) else finishTurnAndResume()
                    }
                }, 2500L)
            }
        }
    }

    private fun speakNow(text: String) {
        try {
            speechCounter++
            val id = "sky_local_$speechCounter"
            speechDone.set(false)
            ttsSpeaking = true
            val res = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
            if (res == TextToSpeech.ERROR) {
                finishSpeech()
                return
            }
            // onDone 콜백이 오지 않는 기기 대비 안전 타이머
            val maxMs = (text.length * 350L + 8000L).coerceAtMost(60000L)
            mainHandler.postDelayed({ finishSpeech() }, maxMs)
        } catch (t: Throwable) {
            Log.w(TAG, "speak failed", t)
            finishSpeech()
        }
    }

    private fun finishSpeech() {
        if (!speechDone.compareAndSet(false, true)) return
        mainHandler.post {
            if (destroyed) return@post
            ttsSpeaking = false
            lastTtsEndAt = SystemClock.uptimeMillis()
            busy = false
            AgentState.closeTurn()
            onTurnEnded()
            // v1.1.1: TTS 종료 후 400ms 잔향 쿨다운 뒤에 다시 듣는다.
            mainHandler.postDelayed({ resumeIdleListening() }, TTS_ECHO_COOLDOWN_MS + 40L)
        }
    }

    private fun finishTurnAndResume() {
        // v1.1.2: TTS 가 시작되지 않은 경우(빈 응답·음소거·TTS 불가)에도 반드시 턴을 끝내고
        // 다시 듣기/대기 상태로 돌아간다. (speechDone 게이트 때문에 busy 가 풀리지 않던 버그 수정)
        speechDone.set(true)
        mainHandler.post {
            if (destroyed) return@post
            ttsSpeaking = false
            lastTtsEndAt = SystemClock.uptimeMillis()
            busy = false
            AgentState.closeTurn()
            onTurnEnded()
            mainHandler.postDelayed({ resumeIdleListening() }, TTS_ECHO_COOLDOWN_MS + 40L)
        }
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

    private fun handleUserUtterance(text: String) {
        // mainHandler 위에서 호출된다.
        if (destroyed || busy) return
        busy = true
        cancelListenWatchdog()
        stopProbe()
        try {
            if (listening) recognizer?.cancel()
        } catch (_: Throwable) {
        }
        listening = false
        speechDone.set(true)
        pendingSpeech = null
        AgentState.setUserText(text)
        refreshTranscript()
        agentJob = scope.launch {
            var finalSay = ""
            try {
                if (!modelReady) {
                    try {
                        updateStatus("모델 로딩 중…", COLOR_YELLOW)
                        AgentState.setAgentText("⏳ 로컬 모델을 불러오는 중이에요. 준비되면 바로 처리할게요.")
                        refreshTranscript()
                    } catch (_: Throwable) {
                    }
                }
                val waitError = awaitModelReady()
                if (waitError != null) {
                    finalSay = "로컬 모델을 불러오지 못했어: ${waitError.take(160)}"
                    try {
                        AgentState.setAgentText("⚠ $finalSay")
                        refreshTranscript()
                    } catch (_: Throwable) {
                    }
                    speakAndResume(finalSay)
                    return@launch
                }
                finalSay = runAgentLoop(text)
            } catch (ce: CancellationException) {
                return@launch
            } catch (t: Throwable) {
                Log.e(TAG, "local agent loop failed", t)
                AgentState.recordCrash("로컬 에이전트", t)
                val detail = t.message ?: t.javaClass.simpleName
                try {
                    AgentState.setAgentText("⚠ 오류가 났어: $detail")
                    refreshTranscript()
                } catch (_: Throwable) {
                }
                finalSay = "오류가 났어. 자세한 내용은 앱 화면의 최근 오류를 확인해 줘."
            }
            if (destroyed) return@launch
            if (finalSay.isNotBlank()) {
                AgentState.setAgentText(finalSay)
                refreshTranscript()
            }
            speakAndResume(finalSay)
        }
    }

    // ================================================================ 에이전트 루프

    private data class ScreenState(
        val fgName: String,
        val fgPkg: String,
        val elements: String
    )

    private data class Decision(
        val say: String,
        val tool: String,
        val args: JSONObject,
        val hadJson: Boolean
    )

    private data class ToolOutcome(val result: String, val settleMs: Long)

    private suspend fun runAgentLoop(userText: String): String {
        val history = ArrayList<String>()
        var lastSay = ""
        var hadError = false
        val maxSteps = 8
        for (step in 1..maxSteps) {
            if (destroyed || muted) break
            updateStatus("생각 중…", COLOR_BLUE)
            val prompt = buildBudgetedPrompt(userText, history)
            val raw = try {
                engine.generate(prompt)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "generation failed", t)
                AgentState.recordCrash("로컬 LLM 추론", t)
                val detail = t.message ?: t.javaClass.simpleName
                try {
                    AgentState.setAgentText("⚠ 로컬 모델 오류: $detail")
                    refreshTranscript()
                } catch (_: Throwable) {
                }
                val errMsg = "로컬 모델 오류가 났어. 자세한 내용은 앱 화면의 최근 오류를 확인해 줘."
                recordLocalTask(userText, errMsg, history, hadError = true)
                return errMsg
            }
            if (destroyed) break
            val decision = parseDecision(raw)
            val say = decision.say.trim()
            if (say.isNotEmpty()) {
                lastSay = say
                AgentState.setAgentText(say)
                refreshTranscript()
            }
            val tool = decision.tool.trim().lowercase()
            if (tool.isEmpty() || tool == "done" || tool == "none" || tool == "finish" || tool == "stop") {
                if (lastSay.isEmpty() && raw.isNotBlank()) {
                    lastSay = raw.trim().take(300)
                    AgentState.setAgentText(lastSay)
                    refreshTranscript()
                }
                break
            }
            updateStatus("실행 중: $tool", COLOR_BLUE)
            val outcome = try {
                executeTool(tool, decision.args)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "tool $tool failed", t)
                ToolOutcome("도구 오류: ${t.message ?: t.javaClass.simpleName}", 0L)
            }
            val outcomeFailed = outcome.result.contains("실패") ||
                outcome.result.startsWith("도구 오류") ||
                outcome.result.contains("필요해요") ||
                outcome.result.contains("꺼져 있") ||
                outcome.result.contains("알 수 없는 도구")
            if (outcomeFailed) hadError = true
            AgentState.addToolLog("$tool → ${outcome.result.take(70)}")
            history.add("$step) $tool(${compactArgs(decision.args)}) → ${outcome.result.take(100)}")
            if (outcome.settleMs > 0L) delay(outcome.settleMs)
        }
        if (!destroyed) recordLocalTask(userText, lastSay, history, hadError)
        return lastSay
    }

    /**
     * v1.1.4: 로컬 LLM 모드 작업 턴이 끝나면 사용자 요청 + 결과 요약을 최근 작업 이력(TaskMemory)에 자동 저장한다.
     */
    private fun recordLocalTask(userText: String, finalSay: String, history: List<String>, hadError: Boolean) {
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

    private data class PromptBudget(
        val maxElements: Int,
        val histCount: Int,
        val userLimit: Int,
        val memoryCount: Int
    )

    /**
     * v1.1.2: 엔진의 maxTokens(입력+출력 합계 1024)를 넘지 않도록 화면 요소·단계·요청 길이를 줄여 가며
     * 프롬프트를 만든다. 빠른 근사 토큰 수를 먼저 쓰고, 예산 근처일 때만 네이티브 sizeInTokens 를
     * 한 번 호출한다(네이티브 sizeInTokens 는 호출마다 세션을 새로 여는 비용이 있다).
     * v1.1.4: 토큰 예산 안에서 관련/최근 기억도 최대 4건까지 함께 넣는다.
     */
    private fun buildBudgetedPrompt(
        userText: String,
        history: List<String>
    ): String {
        val budget = (LocalLlmEngine.DEFAULT_MAX_TOKENS - LocalLlmEngine.OUTPUT_RESERVE_TOKENS).coerceAtLeast(360)
        val attempts = listOf(
            PromptBudget(8, 3, 220, 4),
            PromptBudget(5, 2, 160, 3),
            PromptBudget(3, 1, 120, 2),
            PromptBudget(1, 0, 80, 0)
        )
        var lastPrompt = ""
        var nativeMeasured = false
        for (attempt in attempts) {
            val state = collectScreenState(attempt.maxElements)
            val memoryLines = buildMemoryLines(userText, attempt.memoryCount)
            val prompt = SYSTEM_PROMPT + "\n\n" + buildUserPrompt(
                userText.take(attempt.userLimit),
                state,
                history.takeLast(attempt.histCount),
                memoryLines
            )
            lastPrompt = prompt
            val estimate = estimateTokens(prompt)
            if (estimate <= (budget * 0.88).toInt()) return prompt
            if (!nativeMeasured) {
                nativeMeasured = true
                val actual = engine.sizeInTokens(prompt)
                if (actual in 1..budget) return prompt
                if (actual > budget) {
                    Log.i(TAG, "prompt over budget ($actual > $budget) — 줄여서 다시 구성")
                    continue
                }
            } else if (estimate <= budget) {
                return prompt
            }
        }
        return lastPrompt
    }

    /** v1.1.4: 로컬 프롬프트용 짧은 기억 줄. 꺼져 있거나 오류면 빈 목록. */
    private fun buildMemoryLines(userText: String, maxItems: Int): List<String> = try {
        AgentMemoryStore.get(appContext).buildLocalMemoryLines(userText, maxItems)
    } catch (_: Throwable) {
        emptyList()
    }

    /** 한글 1자≈1토큰, 그 밖 3자≈1토큰으로 보수적 근사. 템플릿 여유 24토큰 포함. */
    private fun estimateTokens(text: String): Int {
        var hangul = 0
        var other = 0
        for (c in text) {
            if (c.code in 0xAC00..0xD7A3 || c.code in 0x3130..0x318F) hangul++ else other++
        }
        return hangul + other / 3 + 24
    }

    private fun collectScreenState(maxElements: Int): ScreenState {
        var fgName = ""
        var fgPkg = ""
        var elementsText = ""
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
                val arr = svc.uiElementsArray(maxElements)
                val sb = StringBuilder()
                val limit = minOf(arr.length(), maxElements)
                for (i in 0 until limit) {
                    val o = arr.optJSONObject(i) ?: continue
                    val txt = o.optString("text", "").ifBlank { o.optString("desc", "") }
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
                    sb.append(o.optInt("i", i)).append('|').append(txt.take(12)).append('|')
                        .append(x).append(',').append(y).append('|')
                        .append(w).append('x').append(h).append('|').append(kind)
                }
                elementsText = sb.toString()
            } catch (_: Throwable) {
            }
        }
        return ScreenState(fgName.ifBlank { "알 수 없음" }, fgPkg, elementsText)
    }

    private fun buildUserPrompt(
        userText: String,
        state: ScreenState,
        history: List<String>,
        memoryLines: List<String> = emptyList()
    ): String {
        val sb = StringBuilder()
        sb.append("[요청] ").append(userText.take(220)).append('\n')
        if (memoryLines.isNotEmpty()) {
            sb.append("[기억]\n")
            for (m in memoryLines) sb.append(m.take(80)).append('\n')
        }
        sb.append("[앱] ").append(state.fgName).append(' ')
        sb.append("[요소] 번호|글자|중심x,y|w x h|종류\n")
        sb.append(state.elements.ifBlank { "(없음)" }).append('\n')
        if (history.isNotEmpty()) {
            sb.append("[이전]\n")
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

    // ================================================================ 응답 JSON 파싱

    private fun parseDecision(raw: String): Decision {
        val text = raw.trim().trim('`').trim()
        if (text.isEmpty()) return Decision("", "done", JSONObject(), false)
        val jsonText = extractJsonObject(text)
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
                if (d.tool.isBlank() || d.tool.lowercase() in setOf("done", "none", "finish", "stop")) {
                    // 도구 없이 답만 온 경우에도, 그 문장이 명령형이면 키워드 폴백으로 도구를 뽑아 본다.
                    keywordFallback(say)?.let { return it }
                }
                return d
            }
        }
        // v1.1.2: JSON 이 아니어도 모델이 도구 호출식(예: open_app(app_name="카카오톡"))을 쓴 경우를 해석한다.
        parseToolCallExpression(text)?.let { return it }
        // v1.1.2: 평문 응답이 짧은 명령형 문장이면 키워드로 도구를 추출해 실제로 실행한다.
        keywordFallback(text)?.let { return it }
        // 그 밖에는 글자 전체를 답변으로 본다.
        return Decision(cleanPlainSay(text).take(300), "done", JSONObject(), false)
    }

    private fun cleanPlainSay(text: String): String =
        text.replace("```json", "").replace("```", "").trim().trim('"').trim()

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
        val say = if (prefixSay.isNotEmpty() && prefixSay.length <= 40) cleanPlainSay(prefixSay) else ""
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
        val t = cleanPlainSay(raw).trim('*', '-', '·').trim()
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
            // 끝 쉼표 제거 (v1.1.1 버그 수정 유지: 리터럴 $1 이 아니라 실제 그룹 값으로)
            fixed = Regex(",\\s*([}\\]])").replace(fixed, "$1")
            // 따옴표 없는 키: {say: "..."} → {"say": "..."}
            fixed = Regex("([{,{]\\s*)([A-Za-z_][A-Za-z0-9_]*)\\s*:").replace(fixed) { m ->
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
                return ToolOutcome(brief(r), 550L)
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
                        return ToolOutcome(brief(r), 200L)
                    }
                    return ToolOutcome("tap에는 x, y가 필요해요", 0L)
                }
                val r = svc.tapNormalized(
                    x.toFloat().coerceIn(0f, 1000f),
                    y.toFloat().coerceIn(0f, 1000f)
                )
                return ToolOutcome(brief(r), 200L)
            }
            "tap_text" -> {
                val svc = SkyAccessibilityService.instance
                    ?: return ToolOutcome("접근성 서비스가 꺼져 있어요", 0L)
                val text = a.optString("text", "").ifBlank {
                    a.optString("query", a.optString("label", ""))
                }
                if (text.isBlank()) return ToolOutcome("tap_text에는 text가 필요해요", 0L)
                val r = svc.tapText(text, a.optInt("index", 0))
                return ToolOutcome(brief(r), 200L)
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
                return ToolOutcome(brief(r), 280L)
            }
            "input_text" -> {
                val svc = SkyAccessibilityService.instance
                    ?: return ToolOutcome("접근성 서비스가 꺼져 있어요", 0L)
                val text = a.optString("text", "").ifBlank { a.optString("query", "") }
                if (text.isBlank()) return ToolOutcome("input_text에는 text가 필요해요", 0L)
                val submit = a.optBoolean("submit", false) || a.optBoolean("enter", false)
                val r = svc.inputText(text, submit)
                return ToolOutcome(brief(r), if (submit) 380L else 260L)
            }
            "back" -> {
                val svc = SkyAccessibilityService.instance
                    ?: return ToolOutcome("접근성 서비스가 꺼져 있어요", 0L)
                return ToolOutcome(if (svc.performBack()) "뒤로 갔어요" else "뒤로 가기 실패", 200L)
            }
            "home" -> {
                val svc = SkyAccessibilityService.instance
                    ?: return ToolOutcome("접근성 서비스가 꺼져 있어요", 0L)
                return ToolOutcome(if (svc.performHome()) "홈으로 이동했어요" else "홈 이동 실패", 200L)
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

        /** TTS 발화 종료 후 다시 듣기까지의 에코 방지 쿨다운(ms). */
        private const val TTS_ECHO_COOLDOWN_MS = 400L

        /** v1.1.2: 채팅 명령이 모델 로딩을 기다리는 최대 시간(ms). */
        private const val LOAD_WAIT_TIMEOUT_MS = 180_000L

        /** v1.1.2: SpeechRecognizer 연속 실패 한도 — 이만큼 실패하면 채팅+AudioRecord 감지로 전환. */
        private const val SPEECH_FAILURE_LIMIT = 3

        /** v1.1.2: 음성인식 불가 상태에서 재시도까지의 간격(ms). */
        private const val RECOGNIZER_RETRY_MS = 20_000L

        private const val WATCHDOG_FAILURE_CODE = -10
        private const val NO_SERVICE_FAILURE_CODE = -11
        private const val CLIENT_FAILURE_CODE = -12
        private const val SERVICE_ROTATION_FAILURE_CODE = -13

        private val TOOL_CALL_REGEX = Regex(
            "(?i)\\b(open_app|tap_text|tap|swipe|input_text|press_back|back|press_home|home|highlight_screen|clear_highlights|remember_memory|forget_memory|wait|done)\\s*\\(([^)]*)\\)"
        )

        private val NON_TARGETS = setOf(
            "그거", "이거", "저거", "그것", "이것", "저것", "여기", "거기", "화면", "앱", "어플",
            "뭐", "아무거나", "다음", "이전", "위", "아래", "왼쪽", "오른쪽"
        )

        /**
         * v1.1.2: 로컬 모델용 시스템 프롬프트. 소형 모델(0.5B, maxTokens 1024)에서도 가볍게 들어가도록
         * "1줄 지시 + 예시 1개"로 최소화했다.
         */
        private val SYSTEM_PROMPT = """
            폰을 조작하는 AI 'Sky'. JSON 하나만 출력.
            {"say":"짧은 한마디","tool":"도구","args":{...}}
            예: {"say":"카톡 열게","tool":"open_app","args":{"app_name":"카카오톡"}}
            도구: open_app{app_name}, tap{x,y}, tap_text{text}, swipe{x1,y1,x2,y2}, input_text{text,submit}, back{}, home{}, highlight_screen{x,y,label}, wait{duration_ms}, remember_memory{content}, forget_memory{query}, done{}
            "기억해 둬"라고 하면 remember_memory{content}, 잊어/지워라고 하면 forget_memory{query}.
            [기억]이 있으면 이전에 시킨 일·취향이니 참고만 하고, 비밀번호·카드번호는 기억하지 마라.
            [요소] "번호|글자|중심x,y|w x h|종류"의 중심 x,y를 tap에 그대로 쓴다. 좌표는 0~1000.
            한 번에 도구 하나만. say는 짧게. 끝나면 "tool":"done". 결제·삭제·전송·로그인은 하기 전에 확인만 묻고 done.
        """.trimIndent()
    }
}
