#!/usr/bin/env bash
# Instala o APK no emulador, roda o autoteste com a câmera emulada e junta as provas em ./saida
set -uo pipefail
APK="$1"; OUT="${2:-saida}"; PKG=com.xandydrummer.camerapro
mkdir -p "$OUT"
foto() { adb exec-out screencap -p > "$OUT/$1.png"; }
toque() { adb shell input tap "$1" "$2"; sleep "${3:-1}"; }
abrir() { adb shell am force-stop $PKG; sleep 1; adb shell am start -W -n $PKG/.MainActivity "$@" | grep -E "TotalTime|Error"; }
diario() { adb logcat -d -s CameraPro:I | sed 's/^.*CameraPro *: //'; }
esperar() {   # esperar <texto> <segundos>
  for i in $(seq 1 "$2"); do diario 2>/dev/null | grep "$1" >/dev/null && return 0; adb shell pidof $PKG >/dev/null || { echo "O APP FECHOU"; return 1; }; sleep 1; done
  echo "nao apareceu: $1"; return 1
}
# Tela igual a do Poco C65 (720x1600), com os tres botoes de navegacao
adb shell wm size 720x1600; adb shell wm density 320
adb shell cmd overlay enable com.android.internal.systemui.navbar.threebutton >/dev/null 2>&1
adb shell cmd overlay enable com.android.internal.display.cutout.emulation.tall >/dev/null 2>&1
adb shell settings put global hide_error_dialogs 1
sleep 8
adb install -r -g "$APK" || exit 1
adb logcat -G 16M; adb logcat -c; erro=0

echo "== 1. autoteste completo"
abrir --ez autoteste true --ez manter true --ez revelar true
esperar "AUTOTESTE FIM" 420 || erro=1
foto fim; diario > "$OUT/1-autoteste.txt"
adb pull /sdcard/DCIM/CameraPro "$OUT/fotos" >/dev/null 2>&1
grep AUTOTESTE "$OUT/1-autoteste.txt"
grep -q "AUTOTESTE FIM.*problemas=0" "$OUT/1-autoteste.txt" || erro=1

echo "== 2. falhas simuladas: RAW some duas vezes e o gravador do Android quebra"
adb logcat -c
abrir --ei perder_raw 2 --ez quebrar_dng true --es formato RAW
esperar "sessão pronta" 30 || erro=1; sleep 3; foto falha-antes
toque 360 1430 1                     # disparo
esperar "salvo .*dng" 60 || erro=1; sleep 1; foto falha-simulada
adb logcat -c; toque 360 1430 1; esperar "salvo .*dng" 30 || erro=1     # a segunda ja deve usar o jeito certo
diario > "$OUT/2-falhas-segunda.txt"; cat "$OUT/2-falhas-segunda.txt" | tail -12

sleep 2; toque 116 1430 6; foto fotos-raw; adb shell input keyevent BACK
echo "== 3. telas"
adb logcat -c; abrir --es formato JPEG; esperar "sessão pronta" 30 || erro=1; sleep 4; foto tela-auto
toque 360 500 1; foto tela-toque-foco
adb shell input swipe 560 1140 440 1140 500; sleep 1; foto tela-iso-manual
toque 210 1050; adb shell input swipe 400 1140 640 1140 700; sleep 1; foto tela-tempo
toque 300 40; toque 420 40; toque 540 40 2; foto tela-ajudas
toque 660 40 4; foto tela-menu; adb shell input keyevent BACK; sleep 1
toque 620 1242 4; foto tela-acao
toque 116 1430 5; foto tela-fotos; adb shell input keyevent BACK; sleep 2
echo "-- sair e voltar no meio de uma foto"
adb logcat -c; adb shell input tap 360 1430; adb shell input keyevent HOME; sleep 3
adb shell am start -W -n $PKG/.MainActivity >/dev/null; esperar "sessão pronta" 20 || erro=1
sleep 2; adb logcat -c; toque 360 1430 1; esperar "salvo " 40 || erro=1; foto tela-volta
diario > "$OUT/3-telas.txt"

echo "-- quatro disparos seguidos"
adb logcat -c; for i in 1 2 3 4; do adb shell input tap 360 1430; done
for i in $(seq 1 40); do n=$(diario | grep -c "^salvo "); [ "$n" -ge 4 ] && break; sleep 1; done
echo "fotos salvas: $n de 4 em $i s"; diario > "$OUT/6-quatro.txt"; [ "$n" = 4 ] || erro=1
echo "-- RAW impossivel: tem de sobrar um JPEG"
adb logcat -c; abrir --ei perder_raw 9 --es formato RAW; esperar "sessão pronta" 30 || erro=1; sleep 3
toque 360 1430 1; esperar "salvo .*jpg" 90 || erro=1; sleep 2; foto raw-impossivel; diario > "$OUT/5-raw-impossivel.txt"
grep -E "FALHA|salvo|aviso" "$OUT/5-raw-impossivel.txt"
adb logcat -c; toque 360 1430 1; esperar "salvo .*jpg" 40 || erro=1; echo "-- segunda vez (nao pode repetir a espera inteira):"; diario | grep -E "FALHA|salvo"

echo "== 4. uso baguncado: toques ao acaso"
adb logcat -c
adb shell monkey -p $PKG --pct-touch 75 --pct-motion 15 --pct-appswitch 5 --pct-syskeys 0 --pct-majornav 5 --throttle 60 -s 7 1500 2>&1 | tail -3
sleep 2; diario | tail -30 > "$OUT/4-aleatorio.txt"
abrir; esperar "sessão pronta" 30 || { echo "nao voltou a abrir"; erro=1; }
sleep 2; foto depois

echo "== 5. recorte no meio da tela"
adb shell am force-stop $PKG
adb shell wm size reset; adb shell wm density reset
adb shell cmd overlay enable-exclusive --category com.android.internal.display.cutout.emulation.tall; sleep 8
adb logcat -c; abrir --es formato JPEG; esperar "sessão pronta" 30 || erro=1; sleep 4; foto recorte
diario | grep bordas
adb shell pm revoke $PKG android.permission.CAMERA; sleep 1; abrir; sleep 3; foto permissao
adb shell pm grant $PKG android.permission.CAMERA

adb logcat -d -b crash > "$OUT/quedas.txt"
adb logcat -d | grep -iE "camera|imagereader|bufferqueue|surfacetexture" | grep -vE " (I|D|V) " | tail -200 > "$OUT/sistema.txt"
if grep -q "Process: $PKG" "$OUT/quedas.txt"; then echo "HOUVE QUEDA"; grep -A25 "Process: $PKG" "$OUT/quedas.txt" | head -60; erro=1; fi
echo "resultado: erro=$erro"
exit $erro
