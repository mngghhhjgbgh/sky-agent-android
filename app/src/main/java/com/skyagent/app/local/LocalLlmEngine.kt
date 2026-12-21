package com.skyagent.app.local

import android.content.Context
import android.util.Log
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.google.mediapipe.tasks.genai.llminference.ProgressListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * v1.1.0: MediaPipe LLM Inference API (`com.google.mediapipe:tasks-genai:0.10.35`)를 감싼
 * 온디바이스 LLM 엔진.
 *
 *  - `.task` (MediaPipe Task Bundle) 와 `.litertlm` (LiteRT-LM) 파일을 같은 `LlmInference` 로딩 경로로 읽는다.
 *  - 모델 로딩은 수 초~수십 초 걸릴 수 있어 IO 디스패처에서 수행한다.
 *  - GPU 백엔드 로딩이 실패하면 CPU 로 한 번 더 시도한다.
 *  - 한 번의 호출마다 새 세션을 만들어(단일 프롬프트 → 응답) 대화 상태가 섞이지 않게 한다.
 *    (에이전트 루프는 매 단계 프롬프트에 화면 상태와 이전 단계를 직접 넣어 호출한다)
 */
class LocalLlmEngine(context: Context) {

    private val appContext = context.applicationContext

    private var inference: LlmInference? = null
    private var loadedPath: String = ""
    private var loadedBackend: String = ""

    @Synchronized
    private fun isLoaded(path: String, backend: String): Boolean =
        inference != null && loadedPath == path && loadedBackend == backend

    /** 모델을 로드한다. 이미 같은 모델·백엔드로 로드되어 있으면 그대로 재사용한다. */
    suspend fun load(modelPath: String, maxTokens: Int = 1024, backendName: String = "CPU") =
        withContext(Dispatchers.IO) {
            if (isLoaded(modelPath, backendName)) return@withContext
            synchronized(this@LocalLlmEngine) { closeInternal() }
            val file = java.io.File(modelPath)
            if (!file.exists() || file.length() <= 0L) {
                throw IllegalStateException("모델 파일을 찾을 수 없어요: $modelPath")
            }
            val wantGpu = backendName.equals("GPU", ignoreCase = true)
            val created = try {
                create(modelPath, maxTokens, if (wantGpu) LlmInference.Backend.GPU else LlmInference.Backend.CPU)
            } catch (t: Throwable) {
                if (!wantGpu) throw t
                Log.w(TAG, "GPU 백엔드 로드 실패 — CPU로 재시도", t)
                create(modelPath, maxTokens, LlmInference.Backend.CPU)
            }
            synchronized(this@LocalLlmEngine) {
                inference = created
                loadedPath = modelPath
                loadedBackend = if (wantGpu) "GPU" else "CPU"
            }
        }

    private fun create(modelPath: String, maxTokens: Int, backend: LlmInference.Backend): LlmInference {
        val options = LlmInference.LlmInferenceOptions.builder()
            .setModelPath(modelPath)
            .setMaxTokens(maxTokens.coerceIn(512, 4096))
            .setMaxTopK(64)
            .setPreferredBackend(backend)
            .build()
        return LlmInference.createFromOptions(appContext, options)
    }

    /** 프롬프트 하나를 넣고 스트리밍 응답을 끝까지 모아 반환한다. */
    suspend fun generate(prompt: String, maxTokens: Int = 640): String = withContext(Dispatchers.IO) {
        val engine = synchronized(this@LocalLlmEngine) { inference }
            ?: throw IllegalStateException("로컬 모델이 아직 로드되지 않았어요")
        val sessionOptions = LlmInferenceSession.LlmInferenceSessionOptions.builder()
            .setTopK(40)
            .setTopP(0.95f)
            .setTemperature(0.3f)
            .build()
        val session = LlmInferenceSession.createFromOptions(engine, sessionOptions)
        try {
            suspendCancellableCoroutine<String> { cont ->
                val sb = StringBuilder()
                val finished = AtomicBoolean(false)
                val listener: ProgressListener = object : ProgressListener {
                    override fun run(partialResult: Any?, done: Boolean) {
                        try {
                            if (partialResult != null) sb.append(partialResult.toString())
                            if (done && finished.compareAndSet(false, true)) {
                                if (cont.isActive) cont.resume(sb.toString().take(maxTokens * 8))
                            }
                        } catch (t: Throwable) {
                            if (finished.compareAndSet(false, true) && cont.isActive) {
                                cont.resumeWithException(t)
                            }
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
    }

    companion object {
        private const val TAG = "LocalLlmEngine"
    }
}
