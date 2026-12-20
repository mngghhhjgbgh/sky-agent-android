# Sky Agent (Android)

Gemini Live API(BidiGenerateContent WebSocket) 기반의 실시간 화면 공유 · 양방향 음성 · 안드로이드 제어 어시스턴트 앱.
Kotlin + Jetpack Compose로 작성했으며, GitHub Actions에서 `./gradlew assembleDebug`로 APK를 빌드합니다.

> English documentation is available in the [English](#english) section below.

## v1.0.4 (versionCode 6) — 시작 직후 크래시 긴급 수정

- **크래시 원인**: v1.0.3의 커스텀 포그라운드 알림 레이아웃(`res/layout/notification_sky_agent.xml`)이 상태 점에 `<View>`를 썼는데, `android.view.View`는 `@RemoteView` 화이트리스트에 없어 SystemUI가 알림을 인플레이트하지 못했다(`Class not allowed to be inflated android.view.View`). 그러면 시스템이 `BadForegroundServiceNotificationException` (`Bad notification for startForeground`)으로 앱 프로세스를 메인 스레드에서 즉시 죽여, **"시작하기" 직후 앱이 튕기고 AI가 전혀 동작하지 않았다.**
- **수정**: 알림 레이아웃을 RemoteViews 허용 뷰(`LinearLayout`·`TextView`·`ImageView`)만으로 다시 썼다. 상태 점은 `ImageView` + `setImageViewResource`, 음소거 칩은 미리 만든 두 `TextView`(마이크 끄기/켜기)를 `setViewVisibility`로 전환한다. 리플렉션 `setInt("setBackgroundResource")` 호출도 제거했다.
- **안전장치**:
  - `startForeground`가 실패하면 커스텀 뷰 없는 기본 알림으로 자동 폴백(`buildSimpleNotification`).
  - `onStartCommand`·세션 시작·Live 연결 전체를 `try/catch`로 감싸 메인 스레드 예외로 앱이 죽지 않게 했다. `GeminiLiveClient.connect`의 요청 생성도 보호.
  - `EdgeGlowView`: 셰이더 생성/`onDraw` 예외 보호, NaN·0 크기 방어, 우하단 코너 좌표 초기화 누락 수정, 분리된 창에서는 재드로우 중단.
  - `OverlayController`: 모든 `Handler.post` 작업을 `postSafe`로 감싸 오버레이 예외가 앱을 죽이지 않게 했다.
  - `SkyAgentApp`: `Thread.setDefaultUncaughtExceptionHandler`로 치명적 예외를 `filesDir/last_crash.txt`와 메인 화면의 "최근 오류" 카드에 남긴다(세션이 정상 연결되면 자동 삭제).

### English Summary (v1.0.4, versionCode 6) — startup crash hotfix
- **Root cause**: the v1.0.3 custom foreground notification layout used `<View>` for the status dot. `android.view.View` is not annotated with `@RemoteView`, so SystemUI failed to inflate the notification (`Class not allowed to be inflated android.view.View`), and the system killed the app with `BadForegroundServiceNotificationException` (`Bad notification for startForeground`) right after tapping Start.
- **Fix**: the notification layout now uses only RemoteViews-whitelisted views (`LinearLayout`, `TextView`, `ImageView`) — `ImageView` + `setImageViewResource` for the dot, two pre-built `TextView` chips toggled with `setViewVisibility` for mute, and no reflective `setInt("setBackgroundResource")` calls.
- **Safeguards**: automatic fallback to a plain notification if `startForeground` fails; `try/catch` around `onStartCommand`, session startup and Live connect; hardened `EdgeGlowView` (shader/draw guards, NaN/zero-size guards, missing bottom-right corner center fix) and `OverlayController` (`postSafe`); a default uncaught-exception handler that stores the last crash in `last_crash.txt` and shows it in the app's "최근 오류" card.

## v1.0.3 (versionCode 5)

- **상시 플로팅 컨트롤 바 제거**: 화면 위에 계속 떠 있던 헤더 바(상태 점·자막 접기·음소거·중지 버튼)를 완전히 제거했다. 음소거·중지는 포그라운드 알림과 메인 앱 화면에서 제어한다.
- **DroidPod 스타일 엣지 글로우 (`EdgeGlowView.kt`)**: 세션 활성 중 `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS` 오버레이로 화면 네 변 끝부분(둥근 코너 대응, 실제 화면 코너 반지름 사용)이 스카이블루 `#3B82F6` ~ 시안 `#38BDF8` 그라디언트로 숨 쉬듯 빛난다. 대기/듣는 중(IDLE)은 약 3.6초 주기의 은은한 호흡, AI가 말하거나 툴/클릭을 실행 중(ACTIVE)일 때는 약 1.05초 주기의 더 선명하고 빠른 펄스로 전환되며, 커서 이동·탭·스와이프 순간 짧게 번쩍인다.
- **발화 중에만 뜨는 자막 버블**: 버튼·헤더 없는 옵시디언 반투명 캡슐(`#E60D0D10`, 22dp 라운드, 1dp 12% 화이트 헤어라인, `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE`)만 남겼다. 평소엔 완전히 숨겨져 있다가 `inputTranscription`/`outputTranscription` 자막이 들어오면 부드럽게 페이드 인되고, `turnComplete` + `AudioPlayer` 재생 완료 후 또는 마지막 자막 수신 후 약 2.0초가 지나면 자동으로 페이드 아웃되어 화면에서 완전히 사라진다. 다시 말하거나 AI가 말하면 타이머를 취소하고 즉시 다시 표시한다.
- **커스텀 RemoteViews 알림 (`res/layout/notification_sky_agent.xml`)**: 앱 UI(옵시디언 다크 `#121215` 카드 + `#14FFFFFF` 헤어라인 + 뮤티드 블루 `#3B82F6` 포인트)와 통일된 알림. 왼쪽에 상태 점(`#10B981`/`#3B82F6`, 음소거 `#71717A`)·`Sky Agent` 타이틀·현재 상태 서브텍스트, 오른쪽에 둥근 칩 버튼 `마이크 끄기`↔`마이크 켜기`(`#1A1A1F` + 블루/레드 포인트)와 `중지`(`#26EF4444` + `#F87171`)를 배치했다. `PendingIntent`로 `ACTION_TOGGLE_MUTE`/`ACTION_STOP`에 연결되고, 음소거 상태가 바뀔 때마다 즉시 `NotificationManager.notify`로 라벨·색·상태 문구가 갱신된다.
- **메인 화면 정리**: 상태 카드에서 실시간 대화 기록과 최근 도구 기록을 제거하고, 상태 점·상태 텍스트·실행 중 제어 버튼(음소거/중지)만 남겼다.

### English Summary (v1.0.3, versionCode 5)
- **Removed the persistent floating control bar** (status dot, subtitle toggle, mute, stop). Mute and stop are now controlled from the foreground notification and the main app screen.
- **DroidPod-style edge glow** (`EdgeGlowView.kt`): a full-screen, 100% touch-through overlay (`FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS`) paints a sky-blue `#3B82F6` → cyan `#38BDF8` glow around all four screen edges with rounded-corner support. It breathes softly (~3.6 s) while idle/listening and pulses brighter and faster (~1.05 s) while the AI is speaking or a tool/click is executing; cursor moves, taps and swipes add a brief flash.
- **Speech-only subtitle bubble**: a button-less obsidian translucent capsule that stays fully hidden until user/AI transcription arrives, fades in, and automatically fades out and disappears about 2.0 s after the turn completes and audio playback finishes (or after the last subtitle). New speech cancels the timer and shows it immediately.
- **Custom RemoteViews notification** (`res/layout/notification_sky_agent.xml`) in the same Neutral Obsidian style: status dot, title, live status subtext, rounded chip buttons `마이크 끄기`/`마이크 켜기` and `중지` wired to `ACTION_TOGGLE_MUTE`/`ACTION_STOP` via `PendingIntent`s. Labels, accent color and status text update immediately on every mute change.
- **Main screen cleanup**: removed the conversation log and recent tools log from the status card; only the status dot, status text, and mute/stop controls remain while running.

## v1.0.2 (versionCode 4)

- **통화 모드 완전 제거 (“전화 중” 표시 없음)**: `AudioManager.MODE_IN_COMMUNICATION`, `setCommunicationDevice`, `isSpeakerphoneOn`, `USAGE_VOICE_COMMUNICATION`, `MODIFY_AUDIO_SETTINGS` 권한을 모두 제거했다. `AudioManager`는 건드리지 않고(MODE_NORMAL 유지), `AudioTrack`은 `USAGE_MEDIA` / `CONTENT_TYPE_SPEECH`로 재생해 시스템이 전화 통화 중으로 표시하지 않고 통화 대역폭 제한도 없다.
- **한국어 음성 인식 개선**:
  - `AudioRecord`를 `MediaRecorder.AudioSource.VOICE_RECOGNITION`(실패 시 `MIC`)으로 열어 통화 대역폭(협대역) 제한 없이 16kHz 모노 16-bit little-endian PCM을 받는다.
  - `FullDuplexAudioRouter`: 평상시에는 지연 없는 direct pass-through. 모델 발화 중 버퍼링한 사용자 발화는 `turnComplete` + 재생 종료 후 **앞 200ms 무음 → 발화(20ms/프레임 실시간 페이싱) → 뒤 400ms 무음**(발화가 이미 끝난 경우)으로 내보내 서버 VAD가 문장 경계를 깔끔하게 잡는다. 프리롤 500ms, VAD 임계값 보수적 조정, 발화가 1.5초 이상 멈춰 `capturing`이 닫혀도 utterance를 게이트 해제까지 보존해 입력 유실을 막았다.
  - `LiveProtocol` 시스템 프롬프트에 “사용자는 주로 한국어로 말한다. 한국어 음성을 정확히 받아들이고 자연스러운 한국어로 답하라”를 명시하고 VAD `prefixPaddingMs`를 400ms로 늘렸다.
- **상시 표시 마우스 커서 + 모션**:
  - 세션이 시작되면 터치 불가 커서 오버레이(`FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS`)가 화면 중앙 부근에 계속 떠 있으며, 평상시에는 은은하게 숨 쉬는(브리딩) 대기 모션을 한다.
  - `tap`/`tap_text`: 현재 위치에서 목표 지점까지 약 **220ms** `FastOutSlowIn`(`PathInterpolator(0.4, 0, 0.2, 1)`) 이징으로 미끄러져 이동한 뒤 실제 클릭이 실행되고, 클릭 순간 커서가 톡 눌리는 바운스 + 원형 리플 2겹이 퍼진다. 커서는 그 자리에서 사라지지 않고 계속 떠 있다.
  - `swipe`: 현재 위치 → 시작점 이동(150ms) → 시작점 터치 다운 이펙트 → 실제 스와이프 시간에 맞춰 커서가 드래그(궤적 선 + 꼬리 점) → 끝점에서 놓기 리플 + 바운스.
  - 세션 종료(`⏹`) 시 커서 오버레이까지 깔끔히 제거.
- **UI 전면 리디자인 (제미나이 디자인 상담 반영)**: “밤티” 피드백에 맞춰 네온 네이비 + 이모지 + 오버슈트 바운스를 걷어내고 **Neutral Obsidian** 다크 디자인으로 정리했다.
  - 팔레트: 배경 `#09090B`, 카드 `#121215`, 내부 박스/입력필드 `#1A1A1F`, 세컨더리 버튼 `#27272A`, 헤어라인 보더 `#14FFFFFF`, 텍스트 `#F4F4F5` / `#A1A1AA` / `#71717A`, 절제된 단일 액센트 뮤티드 블루 `#3B82F6`(LIVE·사용자 라벨에만), 성공 `#10B981`, 경고 `#F59E0B`, 위험 `#EF4444`.
  - 메인 화면(`MainActivity.kt`): `SurfaceCard` 20dp 라운드 + 1dp 8% 화이트 보더, 20dp 화면 여백 / 14dp 섹션 간격 / 20dp 카드 패딩, 타이틀 24sp SemiBold(-0.5sp 자간), 섹션 헤더 14sp SemiBold, 본문 14sp/20sp 행간. 이모지를 전부 제거하고 Canvas로 그린 미니멀 벡터 글리프(재생·중지·마이크·마이크 끔·체크·셰브론)로 대체. 권한 행은 켜지면 초록 `CheckCircle` 아이콘만, 꺼져 있으면 단일 액션 칩 버튼으로 통합. 하단 CTA는 화이트 고대비 버튼(54dp·16dp 라운드)으로 바꿔 대기 펄스 제거, 실행 중에는 작은 인디케이터만. 긴 사용법 문단은 접이식 “사용 방법”으로 숨김.
  - 플로팅 오버레이(`OverlayController.kt`): 90% 옵시디언 블랙 `#E60D0D10` + 1dp 12% 화이트 보더의 캡슐(24dp, 자막 펼침 시 20dp), 상태 점 16dp·점 지름 3.5dp, 1.8초의 은은한 펄스 링. 칩 버튼은 40dp 터치 영역의 원형 벡터 글리프 버튼(자막 셰브론 / 마이크·마이크 끔 / 중지)으로 교체, 자막 박스는 별도 테두리 없이 헤어라인 구분선과 타이포 위계(직전 11sp `#71717A`, 나 12sp `#A1A1AA`, Sky 13sp `#F4F4F5`)로 정리.
  - 모션: 누름 0.97 `DampingRatioNoBouncy`/`StiffnessHigh`, 카드 크기 변화 `StiffnessMediumLow` 무바운시, 자막 등장은 페이드 + 4dp 상승(180ms Decelerate), 오버레이 등장도 오버슈트 없이 220ms 페이드/상승. 커서는 화이트 본체 + 1.4dp 다크 스트로크(`#CC09090B`) + 뮤티드 블루 리플.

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
| 실시간 음성 (비중단 대화) | `audio/AudioStreamer.kt`, `audio/AudioPlayer.kt`, `audio/FullDuplexAudioRouter.kt` | `AudioRecord` `VOICE_RECOGNITION` 16kHz MONO PCM 16-bit LE 20ms 청크 스트리밍 → `realtimeInput.audio` / `AudioTrack` `USAGE_MEDIA` 24kHz PCM 재생(통화 모드 없음). 모델 발화 중 마이크 입력은 로컬 버퍼링 후 무음 패딩·실시간 페이싱으로 리플레이. `activityHandling: NO_INTERRUPTION`으로 모델 말을 끊지 않고 사용자 말을 다음 턴에 이어받음(서버 `interrupted:true`일 때만 재생 비움) |
| 실시간 자막 | `AgentState.kt`, `OverlayController.kt` | `inputTranscription`(내 말) · `outputTranscription`(AI 답변)을 같은 턴은 이어 붙이고 `turnComplete`마다 새 턴으로 구분. v1.0.3: 버튼 없는 자막 전용 버블이 발화 중에만 페이드 인되고, 말이 끝나면(재생 완료 후 또는 마지막 자막 후 약 2.0초) 자동으로 페이드 아웃 |
| 실시간 화면 공유 | `capture/ScreenCapturer.kt` | `MediaProjection` + Foreground Service로 1 FPS, 가로 최대 720px JPEG(q60) → `realtimeInput.video` |
| 안드로이드 제어 + Function Calling | `accessibility/SkyAccessibilityService.kt`, `tools/ToolExecutor.kt` | `AccessibilityService`로 `open_app`, `tap`, `tap_text`, `swipe`, `input_text`, `press_back`, `press_home`, `get_ui_tree` 도구를 실행. `tap`/`swipe` 좌표는 **0~1000 정규화 좌표**로 통일하고 실제 화면 해상도로 변환·clamp. `tap_text`는 text+contentDescription 검색 → `visibleToUser` 확인 → clickable 노드/부모 `ACTION_CLICK` → 실패 시 중심 좌표 60ms 탭 제스처 폴백. `GestureResultCallback` 완료/취소/타임아웃을 정확히 반환하고 제스처를 Mutex로 직렬화. 오버레이는 제스처 중 `FLAG_NOT_TOUCHABLE`로 터치 통과 |
| 엣지 글로우 · 자막 버블 · 상시 커서 | `overlay/OverlayController.kt`, `overlay/EdgeGlowView.kt`, `overlay/ClickCursorView.kt` | `SYSTEM_ALERT_WINDOW` 터치 통과 오버레이. v1.0.3: 상시 플로팅 헤더 바 제거, 화면 네 변 엣지 글로우(대기/듣는 중 은은한 호흡, 말하는 중/툴·클릭 실행 중 선명한 빠른 펄스), 발화 중에만 뜨는 자막 버블. 화면 중앙에 상시 브리딩 커서가 떠 있고 `tap`/`tap_text` 시 220ms 이징 이동 → 클릭 바운스+리플, `swipe` 시 시작점→끝점 드래그 궤적을 표시. 음소거/중지는 커스텀 알림(`notification_sky_agent.xml`)과 메인 화면에서 제어 |
| 권한 온보딩 UI | `MainActivity.kt` (Compose) | API 키 저장 → 마이크 → 오버레이 → 접근성 서비스 → 화면 공유(시작 버튼에서 동의)를 한 화면에서 순서대로 켜고 시작 |

## 사용법 (권한 허용 순서)

1. 앱 실행 → **Gemini API 키**와 **모델 ID**(기본 `gemini-live-1`)를 입력하고 **저장**.
2. **마이크 · 알림** → `허용` (RECORD_AUDIO, POST_NOTIFICATIONS).
3. **다른 앱 위에 표시(오버레이)** → `켜기` (설정 화면에서 Sky Agent 허용).
4. **접근성 서비스** → `설정 열기` → `Sky Agent 화면 제어` 켜기.
5. **▶ 시작 (화면 공유 허용)** → 시스템 화면 공유 동의 팝업에서 `지금 시작`.
6. 다른 앱으로 가서 말로 명령하면, 에이전트가 화면을 보며 도구를 호출해 대신 조작합니다.
   - 상단 알림창의 커스텀 알림에서 `마이크 끄기`/`마이크 켜기`와 `중지`를 바로 누를 수 있습니다(상태 점·현재 상태 문구도 함께 갱신).
   - 실행 중 다시 앱에 들어오면 상태 점·상태 문구와 `음소거` / `중지` 버튼이 보입니다. (v1.0.3부터 대화 기록·최근 도구 목록은 표시하지 않습니다.)

> 팁: 폰 스피커와 마이크가 서로를 들을 수 있으므로 이어폰(유선/블루투스)을 쓰면 인식이 더 정확합니다. 앱은 통화 모드를 쓰지 않고 `VOICE_RECOGNITION` 입력과 모델 발화 중 마이크 게이트(버퍼링)로 에코 피드백을 막습니다.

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
  overlay/OverlayController.kt    엣지 글로우/발화 자막 버블/커서 오버레이 관리
  overlay/EdgeGlowView.kt         DroidPod 스타일 화면 테두리 엣지 글로우
  overlay/ClickCursorView.kt      상시 커서 + 탭/스와이프 모션
  service/SkyForegroundService.kt 세션 오케스트레이션(FGS) + 커스텀 RemoteViews 알림
```

## 빌드

로컬: JDK 17 + Android SDK(compileSdk 34) 환경에서 `./gradlew assembleDebug`
CI: `.github/workflows/build-apk.yml` — push 시 JDK 17, Gradle Wrapper(8.7), AGP 8.5.2, Kotlin 2.0.20으로 빌드하고 `SkyAgent-debug-apk` 아티팩트로 `SkyAgent-debug.apk`를 업로드합니다.

---

## English

**Sky Agent (Android)** is a real-time screen-sharing, two-way voice assistant that can control your Android phone. It is built with Kotlin + Jetpack Compose on top of the Gemini Live API (`BidiGenerateContent` WebSocket). Capture, voice, and control run entirely on-device: Gemini receives 1 FPS JPEG screen frames and 16 kHz PCM microphone audio, and replies with 24 kHz PCM speech plus function calls (`open_app`, `tap`, `tap_text`, `swipe`, `input_text`, `press_back`, `press_home`, `get_ui_tree`) that are executed through an Android `AccessibilityService`.

### Overview

- **Real-time screen sharing** — `MediaProjection` + foreground service captures the full display at 1 FPS as JPEG (short side 720 px, quality 60), handles rotation/resize, and sends it as `realtimeInput.video`.
- **Full-duplex voice** — microphone audio is read as 16 kHz mono 16-bit little-endian PCM in 20 ms frames. While the model is speaking, the mic is gated and the user's utterance is buffered locally, then replayed with silence padding after the model turn completes, so the user is never cut off and never lost.
- **Live subtitles (speech-only bubble)** — `inputTranscription` / `outputTranscription` stream into a button-less obsidian translucent capsule that stays hidden until speech arrives, fades in, and disappears about 2.0 s after the turn completes and playback ends. The main app no longer shows a conversation/tool log.
- **Phone control** — normalized 0–1000 coordinates are converted to screen pixels; `tap_text` searches text/contentDescription and falls back to a gesture tap. Gestures are serialized with a mutex and report success/failure back to the model.
- **Edge glow + always-on cursor (v1.0.3)** — the persistent floating control bar is gone. A touch-through full-screen `EdgeGlowView` makes the four screen edges glow in sky-blue → cyan, breathing softly while idle/listening and pulsing faster/brighter while the AI speaks or a tool/click runs. A persistent mouse cursor still glides to each target (220 ms ease), bounces with ripples on click, and drags along swipes with a trail.
- **Custom notification controls (v1.0.3)** — a RemoteViews foreground notification styled like the app (obsidian card, hairline border, muted-blue accents) with a status dot, live status text, and rounded `마이크 끄기`/`마이크 켜기` and `중지` chips that update instantly when muted.
- **No call-mode audio** — the app never switches `AudioManager` to `MODE_IN_COMMUNICATION` and plays speech with `USAGE_MEDIA`, so the system does not show a "phone call in progress" state.
- **Refined Neutral Obsidian UI (v1.0.2)** — redesigned after a Gemini design consultation: neutral obsidian surfaces (`#09090B` / `#121215` / `#1A1A1F`), hairline white borders, a single muted-blue accent (`#3B82F6`), a crisp 24 sp / 14 sp type scale, custom-drawn minimal vector glyphs instead of emoji, no-bouncy spring motion, a high-contrast white CTA, and an obsidian glass floating overlay with 40 dp circular icon buttons and hairline-separated live subtitles.

### Features

| Feature | Location | Notes |
| --- | --- | --- |
| Settings & secure storage | `settings/SecureSettings.kt` | Gemini API key and model ID stored with `EncryptedSharedPreferences` (AES-256). Default model `gemini-live-1` |
| Real-time voice | `audio/AudioStreamer.kt`, `audio/AudioPlayer.kt`, `audio/FullDuplexAudioRouter.kt` | `AudioRecord` (`VOICE_RECOGNITION`) 16 kHz mono 16-bit LE → `realtimeInput.audio`; `AudioTrack` (`USAGE_MEDIA`) 24 kHz playback. Buffered mic replay with silence padding during model speech; `activityHandling: NO_INTERRUPTION` |
| Live subtitles | `AgentState.kt`, `OverlayController.kt` | Speech-only subtitle bubble (fades in on transcription, fades out after ~2.0 s of silence or turn completion + playback end) |
| Screen sharing | `capture/ScreenCapturer.kt` | `MediaProjection` 1 FPS JPEG, full-display capture, rotation-aware resize |
| Phone control + Function Calling | `accessibility/SkyAccessibilityService.kt`, `tools/ToolExecutor.kt` | `open_app`, `tap`, `tap_text`, `swipe`, `input_text`, `press_back`, `press_home`, `get_ui_tree` via `AccessibilityService`; 0–1000 normalized coordinates |
| Edge glow, subtitle bubble & cursor | `overlay/OverlayController.kt`, `overlay/EdgeGlowView.kt`, `overlay/ClickCursorView.kt` | Touch-through edge glow (soft idle breathing, faster bright pulse while speaking/executing), speech-only subtitle bubble, persistent cursor overlay with easing, bounce, ripples and swipe trails. Mute/stop live in the custom notification and main screen |
| Onboarding UI | `MainActivity.kt` (Compose) | Guided setup for API key → mic → overlay → accessibility → screen sharing |

### Permissions & Setup

Required permissions / services:

- `INTERNET` — Gemini Live API WebSocket connection.
- `RECORD_AUDIO` — microphone input (asked at runtime together with notifications).
- `POST_NOTIFICATIONS` — foreground service notification.
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `FOREGROUND_SERVICE_MICROPHONE` — capture and microphone while running.
- `SYSTEM_ALERT_WINDOW` — floating overlay (status, subtitles, cursor). Granted from the overlay settings screen.
- `QUERY_ALL_PACKAGES` — find installed apps for `open_app`.
- **Accessibility service** — enable `Sky Agent 화면 제어` in Settings → Accessibility to perform taps and gestures.
- **Screen sharing** — approve the system MediaProjection dialog when pressing Start.

Setup steps:

1. Launch the app, enter your **Gemini API key** and **model ID** (default `gemini-live-1`), and tap **Save**.
2. Tap **Allow** for microphone and notifications.
3. Enable **Display over other apps** (overlay).
4. Open **Accessibility settings** and enable the Sky Agent control service.
5. Tap **▶ Start (allow screen sharing)** and confirm the system dialog.
6. Switch to any app and speak; the agent sees the screen, calls tools, and controls the phone for you.

### Build

- Local: JDK 17 + Android SDK (compileSdk 34) → `./gradlew assembleDebug`.
- CI: `.github/workflows/build-apk.yml` builds on push with JDK 17, Gradle Wrapper 8.7, AGP 8.5.2, Kotlin 2.0.20 and uploads the `SkyAgent-debug-apk` artifact.
- Debug builds are signed with the fixed debug keystore `app/skyagent-debug.p12` (alias `skyagent`, password `android`) so updates install over the previous version.
- Release APKs are published on the GitHub Releases page: `SkyAgent-v<version>-debug.apk`.
