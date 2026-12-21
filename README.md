# Sky Agent

[![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)](#)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.4-7F52FF?logo=kotlin&logoColor=white)](#)
[![Gemini Live API](https://img.shields.io/badge/Gemini%20Live%20API-BidiGenerateContent-4285F4?logo=google&logoColor=white)](#)
[![On-Device LLM](https://img.shields.io/badge/On--Device%20LLM-LiteRT--LM-00897B)](#)
[![Release](https://img.shields.io/github/v/release/mngghhhjgbgh/sky-agent-android?label=release)](https://github.com/mngghhhjgbgh/sky-agent-android/releases)

**English** | [한국어](#한국어)

A voice-controlled Android AI agent that watches your screen and gets things done.

Sky Agent sees your screen, listens to you in real time, and taps, types and scrolls for you through Android's Accessibility Service — powered by the Gemini Live API or a local LLM running entirely on your phone.

## Why Sky Agent?

- **Just call its name.** Like Bixby or Siri, say your wake word (default **"스카이"**, changeable to anything else in Settings) and Sky starts right away — no need to open the app or tap anything.
- **It finishes the job.** Multi-step requests (open app → search → pick → save) are carried out step by step against the live screen — quickly: tools run back-to-back with minimal waiting and the lowest-latency thinking mode, and the fresh screen is sent the moment an action lands.
- **Cloud or fully local.** Gemini Live for real-time voice and screen streaming, or an on-device model with no API key and no internet.
- **It stays out of your way.** Touch-through overlays, no phone-call mode.
- **It shows you where.** Ask "Where is it?" and Sky highlights the button on your screen instead of tapping it.

## Features

- **Real-time voice** — talk naturally and interrupt anytime with Gemini Live. In local mode, voice input uses Android speech recognition and answers are shown as text only (subtitles + notification/status) — no TTS.
- **Wake word** — open the ⚙ settings button at the top right, type the name you want to call Sky (for example `스카이`, `구름아` — several names separated by commas are allowed, and particles like 야/아/이/님 are matched automatically), and turn on *이름 부르면 바로 시작*. A lightweight background service listens quietly; say the name and Sky opens the screen-sharing consent dialog right away (if a phone blocks background launches, a high-priority notification opens it instead). Allow it and Sky starts immediately with screen capture + voice/local LLM — whatever you say right after the name is sent as your first command. If you cancel, it returns to waiting automatically.
- **Persistent memory** — Sky remembers what you asked it to do (last 30 tasks) and the facts you tell it to keep (up to 40 long-term memories) in a local JSON file. Recent tasks and preferences are loaded into the conversation automatically on every new session, the AI can save or forget things itself (`remember_memory` / `forget_memory`), and you can manage everything from **⚙ → 저장된 기억 보기** (add, delete one by one, or clear all).
- **Smooth tab transitions** — the **에이전트 | 로컬 모델** tabs slide and cross-fade smoothly when you switch.
- **Live screen awareness** — Sky reads what's on your screen in real time through the Accessibility Service.
- **Phone control** — open apps, tap, type, scroll, swipe, and navigate back or home in any app.
- **On-device LLM (LiteRT-LM 0.21.0)** — runs Google Gemma models in `.litertlm` format on the official LiteRT-LM engine (`litertlm-android:0.21.0`), with a built-in model downloader, live loading status, header `min_runtime_version` checking before load (blocks a model that needs a newer runtime instead of crashing), CPU (default) / GPU backends with automatic CPU fallback, load breadcrumb + `getHistoricalProcessExitReasons()` native-crash diagnostics shown in **최근 오류**, and one-tap model deletion.
- **Local mode that actually gets things done (v1.1.6)** — one persistent LiteRT-LM `Conversation` per session keeps the system prompt, tool declarations, earlier turns and the KV cache (4,096-token context, with automatic fallback to 2,048/1,024 and automatic compaction when context fills); thinking tokens are disabled and `<|channel>thought…<channel|>` markup, special tokens and code fences are stripped; Gemma 4 gets **native tool calling** (`@ToolSet`/`@Tool`/`@ToolParam` → `tool()` with automatic tool calling: `open_app`, `tap_text`, `tap`, `input_text`, `swipe`, `back`, `home`, `wait`, `highlight_screen`, `remember_memory`, `forget_memory`), runs up to 8 steps with the fresh `ui_elements` screen list returned after every action, and can see the screen — a 512 px PNG capture is attached to the first message of each request for multimodal models (text-only models stay text-only); models without native tool calling (Gemma 3 1B) use a compact JSON prompt with a tolerant parser (JSON in code fences, bare keys, single quotes, Gemma call syntax, call expressions, keywords). Answers appear as subtitles kept 4–8 s by length and as `답변 · …` in the status card/notification, and the next voice or chat input is accepted right away.
- **Local voice that recovers** — local mode explicitly targets the best available `RecognitionService` (system default → Google TTS → Google app → Android System Intelligence → third-party → Samsung trampoline), rotates to the next candidate on `ERROR_CLIENT` / `ERROR_AUDIO` / `ERROR_LANGUAGE_*`, shows the connected service and last error code, retries after permission errors instead of stopping, synchronizes the voice-activity probe before listening, and re-creates the recognizer after each turn so every sentence is recognized.
- **Slow-network resilience** — the app streams a JPEG frame only when the screen actually changed (at least one heartbeat frame every 5 s, and always right after a tool runs), detects WebSocket queue back-pressure or send failures and automatically drops to a savings profile (**540 px · JPEG quality 45 · 2.2 s interval**), then returns to the normal profile when the link recovers. The ⚙ settings dialog has a **느린 인터넷 절약 모드** toggle to stay in low-bandwidth mode; OkHttp uses generous timeouts (25 s connect, 20 s ping) and reconnects automatically with a short backoff and an on-screen notice.
- **Overlays** — edge glow, cursor, subtitles, bottom AI badge and glowing highlights that never block your touch.

## Quick Start

1. **Install** — download the latest `SkyAgent-v<version>-debug.apk` from [Releases](../../releases) and open it.
2. **Grant the 4 permissions** — on first launch the app walks you through: microphone + notifications, *Display over other apps*, and the *Sky Agent 화면 제어* Accessibility Service.
3. **Choose a brain**
   - **Gemini Live (API)** — paste a Gemini API key and pick a model (`gemini-live-1` is recommended).
   - **로컬 LLM (온디바이스)** — open the **로컬 모델** tab, download a Gemma `.litertlm` model (**Gemma 4 E2B IT** is the recommended multimodal model; **Gemma 3 1B IT INT4** is the lightest), tap **사용하기**, and choose CPU or GPU.
4. Tap **시작하기** and accept the screen-sharing dialog. Switch to any app and just talk.
5. *(Optional)* **Wake word** — tap the ⚙ button at the top right, enter a name to call Sky, and enable *이름 부르면 바로 시작*.

> Tip: wired or Bluetooth earphones give the cleanest speech recognition.

## Architecture

```
┌─────────────────────── Android phone ───────────────────────┐
│  MediaProjection (screen, 1 FPS JPEG) ─┐                    │
│  Microphone (16 kHz PCM)            ───┤                    │
│                                        ▼                    │
│   Gemini Live API  ◄─ WebSocket ─►  SkyForegroundService    │
│   (or) Local LLM   ◄─ LiteRT-LM ──►   ├─ ToolExecutor       │
│                                        └─ Overlays           │
│  Voice + Tool calls ◄─────────────────┘        │            │
│                                                ▼            │
│   AudioPlayer         SkyAccessibilityService (tap, swipe,  │
│   Overlays (edge glow, cursor, subtitles, highlights)       │
└─────────────────────────────────────────────────────────────┘
```

## On-Device Models

| Model | Format | Size | Min LiteRT-LM runtime |
|---|---|---|---|
| Gemma 4 E2B IT — recommended | `.litertlm` | ~2.31 GB | 0.20.0 |
| Gemma 4 E4B IT | `.litertlm` | ~3.25 GB | 0.20.0 |
| Gemma 3 1B IT INT4 | `.litertlm` | ~557 MB | (none) |

All three are public, non-gated Google Gemma models verified with HTTP 206 and exact `Content-Range` sizes (2026-12-21). The old `.task` model (Gemma 3 270M) was removed because LiteRT-LM cannot open `.task` files. Downloads resume over HTTP `Range`, and you can import a local `.litertlm` file from the **로컬 모델** tab. Before loading, Sky reads the file's `min_runtime_version` header field and blocks models that require a newer runtime than the bundled 0.21.0.

## Permissions & Privacy

Sky Agent needs **microphone** (voice), **notifications** (foreground service), **Display over other apps** (overlays), **Accessibility** (taps and gestures) and **screen sharing** (1 FPS capture).

In Gemini mode, only screen frames and microphone audio are sent to the Gemini Live API. In local mode nothing leaves your phone. No analytics, no accounts, no tracking.

## Build from Source

```bash
git clone https://github.com/mngghhhjgbgh/sky-agent-android.git
cd sky-agent-android
./gradlew assembleDebug
```

Requires JDK 17 and Android SDK 35 (Kotlin 2.4.0, AGP 8.13.2, Gradle 8.13, R8 8.13.25 for Java 25 bytecode in LiteRT-LM). CI builds the APK on every push with GitHub Actions. Debug builds are signed with the fixed key `app/skyagent-debug.p12` (alias `skyagent`), so new builds install over older ones.

## License

Personal project — released for learning and personal use. Use at your own risk.

---

<a id="한국어" name="한국어"></a>

# Sky Agent

[![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)](#)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.4-7F52FF?logo=kotlin&logoColor=white)](#)
[![Gemini Live API](https://img.shields.io/badge/Gemini%20Live%20API-BidiGenerateContent-4285F4?logo=google&logoColor=white)](#)
[![On-Device LLM](https://img.shields.io/badge/On--Device%20LLM-LiteRT--LM-00897B)](#)
[![Release](https://img.shields.io/github/v/release/mngghhhjgbgh/sky-agent-android?label=release)](https://github.com/mngghhhjgbgh/sky-agent-android/releases)

**한국어** | [English](#sky-agent)

말로 시키면 화면을 보고 직접 조작해 주는 안드로이드 AI 에이전트.

Sky Agent는 폰 화면을 보면서 실시간으로 말을 듣고, 접근성 서비스를 통해 탭·입력·스크롤을 대신해 줍니다. Gemini Live API로 동작하거나, API 키 없이 폰 안에서 도는 로컬 LLM으로 동작합니다.

## 왜 Sky Agent인가요?

- **이름만 부르면 바로 시작합니다.** 빅스비·시리처럼 호출 이름(기본 **"스카이"**, 설정에서 `구름아`·`자비스` 등으로 변경 가능)을 부르면 앱을 열거나 누를 필요 없이 바로 에이전트가 시작됩니다.
- **끝까지 해냅니다.** 앱 열기 → 검색 → 선택 → 저장 같은 여러 단계 요청을 현재 화면을 보며 이어서 실행합니다.
- **클라우드든, 완전 로컬이든.** Gemini Live의 양방향 음성·화면 스트리밍을 쓰거나, API 키·인터넷 없이 폰 안의 모델로 돌릴 수 있습니다.
- **사용자를 방해하지 않습니다.** 터치는 항상 통과되고, 통화 모드도 없습니다.
- **어디 있는지 보여 줍니다.** "어디 있어?"라고 물으면 누르지 않고 화면에 빛나는 표시로 알려 줍니다.

## 주요 기능

- **실시간 음성** — Gemini Live로 자연스럽게 대화하고 언제든 끼어들 수 있습니다. 로컬 모드에서는 Android 음성 인식으로 말하고 답은 **글(자막·알림·상태)로만** 보여 줍니다(TTS 없음). 음성 인식이 연결되지 않으면 채팅·알림 입력으로 바로 이어집니다.
- **호출 이름(웨이크 워드)** — 상단 오른쪽 ⚙ 설정에서 호출 이름(기본 `스카이`, `구름아`처럼 쉼표로 여러 개, 야·아·이·님 조사 자동 매칭)을 정하고 *이름 부르면 바로 시작*을 켜면, 경량 백그라운드 서비스가 조용히 듣고 있다가 이름을 부를 때 화면 공유 동의 창을 바로 띄웁니다(백그라운드 실행이 막힌 기기에서는 고우선순위 알림으로 대신 띄움). 동의를 누르면 즉시 화면 공유 + 음성/로컬 LLM 풀 기능으로 시작되고, 이름 뒤에 이어 말한 내용은 첫 명령으로 전달됩니다. 취소하면 자동으로 다시 대기합니다.
- **영구 메모리** — 시킨 일(최근 30건)과 사용자의 취향·중요 정보(장기 기억 최대 40건)를 폰 안 JSON 파일에 저장해, 앱을 껐다 켜도 새 세션에서 자동으로 기억합니다. AI가 대화 중 직접 저장·삭제(`remember_memory` / `forget_memory`)할 수 있고, ⚙ 설정 → **저장된 기억 보기**에서 직접 추가·개별 삭제·전체 비우기를 할 수 있어요.
- **부드러운 탭 전환** — **에이전트 | 로컬 모델** 탭을 바꿀 때 선택 표시가 미끄러지고 본문이 슬라이드·페이드로 자연스럽게 전환됩니다.
- **실시간 화면 인식** — 접근성 서비스로 화면 내용을 실시간으로 읽습니다.
- **폰 제어** — 어떤 앱에서든 앱 열기, 탭, 입력, 스크롤, 스와이프, 뒤로 가기·홈 이동을 해냅니다. 동작이 끝나면 바로 다음 화면을 전달해 연속 동작이 지체 없이 이어집니다.
- **온디바이스 LLM (LiteRT-LM 0.21.0)** — 공식 LiteRT-LM 엔진(`litertlm-android:0.21.0`)으로 Google Gemma `.litertlm` 모델을 실행합니다. 내장 모델 다운로더, 로딩 진행 상태 표시, 로드 전 `.litertlm` 헤더의 `min_runtime_version` 검사(내장 0.21.0보다 높으면 크래시 전에 차단·안내), CPU(기본)/GPU 백엔드와 CPU 자동 폴백, 로드 breadcrumb + `getHistoricalProcessExitReasons()` 기반 네이티브 크래시 진단(**최근 오류** 카드 표시), 모델 삭제를 지원합니다.
- **로컬 모드 대폭 개선 (v1.1.6)** — 세션 동안 하나의 LiteRT-LM `Conversation`을 유지해 시스템 프롬프트·도구 선언·이전 대화·KV 캐시를 살리고(컨텍스트 **4,096토큰**, 초기화 실패 시 2,048→1,024 자동 하향, 문맥이 차면 자동 압축), 추론(thinking) 토큰을 끄고 `<|channel>thought…<channel|>`·특수 토큰·코드 펜스를 자막에서 걷어 냅니다. Gemma 4는 **네이티브 도구 호출**(`@ToolSet`/`@Tool`/`@ToolParam` → `tool()` + automaticToolCalling: `open_app`, `tap_text`, `tap`, `input_text`, `swipe`, `back`, `home`, `wait`, `highlight_screen`, `remember_memory`, `forget_memory`)로 최대 8단계까지 이어 가고, 도구가 실행될 때마다 **최신 `ui_elements` 화면 목록**을 결과에 붙여 모델에 돌려줍니다. 멀티모달 모델(Gemma 4)에는 요청 첫 메시지에 **512px 화면 캡처(PNG)**를 함께 넘겨 실제 화면을 보고 판단하게 하며(텍스트 전용 모델은 이미지 없이 동작), 네이티브 도구 호출이 없는 모델(Gemma 3 1B)은 간결한 JSON 프롬프트와 관대한 파서(코드블록 JSON, 따옴표 없는 키, 작은따옴표, Gemma 호출 형식, 함수식, 키워드)로 동작합니다. 답변은 글자 수에 비례해 4~8초 유지되는 자막과 상태/알림의 `답변 · …` 글로만 보여 주고, 답이 뜨자마자 다음 음성·채팅 입력을 받습니다.
- **로컬 음성 인식 자동 폴백** — 로컬 모드에서 사용 가능한 `RecognitionService`를 우선순위(시스템 기본 → Google TTS → Google 앱 → Android System Intelligence → 제3자 → 삼성 트램폴린)로 열거해 명시 지정하고, `ERROR_CLIENT`·`ERROR_AUDIO`·`ERROR_LANGUAGE_*`가 나오면 같은 후보를 반복하지 않고 다음 후보로 자동 전환합니다. `ERROR_INSUFFICIENT_PERMISSIONS(9)`는 재시도로 이어지고, 현재 인식 서비스명과 마지막 오류 코드를 화면에 표시하며, `VoiceActivityProbe`를 동기화 해제한 뒤 280ms 여유를 두고 듣고, 결과를 받은 뒤에는 인식기를 재생성해 매 문장을 인식합니다.
- **느린 인터넷 대응** — 화면이 거의 바뀌지 않으면 프레임 전송을 건너뛰고(최소 5초마다 heartbeat, 도구 실행 직후에는 즉시 전송), WebSocket 전송 큐 적체나 전송 실패를 감지하면 자동으로 절약 모드(**540px · JPEG 품질 45 · 2.2초 간격**)로 낮추었다가 회선이 회복되면 원래 화질로 돌아갑니다. ⚙ 설정 창의 **느린 인터넷 절약 모드** 토글을 켜면 항상 저대역폭으로 보냅니다. OkHttp 타임아웃도 넉넉하게(연결 25초 · ping 20초) 조정하고, 일시 단절 시 짧은 백오프로 자동 재연결하며 자막으로 안내합니다.
- **오버레이** — 엣지 글로우, 커서, 자막, 하단 AI 배지, 빛나는 하이라이트. 터치를 막지 않습니다.

## 빠른 시작

1. **설치** — [Releases](../../releases)에서 최신 `SkyAgent-v<버전>-debug.apk`를 내려받아 엽니다.
2. **권한 4종 허용** — 처음 실행하면 마이크·알림 → *다른 앱 위에 표시* → *Sky Agent 화면 제어* 접근성 서비스 순서로 안내합니다.
3. **두뇌 고르기**
   - **Gemini Live (API)** — Gemini API 키를 붙여넣고 모델을 고릅니다(`gemini-live-1` 권장).
   - **로컬 LLM (온디바이스)** — **로컬 모델** 탭에서 Gemma `.litertlm` 모델을 내려받고(**Gemma 4 E2B IT**가 권장 멀티모달 모델, **Gemma 3 1B IT INT4**가 가장 가벼움) **사용하기**를 누른 뒤 CPU/GPU를 고릅니다(CPU 권장·기본, GPU 실패 시 자동으로 CPU로 전환).
4. **시작하기**를 누르고 화면 공유 동의 팝업에서 허용한 뒤, 다른 앱으로 가서 말로 시키면 됩니다.
5. *(선택)* **웨이크 워드** — 상단 오른쪽 ⚙ 버튼에서 호출 이름을 입력하고 *이름 부르면 바로 시작*을 켜요.

> 팁: 유선 또는 블루투스 이어폰을 쓰면 음성 인식이 더 깨끗합니다.

## 구조

```
┌─────────────────────── 안드로이드 폰 ───────────────────────┐
│  MediaProjection (화면, 1 FPS JPEG) ──┐                    │
│  마이크 (16 kHz PCM)                ───┤                    │
│                                        ▼                    │
│   Gemini Live API  ◄─ WebSocket ─►  SkyForegroundService    │
│   (또는) 로컬 LLM  ◄─ LiteRT-LM ──►   ├─ ToolExecutor       │
│                                        └─ 오버레이           │
│  음성 + 도구 호출 ◄────────────────────┘        │            │
│                                                ▼            │
│   AudioPlayer         SkyAccessibilityService (탭·스와이프) │
│   오버레이 (엣지 글로우, 커서, 자막, 하이라이트)            │
└─────────────────────────────────────────────────────────────┘
```

## 온디바이스 모델

| 모델 | 형식 | 용량 | 최소 LiteRT-LM 런타임 |
|---|---|---|---|
| Gemma 4 E2B IT — 권장 | `.litertlm` | 약 2.31 GB | 0.20.0 |
| Gemma 4 E4B IT | `.litertlm` | 약 3.25 GB | 0.20.0 |
| Gemma 3 1B IT INT4 | `.litertlm` | 약 557 MB | (없음) |

세 모델 모두 공개·비게이팅 Google Gemma 모델이며 2026-12-21 `curl -sI -r 0-0 -L`로 HTTP 206과 실제 `Content-Range` 바이트 크기를 확인했습니다. 예전 `.task` 모델(Gemma 3 270M)은 LiteRT-LM이 열지 못해 목록에서 제거했습니다. 다운로드는 HTTP `Range`로 이어받기를 지원하며, **로컬 모델** 탭에서 로컬 `.litertlm` 파일을 가져올 수도 있습니다. 로드 전에 파일 헤더의 `min_runtime_version`을 읽어 내장 런타임(0.21.0)보다 높은 모델은 미리 차단합니다.

## 권한 및 개인정보

Sky Agent는 **마이크**(음성), **알림**(포그라운드 서비스), **다른 앱 위에 표시**(오버레이), **접근성**(탭·제스처), **화면 공유**(1 FPS 캡처) 권한이 필요합니다.

Gemini 모드에서는 화면 프레임과 마이크 오디오만 Gemini Live API로 전송됩니다. 로컬 모드에서는 아무것도 기기 밖으로 나가지 않습니다. 분석 도구·계정·추적은 없습니다.

## 소스에서 빌드

```bash
git clone https://github.com/mngghhhjgbgh/sky-agent-android.git
cd sky-agent-android
./gradlew assembleDebug
```

JDK 17과 Android SDK 35가 필요합니다(Kotlin 2.4.0 · AGP 8.13.2 · Gradle 8.13 · LiteRT-LM 의 Java 25 바이트코드 dexing 용 R8 8.13.25). GitHub Actions에서 푸시할 때마다 APK를 빌드합니다. 디버그 빌드는 고정 키 `app/skyagent-debug.p12`(별칭 `skyagent`)로 서명되어 이전 버전 위에 덮어쓰기 설치가 됩니다.

## 라이선스

개인 프로젝트입니다 — 학습 및 개인 사용 목적으로 공개합니다. 사용에 따른 책임은 사용자에게 있습니다.
