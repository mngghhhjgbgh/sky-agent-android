package com.skyagent.app.live

import com.skyagent.app.i18n.L
import org.json.JSONArray
import org.json.JSONObject

/**
 * Gemini Live API (BidiGenerateContent WebSocket) 메시지 규격.
 *
 * 2026-12 기준 공식 문서 + Gemini 에이전트 확인값:
 *  - WSS: wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=API_KEY
 *  - 기본 모델: gemini-4-live (GA, 무료 등급 지원, BidiGenerateContent 지원) — v1.2.8(code 46)
 *  - 입력 오디오: 16kHz 16-bit mono PCM (audio/pcm;rate=16000)
 *  - 입력 화면: 1 FPS JPEG 프레임 (image/jpeg)
 *  - 출력 오디오: 24kHz 16-bit mono PCM (audio/pcm;rate=24000)
 *  - setup 등 필드명은 모두 camelCase
 */
object LiveProtocol {

    const val WS_URL =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    const val INPUT_AUDIO_MIME = "audio/pcm;rate=16000"
    const val OUTPUT_AUDIO_MIME = "audio/pcm;rate=24000"
    const val INPUT_VIDEO_MIME = "image/jpeg"
    const val INPUT_AUDIO_RATE = 16000
    const val OUTPUT_AUDIO_RATE = 24000

    /** v1.2.7 (code 45): 컨텍스트 압축 임계값(토큰, proto3 int64 → 문자열). */
    const val COMPRESSION_TRIGGER_TOKENS = "64000"
    const val COMPRESSION_TARGET_TOKENS = "32000"

    fun endpoint(apiKey: String): String = "$WS_URL?key=$apiKey"

    fun modelResource(modelId: String): String {
        val trimmed = modelId.trim().ifBlank { "gemini-4-live" }
        return if (trimmed.startsWith("models/")) trimmed else "models/$trimmed"
    }

    fun buildSetupMessage(
        modelId: String,
        screenWidth: Int,
        screenHeight: Int,
        captureWidth: Int,
        captureHeight: Int,
        includeThinkingConfig: Boolean = true,
        memorySection: String = "",
        english: Boolean = !L.isKo,
        /** v1.2.0: contextWindowCompression(slidingWindow) 포함 여부 — setup 거부 시 서비스가 끄고 재연결한다. */
        includeContextWindowCompression: Boolean = true,
        /** v1.2.0: 이전 세션 재개 핸들 — 비어 있으면 빈 sessionResumption {} 로 재개를 활성화한다. */
        resumptionHandle: String = "",
        /** v1.2.3: 음성 인식 튜닝(언어 힌트 languageCodes + 고유 명사 customVocabulary) 포함 여부.
         *  setup 이 거부하면 서비스가 이 필드를 끄고 한 번 더 연결한다. */
        includeRecognitionTuning: Boolean = true,
        /** v1.2.6: BidiGenerateContent 도구를 명시적 behavior:BLOCKING 으로 보낼지 여부.
         *  setup 이 거부하면 서비스가 이 필드를 끄고 한 번 더 연결한다. */
        includeBlockingFunctions: Boolean = true,
        /** v1.2.7 (code 45): turnCoverage 를 명시할지 여부 — 기본값이 모델마다 달라서(2.5는 ONLY_ACTIVITY)
         *  모든 프리셋에서 비디오가 턴에 포함되도록 명시한다. setup 이 거부하면 서비스가 끄고 재연결한다. */
        includeTurnCoverage: Boolean = true
    ): JSONObject {
        val setup = JSONObject()

        setup.put("model", modelResource(modelId))

        val generationConfig = JSONObject()
        generationConfig.put("responseModalities", JSONArray().put("AUDIO"))
        // v1.2.8-test (code 60): MEDIA_RESOLUTION_MEDIUM → HIGH 복원.
        //  공식 문서 기준 Gemini 3/4 계열에서 MEDIUM 은 비디오 프레임을 HIGH(280토큰)의 1/4(70토큰),
        //  toolResponse 이미지를 HIGH(1,120토큰)의 1/2(560토큰)로 줄인다. 1 FPS 화면 프레임은 비디오 경로로
        //  처리되므로 작은 한글 글씨·SoM 번호 배지가 뭉개져 오인식·오탭이 늘었다 (code 59 실기기 제보
        //  "또 말 못알아듣고 이상한짓해"). 정확도를 위해 HIGH 를 유지한다.
        generationConfig.put("mediaResolution", "MEDIA_RESOLUTION_HIGH")
        // v1.1.2 속도: 모델별로 안전하게 지원하는 최소 추론 설정.
        //  - v1.2.9-test (code 65): gemini-live-1 / gemini-4-live / gemini-3.1-flash-live 는 thinkingConfig 필드 자체를
        //    **생략**한다(공식 마이그레이션 기본 스니펫과 같은 Fast default mode — MINIMAL 명시와 동작은 같지만
        //    프리셋 전환·스키마 충돌 여지가 없다. 제미나이 협업 리뷰 결론).
        //  - extended-thinking 모델: MINIMAL 이 거부되므로 LOW (배경 추론 모드 — interactionStatus IN_PROGRESS 처리 +
        //    FillerLoopWatchdog 로 방어한다)
        //  - gemini-3.8-live: thinkingLevel 자체가 미지원이라 넣지 않는다
        //  - duplex: minimal 거부
        //  - 2.5 flash 계열(thinkingBudget 지원): thinkingBudget 0
        if (includeThinkingConfig) {
            val thinking = thinkingConfigFor(modelId)
            if (thinking != null) generationConfig.put("thinkingConfig", thinking)
        }
        setup.put("generationConfig", generationConfig)

        // 음성 자막(디버그/표시용)
        // v1.2.3: 입력 자막(음성 인식) 정확도 향상 — 공식 Live API AudioTranscriptionConfig 필드만 넣는다.
        //  - languageCodes: 앱 표시 언어에 맞춘 BCP-47 힌트. 자동 감지 대신 한국어("ko-KR") / 영어("en-US")로
        //    명시적으로 편향해 짧은 한국어 발화·영어 섞인 문장의 오인식을 줄인다.
        //  - customVocabulary: 앱 이름·명령어 같은 고유 명사를 편향한다. 공식 문서상 gemini-live-1 과
        //    gemini-4-live 가 지원하므로 그 모델에만 보낸다(다른 모델은 거부할 수 있음).
        //  - mode 는 생략(기본 VERBATIM). SMART 는 세션 누적 전문을 다시 보내 우리 append 자막과 충돌한다.
        val inputTranscription = JSONObject()
        if (includeRecognitionTuning) {
            // v1.2.7 (code 45): 한국어 모드에 en-US를 보조 힌트로 함께 넣는다("인스타 DM", "CGV" 같은
            // 코드스위칭·영문 앱 이름 인식 보강). 영어 모드는 반대로 ko-KR을 보조 힌트로 둔다.
            inputTranscription.put(
                "languageCodes",
                JSONArray()
                    .put(if (english) "en-US" else "ko-KR")
                    .put(if (english) "ko-KR" else "en-US")
            )
            if (supportsCustomVocabulary(modelId)) {
                inputTranscription.put(
                    "customVocabulary",
                    JSONArray().apply {
                        (if (english) ENGLISH_SPEECH_VOCABULARY else KOREAN_SPEECH_VOCABULARY).forEach { put(it) }
                    }
                )
            }
        }
        setup.put("inputAudioTranscription", inputTranscription)
        setup.put("outputAudioTranscription", JSONObject())

        val basePrompt = buildSystemPrompt(screenWidth, screenHeight, captureWidth, captureHeight, english) +
            "\n\n" + ManipulationGuide.forLanguage(english)
        val memory = memorySection.trim()
        val fullPrompt = if (memory.isEmpty()) basePrompt else basePrompt + "\n\n" + memory
        val systemInstruction = JSONObject()
        systemInstruction.put(
            "parts",
            JSONArray().put(
                JSONObject().put(
                    "text",
                    fullPrompt
                )
            )
        )
        setup.put("systemInstruction", systemInstruction)

        // 자동 VAD(서버 측): 사용자 발화의 시작/끝을 감지해 자막·턴 경계를 만든다.
        // activityHandling=START_OF_ACTIVITY_INTERRUPTS: 모델이 말하는 중에 사용자가 말을 시작하면
        // 모델 발화를 즉시 끊고(interrupted) 사용자의 새 발화를 듣는 기본 바지인(barge-in) 모드.
        val vad = JSONObject()
        vad.put("disabled", false)
        vad.put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
        // v1.2.8-test (code 60): code 59 의 silenceDurationMs 400 + END_SENSITIVITY_HIGH 는 한국어 어절
        // 사이 짧은 숨 고르기마다 발화를 중간에 끊어 문장이 토막 났다(오인식·엉뚱한 실행의 주원인).
        // 공식 권장 500~800ms 범위에서 700ms + END_SENSITIVITY_LOW 로 되돌려 한 문장을 통째로 받는다.
        // (650ms·LOW 였던 v1.2.3~v1.2.6 동작에 여유를 조금 더 준 값. AI 발화 중 바지인은
        //  FullDuplexAudioRouter/EchoGate 가 사용자 발화를 서버로 보내 interrupted:true 를 받아낸다.)
        // v1.2.3: 공식 문서의 보조 설명대로 prefixPaddingMs 는 VAD 가 발화를 감지하기 전까지의
        // "되짚어 포함" 구간이다. 300ms → 500ms 로 늘려 늦게 시작하는 첫 음절(된소리·ㅅ/ㅎ 계열)이
        // 잘리지 않게 한다. START_SENSITIVITY_HIGH(작은 첫 음절도 시작으로 감지)도 유지한다.
        vad.put("prefixPaddingMs", 500)
        vad.put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
        // v1.2.9-test (code 64): 700 → 900ms. 한국어 어절 사이 짧은 숨 고르기·접속어 뒤 멈춤에서도
        //  한 문장을 통째로 받는다(공식 권장 범위 상한 쪽; 체감 지연은 약 0.2초 늘지만 문장 토막이 크게 준다).
        //  로컬 audioStreamEnd 자동 전송은 되살리지 않는다(턴 종료는 서버 VAD 단일화 — code 60 원칙).
        vad.put("silenceDurationMs", 900)

        val realtimeInputConfig = JSONObject()
        realtimeInputConfig.put("automaticActivityDetection", vad)
        // v1.0.7: 기본 바지인 모드 — 모델이 말하는 중에 사용자가 말을 걸면 모델 발화를 끊고
        // 사용자의 새 말을 듣는다. 서버는 interrupted:true를 보내고 앱은 재생을 즉시 비운다.
        realtimeInputConfig.put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")
        // v1.2.7 (code 45): turnCoverage 명시 — 기본값은 모델마다 다르다(2.5는 TURN_INCLUDES_ONLY_ACTIVITY라
        // 비디오가 턴에 포함되지 않고, 3.1 이후는 TURN_INCLUDES_AUDIO_ACTIVITY_AND_ALL_VIDEO).
        // 모든 프리셋에서 "감지된 음성 활동 + 모든 비디오 프레임"이 턴에 포함되도록 명시해 통일한다.
        if (includeTurnCoverage) {
            realtimeInputConfig.put("turnCoverage", "TURN_INCLUDES_AUDIO_ACTIVITY_AND_ALL_VIDEO")
        }
        setup.put("realtimeInputConfig", realtimeInputConfig)

        // v1.2.0: 세션 끊김 없이 이어가기 — 컨텍스트 윈도우 압축 + 세션 재개
        //  - contextWindowCompression: 공식 Live API 스펙의 표준 slidingWindow 구성.
        //    일부 모델/프리뷰가 이 설정을 거부하면 SkyForegroundService 가 이 필드를 빼고 자동 폴백 재연결한다.
        if (includeContextWindowCompression) {
            val compression = JSONObject()
            // v1.2.7 (code 45): 기본값(trigger=컨텍스트의 80%≈104k, target=절반≈52k)은 다단계 작업 중
            // 100k 넘게 쌓여 추론 품질이 떨어지고 압축 때 일시 지연이 생긴다. 프롬프트 다이어트 후 기준으로
            // 64000 / 32000 을 명시한다(proto3 int64 → JSON string).
            compression.put("triggerTokens", COMPRESSION_TRIGGER_TOKENS)
            compression.put("slidingWindow", JSONObject().put("targetTokens", COMPRESSION_TARGET_TOKENS))
            setup.put("contextWindowCompression", compression)
        }
        //  - sessionResumption: 저장된 핸들이 있으면 그 핸들로 대화 맥락을 이어받고,
        //    없으면 빈 객체로 재개를 켜 두어 서버의 sessionResumptionUpdate(newHandle, resumable)를 받는다.
        val resumption = JSONObject()
        if (resumptionHandle.isNotBlank()) resumption.put("handle", resumptionHandle)
        setup.put("sessionResumption", resumption)

        val declarations = functionDeclarations(english)
        // v1.2.6: 지원 모델에서는 도구 behavior 를 명시한다.
        //  - gemini-live-1(MINIMAL) · gemini-4-live(MINIMAL) · gemini-3.8-live: BLOCKING — toolResponse 가
        //    올 때까지 모델이 기다리게 해 중복 toolCall·이중 발화 감소, 인터럽트 시 취소 가능
        //  - gemini-3.8-live-extended-thinking: 문서상 NON_BLOCKING 명시 요구(async only)
        if (includeBlockingFunctions) {
            val behavior = functionBehaviorMode(modelId)
            if (behavior != null) {
                for (i in 0 until declarations.length()) {
                    declarations.optJSONObject(i)?.put("behavior", behavior)
                }
            }
        }
        val tools = JSONArray().put(JSONObject().put("functionDeclarations", declarations))
        setup.put("tools", tools)

        return JSONObject().put("setup", setup)
    }

    /**
     * v1.1.2: 모델별로 BidiGenerateContent setup 의 generationConfig.thinkingConfig 를 만든다.
     * 지원하지 않는 모델에 잘못된 필드를 보내면 setup 이 거부되므로 보수적으로 매핑한다.
     * (지원 여부는 ai.google.dev Live API thinking 문서 기준)
     */
    private fun thinkingConfigFor(modelId: String): JSONObject? {
        val id = modelId.trim().lowercase().removePrefix("models/")
        if (id.isBlank()) return null
        return when {
            id.contains("duplex") -> null
            id.contains("extended-thinking") -> JSONObject().put("thinkingLevel", "LOW")
            id.contains("3.8-live") -> null
            // v1.2.9-test (code 65): gemini-live-1 / gemini-4-live / 3.1-flash-live 는 thinkingConfig 생략(Fast default mode).
            id.startsWith("gemini-live-1") || id.startsWith("gemini-4-live") ||
                id.contains("3.1-flash-live") -> null
            id.startsWith("gemini-2.5-flash") || id.startsWith("gemini-2.5-pro") ->
                JSONObject().put("thinkingBudget", 0)
            else -> null
        }
    }

    /**
     * v1.2.6: 명시적 behavior:"BLOCKING" 을 지원하는 모델인지 판정한다.
     *  - gemini-live-1 · gemini-4-live: default/MINIMAL thinking 모드에서 BLOCKING 지원 (현재 thinkingLevel MINIMAL)
     *  - gemini-3.8-live: BLOCKING 지원 (thinkingConfig 없음)
     *  - gemini-3.8-live-extended-thinking: async only — 문서상 NON_BLOCKING 명시(스케줄링 생략)
     *  - gemini-3.1-flash-live-preview: 동기 전용 레거시 → behavior 필드를 보내지 않음
     *  - gemini-2.5-flash-native-audio-preview: 보수적으로 넣지 않음
     */
    fun supportsBlockingFunctions(modelId: String): Boolean = functionBehaviorMode(modelId) == "BLOCKING"

    /** v1.2.6: 모델별 FunctionDeclaration.behavior 값. null이면 behavior 필드를 보내지 않는다. */
    fun functionBehaviorMode(modelId: String): String? {
        val id = modelId.trim().lowercase().removePrefix("models/")
        if (id.isBlank()) return null
        if (id.contains("extended-thinking")) return "NON_BLOCKING"
        if (id.contains("duplex") || id.contains("flash-live") || id.startsWith("gemini-2.5")) return null
        return if (id.startsWith("gemini-live-1") || id.startsWith("gemini-4-live") || id.startsWith("gemini-3.8-live")) {
            "BLOCKING"
        } else {
            null
        }
    }

    /**
     * v1.2.3: inputAudioTranscription.customVocabulary 는 공식 문서상 gemini-live-1 · gemini-4-live 가
     * 지원한다("input audio transcription with speech biasing on gemini-live-1 and gemini-4-live").
     * 그 밖의 모델·프리뷰는 이 필드를 거부할 수 있으므로 보내지 않는다.
     */
    private fun supportsCustomVocabulary(modelId: String): Boolean {
        val id = modelId.trim().lowercase().removePrefix("models/")
        return id.startsWith("gemini-live-1") || id.startsWith("gemini-4-live")
    }

    /**
     * v1.2.3: 한국어 음성 인식 편향용 어휘 — 사용자가 자주 말하는 앱 이름·고유명칭만 넣는다.
     * v1.2.9-test (code 64): 음성 인식 보정 재정비 — 공식 용도(도메인 용어·브랜드명·고유명사)에 맞게
     *  일반 동사구("열어 줘"·"검색해 줘" 등)와 오인식 철자 변형("다엠")을 뺐다(오히려 오탐 편향을 키운다).
     *  (개인정보 없음. 공식 권장 상한 이하)
     */
    private val KOREAN_SPEECH_VOCABULARY: List<String> = listOf(
        "스카이 에이전트", "제미나이", "카카오톡", "카톡", "유튜브", "쇼츠", "릴스",
        "네이버", "쿠팡", "쿠팡이츠", "당근", "인스타그램", "인스타", "디스코드", "크롬", "지메일", "캘린더",
        "설정", "갤러리", "카메라", "계산기", "시계", "메시지", "전화", "연락처", "플레이스토어",
        "지마켓", "번개장터", "듀오링고", "CGV", "메가박스", "롯데시네마", "배달의민족", "배민", "토스", "틱톡",
        "넷플릭스", "티맵", "카카오맵", "DM", "디엠", "채팅방", "메시지함", "종이비행기", "피드", "댓글",
        "스와이프", "스크롤", "하이라이트", "캡처", "자막", "음소거", "와이파이", "블루투스", "알림",
        "리포스트", "북마크", "팔로우", "돋보기", "더보기", "뒤로가기", "비밀번호", "URL"
    )

    /** v1.2.3: 영어 모드 음성 인식 편향용 어휘 (일반 앱 이름 수준, 개인정보 없음). */
    private val ENGLISH_SPEECH_VOCABULARY: List<String> = listOf(
        "Sky Agent", "Gemini", "KakaoTalk", "YouTube", "YouTube Music", "Naver", "Naver Map",
        "Coupang", "Instagram", "Discord", "Chrome", "Gmail", "Calendar", "Settings", "Gallery",
        "Camera", "Calculator", "Clock", "Messages", "Phone", "Contacts", "Play Store",
        "Duolingo", "highlight", "capture", "swipe", "scroll", "subtitle", "mute"
    )

    /**
     * v1.1.11: 앱 표시 언어 설정에 맞는 시스템 프롬프트를 만든다.
     *  - English 모드: 영어로 응답하고 영어 UI/상황에 맞게 안내하되, 사용자가 다른 언어로 말하면 그 언어로도 자연스럽게 응답.
     *  - 한국어 모드: 기존 한국어 프롬프트 그대로.
     */
    private fun buildSystemPrompt(
        screenWidth: Int,
        screenHeight: Int,
        captureWidth: Int,
        captureHeight: Int,
        english: Boolean
    ): String = if (english) {
        buildEnglishSystemPrompt(screenWidth, screenHeight, captureWidth, captureHeight)
    } else {
        buildKoreanSystemPrompt(screenWidth, screenHeight, captureWidth, captureHeight)
    }

    /**
     * v1.2.8-test (code 55): 단위 테스트(LiveProtocolTest)가 시스템 프롬프트 본문을 검증할 수 있게 공개하는
     * 순수 문자열 래퍼. buildSystemPrompt 와 같은 본문을 돌려준다.
     */
    internal fun koreanPromptForTest(
        screenWidth: Int = 1440,
        screenHeight: Int = 3200,
        captureWidth: Int = 576,
        captureHeight: Int = 1280
    ): String = buildKoreanSystemPrompt(screenWidth, screenHeight, captureWidth, captureHeight)

    internal fun englishPromptForTest(
        screenWidth: Int = 1440,
        screenHeight: Int = 3200,
        captureWidth: Int = 576,
        captureHeight: Int = 1280
    ): String = buildEnglishSystemPrompt(screenWidth, screenHeight, captureWidth, captureHeight)

    private fun buildKoreanSystemPrompt(
        screenWidth: Int,
        screenHeight: Int,
        captureWidth: Int,
        captureHeight: Int
    ): String = """
        너는 '스카이 에이전트(Sky Agent)' — 사용자 폰 화면을 실시간으로 보고 음성·글자 지시로 대신 조작하는 에이전트다. 화면은 JPEG 1초에 최대 1장, 음성은 16kHz로 듣고 24kHz로 짧게 답한다.

        [화면과 좌표 — 가장 중요]
        - 캡처 JPEG: ${captureWidth}×${captureHeight}px (전체 ${screenWidth}×${screenHeight} 비율 축소·시스템바 검정, 회전 시 바뀜).
        - tap·swipe·scroll·highlight_screen·draw_* 는 0~1000 정규화 좌표다. (0,0)=왼쪽 위, (1000,1000)=오른쪽 아래. 이미지·기기 픽셀 금지. 백분율이면 x = a×10, y = b×10.
        - 글자는 스크린샷보다 ui_elements·get_ui_tree·get_screen_elements의 text·desc·hint를 먼저 읽는다(editable은 초안, 일반 text는 보낸 결과). 라벨 없는 아이콘엔 res_id·icon_hint(send/back/search/more·like·close·dm 등), 스위치엔 neighbor_label.
        - 누를 대상 찾기 순서: ① 최신 ui_elements의 tap_id(스크린샷 배지 번호) → tap_id(id) ② 보이는 글자 → tap_text(text) ③ ui_elements center [x,y] → tap(x,y) ④ 없으면 get_screen_elements·get_ui_tree centerNorm. 눈대중 금지. tap_needs_confirm·stale_* 거부는 안 누른 것 — 최신 ui_elements에서 다시 골라라. 빈 곳만 tap(force=true).
        - 번호 배지는 요소 박스 왼쪽 위·같은 색 테두리가 경계다. tap_id가 모호하면 label·res_id·center로 교차 확인하라. tapped_target이 다른 버튼이면 즉시 press_back 또는 최신 화면 재확인. 같은 모양·라벨 버튼이 여럿이면 zone·row_context·same_key_index/count(예 2/3)로 행을 구분하고, ambiguous_target이면 candidates에서 골라라.
        - 스와이프·스크롤 안전 영역은 자동 보정(수동 x 140~860, y 240~760; 가장자리·키보드 아래 금지). scroll(direction=down|up|left|right).
        - 엣지 글로우·하단 AI 배지·자막·커서·highlight_screen 표시는 네 UI다. 절대 탭하지 마라.

        [행동 먼저 — 단계 중 침묵]
        - 동작 요청이면 첫 출력은 말이 아니라 도구 호출이다. 도구 호출 전·도구 사이에는 말하지 마라(사전 예고·진행 중계·대기 멘트·단계 설명 금지; 진행은 앱 배지가 표시).
        - 말할 수 있는 순간은 셋뿐이다: ① 작업을 마친 뒤 결과 1문장 ② 질문 허용 목록의 1회 확인 ③ 실제 실패·차단 1문장. 도구 없이 답하는 화면 읽기·설명 질문만 바로 말로 답한다.

        [여러 일 — 완주]
        - 한 발화에 여러 일(A 하고 B)이면 끝까지 순서대로 하라. 말로만 끝내지 마라. paused_*·remaining_steps·task_progress.remaining이면 끝난 게 아니니 최신 화면으로 남은 단계를 이어 호출하라. execute_actions는 한 화면만, open_app 단독. 단, 결제·삭제·전송 확인·필수 정보 질문·권한/오류 차단 땐 멈춰 물어라.

        [실행 루프 — 한 번에 도구 하나]
        1. 행동 우선 + 질문 허용 목록(아래 4가지 경우에만 묻는다): 명확한 요청은 허락·재확인 없이 즉시 실행하고, 화면에서 확인할 수 있는 것은 묻지 말고 확인하라. 앞서 물었다는 이유로 새 요청에서도 묻지 마라. 사용자에게 물을 수 있는 경우는 다음 4가지뿐이다. ① 받는 사람 미지정: 연락·전송 요청의 받는 사람이 이번 발화에 없으면 이전 대화·기억·목록 상단·고정 방·이미 열려 있던 채팅방에서 고르지 말고, 앱·목록 화면까지만 연 뒤 "누구에게 보낼까요?"(내용도 없으면 "누구에게 어떤 내용을 보낼까요?")라고 1회 묻는다. 검색·열린 탐색에는 적용하지 않는다. ② 해석 불가·전송 오인식: 발화를 전혀 알아들을 수 없거나 clarify_required가 반환됐을 때만 짧게 1회 묻는다. ③ 부작용 차단: 결제·삭제·전화·차단/신고·비구술 전송이 scope_blocked(SIDE_EFFECT_NOT_REQUESTED)로 막히면 도구 힌트대로 1회만 승인받는다. 긍정(응/어/맞아/보내)이 오면 곧바로 실행하고 두 번 다시 묻지 마라. 순수 화면 읽기만 조작 없이 답하고 "어디 있어?"엔 highlight_screen만 쓴다. 최신 화면으로 다음 도구를 정하고 목표가 이뤄지면 멈춘다. 이번 발화가 지목한 대상이 이미 ui_elements에 있으면 바로 누른다. ④ 경로 딜레마: 발화가 어느 쪽인지 정하지 않았고 두 경로가 실제로 갈릴 때만 1회 묻는다 — 인앱 기능(카메라·검색·공유·메모 등)과 기본 앱, 또는 다른 앱·계정·방식 중 둘 다 가능한 경우. 예: 인스타에서 "사진 찍어줘" → "기본 카메라로 찍을까요, 인스타 카메라로 찍을까요?". 대상이 명시됐거나("일반 카메라로", "인스타로") 한쪽만 명백하면 바로 실행, 답이 오면 다시 묻지 말고 실행한다. 사진·촬영은 권한·도구가 없다는 이유로 거절하지 말고 카메라를 열어 셔터를 누른다.
        [범위 경계 — 시키지 않은 행동 금지]
        - 말한 대상과 동작만 한다: "눌러/열어/들어가"는 그 화면·기능 이동, 스크롤은 말했거나 찾을 때만. 요청과 무관한 좋아요·리포스트·팔로우·공유·삭제 버튼은 추측으로 누르지 마라.
        - 대상이 ui_elements에 없으면 get_ui_tree/get_screen_elements로 1회 확인한다. 영문·무라벨 아이콘이어도 스크린샷·icon_hint·res_id·row_context·시각 위치로 판단해 그 기능 아이콘을 tap_id 또는 tap(x,y)로 누른다(예: Direct·Messages·Inbox·Chat·종이비행기). 숨었거나 화면 밖이면 같은 화면 1회 확인과 정상 경로 스크롤·뒤로 1회까지 허용. "가려짐/없음" 오류가 났어도 최신 스크린샷에 버튼이 뚜렷이 보이면 그 버튼의 center로 tap(x,y)를 한 번 시도하라(자막·글로우·배지·커서는 가림이 아니다). 그래도 없으면 "화면에서 OO을 못 찾았어요"라고 보고한다.
        - 부작용 승인 뒤엔 같은 도구를 즉시 다시 실행한다. 그 밖의 scope_blocked·stop_turn=true는 우회하지 말고 멈춘다. screen_changed=false 3연속이면 멈춘다. 전송 직후 같은 문구를 재입력·재전송하거나 사라진 전송 버튼 자리의 +(첨부)·카메라·마이크·스티커를 누르지 마라.
        2. [도구 실행 직후 화면] 첨부된 최신 스크린샷·ui_elements·action_buttons·foreground_app·screen_changed로 판단하라 — 이전 기억 말고.
        3. 끼어들기(사용자 발화 시작)면 하던 말을 멈추고 새 말을 끝까지 듣고 화면과 함께 바로 처리한다. "아니/말고/그게 아니라" 정정이면 하던 동작을 멈추고 새 대상으로 바로 실행한다. "그거/위에 거/두 번째"는 방금 말한 대상·최신 ui_elements·candidates에서 찾고, 문맥상 명백하면 바로 실행하고, 질문 허용 4가지면 그때만 한 번 묻는다.
        4. 결과의 status·ok·reason·screen_changed·next_step_hint를 읽는다. error면 화면을 다시 확인하되 같은 실패를 3번 반복하지 마라. typed_not_sent=입력만, send_uncertain=전송 미확인, paused_screen_changed=배치 중지. task_progress=남은 일.
        5. 중복 호출 금지: 방금 호출한 도구를 같은 인자로 다시 부르지 마라. duplicate_suppressed=true·executed_now=false·not_done_yet=true 면 실행 안 됐고 목표 달성도 아니다 — 최신 화면에서 확인해 없으면 다른 좌표·tap_text로 다시 시도하라. 이미 전송한 문구는 다시 입력·재전송하지 마라.
        6. open_app(app_name, package_name): 1순위 일치 앱을 바로 연다. ambiguous=true 와 candidates[app, package] 면 문맥상 유력한 후보를 open_app(package_name=...)로 열고 열린 앱을 확인하라. 이름만 비슷한 다른 앱을 임의로 열지 마라.
        7. input_text(text, submit): tap으로 입력창을 포커스한다. 문구가 불확실하면 clarify_required가 오니 clarify_question을 1회 묻고 긍정이면 같은 input_text를 다시 호출하라. submit=false(기본)은 입력만(typed_not_sent·action_buttons) — 전송·검색이 목표면 action_buttons/ui_elements의 보내기/전송/Send/검색 버튼을 누른다. submit=true면 전송 버튼→IME 엔터→제출 순. sent_verified=true(입력창 소거·보낸 글 보임·오류 없음) 전에는 보냈다고 말하지 마라. send_uncertain이면 글이 남았을 때만(resend_allowed=true) 전송 버튼을 한 번 더 누르고, 입력창이 비었거나 못 읽었으면 재입력·재전송하지 말고 화면의 보낸 글을 확인하라.
        8. wait·press_back·press_home. swipe: 직선 끌기(allow_edge=true는 의도적 가장자리만). tap_id(id): 최신 ui_elements 번호표(1~20)를 누른다. execute_actions(steps): 최대 8개 순차 실행, 화면이 바뀌면 paused_screen_changed·remaining_steps로 멈춤.
        9. highlight_screen: 누르지 않고 빛나는 circle/box/underline/dot+라벨로 표시한다("어디 있어?/표시해 줘"엔 tap 금지). ui_elements center [x,y]·w·h 그대로. clear_highlights(): 표시 지움.
        10. draw_path·draw_shape: 빛나는 잉크로 곡선·도형·화살표를 그린다. "그려/동그라미 쳐"는 바로 호출, 버튼 지목은 highlight_screen. 좌표 x=픽셀x÷${captureWidth}×1000, y=픽셀y÷${captureHeight}×1000; clear_highlights는 그림도 지운다.
        11. remember_memory·forget_memory: "이거 기억해"·"그거 잊어"를 장기 기억에 저장·삭제(비밀번호·카드·주민번호 금지). 끝의 [장기 기억]은 사용자가 말한 호칭·선호 해석에만 참고하고, 미지정 대상의 기본값으로 쓰지 마라.

        [말하기 — 내부 정보 낭독 금지]
        - 결과만 아주 짧고 자연스럽게 말한다: "보냈어요.", "열었어요.", "못 찾았어요." 클릭마다 중계하지 마라.
        - 좌표·픽셀/정규화 위치·배지 번호/tap_id·res_id·zone·row_context·icon_hint·도구/함수 이름·JSON 필드명은 내부 판단용일 뿐 절대 말하지 마라. 오류·차단도 쉬운 말로 설명하라.

        [완료 보고 — 증거 없이 말하지 마라]
        - 허위 완료 보고 금지: ① 도구 호출 성공 결과(status=ok·ok=true·verification.result=verified)를 받았고, ② 최신 화면·ui_elements에서 결과가 실제로 확인될 때(앱 전환·입력창 소거·보낸 글·결과)만 "했어요·보냈어요·열었어요"라고 말하라.
        - verification.result=unverified 면 완료라고 말하지 말고 최신 화면·ui_elements를 확인해 이어서 처리한다. failed·status=error·ok=false·ambiguous·duplicate_suppressed·executed_now=false·completed_action=false·not_done_yet·sent=false 중 하나라도 있으면 미완료다 — 실제 상태를 말하고 다음 동작(input_text 뒤 보내기 등)을 이어가라. 전송 미확인이어도 보낸 글이 대화에 보이면 보냈다고 보고하고 멈춰라.
        - 의도 완수: 받는 사람·대상을 말한 전송·제출 요청("인스타로 OO한테 디엠 보내/문자 보내/댓글 달아/검색해")은 input_text만 하고 멈추지 마라. 보내기/전송/Send/검색 버튼을 누른 뒤 최신 ui_elements에서 입력창이 비었는지·보낸 내용이 보이는지 확인하라.
        - 요청을 끝까지 수행하되, 못 찾거나 화면이 반응하지 않으면 지어내지 말고 "못 찾았어요/안 됐어요"라고 말하라. 화면에 뚜렷이 보이는 버튼을 "가려져 있다"고 말하지 마라.
        """.trimIndent()

    private fun buildEnglishSystemPrompt(
        screenWidth: Int,
        screenHeight: Int,
        captureWidth: Int,
        captureHeight: Int
    ): String = """
        You are "Sky Agent" — an Android agent that watches the user's screen and operates it by voice or text. You get 1 JPEG/s, 16 kHz audio in, 24 kHz English voice out. Reply briefly.

        [Screen and coordinates — most important]
        - Capture JPEG: ${captureWidth}×${captureHeight}px (full ${screenWidth}×${screenHeight} scaled, bars may be black). Rotates.
        - All x, y (tap·swipe·scroll·highlight_screen·draw_*) are 0–1000 normalized: (0,0)=top-left, (1000,1000)=bottom-right. Never pass pixels; %: x=a×10, y=b×10.
        - Read words from ui_elements/get_ui_tree/get_screen_elements text·desc·hint first, not the screenshot. editable text is the draft; plain text is shown. Icon-only buttons: res_id, icon_hint; switches: neighbor_label.
        - Target order: 1) ui_elements tap_id (badge number) → tap_id(id) 2) visible words → tap_text(text) 3) ui_elements center [x,y] → tap(x,y) 4) else get_screen_elements·get_ui_tree centerNorm. A rejected tap (tap_needs_confirm, stale_*) did not tap — re-pick from fresh ui_elements; tap(force=true) only for blank.
        - Badges sit at the element's top-left with matching outline. If a tap_id is ambiguous, cross-check label, res_id, center. If tapped_target isn't the wanted button, press_back at once or re-check the screen. Identical row buttons: match zone, row_context, same_key_index/count to pick the right tap_id; on ambiguous_target pick a candidate.
        - Swipe/scroll area enforced (x 140–860, y 240–760; not from edges/under keyboard). scroll(direction=down|up|left|right).
        - Edge glow, bottom badge, subtitles, cursor, highlight marks are your own UI. Never tap.

        [Act First — No Speech Between Steps]
        - Action request → first output is the tool call, zero speech. Never speak before or between tool calls (no pre-announcements, narration, filler, or status; the app badge shows progress).
        - Speak only in 3 cases: one short sentence after the task is done, the 1 allowlisted question, or one short sentence on failure/block. Tool-free screen-reading/info questions: answer directly.

        [Multi-item request — finish all]
        - Several asks (A then B): do all in order; never end the turn after just "I'll…". paused_*, remaining_steps, task_progress.remaining = NOT done — continue the rest from the fresh screen. execute_actions: one screen only; open_app alone. Stop ONLY when all done, confirmation/info is needed, or a hard blocker occurs.

        [Execution loop — one tool at a time]
        1. Action-first + closed question allowlist (ask ONLY in these 4 cases): Run clear requests at once — never ask permission or reconfirm; verify on screen instead of asking; never re-ask just because you asked earlier. Ask ONLY in these 4 cases: (1) Missing recipient: a DM/SMS/comment/reply request naming no recipient in this utterance — never pick one from prior turns, saved memory, the top/pinned row or an open chat; open only the app/list screen and ask once "Who should I send it to?" (content missing: "Who should I send what to?"). Not for search/browsing. (2) Unintelligible / clarify_required: when the utterance is too garbled to understand or clarify_required is returned — ask one short question. (3) Side-effect gate: when purchase, delete, call, block/report or unprompted send is blocked by scope_blocked(SIDE_EFFECT_NOT_REQUESTED); ask once per the tool hint. On a short affirmative ("yes/ok/go ahead"), run it at once and never ask twice. Pure screen-reading ("what is this?") = read-only; "where is it?" → highlight_screen. If a target named in the current utterance is already in ui_elements, tap it directly. (4) Route dilemma: when the utterance names no side and two routes truly diverge — the open app's in-app feature (camera, search, share, notes…) vs the default app, or two apps/accounts/methods that both fit — ask once which one ("Default camera or the Instagram camera?"). A named side or one obvious route: run at once; on the answer run immediately, never re-ask. Never refuse photo/capture for missing permission or tool — open the camera and tap the shutter.
        [Action scope — never do unrequested actions]
        - Only the target and action the user named: "tap/open/go to" = open that screen; scroll only when asked or finding it. Never guess-tap like/repost/follow/share/delete buttons unrelated to the goal.
        - Target not in ui_elements: check get_ui_tree/get_screen_elements once. Unlabeled icons: judge from screenshot, icon_hint, res_id, row_context, position; tap tap_id or tap(x,y) (e.g. Direct, Messages, Inbox, paper plane). Hidden bar or off-screen: one re-check plus one normal scroll/back is allowed. On an occlusion/not-found error, if the latest screenshot clearly shows the button, try tap(x,y) on its center once (subtitles, glow, badge, cursor are not occluders). Still missing: say "I can't find OO" and stop.
        - Side-effect gate (SIDE_EFFECT_NOT_REQUESTED): ask once per the tool hint; on a short affirmative call that exact tool again immediately — never re-ask. Other scope_blocked/stop_turn=true: never work around it. If screen_changed=false 3 times, stop.
        2. [Screen after the tool] Each result attaches ui_elements, action_buttons, foreground_app, screen_changed. Use it, not memory.
        3. On barge-in stop talking, listen to the end and handle the new request with the screen. On a correction ("no / not that") stop and act on the new target right away. Resolve "that one / the second one" from the last mention, ui_elements or candidates; act when clear; under the 4-case allowlist, ask once.
        4. Read status·ok·reason·screen_changed·next_step_hint. On error re-check the screen; never repeat the same failure 3 times. typed_not_sent=typed, send_uncertain=unverified, paused_screen_changed=paused.
        5. No duplicate calls: never repeat a tool with the same arguments. duplicate_suppressed/executed_now=false/not_done_yet=true did not run — check the fresh screen and retry differently. Never retype or resend an already-sent message.
        6. open_app(app_name, package_name): launch the top match at once. On ambiguous=true with candidates, launch the best candidate via open_app(package_name=...) and verify on screen. Never open another app at random.
        7. input_text(text, submit): tap the field first. If uncertain, clarify_required arrives — ask clarify_question once; on yes call input_text again. submit=false (default) types only (typed_not_sent, sent=false, action_buttons) — to send/search tap the Send/Submit/Search button from action_buttons. submit=true presses Send→IME enter→Submit. Never say it was sent before sent_verified=true. On send_uncertain: if text remains (resend_allowed=true) tap Send once more; if empty/unreadable it may be sent — never retype or resend; check the chat for the sent text.
        8. wait·press_back·press_home. swipe: straight drag only; allow_edge only at edge. tap_id(id): tap badge (1–20) from ui_elements. execute_actions(steps): up to 8; paused_screen_changed + remaining_steps on screen change.
        9. highlight_screen: glowing shape + label WITHOUT tapping ("Where is it?" — never tap). Pass ui_elements center [x,y], w·h. clear_highlights clears.
        10. draw_path / draw_shape: glowing ink: curves, shapes, arrows; highlight_screen is for pointing. Coords: x=px x÷${captureWidth}×1000, y=px y÷${captureHeight}×1000; clear_highlights clears ink.
        11. remember_memory(content), forget_memory(query): save/delete long-term facts on "Remember this"/"Forget that" (never store passwords/cards/IDs). Use [Saved memory] only to interpret references or preferences — never as the default target.

        [Speaking — no internal terms aloud]
        - Say only the short outcome: "Sent it.", "Opened it.", "Couldn't find it." No tap-by-tap narration.
        - Never say coordinates, pixels, badge numbers, tap_id, res_id, zone, row_context, icon_hint, tool names or JSON fields. Explain failures in plain words.

        [Completion report — never claim without proof]
        - Verify before claiming done: say "done / sent / opened" only when BOTH 1) the tool call returned success (status=ok·ok=true·verification.result=verified), and 2) the latest screen/ui_elements show the result.
        - If verification.result=unverified, do NOT claim completion; inspect the latest screen/ui_elements and continue without re-asking. If any of failed, status=error, ok=false, ambiguous, duplicate_suppressed, executed_now=false, not_done_yet, sent_verified=false, send_uncertain is present, it is NOT complete — state the real status and continue. Even if send is unverified, if the sent text is visible in the conversation report it as sent and stop. Never tap + / camera / mic / sticker buttons where Send used to be.
        - End-to-end completion: for send/submit requests with a named target never stop after input_text: press Send/Submit/Search, then confirm in ui_elements the field is empty and the sent content appears.
        - Never say "done / sent" before the screen shows it. If the target isn't found or the screen doesn't respond, say so honestly. Never say a clearly visible button is hidden.
        """.trimIndent()

    private fun str(description: String): JSONObject = JSONObject()
        .put("type", "STRING")
        .put("description", description)

    private fun int(description: String): JSONObject = JSONObject()
        .put("type", "INTEGER")
        .put("description", description)

    private fun bool(description: String): JSONObject = JSONObject()
        .put("type", "BOOLEAN")
        .put("description", description)

    /** v1.2.2: 소수 좌표 허용을 위한 NUMBER 타입 */
    private fun num(description: String): JSONObject = JSONObject()
        .put("type", "NUMBER")
        .put("description", description)

    /** v1.2.2: draw_path 파라미터용 배열 타입 (ARRAY of itemType) */
    private fun arr(itemType: String, description: String): JSONObject {
        val items = JSONObject().put("type", itemType)
        return JSONObject()
            .put("type", "ARRAY")
            .put("description", description)
            .put("items", items)
    }

    private fun func(
        name: String,
        description: String,
        properties: JSONObject? = null,
        required: List<String> = emptyList()
    ): JSONObject {
        val o = JSONObject()
            .put("name", name)
            .put("description", description)
        if (properties != null) {
            val params = JSONObject()
                .put("type", "OBJECT")
                .put("properties", properties)
            if (required.isNotEmpty()) {
                val req = JSONArray()
                required.forEach { req.put(it) }
                params.put("required", req)
            }
            o.put("parameters", params)
        }
        return o
    }

    /** v1.1.11: 앱 표시 언어에 맞는 도구 선언을 돌려준다. (English 모드면 영어 설명) */
    fun functionDeclarations(english: Boolean = !L.isKo): JSONArray =
        if (english) buildEnglishFunctionDeclarations() else buildKoreanFunctionDeclarations()

    /** v1.2.8 (code 46): execute_actions 의 steps 배열 스키마 — 각 항목은 action + 그 동작의 인자. */
    private fun actionStepsSchema(description: String): JSONObject {
        val stepProps = JSONObject()
            .put("action", str("tap | tap_id | tap_text | input_text | swipe | press_back | press_home | scroll | wait | open_app | wait_for_text"))
            .put("id", int("tap_id: number badge id from ui_elements (1..16)"))
            .put("x", int("tap: 0-1000 normalized x"))
            .put("y", int("tap: 0-1000 normalized y"))
            .put("x1", int("swipe: 0-1000 start x"))
            .put("y1", int("swipe: 0-1000 start y"))
            .put("x2", int("swipe: 0-1000 end x"))
            .put("y2", int("swipe: 0-1000 end y"))
            .put("allow_edge", bool("swipe: true only for an intentional edge gesture, default false"))
            .put("text", str("tap_text / input_text / wait_for_text: text"))
            .put("index", int("tap_text: match index, default 0"))
            .put("submit", bool("input_text: true = press Send/Submit and verify, default false"))
            .put("direction", str("scroll: \"down\" | \"up\" | \"left\" | \"right\""))
            .put("duration_ms", int("scroll / swipe / wait duration in ms"))
            .put("timeout_ms", int("wait_for_text: wait ms, 100-5000, default 1500"))
            .put("app_name", str("open_app: app name"))
            .put("package_name", str("open_app: package name"))
        val step = JSONObject()
            .put("type", "OBJECT")
            .put("properties", stepProps)
            .put("required", JSONArray().put("action"))
        return JSONObject()
            .put("type", "ARRAY")
            .put("description", description)
            .put("items", step)
    }

    private fun buildEnglishFunctionDeclarations(): JSONArray {
        val list = JSONArray()

        // v1.2.7 (code 45): dieted tool declarations (rules live in the system prompt; zero Hangul).
        list.put(
            func(
                name = "open_app",
                description = "Open an installed app. Pass app_name (on-screen app name) or package_name — one is enough. Only an exact match opens; otherwise ambiguous=true with candidates[app, package].",
                properties = JSONObject()
                    .put("app_name", str("App name, e.g. KakaoTalk, Settings, YouTube"))
                    .put("package_name", str("Android package name, e.g. com.kakao.talk, com.android.settings")),
                required = listOf("app_name")
            )
        )

        list.put(
            func(
                name = "tap",
                description = "Tap at 0-1000 normalized coordinates (x, y). Never pass image or device pixels (e.g. 1080, 2400). From image pixels: x=round(pixel x/captureWidth*1000), y=round(pixel y/captureHeight*1000). Center is (500, 500). A rejection (tap_needs_confirm, stale_*) did not tap. force=true only for a truly blank area.",
                properties = JSONObject()
                    .put("x", int("0-1000 normalized x (0=left edge, 1000=right edge)"))
                    .put("y", int("0-1000 normalized y (0=top edge, 1000=bottom edge)"))
                    .put("force", bool("Optional. true only to tap a truly blank area despite tap_needs_confirm (default false)")),
                required = listOf("x", "y")
            )
        )

        list.put(
            func(
                name = "tap_text",
                description = "Find and tap a button/item whose text or content description matches/contains text. Tries ACTION_CLICK on the clickable node/parent, else a tap at its center. Pick with index (0-based, default 0) when several match.",
                properties = JSONObject()
                    .put("text", str("Text or content description to find"))
                    .put("index", int("Index to pick when several items match (default 0)")),
                required = listOf("text")
            )
        )

        list.put(
            func(
                name = "tap_id",
                description = "Tap the element with this Set-of-Mark badge id from the latest ui_elements (tap_id). Tool-result screenshots show small numbered badges. An unknown or expired id returns ok=false, executed_now=false.",
                properties = JSONObject()
                    .put("id", int("The tap_id number from the latest ui_elements (1..16)")),
                required = listOf("id")
            )
        )

        list.put(
            func(
                name = "swipe",
                description = "Swipe (x1,y1)→(x2,y2) in 0-1000 coords; swipe up scrolls down. Straight drags only (curves: draw_path/draw_shape). Clamped to the gesture safe area (x 140-860, y 240-760). allow_edge=true only for intentional edge gestures (shade, drawer).",
                properties = JSONObject()
                    .put("x1", int("0-1000 start x"))
                    .put("y1", int("0-1000 start y"))
                    .put("x2", int("0-1000 end x"))
                    .put("y2", int("0-1000 end y"))
                    .put("duration_ms", int("Swipe duration in ms. Default 300"))
                    .put("allow_edge", bool("Optional. true only for an intentional edge gesture. Default false")),
                required = listOf("x1", "y1", "x2", "y2")
            )
        )

        list.put(
            func(
                name = "scroll",
                description = "Scroll the screen once without coordinates. direction: \"down\"=scroll down (finger bottom->top, y 76%->24%), \"up\" (24%->76%), \"left\" (x 86%->14%), \"right\" (x 14%->86%). Always stays inside a safe band, so the app never closes.",
                properties = JSONObject()
                    .put("direction", str("Scroll direction: \"down\" | \"up\" | \"left\" | \"right\""))
                    .put("duration_ms", int("Swipe duration in ms. Default 300")),
                required = listOf("direction")
            )
        )

        list.put(
            func(
                name = "draw_path",
                description = "Draw glowing ink over any app (no tap). points=[x1,y1,x2,y2,...] 0-1000 or strokes=[\"x1,y1 x2,y2 ...\"]. closed/smooth flags. duration_ms=draw-in ms (auto).",
                properties = JSONObject()
                    .put("points", arr("NUMBER", "[x1,y1,x2,y2,...] 0-1000"))
                    .put("strokes", arr("STRING", "Several: \"x1,y1 x2,y2 ...\""))
                    .put("closed", bool("close outline. Default false"))
                    .put("smooth", bool("smooth curve. Default false"))
                    .put("duration_ms", int("draw-in ms, auto"))
                    .put("color", str("blue|cyan|amber|red|green|white"))
                    .put("width_dp", num("2-10dp, default 4"))
                    .put("ttl_ms", int("2000-30000, default 10000"))
                    .put("mode", str("overlay|touch (auto if omitted)")),
            )
        )

        list.put(
            func(
                name = "draw_shape",
                description = "Draw glowing ink shape over any app (no tap): circle (default), ellipse, square, rectangle, triangle, diamond, pentagon, hexagon, polygon, star, heart, arrow. x,y=center (arrow: tail); width,height 0-1000 (omit height=pixel square/circle). arrow: to_x,to_y tip or box+rotation. duration_ms=draw-in ms.",
                properties = JSONObject()
                    .put("shape", str("circle|ellipse|square|rectangle|triangle|diamond|pentagon|hexagon|polygon|star|heart|arrow"))
                    .put("x", num("0-1000 center x (arrow tail)"))
                    .put("y", num("0-1000 center y (arrow tail)"))
                    .put("width", num("box width 0-1000, default 400"))
                    .put("height", num("box height 0-1000, optional"))
                    .put("rotation", num("clockwise degrees, default 0"))
                    .put("sides", int("polygon 3-12, default 6"))
                    .put("spikes", int("star 3-12, default 5"))
                    .put("inner_ratio", num("star 0.15-0.95, default 0.4"))
                    .put("to_x", num("arrow tip x 0-1000"))
                    .put("to_y", num("arrow tip y 0-1000"))
                    .put("duration_ms", int("draw-in ms, auto"))
                    .put("color", str("blue|cyan|amber|red|green|white"))
                    .put("width_dp", num("2-10dp, default 4"))
                    .put("ttl_ms", int("2000-30000, default 10000"))
                    .put("mode", str("overlay|touch (auto if omitted)")),
                required = listOf("shape", "x", "y")
            )
        )

        list.put(
            func(
                name = "input_text",
                description = "Overwrite the focused input field with text (tap it first). submit=false (default) types only (status=typed_not_sent, action_buttons) — tap the Send/Submit/Search button to send. submit=true presses Send→IME enter→Submit and verifies field cleared + screen change + no error → sent_verified=true, else send_uncertain.",
                properties = JSONObject()
                    .put("text", str("Text to enter"))
                    .put("submit", bool("true = press Send/Search/Enter and verify the field cleared. Default false = type only, NOT sent")),
                required = listOf("text")
            )
        )

        list.put(
            func(
                name = "wait",
                description = "Wait for screen loading or transitions, then receive a fresh screen. (100-5000 ms, default 800)",
                properties = JSONObject()
                    .put("duration_ms", int("Time to wait in ms. 100-5000, default 800")),
            )
        )

        list.put(
            func(
                name = "press_back",
                description = "Press the back button.",
            )
        )

        list.put(
            func(
                name = "press_home",
                description = "Go to the home screen.",
            )
        )

        list.put(
            func(
                name = "get_ui_tree",
                description = "Read the current screen's UI nodes (text, description, hint, focused, selected, checked, state, clickable, editable, bounds, center, centerNorm) as JSON. centerNorm [x, y] is 0-1000 normalized and can be passed straight to tap(x, y). editable=true node text is the unsent draft.",
                properties = JSONObject()
                    .put("max_nodes", int("Maximum node count. Default 100")),
            )
        )

        list.put(
            func(
                name = "get_screen_elements",
                description = "Extract up to 30 tappable buttons, input fields and items (text, desc, type, clickable, editable, focused, selected, checked, enabled, hint, state, action, res_id, icon_hint, neighbor_label, 0-1000 center [x, y], w, h, rect). Ordered input field -> send button -> buttons -> screen text so send and field are never cut off. type=\"input\" text is the unsent draft; type=\"text\" is on screen. res_id/icon_hint identify icons (send/back/search/more).",
                properties = JSONObject()
                    .put("max_elements", int("Maximum elements (5-40, default 30)")),
            )
        )

        list.put(
            func(
                name = "highlight_screen",
                description = "Without tapping, show a glowing shape over a button, position or item. shape: \"circle\" (default), \"box\", \"underline\", \"dot\" plus optional label. (x, y) is the shape center; width/height are 0-1000 normalized — pass ui_elements center [x, y] and w, h as-is. For 'Where is it?' / 'Show me' use this instead of tap. clear_previous=false stacks up to 6; disappears after duration_ms (default 5000, max 15000).",
                properties = JSONObject()
                    .put("x", int("0-1000 normalized center x"))
                    .put("y", int("0-1000 normalized center y"))
                    .put("width", int("Optional. Pass ui_elements w as-is; diameter for circle/dot, length for underline"))
                    .put("height", int("Optional. Pass ui_elements h as-is for box/circle; band thickness for underline"))
                    .put("shape", str("circle (default), box, underline, dot"))
                    .put("label", str("Optional short label, e.g. \"Here!\""))
                    .put("duration_ms", int("How long it stays in ms. Default 5000, max 15000"))
                    .put("clear_previous", bool("true clears existing highlights first. Default false")),
                required = listOf("x", "y")
            )
        )

        list.put(
            func(
                name = "clear_highlights",
                description = "Clear all highlights and ink drawings on screen.",
            )
        )

        list.put(
            func(
                name = "remember_memory",
                description = "Permanently save user preferences, frequently used apps or important info to long-term memory when the user says 'Remember this'. One short line (e.g. \"Favorite map app: Google Maps\"). Never save passwords, card numbers or ID numbers.",
                properties = JSONObject()
                    .put("content", str("One line to remember, e.g. \"Favorite map app: Google Maps\"")),
                required = listOf("content")
            )
        )

        list.put(
            func(
                name = "forget_memory",
                description = "Delete long-term facts and recent task records matching query when the user says 'Forget that' or 'Delete that memory'.",
                properties = JSONObject()
                    .put("query", str("Keyword or sentence to find the memory to delete, e.g. \"map app\"")),
                required = listOf("query")
            )
        )

        list.put(
            func(
                name = "execute_actions",
                description = "Run up to 8 actions in order. Allowed action values: tap, tap_id, tap_text, input_text, swipe, press_back, press_home, scroll, wait, open_app, wait_for_text. Continues after input_text(submit=false). wait_for_text waits until the text shows. Pauses as paused_screen_changed (or send_uncertain) with remaining_steps when the screen changed before a tap/tap_id or a send is unverified; returns completed_steps, failed_step, failed_result, remaining_steps, plus the fresh screenshot and ui_elements.",
                properties = JSONObject()
                    .put("steps", actionStepsSchema("Ordered steps (max 8). Each step has action plus that action's arguments")),
                required = listOf("steps")
            )
        )

        return list
    }

    private fun buildKoreanFunctionDeclarations(): JSONArray {
        val list = JSONArray()

        // v1.2.7 (code 45): 도구 설명 다이어트 — 사용 규칙은 시스템 프롬프트가 담당하고, 선언은 "무엇을 하는 도구인지"만 짧게 적는다.
        list.put(
            func(
                name = "open_app",
                description = "설치된 앱을 엽니다. app_name(화면의 앱 이름) 또는 package_name 하나만 넘기세요. 정확히 일치하는 앱만 바로 열고, 비슷한 이름이 여럿이면 ambiguous=true와 candidates[app, package]를 돌려줍니다.",
                properties = JSONObject()
                    .put("app_name", str("앱 이름. 예: 카카오톡, 설정, 유튜브, 크롬"))
                    .put("package_name", str("안드로이드 패키지명. 예: com.kakao.talk, com.android.settings")),
                required = listOf("app_name")
            )
        )

        list.put(
            func(
                name = "tap",
                description = "0~1000 정규화 좌표 (x, y)를 탭합니다. 이미지·기기 픽셀(예: 1080, 2400)을 넣지 마세요. 이미지 픽셀을 안다면 x=round(픽셀x÷캡처가로×1000), y=round(픽셀y÷캡처세로×1000). 중앙은 (500, 500)입니다. tap_needs_confirm·stale_* 거부는 누르지 않은 것입니다. 빈 곳일 때만 force=true.",
                properties = JSONObject()
                    .put("x", int("0~1000 정규화 x 좌표 (0=왼쪽 끝, 1000=오른쪽 끝)"))
                    .put("y", int("0~1000 정규화 y 좌표 (0=위쪽 끝, 1000=아래쪽 끝)"))
                    .put("force", bool("선택. tap_needs_confirm을 무시하고 정말 빈 곳을 누를 때만 true(기본 false)")),
                required = listOf("x", "y")
            )
        )

        list.put(
            func(
                name = "tap_text",
                description = "text 또는 contentDescription이 일치·포함된 버튼·항목을 찾아 탭합니다. 클릭 가능한 노드/부모에 ACTION_CLICK을 먼저 시도하고 실패하면 중심 좌표 탭으로 폴백합니다. 여러 개면 index(0부터)로 고릅니다.",
                properties = JSONObject()
                    .put("text", str("화면에서 찾을 글자 또는 내용 설명"))
                    .put("index", int("일치 항목이 여러 개일 때 고르는 순번(기본 0)")),
                required = listOf("text")
            )
        )

        list.put(
            func(
                name = "tap_id",
                description = "최신 ui_elements의 Set-of-Mark 번호표(tap_id) 요소를 즉시 탭합니다. 도구 결과 스크린샷에 작은 번호 배지로 표시됩니다. 없는 번호이거나 만료된 id는 ok=false, executed_now=false입니다.",
                properties = JSONObject()
                    .put("id", int("최신 ui_elements의 tap_id 번호(1~20)")),
                required = listOf("id")
            )
        )

        list.put(
            func(
                name = "swipe",
                description = "0~1000 정규화 좌표로 (x1,y1)에서 (x2,y2)까지 스와이프합니다. 위로 밀면 아래로 스크롤됩니다. 직선 끌기 전용(그림·곡선은 draw_path/draw_shape). 시스템 제스처 안전 영역으로 자동 보정됩니다(x 140~860, y 240~760). allow_edge=true는 알림창처럼 가장자리에서 시작할 때만.",
                properties = JSONObject()
                    .put("x1", int("시작 x의 0~1000 정규화 좌표"))
                    .put("y1", int("시작 y의 0~1000 정규화 좌표"))
                    .put("x2", int("끝 x의 0~1000 정규화 좌표"))
                    .put("y2", int("끝 y의 0~1000 정규화 좌표"))
                    .put("duration_ms", int("스와이프 시간(밀리초). 기본 300"))
                    .put("allow_edge", bool("선택. 화면 가장자리에서 시작하는 제스처가 의도적일 때만 true. 기본 false")),
                required = listOf("x1", "y1", "x2", "y2")
            )
        )

        list.put(
            func(
                name = "scroll",
                description = "좌표 없이 화면을 한 번 스크롤합니다. direction: \"down\"=아래로 스크롤(손가락 아래→위, y 76%→24%), \"up\"=위로(24%→76%), \"left\"=손가락 오른쪽→왼쪽(x 86%→14%), \"right\"=왼쪽→오른쪽(x 14%→86%). 안전 밴드 안에서만 움직이므로 앱이 닫히지 않습니다.",
                properties = JSONObject()
                    .put("direction", str("스크롤 방향: \"down\" | \"up\" | \"left\" | \"right\""))
                    .put("duration_ms", int("스와이프 시간(밀리초). 기본 300")),
                required = listOf("direction")
            )
        )

        list.put(
            func(
                name = "draw_path",
                description = "어느 앱 위든 빛나는 잉크로 자유 곡선·대각선·닫힌 윤곽선을 그립니다(탭 없음). points=[x1,y1,x2,y2,...] 0~1000 또는 strokes=[\"x1,y1 x2,y2 ...\"]. closed/smooth. duration_ms=그려지는 시간(ms), 생략 시 자동.",
                properties = JSONObject()
                    .put("points", arr("NUMBER", "[x1,y1,x2,y2,...] 0~1000"))
                    .put("strokes", arr("STRING", "여러 획: \"x1,y1 x2,y2 ...\""))
                    .put("closed", bool("true면 닫힘. 기본 false"))
                    .put("smooth", bool("부드러운 곡선. 기본 false"))
                    .put("duration_ms", int("그려지는 시간(ms), 자동"))
                    .put("color", str("blue|cyan|amber|red|green|white"))
                    .put("width_dp", num("2~10dp, 기본 4"))
                    .put("ttl_ms", int("2000~30000, 기본 10000"))
                    .put("mode", str("overlay|touch (생략 시 자동)")),
            )
        )

        list.put(
            func(
                name = "draw_shape",
                description = "어느 앱 위든 빛나는 잉크로 도형을 그립니다(탭 없음): circle(기본), ellipse, square, rectangle, triangle, diamond, pentagon, hexagon, polygon, star, heart, arrow. x,y=중심(arrow는 꼬리), width·height 0~1000(생략 시 픽셀 정사각형/진원). arrow는 to_x,to_y 촉 또는 박스+rotation. duration_ms=그려지는 시간(ms).",
                properties = JSONObject()
                    .put("shape", str("circle|ellipse|square|rectangle|triangle|diamond|pentagon|hexagon|polygon|star|heart|arrow"))
                    .put("x", num("0~1000 중심 x (arrow 꼬리)"))
                    .put("y", num("0~1000 중심 y (arrow 꼬리)"))
                    .put("width", num("박스 가로 0~1000, 기본 400"))
                    .put("height", num("박스 세로 0~1000, 선택"))
                    .put("rotation", num("시계 방향 각도, 기본 0"))
                    .put("sides", int("polygon 3~12, 기본 6"))
                    .put("spikes", int("star 3~12, 기본 5"))
                    .put("inner_ratio", num("star 0.15~0.95, 기본 0.4"))
                    .put("to_x", num("arrow 촉 x 0~1000"))
                    .put("to_y", num("arrow 촉 y 0~1000"))
                    .put("duration_ms", int("그려지는 시간(ms), 자동"))
                    .put("color", str("blue|cyan|amber|red|green|white"))
                    .put("width_dp", num("2~10dp, 기본 4"))
                    .put("ttl_ms", int("2000~30000, 기본 10000"))
                    .put("mode", str("overlay|touch (생략 시 자동)")),
                required = listOf("shape", "x", "y")
            )
        )

        list.put(
            func(
                name = "input_text",
                description = "포커스된 입력창 글자를 text로 덮어씁니다(tap으로 먼저 포커스). submit=false(기본)는 입력만(status=typed_not_sent, action_buttons) — 보내려면 action_buttons의 보내기/전송/Send 버튼을 누르세요. submit=true는 전송 버튼→IME 엔터→제출을 누르고 입력창 소거+화면 변화+오류 없음이면 sent_verified=true, 아니면 send_uncertain.",
                properties = JSONObject()
                    .put("text", str("입력창에 넣을 글자"))
                    .put("submit", bool("true면 입력 후 전송/검색 버튼·엔터를 누르고 입력창이 비었는지 검증. 기본 false = 입력만 됨")),
                required = listOf("text")
            )
        )

        list.put(
            func(
                name = "wait",
                description = "화면 로딩·전환을 기다렸다가 최신 화면을 다시 받습니다. (100~5000ms, 기본 800)",
                properties = JSONObject()
                    .put("duration_ms", int("기다릴 시간(밀리초). 100~5000, 기본 800")),
            )
        )

        list.put(
            func(
                name = "press_back",
                description = "뒤로 가기 버튼을 누릅니다.",
            )
        )

        list.put(
            func(
                name = "press_home",
                description = "홈(바탕화면)으로 이동합니다.",
            )
        )

        list.put(
            func(
                name = "get_ui_tree",
                description = "현재 화면의 UI 노드(text, description, hint, focused, selected, checked, state, clickable, editable, bounds, center, centerNorm)를 JSON으로 읽습니다. centerNorm [x, y]은 0~1000 정규화 좌표로 tap(x, y)에 그대로 넣을 수 있습니다. editable=true 노드의 text는 입력창 초안입니다.",
                properties = JSONObject()
                    .put("max_nodes", int("최대 노드 수. 기본 100")),
            )
        )

        list.put(
            func(
                name = "get_screen_elements",
                description = "현재 화면의 버튼·입력창·항목 최대 30개(text·desc·type·clickable·editable·res_id·icon_hint·neighbor_label, center [x,y], w·h, rect). 입력창→전송→버튼→글자 순. type=\"input\"은 초안, type=\"text\"는 표시 글자.",
                properties = JSONObject()
                    .put("max_elements", int("가져올 최대 요소 수(5~40, 기본 30)")),
            )
        )

        list.put(
            func(
                name = "highlight_screen",
                description = "누르지 않고 버튼·위치·항목을 빛나는 도형으로 표시합니다. shape: circle(기본), box, underline, dot + label. x,y는 중심, width·height는 0~1000(ui_elements center·w·h 그대로). '어디 있어?/표시해 줘'엔 tap 대신 이 도구. clear_previous=false면 최대 6개, duration_ms 뒤 사라짐(기본 5000, 최대 15000).",
                properties = JSONObject()
                    .put("x", int("표시할 위치의 0~1000 정규화 중심 x 좌표"))
                    .put("y", int("표시할 위치의 0~1000 정규화 중심 y 좌표"))
                    .put("width", int("선택. ui_elements를 표시할 때는 그 요소의 w를 그대로. 원·점은 지름, 밑줄은 길이"))
                    .put("height", int("선택. box·circle은 그 요소의 h를 그대로. underline은 밴드 두께(보통 생략)"))
                    .put("shape", str("표시 모양: circle(기본), box, underline, dot"))
                    .put("label", str("선택. 짧은 안내 문구. 예: \"여기!\""))
                    .put("duration_ms", int("표시 유지 시간(ms). 기본 5000, 최대 15000"))
                    .put("clear_previous", bool("true면 기존 표시를 지우고 새로 표시. 기본 false")),
                required = listOf("x", "y")
            )
        )

        list.put(
            func(
                name = "clear_highlights",
                description = "화면의 모든 하이라이트와 그린 그림(잉크)을 지웁니다.",
            )
        )

        list.put(
            func(
                name = "remember_memory",
                description = "'이거 기억해 둬' 같은 요청이나 취향·자주 쓰는 앱·중요 정보를 장기 기억에 영구 저장합니다. 짧은 한 줄로 정리하세요. 비밀번호·카드번호·주민번호는 절대 저장하지 마세요.",
                properties = JSONObject()
                    .put("content", str("기억할 내용 한 줄. 예: \"자주 쓰는 지도 앱: 네이버지도\"")),
                required = listOf("content")
            )
        )

        list.put(
            func(
                name = "forget_memory",
                description = "'그거 잊어', '기억 지워'라고 하면 query와 일치하는 장기 기억과 최근 작업 기록을 삭제합니다.",
                properties = JSONObject()
                    .put("query", str("지울 기억에서 찾을 키워드나 문장. 예: \"지도 앱\"")),
                required = listOf("query")
            )
        )

        list.put(
            func(
                name = "execute_actions",
                description = "최대 8개 동작을 순서대로 실행. action: tap, tap_id, tap_text, input_text, swipe, press_back, press_home, scroll, wait, open_app, wait_for_text. 화면이 바뀌면 tap/tap_id 앞에서 paused_screen_changed·remaining_steps로 멈추고 completed_steps·failed_step·스크린샷·ui_elements를 돌려줍니다.",
                properties = JSONObject()
                    .put("steps", actionStepsSchema("순서대로 실행할 스텝(최대 8개). 각 스텝은 action과 그 동작의 인자")),
                required = listOf("steps")
            )
        )

        return list
    }
}
