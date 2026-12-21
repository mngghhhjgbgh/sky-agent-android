# Sky Agent (Android)

**English** | [한국어](#한국어)

A real-time screen-sharing, two-way voice, on-device control AI assistant built on the Gemini Live API (`BidiGenerateContent` WebSocket). Written in Kotlin + Jetpack Compose; the APK is built on GitHub Actions with `./gradlew assembleDebug`.

```
Screen (MediaProjection) + Mic  →  Gemini Live API (WebSocket)  →  Voice + Function Calling  →  Touch / Highlight (AccessibilityService)
```

Sky Agent watches your Android screen, talks with you by voice, and carries out what you ask through an accessibility service. Screen capture, voice, and control stay on the device; what goes to the Gemini Live API is a 1 FPS JPEG screen frame and 16 kHz PCM microphone audio. The model replies with 24 kHz PCM speech and function calls (`open_app`, `tap`, `tap_text`, `swipe`, `input_text`, `wait`, `press_back`, `press_home`, `get_ui_tree`, `get_screen_elements`, `highlight_screen`, `clear_highlights`) that the app executes via the Android `AccessibilityService` or as overlays.

**v1.1.1 adds speculative early execution** — while you are still speaking, the app watches the live partial transcription (Gemini Live `inputTranscription` deltas or Android `SpeechRecognizer` `onPartialResults`) and the moment an executable clause completes (e.g. "카메라 틀어서", "인스타 열어", "뒤로 가", "위로 올려", "검색창 눌러", "사진 찍어") it runs that action immediately through `ToolExecutor`, before the turn ends. The executed clause is reported back to the main model so it only continues the remaining steps on the screen that is already open. v1.1.1 also **removes the local server mode completely** (only **Gemini Live (API)** and on-device **로컬 LLM** remain), fixes the on-device local LLM (token-budget guard against MediaPipe `maxTokens` overflow, model-file header validation, SpeechRecognizer watchdog/error surfacing, visible errors) and stops phone speaker sound from looping back into the microphone without enabling call mode (hardware `AcousticEchoCanceler` + `NoiseSuppressor`, a software self-echo gate while the AI speaks and for 400 ms after, and a TTS cooldown before listening). The agent screen and the model-download screen stay split into two top-level tabs — **에이전트** and **로컬 모델**.

```
[에이전트] tab : Gemini Live API  |  Local LLM (on-device .task/.litertlm)
[로컬 모델] tab : model catalog (verified public URLs) · resume downloads · progress % · use / delete · local file picker · custom URL
```

## Key Features

- **Real-time screen sharing** — `MediaProjection` + a foreground service captures the full display (including status and navigation bars) at 1 FPS as JPEG (short side up to 1080 px, quality 75 — long side always 1024 px or more) and sends it as `realtimeInput.video`. Rotation and resize are handled by re-fitting the `VirtualDisplay`/`ImageReader` so there are no letterboxes or distortion.
- **Full-duplex voice** — microphone audio is opened with `VOICE_RECOGNITION` (falling back to `MIC`) and streamed as 16 kHz mono 16-bit little-endian PCM in 20 ms frames; replies play through `AudioTrack` with `USAGE_MEDIA` at 24 kHz. The app never switches to call mode (`MODE_IN_COMMUNICATION`), so the system does not show a "phone call in progress" state. If you start speaking while the model is talking, your speech barges in (`activityHandling: START_OF_ACTIVITY_INTERRUPTS`): the server sends `interrupted: true` and the app flushes playback immediately to listen to you. Microphone audio is streamed in real time. **v1.1.1 echo fix (no call mode / no `MODE_IN_COMMUNICATION`)**: `AudioStreamer` explicitly attaches hardware `AcousticEchoCanceler` and `NoiseSuppressor` to the `AudioRecord` session (`VOICE_RECOGNITION`, fallback `MIC`), and `FullDuplexAudioRouter` applies a software self-echo gate while the AI is speaking (and for a 400 ms tail cooldown): frames below RMS 2000 are sent as silent PCM so the server VAD never hears its own voice, while loud close-range speech still passes through for barge-in. In local mode `SpeechRecognizer` is cancelled before TTS and resumes only 400 ms after TTS ends.
- **Local LLM (on-device) — v1.1.0 / v1.1.1** — the **에이전트** tab's `실행 모드` card switches between `Gemini Live (API)` and `로컬 LLM (온디바이스)`. (v1.1.1: the local server Ollama/LM Studio mode and `LocalServerClient` were removed completely.)
  - **On-device engine**: `LocalLlmEngine` wraps MediaPipe `LlmInference` / `LlmInferenceSession` (`com.google.mediapipe:tasks-genai:0.10.35`, arm64-v8a). It loads `.task` or `.litertlm` models from `filesDir/local_models/`, prefers the chosen CPU/GPU backend (CPU retry on GPU load failure), and streams one fresh session per step. No API key is needed. **v1.1.1 fixes**: `LlmInferenceOptions.maxTokens` is 1024 for *input + output* tokens (native throws "Input is too long for the model to process" beyond that), so the controller measures the real prompt with `LlmInference.sizeInTokens` and shrinks the element list / step history / request until the prompt fits within 764 tokens (260 reserved for output); model files are validated by header (`PK` zip `.task`, `LITERTLM` magic `.litertlm`, `TFL3`) before loading and after download; generation has a 60 s timeout; load/generation errors show the real message in the subtitle, status and '최근 오류' card. (Verified from the AAR: `tasks-genai:0.10.35` actually bundles the LiteRT-LM runtime — `litert_lm_loader`, `model_resources_litert_lm`, `.litertlm` — so both `.task` and `.litertlm` are loadable through `LlmInference`.)
  - **Voice in/out without Gemini**: Android `SpeechRecognizer` (ko-KR, `EXTRA_PARTIAL_RESULTS=true` for live partial captions + speculative execution, continuous restarts, watchdog restart if no callback arrives within 12 s, permission check and explicit error messages for every error code) and Korean `TextToSpeech` (`UtteranceProgressListener` + safety timers, `USAGE_MEDIA`/`CONTENT_TYPE_SPEECH`). It is never listening while TTS speaks or for 400 ms after TTS ends. Chat input and the notification `💬 메시지 보내기` `RemoteInput` reply always remain available as a fallback.
  - **Screen-aware tool loop**: every step the model receives the foreground app plus compact `ui_elements` (`번호|글자|중심 x,y|w x h|종류`) from the accessibility service, must answer with a single JSON object `{"say":"…","tool":"…","args":{…}}`, and the app parses (tolerant of code fences, single quotes, top-level args) and executes `open_app`, `tap`, `tap_text`, `swipe`, `input_text`, `back`, `home`, `highlight_screen`, `clear_highlights`, `wait`, or `done` — up to 8 chained steps until the request is finished. Tool results and the new screen state are fed back to the model.
  - **Overlays**: the same edge glow, cursor, subtitles (`AgentState`), notification controls and highlight overlays are used; the bottom badge shows `Local LLM이 사용 중` for the on-device model and briefly flashes `⚡ 선제 실행: …` when a speculative action runs.
- **Speculative early execution — v1.1.1** — `SpeculativeCommandRunner` + `SpeculativeClauseParser` (rule-based Korean clause parser with app aliases, `open_app` / `press_back` / `press_home` / `swipe` / `tap_text` / camera shutter patterns) run the completed prefix of a spoken sentence *while you are still talking*, with no confirmation dialog or whitelist. Gemini Live feeds `inputTranscription` deltas (`onPartialDelta`), local mode feeds `SpeechRecognizer.onPartialResults` cumulative text (`onPartialText`). Executions are serialized through a single worker channel, de-duplicated per utterance turn (`executedClauses` + `executedActionKeys`), and shown in the subtitle bubble and bottom badge as `⚡ 선제 실행: 카메라 열기` → `⚡ 선제 실행 완료: 카메라 열기`. Gemini Live receives the result as a `clientContent` system context (`turnComplete: false`), local models receive a `[선제 실행 완료]` block in the prompt, and `ToolExecutor` skips a model tool call that repeats a speculative action within 8 s — so the main AI continues only the remaining steps (e.g. take the photo and send it to Instagram after the camera is already open).
- **Local server mode removed — v1.1.1** — `LocalServerClient.kt`, `RUN_MODE_LOCAL_SERVER`, all server settings fields/UI/branches and the `Ollama가 사용 중` badge are deleted; stored `local_server` run mode falls back to Gemini Live.
- **Dedicated '로컬 모델' window (model downloads) — v1.1.0** — a separate top tab (`LocalModelsScreen` + `LocalModelsRepository`):
  - **Built-in catalog (all URLs verified public HTTP 200/206 on 2026-12-21 — no gated/auth URLs)**: Qwen2.5 0.5B Instruct Q8 `.task` (521 MB, recommended) · LFM2.5 350M INT4 `.litertlm` (237 MB) · Qwen3 0.6B INT4 no-think `.litertlm` (331 MB) · SmolLM2 360M Instruct `.litertlm` (356 MB) · LFM2.5 1.2B Instruct INT4 `.litertlm` (702 MB) · Qwen2.5 1.5B Instruct Q8 `.task` (1.49 GB).
  - **Download manager**: OkHttp coroutine downloads into `filesDir/local_models/` with a `.part` file and HTTP `Range` resume, so pause/resume and app restarts pick up where they stopped. Each card shows size, a live progress bar with percent and downloaded/total, status (downloading / paused / error / complete), **다운로드 · 일시정지 · 이어받기 · 다시 시도 · 사용하기 · 삭제** (delete asks for a second tap, freeing storage).
  - **Add your own**: **로컬 파일 선택** (`ActivityResultContracts.OpenDocument`, `*/*` — `.task` / `.litertlm` / `.bin`) copies the picked file into `local_models/` with progress; **URL로 추가** registers a custom download URL (size is probed via HEAD/Range).
- **Phone control (Function Calling)** — an `AccessibilityService` executes `open_app`, `tap`, `tap_text`, `swipe`, `input_text` (`submit=true` presses search/enter), `wait`, `press_back`, `press_home`, `get_ui_tree`, and `get_screen_elements`. `get_screen_elements` returns up to 30 tappable/editable UI elements with their exact 0–1000 normalized center `[x, y]`, bounding-box size `w`/`h` (0–1000 normalized width/height) and `rect [left, top, right, bottom]` plus text/desc/type, and every `toolResponse` also carries a top `ui_elements` list of the freshly updated screen so the model can tap exact coordinates and highlight the exact element size without guessing. `tap`/`swipe` use normalized 0–1000 coordinates converted to screen pixels; `tap_text` searches text and contentDescription, invokes `ACTION_CLICK` on the clickable node, and falls back to a gesture tap at the center. Gestures are serialized with a mutex and report completion, cancellation, or timeout back to the model. **Multi-step completion**: after a tool runs, the app waits for the transition (`open_app` ~1.2 s, `tap`/`tap_text`/`swipe`/`input_text`/`press_back`/`press_home` ~0.55 s, `wait` as specified), captures one fresh screen frame and sends it to the Live API *before* the `toolResponse`, and includes `screen_updated`, `foreground_app`, `next_step_hint`, and `ui_elements` so the model keeps calling tools until the user's whole request (e.g. open app → search → select → save to favorites) is actually completed on screen. **On-screen highlighting**: when the user asks where something is or says "show me", the model calls `highlight_screen` instead of tapping. A sky-blue to cyan (`#38BDF8`–`#3B82F6`) glowing shape with an optional dark pill label appears without touching the spot:
  - `shape="circle"` (default) — glowing ring; `width` alone gives a true pixel-perfect circle (40 dp default), both `width` and `height` give an ellipse fitted to that box.
  - `shape="box"` — rounded box (88×40 dp default; pass the element's `w`/`h` from `ui_elements` for an exact fit).
  - `shape="underline"` — a clean glowing underline bar right below text or a list item; `(x, y)` is the bar's center, `width` is its length (110 dp default), `height` is its glow band thickness (5 dp default, capped at 10 dp).
  - `shape="dot"` — a tiny pointer dot (bright core + soft ring, 12 dp default, always round).
  
  Sizes are 0–1000 normalized (x against screen width, y against screen height) and can go very small (down to an 8 dp minimum on screen) so tiny labels and icons can be wrapped precisely; small shapes get thinner strokes automatically. `(x, y)` is always the shape's center, converted with the same `norm/1000 × (px − 1)` formula as `tap`. The overlay window is placed so the highlight region lands exactly on the target pixel: the 4 dp window padding, label height and label shift margins are subtracted through the view's region offsets, the window itself may extend off-screen (`FLAG_LAYOUT_NO_LIMITS`) instead of pushing the highlight around at screen edges, the label flips below the shape when there is no room above and slides inward instead of clipping, and after layout `getLocationOnScreen` verifies the window position and corrects any status-bar/cutout inset shift. `clear_previous` defaults to `false`, so several highlights (up to 6) can stay on screen at once as the model calls `highlight_screen` repeatedly; the oldest is dropped past the limit. Each highlight fades out automatically after `duration_ms` (default 5 s, up to 15 s); `clear_previous=true` replaces everything on the next call, and `clear_highlights` removes all of them immediately.
- **Live subtitles** — `inputTranscription` (you) and `outputTranscription` (Sky) are joined within a turn and split on `turnComplete`. A button-less obsidian translucent subtitle bubble stays hidden until speech arrives, fades in, and fades out automatically about 2.0 s after the turn completes and playback finishes (or after the last subtitle). New speech cancels the timer and shows it immediately.
- **Fluid edge glow + always-on cursor + bottom AI badge** — for the duration of a session the screen edges glow like flowing water. **No full-screen overlay windows are used**: the edge glow is four straight 16 dp strip windows along the top, bottom, left and right edges plus four square corner windows, laid out with no pixel of overlap. Each corner window follows that corner's **actual display curvature** — both the per-corner radius and the circle centre from `Display.getRoundedCorner(position)` on API 31+ (squared corners stay squared, tiny 0–6 dp curvatures are kept as they are, no forced minimum; the corner window is only kept at least as large as the glow band; if the display gives nothing, the attached corner window's `WindowInsets.getRoundedCorner(position)` is queried once more and an 18 dp fallback is used only for API 30 and below or when neither source answers). The glow's outer boundary is inset 1.5 dp from the physical screen edge (corner arc outer radius = `max(0, cornerRadius - 1.5 dp)`, straight strips start at the same 1.5 dp), so the glow hugs the inside of the bezel / rounded display mask and is never cut off; the corner window size is `max(cornerRadius, inset + 16 dp)` in whole pixels so the corner and strip windows meet with no 1 px gap or overlap. When the corner radius is 0 or smaller than the inset, the band turns into a clean right-angle (L) corner at the inset position. On API 34+, if the system reports a real custom display outline (`WindowInsets.getDisplayShape()`), the validated outline path is used to draw the corner band along the exact display shape, clipped to the inside. On API 30+ every overlay window also clears fit insets (`setFitInsetsTypes(0)`, `setFitInsetsSides(0)`, `setFitInsetsIgnoringVisibility(true)`), so system bars never push or crop the glow windows (bottom-anchored subtitle and badge windows add the navigation bar inset manually), and after layout the actual on-screen position of all eight glow windows is checked with `getLocationOnScreen()` and corrected if the system displaced them. The colour flow uses the same perimeter function on all four sides: the bottom and left strips (where the perimeter coordinate decreases) invert their gradient direction and phase so the wave continues seamlessly around all four corners. Every window uses `FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS` and `layoutInDisplayCutoutMode` (`ALWAYS` on API 30+, `SHORT_EDGES` on API 28–29) so nothing is clipped at the punch-hole, status bar or navigation bar. Colours flow slowly clockwise around the whole perimeter: a periodic sky blue `#3B82F6` → cyan `#38BDF8` → lavender blue `#60A5FA` palette is tiled along the perimeter and shifted by a single phase animator at about 22 fps, so the strips and corners share one continuous wave. The breath/pulse animation only changes the hardware `View.alpha` property (breathes softly ~3.6 s while idle/listening, pulses ~1.05 s while the AI speaks or a tool/click is executing, flashes briefly on cursor moves, taps and swipes), driven by a single controller `ValueAnimator` for all eight glow windows. Every window uses `FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS` and `layoutInDisplayCutoutMode` (`ALWAYS` on API 30+, `SHORT_EDGES` on API 28–29) so nothing is clipped at the punch-hole, status bar or navigation bar. The cursor lives in a single 64 dp × 64 dp window moved with `WindowManager.updateViewLayout`, and the subtitle bubble, bottom AI badge and each highlight are compact content-sized popups. When the accessibility service is connected, the overlays are created with that service's `WindowManager` as trusted `TYPE_ACCESSIBILITY_OVERLAY` windows, so Android 12+'s untrusted-touch blocking (combined opacity `1 - ∏(1 - alpha)` of same-UID `TYPE_APPLICATION_OVERLAY` windows above the touch point exceeding 0.8 drops the touch) and Samsung One UI's "not optimized for the latest version of Android / screen touches may be delayed or not recognized" warning cannot occur. Every overlay window keeps `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL` with window `alpha` 0.75f, so the user's touches always reach the app underneath while the AI is speaking or acting. The cursor glides to each target in about 220 ms with easing, bounces with ripples on tap, and moves from start to end on swipes. For the whole session an obsidian capsule badge at the bottom center (above the navigation bar) shows the AI in use — `Gemini가 사용 중`, or `ChatGPT가 사용 중` when the model ID contains `gpt`/`openai`/`chatgpt`, `Claude가 사용 중` when it contains `claude`/`anthropic`, `Local LLM이 사용 중` in on-device mode — and the subtitle bubble appears above it without overlapping.
- **Text chat input** — When you cannot speak or the mic is muted, you can still type commands. While a session is running, the status card on the app screen shows a **chat input field ("메시지 입력…") + Send button**; the message is sent to Gemini Live API as a `clientContent` user turn (`turnComplete: true`) and briefly shown in the subtitle overlay. The foreground notification is wrapped in `DecoratedCustomViewStyle`, so below the custom card the system's standard action area shows a **`💬 메시지 보내기`** `RemoteInput` reply action (`ACTION_SEND_TEXT`); a message sent from the shade is passed to `sendUserText()` and the notification is refreshed.
- **Notification controls** — a `DecoratedCustomViewStyle` foreground notification with a custom `RemoteViews` area (status dot, `Sky Agent` title, live status text, `마이크 끄기`/`마이크 켜기` mute/unmute and `중지` stop chips) and, in the system action area below it, a `💬 메시지 보내기` (`RemoteInput`) reply button. You can mute, stop, or send a chat message straight from the notification shade while using another app. Labels, accent color, and status text update immediately on every mute change. The custom area uses a transparent background and light/dark colour resources (`@color/notif_title`, `@color/notif_status` in `values`/`values-night`), so it looks natural in both light and dark themes.
- **Look and feel** — a Neutral Obsidian dark theme (`#09090B` background, `#121215` cards, single muted-blue `#3B82F6` accent), minimal custom-drawn vector glyphs instead of emoji, and calm no-bounce motion. On first launch the app immediately shows the microphone/notification system permission dialog, then opens the Display-over-other-apps and Accessibility settings screens in turn (auto-guided only once per app entry; state refreshes on every `onResume`). Once all four required permissions (mic, notifications on Android 13+, overlay, accessibility) are granted, the permission card and usage guide disappear completely, leaving just the **API settings card (API key, model)** and the **Start button** — while running, a status card with mute/stop controls is shown. No conversation or tool logs are displayed.
- **Robustness** — startup, overlay, and edge-glow paths are guarded against exceptions, and the notification falls back to a plain one if the custom layout cannot be shown. A fatal exception is recorded in `filesDir/last_crash.txt` and the app's "최근 오류" (recent error) card, and cleared once a session connects normally.

## Setup (permission order)

1. On first launch, the microphone/notification system dialog appears immediately, followed by the **Display over other apps** settings screen and the **Accessibility** (`Sky Agent 화면 제어`) settings screen (each auto-opened once per app entry; the remaining permission card lets you retry any refused step).
2. Choose a **실행 모드** in the `실행 모드` card: **Gemini Live (API)** (enter the **Gemini API key** and pick a model — `gemini-live-1` (recommended · latest), `gemini-4-live`, `gemini-3.8-live`, `gemini-3.8-live-extended-thinking`, `gemini-3.1-flash-live-preview`, `gemini-2.5-flash-native-audio-preview-12-2025`, or **직접 입력**), or **로컬 LLM (온디바이스)** (open the **로컬 모델** tab, download a model and tap **사용하기**, then choose CPU/GPU). Tap **Save** to store the Gemini key and model (encrypted).
3. When all four permissions are granted, the permission card and guide disappear, leaving only the API settings card and **시작하기 (Start)** button.
4. Tap **시작하기 (Start)** and confirm the system screen-sharing dialog.
5. Switch to any app and speak; the agent sees the screen, calls tools, and controls the phone for you — multi-step requests continue until the goal is actually completed on screen.
   - Use the notification chips to mute/unmute or stop at any time; expand the notification to type and send a message with `💬 메시지 보내기`.
   - Opening the app while running shows the status dot and text plus mute/stop buttons.

> Tip: since the phone speaker and microphone can hear each other, wired or Bluetooth earphones give better recognition. The app avoids call mode and uses `VOICE_RECOGNITION` input with server-side VAD barge-in.

## Permissions

- `INTERNET` — Gemini Live API WebSocket, model downloads, and local-server HTTP calls.
- `RECORD_AUDIO` — microphone input (requested at runtime together with notifications).
- `POST_NOTIFICATIONS` — foreground service notification.
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `FOREGROUND_SERVICE_MICROPHONE` — screen capture and microphone while running.
- `SYSTEM_ALERT_WINDOW` — floating overlay (edge glow, subtitle bubble, cursor, bottom AI badge, highlights), granted from the overlay settings screen.
- `QUERY_ALL_PACKAGES` — find installed apps for `open_app`.
- **Accessibility service** — enable `Sky Agent 화면 제어` in Settings → Accessibility to perform taps and gestures.
- **Screen sharing** — approve the system MediaProjection dialog when pressing Start.

## How it works (Gemini Live API)

- WebSocket: `wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=API_KEY`
- Model: default `gemini-live-1` (`BidiGenerateContent`, audio-only output `responseModalities: ["AUDIO"]`, 128K context). The app's model picker lists the six free-tier Live presets above (each with a short note); any other model ID can be entered manually.
- Session `setup`: system instruction (including Korean speech-recognition and coordinate rules), input/output audio transcription, `activityHandling: START_OF_ACTIVITY_INTERRUPTS` (barge-in), automatic VAD (`prefixPaddingMs` 400 ms, `silenceDurationMs` 500 ms), and 12 function declarations.
- Input: `realtimeInput.audio` (16 kHz PCM), `realtimeInput.video` (JPEG), `realtimeInput.audioStreamEnd`
- Output: 24 kHz PCM audio in `serverContent`, `inputTranscription`/`outputTranscription`, `interrupted`, `turnComplete`, `toolCall.functionCalls`, `toolCallCancellation`
- Tool results are returned as `toolResponse.functionResponses` with `{status, retryable, message}`.

## Project Structure

```
app/src/main/java/com/skyagent/app/
  MainActivity.kt                 Compose onboarding/status screen + top segment tabs (에이전트 | 로컬 모델) + run-mode cards
  LocalModelsScreen.kt            Dedicated local-model download/storage window (v1.1.0)
  AgentState.kt                   Shared UI ↔ service state (StateFlow)
  SkyAgentApp.kt                  NotificationChannel + uncaught-exception logging
  settings/SecureSettings.kt      EncryptedSharedPreferences (Gemini key, run mode, local model settings)
  local/LocalLlmEngine.kt         On-device LLM via MediaPipe tasks-genai 0.10.35 (LlmInference/LlmInferenceSession)
  local/LocalAgentController.kt   Local loop: SpeechRecognizer (partial results) → speculative run → JSON tool loop → TTS (echo cooldown)
  local/LocalModelsRepository.kt  Model catalog, Range-resumable downloads, SAF import, custom URLs, selection
  live/LiveProtocol.kt            setup/tool declaration JSON spec
  live/GeminiLiveClient.kt        OkHttp WebSocket client
  audio/AudioStreamer.kt          16 kHz mic streaming + AcousticEchoCanceler/NoiseSuppressor
  audio/AudioPlayer.kt            24 kHz playback (flushed immediately on barge-in interrupted)
  audio/FullDuplexAudioRouter.kt  Real-time mic router + software self-echo gate (AI speaking + 400 ms tail)
  capture/ScreenCapturer.kt       MediaProjection 1 FPS JPEG
  capture/ScreenMetrics.kt        Full-display / capture size and rotation math
  accessibility/SkyAccessibilityService.kt  Gestures, nodes, app launch
  tools/ToolExecutor.kt           toolCall / runDirect (speculative) → background execution → toolResponse, speculative de-dupe
  tools/SpeculativeCommandRunner.kt  v1.1.1 partial-transcript clause parser + early execution engine
  overlay/OverlayController.kt    Edge glow / subtitle bubble / cursor / bottom AI badge / highlight overlay manager
  overlay/EdgeGlowView.kt         Fluid screen-edge glow (4 straight strips, perimeter colour flow)
  overlay/CornerGlowView.kt       Fluid corner glow (follows each corner's real radius)
  overlay/HighlightOverlayView.kt highlight_screen circle/ellipse, box, underline, dot + label
  overlay/ClickCursorView.kt      Always-on cursor + tap/swipe motion
  service/SkyForegroundService.kt Session orchestration (FGS) + custom RemoteViews notification
app/src/main/res/layout/notification_sky_agent.xml  Custom notification layout
```

## Build

- Local: JDK 17 + Android SDK (compileSdk 34) → `./gradlew assembleDebug`.
- CI: `.github/workflows/build-apk.yml` builds on push with JDK 17, Gradle Wrapper 8.7, AGP 8.5.2, and Kotlin 2.0.20, and uploads the `SkyAgent-debug-apk` artifact (`SkyAgent-debug.apk`).
- v1.1.1 (`versionCode 18`): speculative early execution (`SpeculativeCommandRunner`), local server mode removed, on-device local LLM fixes (token budget, header validation, SpeechRecognizer watchdog/errors), self-echo suppression (AEC + NoiseSuppressor + software gate + TTS cooldown).
- v1.1.0 (`versionCode 17`): adds `com.google.mediapipe:tasks-genai:0.10.35` (AAR minSdk 21, native `arm64-v8a` lib bundled) and restricts `ndk { abiFilters }` to `arm64-v8a`.
- Debug builds are signed with the fixed debug keystore included in the repository, `app/skyagent-debug.p12` (alias `skyagent`, password `android`), so a new build installs over the previous one as an update.
- Release APKs are published on the GitHub Releases page as `SkyAgent-v<version>-debug.apk`.

---

<a id="한국어" name="한국어"></a>

# Sky Agent (Android) — 한국어

[English](#sky-agent-android) | **한국어**

Gemini Live API(`BidiGenerateContent` WebSocket) 기반의 실시간 화면 공유 · 양방향 음성 · 안드로이드 제어 AI 어시스턴트 앱. Kotlin + Jetpack Compose로 작성했으며, GitHub Actions에서 `./gradlew assembleDebug`로 APK를 빌드합니다.

```
화면 (MediaProjection) + 마이크  →  Gemini Live API (WebSocket)  →  음성 + 함수 호출  →  터치 / 하이라이트 (AccessibilityService)
```

Sky Agent는 안드로이드 폰 화면을 보면서 사용자와 음성으로 대화하고, 말로 시킨 일을 접근성 서비스를 통해 직접 조작해 주는 개인용 AI 에이전트입니다. 화면 캡처·음성·제어는 기기 안에서 처리되며, Gemini Live API에는 1 FPS JPEG 화면 프레임과 16 kHz PCM 마이크 오디오가 전달됩니다. 모델은 24 kHz PCM 음성과 함께 함수 호출(`open_app`, `tap`, `tap_text`, `swipe`, `input_text`, `wait`, `press_back`, `press_home`, `get_ui_tree`, `get_screen_elements`, `highlight_screen`, `clear_highlights`)을 돌려주고, 앱이 이를 안드로이드 `AccessibilityService`나 오버레이로 실행합니다.

**v1.1.1은 말이 끝나기 전 선제 실행(Speculative Early Execution)**을 추가했습니다 — 사용자가 아직 말하는 중에도 실시간 부분 음성 인식(Gemini Live `inputTranscription` 델타 또는 Android `SpeechRecognizer` `onPartialResults`)을 감시하다가, 실행 가능한 절(예: "카메라 틀어서", "인스타 열어", "뒤로 가", "위로 올려", "검색창 눌러", "사진 찍어")이 완성되는 즉시 말 끝나기를 기다리지 않고 `ToolExecutor`로 바로 실행합니다. 선제 실행 결과는 본 AI에게 전달되어, 말이 끝난 뒤에는 이미 열린 화면 위에서 남은 단계만 이어서 실행합니다. v1.1.1에서는 **로컬 서버 모드가 완전히 삭제**되어(**Gemini Live (API)** 와 온디바이스 **로컬 LLM** 두 가지만 남음) 온디바이스 로컬 LLM의 작동 불가 원인을 진단·수정했고(MediaPipe `maxTokens` 초과 방지용 토큰 예산 계산·모델 파일 헤더 검증·SpeechRecognizer 워치독과 오류 표시·자막/최근 오류 카드에 실제 오류 노출), 전화 중 표시(`MODE_IN_COMMUNICATION`) 없이 폰 스피커 소리가 마이크로 다시 들어가는 에코를 차단했습니다(하드웨어 `AcousticEchoCanceler` + `NoiseSuppressor`, AI 발화 중·종료 후 400 ms 소프트웨어 self-echo 게이트, TTS 종료 후 400 ms 쿨다운). 화면은 상단 세그먼트 탭 **`에이전트`** 와 **`로컬 모델`** 로 나뉜 구조를 유지합니다.

## 주요 기능

- **실시간 화면 공유** — `MediaProjection` + 포그라운드 서비스로 기기 전체 화면(상태바·내비게이션바 포함)을 1 FPS JPEG(짧은 변 최대 1080 px, 품질 75 — 긴 변은 항상 1024 px 이상)로 캡처해 `realtimeInput.video`로 보냅니다. 화면이 회전하거나 크기가 바뀌면 `VirtualDisplay`/`ImageReader`를 새 크기에 다시 맞춰 레터박스나 왜곡 없이 유지합니다.
- **양방향 음성 대화** — 마이크 입력은 `VOICE_RECOGNITION`(실패 시 `MIC`)으로 열어 16 kHz 모노 16-bit little-endian PCM 20 ms 프레임으로 스트리밍하고, 답변은 `USAGE_MEDIA` 24 kHz PCM으로 재생합니다. 통화 모드(`MODE_IN_COMMUNICATION`)를 쓰지 않아 시스템에 "전화 중" 표시가 뜨지 않습니다. 모델이 말하는 중에 사용자가 말을 시작하면 즉시 끼어들어(바지인, `activityHandling: START_OF_ACTIVITY_INTERRUPTS`) 모델 발화를 끊고(`interrupted: true` → 재생 큐 즉시 flush) 사용자의 새 말을 듣습니다. 마이크 오디오는 모델 발화 중에도 지연 없이 실시간으로 전송됩니다. **v1.1.1 에코 수정(통화 모드·`MODE_IN_COMMUNICATION` 없음)**: `AudioStreamer`가 `AudioRecord` 세션(`VOICE_RECOGNITION`, 실패 시 `MIC`)에 하드웨어 `AcousticEchoCanceler`와 `NoiseSuppressor`를 명시적으로 붙여 켜고, `FullDuplexAudioRouter`가 AI 발화 중(그리고 종료 후 400 ms 잔향 쿨다운 동안) 소프트웨어 에코 게이트를 닫습니다. RMS 2000 미만의 프레임은 무음 PCM으로 전송해 서버 VAD가 자기 목소리를 듣지 않게 하고, 가까이서 크게 말한 사용자 음성은 통과시켜 바지인이 유지됩니다. 로컬 모드는 TTS 전에 `SpeechRecognizer`를 확실히 끊고 TTS 종료 400 ms 뒤에만 다시 듣습니다.
- **로컬 LLM(온디바이스) — v1.1.0 / v1.1.1** — `에이전트` 탭의 `실행 모드` 카드에서 `Gemini Live (API)` / `로컬 LLM (온디바이스)` 두 가지를 고릅니다. (v1.1.1: 로컬 서버 Ollama/LM Studio 모드와 `LocalServerClient`를 완전히 삭제했습니다.)
  - **온디바이스 엔진**: `LocalLlmEngine`이 MediaPipe `LlmInference`/`LlmInferenceSession`(`com.google.mediapipe:tasks-genai:0.10.35`, arm64-v8a)을 감싸고 `filesDir/local_models/`의 `.task`·`.litertlm` 모델을 로드합니다. 선택한 CPU/GPU 백엔드를 쓰되 GPU 로드가 실패하면 CPU로 자동 재시도하며, 단계마다 새 세션으로 스트리밍 생성합니다. API 키가 필요 없습니다. **v1.1.1 수정**: `LlmInferenceOptions.maxTokens`는 *입력+출력 합계* 한도(1024)로, 이를 넘으면 네이티브가 "Input is too long for the model to process" 오류를 냅니다. 그래서 컨트롤러가 `LlmInference.sizeInTokens`로 실제 토큰 수를 재어 프롬프트가 764토큰(출력용 260 예약) 안에 들 때까지 화면 요소·이전 단계·요청 길이를 줄입니다. 모델 파일은 로드 전·다운로드 후 헤더(`PK` zip `.task`, `LITERTLM` 매직 `.litertlm`, `TFL3`)를 검증하고, 생성 호출에 60초 타임아웃을 걸며, 로드·추론 오류의 실제 메시지를 자막·상태·'최근 오류' 카드에 표시합니다. (AAR 확인 결과 `tasks-genai:0.10.35` 네이티브에 LiteRT-LM 런타임 — `litert_lm_loader`, `model_resources_litert_lm`, `.litertlm` — 이 포함되어 있어 `.task`와 `.litertlm` 모두 `LlmInference`로 로드할 수 있습니다.)
  - **음성 입출력**: Android `SpeechRecognizer`(ko-KR, `EXTRA_PARTIAL_RESULTS=true`로 실시간 부분 자막 + 선제 실행, 연속 재시작, 12초 무응답 시 워치독 재시작, 권한 확인과 오류 코드별 안내 메시지)와 한국어 `TextToSpeech`(`UtteranceProgressListener` + 안전 타이머, `USAGE_MEDIA`/`CONTENT_TYPE_SPEECH`). TTS가 말하는 중과 종료 후 400 ms 동안에는 절대 듣지 않습니다. 채팅 입력창과 알림 `💬 메시지 보내기`(`RemoteInput`)는 항상 대체 입력으로 살아 있습니다.
  - **화면 인식 도구 루프**: 매 단계 모델에 포그라운드 앱과 접근성 서비스의 간략 `ui_elements`(`번호|글자|중심 x,y|w x h|종류`)를 넘기고, 모델은 JSON 하나(`{"say":"…","tool":"…","args":{…}}`)만 출력합니다. 앱은 코드 펜스·작은따옴표·최상위 인자도 관대하게 파싱해 `open_app`, `tap`, `tap_text`, `swipe`, `input_text`, `back`, `home`, `highlight_screen`, `clear_highlights`, `wait`, `done`을 실행하고, 결과와 새 화면 상태를 다시 모델에 넣어 최대 8단계까지 이어서 완수합니다.
  - **오버레이**: 기존 엣지 글로우·커서·자막(`AgentState`)·알림 제어·하이라이트를 그대로 쓰며, 하단 배지는 온디바이스에서 `Local LLM이 사용 중`이고 선제 실행 때 잠깐 `⚡ 선제 실행: …`로 바뀝니다.
- **말 끝나기 전 선제 실행 — v1.1.1** — `SpeculativeCommandRunner` + `SpeculativeClauseParser`(앱 별칭·`open_app`/`press_back`/`press_home`/`swipe`/`tap_text`/카메라 셔터 규칙 기반 한국어 절 파서)가 실행 가능한 앞부분 절을 말이 끝나기 전에 안전장치·확인창 없이 즉시 실행합니다. Gemini Live는 `inputTranscription` 델타(`onPartialDelta`), 로컬 모드는 `SpeechRecognizer.onPartialResults` 누적 텍스트(`onPartialText`)를 구독합니다. 실행은 단일 워커 채널로 직렬화하고 발화 턴별 `executedClauses` + `executedActionKeys`로 중복을 막으며, 자막 버블·하단 배지에 `⚡ 선제 실행: 카메라 열기` → `⚡ 선제 실행 완료: 카메라 열기`로 표시합니다. Gemini Live에는 `clientContent` 시스템 컨텍스트(`turnComplete: false`), 로컬 모델에는 프롬프트의 `[선제 실행 완료]` 블록으로 결과를 전달하고, `ToolExecutor`는 선제 실행과 같은 동작을 8초 안에 다시 호출하면 건너뛰므로 본 AI는 이미 열린 화면에서 남은 단계(사진 찍어 인스타로 보내기 등)만 이어서 실행합니다.
- **온디바이스 로컬 LLM 작동 불가 진단·수정 — v1.1.1** — 핵심 원인은 (1) `maxTokens 1024`가 입력+출력 합계 한도인데 시스템 프롬프트·화면 요소·이전 단계를 합친 프롬프트가 이를 넘어 네이티브가 "Input is too long for the model to process"로 실패하던 것, (2) 모델 다운로드/가져오기 후 헤더 검증이 없어 손상·미완성 파일도 완료로 표시되던 것, (3) 모델 로드·추론·SpeechRecognizer 오류가 상태 문구만 바뀌고 자막·최근 오류 카드에 실제 예외로 남지 않던 것, (4) `SpeechRecognizer`가 콜백 없이 멈추면 영구 정지하던 것입니다. 토큰 예산 계산, 헤더 검증, 60초 타임아웃, 12초 워치독, 권한 확인, 오류 코드별 안내, 자막·'최근 오류' 카드 표시로 고쳤습니다.
- **로컬 서버 모드 삭제 — v1.1.1** — `LocalServerClient.kt`, `RUN_MODE_LOCAL_SERVER`, 서버 설정 필드·UI·분기, `Ollama가 사용 중` 배지를 모두 삭제했습니다(기존에 저장된 `local_server` 값은 Gemini Live로 폴백).
- **분리된 `로컬 모델` 창 (모델 다운로드) — v1.1.0** — 별도 상단 탭(`LocalModelsScreen` + `LocalModelsRepository`):
  - **내장 목록(모든 URL을 2026-12-21 `curl` 로 인증 없이 HTTP 200/206 확인 — gated URL 제외)**: Qwen2.5 0.5B Instruct Q8 `.task`(521 MB, 권장) · LFM2.5 350M INT4 `.litertlm`(237 MB) · Qwen3 0.6B INT4 no-think `.litertlm`(331 MB) · SmolLM2 360M Instruct `.litertlm`(356 MB) · LFM2.5 1.2B Instruct INT4 `.litertlm`(702 MB) · Qwen2.5 1.5B Instruct Q8 `.task`(1.49 GB).
  - **다운로드 매니저**: OkHttp 코루틴으로 `filesDir/local_models/`에 `.part` 파일 + HTTP `Range` 이어받기로 다운로드해 일시정지·앱 재시작 후에도 이어받습니다. 카드마다 용량, 실시간 진행률 바(%, 받은 양/전체), 상태(다운로드 중/일시정지/오류/완료), **다운로드 · 일시정지 · 이어받기 · 다시 시도 · 사용하기 · 삭제**(삭제는 한 번 더 확인, 용량 확보) 버튼이 있습니다.
  - **직접 추가**: **로컬 파일 선택**(`ActivityResultContracts.OpenDocument`, `*/*` — `.task` / `.litertlm` / `.bin`)으로 고른 파일을 진행률과 함께 `local_models/`로 복사하고, **URL로 추가**로 사용자 다운로드 URL을 등록합니다(HEAD/Range로 크기 조회).
- **화면 제어 (Function Calling)** — `AccessibilityService`로 `open_app`, `tap`, `tap_text`, `swipe`, `input_text`(검색 시 `submit=true`로 검색/엔터), `wait`, `press_back`, `press_home`, `get_ui_tree`, `get_screen_elements` 도구를 실행합니다. `get_screen_elements`는 현재 화면에서 누를 수 있는 버튼·입력창·항목을 최대 30개까지 뽑아 각 요소의 0~1000 정규화 중심 좌표 `center [x, y]`, 바운딩 박스 크기 `w`·`h`(0~1000 정규화 너비·높이), `rect [left, top, right, bottom]`, text/desc/type을 돌려주며, 모든 도구 결과(`toolResponse`)에도 새 화면의 `ui_elements` 상위 목록이 함께 담겨 모델이 눈대중 없이 정확한 좌표로 tap하고 요소 크기 그대로 highlight_screen을 호출할 수 있습니다. `tap`·`swipe` 좌표는 0~1000 정규화 좌표로 통일해 실제 화면 해상도로 변환하고, `tap_text`는 text와 contentDescription을 검색해 clickable 노드의 `ACTION_CLICK`을 실행한 뒤 실패하면 중심 좌표 탭 제스처로 폴백합니다. 제스처는 Mutex로 직렬화하며 완료·취소·타임아웃 결과를 모델에 반환합니다. **다단계 작업 완수**: 도구 실행 후 화면 전환을 기다리고(`open_app` 약 1.2초, `tap`·`tap_text`·`swipe`·`input_text`·`press_back`·`press_home` 약 0.55초, `wait`는 지정 시간), 최신 화면을 즉시 1장 캡처해 `toolResponse`보다 먼저 Gemini Live API로 보냅니다. `toolResponse`에는 `screen_updated`·`foreground_app`·`next_step_hint`·`ui_elements`를 담고, 시스템 프롬프트가 목표가 화면에서 실제로 완료될 때까지(예: 앱 열기 → 검색 → 선택 → 즐겨찾기 등록) 도구를 연속 호출하도록 지시합니다. **화면에 표시해 주기**: 사용자가 버튼·위치·항목을 찾거나 "표시해 줘"라고 하면 누르지 않고 `highlight_screen`으로 스카이블루~시안(`#38BDF8`~`#3B82F6`) 빛나는 도형과 선택적 다크 필 라벨을 표시합니다.
  - `shape="circle"`(기본) — 빛나는 링. `width`·`height`를 둘 다 주면 타원, 하나만 주면 원.
  - `shape="box"` — 둥근 네모 박스.
  - `shape="underline"` — 글자·목록 항목 바로 아래에 그리는 빛나는 밑줄 바. `(x, y)`가 밑줄의 중심, `width`가 밑줄 길이, `height`가 글로우 두께.
  - `shape="dot"` — 아주 작은 포인터 점(밝은 코어 + 부드러운 링).
  
  크기는 0~1000 정규화 값(x는 화면 가로, y는 화면 세로 기준)으로 아주 작게도 지정할 수 있어(화면에서 최소 8 dp 보장) 작은 글자·작은 아이콘도 정확히 감쌀 수 있고, 작은 도형은 스트로크 두께가 자동으로 얇아집니다. `(x, y)`는 항상 도형의 중심이며 `tap`과 같은 `norm/1000 × (px − 1)` 식으로 픽셀을 계산합니다. circle·dot은 `width` 하나만 주면 화면 픽셀 기준 정원(기본 40 dp/12 dp), box는 기본 88×40 dp, underline은 길이 기본 110 dp·두께 기본 5 dp(최대 10 dp)이며, `ui_elements`의 `center [x, y]`와 `w`·`h`를 그대로 넣으면 대상에 딱 맞습니다. 오버레이 창은 강조 영역이 목표 픽셀에 정확히 오도록 4 dp 창 패딩·라벨 높이·라벨 이동 여백을 regionOffset으로 빼서 배치하고, 화면 가장자리에서도 창만 화면 밖으로 나갈 수 있게 해 강조 영역을 밀지 않습니다(라벨은 위 공간이 없으면 아래로 뒤집히고 좌우로 넘치면 안쪽으로 이동). 배치 후 `getLocationOnScreen`으로 상태바·컷아웃 인셋에 의한 밀림을 확인해 차이만큼 보정합니다. `clear_previous`는 기본 `false`라서 `highlight_screen`을 연달아 호출하면 최대 6개까지 화면에 동시에 쌓이며 한도를 넘으면 오래된 것부터 사라집니다. 각 표시는 `duration_ms`(기본 5초, 최대 15초) 뒤 자동 페이드 아웃되고, `clear_previous=true`면 기존 표시를 모두 지우고 새로 표시하며, `clear_highlights`는 표시 중인 하이라이트를 모두 즉시 지웁니다.
- **실시간 자막** — 내 말(`inputTranscription`)과 AI 답변(`outputTranscription`)을 같은 턴은 자연스럽게 이어 붙이고 `turnComplete`마다 새 턴으로 구분합니다. 버튼·헤더 없는 옵시디언 반투명 자막 버블이 평소에는 숨겨져 있다가 발화가 들어오면 페이드 인되고, 턴이 끝나 재생이 완료된 뒤(또는 마지막 자막 수신 후) 약 2.0초가 지나면 자동으로 페이드 아웃됩니다. 다시 말하면 타이머를 취소하고 즉시 다시 표시합니다.
- **유체 엣지 글로우 · 상시 커서 · 하단 AI 배지** — 세션 동안 화면 네 변이 물 흐르듯 은은하게 빛납니다. **전체 화면 오버레이 창은 쓰지 않습니다**: 엣지 글로우는 화면 끝 16 dp 띠만 덮는 상·하·좌·우 4개의 직선 스트립 창과 모서리 창 4개로 이뤄지며 서로 1 px도 겹치지 않습니다. 모서리 창은 모서리마다 **실제 화면 곡률**을 그대로 따릅니다 — API 31+ `Display.getRoundedCorner(position)`의 모서리별 반지름과 원의 중심 좌표를 함께 사용하고(각진 폰의 0~6 dp 곡률은 확대하지 않고 그대로, 강제 최소값 없음, 창 크기만 글로우 띠 이상 유지), 시스템이 아무 정보도 주지 않으면 부착된 모서리 창의 `WindowInsets.getRoundedCorner(position)`을 한 번 더 조회하며, 그래도 없을 때만(또는 API 30 이하) 18 dp로 폴백합니다. 글로우 바깥 경계는 화면 물리 경계에서 1.5 dp 안쪽으로 인셋되어(코너 호의 바깥 경계 반지름 = `max(0, 모서리 반지름 - 1.5 dp)`, 직선 스트립도 같은 1.5 dp 안쪽에서 시작) 베젤·디스플레이 라운드 마스크에 잘리지 않고 안쪽에 딱 붙어 돌아갑니다. 코너 창 크기는 `max(모서리 반지름, 인셋 + 16 dp)`를 정수 px로 맞춰 스트립 창과 1 px 틈·겹침 없이 맞물립니다. 반지름이 0이거나 인셋보다 작으면 인셋 위치의 깔끔한 직각(L자) 코너가 됩니다. API 34+에서 시스템이 실제 사용자 정의 디스플레이 외곽선(`WindowInsets.getDisplayShape()`)을 주면 검증된 경로로 정확히 그 모양을 따라 안쪽에만 그립니다. API 30+의 모든 오버레이 창은 fit 인셋을 끄고(`setFitInsetsTypes(0)`, `setFitInsetsSides(0)`, `setFitInsetsIgnoringVisibility(true)`) 배치되므로 상태바·내비게이션 바가 글로우 창을 밀거나 잘라내지 않습니다(하단 자막·배지 창은 내비게이션 바 인셋을 직접 더합니다). 또 배치 후 8개 글로우 창의 실제 화면 좌표를 `getLocationOnScreen()`으로 확인해 시스템이 창을 밀었으면 그만큼 보정합니다. 색 흐름은 네 변 모두 같은 둘레 함수를 따르도록 둘레 좌표가 감소하는 아래·왼쪽 스트립의 그라디언트 방향·위상을 뒤집어 네 모서리까지 색 물결이 끊김 없이 이어집니다. 색은 테두리 전체를 따라 시계 방향으로 천천히 흐릅니다: 스카이블루 `#3B82F6` → 시안 `#38BDF8` → 라벤더 블루 `#60A5FA` 주기 팔레트를 화면 둘레에 타일링하고 단일 위상 애니메이터가 약 22 fps로 흘려서 스트립과 모서리가 하나의 연속된 물결을 이룹니다. 숨쉬기/번쩍임은 하드웨어 `View.alpha` 속성만 바꿉니다(대기/듣는 중 약 3.6초, AI 말하기·도구 실행 중 약 1.05초 주기, 커서 이동·탭·스와이프 순간 짧은 번쩍임 — 컨트롤러의 단일 `ValueAnimator`가 8개 글로우 창에 동시 적용). 모든 창에 `FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS`와 `layoutInDisplayCutoutMode`(API 30+ `ALWAYS`, API 28~29 `SHORT_EDGES`)를 적용해 상단 펀치홀·상태바·하단 내비게이션 바 끝까지 잘리지 않습니다. 커서는 64 dp × 64 dp 소형 창(창 자체를 `WindowManager.updateViewLayout`으로 이동), 자막 버블·하단 AI 배지·하이라이트는 내용 크기에 맞춘 소형 창입니다. 접근성 서비스가 연결돼 있으면 그 서비스의 `WindowManager`로 `TYPE_ACCESSIBILITY_OVERLAY` **신뢰 창**을 만들어, Android 12+ InputDispatcher의 untrusted touch 차단(같은 UID `TYPE_APPLICATION_OVERLAY` 창들의 합산 불투명도 `1 - ∏(1 - alpha)`가 0.8 초과면 터치 폐기)과 삼성 One UI의 "최신 버전의 안드로이드에 최적화되어 있지 않습니다 / 화면 터치가 지연되거나 인식되지 않을 수 있습니다" 경고가 원천적으로 발생하지 않습니다. 모든 오버레이 창은 `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL`에 창 `alpha` 0.75f를 유지하므로, AI가 말하거나 조작하는 중에도 사용자의 터치는 항상 아래 앱으로 그대로 전달됩니다. 커서는 `tap`·`tap_text` 때 목표 지점까지 약 220 ms 이징으로 이동한 뒤 클릭 바운스와 원형 리플을 보여 주고, `swipe` 때는 시작점에서 끝점까지 이동합니다. 세션 동안 화면 하단 중앙(내비게이션 바 위)에는 현재 사용 중인 AI를 알려 주는 옵시디언 캡슐 배지(`Gemini가 사용 중` / 모델 ID에 `gpt`·`openai`·`chatgpt`가 있으면 `ChatGPT가 사용 중`, `claude`·`anthropic`이 있으면 `Claude가 사용 중`, 온디바이스면 `Local LLM이 사용 중`)가 상시 표시되며, 자막 버블은 배지와 겹치지 않는 위치(위쪽)에 나타납니다.
- **채팅(텍스트) 입력** — 말을 못 하는 상황이나 마이크를 끈 상태에서도 글자로 명령할 수 있습니다. 실행 중인 앱 화면의 상태 카드에 **채팅 입력창("메시지 입력…") + 보내기 버튼**이 나타나고, 보낸 메시지는 Gemini Live API의 `clientContent`(user turn, `turnComplete: true`)로 전송되며 사용자 자막·오버레이에도 잠깐 표시됩니다. 포그라운드 알림은 `DecoratedCustomViewStyle`로 감싸 커스텀 카드 아래 시스템 표준 액션 영역에 **`💬 메시지 보내기`** `RemoteInput` 답장 버튼(`ACTION_SEND_TEXT`)이 표시되며, 알림창에서 바로 입력해 보내면 서비스가 `sendUserText()`로 전달하고 알림을 다시 갱신합니다.
- **알림 컨트롤** — `DecoratedCustomViewStyle` 위에 커스텀 `RemoteViews`(상태 점·`Sky Agent` 타이틀·현재 상태 문구·`마이크 끄기`/`마이크 켜기`·`중지` 칩)를 얹은 포그라운드 알림이라, 알림을 펼치면 그 아래 시스템 표준 액션 영역에 `💬 메시지 보내기`(`RemoteInput`) 버튼이 함께 나타납니다. 다른 앱을 쓰는 중에도 알림창에서 바로 음소거·중지·채팅 메시지 전송을 할 수 있고, 음소거 상태가 바뀌면 라벨·색·상태 문구가 즉시 갱신됩니다. 커스텀 영역은 투명 배경과 라이트/다크(`values`/`values-night`) 색상 리소스(`@color/notif_title`·`@color/notif_status`)를 써서 라이트/다크 테마 모두에서 자연스럽게 보입니다.
- **화면 구성** — Neutral Obsidian 다크 테마(배경 `#09090B`, 카드 `#121215`, 뮤티드 블루 `#3B82F6` 액센트)에 이모지 대신 직접 그린 미니멀 벡터 글리프와 바운스 없는 절제된 모션을 사용합니다. 앱을 처음 실행하면 마이크·알림 시스템 권한 팝업을 바로 띄우고, 이어서 다른 앱 위에 표시(오버레이) → 접근성 설정 화면을 차례로 열어 바로 켤 수 있게 유도합니다(앱 진입 1회당 한 번씩만 자동 유도, `onResume`마다 상태 갱신). 필수 권한 4가지(마이크, 알림[Android 13+], 다른 앱 위에 표시, 접근성)가 모두 허용되면 권한 카드와 사용 방법 안내가 화면에서 완전히 사라지고 **API 설정 카드(API 키·모델)와 시작하기 버튼**만 깔끔하게 남으며, 실행 중에는 상태·음소거·중지 카드가 표시됩니다. 대화 기록·도구 기록 같은 로그는 표시하지 않습니다.
- **안정성** — 시작 경로와 오버레이·엣지 글로우 동작을 예외로부터 보호하고, 커스텀 알림을 표시할 수 없으면 기본 알림으로 자동 폴백합니다. 치명적 예외가 발생하면 마지막 오류를 `filesDir/last_crash.txt`와 앱의 "최근 오류" 카드에 남기며, 세션이 정상 연결되면 지웁니다.

## 사용법 (권한 허용 순서)

1. 앱을 처음 실행하면 **마이크 · 알림** 시스템 권한 팝업이 바로 뜨고 → **다른 앱 위에 표시(오버레이)** 설정 화면 → **접근성 서비스**(`Sky Agent 화면 제어`) 설정 화면이 차례로 열립니다(한 번씩만 자동으로 열리며, 거절했거나 뒤로 닫았다면 남아 있는 **권한** 카드의 버튼으로 다시 켤 수 있습니다).
2. `실행 모드` 카드에서 모드를 고릅니다: **Gemini Live (API)**(Gemini API 키 입력 후 모델 선택 박스에서 `gemini-live-1`(권장 · 최신), `gemini-4-live`, `gemini-3.8-live`, `gemini-3.8-live-extended-thinking`, `gemini-3.1-flash-live-preview`, `gemini-2.5-flash-native-audio-preview-12-2025` 또는 **직접 입력**) 또는 **로컬 LLM (온디바이스)**(`로컬 모델` 탭에서 모델을 내려받고 **사용하기** → CPU/GPU 선택). Gemini API 키와 모델은 **저장**을 누르면 암호화 저장됩니다.
3. 네 가지 권한이 모두 허용되면 권한 카드·사용 방법 안내가 사라지고 API 설정 카드와 **시작하기** 버튼만 남습니다.
4. **시작하기** → 시스템 화면 공유 동의 팝업에서 `지금 시작`.
   - 다른 앱으로 가서 말로 명령하면, 에이전트가 화면을 보며 도구를 호출해 대신 조작합니다(여러 단계가 필요한 요청도 중간에 멈추지 않고 목표가 완료될 때까지 이어서 실행합니다).
   - 상단 알림창에서 `마이크 끄기`/`마이크 켜기`와 `중지`를 바로 누를 수 있고, 알림을 펼치면 `💬 메시지 보내기`로 글자를 입력해 AI에게 보낼 수 있습니다(상태 점·현재 상태 문구도 함께 갱신).
   - 실행 중 다시 앱에 들어오면 상태 점·상태 문구와 `음소거`/`중지` 버튼이 보입니다.

> 팁: 폰 스피커와 마이크가 서로를 들을 수 있으므로 이어폰(유선/블루투스)을 쓰면 인식이 더 정확합니다. 앱은 통화 모드를 쓰지 않고 `VOICE_RECOGNITION` 입력과 서버 자동 VAD 바지인으로 대화합니다.

## 권한

- `INTERNET` — Gemini Live API WebSocket, 모델 다운로드.
- `RECORD_AUDIO` — 마이크 입력(알림 권한과 함께 런타임에 요청).
- `POST_NOTIFICATIONS` — 포그라운드 서비스 알림.
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `FOREGROUND_SERVICE_MICROPHONE` — 실행 중 화면 캡처와 마이크 사용.
- `SYSTEM_ALERT_WINDOW` — 플로팅 오버레이(엣지 글로우·자막 버블·커서·하단 AI 배지·하이라이트). 설정 화면에서 허용.
- `QUERY_ALL_PACKAGES` — `open_app` 도구가 설치된 앱을 찾을 때 사용.
- **접근성 서비스** — 설정 → 접근성에서 `Sky Agent 화면 제어`를 켜야 탭·제스처를 실행할 수 있음.
- **화면 공유** — 시작할 때 시스템 MediaProjection 동의 팝업을 승인.

## 동작 구조 (Gemini Live API)

- WebSocket: `wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=API_KEY`
- 모델: 기본 `gemini-live-1` (`BidiGenerateContent`, 출력 오디오 전용 `responseModalities: ["AUDIO"]`, 128K 컨텍스트). 앱 모델 선택창에 위 무료 Live 프리셋 6종이 짧은 설명과 함께 나오며, 그 밖의 모델 ID도 직접 입력할 수 있습니다.
- 세션 설정(`setup`): 시스템 프롬프트(한국어 음성 인식·좌표 기준 지침 포함), 입력/출력 오디오 전사(`inputAudioTranscription`/`outputAudioTranscription`), `activityHandling: START_OF_ACTIVITY_INTERRUPTS`(바지인), 자동 VAD(`prefixPaddingMs` 400 ms, `silenceDurationMs` 500 ms), 함수 선언 도구 12종.
- 입력: `realtimeInput.audio`(16 kHz PCM), `realtimeInput.video`(JPEG), `realtimeInput.audioStreamEnd`
- 출력: `serverContent`의 24 kHz PCM 오디오, `inputTranscription`/`outputTranscription`, `interrupted`, `turnComplete`, `toolCall.functionCalls`, `toolCallCancellation`
- 도구 결과는 `toolResponse.functionResponses`로 `{status, retryable, message}` 형태로 반환합니다.

## 프로젝트 구조

```
app/src/main/java/com/skyagent/app/
  MainActivity.kt                 Compose 온보딩/상태 화면 + 상단 세그먼트 탭(에이전트 | 로컬 모델) + 실행 모드 카드
  LocalModelsScreen.kt            별도 로컬 모델 다운로드·저장 공간 창 (v1.1.0)
  AgentState.kt                   UI ↔ 서비스 공유 상태(StateFlow)
  SkyAgentApp.kt                  NotificationChannel 생성 + 미처리 예외 기록
  settings/SecureSettings.kt      EncryptedSharedPreferences (Gemini 키·실행 모드·로컬 모델 설정)
  local/LocalLlmEngine.kt         MediaPipe tasks-genai 0.10.35 온디바이스 LLM 엔진
  local/LocalAgentController.kt   로컬 루프: SpeechRecognizer(부분 인식) → 선제 실행 → JSON 도구 루프 → TTS(에코 쿨다운)
  local/LocalModelsRepository.kt  모델 목록·Range 이어받기 다운로드·SAF 가져오기·커스텀 URL·선택 관리
  live/LiveProtocol.kt            setup/도구 선언 JSON 규격
  live/GeminiLiveClient.kt        OkHttp WebSocket 클라이언트
  audio/AudioStreamer.kt          16kHz 마이크 스트리밍 + AcousticEchoCanceler/NoiseSuppressor
  audio/AudioPlayer.kt            24kHz 재생 (바지인 interrupted 시 즉시 flush)
  audio/FullDuplexAudioRouter.kt  마이크 실시간 라우터 + 소프트웨어 self-echo 게이트 (AI 발화 + 400ms 잔향)
  capture/ScreenCapturer.kt       MediaProjection 1 FPS JPEG
  capture/ScreenMetrics.kt        전체 화면·캡처 크기·회전 계산
  accessibility/SkyAccessibilityService.kt  제스처/노드/앱 실행
  tools/ToolExecutor.kt           toolCall / runDirect(선제 실행) → 백그라운드 실행 → toolResponse, 선제 중복 방지
  tools/SpeculativeCommandRunner.kt  v1.1.1 부분 인식 절 파서 + 말 끝나기 전 선제 실행 엔진
  overlay/OverlayController.kt    엣지 글로우/발화 자막 버블/커서/하단 AI 배지/하이라이트 오버레이 관리
  overlay/EdgeGlowView.kt         유체 엣지 글로우 (직선 스트립 4개, 둘레 색 흐름)
  overlay/CornerGlowView.kt       유체 코너 글로우 (모서리별 실제 곡률 추종)
  overlay/HighlightOverlayView.kt highlight_screen 원/타원·박스·밑줄·점 + 라벨
  overlay/ClickCursorView.kt      상시 커서 + 탭/스와이프 모션
  service/SkyForegroundService.kt 세션 오케스트레이션(FGS) + 커스텀 RemoteViews 알림
app/src/main/res/layout/notification_sky_agent.xml  커스텀 알림 레이아웃
```

## 빌드

- 로컬: JDK 17 + Android SDK(compileSdk 34) 환경에서 `./gradlew assembleDebug`
- CI: `.github/workflows/build-apk.yml` — push 시 JDK 17, Gradle Wrapper(8.7), AGP 8.5.2, Kotlin 2.0.20으로 빌드하고 `SkyAgent-debug-apk` 아티팩트로 `SkyAgent-debug.apk`를 업로드합니다.
- v1.1.1(`versionCode 18`): 말 끝나기 전 선제 실행(`SpeculativeCommandRunner`), 로컬 서버 모드 삭제, 온디바이스 로컬 LLM 수정(토큰 예산·헤더 검증·SpeechRecognizer 워치독/오류 표시), self-echo 차단(AEC + NoiseSuppressor + 소프트웨어 게이트 + TTS 쿨다운).
- v1.1.0(`versionCode 17`): `com.google.mediapipe:tasks-genai:0.10.35`(AAR minSdk 21, `arm64-v8a` 네이티브 라이브러리 포함) 추가, `ndk { abiFilters }`를 `arm64-v8a`로 제한.
- 디버그 빌드는 저장소에 포함된 고정 디버그 키스토어 `app/skyagent-debug.p12`(별칭 `skyagent`, 비밀번호 `android`)로 서명되어, 새 빌드를 기존 설치본 위에 덮어쓰기 업데이트할 수 있습니다.
- 릴리스 APK는 GitHub Releases 페이지에 `SkyAgent-v<버전>-debug.apk` 이름으로 게시됩니다.
