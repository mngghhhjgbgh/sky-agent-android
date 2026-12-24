package com.skyagent.app.live

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaRecorder
import android.util.Base64
import android.util.Log
import com.skyagent.app.i18n.L
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * v1.2.8-test (code 53): Google Live Interactions API(v1beta) WebRTC 클라이언트.
 *
 * 흐름(공식 문서 2026-12):
 *  1. `POST /v1beta/interactions` (x-goog-api-key, store:false) → interaction id
 *  2. Android WebRTC(io.getstream:stream-webrtc-android 1.3.10) PeerConnection 생성:
 *     - RTP Opus 오디오 트랙(WebRTC ADM 마이크)
 *     - RTP 비디오 트랙(ScreenJpegVideoCapturer → VP8/H.264 하드웨어 인코더 자동 협상)
 *     - `"events"` DataChannel (생성 후 SDP offer)
 *  3. ICE gathering 완료까지 기다린 offer_sdp 로 `POST /v1beta/interactions/{id}:webrtc` → answer_sdp 적용
 *  4. 서버 이벤트(`interaction.connected`, `function_call`, transcript, status_update …)는 `"events"` DataChannel 로
 *     받아 [LiveInteractionsEventDispatcher] 가 기존 [GeminiLiveClient.Listener] 로 번역한다.
 *
 * 오디오: WebRTC 경로에서는 마이크 입력·모델 음성 재생이 네이티브 RTP(ADM)가 맡는다.
 *        그래서 서비스의 자체 AudioStreamer/EchoGate/AudioPlayer 는 이 경로에서 쉬게 하고(중복 마이크 방지),
 *        전송이 WebSocket 폴백으로 넘어가면 서비스가 다시 켠다.
 * 영상: 기존 MediaProjection 캡처 JPEG 를 그대로 비디오 트랙으로 올린다(1 FPS 페이서 유지).
 *        도구 실행 직후 스크린샷은 DataChannel `input.video.append`(stream_id=tool_shot, < 48KiB)로
 *        `function_result` 바로 앞에 보낸다(순서 보장).
 */
class LiveInteractionsWebRtcClient(
    context: Context,
    private val modelId: String,
    private val listener: GeminiLiveClient.Listener
) : LiveSessionClient {

    private val appContext: Context = context.applicationContext

    private val guard = ConnectionGuard()

    @Volatile
    private var currentGen: Long = 0L

    @Volatile
    private var closed: Boolean = false

    @Volatile
    private var ready: Boolean = false

    @Volatile
    private var channelOpen: Boolean = false

    @Volatile
    private var interactionId: String = ""

    @Volatile
    private var eglBase: EglBase? = null

    @Volatile
    private var factory: PeerConnectionFactory? = null

    @Volatile
    private var audioModule: JavaAudioDeviceModule? = null

    @Volatile
    private var audioSource: AudioSource? = null

    @Volatile
    private var audioTrack: AudioTrack? = null

    @Volatile
    private var videoSource: VideoSource? = null

    @Volatile
    private var videoTrack: VideoTrack? = null

    @Volatile
    private var capturer: ScreenJpegVideoCapturer? = null

    @Volatile
    private var peerConnection: PeerConnection? = null

    @Volatile
    private var dataChannel: DataChannel? = null

    @Volatile
    private var iceGatheringLatch: CountDownLatch? = null

    private val cleanupStarted = AtomicBoolean(false)

    private val dispatcher = LiveInteractionsEventDispatcher(
        listener = listener,
        modelId = modelId,
        onReady = {
            if (!closed && guard.isCurrent(currentGen)) {
                ready = true
                listener.onSetupComplete()
            }
        },
        onTerminal = { code, reason ->
            if (!closed) {
                closed = true
                ready = false
                channelOpen = false
                try {
                    listener.onClosed(code, reason)
                } catch (_: Throwable) {
                }
                cleanupAsync()
            }
        }
    )

    override val transportLabel: String
        get() = LiveTransportPolicy.transportLabel(LiveTransportPolicy.TRANSPORT_WEBRTC)

    override fun isWebRtc(): Boolean = true

    override fun connect(apiKey: String, setupMessage: JSONObject) {
        val gen = guard.open()
        currentGen = gen
        closed = false
        ready = false
        channelOpen = false
        interactionId = ""
        cleanupStarted.set(false)
        val key = apiKey.trim()
        val thread = Thread({
            try {
                connectBlocking(gen, key, setupMessage)
            } catch (t: Throwable) {
                if (!closed && guard.isCurrent(gen)) {
                    Log.w(TAG, "WebRTC connect failed: ${t.message}", t)
                    fail(gen, t)
                }
            }
        }, "SkyWebRtcConnect")
        thread.isDaemon = true
        thread.start()
    }

    private fun connectBlocking(gen: Long, apiKey: String, setupMessage: JSONObject) {
        val body = LiveInteractionsProtocol.buildCreateInteractionBody(
            setupMessage = setupMessage,
            modelId = modelId,
            english = !L.isKo,
            transport = LiveTransportPolicy.TRANSPORT_WEBRTC
        )
        val createText = postJson(
            LiveInteractionsProtocol.createInteractionUrl(),
            apiKey,
            body.toString()
        )
        val id = LiveInteractionsProtocol.parseCreateResponseId(createText)
            ?: throw RuntimeException("interaction id missing: ${createText.take(160)}")
        if (closed || !guard.isCurrent(gen)) return
        interactionId = id
        Log.i(TAG, "interaction created id=$id model=${LiveTransportPolicy.normalize(modelId)}")

        initWebRtc(gen)
        if (closed || !guard.isCurrent(gen)) return

        val offerSdp = createOfferAndGather(gen)
        if (closed || !guard.isCurrent(gen)) return

        val answerText = postJson(
            LiveInteractionsProtocol.webrtcExchangeUrl(id),
            apiKey,
            JSONObject().put("offer_sdp", offerSdp).toString()
        )
        val answerSdp = LiveInteractionsProtocol.parseAnswerSdp(answerText)
            ?: throw RuntimeException("answer_sdp missing: ${answerText.take(160)}")
        if (closed || !guard.isCurrent(gen)) return
        setRemoteAnswer(gen, answerSdp)
    }

    /**
     * v1.2.8-test (code 54): HTTP 거절 상태를 담은 예외. DualTransport 가 message 의 "HTTP NNN"을 읽어
     * 즉시 폴백·영구 실패 캐시(400/401/403/404 등)를 결정한다.
     */
    class HttpStatusException(val statusCode: Int, message: String) : RuntimeException(message)

    /** OkHttp REST 호출 — HTTP 오류 본문을 메시지에 담아 할당량(429) 판별이 되게 한다. */
    private fun postJson(url: String, apiKey: String, body: String): String {
        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .header("content-type", "application/json")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        httpClient.newCall(request).execute().use { resp ->
            val text = resp.body?.string() ?: ""
            if (!resp.isSuccessful) {
                val detail = try {
                    JSONObject(text).optJSONObject("error")?.optString("message", "").orEmpty()
                } catch (_: Throwable) {
                    ""
                }
                throw HttpStatusException(resp.code, "HTTP ${resp.code}: ${detail.ifBlank { text.take(200) }}")
            }
            return text
        }
    }

    private fun initWebRtc(gen: Long) {
        ensureFactoryInitialized(appContext)
        val egl = EglBase.create()
        eglBase = egl
        val adm = JavaAudioDeviceModule.builder(appContext)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .createAudioDeviceModule()
        audioModule = adm
        val encoderFactory = DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)
        val pcFactory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
        factory = pcFactory

        val aSource = pcFactory.createAudioSource(MediaConstraints())
        audioSource = aSource
        val aTrack = pcFactory.createAudioTrack("sky_audio0", aSource)
        audioTrack = aTrack
        aTrack.setEnabled(true)

        val vSource = pcFactory.createVideoSource(true)
        videoSource = vSource
        val vTrack = pcFactory.createVideoTrack("sky_video0", vSource)
        videoTrack = vTrack
        vTrack.setEnabled(true)
        val cap = ScreenJpegVideoCapturer()
        capturer = cap
        cap.initialize(null, appContext, vSource.capturerObserver)
        cap.startCapture(1280, 720, 1)

        // v1.2.8-test (code 54): 단일 STUN 서버로 공인 후보(srflx)를 빠르게 얻는다(다중 STUN 은 gathering 지연).
        val iceServers = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
        )
        val config = PeerConnection.RTCConfiguration(iceServers)
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        val pc = pcFactory.createPeerConnection(config, pcObserver(gen))
            ?: throw RuntimeException("createPeerConnection returned null")
        peerConnection = pc
        pc.addTrack(aTrack)
        pc.addTrack(vTrack)

        val dc = pc.createDataChannel(LiveInteractionsProtocol.DATA_CHANNEL_LABEL, DataChannel.Init())
        dc.registerObserver(dcObserver())
        dataChannel = dc
        Log.i(TAG, "WebRTC peer connection prepared (tracks audio+video, events DataChannel)")
    }

    private fun pcObserver(gen: Long): PeerConnection.Observer = object : PeerConnection.Observer {
        override fun onSignalingChange(newState: PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) {
            if (newState == PeerConnection.IceGatheringState.COMPLETE) {
                iceGatheringLatch?.countDown()
            }
        }
        override fun onIceCandidate(candidate: IceCandidate) {
            // v1.2.8-test (code 54): Google 미디어 서버는 ICE-Lite 라 첫 srflx(공인) 후보만 있으면 협상을 시작할 수 있다.
            // IPv6·보조 인터페이스까지 기다리는 COMPLETE 를 3초씩 기다리지 않고 첫 srflx 도착 즉시 offer_sdp 를 보낸다.
            try {
                if (candidate.sdp.contains(" typ srflx ")) {
                    iceGatheringLatch?.countDown()
                }
            } catch (_: Throwable) {
            }
        }
        override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
        override fun onAddStream(stream: MediaStream) {}
        override fun onRemoveStream(stream: MediaStream) {}
        override fun onDataChannel(dc: DataChannel) {}
        override fun onRenegotiationNeeded() {}
        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            if (closed || !guard.isCurrent(gen)) return
            if (newState == PeerConnection.PeerConnectionState.FAILED ||
                newState == PeerConnection.PeerConnectionState.CLOSED
            ) {
                if (ready) {
                    dispatcher.onTerminalForTransport(1006, "peer_connection_${newState.name.lowercase()}")
                } else {
                    fail(gen, RuntimeException("WebRTC peer connection ${newState.name.lowercase()}"))
                }
            }
        }
        override fun onTrack(transceiver: RtpTransceiver) {
            // 원격 오디오/비디오 트랙 — Android WebRTC ADM 이 원격 오디오를 자동 재생한다.
            try {
                transceiver.receiver?.track()?.setEnabled(true)
            } catch (_: Throwable) {
            }
        }
    }

    private fun dcObserver(): DataChannel.Observer = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) {}
        override fun onStateChange() {
            val dc = dataChannel ?: return
            val state = dc.state()
            if (closed) return
            when (state) {
                DataChannel.State.OPEN -> {
                    channelOpen = true
                    Log.i(TAG, "events DataChannel open")
                    try {
                        listener.onOpen()
                    } catch (_: Throwable) {
                    }
                }
                DataChannel.State.CLOSED -> {
                    channelOpen = false
                    if (ready) {
                        dispatcher.onTerminalForTransport(1006, "datachannel_closed")
                    } else if (!closed) {
                        fail(currentGen, RuntimeException("events DataChannel closed before open"))
                    }
                }
                else -> { /* CONNECTING / CLOSING */ }
            }
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            if (closed || buffer.binary) return
            try {
                val data = buffer.data
                val bytes = ByteArray(data.remaining())
                data.get(bytes)
                dispatcher.dispatch(String(bytes, Charsets.UTF_8))
            } catch (t: Throwable) {
                Log.w(TAG, "datachannel message parse failed", t)
            }
        }
    }

    private fun createOfferAndGather(gen: Long): String {
        val pc = peerConnection ?: throw RuntimeException("peerConnection missing")
        val offerLatch = CountDownLatch(1)
        var offer: SessionDescription? = null
        var offerError: String? = null
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) {
                offer = sdp
                offerLatch.countDown()
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(error: String?) {
                offerError = error
                offerLatch.countDown()
            }
            override fun onSetFailure(error: String?) {
                offerError = error
                offerLatch.countDown()
            }
        }, MediaConstraints())
        if (!offerLatch.await(OFFER_AWAIT_MS, TimeUnit.MILLISECONDS) || offer == null) {
            throw RuntimeException("createOffer failed: ${offerError ?: "timeout"}")
        }
        val localLatch = CountDownLatch(1)
        var setError: String? = null
        val gatherLatch = CountDownLatch(1)
        iceGatheringLatch = gatherLatch
        pc.setLocalDescription(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) {}
            override fun onSetSuccess() {
                localLatch.countDown()
            }
            override fun onCreateFailure(error: String?) {
                setError = error
                localLatch.countDown()
            }
            override fun onSetFailure(error: String?) {
                setError = error
                localLatch.countDown()
            }
        }, offer)
        if (!localLatch.await(OFFER_AWAIT_MS, TimeUnit.MILLISECONDS)) throw RuntimeException("setLocalDescription timeout")
        if (setError != null) throw RuntimeException("setLocalDescription failed: $setError")
        try {
            // v1.2.8-test (code 54): 첫 srflx 후보(또는 COMPLETE)까지만 최대 ICE_GATHER_MAX_WAIT_MS(700ms) 기다린다.
            if (pc.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE) {
                gatherLatch.await(ICE_GATHER_MAX_WAIT_MS, TimeUnit.MILLISECONDS)
            }
        } catch (_: InterruptedException) {
        }
        iceGatheringLatch = null
        if (closed || !guard.isCurrent(gen)) throw RuntimeException("closed during offer")
        val desc = pc.localDescription ?: throw RuntimeException("localDescription null")
        return desc.description
    }

    private fun setRemoteAnswer(gen: Long, answerSdp: String) {
        val pc = peerConnection ?: throw RuntimeException("peerConnection missing")
        pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) {}
            override fun onSetSuccess() {
                Log.i(TAG, "remote answer applied (waiting for interaction.connected)")
            }
            override fun onCreateFailure(error: String?) {}
            override fun onSetFailure(error: String?) {
                if (!closed && guard.isCurrent(gen)) {
                    fail(gen, RuntimeException("setRemoteDescription failed: $error"))
                }
            }
        }, SessionDescription(SessionDescription.Type.ANSWER, answerSdp))
    }

    /** WebRTC 협상 단계 실패 — DualTransport 가 WebSocket 폴백을 시작할 수 있게 onFailure 로 알린다. */
    private fun fail(gen: Long, t: Throwable) {
        if (closed || !guard.isCurrent(gen)) return
        closed = true
        ready = false
        channelOpen = false
        try {
            listener.onFailure(t)
        } catch (_: Throwable) {
        }
        cleanupAsync()
    }

    // ---------------------------------------------------------------- LiveSessionClient

    override fun isReady(): Boolean = ready && !closed && channelOpen

    override fun disconnect() {
        val wasOpen = channelOpen
        if (wasOpen) {
            try {
                sendDataChannelJson(LiveInteractionsProtocol.interactionDisconnectEvent())
            } catch (_: Throwable) {
            }
        }
        closed = true
        ready = false
        guard.invalidate()
        channelOpen = false
        cleanupAsync()
    }

    /** WebRTC 경로의 오디오는 RTP 마이크 트랙이 담당한다. */
    override fun sendAudio(pcm16k: ByteArray) {}

    override fun sendVideoFrame(jpeg: ByteArray): Boolean {
        if (!isReady() || jpeg.isEmpty()) return false
        val cap = capturer ?: return false
        return cap.pushJpeg(jpeg)
    }

    override fun sendAudioStreamEnd() {}

    override fun sendText(text: String) {
        if (text.isBlank() || !isReady()) return
        if (!LiveTransportPolicy.supportsDiscreteText(modelId)) return
        sendDataChannelJson(LiveInteractionsProtocol.inputTextEvent(text))
    }

    override fun sendTextMessage(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || !isReady()) return false
        if (!LiveTransportPolicy.supportsDiscreteText(modelId)) return false
        return sendDataChannelJson(LiveInteractionsProtocol.inputTextEvent(t))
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
            try {
                val small = fitJpegForDataChannel(screenshotJpeg)
                if (small != null && small.isNotEmpty()) {
                    // v1.2.8-test (code 58): tool_shot 스트림 1 FPS 제한 — 연속 도구 호출에서 조용히
                    // 드롭되어 번호 배지 그림이 사라지지 않도록 직전 전송으로부터 1.1초를 보장한다.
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
                        val b64 = Base64.encodeToString(small, Base64.NO_WRAP)
                        sendDataChannelJson(
                            LiveInteractionsProtocol.videoAppendEvent(b64, LiveInteractionsProtocol.STREAM_ID_TOOL_SHOT)
                        )
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "tool screenshot append failed", t)
            }
        }
        val ok = sendDataChannelJson(LiveInteractionsProtocol.functionResultEvent(id, name, response, false))
        Log.i(TAG, "function_result sent=$ok id=$id name=$name screenshot=${screenshotJpeg?.size ?: 0}B")
        return ok
    }

    private val toolShotGate = LiveInteractionsProtocol.ToolShotGate()

    override fun setMicrophoneEnabled(enabled: Boolean) {
        try {
            audioTrack?.setEnabled(enabled)
        } catch (_: Throwable) {
        }
    }

    private fun sendDataChannelJson(json: JSONObject): Boolean {
        val dc = dataChannel ?: return false
        if (!channelOpen || closed) return false
        return try {
            val bytes = json.toString().toByteArray(Charsets.UTF_8)
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
        } catch (t: Throwable) {
            Log.w(TAG, "datachannel send failed", t)
            false
        }
    }

    /** DataChannel SCTP 64KiB(원본 JPEG < 48KiB) 한도에 맞게 필요할 때만 축소·재압축한다. */
    private fun fitJpegForDataChannel(jpeg: ByteArray): ByteArray? {
        if (jpeg.size <= LiveInteractionsProtocol.MAX_DATACHANNEL_JPEG_BYTES) return jpeg
        val src = try {
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        } catch (_: Throwable) {
            null
        } ?: return null
        try {
            var scale = 0.75f
            var quality = 62
            repeat(6) {
                val outW = ((src.width * scale).toInt() / 2 * 2).coerceAtLeast(64)
                val outH = ((src.height * scale).toInt() / 2 * 2).coerceAtLeast(64)
                val scaled = Bitmap.createScaledBitmap(src, outW, outH, false)
                try {
                    val bos = ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.JPEG, quality, bos)
                    val bytes = bos.toByteArray()
                    if (bytes.size <= LiveInteractionsProtocol.MAX_DATACHANNEL_JPEG_BYTES) return bytes
                } finally {
                    try {
                        scaled.recycle()
                    } catch (_: Throwable) {
                    }
                }
                scale *= 0.8f
                quality = (quality - 8).coerceAtLeast(38)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "fitJpegForDataChannel failed", t)
        } finally {
            try {
                src.recycle()
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun cleanupAsync() {
        if (!cleanupStarted.compareAndSet(false, true)) return
        val dc = dataChannel
        val pc = peerConnection
        val cap = capturer
        val aTrack = audioTrack
        val vTrack = videoTrack
        val vSource = videoSource
        val aSource = audioSource
        val pcFactory = factory
        val adm = audioModule
        val egl = eglBase
        dataChannel = null
        peerConnection = null
        capturer = null
        audioTrack = null
        videoTrack = null
        videoSource = null
        audioSource = null
        factory = null
        audioModule = null
        eglBase = null
        val thread = Thread({
            try {
                try {
                    if (dc?.state() == DataChannel.State.OPEN) dc.close()
                } catch (_: Throwable) {
                }
                try {
                    dc?.dispose()
                } catch (_: Throwable) {
                }
                try {
                    pc?.close()
                } catch (_: Throwable) {
                }
                try {
                    pc?.dispose()
                } catch (_: Throwable) {
                }
                try {
                    cap?.dispose()
                } catch (_: Throwable) {
                }
                try {
                    vTrack?.dispose()
                } catch (_: Throwable) {
                }
                try {
                    aTrack?.dispose()
                } catch (_: Throwable) {
                }
                try {
                    vSource?.dispose()
                } catch (_: Throwable) {
                }
                try {
                    aSource?.dispose()
                } catch (_: Throwable) {
                }
                try {
                    pcFactory?.dispose()
                } catch (_: Throwable) {
                }
                try {
                    adm?.release()
                } catch (_: Throwable) {
                }
                try {
                    egl?.release()
                } catch (_: Throwable) {
                }
            } catch (_: Throwable) {
            }
        }, "SkyWebRtcCleanup")
        thread.isDaemon = true
        thread.start()
    }

    companion object {
        private const val TAG = "SkyWebRtcClient"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val factoryLock = Any()

        @Volatile
        private var factoryInitialized: Boolean = false

        private fun ensureFactoryInitialized(context: Context) {
            if (factoryInitialized) return
            synchronized(factoryLock) {
                if (factoryInitialized) return
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                        .createInitializationOptions()
                )
                factoryInitialized = true
            }
        }

        /**
         * v1.2.8-test (code 54): WebRTC 네이티브 라이브러리 초기화를 세션 시작 전에 미리 데워 둔다.
         * 연결 시점의 PeerConnectionFactory 초기화 지연(수백 ms)을 줄인다. 실패해도 조용히 넘어간다.
         */
        fun warmUp(context: Context) {
            try {
                ensureFactoryInitialized(context.applicationContext)
            } catch (_: Throwable) {
            }
        }

        /**
         * REST 시그널링 전용 — 짧은 타임아웃. 긴 스트림은 DataChannel/RTP 가 맡는다.
         * v1.2.8-test (code 54): 15s/20s/20s → 4s/5s/4s. 실패를 빨리 감지해 WebSocket 폴백을 앞당긴다.
         */
        private val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .writeTimeout(4, TimeUnit.SECONDS)
                .build()
        }

        /** createOffer·setLocalDescription 대기 상한(전체 협상 타임아웃 3.5s 안에 들어오게). */
        private const val OFFER_AWAIT_MS = 2_000L

        /** ICE gathering 상한 — 첫 srflx 후보가 오면 그 즉시 끊고, 늦어도 700ms 만 기다린다. */
        private const val ICE_GATHER_MAX_WAIT_MS = 700L
    }
}
