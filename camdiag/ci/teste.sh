#!/usr/bin/env bash
# Instala o APK no emulador, roda o autoteste com a câmera emulada e junta as provas em ./saida
set -uo pipefail
APK="$1"; OUT="${2:-saida}"; PKG=com.xandydrummer.camerapro
mkdir -p "$OUT"
adb shell wm size 720x1600; adb shell wm density 320
adb install -r -g "$APK" || exit 1
adb logcat -G 8M; adb logcat -c
adb shell am start -W -n $PKG/.MainActivity
sleep 6; adb exec-out screencap -p > "$OUT/1-inicio.png"
adb shell am force-stop $PKG; sleep 1
adb shell am start -W -n $PKG/.MainActivity --ez autoteste true --ez manter true
fim=0
for i in $(seq 1 200); do
  sleep 2
  [ "$i" = 4 ] && adb exec-out screencap -p > "$OUT/2-testando.png"
  if adb logcat -d -s CameraPro:I | grep -q "AUTOTESTE FIM"; then fim=1; break; fi
  if ! adb shell pidof $PKG >/dev/null; then echo "O APP FECHOU"; break; fi
done
sleep 1; adb exec-out screencap -p > "$OUT/3-fim.png"
adb logcat -d -s CameraPro:I | sed 's/^.*CameraPro *: //' > "$OUT/diario.txt"
adb logcat -d -b crash > "$OUT/quedas.txt"
adb logcat -d | grep -iE "camera|DngCreator" | tail -400 > "$OUT/sistema.txt"
adb pull /sdcard/DCIM/CameraPro "$OUT/fotos" >/dev/null 2>&1
grep AUTOTESTE "$OUT/diario.txt"
[ -s "$OUT/quedas.txt" ] && head -40 "$OUT/quedas.txt"
[ "$fim" = 1 ] && grep -q "AUTOTESTE FIM.*problemas=0" "$OUT/diario.txt"
