#!/usr/bin/env bash
# Instala e liga um emulador Android com câmera emulada. Uso: emulador.sh <api>
set -euo pipefail
API="$1"
SDK="${ANDROID_HOME:-/usr/local/lib/android/sdk}"
[ -n "${GITHUB_PATH:-}" ] && echo "$SDK/platform-tools" >> "$GITHUB_PATH"
SM="$SDK/cmdline-tools/latest/bin/sdkmanager"
AM="$SDK/cmdline-tools/latest/bin/avdmanager"
export ANDROID_AVD_HOME="$HOME/.android/avd"; mkdir -p "$ANDROID_AVD_HOME"
IMG="system-images;android-$API;google_apis;x86_64"
yes | "$SM" --licenses >/dev/null 2>&1 || true
"$SM" --install "emulator" "platform-tools" "$IMG" >/dev/null
echo no | "$AM" create avd -f -n teste -k "$IMG" -d pixel_5 >/dev/null
CFG="$ANDROID_AVD_HOME/teste.avd/config.ini"
{ echo "hw.camera.back=emulated"; echo "hw.camera.front=emulated"; echo "hw.ramSize=3072"; echo "disk.dataPartition.size=4G"; } >> "$CFG"
nohup "$SDK/emulator/emulator" -avd teste -no-window -no-audio -no-boot-anim -no-snapshot \
  -gpu swiftshader_indirect -camera-back emulated -camera-front emulated -memory 3072 -cores 4 >/tmp/emulador.log 2>&1 &
sleep 8; echo "--- avds:"; "$SDK/emulator/emulator" -list-avds || true
if ! timeout 150 "$SDK/platform-tools/adb" wait-for-device; then
  echo "emulador nao apareceu no adb"; tail -60 /tmp/emulador.log; ls -la "$HOME/.android/avd" "$HOME/.config/.android/avd" 2>&1; df -h /; exit 1
fi
for i in $(seq 1 180); do
  if [ "$("$SDK/platform-tools/adb" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
    echo "emulador API $API pronto"; exit 0
  fi
  sleep 2
done
echo "emulador API $API nao ligou"; tail -40 /tmp/emulador.log; exit 1
