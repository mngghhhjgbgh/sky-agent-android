package com.skyagent.app.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import android.util.Base64

/**
 * v1.1.0: 같은 와이파이의 Ollama / LM Studio 같은 OpenAI 호환 로컬 서버 클라이언트.
 *
 *  - 엔드포인트: `http://192.168.x.x:11434/v1/chat/completions`
 *    (입력한 주소가 `/v1` 로 끝나면 `/chat/completions` 를, 아니면 `/v1/chat/completions` 를 붙인다)
 *  - 비전 모델이면(`vision=true`) 화면 캡처 JPEG 을 base64 `image_url` 파트로 함께 보낸다.
 */
class LocalServerClient(
    baseUrl: String,
    private val model: String = "",
    private val apiKey: String = "",
    private val vision: Boolean = false
) {
    private val rawBase: String = baseUrl.trim()

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(240, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    private fun normalizedBase(): String {
        var u = rawBase.trim().trimEnd('/')
        if (u.endsWith("/chat/completions")) u = u.removeSuffix("/chat/completions")
        if (u.endsWith("/models")) u = u.removeSuffix("/models")
        return u
    }

    fun chatEndpoint(): String {
        val u = normalizedBase()
        return when {
            u.isBlank() -> ""
            u.endsWith("/v1") -> "$u/chat/completions"
            u.contains("/v1/") -> "$u/chat/completions"
            else -> "$u/v1/chat/completions"
        }
    }

    fun modelsEndpoint(): String {
        val u = normalizedBase()
        return when {
            u.isBlank() -> ""
            u.endsWith("/v1") -> "$u/models"
            u.contains("/v1/") -> "$u/models"
            else -> "$u/v1/models"
        }
    }

    private fun addAuth(builder: Request.Builder) {
        if (apiKey.isNotBlank()) builder.header("Authorization", "Bearer ${apiKey.trim()}")
    }

    /** 연결 테스트: `/models` 를 조회해 사용 가능한 모델 목록을 사람이 읽을 문장으로 돌려준다. */
    suspend fun listModels(): String = withContext(Dispatchers.IO) {
        val url = modelsEndpoint()
        if (url.isBlank()) return@withContext "서버 주소를 먼저 입력해 주세요."
        try {
            val builder = Request.Builder().url(url).get()
            addAuth(builder)
            http.newCall(builder.build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext "연결 실패 (HTTP ${resp.code}) · ${text.take(140)}"
                }
                val names = ArrayList<String>()
                try {
                    val arr = JSONObject(text).optJSONArray("data")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val id = arr.optJSONObject(i)?.optString("id", "").orEmpty()
                            if (id.isNotBlank()) names.add(id)
                        }
                    }
                } catch (_: Throwable) {
                }
                if (names.isEmpty()) {
                    "연결 성공 · 서버가 응답했어요 (모델 목록은 비어 있음)"
                } else {
                    val configured = model.trim()
                    val mark = when {
                        configured.isBlank() -> ""
                        names.any { it == configured } -> " · 입력한 모델 '$configured' 확인됨"
                        else -> " · 입력한 '$configured' 모델은 목록에 없어요"
                    }
                    "연결 성공$mark · 모델: ${names.take(8).joinToString(", ")}" +
                        if (names.size > 8) " 외 ${names.size - 8}개" else ""
                }
            }
        } catch (t: Throwable) {
            "연결 실패: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    /** 시스템 + 사용자 프롬프트를 보내고 응답 텍스트를 돌려준다. vision=true 면 JPEG 을 함께 보낸다. */
    suspend fun chat(
        systemPrompt: String,
        userPrompt: String,
        imageJpeg: ByteArray? = null,
        maxTokens: Int = 640
    ): String = withContext(Dispatchers.IO) {
        val url = chatEndpoint()
        if (url.isBlank()) throw IllegalStateException("로컬 서버 주소가 비어 있어요")
        if (model.isBlank()) throw IllegalStateException("로컬 서버 모델 이름이 비어 있어요")

        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
        val userMsg = JSONObject().put("role", "user")
        if (vision && imageJpeg != null && imageJpeg.isNotEmpty()) {
            val parts = JSONArray()
            parts.put(JSONObject().put("type", "text").put("text", userPrompt))
            val dataUrl = "data:image/jpeg;base64," +
                Base64.encodeToString(imageJpeg, Base64.NO_WRAP)
            parts.put(
                JSONObject().put("type", "image_url")
                    .put("image_url", JSONObject().put("url", dataUrl))
            )
            userMsg.put("content", parts)
        } else {
            userMsg.put("content", userPrompt)
        }
        messages.put(userMsg)

        val payload = JSONObject()
            .put("model", model.trim())
            .put("messages", messages)
            .put("temperature", 0.3)
            .put("max_tokens", maxTokens)
            .put("stream", false)

        val builder = Request.Builder().url(url)
            .post(payload.toString().toRequestBody(JSON_MEDIA))
        addAuth(builder)
        http.newCall(builder.build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("로컬 서버 오류 (HTTP ${resp.code}): ${text.take(200)}")
            }
            val json = JSONObject(text)
            val msg = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
            val content = msg?.opt("content")
            when (content) {
                is String -> content
                is JSONArray -> {
                    val sb = StringBuilder()
                    for (i in 0 until content.length()) {
                        sb.append(content.optJSONObject(i)?.optString("text", "").orEmpty())
                    }
                    sb.toString()
                }
                else -> ""
            }
        }
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
