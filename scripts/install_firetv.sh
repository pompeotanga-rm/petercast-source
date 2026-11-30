#!/usr/bin/env bash
# Build, installazione via adb e log su Fire TV.  Uso: scripts/install_firetv.sh <IP-FireTV> [--release]
set -euo pipefail
IP="${1:?uso: $0 <IP-FireTV> [--release]}"
VARIANT=debug; [ "${2:-}" = "--release" ] && VARIANT=release
cd "$(dirname "$0")/.."
PKG=dev.petercast.receiver

command -v adb >/dev/null || { echo "adb mancante (apt install adb / pacman -S android-tools / brew install android-platform-tools)"; exit 2; }
[ -x ./gradlew ] || { echo "gradlew mancante: esegui 'gradle wrapper --gradle-version 8.9' o apri il progetto in Android Studio"; exit 2; }

echo "== build $VARIANT"
./gradlew --no-daemon "assemble${VARIANT^}"
APK="app/build/outputs/apk/$VARIANT/app-$VARIANT.apk"

echo "== connessione a $IP:5555 (accetta il prompt sulla TV la prima volta)"
adb connect "$IP:5555"
for _ in $(seq 20); do adb -s "$IP:5555" get-state 2>/dev/null | grep -q device && break; sleep 1; done
adb -s "$IP:5555" get-state | grep -q device || { echo "dispositivo non autorizzato: abilita Debug ADB e accetta il prompt"; exit 1; }

MODEL="$(adb -s "$IP:5555" shell getprop ro.product.model | tr -d '\r')"
API="$(adb -s "$IP:5555" shell getprop ro.build.version.sdk | tr -d '\r')"
echo "== modello $MODEL · API $API"
case "$MODEL" in
  AFTCA002|AFTCL001|AFTCR001) echo "FAIL: $MODEL usa Vega OS e non può eseguire APK"; exit 1 ;;
esac
[ "${API:-0}" -ge 25 ] || { echo "FAIL: API $API < 25 (minSdk)"; exit 1; }
adb -s "$IP:5555" install -r "$APK"
adb -s "$IP:5555" shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow || true
adb -s "$IP:5555" shell am start -n "$PKG/.MainActivity"
sleep 2
adb -s "$IP:5555" shell netstat -tln 2>/dev/null | grep -q ':7250' && echo "PASS: porta 7250 in ascolto sulla Fire TV" || echo "FAIL: porta 7250 non in ascolto"

echo "== log (Ctrl+C per uscire)"
adb -s "$IP:5555" logcat -c
exec adb -s "$IP:5555" logcat -v time -s PeterCast/Net PeterCast/NSD PeterCast/Video PeterCast/Audio PeterCast/Service PeterCast/Stats AndroidRuntime:E
