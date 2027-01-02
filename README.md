# LUNA

LUNA is a futuristic Android voice & vision AI assistant with a neon-green OLED interface.
It controls your phone with your own AI keys: live voice, screen understanding, routines,
schedules, event triggers, offline wake word, on-device memory and safety rules.

LUNA is an independent fork of [AirPilot](https://github.com/0PeterAdel/airpilot) by Peter Adel
(Apache License 2.0). All original AirPilot functionality is preserved.
See [NOTICE](NOTICE) for the required attribution and the list of fork changes.

## Branding

- Theme: Futuristic Black + Neon Green
- Background `#050505` · Surface `#101410` · Primary accent `#39FF14` · Secondary `#17351C`
- Text `#F5F5F5` · Secondary text `#858585`
- Mark: half-moon crescent

## Screens

- **Home** — LUNA mark, animated half-moon orb, assistant status, voice button,
  Listening / Thinking / Speaking indicators, provider connection pill, quick-access cards,
  recent interactions.
- **Assistant** — large animated radial voice visualizer driven by live audio bands,
  microphone status, state chip, conversation timeline, start/stop voice session.
- **Automations** — Saved Routines, Scheduled Tasks, Wake Word, Screen LUNA,
  Event Triggers & Notification Copilot, Record by Demonstration, keep-alive rules.
- **Memory** — memory master toggle, overview counts, saved facts preview,
  entry to full Memory Center (facts, playbooks, history).
- **Settings** — AI provider & models, wake word, Screen LUNA, memory, routines,
  schedules, keep-alive, permission status (Accessibility, Microphone, Notifications,
  Battery), widget, updates, About & Credits, replay setup.
- **ORION companion** — animated floating robot, the only floating control. Tap to open
the assistant, drag to move it, and watch it react while it listens, thinks, speaks,
acts on screen and reports errors. It glides to a safe spot near each tap or swipe.
- **Floating HUD** — half-moon branded floating pill with live FFT bars, status label,
tappable dock slot and 1-tap Stop.

## Preserved functionality

Gemini Live voice, Smart Vision, Gemini / OpenRouter / Groq / Ollama / OpenAI-compatible
providers, OpenRouter OAuth, encrypted key storage, wake word ONNX engine, routines and
record-by-demonstration, task scheduler, event triggers, notification listener, Screen LUNA
spotlight, memory system, accessibility control, keep-alive services, existing databases
and preference keys.

## Guide & GitHub

- User guide (English · தமிழ் · සිංහල): [docs/LUNA-User-Guide-EN-TA-SI.pdf](docs/LUNA-User-Guide-EN-TA-SI.pdf)
- Star LUNA on GitHub from **Settings → About → Enjoying LUNA?** or the overflow menu.

## Build

Requirements: JDK 21, Android SDK (compileSdk 37, build-tools 37).

```bash
./gradlew assembleDebug        # APK -> app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest    # JVM unit tests
./gradlew assembleRelease      # unsigned/minified release build
```

Create `local.properties` with `sdk.dir=/path/to/android-sdk` if Android Studio does not
create it for you.

Extra native libraries (for Intel Mac emulators) can be added with a Gradle property:

```bash
./gradlew assembleRelease -Pluna.abis=arm64-v8a,armeabi-v7a,x86_64,x86
```

## Run on a Mac (macOS 12+)

LUNA runs on a Mac inside the Android Emulator. See [docs/RUN-ON-MACOS.md](docs/RUN-ON-MACOS.md)
or run `bash scripts/luna-mac.sh`. The release page has a universal APK
(`LUNA-1.7.3-mac.apk`) with ARM and x86/x86_64 libraries.

## License & attribution

- Code: Apache License 2.0 ([LICENSE](LICENSE)).
- Attribution: keep [NOTICE](NOTICE) and per-file `SPDX` headers. Cite AirPilot with a link
  to https://github.com/0PeterAdel/airpilot in docs and the About screen.
- Trademark: do not use the AirPilot name or logos for fork branding.
