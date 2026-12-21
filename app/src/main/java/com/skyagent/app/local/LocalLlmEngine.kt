package com.skyagent.app.local

import android.content.Context
import android.util.Log
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.google.mediapipe.tasks.genai.llminference.ProgressListener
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
 * v1.1.0 / v1.1.1 / v1.1.2: MediaPipe LLM Inference API (`com.google.mediapipe:tasks-genai:0.10.35`)를 감싼
 * 온디바이스 LLM 엔진.
 *
 *  - v1.1.2 진단·수정:
 *      · CPU를 안전한 기본 백엔드로 고정한다. GPU는 사용자가 고른 경우에만 시도하고, 실패하면
 *        예외를 삼키지 않고 "GPU 실패 → CPU 전환" 사실을 콜백으로 알린 뒤 CPU로 다시 로드한다.
 *        (일부 기기에서 GPU 로드는 예외 없이 수십 초를 잡아먹는 경우가 있어, 로딩 단계마다
 *        진행 문구를 콜백해 사용자가 로딩 중인지 멈춘 것인지 바로 알 수 있게 했다)
 *      · 로드 시작 → 파일 검증 → 엔진 생성 → 완료까지 단계별 onStage 콜백을 호출한다.
 *      · 생성 호출을 Mutex 로 직렬화해 같은 엔진에 동시 호출이 겹치지 않게 한다.
 *      · 생성 호출에는 타임아웃(기본 60초)을 걸어 무한 대기("생각 중…")를 막는다.
 *      · 파일 헤더(PK / LITERTLM / TFL3)를 먼저 검사해 손상·미완성 다운로드이면 네이티브 호출 전에
 *        명확한 오류를 낸다.
 *  - 한 번의 호출마다 새 세션을 만들어(단일 프롬프트 → 응답) 대화 상태가 섞이지 않게 한다.
 */
class LocalLlmEngine(context: Context) {

    private val appContext = context.applicationContext

    private var inference: LlmInference? = null
    private var loadedPath: String = ""
    private var loadedBackend: String = ""
    private var loadedMaxTokens: Int = 0
    private var lastLoadNote: String = ""

    private val loadMutex = Mutex()
    private val generateMutex = Mutex()

    @Synchronized
    private fun isLoaded(path: String, backend: String, maxTokens: Int): Boolean =
        inference != null && loadedPath == path && loadedMaxTokens == maxTokens &&
            (loadedBackend == backend || (backend == "GPU" && loadedBackend == "CPU"))

    /** 실제로 로드된 백엔드("CPU"/"GPU"). GPU 로드 실패 후 CPU 로 폴백했으면 "CPU". */
    fun loadedBackend(): String = synchronized(this) { loadedBackend }

    /** v1.1.2: 로드가 완료되어 바로 추론할 수 있는지. */
    fun isReady(): Boolean = synchronized(this) { inference != null }

    /** v1.1.2: 마지막 로드에서 GPU→CPU 폴백 등 부가 안내 문구가 있으면 돌려준다. */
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
            Log.i(TAG, "loading model ${file.name} (${file.length() / (1024 * 1024)}MB) requested=$requestedBackend maxTokens=$clampedMaxTokens")

            var usedBackend = requestedBackend
            onStage("엔진 초기화 중… ($requestedBackend)")
            val created = if (requestedBackend == "GPU") {
                try {
                    create(modelPath, clampedMaxTokens, LlmInference.Backend.GPU)
                } catch (t: Throwable) {
                    Log.w(TAG, "GPU 백엔드 로드 실패 — CPU로 재시도", t)
                    onStage("GPU 로드 실패 → CPU로 다시 초기화 중…")
                    usedBackend = "CPU"
                    lastLoadNote = "GPU 로드에 실패해 CPU로 전환했습니다"
                    try {
                        create(modelPath, clampedMaxTokens, LlmInference.Backend.CPU)
                    } catch (t2: Throwable) {
                        throw wrapLoadError(t2, file)
                    }
                }
            } else {
                try {
                    create(modelPath, clampedMaxTokens, LlmInference.Backend.CPU)
                } catch (t: Throwable) {
                    throw wrapLoadError(t, file)
                }
            }
            synchronized(this@LocalLlmEngine) {
                inference = created
                loadedPath = modelPath
                loadedBackend = usedBackend
                loadedMaxTokens = clampedMaxTokens
            }
            Log.i(TAG, "local model loaded: ${file.name} backend=$usedBackend maxTokens=$clampedMaxTokens")
            onStage("로드 완료 ($usedBackend)")
        }
    }

    private fun create(modelPath: String, maxTokens: Int, backend: LlmInference.Backend): LlmInference {
        val options = LlmInference.LlmInferenceOptions.builder()
            .setModelPath(modelPath)
            .setMaxTokens(maxTokens)
            .setMaxTopK(64)
            .setPreferredBackend(backend)
            .build()
        return LlmInference.createFromOptions(appContext, options)
    }

    private fun wrapLoadError(t: Throwable, file: File): Throwable {
        val raw = t.message?.trim().orEmpty()
        val lower = raw.lowercase()
        val ext = file.extension.lowercase()
        val detail = when {
            raw.contains("Input is too long", ignoreCase = true) ->
                "프롬프트가 모델의 토큰 한도를 넘었어요"
            lower.contains("unable to open zip archive") || lower.contains("failed to read") ->
                "모델 파일이 손상되었거나 다운로드가 덜 끝났어요(.task 파일은 zip 형식). 삭제 후 다시 다운로드해 주세요"
            lower.contains("unable to map file") || lower.contains("failed to allocate") || lower.contains("out of memory") ->
                "메모리가 부족해 모델을 메모리에 올리지 못했어요. 다른 앱을 닫거나 더 작은 모델을 사용해 주세요"
            lower.contains("unsupported or unknown file format") || lower.contains("should be 'tfl3'") ||
                lower.contains("not a valid model") || lower.contains("unsupported") -> {
                if (ext == "litertlm") {
                    "이 기기·런타임에서는 .litertlm 형식을 열지 못했어요. 초경량 모델 Gemma 3 270M IT Q8(.task)을 사용해 주세요"
                } else {
                    "이 모델 파일 형식은 이 기기에서 열 수 없어요. 모델 파일을 삭제 후 다시 다운로드하거나 다른 모델을 사용해 주세요"
                }
            }
            lower.contains("no such file") || lower.contains("file does not exist") ->
                "모델 파일을 찾을 수 없어요. 로컬 모델 창에서 다시 다운로드해 주세요"
            t is UnsatisfiedLinkError ->
                "tasks-genai 네이티브 라이브러리(arm64-v8a)를 불러오지 못했어요"
            raw.isNotBlank() -> raw.take(240)
            else -> t.javaClass.simpleName
        }
        return IllegalStateException("모델 로드 실패(${file.name}): $detail")
    }

    /** 파일 앞부분을 읽어 손상·미완성 다운로드를 네이티브 로드 전에 걸러 낸다. */
    private fun validateModelFile(file: File) {
        val header = ByteArray(8)
        val read = try {
            RandomAccessFile(file, "r").use { raf -> raf.read(header) }
        } catch (t: Throwable) {
            0
        }
        if (read < 2) {
            throw IllegalStateException("모델 파일이 손상되었거나 다운로드가 덜 끝났어요(헤더를 읽을 수 없어요): ${file.name}")
        }
        val isZip = header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte()
        val ascii = String(header, 0, read, Charsets.US_ASCII)
        val isLitertLm = ascii.startsWith("LITERTLM")
        val isTflite = read >= 8 && header[4] == 'T'.code.toByte() && header[5] == 'F'.code.toByte() &&
            header[6] == 'L'.code.toByte() && header[7] == '3'.code.toByte()
        if (!isZip && !isLitertLm && !isTflite) {
            throw IllegalStateException(
                "모델 파일 형식이 올바르지 않아요(손상되었거나 다운로드가 덜 끝났을 수 있어요): ${file.name}. " +
                    "'로컬 모델' 창에서 삭제 후 다시 다운로드해 주세요."
            )
        }
    }

    private fun requireInference(): LlmInference = synchronized(this@LocalLlmEngine) { inference }
        ?: throw IllegalStateException("로컬 모델이 아직 로드되지 않았어요")

    /**
     * 문자열의 토큰 수를 재다. 실패하면 -1. 프롬프트 예산 계산에 쓴다.
     * (이 호출은 네이티브 세션을 새로 여는 비용이 있어 호출 횟수를 줄여서 쓴다)
     */
    fun sizeInTokens(text: String): Int {
        val engine = synchronized(this@LocalLlmEngine) { inference } ?: return -1
        return try {
            engine.sizeInTokens(text)
        } catch (t: Throwable) {
            Log.w(TAG, "sizeInTokens failed: ${t.message}")
            -1
        }
    }

    /** 프롬프트 하나를 넣고 스트리밍 응답을 끝까지 모아 반환한다. 호출은 Mutex 로 직렬화된다. */
    suspend fun generate(prompt: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): String = generateMutex.withLock {
        withContext(Dispatchers.IO) {
            val engine = requireInference()
            if (prompt.isBlank()) throw IllegalStateException("프롬프트가 비어 있어요")
            val sessionOptions = LlmInferenceSession.LlmInferenceSessionOptions.builder()
                .setTopK(40)
                .setTopP(0.95f)
                .setTemperature(0.3f)
                .build()
            val session = try {
                LlmInferenceSession.createFromOptions(engine, sessionOptions)
            } catch (t: Throwable) {
                throw IllegalStateException("로컬 모델 세션을 만들지 못했어요: ${t.message ?: t.javaClass.simpleName}")
            }
            try {
                val result = withTimeoutOrNull(timeoutMs) {
                    suspendCancellableCoroutine<String> { cont ->
                        val sb = StringBuilder()
                        val finished = AtomicBoolean(false)
                        val listener = ProgressListener<String> { partialResult, done ->
                            try {
                                if (partialResult != null) sb.append(partialResult)
                                if (done && finished.compareAndSet(false, true)) {
                                    if (cont.isActive) cont.resume(sb.toString())
                                }
                            } catch (t: Throwable) {
                                if (finished.compareAndSet(false, true) && cont.isActive) {
                                    cont.resumeWithException(t)
                                }
                            }
                        }
                        cont.invokeOnCancellation {
                            try {
                                session.cancelGenerateResponseAsync()
                            } catch (_: Throwable) {
                            }
                        }
                        try {
                            session.addQueryChunk(prompt)
                            session.generateResponseAsync(listener)
                        } catch (t: Throwable) {
                            if (finished.compareAndSet(false, true) && cont.isActive) {
                                cont.resumeWithException(t)
                            }
                        }
                    }
                }
                if (result == null) {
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
                    session.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    @Synchronized
    fun close() {
        closeInternal()
    }

    private fun closeInternal() {
        try {
            inference?.close()
        } catch (_: Throwable) {
        }
        inference = null
        loadedPath = ""
        loadedBackend = ""
        loadedMaxTokens = 0
    }

    companion object {
        private const val TAG = "LocalLlmEngine"

        /**
         * LlmInferenceOptions.maxTokens: 입력 토큰 + 출력 토큰 합계 한도.
         * 내장 모델 대부분(ekv1280)의 KV 캐시 1280 안에 안전하게 들어오는 값이다.
         */
        const val DEFAULT_MAX_TOKENS = 1024

        /** 출력용으로 예약해 두는 토큰(프롬프트 예산 = maxTokens - 이 값). */
        const val OUTPUT_RESERVE_TOKENS = 260

        const val DEFAULT_TIMEOUT_MS = 60_000L
    }
}
