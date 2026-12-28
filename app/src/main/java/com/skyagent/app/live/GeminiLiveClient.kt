package com.skyagent.app.live

import android.util.Base64
import android.util.Log
import com.skyagent.app.SecretRedactor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gemini Live API BidiGenerateContent WebSocket 클라이언트.
 * OkHttp WebSocket 기반이며 setup / realtimeInput / toolResponse 메시지를 직접 구성한다.
 */
class GeminiLiveClient(private val listener: Listener) : LiveSessionClient {

    interface Listener {
        fun onOpen()
        fun onSetupComplete()
        fun onAudioData(pcm: ByteArray)
        /** v1.2.8 (code 46): serverContent.modelTurn 수신 — 조건부 Hybrid VAD 대기 상태를 즉시 취소한다. */
        fun onModelTurn() {}
        fun onInterrupted()
        /** v1.2.6: 모델이 현재 세그먼트 생성을 끝냈을 때(오디오 재생만 남음). */
        fun onGenerationComplete()
        fun onTurnComplete()
        /**
         * v1.2.9-test (code 65): interactionStatus 와 함께 온 turnComplete.
         * 기본 구현은 [onTurnComplete] 로 위임한다(기존 구현체·Live Interactions 클라이언트 호환).
         * 값은 "IN_PROGRESS"(배경 추론 모드의 중간 세그먼트) / "IDLE" / "REQUIRES_ACTION"(deprecated) / ""(필드 없음).
         */
        fun onTurnComplete(interactionStatus: String) {
            onTurnComplete()
        }
        fun onInputTranscription(text: String)
        /**
         * v1.2.8-test (code 61): 아직 확정되지 않은 잠정 사용자 전사(표시 전용).
         * Live Interactions(WebRTC)의 interim 델타·WS interimInputTranscription 이 여기로 온다.
         * 기억·가드·턴 추적에는 절대 넣지 않는다.
         */
        fun onInputInterim(text: String) {}
        fun onOutputTranscription(text: String)
        fun onToolCall(id: String, name: String, args: JSONObject)
        fun onToolCallCancellation(ids: List<String>)
        fun onGoAway(timeLeft: String)
        /** v1.2.0: 서버가 세션 재개 핸들을 갱신했을 때 (newHandle, resumable) */
        fun onSessionResumptionUpdate(handle: String, resumable: Boolean)
        fun onClosed(code: Int, reason: String)
        fun onFailure(t: Throwable)
    }

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var ready: Boolean = false

    @Volatile
    private var closed: Boolean = false

    /** v1.2.6: 재연결·중지 뒤 살아남은 구 WebSocket 콜백을 전부 무시하는 세대 가드. */
    private val guard = ConnectionGuard()

    /** v1.1.4: onClosing과 onClosed가 둘 다 와도 서버의 close code·reason을 한 번만 리스너에 전달한다. */
    @Volatile
    private var closeNotified: Boolean = false

    /**
     * v1.2.8-test (code 59): 한 세대에서 터미널 콜백(onClosed 또는 onFailure)은 정확히 1회만 상위로 보낸다.
     * (code 58 까지는 onClosing → onFailure 가 둘 다 상위로 가 재연결 카운터·모델 폴백이 2회씩 돌았다)
     */
    private val terminalNotified = AtomicBoolean(false)

    private val sendLock = Any()

    /**
     * v1.2.8-test (code 53): 오디오 우선·최신 비디오 1장 슬롯 우선순위 송신 큐.
     * 큰 JPEG base64 메시지 뒤에 오디오 PCM 이 줄을 서지 않게 한다.
     */
    @Volatile
    private var sendQueue: PrioritySendQueue? = null

    private var writerThread: Thread? = null

    @Volatile
    private var lastVideoWait: Long = 0L

    override val transportLabel: String
        get() = LiveTransportPolicy.transportLabel(LiveTransportPolicy.TRANSPORT_WS_BIDI)

    override fun connect(apiKey: String, setupMessage: JSONObject) {
        // v1.2.6: 새 세대를 열어 이전 소켓의 모든 콜백을 무효화하고, 남아 있던 소켓은 즉시 닫는다.
        val myGen = guard.open()
        closed = false
        ready = false
        closeNotified = false
        terminalNotified.set(false)
        val previous = socket
        socket = null
        if (previous != null) {
            try {
                previous.close(1000, "reconnect")
            } catch (_: Throwable) {
            }
        }
        sendQueue?.close()
        sendQueue = null
        lastVideoWait = 0L
        try {
            val request = Request.Builder()
                .url(LiveProtocol.endpoint(apiKey))
                .build()
            val ws = httpClient.newWebSocket(request, object : WebSocketListener() {
            private fun isCurrent(): Boolean = guard.isCurrent(myGen) && !closed

            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!guard.isCurrent(myGen) || closed) {
                    try {
                        webSocket.close(1000, null)
                    } catch (_: Throwable) {
                    }
                    return
                }
                Log.i(TAG, "WebSocket open (gen=$myGen)")
                // v1.2.8-test (code 59): newWebSocket() 반환 전에 onOpen 이 먼저 도착하는 레이스에서도
                // socket 이 비어 초기 전송(sendRaw)이 유실되지 않게 여기서도 연결한다.
                socket = webSocket
                listener.onOpen()
                // 첫 메시지로 setup을 보낸다. setupComplete를 받기 전에는 입력을 보내지 않는다.
                val ok = webSocket.send(setupMessage.toString())
                if (!ok) Log.w(TAG, "setup send returned false")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isCurrent()) return
                handleMessage(text, myGen)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!isCurrent()) return
                handleMessage(bytes.utf8(), myGen)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (!guard.isCurrent(myGen)) return
                val first = terminalNotified.compareAndSet(false, true)
                Log.i(TAG, "WebSocket closing code=$code reason=${SecretRedactor.redact(reason).take(200)}")
                closed = true
                ready = false
                closeWriter()
                if (first) {
                    // v1.1.4: 서버가 보낸 close code·reason(예: 1011 Internal Error)을 그대로 리스너에 전달한다.
                    notifyClosedOnce(code, SecretRedactor.redact(reason))
                }
                // v1.2.8-test (code 59): 이후 onClosed/onFailure 가 와도 콜백을 다시 부르지 않게 세대를 무효화한다.
                guard.invalidate()
                try {
                    webSocket.close(1000, null)
                } catch (_: Throwable) {
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!guard.isCurrent(myGen)) return
                if (!terminalNotified.compareAndSet(false, true)) return
                Log.i(TAG, "WebSocket closed code=$code reason=${SecretRedactor.redact(reason).take(200)}")
                closed = true
                ready = false
                closeWriter()
                notifyClosedOnce(code, SecretRedactor.redact(reason))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!guard.isCurrent(myGen)) return
                if (!terminalNotified.compareAndSet(false, true)) return
                val safeMessage = SecretRedactor.redact(t.message ?: "")
                Log.w(TAG, "WebSocket failure: ${safeMessage.take(300)}")
                closed = true
                ready = false
                closeWriter()
                try {
                    // v1.1.11: WebSocket 업그레이드가 HTTP 오류(예: 429 Too Many Requests — 할당량 초과)로 실패하면
                    // 응답 코드를 예외 메시지에 남겨 서비스가 할당량 초과를 정확히 판별하고 다음 모델로 전환할 수 있게 한다.
                    val httpCode = try {
                        response?.code
                    } catch (_: Throwable) {
                        null
                    }
                    // v1.2.8-test (code 59): 응답 본문을 짧게만 읽어(최대 512B) 원인(API_KEY_INVALID 등)을 남기고
                    // 응답을 반드시 닫는다(연결 반환 — 누수 방지). 본문·메시지는 키를 마스킹한다.
                    var bodySnippet = ""
                    if (response != null) {
                        try {
                            val body = response.body
                            if (body != null) {
                                val buf = Buffer()
                                body.source().read(buf, 512L)
                                bodySnippet = SecretRedactor.redact(buf.readUtf8())
                                    .replace(Regex("\\s+"), " ").trim().take(240)
                            }
                        } catch (_: Throwable) {
                        }
                        try {
                            response.close()
                        } catch (_: Throwable) {
                        }
                    }
                    val failure = if (httpCode != null) {
                        val detail = listOf(safeMessage, bodySnippet).filter { it.isNotBlank() }.joinToString(" · ")
                        RuntimeException("HTTP $httpCode: $detail", t)
                    } else {
                        if (safeMessage == (t.message ?: "")) t else RuntimeException(safeMessage, t)
                    }
                    listener.onFailure(failure)
                } catch (_: Throwable) {
                }
            }
            })
            if (!guard.isCurrent(myGen)) {
                try {
                    ws.cancel()
                } catch (_: Throwable) {
                }
            } else {
                socket = ws
                val q = PrioritySendQueue()
                sendQueue = q
                startWriter(myGen, q)
            }
        } catch (t: Throwable) {
            // 잘못된 API 키(URL 문자 포함) 등으로 Request 생성이 실패해도 앱이 죽지 않게 한다.
            Log.w(TAG, "connect failed", t)
            if (guard.isCurrent(myGen)) {
                closed = true
                ready = false
                try {
                    listener.onFailure(t)
                } catch (_: Throwable) {
                }
            }
        }
    }

    override fun isReady(): Boolean = ready && !closed

    override fun disconnect() {
        guard.invalidate()
        closed = true
        ready = false
        closeWriter()
        val ws = socket
        socket = null
        try {
            ws?.close(1000, "bye")
        } catch (_: Throwable) {
        }
    }

    /** 16kHz 16-bit mono PCM 한 조각을 우선순위 큐(오디오 우선)에 넣는다. */
    override fun sendAudio(pcm16k: ByteArray) {
        if (!isReady() || pcm16k.isEmpty()) return
        val b64 = Base64.encodeToString(pcm16k, Base64.NO_WRAP)
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("data", b64)
                    .put("mimeType", LiveProtocol.INPUT_AUDIO_MIME)
            )
        )
        val q = sendQueue
        if (q == null) sendRaw(msg.toString()) else q.offerAudio(msg.toString())
    }

    /** 화면 JPEG 프레임을 우선순위 큐의 최신 1장 슬롯에 넣는다. 수락되면 true. */
    override fun sendVideoFrame(jpeg: ByteArray): Boolean {
        if (!isReady() || jpeg.isEmpty()) return false
        // v1.2.8-test (code 59) 백프레셔: OkHttp 송신 버퍼가 너무 크면 주기적 비디오 프레임을 버린다
        // (toolResponse·오디오 우선 — 16MB 오버플로로 소켓이 끊기는 것을 막는다). 페이서는 전송 성공 시에만 갱신된다.
        // v1.2.10-test (code 75, Gemini Round 1 P0): 고정 256KB 게이트는 576×1280 JPEG80 한 장(base64 107~333KB)
        // 자체만으로도 걸려 정상망에서도 프레임을 버렸다. 이제 "지금 보낼 payload 까지 포함한 전송 후 큐"가
        // payload 기반 상한(하드 900KB)을 넘을 때만 버린다 — 단일 대용량 프레임 통과 + 음성 HoL 보호.
        val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "video",
                JSONObject()
                    .put("data", b64)
                    .put("mimeType", LiveProtocol.INPUT_VIDEO_MIME)
            )
        ).toString()
        val payloadBytes = msg.length.toLong()
        val queue = try {
            socket?.queueSize() ?: 0L
        } catch (_: Throwable) {
            0L
        }
        if (queue + payloadBytes > maxVideoBacklogLimit(payloadBytes)) return false
        val q = sendQueue ?: return sendRaw(msg)
        return q.offerVideo(msg)
    }

    /** v1.2.8-test (code 53): 송신 적체(OkHttp 버퍼 + 우선순위 큐 대기량). */
    override fun sampleBacklogBytes(): Long {
        val wsBacklog = try {
            socket?.queueSize() ?: 0L
        } catch (_: Throwable) {
            0L
        }
        return wsBacklog + (sendQueue?.pendingBytes() ?: 0L)
    }

    override fun lastVideoWaitMs(): Long = lastVideoWait

    /** 마이크를 끌 때 서버에 오디오 스트림 종료를 알린다(자동 VAD 활성 상태에서만 유효). */
    override fun sendAudioStreamEnd() {
        if (!isReady()) return
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put("audioStreamEnd", true)
        )
        sendRaw(msg.toString())
    }

    /** 텍스트 입력(실시간 입력 스트림). */
    override fun sendText(text: String) {
        if (!isReady()) return
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put("text", text)
        )
        sendRaw(msg.toString())
    }

    /**
     * v1.0.6: 마이크를 쓰지 못하는 상황에서 채팅(텍스트)으로 사용자 턴을 보낸다.
     * Gemini Live API 의 clientContent 로 user turn 을 넣고 turnComplete=true 로 응답을 요청한다.
     *  {"clientContent":{"turns":[{"role":"user","parts":[{"text":"..."}]}],"turnComplete":true}}
     */
    override fun sendTextMessage(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (!isReady()) return false
        // v1.2.9-test (code 65): 자동 VAD 가 켜진 실시간 세션의 공식 텍스트 입력 경로는 realtimeInput.text 다.
        //  clientContent 와 realtimeInput(video/text) 혼용은 서버가 최적화를 시도할 뿐 순서·턴 경계를 보장하지
        //  않는다("there are no guarantees") — 마이크 음소거 + 채팅 "인스타" 뒤 필러 루프에 빠진 실기기 제보의
        //  유력 원인이라 실시간 스트림으로 통일한다. 응답이 3초 안에 없거나 빈 턴이 오면 서비스가 clientContent 로 1회 폴백한다.
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put("text", t)
        )
        return sendRaw(msg.toString())
    }

    /**
     * v1.2.6 (code 47): 짧은 사실 정정(예: 전송 미확인 시 모델의 "보냈어요" 정정) 같은 시스템 메시지를
     * `clientContent`(user turn)로 주입한다. turnComplete=true 면 모델의 다음 응답을 요청한다.
     *  {"clientContent":{"turns":[{"role":"user","parts":[{"text":"..."}]}],"turnComplete":true}}
     */
    override fun sendClientContent(text: String, turnComplete: Boolean): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (!isReady()) return false
        val turn = JSONObject()
            .put("role", "user")
            .put("parts", JSONArray().put(JSONObject().put("text", t)))
        val msg = JSONObject().put(
            "clientContent",
            JSONObject()
                .put("turns", JSONArray().put(turn))
                .put("turnComplete", turnComplete)
        )
        return sendRaw(msg.toString())
    }

    /**
     * toolCall에 대한 결과를 functionResponses 배열로 돌려준다. id는 원래 functionCall의 id와 같아야 한다.
     *
     * v1.2.7 (code 45): [screenshotJpeg] 가 있으면 functionResponses[0].parts[0].inlineData 로
     * '행동 직후 화면 스크린샷'을 toolResponse 와 같은 메시지에 원자적으로 동봉한다.
     *  - 공식 API 레퍼런스: realtimeInput 의 audio/video/text 는 동시 스트림이라 순서가 보장되지 않고,
     *    clientContent 와 realtimeInput 을 섞을 때도 순서 보장이 없다. 그래서 realtimeInput.video 를 보낸
     *    직후 toolResponse 를 보내는 예전 방식은 모델이 '행동 직전 화면'만 보고 판단하는 레이스가 있었다.
     *  - FunctionResponse.parts[](FunctionResponsePart.inlineData = FunctionResponseBlob{mimeType, data})는
     *    generativelanguage v1beta 스키마에 있는 멀티모달 함수 응답 경로다.
     */
    override fun sendToolResponse(
        id: String,
        name: String,
        response: JSONObject,
        screenshotJpeg: ByteArray?
    ): Boolean {
        if (!isReady()) {
            Log.w(TAG, "sendToolResponse skipped (not ready): $name")
            return false
        }
        val functionResponse = JSONObject()
            .put("id", id)
            .put("name", name)
            .put("response", response)
        if (screenshotJpeg != null && screenshotJpeg.isNotEmpty()) {
            try {
                val inline = JSONObject()
                    .put("mimeType", LiveProtocol.INPUT_VIDEO_MIME)
                    .put("data", Base64.encodeToString(screenshotJpeg, Base64.NO_WRAP))
                    // v1.2.6 (code 47): FunctionResponseBlob.displayName + response 의 {"$ref": displayName} 연결.
                    .put("displayName", SCREENSHOT_DISPLAY_NAME)
                functionResponse.put(
                    "parts",
                    JSONArray().put(JSONObject().put("inlineData", inline))
                )
                if (!response.has("screen_after")) {
                    response.put("screen_after", JSONObject().put("\$ref", SCREENSHOT_DISPLAY_NAME))
                }
            } catch (t: Throwable) {
                Log.w(TAG, "toolResponse screenshot attach failed", t)
            }
        }
        val msg = JSONObject().put(
            "toolResponse",
            JSONObject().put(
                "functionResponses",
                JSONArray().put(functionResponse)
            )
        )
        val ok = sendRaw(msg.toString())
        Log.i(
            TAG,
            "toolResponse sent=$ok id=$id name=$name screenshot=${screenshotJpeg?.size ?: 0}B"
        )
        return ok
    }

    /** 우선순위 큐를 소비하는 단일 송신 스레드 — 오디오를 먼저, 비디오는 최신 1장만 보낸다. */
    private fun startWriter(gen: Long, q: PrioritySendQueue) {
        val t = Thread {
            try {
                while (true) {
                    val e = q.take() ?: break
                    if (closed || !guard.isCurrent(gen)) break
                    sendRaw(e.payload)
                    if (e.kind == PrioritySendQueue.Kind.VIDEO) {
                        lastVideoWait = try {
                            q.onVideoSent(e)
                        } catch (_: Throwable) {
                            0L
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
        t.isDaemon = true
        t.name = "SkyLiveSender"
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

    private fun sendRaw(payload: String): Boolean {
        val ws = socket ?: return false
        if (closed) return false
        return synchronized(sendLock) {
            try {
                ws.send(payload)
            } catch (t: Throwable) {
                Log.w(TAG, "send failed", t)
                false
            }
        }
    }

    private fun handleMessage(text: String, gen: Long) {
        if (!guard.isCurrent(gen) || closed) return
        val json = try {
            JSONObject(text)
        } catch (t: Throwable) {
            Log.w(TAG, "Unparseable server message: ${text.take(200)}")
            return
        }

        if (json.has("setupComplete")) {
            ready = true
            listener.onSetupComplete()
            return
        }

        if (json.has("toolCall")) {
            val toolCall = json.optJSONObject("toolCall") ?: return
            val calls = toolCall.optJSONArray("functionCalls") ?: return
            for (i in 0 until calls.length()) {
                val call = calls.optJSONObject(i) ?: continue
                val id = call.optString("id", "")
                val name = call.optString("name", "")
                val args = call.optJSONObject("args") ?: JSONObject()
                if (name.isNotEmpty()) listener.onToolCall(id, name, args)
            }
            return
        }

        if (json.has("toolCallCancellation")) {
            val idsArray = json.optJSONObject("toolCallCancellation")?.optJSONArray("ids")
            val ids = mutableListOf<String>()
            if (idsArray != null) {
                for (i in 0 until idsArray.length()) {
                    val v = idsArray.optString(i, "")
                    if (v.isNotEmpty()) ids.add(v)
                }
            }
            listener.onToolCallCancellation(ids)
            return
        }

        if (json.has("goAway")) {
            val timeLeft = json.optJSONObject("goAway")?.optString("timeLeft", "") ?: ""
            listener.onGoAway(timeLeft)
            return
        }

        // v1.2.0: 세션 재개 핸들 갱신 — { "sessionResumptionUpdate": { "newHandle": "...", "resumable": true } }
        if (json.has("sessionResumptionUpdate")) {
            val upd = json.optJSONObject("sessionResumptionUpdate")
            if (upd != null) {
                val newHandle = upd.optString("newHandle", "")
                val resumable = upd.optBoolean("resumable", false)
                listener.onSessionResumptionUpdate(newHandle, resumable)
            }
            return
        }

        if (json.has("serverContent")) {
            val sc = json.optJSONObject("serverContent") ?: return
            val interrupted = sc.optBoolean("interrupted", false)
            if (interrupted) {
                Log.i(TAG, "serverContent interrupted=true")
                listener.onInterrupted()
            }

            // v1.2.8-test (code 61): 잠정 전사(표시 전용) — 있으면 먼저 전달한다.
            sc.optJSONObject("interimInputTranscription")?.optString("text", "")?.let {
                if (it.isNotEmpty()) listener.onInputInterim(it)
            }
            sc.optJSONObject("inputTranscription")?.optString("text", "")?.let {
                if (it.isNotEmpty()) listener.onInputTranscription(it)
            }
            sc.optJSONObject("outputTranscription")?.optString("text", "")?.let {
                if (it.isNotEmpty()) listener.onOutputTranscription(it)
            }

            // v1.2.6: interrupted 가 true 인 같은 프레임의 오디오는 끊긴 이전 응답 조각이므로 재생하지 않는다.
            // v1.2.8 (code 46): modelTurn 을 받으면 조건부 Hybrid VAD 대기 상태를 즉시 취소한다.
            val modelTurn = sc.optJSONObject("modelTurn")
            if (modelTurn != null) {
                try {
                    listener.onModelTurn()
                } catch (_: Throwable) {
                }
            }
            val parts = if (interrupted) null else modelTurn?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData") ?: continue
                    val mime = inline.optString("mimeType", "")
                    val data = inline.optString("data", "")
                    if (data.isNotEmpty() && mime.startsWith("audio/")) {
                        try {
                            val pcm = Base64.decode(data, Base64.DEFAULT)
                            if (pcm.isNotEmpty()) listener.onAudioData(pcm)
                        } catch (t: Throwable) {
                            Log.w(TAG, "audio decode failed", t)
                        }
                    }
                }
            }

            if (sc.optBoolean("generationComplete", false)) {
                Log.i(TAG, "serverContent generationComplete=true")
                listener.onGenerationComplete()
            }

            if (sc.optBoolean("turnComplete", false)) {
                // v1.2.9-test (code 65): interactionStatus("IN_PROGRESS"/"IDLE"/"REQUIRES_ACTION")를 turnComplete 와
                //  같은 프레임에서 원자적으로 넘긴다. 배경 추론 모드(thinking LOW+)는 발화 세그먼트마다 turnComplete 를
                //  보내므로, 서비스는 IN_PROGRESS 인 동안 턴을 닫지 않는다. turnCompleteReason 은 진단 로그용.
                val interactionStatus = sc.optString("interactionStatus", "")
                val reason = sc.optString("turnCompleteReason", "")
                Log.i(TAG, "serverContent turnComplete=true interactionStatus=$interactionStatus reason=$reason")
                listener.onTurnComplete(interactionStatus)
            }
            return
        }

        if (json.has("error")) {
            val err = json.optJSONObject("error")
            val code = err?.optInt("code", 0) ?: 0
            val message = err?.optString("message", "") ?: json.optString("error", "")
            val text = if (code != 0) "Server error($code): $message" else "Server error: $message"
            Log.w(TAG, "Server error message: $text")
            listener.onFailure(RuntimeException(text))
        }
    }

    /** v1.1.4: 서버의 close code·reason을 한 번만 리스너에 전달한다. */
    private fun notifyClosedOnce(code: Int, reason: String) {
        if (closeNotified) return
        closeNotified = true
        try {
            listener.onClosed(code, reason)
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "SkyLiveClient"

        /** v1.2.8-test (code 59): WebSocket 송신 버퍼가 이 크기를 넘으면 비디오 프레임을 던진다. v1.2.10 (code 75): payload 하한(512KB). */
        const val MAX_WS_BACKLOG_BYTES = 512L * 1024L

        /** v1.2.10-test (code 75): payload 기반 비디오 백로그 상한 상수(Gemini Round 1). */
        const val MAX_VIDEO_BACKLOG_HARD_CAP_BYTES = 900_000L
        const val VIDEO_BACKLOG_HEADROOM_BYTES = 128_000L

        /**
         * v1.2.10-test (code 75): 비디오 전송 게이트 상한 —
         * `min(900KB, max(512KB, payloadBytes*2 + 128KB))`.
         *  - 빈 큐에 333KB 프레임 1장: 333+333? → limit=max(512, 794KB) → 통과.
         *  - 직전 1장이 아직 나가는 중(queue 300KB) + 새 333KB = 633KB ≤ limit(794KB) → 통과.
         *  - 상한 900KB(OkHttp 16MB 큐의 ≈5.6%)에서 적체를 끊어 느린 망에서도 음성 HoL 지연을 제한한다.
         */
        fun maxVideoBacklogLimit(payloadBytes: Long): Long {
            val p = payloadBytes.coerceAtLeast(0L)
            return minOf(
                MAX_VIDEO_BACKLOG_HARD_CAP_BYTES,
                maxOf(MAX_WS_BACKLOG_BYTES, p * 2L + VIDEO_BACKLOG_HEADROOM_BYTES)
            )
        }

        /** v1.2.6 (code 47): toolResponse 첨부 스크린샷의 displayName (response.screen_after.$ref 와 같은 값). */
        const val SCREENSHOT_DISPLAY_NAME = "after_action_screen"

        // 세션을 여러 번 열고 닫아도 스레드가 쌓이지 않도록 OkHttpClient 하나를 공유한다.
        // v1.1.5: 느린 모바일 망에서도 버티도록 연결/쓰기 타임아웃을 넉넉히 두고 ping(20s)으로
        //         끊긴 회선을 빨리 감지해 자동 재연결한다. (읽기는 스트리밍이라 0 = 무제한)
        private val httpClient: OkHttpClient by lazy {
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
