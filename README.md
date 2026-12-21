<a id="english" name="english"></a>

<div align="center">
  <a href="https://github.com/mngghhhjgbgh/sky-agent-android">
    <img src="docs/assets/banner.png" alt="Sky Agent — open-source Android AI agent with real-time voice and screen control" width="100%">
  </a>

  [![Latest release](https://img.shields.io/github/v/release/mngghhhjgbgh/sky-agent-android?label=release&color=3DDC84)](https://github.com/mngghhhjgbgh/sky-agent-android/releases/latest)
  [![Build](https://img.shields.io/github/actions/workflow/status/mngghhhjgbgh/sky-agent-android/build-apk.yml?label=build)](https://github.com/mngghhhjgbgh/sky-agent-android/actions)
  [![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
  [![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)](#)
  [![Kotlin 2.4](https://img.shields.io/badge/Kotlin-2.4-7F52FF?logo=kotlin&logoColor=white)](#)

  **English** | [Korean](#korean)
</div>

**Sky Agent is an open-source Android AI agent that watches your screen, listens to you in real time, and taps, types and scrolls for you — powered by the Gemini Live API.**

[![Download the latest APK](https://img.shields.io/badge/Download_APK-latest-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://github.com/mngghhhjgbgh/sky-agent-android/releases/latest)
[![Quick start](https://img.shields.io/badge/Quick_start-below-2563EB?style=for-the-badge)](#quick-start)
[![Discussions](https://img.shields.io/badge/Discussions-join-0F172A?style=for-the-badge&logo=github&logoColor=white)](https://github.com/mngghhhjgbgh/sky-agent-android/discussions)

## Demo

> 🎥 **A 15-second demo recording is coming soon.** It will show: open Sky Agent and tap Start → ask it to do something → watch it tap, type and scroll on a real phone.

## What's new in v1.2.3

- **More accurate speech recognition** — the Live session now hints the recognizer with your app language (Korean or English) and biases it toward everyday app names and voice commands; it also waits through natural pauses (500 ms prefix padding, 650 ms silence) so Korean sentences are no longer split mid-phrase and their first syllable is kept.
- **Cleaner microphone input** — raw 16 kHz voice-recognition capture without the redundant noise suppressor Android forbids on this input (it clipped Korean consonants and word endings), plus a larger capture buffer so frames are never dropped.
- **Smarter echo gate with pre-roll** — while Sky is speaking, mic audio is held in a 300 ms pre-roll ring buffer instead of being zeroed: a barge-in keeps its first syllable, hysteresis keeps the rest of the sentence, and an echo-level-tracking threshold stops Sky's own voice from being heard as yours. The post-playback cooldown is now 250 ms.
- **Subtitle fixes** — decomposed Hangul is composed (NFC) so jamo never show up broken, and spacing between Korean and English chunks is corrected.
- **`open_app` no longer opens a similarly named app** — only an exact label, package name or alias match opens immediately (or one unambiguous typo of 5+ characters). When several apps have similar names (e.g. "Kakao" → KakaoTalk / KakaoMap / Kakao T / KakaoPay) or nothing matches exactly, nothing is opened: the tool returns `ambiguous: true` with a `candidates` list (label + package) so Sky picks the right one from context or asks you.

## Why Sky Agent?

- **It finishes the job.** Multi-step requests like *open an app → search → pick → save* are carried out step by step on your live screen.
- **Talk naturally.** Real-time two-way voice; keep talking while Sky replies. Prefer typing? Tap the floating **Gemini pill** to expand a chat bar.
- **It shows you where.** Ask "Where is it?" and Sky highlights the button or field on screen instead of tapping it.
- **It remembers.** Recent requests and facts you ask it to keep stay in memory, so the next conversation picks up where you left off.
- **It keeps going when the connection drops.** Conversations pick up right where they left off, so long multi-step tasks keep their context.
- **Your key, your data.** No accounts, no analytics, no tracking.

## Features

- **Real-time voice** — natural conversation with the Gemini Live API; interrupt anytime. Recognition is language-hinted (Korean/English) and biased toward app names and voice commands.
- **Accurate app launching** — `open_app` opens exact matches only and lists candidates instead of guessing when several apps have similar names.
- **Live screen awareness** — Sky reads the current screen so its actions match what you actually see.
- **Phone control** — open apps, tap, type, scroll, swipe, go back or home, in any app.
- **Drawing** — ask Sky to sketch diagonals, curves, outlines or shapes (star, heart, circle, …) and it draws them on screen at the position and size you asked for.
- **Highlights** — ask where something is and Sky glows the element on your screen.
- **Overlay chat** — tap the floating **Gemini pill** at the bottom to type a message instead of speaking.
- **Live subtitles** — captions show what you and Sky said, and stay above the chat bar and keyboard.
- **Persistent memory** — saved on-device across sessions. Manage it in **Settings → Saved memories**.
- **Seamless sessions** — if the live session rotates or the connection drops, Sky Agent reconnects and carries the conversation on where it left off.
- **Auto-reconnect** — reconnects by itself when the connection drops.
- **Auto model switch** — if a model's free quota runs out, Sky Agent automatically switches to the next Gemini Live model.
- **Bring your own key** — uses your own Gemini API key, stored encrypted on your phone.

## Quick start

1. **Download** the latest `SkyAgent-*.apk` from [Releases](../../releases/latest) and open it. Allow installs from your browser or file manager if Android asks.
2. **Allow the permissions** the app walks you through: microphone + notifications, **Display over other apps**, and the **Sky Agent screen control** accessibility service.
3. **Paste your Gemini API key** and pick a model — `gemini-live-1` is recommended.
4. Tap **Start** and accept the screen-sharing prompt. Switch to any app and just talk.
5. *(Optional)* Open **⚙ Settings** to pick the language (System default / Korean / English) and manage persistent memory — or tap the **Gemini pill** to type instead.

> **Tip:** wired or Bluetooth earphones give the cleanest speech recognition. The app supports **Korean and English** — switch anytime in **⚙ Settings → Language** (System default, Korean, English).

## Good to know

- **Accessibility toggle greyed out (Android 13+)?** Go to Settings → Apps → Sky Agent → ⋮ → **Allow restricted settings**, then turn the service on again.
- **Play Protect warning?** Sideloaded APKs can trigger one. Compare the SHA-256 checksum listed on the release page, or build the app yourself.
- **Phone closing Sky Agent in the background?** Allow auto-start / unrestricted battery and keep its notification visible.
- **Local models** are temporarily unavailable in this version — Sky Agent runs on the Gemini Live API.

## How it works

<img src="docs/assets/architecture.png" alt="Architecture: phone screen and microphone feed the Sky Agent foreground service, which streams to the Gemini Live API and drives Android's Accessibility Service" width="100%">

Sky Agent runs entirely on your phone — no PC, no ADB, no root.

## Privacy

Only your microphone audio and screen frames are sent to the Gemini Live API (with your own API key) to carry out your request. There are no accounts, no analytics and no tracking, and your API key is stored encrypted on the device.

## Automatic updates

Prefer automatic updates? Add this repository to [Obtainium](https://github.com/ImranR98/Obtainium) — it follows GitHub Releases and installs new versions for you.

## Build from source

```bash
git clone https://github.com/mngghhhjgbgh/sky-agent-android.git
cd sky-agent-android
./gradlew assembleDebug
```

Requires JDK 17 and Android SDK 35 (Kotlin 2.4.0, AGP 8.13.2, Gradle 8.13).

For a shrunk, signed release build, point Gradle at your own keystore:

```bash
RELEASE_KEYSTORE_PATH=/path/to/skyagent-release.jks \
RELEASE_STORE_PASSWORD='<keystore password>' \
RELEASE_KEY_ALIAS=skyagent \
RELEASE_KEY_PASSWORD='<key password>' \
./gradlew assembleRelease
```

GitHub Actions runs the same `assembleRelease` build on every push. When the Actions secrets `RELEASE_KEYSTORE_BASE64`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS` and `RELEASE_KEY_PASSWORD` are set, CI signs the APK; otherwise it uploads an unsigned release APK artifact.

## Contributing

Pull requests, bug reports and ideas are welcome!

- Open a [Bug report](https://github.com/mngghhhjgbgh/sky-agent-android/issues/new?template=bug_report.yml) or [Feature request](https://github.com/mngghhhjgbgh/sky-agent-android/issues/new?template=feature_request.yml).
- Start a conversation in [Discussions](https://github.com/mngghhhjgbgh/sky-agent-android/discussions).
- Read [CONTRIBUTING.md](CONTRIBUTING.md) before opening a PR.

## Roadmap

- [x] English UI
- [x] Seamless session resume
- [ ] On-device local model support
- [ ] Demo video on this page

## License

Released under the [MIT License](LICENSE). © 2026 mngghhhjgbgh.

---

<a id="korean" name="korean"></a>

# Sky Agent (한국어)

[![Latest release](https://img.shields.io/github/v/release/mngghhhjgbgh/sky-agent-android?label=release&color=3DDC84)](https://github.com/mngghhhjgbgh/sky-agent-android/releases/latest)
[![Build](https://img.shields.io/github/actions/workflow/status/mngghhhjgbgh/sky-agent-android/build-apk.yml?label=build)](https://github.com/mngghhhjgbgh/sky-agent-android/actions)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

**한국어** | [English](#english)

**Sky Agent는 폰 화면을 실시간으로 보면서 말을 듣고, 대신 탭·입력·스크롤까지 해 주는 오픈소스 안드로이드 AI 에이전트입니다. Gemini Live API로 동작합니다.**

[![최신 APK 내려받기](https://img.shields.io/badge/최신_APK_내려받기-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://github.com/mngghhhjgbgh/sky-agent-android/releases/latest)
[![빠른 시작](https://img.shields.io/badge/빠른_시작-아래_참고-2563EB?style=for-the-badge)](#빠른-시작)
[![Discussions](https://img.shields.io/badge/Discussions-참여하기-0F172A?style=for-the-badge&logo=github&logoColor=white)](https://github.com/mngghhhjgbgh/sky-agent-android/discussions)

## 데모

> 🎥 **15초 데모 영상이 곧 올라옵니다.** **시작하기**를 누르고 말로 요청 → 실제 폰에서 탭·입력·스크롤하는 모습을 보여 줍니다.

## v1.2.3 변경 사항

- **음성 인식 정확도 향상** — Live 세션이 앱 언어(한국어/영어)를 인식기에 힌트하고 자주 쓰는 앱 이름·명령어 어휘로 편향합니다. VAD도 500ms 프리패딩·650ms 무음 대기로 늘려 한국어 문장이 중간에 끊기지 않고 첫 음절부터 온전히 잡히게 했습니다.
- **깨끗한 마이크 입력** — VOICE_RECOGNITION 입력에 Android가 금지하는(한국어 자음·말끝을 깎던) 중복 NoiseSuppressor를 제거하고, 캡처 버퍼를 넉넉히(320ms) 잡아 프레임 유실을 막았습니다.
- **프리롤이 있는 스마트 에코 게이트** — Sky가 말하는 동안 마이크를 0으로 채우는 대신 300ms 프리롤 링버퍼에 보관해, 끼어들 때 첫 음절이 잘리지 않습니다. 히스테리시스로 말끝을 유지하고, 에코 피크를 따라가는 적응형 임계값으로 Sky의 목소리가 사용자 음성으로 인식(자체 전사)되지 않게 했습니다. 재생 후 잔향 쿨다운은 250ms로 늘렸습니다.
- **자막 보정** — 자모가 풀린(NFD) 한글을 완성형(NFC)으로 합치고, 한글↔영문 조각 사이 공백을 바로잡았습니다.
- **`open_app`이 비슷한 이름의 다른 앱을 잘못 열지 않음** — 라벨·패키지명·대표 별칭이 정확히 일치하거나, 5자 이상 오타가 전체에서 유일할 때만 바로 엽니다. "카카오"처럼 비슷한 이름이 여럿이거나 정확 일치가 없으면 아무것도 열지 않고 `ambiguous: true`와 후보 목록(`candidates`: 앱 이름 + 패키지)을 돌려줘, AI가 화면 맥락에서 고르거나 사용자에게 확인하게 합니다.

## 왜 Sky Agent인가요?

- **끝까지 해냅니다.** *앱 열기 → 검색 → 선택 → 저장* 같은 여러 단계 요청을 현재 화면을 보며 차례로 실행합니다.
- **자연스럽게 대화할 수 있습니다.** Sky가 말하는 중에 끼어들어도 됩니다. 말하기 어려울 때는 하단 **Gemini 배지**를 눌러 입력창을 펼쳐 글로 보낼 수 있습니다.
- **어디 있는지 보여 줍니다.** "어디 있어?"라고 물으면 누르지 않고 화면에서 반짝여 알려 줍니다.
- **기억합니다.** 시킨 일과 기억해 달라고 한 내용을 저장해 두고 다음 대화에서 이어서 씁니다.
- **연결이 끊겨도 작업을 이어 갑니다.** 세션이 바뀌거나 연결이 끊겨도 대화 맥락을 그대로 이어서 다시 연결합니다.
- **내 키, 내 데이터.** 계정도, 분석 도구도, 추적도 없습니다.

## 주요 기능

- **실시간 음성** — Gemini Live API로 자연스럽게 대화하고 언제든 끼어들 수 있습니다. 앱 언어(한국어/영어) 힌트와 앱 이름·명령어 어휘 편향으로 인식이 더 정확합니다.
- **정확한 앱 열기** — `open_app`은 확실한 일치만 바로 열고, 비슷한 이름이 여럿이면 임의로 고르지 않고 후보를 제시합니다.
- **실시간 화면 인식** — 지금 화면을 읽고 그에 맞게 동작합니다.
- **폰 제어** — 어떤 앱에서든 앱 열기, 탭, 입력, 스크롤, 스와이프, 뒤로 가기·홈 이동을 해냅니다.
- **그리기** — 대각선·곡선·윤곽선이나 별·하트·원 같은 도형을 화면에 원하는 위치와 크기로 그려 줍니다.
- **하이라이트** — 묻는 위치를 누르지 않고 화면에 빛나게 표시합니다.
- **오버레이 채팅** — 하단 **Gemini 배지**를 누르면 말하는 대신 글로 메시지를 보낼 수 있습니다.
- **실시간 자막** — 나와 Sky가 한 말을 자막으로 보여 주며, 입력창과 키보드 위에 유지됩니다.
- **영구 메모리** — 폰 안에 저장해 앱을 껐다 켜도 이어집니다. **⚙ 설정 → 저장된 기억 보기**에서 관리합니다.
- **끊김 없는 세션** — 세션이 바뀌거나 연결이 잠시 끊겨도 대화 맥락을 그대로 이어받아 다시 연결합니다.
- **자동 재연결** — 연결이 끊기면 스스로 다시 연결합니다.
- **자동 모델 전환** — 사용한 모델의 무료 할당량이 끝나면 다음 Gemini Live 모델로 자동 전환합니다.
- **내 API 키 사용** — 내 Gemini API 키를 암호화해 폰 안에 저장합니다.

## 빠른 시작

1. **[Releases](../../releases/latest)에서 최신 `SkyAgent-*.apk`를 내려받아** 엽니다. Android가 설치를 묻으면 브라우저·파일 관리자의 앱 설치를 허용해 주세요.
2. **권한 허용** — 앱이 안내하는 순서대로 마이크·알림 → **다른 앱 위에 표시** → **Sky Agent 화면 제어** 접근성 서비스를 허용합니다.
3. **Gemini API 키를 붙여넣고** 모델을 고릅니다 — `gemini-live-1`을 권장합니다.
4. **시작하기**를 누르고 화면 공유 동의 팝업에서 허용한 뒤, 다른 앱으로 가서 말로 시키면 됩니다.
5. *(선택)* **⚙ 설정**에서 언어(시스템 기본 · 한국어 · English)를 고르고 저장된 기억을 관리하거나, **Gemini 배지**를 눌러 글로 보낼 수 있습니다.

> **팁:** 유선 또는 블루투스 이어폰을 쓰면 음성 인식이 더 깨끗합니다. 앱은 **한국어와 영어**를 지원합니다 — **⚙ 설정 → 언어**에서 언제든 바꿀 수 있어요 (시스템 기본 · 한국어 · English).

## 알아 두면 좋아요

- **접근성 서비스 항목이 회색으로 막혀 있나요?(Android 13+)** 설정 → 앱 → Sky Agent → ⋮ → **제한된 설정 허용**을 누른 뒤 다시 켜세요.
- **Play Protect 경고가 뜨나요?** 직접 내려받은 APK에서는 나올 수 있습니다. 릴리스 페이지의 SHA-256 값과 비교하거나 직접 빌드해 설치하세요.
- **백그라운드에서 앱이 종료되나요?** 자동 시작과 배터리 제한 없음을 허용하고 알림을 항상 보이게 두세요.
- **로컬 모델**은 이 버전에서 임시로 사용할 수 없습니다 — Gemini Live API로 동작합니다.

## 구조

<img src="docs/assets/architecture.png" alt="구조: 폰 화면과 마이크가 Sky Agent 포그라운드 서비스로 들어가고, Gemini Live API로 스트리밍하며 Android 접근성 서비스를 움직입니다" width="100%">

PC·ADB·루팅 없이 폰 안에서 전부 동작합니다.

## 개인정보

요청을 처리하기 위해 마이크 오디오와 화면 프레임만 내 Gemini API 키로 Gemini Live API에 전송됩니다. 계정·분석 도구·추적은 없으며, API 키는 기기 안에 암호화되어 저장됩니다.

## 자동 업데이트

새 버전을 자동으로 받고 싶다면 [Obtainium](https://github.com/ImranR98/Obtainium)에 이 저장소를 추가하세요 — GitHub Releases를 따라가 새 버전을 설치해 줍니다.

## 소스에서 빌드

```bash
git clone https://github.com/mngghhhjgbgh/sky-agent-android.git
cd sky-agent-android
./gradlew assembleDebug
```

JDK 17과 Android SDK 35가 필요합니다(Kotlin 2.4.0 · AGP 8.13.2 · Gradle 8.13).

축소·서명된 Release 빌드는 내 키스토어를 지정해 만듭니다.

```bash
RELEASE_KEYSTORE_PATH=/path/to/skyagent-release.jks \
RELEASE_STORE_PASSWORD='<키스토어 비밀번호>' \
RELEASE_KEY_ALIAS=skyagent \
RELEASE_KEY_PASSWORD='<키 비밀번호>' \
./gradlew assembleRelease
```

GitHub Actions는 푸시할 때마다 같은 `assembleRelease` 빌드를 돌립니다. Actions Secrets에 `RELEASE_KEYSTORE_BASE64` · `RELEASE_STORE_PASSWORD` · `RELEASE_KEY_ALIAS` · `RELEASE_KEY_PASSWORD`가 설정되어 있으면 CI에서 서명하고, 없으면 서명되지 않은 release APK 아티팩트를 올립니다.

## 기여하기

PR과 버그 리포트, 아이디어 모두 환영합니다!

- [버그 리포트](https://github.com/mngghhhjgbgh/sky-agent-android/issues/new?template=bug_report.yml) · [기능 제안](https://github.com/mngghhhjgbgh/sky-agent-android/issues/new?template=feature_request.yml)으로 남겨 주세요.
- [Discussions](https://github.com/mngghhhjgbgh/sky-agent-android/discussions)에서 이야기해 주세요.
- PR 전에 [CONTRIBUTING.md](CONTRIBUTING.md)를 읽어 주세요.

## 로드맵

- [x] 영어 UI
- [x] 끊김 없는 세션 이어가기
- [ ] 온디바이스 로컬 모델 지원
- [ ] 이 페이지에 데모 영상

## 라이선스

[MIT License](LICENSE)로 배포합니다. © 2026 mngghhhjgbgh.
