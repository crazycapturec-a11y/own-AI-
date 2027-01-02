# Run LUNA on a Mac (macOS 12 Monterey or newer)

LUNA is an Android app. On a Mac it runs inside the official Android Emulator, which is a
virtual Android phone on your screen. LUNA then works inside that virtual phone: voice, screen
reading, routines, memory and ORION all work there.

**Limit:** LUNA controls the virtual phone, not macOS itself. It cannot tap Mac apps or read
your Mac screen.

## What you need

- macOS 12 Monterey or newer (Intel or Apple chip).
- 16 GB RAM and 16 GB free disk space (recommended).
- Internet access.

## Option A - Use Android Studio (easiest)

1. Download and install Android Studio for your chip (Intel or Apple silicon):
   <https://developer.android.com/studio>
   Android Studio supports macOS 12 and newer.
2. Download the Mac APK from the release page:
   <https://github.com/crazycapturec-a11y/LUNA-AI-/releases/download/v1.7.3/LUNA-1.7.3-mac.apk>
3. Open Android Studio -> **More Actions** -> **Virtual Device Manager** -> **Create device**.
4. Pick **Medium Phone** (or any phone), then download the **Android 15 (API 35)** system image:
   - Apple silicon Mac: **arm64-v8a**
   - Intel Mac: **x86_64**
5. Start the virtual phone, then drag `LUNA-1.7.3-mac.apk` into the emulator window to install it.
6. Finish the setup steps below.

## Option B - Use the script (Terminal)

1. Save the APK as `LUNA-1.7.3-mac.apk` in the repo's parent folder (or pass its path).
2. In Terminal, from the repo folder, run:

   ```bash
   bash scripts/luna-mac.sh
   ```

   Or with your own APK path:

   ```bash
   bash scripts/luna-mac.sh ~/Downloads/LUNA-1.7.3-mac.apk
   ```

The script installs the Android command-line tools (if missing), the emulator, the Android 15
system image for your chip, creates the virtual phone `luna_phone`, starts it, installs LUNA and
opens the app. If Java is missing, install Android Studio first (it includes Java) or a JDK 17+.

## Setup inside the emulator (both options)

1. Allow the **microphone** and **notifications** prompts.
2. Settings -> **Accessibility** -> **LUNA Accessibility** -> turn on.
3. Settings -> **Apps** -> **LUNA** -> **Display over other apps** (Appear on top) -> allow.
4. Open **LUNA** -> **Settings** -> add your AI provider key (Gemini, OpenRouter, Groq, OpenAI-compatible or Ollama).

## Notes

- The emulator uses your Mac microphone and camera. macOS may ask for microphone permission for
  Android Studio or the emulator the first time; click **Allow**.
- Keep the emulator window open while you use LUNA.
- The APK on the release page is universal: it contains ARM (real phones and Apple silicon Macs)
  and x86/x86_64 (Intel Macs) native libraries.
- Optional extras such as Screen LUNA and accessibility actions apply to apps inside the
  virtual phone.
