# Contributing to Sky Agent

Thanks for wanting to make Sky Agent better! Bug reports, feature ideas, docs fixes and code are all welcome.

## Ways to help

- 🐞 **Found a bug?** Open a [bug report](https://github.com/mngghhhjgbgh/sky-agent-android/issues/new?template=bug_report.yml).
- 💡 **Have an idea?** Open a [feature request](https://github.com/mngghhhjgbgh/sky-agent-android/issues/new?template=feature_request.yml).
- 💬 **Have a question or want to show your setup?** Use [Discussions](https://github.com/mngghhhjgbgh/sky-agent-android/discussions).
- 🔧 **Want to code?** Pick an issue tagged `good first issue` or open one to discuss your plan first.

## Setting up

Requirements: **JDK 17**, **Android SDK 35** (Kotlin 2.4.0, AGP 8.13.2, Gradle 8.13).

```bash
git clone https://github.com/mngghhhjgbgh/sky-agent-android.git
cd sky-agent-android
./gradlew assembleDebug
```

Install `app/build/outputs/apk/debug/app-debug.apk` on a phone (Android 8.0+) and allow the requested permissions.

## Project layout

| Path | What lives there |
|---|---|
| `app/src/main/java/com/skyagent/app/MainActivity.kt` | App UI: permission guide, API key, model picker, settings, memory manager |
| `.../service/SkyForegroundService.kt` | Session lifecycle, wake word service, notifications |
| `.../live/` | Gemini Live WebSocket client and protocol messages |
| `.../capture/` | Screen capture and frame streaming |
| `.../audio/` | Microphone capture and audio playback |
| `.../tools/ToolExecutor.kt` | Tool calls dispatched to the accessibility service |
| `.../accessibility/SkyAccessibilityService.kt` | Reads the screen and performs taps, typing, scrolling, navigation |
| `.../overlay/` | Subtitles, cursor, edge glow, highlights, AI pill / chat bar |
| `.../memory/AgentMemoryStore.kt` | On-device persistent memory |
| `docs/` | README assets and the GitHub Pages landing page |

## Pull request checklist

1. **Test on a real device** when you can, and say which Android version you used.
2. **UI changes** need a screenshot or short screen recording in the PR.
3. **Keep the user in control** — new automation must never silently tap through sensitive screens (passwords, payments, permission prompts) without telling the user.
4. **No new proprietary dependencies or trackers** (no Firebase, Play Services, ads or analytics SDKs).
5. **Never commit secrets** — no API keys, keystores or `keystore.properties`.
6. **User-facing changes** — update `README.md` in both the English and Korean sections when needed.
7. Keep PRs small and focused; one change per PR is easiest to review.

## Style

- Kotlin: 4-space indentation, match the surrounding style, keep functions focused.
- Commit messages: short imperative summary, e.g. `fix: keep chat bar above keyboard` or `feat: add wake-word setting`.
- Comments and UI text: plain language; the app UI is currently Korean, with English on the roadmap.

## Reporting security issues

Please do not open a public issue for security problems — see [SECURITY.md](SECURITY.md).
