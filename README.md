# Sky Agent

[![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)](#)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.4-7F52FF?logo=kotlin&logoColor=white)](#)
[![Gemini Live API](https://img.shields.io/badge/Gemini%20Live%20API-BidiGenerateContent-4285F4?logo=google&logoColor=white)](#)
[![Release](https://img.shields.io/github/v/release/mngghhhjgbgh/sky-agent-android?label=release)](https://github.com/mngghhhjgbgh/sky-agent-android/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

**English** | [한국어](#한국어)

> **Notice (v1.1.7):** **On-device Local Models have been temporarily removed due to local model errors.**
>
> **Notice (v1.1.11):** Switched to the official **Release** build (R8 code/resource shrinking + release-key signing). Because the signing key changed from the debug key, uninstall the previous debug build once before installing this release APK.

A voice-controlled Android AI agent that watches your screen and gets things done.

Sky Agent sees your screen, listens to you in real time, and taps, types and scrolls for you through Android's Accessibility Service — powered by the Gemini Live API.

## Why Sky Agent?

- **Just call its name.** Like Bixby or Siri, say your wake word (default **"스카이"**, changeable to anything else in Settings) and Sky starts right away — no need to open the app or tap anything.
- **It finishes the job.** Multi-step requests (open app → search → pick → save) are carried out step by step against the live screen — quickly: tools run back-to-back with minimal waiting and the lowest-latency thinking mode, and the fresh screen is sent the moment an action lands.
- **Cloud real-time voice and screen.** Gemini Live streams two-way voice and screen frames with barge-in.
- **It stays out of your way.** Touch-through overlays, no phone-call mode.
- **It shows you where.** Ask "Where is it?" and Sky highlights the button on your screen instead of tapping it.

## Features

- **Real-time voice** — talk naturally and interrupt anytime with Gemini Live.
- **Wake word** — open the ⚙ settings button at the top right, type the name you want to call Sky (for example `스카이`, `구름아` — several names separated by commas are allowed, and particles like 야/아/이/님 are matched automatically), and turn on *이름 부르면 바로 시작*. A lightweight background service listens quietly; say the name and Sky shows only the system screen-sharing consent dialog from a transparent activity — the app screen itself is not opened (if a phone blocks background launches, a high-priority notification opens the same dialog instead). Allow it and Sky starts immediately with screen capture + voice — whatever you say right after the name is sent as your first command. If you cancel, it returns to waiting automatically, and the app you were looking at stays exactly where it was.
- **Persistent memory** — Sky remembers what you asked it to do (last 30 tasks) and the facts you tell it to keep (up to 40 long-term memories) in a local JSON file. Recent tasks and preferences are loaded into the conversation automatically on every new session, the AI can save or forget things itself (`remember_memory` / `forget_memory`), and you can manage everything from **⚙ → 저장된 기억 보기** (add, delete one by one, or clear all).
- **Tap the AI badge to chat (v1.1.9)** — tap the floating **"Gemini가 사용 중"** pill at the bottom of the screen and **the pill itself smoothly expands in place** into a clean, minimal dark input bar: a calm solid dark surface `#141820` with a thin 1dp `#2A303C` border (subtle `#475569` on focus), a borderless transparent input (`Gemini에게 말하기…`), a simple solid near-white **↑ send** button (dimmed while empty) and a plain **× close** icon — no gradients, glow dots or bright focus rings. The window width, height and content fade/scale are animated together with a `ValueAnimator`. While it is open the window drops `FLAG_LAYOUT_NO_LIMITS` and fits `navigationBars() | ime()` on its bottom edge with `SOFT_INPUT_ADJUST_RESIZE`, so Android's WindowManager lifts it directly above the keyboard; a short on-screen position check adds only any missing offset on devices where the fit is not applied, so it never double-lifts. Sending goes straight to Gemini Live; sending or closing collapses it smoothly back into the small pill at the same spot and restores the original 28dp + navigation-bar margin and `FLAG_NOT_FOCUSABLE`. Keyboard focus is enabled only while it is open. The AI itself can never tap the badge: right before any AI gesture (tap / tap_text / swipe) the overlay window is switched to `FLAG_NOT_TOUCHABLE` and restored about 150–200 ms after the gesture, so AI touches always pass through to the app underneath (window alpha stays 0.75), and our own overlay windows are excluded from `ui_elements` / `ui_tree`.
- **Clean subtitles (v1.1.7)** — the subtitle bubble is now sized to the screen width with roomier line counts (you: 4 lines, Sky: 6 lines), high-quality word wrapping and no awkward clipping; it re-measures immediately as text grows, keeps the newest words visible, and filters `<noise>`, `<|…|>` control tokens, control characters, broken UTF-16 surrogates and stray markdown markers before anything reaches the screen. English chunks receive a missing space between words, and each new turn starts clean.
- **Subtitles rise together with the chat bar (v1.1.10)** — the subtitle bubble (`SkyAgentSubtitle`) is no longer pinned at a fixed 80dp above the bottom edge. `syncSubtitlePositionLocked()` reads the bottom AI badge / inline chat window's actual on-screen top (`badgeRoot.getLocationOnScreen()`) and sets `subtitleLp.y = screenHeight − badgeTopOnScreen + 10dp`, so when the badge expands, slides up above the keyboard, is nudged by the on-screen placement check, or collapses back down, the subtitle moves with it and always stays exactly **10dp above the input bar** — never overlapping it and never hidden behind the keyboard. It is synced on every expansion/collapse animation frame, on insets/global-layout changes, from the badge placement check, and whenever the subtitle is updated or shown; a short ~16 ms follow loop runs for about 0.9 s after badge/inset/layout changes to catch the keyboard (IME) animation frame by frame. A `maxY` clamp keeps the subtitle below the status bar (8dp top margin), and the display size is cached and refreshed on rotation.
- **Live screen awareness** — Sky reads what's on your screen in real time through the Accessibility Service.
- **Phone control** — open apps, tap, type, scroll, swipe, and navigate back or home in any app.
- **Connection resilience** — OkHttp uses generous timeouts (25 s connect, 20 s ping) and reconnects automatically with a short backoff and an on-screen notice when the live link drops.
- **Overlays** — edge glow, cursor, subtitles, bottom AI badge (tap to chat) and glowing highlights that never block your touch.

## Quick Start

1. **Install** — download the latest `SkyAgent-v<version>-release.apk` from [Releases](../../releases) and open it. (v1.1.11 and later are signed with the release key; if a debug build such as v1.1.10 or earlier is installed, uninstall it once before installing the release APK.)
2. **Grant the 4 permissions** — on first launch the app walks you through: microphone + notifications, *Display over other apps*, and the *Sky Agent 화면 제어* Accessibility Service.
3. **Enter your Gemini API key** — paste a Gemini API key and pick a model (`gemini-live-1` is recommended).
4. Tap **시작하기** and accept the screen-sharing dialog. Switch to any app and just talk.
5. *(Optional)* **Wake word** — tap the ⚙ button at the top right, enter a name to call Sky, and enable *이름 부르면 바로 시작*.
6. *(Optional)* **Overlay chat** — while running, tap the **"Gemini가 사용 중"** pill at the bottom to type a message instead of speaking.

> Tip: wired or Bluetooth earphones give the cleanest speech recognition.

## Architecture

```
┌─────────────────────── Android phone ───────────────────────┐
│  MediaProjection (screen, 0.7 s JPEG) ─┐                    │
│  Microphone (16 kHz PCM)            ───┤                    │
│                                        ▼                    │
│   Gemini Live API  ◄─ WebSocket ─►  SkyForegroundService    │
│                                       ├─ ToolExecutor       │
│                                       └─ Overlays           │
│  Voice + Tool calls ◄─────────────────┘        │            │
│                                                ▼            │
│   AudioPlayer         SkyAccessibilityService (tap, swipe,  │
│   Overlays (edge glow, cursor, subtitles, highlights)       │
└─────────────────────────────────────────────────────────────┘
```

## Permissions & Privacy

Sky Agent needs **microphone** (voice), **notifications** (foreground service), **Display over other apps** (overlays), **Accessibility** (taps and gestures) and **screen sharing** (screen capture) permissions.

Only screen frames and microphone audio are sent to the Gemini Live API. No analytics, no accounts, no tracking.

## Build from Source

```bash
git clone https://github.com/mngghhhjgbgh/sky-agent-android.git
cd sky-agent-android
./gradlew assembleDebug

# Signed release build (R8 code/resource shrinking enabled).
# The release keystore is never committed to the repository.
RELEASE_KEYSTORE_PATH=/path/to/skyagent-release.jks \
RELEASE_STORE_PASSWORD='<keystore password>' \
RELEASE_KEY_ALIAS=skyagent \
RELEASE_KEY_PASSWORD='<key password>' \
./gradlew assembleRelease
```

Requires JDK 17 and Android SDK 35 (Kotlin 2.4.0, AGP 8.13.2, Gradle 8.13). GitHub Actions builds `assembleRelease` on every push: the workflow signs with `RELEASE_KEYSTORE_BASE64` / `RELEASE_STORE_PASSWORD` / `RELEASE_KEY_ALIAS` / `RELEASE_KEY_PASSWORD` when those Actions secrets are configured, and otherwise uploads an unsigned release APK artifact. Debug builds are signed with the fixed debug key `app/skyagent-debug.p12` (alias `skyagent`); release builds use the dedicated release keystore kept outside the repository.

## License

Released under the [MIT License](LICENSE). © 2026 Kim Yuhan.

---

<a id="한국어" name="한국어"></a>

# Sky Agent

[![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)](#)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.4-7F52FF?logo=kotlin&logoColor=white)](#)
[![Gemini Live API](https://img.shields.io/badge/Gemini%20Live%20API-BidiGenerateContent-4285F4?logo=google&logoColor=white)](#)
[![Release](https://img.shields.io/github/v/release/mngghhhjgbgh/sky-agent-android?label=release)](https://github.com/mngghhhjgbgh/sky-agent-android/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

**한국어** | [English](#sky-agent)

> **안내 (v1.1.7):** **로컬 모델 오류로 인해 온디바이스 로컬 모델 기능은 임시 삭제되었습니다.**
>
> **안내 (v1.1.11):** 정식 **Release** 빌드(R8 코드·리소스 축소 + Release 키 서명)로 전환했습니다. 서명 키가 디버그 키에서 Release 키로 바뀌었으므로, 이전 디버그 앱(v1.1.10 이하)이 설치되어 있다면 한 번 삭제한 뒤 이 Release APK를 설치하세요.

말로 시키면 화면을 보고 직접 조작해 주는 안드로이드 AI 에이전트.

Sky Agent는 폰 화면을 보면서 실시간으로 말을 듣고, 접근성 서비스를 통해 탭·입력·스크롤을 대신해 줍니다. Gemini Live API로 동작합니다.

## 왜 Sky Agent인가요?

- **이름만 부르면 바로 시작합니다.** 빅스비·시리처럼 호출 이름(기본 **"스카이"**, 설정에서 `구름아`·`자비스` 등으로 변경 가능)을 부르면 앱을 열거나 누를 필요 없이 바로 에이전트가 시작됩니다.
- **끝까지 해냅니다.** 앱 열기 → 검색 → 선택 → 저장 같은 여러 단계 요청을 현재 화면을 보며 이어서 실행합니다.
- **클라우드 실시간 음성·화면.** Gemini Live의 양방향 음성·화면 스트리밍으로 말하는 중에 끼어들 수도 있습니다.
- **사용자를 방해하지 않습니다.** 터치는 항상 통과되고, 통화 모드도 없습니다.
- **어디 있는지 보여 줍니다.** "어디 있어?"라고 물으면 누르지 않고 화면에 빛나는 표시로 알려 줍니다.

## 주요 기능

- **실시간 음성** — Gemini Live로 자연스럽게 대화하고 언제든 끼어들 수 있습니다.
- **호출 이름(웨이크 워드)** — 상단 오른쪽 ⚙ 설정에서 호출 이름(기본 `스카이`, `구름아`처럼 쉼표로 여러 개, 야·아·이·님 조사 자동 매칭)을 정하고 *이름 부르면 바로 시작*을 켜면, 경량 백그라운드 서비스가 조용히 듣고 있다가 이름을 부를 때 투명 액티비티로 화면 공유 동의 팝업만 바로 띄웁니다 — 앱 화면은 열리지 않습니다(백그라운드 실행이 막힌 기기에서는 고우선순위 알림으로 같은 동의 창을 띄움). 동의를 누르면 즉시 화면 공유 + 음성 풀 기능으로 시작되고, 이름 뒤에 이어 말한 내용은 첫 명령으로 전달됩니다. 취소하면 자동으로 다시 대기하며, 보고 있던 앱 화면이 그대로 유지됩니다.
- **영구 메모리** — 시킨 일(최근 30건)과 사용자의 취향·중요 정보(장기 기억 최대 40건)를 폰 안 JSON 파일에 저장해, 앱을 껐다 켜도 새 세션에서 자동으로 기억합니다. AI가 대화 중 직접 저장·삭제(`remember_memory` / `forget_memory`)할 수 있고, ⚙ 설정 → **저장된 기억 보기**에서 직접 추가·개별 삭제·전체 비우기를 할 수 있어요.
- **하단 AI 배지를 눌러 채팅 (v1.1.9)** — 화면 아래 **"Gemini가 사용 중"** 배지를 누르면 별도 창이 뜨는 대신 **그 자리에서 배지 자체가 부드럽게 펼쳐져** 차분한 단색 다크 미니멀 입력 바(배경 `#141820`, 얇은 1dp `#2A303C` 보더 → 포커스 시 차분한 `#475569`, 무테두리 투명 입력칸 `Gemini에게 말하기…`, 단정한 단색 밝은 **↑ 전송** 버튼(빈 입력 시 흐리게), 심플한 **× 닫기** 아이콘 — 그라디언트·글로우 점·번쩍이는 포커스 링 없음)가 됩니다. 창의 폭·높이와 내용의 알파·스케일이 `ValueAnimator`로 함께 보간됩니다. 펼쳐진 동안 창에서 `FLAG_LAYOUT_NO_LIMITS`를 빼고 하단에 `navigationBars() | ime()` fit 인셋과 `SOFT_INPUT_ADJUST_RESIZE`를 적용해 Android WindowManager가 입력 바를 키보드 바로 위로 올려 주며, fit이 적용되지 않는 기기에서는 짧은 화면 위치 확인으로 부족한 만큼만 보정해 이중으로 올라가지 않습니다. 전송하거나 닫으면 같은 자리에서 부드럽게 접혀 원래의 작은 배지(28dp + 내비게이션 바 여백, `FLAG_NOT_FOCUSABLE`)로 돌아갑니다. 이 창이 열려 있을 때만 키보드 입력 포커스를 받습니다. AI는 이 배지를 절대 누를 수 없습니다 — AI 제스처(tap / tap_text / swipe) 직전에 오버레이 창을 `FLAG_NOT_TOUCHABLE`로 바꾸고 제스처가 끝난 약 150~200ms 뒤 복원해 AI의 터치는 항상 뒤쪽 앱 화면으로 통과하며(창 alpha 0.75 유지), 우리 앱 오버레이 창은 `ui_elements` / `ui_tree`에서 제외됩니다.
- **자막 깨짐·잘림 수정 (v1.1.7)** — 자막 버블을 화면 폭에 맞춰 고정하고 줄 수를 넉넉히(나 4줄 · Sky 6줄) 잡았으며, 한국어에 어울리는 고품질 줄바꿈과 즉시 재측정으로 글자가 반쯤 잘리지 않습니다. 최신(뒤쪽) 글자를 남겨 표시하고, `<noise>`·`<|…|>` 제어 토큰·제어문자·깨진 유니코드(짝 없는 서로게이트)·불완전한 마크다운 기호는 화면에 나오기 전에 걸러 냅니다. 영문 조각 사이 빠진 공백을 보정하고 새 턴은 이전 자막과 섞이지 않게 깔끔히 시작합니다.
- **자막창 동반 상승 (v1.1.10)** — 자막 버블(`SkyAgentSubtitle`)이 화면 하단 80dp 고정 위치에 묶여 있지 않고, 하단 AI 배지/입력창(`badgeRoot`) 창의 실제 화면 상단(`getLocationOnScreen()`)을 기준으로 `subtitleLp.y = 화면 높이 − badgeTopOnScreen + 10dp` 로 실시간 동기됩니다. 배지가 펼쳐지거나, 키보드 위로 올라가거나, 화면 위치 보정으로 움직이거나, 다시 접혀 내려올 때 자막도 **항상 입력창 바로 위 10dp**를 유지하며 함께 움직여 절대 겹치거나 키보드에 가려지지 않습니다. 펼침·접힘 애니메이션 매 프레임, 인셋·전역 레이아웃 변화, 배지 위치 확인, 자막 갱신·표시 시점마다 동기하고, 배지·인셋·레이아웃이 바뀐 뒤 약 0.9초 동안은 ~16ms 간격의 짧은 추적 루프로 키보드(IME) 애니메이션도 프레임 단위로 따라갑니다. `maxY` 클램프로 자막이 상태바 위로 넘치지 않게 막고(상단 8dp 여백), 화면 크기는 캐시하되 회전 시 갱신합니다.
- **실시간 화면 인식** — 접근성 서비스로 화면 내용을 실시간으로 읽습니다.
- **폰 제어** — 어떤 앱에서든 앱 열기, 탭, 입력, 스크롤, 스와이프, 뒤로 가기·홈 이동을 해냅니다. 동작이 끝나면 바로 다음 화면을 전달해 연속 동작이 지체 없이 이어집니다.
- **연결 안정성** — OkHttp 타임아웃을 넉넉하게(연결 25초 · ping 20초) 잡고, 일시 단절 시 짧은 백오프로 자동 재연결하며 자막으로 안내합니다.
- **오버레이** — 엣지 글로우, 커서, 자막, 하단 AI 배지(눌러서 채팅), 빛나는 하이라이트. 터치를 막지 않습니다.

## 빠른 시작

1. **설치** — [Releases](../../releases)에서 최신 `SkyAgent-v<버전>-release.apk`를 내려받아 엽니다. (v1.1.11부터는 정식 Release 키로 서명합니다. 기존 디버그 앱(v1.1.10 이하)이 설치되어 있으면 한 번 삭제한 뒤 설치하세요.)
2. **권한 4종 허용** — 처음 실행하면 마이크·알림 → *다른 앱 위에 표시* → *Sky Agent 화면 제어* 접근성 서비스 순서로 안내합니다.
3. **Gemini API 키 입력** — Gemini API 키를 붙여넣고 모델을 고릅니다(`gemini-live-1` 권장).
4. **시작하기**를 누르고 화면 공유 동의 팝업에서 허용한 뒤, 다른 앱으로 가서 말로 시키면 됩니다.
5. *(선택)* **웨이크 워드** — 상단 오른쪽 ⚙ 버튼에서 호출 이름을 입력하고 *이름 부르면 바로 시작*을 켜요.
6. *(선택)* **오버레이 채팅** — 실행 중 화면 아래 **"Gemini가 사용 중"** 배지를 누르면 말하는 대신 글로 메시지를 보낼 수 있어요.

> 팁: 유선 또는 블루투스 이어폰을 쓰면 음성 인식이 더 깨끗합니다.

## 구조

```
┌─────────────────────── 안드로이드 폰 ───────────────────────┐
│  MediaProjection (화면, 0.7초 JPEG) ──┐                    │
│  마이크 (16 kHz PCM)                ───┤                    │
│                                        ▼                    │
│   Gemini Live API  ◄─ WebSocket ─►  SkyForegroundService    │
│                                       ├─ ToolExecutor       │
│                                       └─ 오버레이           │
│  음성 + 도구 호출 ◄────────────────────┘        │            │
│                                                ▼            │
│   AudioPlayer         SkyAccessibilityService (탭·스와이프) │
│   오버레이 (엣지 글로우, 커서, 자막, 하이라이트)            │
└─────────────────────────────────────────────────────────────┘
```

## 권한 및 개인정보

Sky Agent는 **마이크**(음성), **알림**(포그라운드 서비스), **다른 앱 위에 표시**(오버레이), **접근성**(탭·제스처), **화면 공유**(화면 캡처) 권한이 필요합니다.

화면 프레임과 마이크 오디오만 Gemini Live API로 전송됩니다. 분석 도구·계정·추적은 없습니다.

## 소스에서 빌드

```bash
git clone https://github.com/mngghhhjgbgh/sky-agent-android.git
cd sky-agent-android
./gradlew assembleDebug

# 정식 Release 빌드 (R8 코드·리소스 축소 적용).
# Release 키스토어는 저장소에 커밋하지 않습니다.
RELEASE_KEYSTORE_PATH=/path/to/skyagent-release.jks \
RELEASE_STORE_PASSWORD='<키스토어 비밀번호>' \
RELEASE_KEY_ALIAS=skyagent \
RELEASE_KEY_PASSWORD='<키 비밀번호>' \
./gradlew assembleRelease
```

JDK 17과 Android SDK 35가 필요합니다(Kotlin 2.4.0 · AGP 8.13.2 · Gradle 8.13). GitHub Actions는 푸시할 때마다 `assembleRelease`를 빌드하며, Actions Secrets에 `RELEASE_KEYSTORE_BASE64` · `RELEASE_STORE_PASSWORD` · `RELEASE_KEY_ALIAS` · `RELEASE_KEY_PASSWORD`가 설정되어 있으면 CI에서 자동 서명하고, 없으면 서명되지 않은 release APK 아티팩트를 올립니다. 디버그 빌드는 고정 디버그 키 `app/skyagent-debug.p12`(별칭 `skyagent`)를 쓰고, Release 빌드는 저장소 밖에 보관한 전용 Release 키스토어로 서명합니다.

## 라이선스

[MIT License](LICENSE)로 배포합니다. © 2026 Kim Yuhan.
