package com.skyagent.app.live

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject

/**
 * v1.2.8-test (code 53): 이중 전송(Dual Transport) Live 클라이언트.
 *
 *  - `gemini-live-1` / `gemini-live-duplex-1`:
 *      ① Live Interactions API **WebRTC**(`:webrtc` + "events" DataChannel, RTP Opus + WebRTC 비디오 트랙) 시도
 *      ② 협상 실패·타임아웃·조기 종료 시 조용히 WebSocket 으로 자동 폴백
 *         · gemini-live-1 → 기존 BidiGenerateContent WebSocket ([GeminiLiveClient])
 *         · gemini-live-duplex-1 → Live Interactions WebSocket ([LiveInteractionsWebSocketClient]) — Bidi 미지원
 *  - 그 외 모델(`gemini-4-live` 등): BidiGenerateContent WebSocket 직행 ([GeminiLiveClient], 우선순위 송신 큐 + 적응형)
 *
 * 서비스는 이 클라이언트만 보고, 내부에서 어떤 전송이 활성인지에 따라 진단 카드·오디오 입력 경로를 바꾼다.
 * [onTransportChanged] 는 전송/폴백이 바뀔 때 서비스에 알린다(isWebRtc=true 이면 서비스의 자체 AudioRecord 를
 * 멈춰 WebRTC ADM 과 마이크가 겹치지 않게 하고, false 이면 서비스의 AudioStreamer 를 다시 켠다).
 */
class DualTransportLiveClient(
    private val listener: GeminiLiveClient.Listener,
    private val context: Context,
    private val modelId: String,
    private val onTransportChanged: (isWebRtc: Boolean, label: String) -> Unit = { _, _ -> }
) : LiveSessionClient {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val guard = ConnectionGuard()
    private val lock = Any()

    @Volatile
    private var closed: Boolean = false

    @Volatile
    private var ready: Boolean = false

    @Volatile
    private var inner: LiveSessionClient? = null

    @Volatile
    private var activeTransport: String = LiveTransportPolicy.preferredTransport(modelId)

    @Volatile
    private var fallbackStarted: Boolean = false

    @Volatile
    private var apiKey: String = ""

    @Volatile
    private var setupMessage: JSONObject? = null

    @Volatile
    private var transportLabels: String = LiveTransportPolicy.transportLabel(activeTransport)

    private var timeoutRunnable: Runnable? = null

    override val transportLabel: String
        get() = transportLabels

    override fun isWebRtc(): Boolean = inner?.isWebRtc() == true

    override fun connect(apiKey: String, setupMessage: JSONObject) {
        val gen = guard.open()
        var old: LiveSessionClient? = null
        synchronized(lock) {
            closed = false
            ready = false
            fallbackStarted = false
            this.apiKey = apiKey
            this.setupMessage = setupMessage
            cancelTimeoutLocked()
            old = inner
            inner = null
        }
        try {
            old?.disconnect()
        } catch (_: Throwable) {
        }
        val preferred = LiveTransportPolicy.preferredTransport(modelId)
        if (preferred == LiveTransportPolicy.TRANSPORT_WEBRTC) {
            // v1.2.8-test (code 54): 같은 API 키 + 모델이 이미 영구 거절(HTTP 400/401/403/404 등)이면
            // WebRTC 협상을 건너뛰고 0ms 만에 곧장 WebSocket 으로 직행한다. 키가 바뀌면 지문이 달라져 자동 미스.
            if (WebRtcFailureCache.isCached(apiKey, modelId)) {
                Log.i(
                    TAG,
                    "WebRTC skipped by cached failure (http=${WebRtcFailureCache.entry(apiKey, modelId)?.httpCode}) — going straight to WebSocket"
                )
                startFallback(gen, "cached_failure", cached = true)
            } else {
                startWebRtc(gen)
            }
        } else {
            startDirectWebSocket(gen)
        }
    }

    private fun startWebRtc(gen: Long) {
        activeTransport = LiveTransportPolicy.TRANSPORT_WEBRTC
        transportLabels = LiveTransportPolicy.transportLabel(LiveTransportPolicy.TRANSPORT_WEBRTC)
        // WebRTC 가 마이크를 열 것이므로 서비스의 자체 AudioRecord/AudioPlayer 경로를 잠시 멈춘다.
        notifyTransport(true, transportLabels)
        val holder = arrayOfNulls<LiveSessionClient>(1)
        val client = LiveInteractionsWebRtcClient(context.applicationContext, modelId, forwardingListener(holder, gen, primary = true))
        holder[0] = client
        synchronized(lock) {
            if (closed || !guard.isCurrent(gen)) return
            inner = client
        }
        val timeout = Runnable {
            if (!closed && guard.isCurrent(gen) && !ready && !fallbackStarted) {
                Log.w(TAG, "WebRTC negotiation timed out — falling back to WebSocket")
                startFallback(gen, "timeout")
            }
        }
        timeoutRunnable = timeout
        mainHandler.postDelayed(timeout, WEBRTC_NEGOTIATION_TIMEOUT_MS)
        try {
            client.connect(apiKey, setupMessage ?: JSONObject())
        } catch (t: Throwable) {
            Log.w(TAG, "WebRTC connect threw: ${t.message}", t)
            startFallback(gen, "connect_exception: ${t.message}")
        }
    }

    private fun startDirectWebSocket(gen: Long) {
        activeTransport = LiveTransportPolicy.TRANSPORT_WS_BIDI
        transportLabels = LiveTransportPolicy.transportLabel(LiveTransportPolicy.TRANSPORT_WS_BIDI)
        notifyTransport(false, transportLabels)
        val holder = arrayOfNulls<LiveSessionClient>(1)
        val client = GeminiLiveClient(forwardingListener(holder, gen, primary = false))
        holder[0] = client
        synchronized(lock) {
            if (closed || !guard.isCurrent(gen)) return
            inner = client
        }
        client.connect(apiKey, setupMessage ?: JSONObject())
    }

    private fun startFallback(gen: Long, reason: String, cached: Boolean = false) {
        var fb: LiveSessionClient? = null
        var fbTransport: String = LiveTransportPolicy.TRANSPORT_WS_BIDI
        var old: LiveSessionClient? = null
        synchronized(lock) {
            if (closed || !guard.isCurrent(gen) || fallbackStarted) return
            fallbackStarted = true
            ready = false
            cancelTimeoutLocked()
            old = inner
            inner = null
            fbTransport = LiveTransportPolicy.fallbackTransport(modelId)
                ?: LiveTransportPolicy.TRANSPORT_WS_BIDI
            activeTransport = fbTransport
            transportLabels = LiveTransportPolicy.transportLabel(fbTransport, fallback = true, cached = cached)
            val holder = arrayOfNulls<LiveSessionClient>(1)
            val fwd = forwardingListener(holder, gen, primary = false)
            val client: LiveSessionClient = if (fbTransport == LiveTransportPolicy.TRANSPORT_WS_INTERACTIONS) {
                LiveInteractionsWebSocketClient(modelId, fwd)
            } else {
                GeminiLiveClient(fwd)
            }
            holder[0] = client
            inner = client
            fb = client
        }
        try {
            old?.disconnect()
        } catch (_: Throwable) {
        }
        Log.i(TAG, "WebRTC unavailable ($reason, cached=$cached) — fallback to $fbTransport")
        notifyTransport(false, transportLabels)
        val client = fb
        if (client == null) return
        try {
            client.connect(apiKey, setupMessage ?: JSONObject())
        } catch (t: Throwable) {
            Log.w(TAG, "fallback connect failed", t)
            try {
                listener.onFailure(t)
            } catch (_: Throwable) {
            }
        }
    }

    private fun forwardingListener(
        holder: Array<LiveSessionClient?>,
        gen: Long,
        primary: Boolean
    ): GeminiLiveClient.Listener = object : GeminiLiveClient.Listener {
        private fun active(): Boolean = !closed && guard.isCurrent(gen) && holder[0] != null && holder[0] === inner

        override fun onOpen() {
            if (active()) listener.onOpen()
        }

        override fun onSetupComplete() {
            if (!active()) return
            ready = true
            synchronized(lock) { cancelTimeoutLocked() }
            listener.onSetupComplete()
        }

        override fun onAudioData(pcm: ByteArray) {
            if (active()) listener.onAudioData(pcm)
        }

        override fun onModelTurn() {
            if (active()) listener.onModelTurn()
        }

        override fun onInterrupted() {
            if (active()) listener.onInterrupted()
        }

        override fun onGenerationComplete() {
            if (active()) listener.onGenerationComplete()
        }

        override fun onTurnComplete() {
            if (active()) listener.onTurnComplete()
        }

        // v1.2.9-test (code 65): interactionStatus 를 함께 전달하는 turnComplete 도 그대로 넘긴다.
        override fun onTurnComplete(interactionStatus: String) {
            if (active()) listener.onTurnComplete(interactionStatus)
        }

        override fun onInputTranscription(text: String) {
            if (active()) listener.onInputTranscription(text)
        }

        // v1.2.8-test (code 61): 잠정 사용자 전사(표시 전용)도 그대로 전달한다.
        override fun onInputInterim(text: String) {
            if (active()) listener.onInputInterim(text)
        }

        override fun onOutputTranscription(text: String) {
            if (active()) listener.onOutputTranscription(text)
        }

        override fun onToolCall(id: String, name: String, args: JSONObject) {
            if (active()) listener.onToolCall(id, name, args)
        }

        override fun onToolCallCancellation(ids: List<String>) {
            if (active()) listener.onToolCallCancellation(ids)
        }

        override fun onGoAway(timeLeft: String) {
            if (active()) listener.onGoAway(timeLeft)
        }

        override fun onSessionResumptionUpdate(handle: String, resumable: Boolean) {
            if (active()) listener.onSessionResumptionUpdate(handle, resumable)
        }

        override fun onClosed(code: Int, reason: String) {
            if (!active()) return
            if (primary && !ready && !fallbackStarted) {
                // v1.2.8-test (code 54): 협상 도중 닫힘 사유에 HTTP 4xx 거절이 있으면 영구 실패로 기억한다.
                val httpStatus = WebRtcFallbackPolicy.parseHttpStatus(reason)
                if (httpStatus != null && WebRtcFallbackPolicy.isCacheableFailureStatus(httpStatus)) {
                    WebRtcFailureCache.record(apiKey, modelId, httpStatus)
                }
                // WebRTC 협상 도중 닫힘 → WebSocket 으로 곧바로 조용히 폴백
                startFallback(gen, "webrtc_closed($code): ${reason.take(120)}")
                return
            }
            listener.onClosed(code, reason)
        }

        override fun onFailure(t: Throwable) {
            if (!active()) return
            if (primary && !ready && !fallbackStarted) {
                // v1.2.8-test (code 54): HTTP 4xx(400/401/403/404/429 등) 거절은 타임아웃을 기다리지 않고
                // 이 시점에 곧바로(0ms) WebSocket 폴백을 시작한다. 권한/티어/엔드포인트 거절(400/401/403/404 등)은
                // API 키 + 모델 단위로 기억해 다음 세션부터 WebRTC 를 건너뛴다(429·5xx·타임아웃은 캐시 안 함).
                val httpStatus = WebRtcFallbackPolicy.parseHttpStatus(t.message)
                if (httpStatus != null && WebRtcFallbackPolicy.isCacheableFailureStatus(httpStatus)) {
                    val recorded = WebRtcFailureCache.record(apiKey, modelId, httpStatus)
                    Log.i(TAG, "WebRTC rejected with HTTP $httpStatus — cached fallback=$recorded")
                }
                // WebRTC 협상 실패(HTTP 4xx/5xx, SDP 교환 실패, DataChannel 미개방 등) → WebSocket 폴백
                startFallback(
                    gen,
                    if (httpStatus != null) "webrtc_http_$httpStatus" else "webrtc_failure: ${t.message?.take(160)}"
                )
                return
            }
            listener.onFailure(t)
        }
    }

    private fun notifyTransport(isWebRtc: Boolean, label: String) {
        try {
            onTransportChanged(isWebRtc, label)
        } catch (t: Throwable) {
            Log.w(TAG, "onTransportChanged failed", t)
        }
    }

    private fun cancelTimeoutLocked() {
        val r = timeoutRunnable
        if (r != null) {
            mainHandler.removeCallbacks(r)
            timeoutRunnable = null
        }
    }

    override fun disconnect() {
        closed = true
        ready = false
        guard.invalidate()
        var old: LiveSessionClient? = null
        synchronized(lock) {
            cancelTimeoutLocked()
            old = inner
            inner = null
        }
        try {
            old?.disconnect()
        } catch (_: Throwable) {
        }
    }

    override fun isReady(): Boolean = ready && !closed && inner?.isReady() == true

    override fun sendAudio(pcm16k: ByteArray) {
        inner?.sendAudio(pcm16k)
    }

    override fun sendVideoFrame(jpeg: ByteArray): Boolean = inner?.sendVideoFrame(jpeg) ?: false

    override fun sendAudioStreamEnd() {
        inner?.sendAudioStreamEnd()
    }

    override fun sendText(text: String) {
        inner?.sendText(text)
    }

    override fun sendTextMessage(text: String): Boolean = inner?.sendTextMessage(text) ?: false

    override fun sendClientContent(text: String, turnComplete: Boolean): Boolean =
        inner?.sendClientContent(text, turnComplete) ?: false

    override fun sendToolResponse(
        id: String,
        name: String,
        response: JSONObject,
        screenshotJpeg: ByteArray?
    ): Boolean = inner?.sendToolResponse(id, name, response, screenshotJpeg) ?: false

    override fun setMicrophoneEnabled(enabled: Boolean) {
        inner?.setMicrophoneEnabled(enabled)
    }

    override fun sampleBacklogBytes(): Long = inner?.sampleBacklogBytes() ?: 0L

    override fun lastVideoWaitMs(): Long = inner?.lastVideoWaitMs() ?: 0L

    companion object {
        private const val TAG = "SkyDualTransport"

        /**
         * WebRTC 협상(interaction 생성 + SDP 교환 + DataChannel open)에 허용하는 시간. 넘기면 WebSocket 폴백.
         * v1.2.8-test (code 54): 9초 → 3.5초. HTTP 4xx 거절은 onFailure 즉시 폴백하고, 이 타임아웃은
         * 응답 없이 멈춘 경우에만 기다린다.
         */
        const val WEBRTC_NEGOTIATION_TIMEOUT_MS = 3_500L
    }
}
