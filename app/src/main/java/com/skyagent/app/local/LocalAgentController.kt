package com.skyagent.app.local

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.core.content.ContextCompat
import com.skyagent.app.AgentState
import com.skyagent.app.accessibility.SkyAccessibilityService
import com.skyagent.app.service.SkyForegroundService
import com.skyagent.app.tools.SpeculativeAction
import com.skyagent.app.tools.SpeculativeCommandRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * v1.1.0 / v1.1.1: 온디바이스 로컬 LLM 모드의 에이전트 루프. (v1.1.1: 로컬 서버 모드 삭제)
 *
 *  음성 입력  : Android SpeechRecognizer (ko-KR) — 부분 인식(onPartialResults)으로 말이 끝나기 전
 *               선제 실행(Speculative Early Execution)을 하고, 응답 생성·TTS 중에는 완전히 멈춘다.
 *               TTS 발화 중(onStart~onDone) + 종료 후 400ms 쿨다운 동안에는 절대 듣지 않는다(에코 방지).
 *  음성 출력  : Android TextToSpeech (한국어, USAGE_MEDIA / CONTENT_TYPE_SPEECH — 통화 모드 없음).
 *  화면 인식  : 접근성 서비스의 ui_elements(텍스트 + 0~1000 정규화 중심 좌표 + w·h)와 포그라운드 앱.
 *  도구 실행  : 모델이 JSON 하나({"say":…,"tool":…,"args":{…}})를 출력하면 파싱해 실행하고,
 *               결과와 새 화면 상태를 다시 모델에 넣어 최대 8단계까지 이어서 완수한다.
 *  v1.1.1 수정:
 *               · 프롬프트 예산(입력+출력 ≤ maxTokens 1024)을 sizeInTokens 로 재어 초과하지 않게 줄인다.
 *               · 모델 로드·추론·SpeechRecognizer 오류를 자막·상태·'최근 오류' 카드에 즉시 표시한다.
 *               · SpeechRecognizer 무응답 워치독·권한 확인·재생성으로 멈춤을 막고, 채팅/알림 RemoteInput
 *                 입력은 항상 살아 있게 둔다.
 *  오버레이   : AgentState(자막) · updateStatus(엣지 글로우/알림) · onTurnEnded(자막 유지 타이머) 콜백.
 */
class LocalAgentController(
    context: Context,
    private val modelPath: String,
    private val backend: String,
    private val updateStatus: (String, String) -> Unit,
    private val refreshTranscript: () -> Unit,
    private val onTurnEnded: () -> Unit,
    private val showSpeculativeBadge: (String) -> Unit = {}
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

    // ---- 음성 인식 (SpeechRecognizer)
    private var recognizer: SpeechRecognizer? = null

    @Volatile
    private var listening = false
    private var consecutiveErrors = 0
    private var langFallbackTried = false
    private var lastSpeechErrorAt = 0L
    private var lastSpeechErrorText = ""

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

    // ---- v1.1.1 선제 실행 엔진 (부분 인식 → 말 끝나기 전 즉시 실행)
    private val speculative = SpeculativeCommandRunner(
        execute = { tool, args -> runSpeculativeTool(tool, args) },
        onStarted = { action -> onSpeculativeStarted(action) },
        onFinished = { action, message -> onSpeculativeFinished(action, message) }
    )

    // ================================================================ 생명주기

    fun start() {
        mainHandler.post {
            if (!destroyed && tts == null) initTts()
        }
        scope.launch {
            if (destroyed) return@launch
            updateStatus("로컬 모델 불러오는 중…", COLOR_YELLOW)
            try {
                engine.load(modelPath, LocalLlmEngine.DEFAULT_MAX_TOKENS, backend)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e(TAG, "local model load failed", t)
                if (!destroyed) {
                    AgentState.recordCrash("로컬 모델 로드", t)
                    showError("로컬 모델 로드 실패", t.message ?: t.javaClass.simpleName, fatal = true)
                }
                return@launch
            }
            if (destroyed) return@launch
            val used = engine.loadedBackend()
            AgentState.addToolLog("로컬 모델 로드 완료 · ${modelPath.substringAfterLast('/')} · $used")
            if (!muted) {
                updateStatus("듣는 중", COLOR_GREEN)
                scheduleListening(150L)
            }
        }
    }

    fun stop() {
        destroyed = true
        cancelListenWatchdog()
        try {
            agentJob?.cancel()
        } catch (_: Throwable) {
        }
        try {
            speculative.shutdown()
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
                try {
                    if (listening) recognizer?.cancel()
                } catch (_: Throwable) {
                }
                listening = false
                speculative.onTurnEnd(clearResults = true)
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
                    updateStatus("듣는 중", COLOR_GREEN)
                    scheduleListening(200L)
                }
            }
        }
    }

    /** 채팅·알림 RemoteInput 으로 들어온 텍스트 명령. 음성 명령과 같은 경로로 처리한다. */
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
            try {
                if (listening) recognizer?.cancel()
            } catch (_: Throwable) {
            }
            listening = false
            // 새 텍스트 명령은 항상 새 턴으로 시작한다.
            AgentState.closeTurn()
            speculative.onTurnEnd(clearResults = true)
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
        try {
            updateStatus("음성 인식 오류 · 채팅 입력 가능", COLOR_ORANGE)
        } catch (_: Throwable) {
        }
    }

    // ================================================================ 음성 인식

    private fun scheduleListening(delayMs: Long) {
        if (destroyed) return
        mainHandler.postDelayed({
            if (!destroyed && !busy && !muted) startListening()
        }, delayMs.coerceAtLeast(0L))
    }

    private val listenWatchdogRunnable = Runnable {
        if (destroyed || busy || muted || !listening) return@Runnable
        Log.w(TAG, "SpeechRecognizer watchdog timeout — 재시작")
        listening = false
        recreateRecognizer()
        consecutiveErrors++
        reportSpeechError("음성 인식이 응답하지 않아 다시 시작했어요. 계속 안 되면 알림창이나 앱의 채팅 입력을 사용해 주세요.")
        scheduleListening(900L)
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

    private fun ensureRecognizer(): SpeechRecognizer? {
        val existing = recognizer
        if (existing != null) return existing
        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) return null
        val r = try {
            SpeechRecognizer.createSpeechRecognizer(appContext)
        } catch (t: Throwable) {
            Log.w(TAG, "SpeechRecognizer create failed", t)
            AgentState.recordErrorMessage("음성 인식", "SpeechRecognizer 생성 실패: ${t.message ?: t.javaClass.simpleName}")
            null
        } ?: return null
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                consecutiveErrors = 0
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
                // 오류로 끝난 발화의 부분 자막/선제 실행 상태를 정리해 다음 발화가 새 턴이 되게 한다.
                try {
                    AgentState.closeTurn()
                } catch (_: Throwable) {
                }
                speculative.onTurnEnd(clearResults = true)
                AgentState.setSpeculativeLine("")
                refreshTranscript()
                onRecognizerError(error)
            }

            override fun onResults(results: Bundle?) {
                listening = false
                cancelListenWatchdog()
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
                // 자막에 듣는 중인 말을 실시간 표시하고, 말이 끝나기 전에 선제 실행한다.
                AgentState.setUserText(text)
                refreshTranscript()
                speculative.onPartialText(text)
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        recognizer = r
        return r
    }

    private fun startListening() {
        if (destroyed || busy || muted || listening) return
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
            reportSpeechError("마이크(RECORD_AUDIO) 권한이 없어 음성 인식을 할 수 없어요. 앱에서 마이크 권한을 허용해 주세요. (채팅 입력은 사용할 수 있어요)")
            return
        }
        val r = ensureRecognizer()
        if (r == null) {
            reportSpeechError("이 기기에서 음성 인식 서비스를 사용할 수 없어요. 알림창의 '💬 메시지 보내기'나 앱의 채팅 입력으로 명령해 주세요.")
            scheduleListening(5000L)
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            if (!langFallbackTried) putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // v1.1.1: 부분 인식(말이 끝나기 전 자막 + 선제 실행)을 위해 켠다.
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        }
        try {
            r.startListening(intent)
            listening = true
            armListenWatchdog()
        } catch (t: Throwable) {
            Log.w(TAG, "startListening failed", t)
            listening = false
            reportSpeechError("음성 인식을 시작하지 못했어요: ${t.message ?: t.javaClass.simpleName}. 채팅 입력을 사용할 수 있어요.")
            scheduleListening(1200L)
        }
    }

    private fun onRecognizerError(error: Int) {
        if (destroyed || muted || busy) return
        when (error) {
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                consecutiveErrors = 0
                scheduleListening(300L)
            }
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> {
                recreateRecognizer()
                consecutiveErrors++
                if (consecutiveErrors == 2 || consecutiveErrors == 4) {
                    reportSpeechError("음성 인식기가 응답하지 않아요 (오류 코드 $error). 다시 듣는 중… 계속되면 채팅 입력을 사용해 주세요.")
                }
                scheduleListening(if (consecutiveErrors > 3) 2000L else 700L)
            }
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                reportSpeechError("마이크(RECORD_AUDIO) 권한이 없어 음성 인식을 할 수 없어요. 앱에서 마이크 권한을 허용해 주세요. (채팅 입력은 사용할 수 있어요)")
            }
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> {
                consecutiveErrors++
                if (consecutiveErrors == 2 || consecutiveErrors == 4) {
                    reportSpeechError("음성 인식 서버 오류(코드 $error)가 났어요. 네트워크와 음성 인식 설정을 확인해 주세요. 채팅 입력은 사용할 수 있어요.")
                }
                scheduleListening(1500L)
            }
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                // 한국어 미지원 등: 한국어 지정 없이 한 번 더 시도한다.
                if (!langFallbackTried) {
                    langFallbackTried = true
                    recreateRecognizer()
                    scheduleListening(600L)
                } else {
                    reportSpeechError("한국어 음성 인식을 이 기기에서 사용할 수 없어요(오류 $error). 채팅 입력을 사용해 주세요.")
                }
            }
            SpeechRecognizer.ERROR_AUDIO -> {
                reportSpeechError("마이크 오디오 오류(코드 $error)가 났어요. 다시 시도합니다.")
                scheduleListening(800L)
            }
            else -> {
                if (!langFallbackTried) {
                    langFallbackTried = true
                    recreateRecognizer()
                    scheduleListening(600L)
                } else {
                    consecutiveErrors++
                    if (consecutiveErrors == 3) {
                        reportSpeechError("음성 인식 오류(코드 $error)가 났어요. 채팅 입력은 사용할 수 있어요.")
                    }
                    scheduleListening(if (consecutiveErrors > 5) 2500L else 600L)
                }
            }
        }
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
            if (!muted) {
                updateStatus("듣는 중", COLOR_GREEN)
                // v1.1.1: TTS 종료 후 400ms 잔향 쿨다운 뒤에 다시 듣는다.
                scheduleListening(TTS_ECHO_COOLDOWN_MS + 40L)
            } else {
                updateStatus("음소거됨", COLOR_ORANGE)
            }
        }
    }

    private fun finishTurnAndResume() {
        if (!speechDone.compareAndSet(false, true)) return
        mainHandler.post {
            if (destroyed) return@post
            ttsSpeaking = false
            lastTtsEndAt = SystemClock.uptimeMillis()
            busy = false
            AgentState.closeTurn()
            onTurnEnded()
            if (!muted) {
                updateStatus("듣는 중", COLOR_GREEN)
                scheduleListening(TTS_ECHO_COOLDOWN_MS + 40L)
            } else {
                updateStatus("음소거됨", COLOR_ORANGE)
            }
        }
    }

    // ================================================================ v1.1.1 선제 실행

    private suspend fun runSpeculativeTool(tool: String, args: JSONObject): String {
        if (tool == SpeculativeCommandRunner.TOOL_SHUTTER) return runShutterSpeculative()
        val outcome = executeTool(tool, args)
        if (outcome.settleMs > 0L) delay(outcome.settleMs)
        return outcome.result
    }

    private suspend fun runShutterSpeculative(): String {
        val svc = SkyAccessibilityService.instance ?: return "접근성 서비스가 꺼져 있어 셔터를 누르지 못했어요"
        val fg = try {
            svc.foregroundAppInfo()
        } catch (_: Throwable) {
            null
        }
        val pkg = fg?.first.orEmpty()
        val appName = fg?.second.orEmpty()
        if (!pkg.contains("camera", ignoreCase = true) && !appName.contains("카메라")) {
            return "카메라가 아직 열려 있지 않아 셔터를 누르지 않았어요"
        }
        for (q in listOf("촬영", "사진 찍기", "셔터", "Shutter", "Take photo", "Capture")) {
            val r = svc.tapText(q, 0)
            if (r.optString("status") == "ok") {
                delay(550L)
                return "사진을 찍었어요"
            }
        }
        val r = svc.tapNormalized(500f, 880f)
        if (r.optString("status") == "ok") {
            delay(550L)
            return "셔터 버튼을 눌러 사진을 찍었어요"
        }
        return "셔터 버튼을 찾지 못했어요"
    }

    private fun onSpeculativeStarted(action: SpeculativeAction) {
        if (destroyed) return
        val tag = "⚡ 선제 실행: ${action.label}"
        try {
            AgentState.setSpeculativeLine(tag)
            refreshTranscript()
            showSpeculativeBadge(tag)
            updateStatus(tag, COLOR_BLUE)
        } catch (_: Throwable) {
        }
    }

    private fun onSpeculativeFinished(action: SpeculativeAction, message: String) {
        if (destroyed) return
        val line = "⚡ 선제 실행 완료: ${action.label}"
        try {
            AgentState.addToolLog("$line → ${message.take(70)}")
            AgentState.setSpeculativeLine(line)
            refreshTranscript()
            if (!busy) updateStatus("듣는 중", COLOR_GREEN)
        } catch (_: Throwable) {
        }
    }

    // ================================================================ 사용자 명령 처리

    private fun handleUserUtterance(text: String) {
        // mainHandler 위에서 호출된다.
        if (destroyed || busy) return
        busy = true
        cancelListenWatchdog()
        try {
            if (listening) recognizer?.cancel()
        } catch (_: Throwable) {
        }
        listening = false
        speechDone.set(true)
        pendingSpeech = null
        AgentState.setUserText(text)
        refreshTranscript()
        // 발화 턴은 끝났고, 이 턴에 선제 실행된 결과는 로컬 모델 프롬프트에 넣는다.
        speculative.onTurnEnd(clearResults = false)
        agentJob = scope.launch {
            var finalSay = ""
            try {
                speculative.awaitIdle(SPECULATIVE_WAIT_MS)
                val specResults = speculative.takeResultsForPrompt()
                finalSay = runAgentLoop(text, specResults)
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

    private suspend fun runAgentLoop(userText: String, speculativeResults: List<String>): String {
        val history = ArrayList<String>()
        var lastSay = ""
        val maxSteps = 8
        for (step in 1..maxSteps) {
            if (destroyed || muted) break
            updateStatus("생각 중…", COLOR_BLUE)
            val prompt = buildBudgetedPrompt(userText, history, speculativeResults)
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
                return "로컬 모델 오류가 났어. 자세한 내용은 앱 화면의 최근 오류를 확인해 줘."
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
            AgentState.addToolLog("$tool → ${outcome.result.take(70)}")
            history.add("$step) $tool(${compactArgs(decision.args)}) → ${outcome.result.take(110)}")
            if (outcome.settleMs > 0L) delay(outcome.settleMs)
        }
        return lastSay
    }

    /**
     * v1.1.1: 엔진의 maxTokens(입력+출력 합계 1024)를 넘지 않도록 화면 요소·단계·요청 길이를 줄여 가며
     * 프롬프트를 만든다. 엔진의 sizeInTokens 로 실제 토큰 수를 잰다.
     */
    private fun buildBudgetedPrompt(
        userText: String,
        history: List<String>,
        speculativeResults: List<String>
    ): String {
        val budget = (LocalLlmEngine.DEFAULT_MAX_TOKENS - LocalLlmEngine.OUTPUT_RESERVE_TOKENS).coerceAtLeast(360)
        val attempts = listOf(
            Triple(10, 4, 300),
            Triple(6, 2, 220),
            Triple(3, 1, 140),
            Triple(1, 0, 80)
        )
        var lastPrompt = ""
        for ((maxElements, histCount, userLimit) in attempts) {
            val state = collectScreenState(maxElements)
            val prompt = SYSTEM_PROMPT + "\n\n" + buildUserPrompt(
                userText.take(userLimit),
                state,
                history.takeLast(histCount),
                speculativeResults
            )
            lastPrompt = prompt
            val tokens = countTokens(prompt)
            if (tokens < 0 || tokens <= budget) return prompt
            Log.i(TAG, "prompt over budget ($tokens > $budget) — 줄여서 다시 구성")
        }
        return lastPrompt
    }

    private fun countTokens(text: String): Int {
        val measured = engine.sizeInTokens(text)
        if (measured > 0) return measured
        // sizeInTokens 를 못 쓰는 경우를 위한 보수적 어림: 한글 1자 ≈ 0.8토큰, 그 밖 4자 ≈ 1토큰
        var hangul = 0
        var other = 0
        for (c in text) {
            if (c.code in 0xAC00..0xD7A3 || c.code in 0x3130..0x318F) hangul++ else other++
        }
        return (hangul * 0.85).toInt() + other / 4 + 1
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
                    sb.append(o.optInt("i", i)).append('|').append(txt.take(14)).append('|')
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
        speculativeResults: List<String>
    ): String {
        val sb = StringBuilder()
        sb.append("[사용자 요청]\n").append(userText.take(400)).append('\n')
        if (speculativeResults.isNotEmpty()) {
            sb.append("[선제 실행 완료] (말이 끝나기 전에 이미 실행됨 — 같은 동작을 다시 하지 말고 남은 단계만 이어서 실행)\n")
            for (r in speculativeResults.takeLast(4)) sb.append("- ").append(r.take(160)).append('\n')
        }
        sb.append("[현재 앱] ").append(state.fgName)
        if (state.fgPkg.isNotBlank()) sb.append(" (").append(state.fgPkg).append(')')
        sb.append('\n')
        sb.append("[화면 요소] 번호|글자|중심x,y|w x h|종류\n")
        sb.append(state.elements.ifBlank { "(요소 없음)" }).append('\n')
        if (history.isNotEmpty()) {
            sb.append("[이전 단계]\n")
            for (h in history.takeLast(4)) sb.append(h).append('\n')
        }
        sb.append("[지금 출력할 JSON 하나]")
        return sb.toString()
    }

    private fun compactArgs(a: JSONObject): String {
        val sb = StringBuilder()
        val keys = a.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (sb.isNotEmpty()) sb.append(',')
            sb.append(k).append('=').append(a.opt(k)?.toString()?.take(30) ?: "")
        }
        return sb.toString().take(90)
    }

    // ================================================================ 응답 JSON 파싱

    private fun parseDecision(raw: String): Decision {
        val text = raw.trim()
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
                return Decision(say, tool.trim(), args ?: JSONObject(), true)
            }
        }
        // JSON이 없으면 글자 전체를 답변으로 본다.
        return Decision(text.take(300), "done", JSONObject(), false)
    }

    private fun extractJsonObject(text: String): String? {
        var start = text.indexOf('{')
        while (start >= 0) {
            var depth = 0
            var inStr = false
            var escape = false
            var end = -1
            for (i in start until text.length) {
                val c = text[i]
                if (inStr) {
                    if (escape) escape = false
                    else if (c == '\\') escape = true
                    else if (c == '"') inStr = false
                } else {
                    when (c) {
                        '"' -> inStr = true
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
            val fixed = s
                .replace('\u201C', '"')
                .replace('\u201D', '"')
                .replace(Regex(",\\s*([}\\]])"), "$1")
            return JSONObject(fixed)
        } catch (_: Throwable) {
        }
        try {
            return JSONObject(s.replace('\'', '"'))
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
            "wait", "sleep" -> "wait"
            else -> tool
        }
        when (t) {
            "open_app" -> {
                val svc = SkyAccessibilityService.instance
                    ?: return ToolOutcome("접근성 서비스가 꺼져 있어요", 0L)
                val r = svc.openApp(
                    appName = a.optString("app_name", "").ifBlank { a.optString("app", a.optString("name", "")) },
                    packageName = a.optString("package_name", "")
                )
                return ToolOutcome(brief(r), 1200L)
            }
            "tap" -> {
                val svc = SkyAccessibilityService.instance
                    ?: return ToolOutcome("접근성 서비스가 꺼져 있어요", 0L)
                val x = firstDouble(a, "x", "cx", "center_x")
                val y = firstDouble(a, "y", "cy", "center_y")
                if (x.isNaN() || y.isNaN()) return ToolOutcome("tap에는 x, y가 필요해요", 0L)
                val r = svc.tapNormalized(
                    x.toFloat().coerceIn(0f, 1000f),
                    y.toFloat().coerceIn(0f, 1000f)
                )
                return ToolOutcome(brief(r), 550L)
            }
            "tap_text" -> {
                val svc = SkyAccessibilityService.instance
                    ?: return ToolOutcome("접근성 서비스가 꺼져 있어요", 0L)
                val text = a.optString("text", "").ifBlank {
                    a.optString("query", a.optString("label", ""))
                }
                if (text.isBlank()) return ToolOutcome("tap_text에는 text가 필요해요", 0L)
                val r = svc.tapText(text, a.optInt("index", 0))
                return ToolOutcome(brief(r), 550L)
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
                return ToolOutcome(brief(r), 550L)
            }
            "input_text" -> {
                val svc = SkyAccessibilityService.instance
                    ?: return ToolOutcome("접근성 서비스가 꺼져 있어요", 0L)
                val text = a.optString("text", "").ifBlank { a.optString("query", "") }
                if (text.isBlank()) return ToolOutcome("input_text에는 text가 필요해요", 0L)
                val submit = a.optBoolean("submit", false) || a.optBoolean("enter", false)
                val r = svc.inputText(text, submit)
                return ToolOutcome(brief(r), if (submit) 800L else 550L)
            }
            "back" -> {
                val svc = SkyAccessibilityService.instance
                    ?: return ToolOutcome("접근성 서비스가 꺼져 있어요", 0L)
                return ToolOutcome(if (svc.performBack()) "뒤로 갔어요" else "뒤로 가기 실패", 550L)
            }
            "home" -> {
                val svc = SkyAccessibilityService.instance
                    ?: return ToolOutcome("접근성 서비스가 꺼져 있어요", 0L)
                return ToolOutcome(if (svc.performHome()) "홈으로 이동했어요" else "홈 이동 실패", 550L)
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
                    200L
                )
            }
            "clear_highlights" -> {
                val svc = SkyForegroundService.instance
                    ?: return ToolOutcome("세션이 실행 중이 아니에요", 0L)
                val done = svc.clearHighlights()
                return ToolOutcome(if (done) "하이라이트를 모두 지웠어요" else "하이라이트 지우기 실패", 150L)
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

        /** SpeechRecognizer 가 아무 콜백도 주지 않을 때 재시작하기까지의 시간(ms). */
        private const val LISTEN_WATCHDOG_MS = 12_000L

        /** TTS 발화 종료 후 다시 듣기까지의 에코 방지 쿨다운(ms). */
        private const val TTS_ECHO_COOLDOWN_MS = 400L

        /** 발화 종료 후 진행 중인 선제 실행을 기다리는 최대 시간(ms). */
        private const val SPECULATIVE_WAIT_MS = 4500L

        /**
         * 로컬 모델용 시스템 프롬프트. 작은 모델(0.5B, maxTokens 1024)에서도 들어가도록 짧고 규칙 중심으로 쓴다.
         */
        private val SYSTEM_PROMPT = """
            너는 스마트폰을 조작하는 한국어 AI 'Sky'다. 화면 요소와 이전 단계를 보고 도구 예시대로 요청을 끝까지 완수하라.
            반드시 JSON 객체 하나만 출력: {"say":"짧은 한국어 답","tool":"도구이름","args":{...}}
            도구: open_app{"app_name":"카카오톡"}, tap{"x":500,"y":800}, tap_text{"text":"검색"}, swipe{"x1":500,"y1":760,"x2":500,"y2":240}, input_text{"text":"내용","submit":true}, back{}, home{}, highlight_screen{"x":500,"y":500,"label":"여기"}, clear_highlights{}, wait{"duration_ms":800}, done{}
            규칙:
            - 좌표는 0~1000. 화면 요소 줄 "번호|글자|중심x,y|w x h|종류"의 중심 x,y를 tap에 그대로 쓴다.
            - 한 번에 도구 하나만 출력하고, 결과를 보고 다음 JSON을 출력하라. 끝나면 "tool":"done".
            - [선제 실행 완료]에 적힌 동작은 말이 끝나기 전에 이미 실행됐다. 다시 하지 말고 지금 화면에서 남은 단계만 이어서 하라.
            - 결제·전송·삭제·로그인은 하기 전에 say로 확인을 묻고 "tool":"done".
            - 화면에 없으면 추측하지 말고 open_app·tap_text·swipe·wait로 찾아라.
        """.trimIndent()
    }
}
