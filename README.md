# Sky Agent (Android)

Gemini Live API(BidiGenerateContent WebSocket) 기반의 실시간 화면 공유 · 양방향 음성 · 안드로이드 제어 어시스턴트 앱.
Kotlin + Jetpack Compose로 작성했으며, GitHub Actions에서 `./gradlew assembleDebug`로 APK를 빌드합니다.

## v1.0.1 재빌드 (versionCode 3)

- **업데이트 설치 불가 수정**: 저장소에 고정 디버그 키스토어 `app/skyagent-debug.p12`(별칭 `skyagent`, 비밀번호 `android`, PKCS12)를 포함하고 `app/build.gradle.kts`의 debug `signingConfigs`가 이 파일을 쓰도록 고정했다. 이제 모든 CI 빌드가 같은 서명 키로 서명되어 기존 설치본 위에 덮어쓰기 업데이트(adb install -r / 패키지 설치)가 가능하다.
  - 주의: 이 고정 키 이전에 배포된 v1.0.0·v1.0.1(임시 CI 키 서명) 위에는 한 번 삭제 후 설치해야 하며, 이 빌드부터는 업데이트 설치가 된다.
- **모델 발화 중 사용자 말 입력 누락 수정 (풀듀플렉스)**: `FullDuplexAudioRouter`를 추가해 모델 턴(오디오·툴콜)과 재생 중에는 마이크 입력을 서버로 보내지 않고 로컬에 버퍼링(로컬 VAD + 400ms 프리롤)했다가 `turnComplete` + 재생 종료 직후 20ms 실시간 간격으로 이어서 전송한다. 모델 말은 끊지 않고(`activityHandling: NO_INTERRUPTION`) 다음 턴으로 사용자 발화가 반드시 전달된다. 오디오는 `MODE_IN_COMMUNICATION` + `USAGE_VOICE_COMMUNICATION` 재생 + `VOICE_COMMUNICATION` 입력 + 하드웨어 AEC로 통신 경로에 맞췄고, `inputTranscription` 수신·버퍼링/리플레이 로그를 남긴다.
- **화면 비율·좌표 인식 수정**:
  - 화면 크기 기준을 `WindowManager.maximumWindowMetrics.bounds`(API 30+) / `Display.getRealSize()`로 통일해 캡처와 접근성 좌표가 같은 기기 전체 화면(상태바·내비게이션바 포함)을 쓴다.
  - 캡처는 실제 `image.width/height`와 `rowStride` 패딩을 정확히 crop하고, 가로·세로 같은 배율(짧은 변 720px)로 축소한다.
  - 회전·리사이즈 시 `MediaProjection.Callback.onCapturedContentResize`(API 34+)와 1초 주기 크기 확인으로 `VirtualDisplay`/`ImageReader`를 새 크기로 다시 맞춰 레터박스·왜곡을 없앴다. Android 14+에서는 `MediaProjectionConfig.createConfigForDefaultDisplay()`로 항상 전체 화면 캡처를 요청한다.
  - 시스템 프롬프트에 현재 캡처 이미지 크기(`captureWidth×captureHeight`)와 기기 화면 크기(`screenWidth×screenHeight`)를 명시하고, `generationConfig.mediaResolution = MEDIA_RESOLUTION_HIGH`로 화면 글씨 인식률을 높였다. `get_ui_tree` 결과에도 현재 `captureWidth/captureHeight`를 포함한다.
- **클릭 위치 커서·리플 이펙트**: `ClickCursorView`(터치 불가 오버레이: `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS`)를 추가해 `tap`·`tap_text`·`swipe` 실행 시 실제 화면 좌표에 화이트/스카이블루 마우스 포인터 + 통통 튀는 원형 리플이 ~550ms 표시된다. 스와이프는 시작점→끝점으로 부드럽게 이동한다.
- **SkyDive 스타일 UI**: 플로팅 오버레이를 24dp 라운드 글래스모피즘 알약(짙은 네이비 반투명 + 스카이블루/민트 포인트)으로 바꾸고 상태 점 펄스·팝, 상태 글씨/자막 박스/버튼 오버슈트 바운스를 넣었다. 메인 Compose 화면도 다크 네이비 + 스카이블루/민트 팔레트, 24dp 라운드 카드, 스프링(`Spring.DampingRatioMediumBouncy`) 버튼 눌림·상태 전환 바운스, 펄스 링으로 다듬었다.

## v1.0.1 변경 사항

- **실시간 자막 강화**: 내 말(`inputTranscription`)과 제미나이 답변(`outputTranscription`)을 같은 턴은 자연스럽게 이어 붙이고, 새 턴은 구분한다. 플로팅 오버레이의 자막 박스(직전 턴 흐리게 + 현재 턴)와 메인 앱의 대화 목록 양쪽에 표시된다.
- **클릭 실패 원인 보완**: ① 좌표계를 0~1000 정규화 좌표로 통일(프롬프트·도구 설명·`get_ui_tree.centerNorm` 모두 동일 기준, 코드에서 실제 해상도로 변환 후 `[0, width-1]`/`[0, height-1]` clamp) ② `tap_text`가 text + contentDescription을 검색하고 `visibleToUser` 확인 후 clickable 노드/부모 `ACTION_CLICK` → 실패 시 중심 좌표 60ms 탭 제스처 폴백 ③ `dispatchGesture` 콜백 대기(`onCompleted`/`onCancelled`/타임아웃)와 실패 원인 반환, 제스처 Mutex 직렬화 ④ 오버레이를 화면 아래쪽 안전 구역에 두고 제스처 중 `FLAG_NOT_TOUCHABLE` 터치 통과.
- **말 끊김 제거**: `activityHandling = NO_INTERRUPTION`, 로컬 RMS 강제 중단 제거, `VOICE_COMMUNICATION` + `AcousticEchoCanceler`로 모델 발화 중에도 마이크 유지.

## 기능

| 기능 | 구현 위치 | 설명 |
| --- | --- | --- |
| 설정/보안 | `settings/SecureSettings.kt` | 앱 안에서 Gemini API 키·모델 ID 입력, `EncryptedSharedPreferences`(AES-256)로 저장. 기본 모델 `gemini-live-1` |
| 실시간 음성 (비중단 대화) | `audio/AudioStreamer.kt`, `audio/AudioPlayer.kt` | `AudioRecord` 16kHz MONO PCM 16-bit 20ms 청크 스트리밍 → `realtimeInput.audio` / `AudioTrack` 24kHz PCM 재생. `VOICE_COMMUNICATION` 입력 소스 + `AcousticEchoCanceler` 사용, 모델 발화 중에도 마이크는 계속 열려 있음. `activityHandling: NO_INTERRUPTION`으로 모델 말을 끊지 않고 사용자 말을 다음 턴에 이어받음(서버 `interrupted:true`일 때만 재생 비움) |
| 실시간 자막 | `AgentState.kt`, `OverlayController.kt`, `MainActivity.kt` | `inputTranscription`(내 말) · `outputTranscription`(AI 답변)을 같은 턴은 이어 붙이고 `turnComplete`마다 새 턴으로 구분. 플로팅 오버레이(하단 자막 박스, 직전 턴 + 현재 턴)와 메인 앱 대화 목록에 실시간 표시 |
| 실시간 화면 공유 | `capture/ScreenCapturer.kt` | `MediaProjection` + Foreground Service로 1 FPS, 가로 최대 720px JPEG(q60) → `realtimeInput.video` |
| 안드로이드 제어 + Function Calling | `accessibility/SkyAccessibilityService.kt`, `tools/ToolExecutor.kt` | `AccessibilityService`로 `open_app`, `tap`, `tap_text`, `swipe`, `input_text`, `press_back`, `press_home`, `get_ui_tree` 도구를 실행. `tap`/`swipe` 좌표는 **0~1000 정규화 좌표**로 통일하고 실제 화면 해상도로 변환·clamp. `tap_text`는 text+contentDescription 검색 → `visibleToUser` 확인 → clickable 노드/부모 `ACTION_CLICK` → 실패 시 중심 좌표 60ms 탭 제스처 폴백. `GestureResultCallback` 완료/취소/타임아웃을 정확히 반환하고 제스처를 Mutex로 직렬화. 오버레이는 제스처 중 `FLAG_NOT_TOUCHABLE`로 터치 통과 |
| 플로팅 오버레이 | `overlay/OverlayController.kt` | `SYSTEM_ALERT_WINDOW` 오버레이(초기 위치 화면 아래쪽 안전 구역, 드래그 가능)로 다른 앱 위에서 상태·실시간 자막 표시, 자막 접기(자막▾), 마이크 음소거(🎤/🔇), 즉시 중지(⏹) |
| 권한 온보딩 UI | `MainActivity.kt` (Compose) | API 키 저장 → 마이크 → 오버레이 → 접근성 서비스 → 화면 공유(시작 버튼에서 동의)를 한 화면에서 순서대로 켜고 시작 |

## 사용법 (권한 허용 순서)

1. 앱 실행 → **Gemini API 키**와 **모델 ID**(기본 `gemini-live-1`)를 입력하고 **저장**.
2. **마이크 · 알림** → `허용` (RECORD_AUDIO, POST_NOTIFICATIONS).
3. **다른 앱 위에 표시(오버레이)** → `켜기` (설정 화면에서 Sky Agent 허용).
4. **접근성 서비스** → `설정 열기` → `Sky Agent 화면 제어` 켜기.
5. **▶ 시작 (화면 공유 허용)** → 시스템 화면 공유 동의 팝업에서 `지금 시작`.
6. 다른 앱으로 가서 말로 명령하면, 에이전트가 화면을 보며 도구를 호출해 대신 조작합니다.
   - 상단 플로팅 바: 상태 점, 🎤 음소거 토글, ⏹ 즉시 중지.
   - 실행 중 다시 앱에 들어오면 `중지` / `음소거` 버튼과 최근 대화·도구 로그를 볼 수 있습니다.

> 팁: 폰 스피커와 마이크가 서로를 들을 수 있으므로 이어폰(유선/블루투스)을 쓰면 인식이 더 정확합니다. 앱은 `VOICE_COMMUNICATION` 입력 소스와 `AcousticEchoCanceler`로 에코를 줄입니다.

## Gemini Live API 규격 (2026-12 기준, 공식 문서 + Gemini 에이전트 교차 확인)

- WebSocket: `wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=API_KEY`
- 모델: **`gemini-live-1`** (GA, 무료 등급 지원, `BidiGenerateContent` 지원, 출력 오디오 전용 `responseModalities: ["AUDIO"]`, 128K 컨텍스트)
  - 대안: `gemini-4-live` (`BidiGenerateContent` 유지, thinking LOW/MEDIUM/HIGH + NON_BLOCKING 도구 조합 버그 보고 있음), 레거시 `gemini-3.8-live` / `gemini-3.1-flash-live-preview` / `gemini-2.5-flash-native-audio-preview-12-2025`
- 첫 메시지 `setup` (camelCase):
  ```json
  {
    "setup": {
      "model": "models/gemini-live-1",
      "generationConfig": { "responseModalities": ["AUDIO"] },
      "inputAudioTranscription": {},
      "outputAudioTranscription": {},
      "systemInstruction": { "parts": [{ "text": "..." }] },
      "realtimeInputConfig": {
        "automaticActivityDetection": {
          "disabled": false,
          "startOfSpeechSensitivity": "START_SENSITIVITY_HIGH",
          "endOfSpeechSensitivity": "END_SENSITIVITY_LOW",
          "prefixPaddingMs": 200,
          "silenceDurationMs": 450
        },
        "activityHandling": "NO_INTERRUPTION"
      },
      "tools": [{ "functionDeclarations": [ /* open_app, tap, tap_text, swipe, input_text, press_back, press_home, get_ui_tree */ ] }]
    }
  }
  ```
- 입력:
  ```json
  { "realtimeInput": { "audio": { "data": "<BASE64_16KHZ_PCM>", "mimeType": "audio/pcm;rate=16000" } } }
  { "realtimeInput": { "video": { "data": "<BASE64_JPEG>", "mimeType": "image/jpeg" } } }
  { "realtimeInput": { "audioStreamEnd": true } }
  ```
- 도구 응답:
  ```json
  { "toolResponse": { "functionResponses": [{ "id": "call_1", "name": "tap", "response": { "status": "ok", "retryable": false, "message": "..." } }] } }
  ```
- 서버 응답: `setupComplete`, `serverContent`(`modelTurn.parts[].inlineData` 24kHz PCM, `outputTranscription`, `inputTranscription`, `interrupted`, `turnComplete`), `toolCall.functionCalls[{id,name,args}]`, `toolCallCancellation.ids`, `goAway.timeLeft`
- `activityHandling: NO_INTERRUPTION`: 모델이 말하는 중 사용자가 말해도 모델 발화를 끊지 않고 계속 재생하며, 사용자 발화는 함께 받아 다음 턴에 이어감
- 서버가 `serverContent.interrupted == true`를 보낸 경우에만 대기 PCM 큐 비우기 + `AudioTrack.pause() → flush() → play()` (로컬 마이크 RMS 감지로는 끊지 않음)

## 프로젝트 구조

```
app/src/main/java/com/skyagent/app/
  MainActivity.kt                 Compose 온보딩/상태 화면
  AgentState.kt                   UI ↔ 서비스 공유 상태(StateFlow)
  SkyAgentApp.kt                  NotificationChannel 생성
  settings/SecureSettings.kt      EncryptedSharedPreferences
  live/LiveProtocol.kt            setup/도구 선언 JSON 규격
  live/GeminiLiveClient.kt        OkHttp WebSocket 클라이언트
  audio/AudioStreamer.kt          16kHz 마이크 스트리밍 + 로컬 VAD
  audio/AudioPlayer.kt            24kHz 재생 (서버 interrupted 시에만 flush)
  capture/ScreenCapturer.kt       MediaProjection 1 FPS JPEG
  accessibility/SkyAccessibilityService.kt  제스처/노드/앱 실행
  tools/ToolExecutor.kt           toolCall → 백그라운드 실행 → toolResponse
  overlay/OverlayController.kt    플로팅 상태바/음소거/중지
  service/SkyForegroundService.kt 세션 오케스트레이션(FGS)
```

## 빌드

로컬: JDK 17 + Android SDK(compileSdk 34) 환경에서 `./gradlew assembleDebug`
CI: `.github/workflows/build-apk.yml` — push 시 JDK 17, Gradle Wrapper(8.7), AGP 8.5.2, Kotlin 2.0.20으로 빌드하고 `SkyAgent-debug-apk` 아티팩트로 `SkyAgent-debug.apk`를 업로드합니다.
