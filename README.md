# Sky Agent

[![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)](#)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.0-7F52FF?logo=kotlin&logoColor=white)](#)
[![Gemini Live API](https://img.shields.io/badge/Gemini%20Live%20API-BidiGenerateContent-4285F4?logo=google&logoColor=white)](#)
[![On-Device LLM](https://img.shields.io/badge/On--Device%20LLM-MediaPipe%20GenAI-00897B)](#)
[![Release](https://img.shields.io/github/v/release/mngghhhjgbgh/sky-agent-android?label=release)](https://github.com/mngghhhjgbgh/sky-agent-android/releases)

**English** | [한국어](#한국어)

A voice-controlled Android AI agent that watches your screen and gets things done.

Sky Agent sees your screen, listens to you in real time, and taps, types and scrolls for you through Android's Accessibility Service — powered by the Gemini Live API or a local LLM running entirely on your phone.

## Why Sky Agent?

- **It acts while you're still talking.** Say "카메라 틀어서 사진 한 장 찍고 인스타로 보내줘" and the camera opens the moment "카메라 틀어서" is recognized — no waiting for the sentence to end.
- **It finishes the job.** Multi-step requests (open app → search → pick → save) are carried out step by step against the live screen.
- **Cloud or fully local.** Gemini Live for full-duplex voice + screen streaming, or an on-device model with no API key and no internet.
- **It stays out of your way.** Touch-through overlays, no "phone call" mode, and speaker sound is kept out of the microphone.
- **It shows you where.** Ask "어디 있어?" and Sky highlights the button on your screen instead of tapping it.

## Features

- **Real-time voice** — Gemini Live (`BidiGenerateContent` WebSocket) with barge-in, or Android `SpeechRecognizer` + Korean `TextToSpeech` in local mode.
- **Speculative early execution** — partial transcription (Gemini `inputTranscription` / `SpeechRecognizer.onPartialResults`) is parsed as you speak; finished clauses like "카메라 틀어서", "인스타 열어", "뒤로 가", "위로 올려", "검색창 눌러", "사진 찍어" run immediately, and the result is passed to the model so it only continues the remaining steps.
- **Live screen awareness** — 1 FPS screen frames streamed to Gemini plus Accessibility UI elements with 0–1000 normalized coordinates.
- **Phone control** — `open_app`, `tap`, `tap_text`, `swipe`, `input_text`, `press_back`, `press_home`, `get_ui_tree`, `get_screen_elements`, `highlight_screen`, `clear_highlights`, `wait`.
- **On-device LLM** — MediaPipe LLM Inference (`tasks-genai 0.10.35`) with `.task` / `.litertlm` models, a built-in model downloader and CPU/GPU backends.
- **Overlays** — fluid edge glow, cursor, subtitles, bottom AI badge and glowing highlights, created as trusted `TYPE_ACCESSIBILITY_OVERLAY` windows so touches always pass through.
- **Echo-safe audio** — hardware `AcousticEchoCanceler` + `NoiseSuppressor`, a software echo gate while the AI speaks (400 ms tail) and a 400 ms TTS cooldown before listening.

## Quick Start

1. **Install** — download the latest `SkyAgent-v<version>-debug.apk` from [Releases](../../releases) and open it.
2. **Grant the 4 permissions** — on first launch the app walks you through: microphone + notifications, *Display over other apps*, and the *Sky Agent 화면 제어* Accessibility Service.
3. **Choose a brain**
   - **Gemini Live (API)** — paste a Gemini API key and pick a model (`gemini-live-1` is recommended).
   - **로컬 LLM (온디바이스)** — open the **로컬 모델** tab, download a model (Qwen2.5 0.5B `.task` is recommended to start), tap **사용하기**, and choose CPU or GPU.
4. Tap **시작하기** and accept the screen-sharing dialog. Switch to any app and just talk.

> Tip: wired or Bluetooth earphones give the cleanest speech recognition.

## Architecture

```
┌─────────────────────── Android phone ───────────────────────┐
│  MediaProjection (screen, 1 FPS JPEG) ─┐                    │
│  Microphone (16 kHz PCM, AEC + NS)  ───┤                    │
│                                        ▼                    │
│   Gemini Live API  ◄─ WebSocket ─►  SkyForegroundService    │
│   (or) Local LLM   ◄─ MediaPipe ──►   ├─ Speculative runner │
│                                        ├─ ToolExecutor       │
│  Voice + Tool calls ◄─────────────────┘        │            │
│                                                ▼            │
│   AudioPlayer / TTS   SkyAccessibilityService (tap, swipe,  │
│   Overlays (edge glow, cursor, subtitles, highlights)       │
└─────────────────────────────────────────────────────────────┘
```

## On-Device Models

| Model | Format | Size |
|---|---|---|
| Qwen2.5 0.5B Instruct (Q8) — recommended | `.task` | ~521 MB |
| LFM2.5 350M (INT4) | `.litertlm` | ~237 MB |
| Qwen3 0.6B (INT4, no-think) | `.litertlm` | ~331 MB |
| SmolLM2 360M Instruct | `.litertlm` | ~356 MB |
| LFM2.5 1.2B Instruct (INT4) | `.litertlm` | ~702 MB |
| Qwen2.5 1.5B Instruct (Q8) | `.task` | ~1.49 GB |

Downloads resume over HTTP `Range`, and you can also add a custom URL or import a local file from the **로컬 모델** tab.

## Permissions & Privacy

Sky Agent needs **microphone** (voice), **notifications** (foreground service), **Display over other apps** (overlays), **Accessibility** (taps and gestures) and **screen sharing** (1 FPS capture).

In Gemini mode, only screen frames and microphone audio are sent to the Gemini Live API. In local mode nothing leaves your phone. No analytics, no accounts, no tracking.

## Build from Source

```bash
git clone https://github.com/mngghhhjgbgh/sky-agent-android.git
cd sky-agent-android
./gradlew assembleDebug
```

Requires JDK 17 and Android SDK 34. CI builds the APK on every push with GitHub Actions. Debug builds are signed with the fixed key `app/skyagent-debug.p12` (alias `skyagent`), so new builds install over older ones.

## License

Personal project — released for learning and personal use. Use at your own risk.

---

<a id="한국어" name="한국어"></a>

# Sky Agent

[![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)](#)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.0-7F52FF?logo=kotlin&logoColor=white)](#)
[![Gemini Live API](https://img.shields.io/badge/Gemini%20Live%20API-BidiGenerateContent-4285F4?logo=google&logoColor=white)](#)
[![On-Device LLM](https://img.shields.io/badge/On--Device%20LLM-MediaPipe%20GenAI-00897B)](#)
[![Release](https://img.shields.io/github/v/release/mngghhhjgbgh/sky-agent-android?label=release)](https://github.com/mngghhhjgbgh/sky-agent-android/releases)

**한국어** | [English](#sky-agent)

말로 시키면 화면을 보고 직접 조작해 주는 안드로이드 AI 에이전트.

Sky Agent는 폰 화면을 보면서 실시간으로 말을 듣고, 접근성 서비스를 통해 탭·입력·스크롤을 대신해 줍니다. Gemini Live API로 동작하거나, API 키 없이 폰 안에서 도는 로컬 LLM으로 동작합니다.

## 왜 Sky Agent인가요?

- **말이 끝나기 전에 먼저 움직입니다.** "카메라 틀어서 사진 한 장 찍고 인스타로 보내줘"라고 하면 "카메라 틀어서"가 인식되는 순간 카메라가 바로 열립니다.
- **끝까지 해냅니다.** 앱 열기 → 검색 → 선택 → 저장 같은 여러 단계 요청을 현재 화면을 보며 이어서 실행합니다.
- **클라우드든, 완전 로컬이든.** Gemini Live의 양방향 음성·화면 스트리밍을 쓰거나, API 키·인터넷 없이 폰 안의 모델로 돌릴 수 있습니다.
- **사용자를 방해하지 않습니다.** 터치는 항상 통과되고, 통화 모드도 없으며, 스피커 소리가 마이크로 되돌아가지 않게 막습니다.
- **어디 있는지 보여 줍니다.** "어디 있어?"라고 물으면 누르지 않고 화면에 빛나는 표시로 알려 줍니다.

## 주요 기능

- **실시간 음성** — Gemini Live(`BidiGenerateContent` WebSocket)와 끼어들기(바지인), 로컬 모드에서는 Android `SpeechRecognizer` + 한국어 `TextToSpeech`.
- **말 끝나기 전 선제 실행** — 말하는 도중의 부분 인식(Gemini `inputTranscription` / `SpeechRecognizer.onPartialResults`)에서 "카메라 틀어서", "인스타 열어", "뒤로 가", "위로 올려", "검색창 눌러", "사진 찍어" 같은 절이 완성되면 즉시 실행하고, 결과를 모델에 전달해 남은 단계만 잇게 합니다.
- **실시간 화면 인식** — 1 FPS 화면 프레임을 Gemini로 전송하고, 접근성 UI 요소의 0~1000 정규화 좌표를 함께 사용합니다.
- **폰 제어** — `open_app`, `tap`, `tap_text`, `swipe`, `input_text`, `press_back`, `press_home`, `get_ui_tree`, `get_screen_elements`, `highlight_screen`, `clear_highlights`, `wait`.
- **온디바이스 LLM** — MediaPipe LLM Inference(`tasks-genai 0.10.35`)로 `.task` / `.litertlm` 모델을 실행하고, 내장 모델 다운로더와 CPU/GPU 백엔드를 제공합니다.
- **오버레이** — 엣지 글로우, 커서, 자막, 하단 AI 배지, 빛나는 하이라이트. 모두 신뢰 창(`TYPE_ACCESSIBILITY_OVERLAY`)이라 터치를 막지 않습니다.
- **에코 차단 오디오** — 하드웨어 `AcousticEchoCanceler` + `NoiseSuppressor`, AI 발화 중·종료 후 400 ms 소프트웨어 에코 게이트, TTS 종료 후 400 ms 쿨다운.

## 빠른 시작

1. **설치** — [Releases](../../releases)에서 최신 `SkyAgent-v<버전>-debug.apk`를 내려받아 엽니다.
2. **권한 4종 허용** — 처음 실행하면 마이크·알림 → *다른 앱 위에 표시* → *Sky Agent 화면 제어* 접근성 서비스 순서로 안내합니다.
3. **두뇌 고르기**
   - **Gemini Live (API)** — Gemini API 키를 붙여넣고 모델을 고릅니다(`gemini-live-1` 권장).
   - **로컬 LLM (온디바이스)** — **로컬 모델** 탭에서 모델을 내려받고(Qwen2.5 0.5B `.task` 권장) **사용하기**를 누른 뒤 CPU/GPU를 고릅니다.
4. **시작하기**를 누르고 화면 공유 동의 팝업에서 허용한 뒤, 다른 앱으로 가서 말로 시키면 됩니다.

> 팁: 유선 또는 블루투스 이어폰을 쓰면 음성 인식이 더 깨끗합니다.

## 구조

```
┌─────────────────────── 안드로이드 폰 ───────────────────────┐
│  MediaProjection (화면, 1 FPS JPEG) ──┐                    │
│  마이크 (16 kHz PCM, AEC + NS)      ───┤                    │
│                                        ▼                    │
│   Gemini Live API  ◄─ WebSocket ─►  SkyForegroundService    │
│   (또는) 로컬 LLM  ◄─ MediaPipe ──►   ├─ 선제 실행 엔진    │
│                                        ├─ ToolExecutor       │
│  음성 + 도구 호출 ◄────────────────────┘        │            │
│                                                ▼            │
│   AudioPlayer / TTS   SkyAccessibilityService (탭·스와이프) │
│   오버레이 (엣지 글로우, 커서, 자막, 하이라이트)            │
└─────────────────────────────────────────────────────────────┘
```

## 온디바이스 모델

| 모델 | 형식 | 용량 |
|---|---|---|
| Qwen2.5 0.5B Instruct (Q8) — 권장 | `.task` | 약 521 MB |
| LFM2.5 350M (INT4) | `.litertlm` | 약 237 MB |
| Qwen3 0.6B (INT4, no-think) | `.litertlm` | 약 331 MB |
| SmolLM2 360M Instruct | `.litertlm` | 약 356 MB |
| LFM2.5 1.2B Instruct (INT4) | `.litertlm` | 약 702 MB |
| Qwen2.5 1.5B Instruct (Q8) | `.task` | 약 1.49 GB |

다운로드는 HTTP `Range`로 이어받기를 지원하며, **로컬 모델** 탭에서 직접 URL을 추가하거나 로컬 파일을 가져올 수도 있습니다.

## 권한 및 개인정보

Sky Agent는 **마이크**(음성), **알림**(포그라운드 서비스), **다른 앱 위에 표시**(오버레이), **접근성**(탭·제스처), **화면 공유**(1 FPS 캡처) 권한이 필요합니다.

Gemini 모드에서는 화면 프레임과 마이크 오디오만 Gemini Live API로 전송됩니다. 로컬 모드에서는 아무것도 기기 밖으로 나가지 않습니다. 분석 도구·계정·추적은 없습니다.

## 소스에서 빌드

```bash
git clone https://github.com/mngghhhjgbgh/sky-agent-android.git
cd sky-agent-android
./gradlew assembleDebug
```

JDK 17과 Android SDK 34가 필요합니다. GitHub Actions에서 푸시할 때마다 APK를 빌드합니다. 디버그 빌드는 고정 키 `app/skyagent-debug.p12`(별칭 `skyagent`)로 서명되어 이전 버전 위에 덮어쓰기 설치가 됩니다.

## 라이선스

개인 프로젝트입니다 — 학습 및 개인 사용 목적으로 공개합니다. 사용에 따른 책임은 사용자에게 있습니다.
