package com.skyagent.app.local

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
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

/**
 * v1.1.5: 온디바이스 LLM 엔진 — **LiteRT-LM (`com.google.ai.edge.litertlm:litertlm-android:0.21.0`)**
 *
 *  v1.1.4 까지 쓰던 MediaPipe `tasks-genai:0.10.35` 는 내장 LiteRT-LM 런타임이 0.20.0 보다 낮아
 *  Gemma 4 `.litertlm`(min_runtime_version 0.20.0)을 로드할 때 네이티브 SIGSEGV/SIGABRT 로
 *  앱이 강제 종료됐다. v1.1.5 부터 공식 LiteRT-LM Android SDK 로 갈아탄다.
 *
 *  - 로드: `Engine(EngineConfig(modelPath, backend, maxNumTokens, cacheDir))` → `engine.initialize()`
 *  - 턴마다: `engine.createConversation(ConversationConfig(samplerConfig = SamplerConfig(...)))`
 *            → `conversation.sendMessageStream(prompt, MessageCallback)` → 수집 → `conversation.close()`
 *  - 종료: `engine.close()`
 *  - CPU 기본, GPU 는 사용자가 고를 때만 시도하고 실패하면 CPU 로 폴백.
 *  - 로드 전에 `.litertlm` 헤더의 `min_runtime_version` 을 검사해 내장 런타임(0.21.0)보다 높으면
 *    네이티브를 타기 전에 차단한다.
 *  - 로드 직전 breadcrumb(`last_load_breadcrumb.txt`)를 남기고 성공하면 지운다.
 *    (네이티브 크래시는 try/catch 로 못 잡으므로 다음 실행에서 SkyAgentApp 이
 *     ActivityManager.getHistoricalProcessExitReasons() 와 함께 원인을 판별한다)
 */
class LocalLlmEngine(context: Context) {

    private val appContext = context.applicationContext

    private var engine: Engine? = null
    private var loadedPath: String = ""
    private var loadedBackend: String = ""
    private var loadedMaxTokens: Int = 0
    private var lastLoadNote: String = ""

    private val loadMutex = Mutex()
    private val generateMutex = Mutex()

    @Synchronized
    private fun isLoaded(path: String, backend: String, maxTokens: Int): Boolean =
        engine != null && loadedPath == path && loadedMaxTokens == maxTokens &&
            (loadedBackend == backend || (backend == "GPU" && loadedBackend == "CPU"))

    /** 실제로 로드된 백엔드("CPU"/"GPU"). GPU 로드 실패 후 CPU 로 폴백했으면 "CPU". */
    fun loadedBackend(): String = synchronized(this) { loadedBackend }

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
            val clampedMaxTokens = maxTokens.coerceIn(512, 2048)
            val requestedBackend = if (backendName.equals("GPU", ignoreCase = true)) "GPU" else "CPU"
            if (isLoaded(modelPath, requestedBackend, clampedMaxTokens)) {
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
            Log.i(
                TAG,
                "loading model ${file.name} (${file.length() / (1024 * 1024)}MB) requested=$requestedBackend " +
                    "maxTokens=$clampedMaxTokens minRuntime=${minRuntime ?: "(none)"} sdk=${LitertlmHeader.RUNTIME_VERSION}"
            )

            var usedBackend = requestedBackend
            onStage("엔진 초기화 중… ($requestedBackend)")
            // v1.1.5: 네이티브 크래시 진단용 breadcrumb — 로드 성공 시 삭제한다.
            writeBreadcrumb("모델 로드 시작 · ${file.name} · $requestedBackend · maxTokens=$clampedMaxTokens")

            val created = if (requestedBackend == "GPU") {
                try {
                    create(modelPath, clampedMaxTokens, Backend.GPU())
                } catch (t: Throwable) {
                    Log.w(TAG, "GPU 백엔드 로드 실패 — CPU로 재시도", t)
                    onStage("GPU 로드 실패 → CPU로 다시 초기화 중…")
                    usedBackend = "CPU"
                    lastLoadNote = "GPU 로드에 실패해 CPU로 전환했습니다"
                    writeBreadcrumb("GPU 로드 실패 후 CPU 재시도 · ${file.name} · CPU · maxTokens=$clampedMaxTokens")
                    try {
                        create(modelPath, clampedMaxTokens, Backend.CPU())
                    } catch (t2: Throwable) {
                        throw wrapLoadError(t2, file)
                    }
                }
            } else {
                try {
                    create(modelPath, clampedMaxTokens, Backend.CPU())
                } catch (t: Throwable) {
                    throw wrapLoadError(t, file)
                }
            }
            synchronized(this@LocalLlmEngine) {
                engine = created
                loadedPath = modelPath
                loadedBackend = usedBackend
                loadedMaxTokens = clampedMaxTokens
            }
            deleteBreadcrumb()
            Log.i(TAG, "local model loaded: ${file.name} backend=$usedBackend maxTokens=$clampedMaxTokens")
            onStage("로드 완료 ($usedBackend)")
        }
    }

    private fun create(modelPath: String, maxTokens: Int, backend: Backend): Engine {
        val config = EngineConfig(
            modelPath = modelPath,
            backend = backend,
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
            lower.contains("unable to map file") || lower.contains("failed to allocate") || lower.contains("out of memory") ->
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
        return IllegalStateException("모델 로드 실패(${file.name}): $detail")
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

    /**
     * 문자열의 토큰 수를 재다. 실패하면 -1.
     * v1.1.5: LiteRT-LM 0.21.0 에는 독립 sizeInTokens API 가 없다(Conversation.tokenCount 는 턴 이후 값).
     * 호출부(LocalAgentController)는 -1 이면 자체 한글/영문 근사 토큰 예산으로 안전하게 줄여 간다.
     */
    @Suppress("UNUSED_PARAMETER")
    fun sizeInTokens(text: String): Int {
        // LiteRT-LM 0.21.0 에는 독립 sizeInTokens API 가 없다(Conversation.tokenCount 는 턴 이후 값).
        // 호출부는 -1 이면 자체 한글/영문 근사 토큰 예산으로 안전하게 프롬프트를 줄여 간다.
        return -1
    }

    /** 프롬프트 하나를 보내고 스트리밍 응답을 모두 모아 반환한다. 호출은 Mutex 로 직렬화된다. */
    suspend fun generate(prompt: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): String = generateMutex.withLock {
        withContext(Dispatchers.IO) {
            val eng = requireEngine()
            if (prompt.isBlank()) throw IllegalStateException("프롬프트가 비어 있어요")
            val conversationConfig = ConversationConfig(
                samplerConfig = SamplerConfig(
                    topK = 40,
                    topP = 0.95,
                    temperature = 0.3
                )
            )
            val conversation = try {
                eng.createConversation(conversationConfig)
            } catch (t: Throwable) {
                throw IllegalStateException("로컬 모델 대화를 만들지 못했어요: ${t.message ?: t.javaClass.simpleName}")
            }
            try {
                val result = withTimeoutOrNull(timeoutMs) {
                    suspendCancellableCoroutine<String> { cont ->
                        val sb = StringBuilder()
                        val finished = AtomicBoolean(false)
                        val callback = object : MessageCallback {
                            override fun onMessage(message: Message) {
                                try {
                                    val chunk = extractText(message)
                                    if (chunk.isNotEmpty()) sb.append(chunk)
                                } catch (_: Throwable) {
                                }
                            }

                            override fun onDone() {
                                if (finished.compareAndSet(false, true) && cont.isActive) {
                                    cont.resume(sb.toString())
                                }
                            }

                            override fun onError(error: Throwable) {
                                if (finished.compareAndSet(false, true) && cont.isActive) {
                                    cont.resumeWithException(error)
                                }
                            }
                        }
                        cont.invokeOnCancellation {
                            try {
                                conversation.cancelProcess()
                            } catch (_: Throwable) {
                            }
                        }
                        try {
                            conversation.sendMessageStream(prompt, callback)
                        } catch (t: Throwable) {
                            if (finished.compareAndSet(false, true) && cont.isActive) {
                                cont.resumeWithException(t)
                            }
                        }
                    }
                }
                if (result == null) {
                    try {
                        conversation.cancelProcess()
                    } catch (_: Throwable) {
                    }
                    throw IllegalStateException("로컬 모델 응답 시간이 초과됐어요(${timeoutMs / 1000}초). 더 작은 모델을 쓰거나 요청을 짧게 해 주세요")
                }
                return@withContext result.trim()
            } catch (t: IllegalStateException) {
                throw t
            } catch (t: Throwable) {
                val raw = t.message?.trim().orEmpty()
                val msg = if (raw.contains("Input is too long", ignoreCase = true)) {
                    "프롬프트가 모델의 토큰 한도(maxTokens)를 넘었어요"
                } else raw.ifBlank { t.javaClass.simpleName }
                throw IllegalStateException("로컬 모델 추론 실패: $msg")
            } finally {
                try {
                    conversation.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** LiteRT-LM Message 의 텍스트 Content 들을 이어 붙인다. */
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
        ?: throw IllegalStateException("로컬 모델이 아직 로드되지 않았어요")

    @Synchronized
    fun close() {
        closeInternal()
    }

    private fun closeInternal() {
        try {
            engine?.close()
        } catch (_: Throwable) {
        }
        engine = null
        loadedPath = ""
        loadedBackend = ""
        loadedMaxTokens = 0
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
         * LiteRT-LM EngineConfig.maxNumTokens: 컨텍스트(입력+출력) 토큰 한도.
         * 내장 모델 대부분의 KV 캐시 안에 안전하게 들어오는 값이다.
         */
        const val DEFAULT_MAX_TOKENS = 1024

        /** 출력용으로 예약해 두는 토큰(프롬프트 예산 = maxTokens - 이 값). */
        const val OUTPUT_RESERVE_TOKENS = 260

        const val DEFAULT_TIMEOUT_MS = 60_000L
    }
}
