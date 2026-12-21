package com.skyagent.app.local

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import com.google.ai.edge.litertlm.ToolProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** v1.1.6: 로컬 모델 추론 오류 — 종류에 따라 재시도/안내 문구를 고른다. */
class LocalLlmException(
    val kind: Kind,
    message: String,
    cause: Throwable? = null
) : IllegalStateException(message, cause) {
    enum class Kind { TIMEOUT, INPUT_TOO_LONG, TOOL_ERROR, LOAD, OTHER }
}

/**
 * v1.1.6: 온디바이스 LLM 엔진 — **LiteRT-LM (`com.google.ai.edge.litertlm:litertlm-android:0.21.0`)**
 *
 *  v1.1.5 진단 (실기기 피드백 "말도 잘못하고 하라는 것도 못 해"):
 *   - 매 스텝 `createConversation()` → `close()` 를 반복해서 대화 문맥과 KV 캐시가 매번 날아갔다.
 *   - `maxNumTokens = 1024` 에서 시스템 프롬프트(≈500토큰)를 빼면 화면 요소·요청이 거의 안 들어갔다.
 *   - 네이티브 도구 호출(Tool/ToolSet) 대신 손으로 만든 JSON 프롬프트에 의존해 소형 모델이 자주 실패했다.
 *   - 화면 이미지(비전)를 전혀 넘기지 않았다.
 *
 *  v1.1.6 구조:
 *   - **세션 동안 하나의 `Conversation` 유지** — 시스템 프롬프트·도구 선언·이전 대화·KV 캐시가 살아 있어
 *     두 번째 스텝부터 프리필이 거의 없다. 문맥이 차면(호출부가 판단) `resetConversation()` 으로 새로 연다.
 *   - **maxNumTokens 기본 4096** (초기화 실패 시 2048 → 1024 로 자동 하향).
 *   - **네이티브 도구 호출**: `ConversationConfig(tools = listOf(tool(toolSet)), automaticToolCalling = true)`.
 *     Gemma 4 메타데이터의 `<|tool_call>` 토큰으로 런타임이 선언·파싱·도구 실행·결과 전달 루프를 자동 처리한다.
 *     (도구 호출을 지원하지 않는 모델은 tools 없이 만들고 호출부가 JSON 프롬프트 모드로 돈다)
 *   - **비전 입력**: 모델이 비전을 지원하면 `Content.ImageBytes(jpeg)` 를 첫 사용자 메시지에 함께 넣는다.
 *   - **Thinking 끄기**: `ThinkingConfig(enableThinking = false)` → 추론 채널로 토큰·시간을 낭비하지 않는다.
 *     (혹시 출력에 `<|channel>thought...<channel|>` 가 섞여도 호출부가 걷어 낸다)
 *   - GPU 는 사용자가 고를 때만 시도하고 실패하면 CPU 로 폴백. 로드 전 `.litertlm` 헤더의
 *     `min_runtime_version` 을 검사해 내장 런타임(0.21.0)보다 높으면 네이티브를 타기 전에 차단한다.
 */
class LocalLlmEngine(context: Context) {

    private val appContext = context.applicationContext

    private var engine: Engine? = null
    private var conversation: Conversation? = null

    /** v1.1.6: 취소·오류로 내려 둔 대화. JNI 콜백이 완전히 끝난 뒤에 닫는다(use-after-free 방지). */
    private val retiredConversations = ArrayList<Pair<Conversation, Long>>()

    /** v1.1.6: 직전 send 의 JNI 콜백(onDone/onError)이 끝나면 완료되는 신호. 다음 턴과 겹치지 않게 기다린다. */
    private var lastCallbackGate: CompletableDeferred<Unit>? = null

    private var loadedPath: String = ""
    private var loadedBackend: String = ""
    private var loadedMaxTokens: Int = 0
    private var loadedCaps: LitertlmHeader.ModelCapabilities = LitertlmHeader.ModelCapabilities()
    private var loadedVision: Boolean = false
    private var lastLoadNote: String = ""

    @Volatile
    private var sessionSystemPrompt: String = ""

    @Volatile
    private var sessionTools: List<ToolProvider> = emptyList()

    private val loadMutex = Mutex()
    private val generateMutex = Mutex()

    @Synchronized
    private fun isLoaded(path: String, backend: String, maxTokens: Int): Boolean =
        engine != null && loadedPath == path && loadedMaxTokens == maxTokens &&
            (loadedBackend == backend || (backend == "GPU" && loadedBackend == "CPU"))

    /** 실제로 로드된 백엔드("CPU"/"GPU"). GPU 로드 실패 후 CPU 로 폴백했으면 "CPU". */
    fun loadedBackend(): String = synchronized(this) { loadedBackend }

    /** v1.1.6: 실제로 확보된 컨텍스트 토큰 한도(메모리 부족으로 요청보다 낮아졌을 수 있다). */
    fun maxTokens(): Int = synchronized(this) { loadedMaxTokens }

    /** v1.1.6: `.litertlm` 메타데이터에서 읽은 기능 선언. */
    fun capabilities(): LitertlmHeader.ModelCapabilities = synchronized(this) { loadedCaps }

    /** v1.1.6: 이 모델이 네이티브 도구 호출(Gemma 4 도구 채널)을 지원하는지. */
    fun supportsTools(): Boolean = synchronized(this) { loadedCaps.supportsFunctionCalling }

    /** v1.1.6: 이 모델이 화면 이미지(비전) 입력을 받는지. */
    fun hasVision(): Boolean = synchronized(this) { loadedVision }

    /** 로드가 완료되어 바로 추론할 수 있는지. */
    fun isReady(): Boolean = synchronized(this) { engine?.isInitialized() == true }

    /** 마지막 로드에서 GPU→CPU 폴백 등 부가 안내 문구가 있으면 돌려준다. */
    fun loadNote(): String = synchronized(this) { lastLoadNote }

    /**
     * 모델을 로드한다. 이미 같은 모델·백엔드·maxTokens 로 로드되어 있으면 그대로 재사용한다.
     * onStage 는 IO 스레드에서 호출되며, "파일 확인 중…" 같은 짧은 진행 문구를 넘긴다.
     */
    suspend fun load(
        modelPath: String,
        maxTokens: Int = DEFAULT_MAX_TOKENS,
        backendName: String = "CPU",
        onStage: (String) -> Unit = {}
    ) = loadMutex.withLock {
        withContext(Dispatchers.IO) {
            val requestedMax = maxTokens.coerceIn(512, 8192)
            val requestedBackend = if (backendName.equals("GPU", ignoreCase = true)) "GPU" else "CPU"
            if (isLoaded(modelPath, requestedBackend, requestedMax)) {
                onStage("이미 로드됨")
                return@withContext
            }
            synchronized(this@LocalLlmEngine) { closeInternal() }
            lastLoadNote = ""
            val file = File(modelPath)
            onStage("모델 파일 확인 중…")
            if (!file.exists() || file.length() <= 0L) {
                throw IllegalStateException("모델 파일을 찾을 수 없어요: $modelPath")
            }
            validateModelFile(file)

            onStage("헤더·런타임 버전 확인 중…")
            LitertlmHeader.compatibilityError(file)?.let { throw IllegalStateException(it) }
            val minRuntime = LitertlmHeader.readMinRuntimeVersion(file)
            val caps = LitertlmHeader.readCapabilities(file)
            val vision = caps.hasVision || detectVisionFromModelInfo(file)
            Log.i(
                TAG,
                "loading model ${file.name} (${file.length() / (1024 * 1024)}MB) requested=$requestedBackend " +
                    "maxTokens=$requestedMax minRuntime=${minRuntime ?: "(none)"} sdk=${LitertlmHeader.RUNTIME_VERSION} " +
                    "caps=$caps vision=$vision"
            )

            val backends: List<Pair<String, Backend>> = if (requestedBackend == "GPU") {
                listOf("GPU" to Backend.GPU(), "CPU" to Backend.CPU())
            } else {
                listOf("CPU" to Backend.CPU())
            }
            val tokenCandidates = ArrayList<Int>()
            tokenCandidates.add(requestedMax)
            if (requestedMax > 2048) tokenCandidates.add(2048)
            if (requestedMax > 1024) tokenCandidates.add(1024)

            var created: Engine? = null
            var usedBackend = "CPU"
            var usedTokens = requestedMax
            var lastError: Throwable? = null
            var gpuFailed = false
            loop@ for ((bName, backendObj) in backends) {
                if (bName == "CPU" && gpuFailed) {
                    lastLoadNote = "GPU 로드에 실패해 CPU로 전환했습니다"
                }
                for (mt in tokenCandidates) {
                    onStage("엔진 초기화 중… ($bName · ${mt}토큰)")
                    // v1.1.5: 네이티브 크래시 진단용 breadcrumb — 로드 성공 시 삭제한다.
                    writeBreadcrumb("모델 로드 시작 · ${file.name} · $bName · maxTokens=$mt")
                    try {
                        created = create(modelPath, mt, backendObj, vision)
                        usedBackend = bName
                        usedTokens = mt
                        if (mt < requestedMax) {
                            val note = "메모리 때문에 컨텍스트를 ${mt}토큰으로 낮췄어요"
                            lastLoadNote = if (lastLoadNote.isBlank()) note else "$lastLoadNote · $note"
                        }
                        break@loop
                    } catch (t: Throwable) {
                        lastError = t
                        Log.w(TAG, "engine init failed backend=$bName tokens=$mt", t)
                        if (bName == "GPU") {
                            // GPU 초기화 실패 — 토큰을 낮춰 다시 GPU 를 시도하지 않고 CPU 로 넘어간다.
                            gpuFailed = true
                            break
                        }
                        val msg = (t.message ?: "").lowercase()
                        val memoryLike = msg.contains("alloc") || msg.contains("memory") || msg.contains("oom") ||
                            msg.contains("kv") || msg.contains("token") || msg.isBlank()
                        if (!memoryLike) break
                    }
                }
            }
            val eng = created ?: run {
                deleteBreadcrumb()
                throw wrapLoadError(lastError ?: IllegalStateException("알 수 없는 오류"), file)
            }
            synchronized(this@LocalLlmEngine) {
                engine = eng
                loadedPath = modelPath
                loadedBackend = usedBackend
                loadedMaxTokens = usedTokens
                loadedCaps = caps
                loadedVision = vision
            }
            deleteBreadcrumb()
            Log.i(TAG, "local model loaded: ${file.name} backend=$usedBackend maxTokens=$usedTokens caps=$caps vision=$vision")
            onStage(
                "로드 완료 ($usedBackend · ${usedTokens}토큰" +
                    (if (vision) " · 화면 보기" else "") +
                    (if (caps.supportsFunctionCalling) " · 도구 호출" else "") + ")"
            )
        }
    }

    private fun create(modelPath: String, maxTokens: Int, backend: Backend, vision: Boolean): Engine {
        val config = EngineConfig(
            modelPath = modelPath,
            backend = backend,
            // v1.1.6: 비전 모델일 때만 visionBackend 를 지정한다(CPU 고정 — GPU 비전 경로 실패 방지).
            // 텍스트 전용 모델에 지정하면 대화 생성이 실패하므로 null 로 둔다.
            visionBackend = if (vision) Backend.CPU() else null,
            maxNumTokens = maxTokens,
            cacheDir = appContext.cacheDir.path
        )
        val created = Engine(config)
        try {
            created.initialize()
        } catch (t: Throwable) {
            try {
                created.close()
            } catch (_: Throwable) {
            }
            throw t
        }
        return created
    }

    private fun wrapLoadError(t: Throwable, file: File): Throwable {
        val raw = t.message?.trim().orEmpty()
        val lower = raw.lowercase()
        val ext = file.extension.lowercase()
        val detail = when {
            raw.contains("Input is too long", ignoreCase = true) ->
                "프롬프트가 모델의 토큰 한도를 넘었어요"
            lower.contains("min_runtime_version") || lower.contains("runtime version") || lower.contains("version") && lower.contains("unsupported") ->
                "모델이 요구하는 LiteRT-LM 런타임 버전이 앱 내장(0.21.0)보다 높아요"
            ext != "litertlm" || lower.contains("unable to open zip archive") || lower.contains("not a litertlm") ->
                "LiteRT-LM 엔진은 .litertlm 모델만 열 수 있어요. 예전 .task 파일은 지원하지 않아요"
            lower.contains("unable to map file") || lower.contains("failed to allocate") || lower.contains("out of memory") || lower.contains("oom") ->
                "메모리가 부족해 모델을 메모리에 올리지 못했어요. 다른 앱을 닫거나 더 작은 모델을 사용해 주세요"
            lower.contains("unsupported or unknown file format") || lower.contains("not a valid model") || lower.contains("invalid") ->
                if (ext == "litertlm") {
                    "모델 파일이 손상되었거나 다운로드가 덜 끝났어요. 삭제 후 다시 다운로드해 주세요"
                } else {
                    "이 모델 파일 형식은 이 기기에서 열 수 없어요. 모델 파일을 삭제 후 다시 다운로드해 주세요"
                }
            lower.contains("no such file") || lower.contains("file does not exist") ->
                "모델 파일을 찾을 수 없어요. 로컬 모델 창에서 다시 다운로드해 주세요"
            t is UnsatisfiedLinkError || lower.contains("liblitertlm") || lower.contains("native library") ->
                "litertlm 네이티브 라이브러리(arm64-v8a)를 불러오지 못했어요"
            raw.isNotBlank() -> raw.take(240)
            else -> t.javaClass.simpleName
        }
        return LocalLlmException(LocalLlmException.Kind.LOAD, "모델 로드 실패(${file.name}): $detail", t)
    }

    /** LiteRT-LM 은 `.litertlm`(LITERTLM 매직)만 연다. 손상·미완성 다운로드를 네이티브 로드 전에 걸러 낸다. */
    private fun validateModelFile(file: File) {
        val header = ByteArray(8)
        val read = try {
            RandomAccessFile(file, "r").use { raf -> raf.read(header) }
        } catch (t: Throwable) {
            0
        }
        if (read < 8) {
            throw IllegalStateException("모델 파일이 손상되었거나 다운로드가 덜 끝났어요(헤더를 읽을 수 없어요): ${file.name}")
        }
        val ascii = String(header, 0, read, Charsets.US_ASCII)
        if (!ascii.startsWith("LITERTLM")) {
            val isZip = header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte()
            if (isZip || file.extension.lowercase() == "task") {
                throw IllegalStateException(
                    "LiteRT-LM 엔진은 .litertlm 모델만 열 수 있어요(.task 파일은 지원하지 않아요): ${file.name}. " +
                        "로컬 모델 창에서 .litertlm 모델을 다시 선택해 주세요."
                )
            }
            throw IllegalStateException(
                "모델 파일 형식이 올바르지 않아요(손상되었거나 다운로드가 덜 끝났을 수 있어요): ${file.name}. " +
                    "'로컬 모델' 창에서 삭제 후 다시 다운로드해 주세요."
            )
        }
    }

    private fun detectVisionFromModelInfo(file: File): Boolean {
        return try {
            val info = ModelInfo.from(file.absolutePath)
            try {
                info.inputModalities().vision
            } finally {
                try {
                    info.close()
                } catch (_: Throwable) {
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ModelInfo.from failed: ${t.message ?: t.javaClass.simpleName}")
            val n = file.name.lowercase()
            n.contains("gemma-4") || n.contains("gemma4")
        }
    }

    // ---------------------------------------------------------------- 세션 대화

    /**
     * v1.1.6: 세션 대화 설정(시스템 프롬프트·도구). 현재 대화를 닫아 다음 send 때 이 설정으로 새로 연다.
     * (세션이 시작되고 모델 로드가 끝난 뒤 한 번만 호출한다)
     */
    fun configureSession(systemPrompt: String, tools: List<ToolProvider>) {
        synchronized(this) {
            sessionSystemPrompt = systemPrompt
            sessionTools = tools
            closeConversationLocked()
            sweepRetiredLocked(force = true)
            lastCallbackGate = null
        }
    }

    /** v1.1.6: 현재 대화의 토큰 수(대략). 대화가 없으면 0. */
    fun conversationTokens(): Int = synchronized(this) {
        val c = conversation ?: return 0
        try {
            if (c.isAlive) c.getTokenCount() else 0
        } catch (_: Throwable) {
            0
        }
    }

    /** v1.1.6: 대화 문맥을 완전히 비운다. 다음 send 는 시스템 프롬프트+도구 선언만 있는 새 대화로 시작한다. */
    fun resetConversation() {
        synchronized(this) {
            closeConversationLocked()
        }
    }

    /** v1.1.6: 진행 중인 생성을 중단한다. (사용자가 새 메시지를 보내 턴을 끊을 때) */
    fun cancelCurrent() {
        val conv = synchronized(this) {
            val c = conversation
            if (c != null) {
                conversation = null
                retiredConversations.add(c to SystemClock.elapsedRealtime())
            }
            c
        }
        try {
            conv?.cancelProcess()
        } catch (_: Throwable) {
        }
    }

    private suspend fun ensureConversation(eng: Engine): Conversation {
        // 직전 턴의 JNI 콜백(도구 루프 정리)이 아직 돌고 있으면 끝날 때까지 잠깐 기다린다.
        val gate = synchronized(this) { lastCallbackGate }
        if (gate != null && !gate.isCompleted) {
            try {
                withTimeoutOrNull(CALLBACK_GATE_TIMEOUT_MS) { gate.await() }
            } catch (_: Throwable) {
            }
        }
        synchronized(this) {
            sweepRetiredLocked(force = true)
            val cur = conversation
            if (cur != null && cur.isAlive) return cur
            if (cur != null) {
                try {
                    cur.close()
                } catch (_: Throwable) {
                }
                conversation = null
            }
            val config = buildConversationConfigLocked()
            val created = try {
                eng.createConversation(config)
            } catch (t: Throwable) {
                throw LocalLlmException(
                    LocalLlmException.Kind.OTHER,
                    "로컬 모델 대화를 만들지 못했어요: ${t.message ?: t.javaClass.simpleName}",
                    t
                )
            }
            conversation = created
            return created
        }
    }

    private fun buildConversationConfigLocked(): ConversationConfig {
        val useTools = loadedCaps.supportsFunctionCalling && sessionTools.isNotEmpty()
        val instruction = sessionSystemPrompt.takeIf { it.isNotBlank() }?.let { Contents.of(it) }
        return ConversationConfig(
            systemInstruction = instruction,
            tools = if (useTools) sessionTools else emptyList(),
            samplerConfig = SamplerConfig(topK = 40, topP = 0.92, temperature = 0.25),
            automaticToolCalling = useTools,
            maxOutputToken = OUTPUT_MAX_TOKENS,
            thinkingConfig = ThinkingConfig(enableThinking = false)
        )
    }

    // ---------------------------------------------------------------- 추론

    /**
     * v1.1.6: 현재 세션 대화에 메시지 하나를 보내고, 스트리밍 텍스트 조각을 onDelta 로 넘기며
     * 최종 응답 텍스트(전체)를 돌려준다. 호출은 Mutex 로 직렬화된다.
     *  - imageJpeg 가 있으면 사용자 메시지에 이미지(Content.ImageBytes)로 함께 넣는다.
     *  - 네이티브 도구 호출(automaticToolCalling) 중 도구 실행은 LiteRT-LM 이 자동으로 처리하고,
     *    onDone 은 도구 루프가 모두 끝난 뒤 한 번만 불린다.
     */
    suspend fun send(
        text: String,
        imageJpeg: ByteArray? = null,
        timeoutMs: Long = DEFAULT_TURN_TIMEOUT_MS,
        onDelta: (String) -> Unit = {}
    ): String = generateMutex.withLock {
        withContext(Dispatchers.IO) {
            val eng = requireEngine()
            if (text.isBlank() && imageJpeg == null) {
                throw LocalLlmException(LocalLlmException.Kind.OTHER, "프롬프트가 비어 있어요")
            }
            val conv = ensureConversation(eng)
            val gate = CompletableDeferred<Unit>()
            synchronized(this@LocalLlmEngine) { lastCallbackGate = gate }
            val contents: Contents = if (imageJpeg != null && imageJpeg.isNotEmpty()) {
                Contents.of(Content.ImageBytes(imageJpeg), Content.Text(text))
            } else {
                Contents.of(text)
            }
            val result = try {
                withTimeoutOrNull(timeoutMs) {
                    suspendCancellableCoroutine<String> { cont ->
                        val sb = StringBuilder()
                        val finished = AtomicBoolean(false)
                        val callback = object : MessageCallback {
                            override fun onMessage(message: Message) {
                                try {
                                    val chunk = extractText(message)
                                    if (chunk.isNotEmpty()) {
                                        sb.append(chunk)
                                        try {
                                            onDelta(chunk)
                                        } catch (_: Throwable) {
                                        }
                                    }
                                } catch (_: Throwable) {
                                }
                            }

                            override fun onDone() {
                                if (!gate.isCompleted) gate.complete(Unit)
                                if (finished.compareAndSet(false, true) && cont.isActive) {
                                    cont.resume(sb.toString())
                                }
                            }

                            override fun onError(error: Throwable) {
                                if (!gate.isCompleted) gate.complete(Unit)
                                if (finished.compareAndSet(false, true) && cont.isActive) {
                                    cont.resumeWithException(error)
                                }
                            }
                        }
                        cont.invokeOnCancellation {
                            try {
                                conv.cancelProcess()
                            } catch (_: Throwable) {
                            }
                            retire(conv)
                        }
                        try {
                            conv.sendMessageStream(contents, callback)
                        } catch (t: Throwable) {
                            if (!gate.isCompleted) gate.complete(Unit)
                            if (finished.compareAndSet(false, true) && cont.isActive) {
                                cont.resumeWithException(t)
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                retire(conv)
                throw ce
            } catch (t: Throwable) {
                retire(conv)
                throw mapError(t)
            }
            if (result == null) {
                try {
                    conv.cancelProcess()
                } catch (_: Throwable) {
                }
                retire(conv)
                throw LocalLlmException(
                    LocalLlmException.Kind.TIMEOUT,
                    "로컬 모델 응답 시간이 초과됐어요(${timeoutMs / 1000}초). 더 작은 모델을 쓰거나 요청을 짧게 해 주세요"
                )
            }
            return@withContext result.trim()
        }
    }

    private fun mapError(t: Throwable): LocalLlmException {
        if (t is LocalLlmException) return t
        val raw = t.message?.trim().orEmpty()
        val lower = raw.lowercase()
        return when {
            raw.contains("Input is too long", ignoreCase = true) || lower.contains("too long") ||
                (lower.contains("exceeds") && lower.contains("token")) ->
                LocalLlmException(LocalLlmException.Kind.INPUT_TOO_LONG, "프롬프트가 모델의 토큰 한도(maxTokens)를 넘었어요", t)
            lower.contains("tool not found") ->
                LocalLlmException(LocalLlmException.Kind.TOOL_ERROR, "모델이 없는 도구를 불렀어요", t)
            lower.contains("exceeded recurring tool call limit") ->
                LocalLlmException(LocalLlmException.Kind.TOOL_ERROR, "도구 호출이 너무 많아 멈췄어요", t)
            else -> LocalLlmException(
                LocalLlmException.Kind.OTHER,
                "로컬 모델 추론 실패: ${raw.ifBlank { t.javaClass.simpleName }}",
                t
            )
        }
    }

    /** LiteRT-LM Message 의 텍스트 Content 들을 이어 붙인다. (thought 채널은 content 에 포함하지 않는다) */
    private fun extractText(message: Message): String {
        val contents = try {
            message.contents.contents
        } catch (_: Throwable) {
            return ""
        }
        val sb = StringBuilder()
        for (c in contents) {
            if (c is Content.Text) {
                try {
                    val t = c.text
                    if (t.isNotEmpty()) sb.append(t)
                } catch (_: Throwable) {
                }
            }
        }
        return sb.toString()
    }

    private fun requireEngine(): Engine = synchronized(this@LocalLlmEngine) { engine }
        ?.takeIf { it.isInitialized() }
        ?: throw LocalLlmException(LocalLlmException.Kind.OTHER, "로컬 모델이 아직 로드되지 않았어요")

    @Synchronized
    fun close() {
        closeInternal()
    }

    private fun closeInternal() {
        try {
            conversation?.close()
        } catch (_: Throwable) {
        }
        conversation = null
        for (entry in retiredConversations) {
            try {
                entry.first.close()
            } catch (_: Throwable) {
            }
        }
        retiredConversations.clear()
        lastCallbackGate = null
        try {
            engine?.close()
        } catch (_: Throwable) {
        }
        engine = null
        loadedPath = ""
        loadedBackend = ""
        loadedMaxTokens = 0
        loadedCaps = LitertlmHeader.ModelCapabilities()
        loadedVision = false
    }

    private fun closeConversationLocked() {
        val c = conversation ?: return
        conversation = null
        try {
            c.close()
        } catch (_: Throwable) {
        }
    }

    private fun retire(conv: Conversation) {
        synchronized(this) {
            if (conversation === conv) conversation = null
            if (retiredConversations.none { it.first === conv }) {
                retiredConversations.add(conv to SystemClock.elapsedRealtime())
            }
        }
    }

    private fun sweepRetiredLocked(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        val it = retiredConversations.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (force || now - entry.second >= RETIRED_CLOSE_DELAY_MS) {
                try {
                    entry.first.close()
                } catch (_: Throwable) {
                }
                it.remove()
            }
        }
    }

    // ---------------------------------------------------------------- breadcrumb (네이티브 크래시 진단)

    private fun writeBreadcrumb(detail: String) {
        try {
            val f = breadcrumbFile(appContext)
            f.writeText("${System.currentTimeMillis()}\n${detail.take(300)}\n")
        } catch (_: Throwable) {
        }
    }

    private fun deleteBreadcrumb() {
        try {
            val f = breadcrumbFile(appContext)
            if (f.exists()) f.delete()
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "LocalLlmEngine"

        /** v1.1.5: 모델 로드 직전에 쓰고 성공 시 지우는 breadcrumb 파일 이름 */
        const val BREADCRUMB_FILE_NAME = "last_load_breadcrumb.txt"

        fun breadcrumbFile(context: Context): File =
            File(context.applicationContext.filesDir, BREADCRUMB_FILE_NAME)

        /**
         * v1.1.6: LiteRT-LM EngineConfig.maxNumTokens 기본값.
         * v1.1.5 의 1024 는 시스템 프롬프트+도구 선언+화면 목록+응답을 담기엔 턱없이 작았다.
         * 4096 을 요청하고, 초기화가 실패하면 2048 → 1024 로 자동 하향한다.
         */
        const val DEFAULT_MAX_TOKENS = 4096

        /** v1.1.6: 한 번의 모델 응답(도구 호출 한 라운드 포함)에 허용할 최대 출력 토큰. 폭주 방지. */
        const val OUTPUT_MAX_TOKENS = 768

        /** v1.1.6: 한 턴(도구 루프 포함)의 전체 대기 한도. */
        const val DEFAULT_TURN_TIMEOUT_MS = 180_000L

        /** v1.1.6: 취소된 대화의 JNI 콜백 정리를 기다리는 최대 시간. */
        private const val CALLBACK_GATE_TIMEOUT_MS = 2_000L

        /** v1.1.6: 취소·오류로 내려 둔 대화를 닫기까지의 유예 시간(네이티브 콜백이 완전히 빠져나갈 때까지). */
        private const val RETIRED_CLOSE_DELAY_MS = 20_000L
    }
}
