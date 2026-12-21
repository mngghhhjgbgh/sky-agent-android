package com.skyagent.app.local

import android.content.Context
import android.util.Log
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.google.mediapipe.tasks.genai.llminference.ProgressListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * v1.1.0 / v1.1.1: MediaPipe LLM Inference API (`com.google.mediapipe:tasks-genai:0.10.35`)를 감싼
 * 온디바이스 LLM 엔진.
 *
 *  - v1.1.1 진단·수정:
 *      · AAR 네이티브(libllm_inference_engine_jni.so)에 LiteRT-LM 런타임과 `litert_lm_loader`/`.litertlm`
 *        판별 코드가 들어 있어 `.task`(MediaPipe Task zip)와 `.litertlm`(LITERTLM 매직) 둘 다 같은
 *        `LlmInference` 경로로 열 수 있다. 단, 파일 헤더(PK / LITERTLM / TFL3)를 먼저 검사해
 *        손상된 파일·덜 끝난 다운로드이면 네이티브 호출 전에 명확한 오류를 낸다.
 *      · `LlmInferenceOptions.maxTokens` 는 natvie 가 "입력 토큰 + 출력 토큰" 합계 한도로 강제한다
 *        (초과 시 "Input is too long for the model to process ... maxTokens(...)"). 기본 1024 로 두되
 *        프롬프트 예산 계산에 이 값을 쓰고, `sizeInTokens` 로 실제 토큰 수를 잰다.
 *      · GPU 백엔드 로드가 실패하면 CPU 로 한 번 더 시도한다.
 *      · 생성 호출에는 타임아웃(기본 60초)을 걸어 무한 대기("생각 중…")를 막는다.
 *  - 한 번의 호출마다 새 세션을 만들어(단일 프롬프트 → 응답) 대화 상태가 섞이지 않게 한다.
 */
class LocalLlmEngine(context: Context) {

    private val appContext = context.applicationContext

    private var inference: LlmInference? = null
    private var loadedPath: String = ""
    private var loadedBackend: String = ""
    private var loadedMaxTokens: Int = 0

    @Synchronized
    private fun isLoaded(path: String, backend: String, maxTokens: Int): Boolean =
        inference != null && loadedPath == path && loadedBackend == backend && loadedMaxTokens == maxTokens

    /** 실제로 로드된 백엔드("CPU"/"GPU"). GPU 로드 실패 후 CPU 로 폴백했으면 "CPU". */
    fun loadedBackend(): String = synchronized(this) { loadedBackend }

    /** 모델을 로드한다. 이미 같은 모델·백엔드·maxTokens 로 로드되어 있으면 그대로 재사용한다. */
    suspend fun load(modelPath: String, maxTokens: Int = DEFAULT_MAX_TOKENS, backendName: String = "CPU") =
        withContext(Dispatchers.IO) {
            val clampedMaxTokens = maxTokens.coerceIn(512, 2048)
            if (isLoaded(modelPath, backendName, clampedMaxTokens)) return@withContext
            synchronized(this@LocalLlmEngine) { closeInternal() }
            val file = File(modelPath)
            if (!file.exists() || file.length() <= 0L) {
                throw IllegalStateException("모델 파일을 찾을 수 없어요: $modelPath")
            }
            validateModelFile(file)
            val wantGpu = backendName.equals("GPU", ignoreCase = true)
            var usedBackend = if (wantGpu) "GPU" else "CPU"
            val created = try {
                create(modelPath, clampedMaxTokens, if (wantGpu) LlmInference.Backend.GPU else LlmInference.Backend.CPU)
            } catch (t: Throwable) {
                if (!wantGpu) throw wrapLoadError(t, file)
                Log.w(TAG, "GPU 백엔드 로드 실패 — CPU로 재시도", t)
                usedBackend = "CPU"
                try {
                    create(modelPath, clampedMaxTokens, LlmInference.Backend.CPU)
                } catch (t2: Throwable) {
                    throw wrapLoadError(t2, file)
                }
            }
            synchronized(this@LocalLlmEngine) {
                inference = created
                loadedPath = modelPath
                loadedBackend = usedBackend
                loadedMaxTokens = clampedMaxTokens
            }
            Log.i(TAG, "local model loaded: ${file.name} backend=$usedBackend maxTokens=$clampedMaxTokens")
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
        val detail = when {
            raw.contains("Input is too long", ignoreCase = true) ->
                "프롬프트가 모델의 토큰 한도를 넘었어요"
            raw.contains("Unsupported", ignoreCase = true) || raw.contains("not a valid model", ignoreCase = true) ->
                "이 모델 파일 형식은 이 기기에서 열 수 없어요"
            t is UnsatisfiedLinkError ->
                "tasks-genai 네이티브 라이브러리(arm64-v8a)를 불러오지 못했어요"
            raw.isNotBlank() -> raw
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

    /** 문자열의 토큰 수를 재다. 실패하면 -1. 프롬프트 예산 계산에 쓴다. */
    fun sizeInTokens(text: String): Int {
        val engine = synchronized(this@LocalLlmEngine) { inference } ?: return -1
        return try {
            engine.sizeInTokens(text)
        } catch (t: Throwable) {
            Log.w(TAG, "sizeInTokens failed: ${t.message}")
            -1
        }
    }

    /** 프롬프트 하나를 넣고 스트리밍 응답을 끝까지 모아 반환한다. */
    suspend fun generate(prompt: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): String = withContext(Dispatchers.IO) {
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
                throw IllegalStateException("로컬 모델 응답 시간이 초과됐어요(${timeoutMs / 1000}초)")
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
