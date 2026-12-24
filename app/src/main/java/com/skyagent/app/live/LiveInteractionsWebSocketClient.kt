package com.skyagent.app.live

import android.util.Base64
import android.util.Log
import com.skyagent.app.i18n.L
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * v1.2.8-test (code 53): Live Interactions API WebSocket(`wss://…/v1beta/interactions/live`) 클라이언트.
 *
 * WebRTC 를 지원하지만 BidiGenerateContent 는 지원하지 않는 `gemini-live-duplex-1` 의 WebSocket 폴백이다.
 * (gemini-live-1 의 폴백은 기존 BidiGenerateContent [GeminiLiveClient] 를 그대로 쓴다.)
 *
 * 흐름: REST 로 interaction 생성 → WSS 연결(x-goog-api-key) → `interaction.connect` 이벤트 →
 *       `interaction.connected` 수신 시 onSetupComplete.
 * 오디오: `input.audio.append`(16kHz PCM base64) / `output.audio.append`(24kHz PCM base64) — 서비스의
 *         기존 AudioStreamer/AudioPlayer/라우터가 그대로 동작한다.
 * 비디오: `input.video.append`(1 FPS JPEG base64) — 우선순위 송신 큐(오디오 우선·최신 비디오 1장).
 */
class LiveInteractionsWebSocketClient(
    private val modelId: String,
    private val listener: GeminiLiveClient.Listener
) : LiveSessionClient {

    private val guard = ConnectionGuard()

    @Volatile
    private var currentGen: Long = 0L

    @Volatile
    private var closed: Boolean = false

    @Volatile
    private var ready: Boolean = false

    @Volatile
    private var terminalNotified: Boolean = false

    @Volatile
    private var interactionId: String = ""

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var sendQueue: PrioritySendQueue? = null

    private var writerThread: Thread? = null

    @Volatile
    private var lastVideoWait: Long = 0L

    private val dispatcher = LiveInteractionsEventDispatcher(
        listener = listener,
        modelId = modelId,
        audioDecoder = { b64 -> Base64.decode(b64, Base64.DEFAULT) },
        onReady = {
            if (!closed && guard.isCurrent(currentGen)) {
                ready = true
                listener.onSetupComplete()
            }
        },
        onTerminal = { code, reason -> notifyTerminalOnce(code, reason) }
    )

    override val transportLabel: String
        get() = LiveTransportPolicy.transportLabel(LiveTransportPolicy.TRANSPORT_WS_INTERACTIONS)

    override fun connect(apiKey: String, setupMessage: JSONObject) {
        val gen = guard.open()
        currentGen = gen
        closed = false
        ready = false
        terminalNotified = false
        interactionId = ""
        val key = apiKey.trim()
        val thread = Thread({
            try {
                connectBlocking(gen, key, setupMessage)
            } catch (t: Throwable) {
                if (!closed && guard.isCurrent(gen)) {
                    Log.w(TAG, "Live Interactions WS connect failed: ${t.message}", t)
                    terminalNotified = true
                    try {
                        listener.onFailure(t)
                    } catch (_: Throwable) {
                    }
                }
            }
        }, "SkyLiveInteractionsWsConnect")
        thread.isDaemon = true
        thread.start()
    }

    private fun connectBlocking(gen: Long, apiKey: String, setupMessage: JSONObject) {
        val body = LiveInteractionsProtocol.buildCreateInteractionBody(
            setupMessage = setupMessage,
            modelId = modelId,
            english = !L.isKo,
            transport = LiveTransportPolicy.TRANSPORT_WS_INTERACTIONS
        )
        val request = Request.Builder()
            .url(LiveInteractionsProtocol.createInteractionUrl())
            .header("x-goog-api-key", apiKey)
            .header("content-type", "application/json")
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val createText = restClient.newCall(request).execute().use { resp ->
            val text = resp.body?.string() ?: ""
            if (!resp.isSuccessful) {
                val detail = try {
                    JSONObject(text).optJSONObject("error")?.optString("message", "").orEmpty()
                } catch (_: Throwable) {
                    ""
                }
                throw RuntimeException("HTTP ${resp.code}: ${detail.ifBlank { text.take(200) }}")
            }
            text
        }
        val id = LiveInteractionsProtocol.parseCreateResponseId(createText)
            ?: throw RuntimeException("interaction id missing: ${createText.take(160)}")
        if (closed || !guard.isCurrent(gen)) return
        interactionId = id

        val wsRequest = Request.Builder()
            .url(LiveInteractionsProtocol.LIVE_WS_URL)
            .header("x-goog-api-key", apiKey)
            .build()
        val ws = wsClient.newWebSocket(wsRequest, object : WebSocketListener() {
            private fun isCurrent(): Boolean = guard.isCurrent(gen) && !closed

            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!isCurrent()) {
                    try {
                        webSocket.close(1000, null)
                    } catch (_: Throwable) {
                    }
                    return
                }
                Log.i(TAG, "Live Interactions WS open (gen=$gen)")
                listener.onOpen()
                val connectEvent = LiveInteractionsProtocol.interactionConnectEvent(id).toString()
                val ok = webSocket.send(connectEvent)
                if (!ok) Log.w(TAG, "interaction.connect send returned false")
                if (isCurrent()) {
                    val q = PrioritySendQueue()
                    sendQueue = q
                    startWriter(gen, q)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isCurrent()) return
                dispatcher.dispatch(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!isCurrent()) return
                dispatcher.dispatch(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (!guard.isCurrent(gen)) return
                closed = true
                ready = false
                closeWriter()
                notifyTerminalOnce(code, reason)
                try {
                    webSocket.close(1000, null)
                } catch (_: Throwable) {
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!guard.isCurrent(gen)) return
                closed = true
                ready = false
                closeWriter()
                notifyTerminalOnce(code, reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!guard.isCurrent(gen)) return
                closed = true
                ready = false
                closeWriter()
                if (terminalNotified) return
                terminalNotified = true
                try {
                    val httpCode = try {
                        response?.code
                    } catch (_: Throwable) {
                        null
                    }
                    val failure = if (httpCode != null) {
                        RuntimeException("HTTP $httpCode: ${t.message ?: ""}", t)
                    } else {
                        t
                    }
                    listener.onFailure(failure)
                } catch (_: Throwable) {
                }
            }
        })
        if (!guard.isCurrent(gen) || closed) {
            try {
                ws.cancel()
            } catch (_: Throwable) {
            }
        } else {
            socket = ws
        }
    }

    private fun startWriter(gen: Long, q: PrioritySendQueue) {
        val t = Thread {
            try {
                while (true) {
                    val e = q.take() ?: break
                    if (closed || !guard.isCurrent(gen)) break
                    val ws = socket ?: break
                    val ok = try {
                        ws.send(e.payload)
                    } catch (_: Throwable) {
                        false
                    }
                    if (e.kind == PrioritySendQueue.Kind.VIDEO) {
                        lastVideoWait = try {
                            q.onVideoSent(e)
                        } catch (_: Throwable) {
                            0L
                        }
                    }
                    if (!ok) {
                        // send 실패(닫힘 등)면 큐를 멈춘다.
                        break
                    }
                }
            } catch (_: Throwable) {
            }
        }
        t.isDaemon = true
        t.name = "SkyLiveInteractionsWsSender"
        t.start()
        writerThread = t
    }

    private fun closeWriter() {
        try {
            sendQueue?.close()
        } catch (_: Throwable) {
        }
        sendQueue = null
        writerThread = null
    }

    private fun notifyTerminalOnce(code: Int, reason: String) {
        if (terminalNotified) return
        terminalNotified = true
        closed = true
        ready = false
        try {
            listener.onClosed(code, reason)
        } catch (_: Throwable) {
        }
    }

    private fun sendRaw(payload: String): Boolean {
        val ws = socket ?: return false
        if (closed) return false
        return try {
            ws.send(payload)
        } catch (_: Throwable) {
            false
        }
    }

    override fun isReady(): Boolean = ready && !closed

    override fun disconnect() {
        try {
            if (socket != null) sendRaw(LiveInteractionsProtocol.interactionDisconnectEvent().toString())
        } catch (_: Throwable) {
        }
        closed = true
        ready = false
        guard.invalidate()
        closeWriter()
        val ws = socket
        socket = null
        try {
            ws?.close(1000, "bye")
        } catch (_: Throwable) {
        }
    }

    override fun sendAudio(pcm16k: ByteArray) {
        if (!isReady() || pcm16k.isEmpty()) return
        val b64 = Base64.encodeToString(pcm16k, Base64.NO_WRAP)
        val payload = LiveInteractionsProtocol.audioAppendEvent(b64).toString()
        val q = sendQueue
        if (q == null) sendRaw(payload) else q.offerAudio(payload)
    }

    override fun sendVideoFrame(jpeg: ByteArray): Boolean {
        if (!isReady() || jpeg.isEmpty()) return false
        val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        val payload = LiveInteractionsProtocol.videoAppendEvent(
            b64,
            LiveInteractionsProtocol.STREAM_ID_SCREEN
        ).toString()
        val q = sendQueue ?: return sendRaw(payload)
        return q.offerVideo(payload)
    }

    /** duplex 에서는 input.audio.stop 을 쓰지 않는다 — no-op. */
    override fun sendAudioStreamEnd() {}

    override fun sendText(text: String) {
        if (text.isBlank() || !isReady()) return
        if (!LiveTransportPolicy.supportsDiscreteText(modelId)) return
        sendRaw(LiveInteractionsProtocol.inputTextEvent(text).toString())
    }

    override fun sendTextMessage(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || !isReady()) return false
        if (!LiveTransportPolicy.supportsDiscreteText(modelId)) return false
        return sendRaw(LiveInteractionsProtocol.inputTextEvent(t).toString())
    }

    override fun sendClientContent(text: String, turnComplete: Boolean): Boolean = sendTextMessage(text)

    override fun sendToolResponse(
        id: String,
        name: String,
        response: JSONObject,
        screenshotJpeg: ByteArray?
    ): Boolean {
        if (!isReady()) return false
        if (screenshotJpeg != null && screenshotJpeg.isNotEmpty()) {
            // v1.2.8-test (code 58): tool_shot 스트림 1 FPS 제한 — 연속 도구 호출에서 조용히 드롭되지 않게 보장.
            synchronized(toolShotGate) {
                val now = android.os.SystemClock.elapsedRealtime()
                val wait = toolShotGate.delayNeeded(now)
                if (wait > 0L) {
                    try {
                        Thread.sleep(wait)
                    } catch (_: Throwable) {
                    }
                }
                toolShotGate.markSent(android.os.SystemClock.elapsedRealtime())
                val b64 = Base64.encodeToString(screenshotJpeg, Base64.NO_WRAP)
                sendRaw(
                    LiveInteractionsProtocol.videoAppendEvent(
                        b64,
                        LiveInteractionsProtocol.STREAM_ID_TOOL_SHOT
                    ).toString()
                )
            }
        }
        return sendRaw(LiveInteractionsProtocol.functionResultEvent(id, name, response, false).toString())
    }

    private val toolShotGate = LiveInteractionsProtocol.ToolShotGate()

    override fun sampleBacklogBytes(): Long {
        val wsBacklog = try {
            socket?.queueSize() ?: 0L
        } catch (_: Throwable) {
            0L
        }
        return wsBacklog + (sendQueue?.pendingBytes() ?: 0L)
    }

    override fun lastVideoWaitMs(): Long = lastVideoWait

    companion object {
        private const val TAG = "SkyLiveInteractionsWs"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val restClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .build()
        }

        private val wsClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(25, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }
}
