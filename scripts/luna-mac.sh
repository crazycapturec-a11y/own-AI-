#!/usr/bin/env bash
# LUNA on a Mac (macOS 12 Monterey or newer).
# Installs Android command-line tools, creates an Android virtual phone, starts it,
# installs LUNA and opens the app.
#
# Usage: bash scripts/luna-mac.sh [path/to/LUNA-1.7.3-mac.apk]
# If no APK path is given, the script looks next to the repo root and then downloads
# LUNA-1.7.3-mac.apk from the GitHub release.
set -euo pipefail

APK="${1:-}"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
CMDLINE_VERSION="15859902"
SYSTEM_IMAGE="system-images;android-35;google_apis"
AVD_NAME="luna_phone"
RELEASE_APK_URL="https://github.com/crazycapturec-a11y/LUNA-AI-/releases/download/v1.7.3/LUNA-1.7.3-mac.apk"

case "$(uname -m)" in
  arm64)  ABI="arm64-v8a"; TOOLS_ZIP="commandlinetools-mac_arm64-${CMDLINE_VERSION}_latest.zip" ;;
  x86_64) ABI="x86_64";    TOOLS_ZIP="commandlinetools-mac_x86_64-${CMDLINE_VERSION}_latest.zip" ;;
  *) echo "Unsupported Mac CPU: $(uname -m)"; exit 1 ;;
esac

if [ -z "$APK" ]; then
  SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
  for candidate in "$SCRIPT_DIR/../LUNA-1.7.3-mac.apk" "./LUNA-1.7.3-mac.apk"; do
    if [ -f "$candidate" ]; then
      APK="$candidate"
      break
    fi
  done
fi
if [ -z "$APK" ]; then
  APK="/tmp/LUNA-1.7.3-mac.apk"
  echo "Downloading LUNA APK..."
  curl -fL -o "$APK" "$RELEASE_APK_URL"
fi
if [ ! -f "$APK" ]; then
  echo "APK not found: $APK"
  exit 1
fi

# sdkmanager needs Java. Android Studio ships its own Java runtime.
if ! command -v java >/dev/null 2>&1; then
  if [ -d "/Applications/Android Studio.app/Contents/jbr/Contents/Home" ]; then
    export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
    export PATH="$JAVA_HOME/bin:$PATH"
  else
    echo "Java not found. Install Android Studio (it includes Java), then run this script again."
    exit 1
  fi
fi

if [ ! -x "$SDK/cmdline-tools/latest/bin/sdkmanager" ]; then
  echo "Installing Android command-line tools into $SDK ..."
  mkdir -p "$SDK/cmdline-tools"
  TMP_DIR="$(mktemp -d)"
  curl -fL -o "$TMP_DIR/tools.zip" "https://dl.google.com/android/repository/${TOOLS_ZIP}"
  unzip -q "$TMP_DIR/tools.zip" -d "$TMP_DIR"
  rm -rf "$SDK/cmdline-tools/latest"
  mv "$TMP_DIR/cmdline-tools" "$SDK/cmdline-tools/latest"
  rm -rf "$TMP_DIR"
fi

export ANDROID_HOME="$SDK"
export ANDROID_SDK_ROOT="$SDK"
SDKMANAGER="$SDK/cmdline-tools/latest/bin/sdkmanager"
AVDMANAGER="$SDK/cmdline-tools/latest/bin/avdmanager"
ADB="$SDK/platform-tools/adb"
EMULATOR="$SDK/emulator/emulator"

echo "Accepting Android SDK licenses..."
( yes | "$SDKMANAGER" --sdk_root="$SDK" --licenses >/dev/null 2>&1 ) || true

echo "Installing the Android Emulator and the Android 15 (API 35) system image for $ABI ..."
"$SDKMANAGER" --sdk_root="$SDK" "platform-tools" "emulator" "${SYSTEM_IMAGE};${ABI}"

if ! "$AVDMANAGER" list avd | grep -q "Name: ${AVD_NAME}$"; then
  echo "Creating virtual phone ${AVD_NAME} ..."
  echo "no" | "$AVDMANAGER" create avd -n "$AVD_NAME" -k "${SYSTEM_IMAGE};${ABI}" -d "medium_phone" --force
fi

if ! "$ADB" devices | grep -q "emulator-.*device"; then
  echo "Starting the Android Emulator..."
  mkdir -p "$HOME/Library/Logs"
  nohup "$EMULATOR" -avd "$AVD_NAME" -no-snapshot-load >"$HOME/Library/Logs/luna-emulator.log" 2>&1 &
fi

"$ADB" wait-for-device
echo "Waiting for Android to finish booting (first start can take a few minutes)..."
TRIES=0
until [ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; do
  sleep 2
  TRIES=$((TRIES + 1))
  if [ "$TRIES" -ge 180 ]; then
    echo "The emulator did not finish booting. See $HOME/Library/Logs/luna-emulator.log"
    echo "You can also start it from Android Studio: Device Manager -> $AVD_NAME -> Play."
    exit 1
  fi
done

echo "Installing LUNA ..."
"$ADB" install -r "$APK"
"$ADB" shell pm grant io.luna.android android.permission.RECORD_AUDIO 2>/dev/null || true
"$ADB" shell pm grant io.luna.android android.permission.POST_NOTIFICATIONS 2>/dev/null || true
"$ADB" shell am start -n io.luna.android/io.luna.android.ui.MainActivity

cat <<'EOF'

LUNA is installed and open in the emulator window.

Finish these steps inside the emulator:
1. Allow the microphone and notification prompts.
2. Open Settings -> Accessibility -> "LUNA Accessibility" and turn it on.
3. Open Settings -> Apps -> LUNA -> "Display over other apps" (Appear on top) and allow it.
4. Open LUNA -> Settings and add your AI provider key.

Note: the first time, macOS may ask for microphone access for the emulator. Click Allow.
EOF
