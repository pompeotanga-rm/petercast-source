#!/usr/bin/env bash
# Suite completa sull'emulatore Android TV (usata dalla CI, eseguibile anche in locale con un emulatore/Fire TV).
# Output in ci-out/: preflight-device*.txt, screenshots/, sender-e2e*, logcat.
set -u
SER="${1:-emulator-5554}"
cd "$(dirname "$0")/.."
mkdir -p ci-out
A=(adb -s "$SER")
rc_all=0

echo "== 1. Passata DEBUG completa (strumentati, D-pad, ciclo di vita, fuzz)"
./preflight_firetv_check.sh --device "$SER" --target-api 30 --only device > ci-out/preflight-device.txt 2>&1
echo $? > ci-out/preflight-device.exit
"${A[@]}" logcat -d > ci-out/logcat-debug.txt 2>&1

echo "== 2. Screenshot store (dopo lo sblocco del rate limit del fuzzer: 65 s)"
sleep 65
tools/capture_store_screenshots.sh "$SER" ci-out/screenshots > ci-out/screenshots.txt 2>&1

echo "== 3. Passata RELEASE (installazione pulita, APK firmato in CI, R8)"
sleep 65
./preflight_firetv_check.sh --device "$SER" --target-api 30 --only device \
  --apk app/build/outputs/apk/release/app-release.apk --clean-install --no-instrument > ci-out/preflight-device-release.txt 2>&1
echo $? > ci-out/preflight-device-release.exit
"${A[@]}" logcat -d > ci-out/logcat-release.txt 2>&1

echo "== 4. Sender Android end-to-end"
sleep 65
SAPK="$(ls sender/build/outputs/apk/debug/*.apk 2>/dev/null | head -1)"
if [ -n "$SAPK" ]; then
  tools/sender_e2e.sh "$SER" "$SAPK" ci-out/sender-e2e > ci-out/sender-e2e.txt 2>&1
  echo $? > ci-out/sender-e2e.exit
else
  echo "APK sender assente" > ci-out/sender-e2e.txt; echo 1 > ci-out/sender-e2e.exit
fi

echo "== 5. Ricevitore Google Cast (pychromecast via adb forward, video servito dall'host)"
mkdir -p ci-out/cast-media
if command -v ffmpeg >/dev/null; then
  ffmpeg -loglevel error -y -f lavfi -i testsrc=size=1280x720:rate=30 -f lavfi -i sine=frequency=440:sample_rate=44100 \
    -t 20 -c:v libx264 -profile:v main -pix_fmt yuv420p -c:a aac -movflags +faststart ci-out/cast-media/test.mp4
fi
(cd ci-out/cast-media && python3 -m http.server 8000 --bind 0.0.0.0 > ../cast-http.log 2>&1) &
HTTP_PID=$!
"${A[@]}" shell am force-stop dev.petercast.receiver
"${A[@]}" logcat -c
"${A[@]}" shell am start -n dev.petercast.receiver/.MainActivity >/dev/null 2>&1
sleep 8
# Porta effettiva del NOSTRO server: l'immagine Android TV con Google Play Services ha gia' un Chromecast
# integrato sulla 8009, quindi PeterCast ripiega su 8010-8012 (annunciata via mDNS).
CPORT="$("${A[@]}" logcat -d -s PeterCast/Cast:V | grep -o "in ascolto su TCP [0-9]*" | tail -1 | grep -o "[0-9]*$")"
echo "porta Cast di PeterCast: ${CPORT:-non trovata}" > ci-out/cast-e2e.txt
"${A[@]}" forward tcp:18009 tcp:"${CPORT:-8009}"
python3 tools/cast_e2e.py --host 127.0.0.1 --port 18009 --expect-ours --url http://10.0.2.2:8000/test.mp4 >> ci-out/cast-e2e.txt 2>&1
rc=$?
[ -n "$CPORT" ] || { echo "[FAIL] C0b porta del server Cast non trovata nel logcat" >> ci-out/cast-e2e.txt; rc=1; }
"${A[@]}" logcat -d > ci-out/logcat-cast.txt 2>&1
if grep -q "_googlecast._tcp" ci-out/logcat-cast.txt && grep -q "registrato 'PeterCast-" ci-out/logcat-cast.txt; then
  echo "[PASS] C0 servizio _googlecast._tcp registrato con NsdManager" >> ci-out/cast-e2e.txt
else
  echo "[FAIL] C0 registrazione NSD _googlecast._tcp non trovata nel logcat" >> ci-out/cast-e2e.txt; rc=1
fi
if grep -E "FATAL EXCEPTION|AndroidRuntime: Process: dev.petercast" ci-out/logcat-cast.txt >/dev/null; then
  echo "[FAIL] crash dell'app durante il collaudo Cast" >> ci-out/cast-e2e.txt; rc=1
fi
echo "---- logcat Cast (estratto)" >> ci-out/cast-e2e.txt
grep -E "PeterCast/(Cast|NSD|CastTls|CastPlayer|Service)|AndroidRuntime" ci-out/logcat-cast.txt | tail -60 >> ci-out/cast-e2e.txt
# Download del sender dal QR (porta 7251): pagina HTML e APK valido del pacchetto dev.petercast.sender
"${A[@]}" forward tcp:7251 tcp:7251
if curl -sf -m 10 http://127.0.0.1:7251/ | grep -q "petercast-sender.apk" && \
   curl -sf -m 30 -o ci-out/downloaded-sender.apk http://127.0.0.1:7251/petercast-sender.apk && \
   unzip -p ci-out/downloaded-sender.apk AndroidManifest.xml >/dev/null 2>&1; then
  SDKH="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
  AAPT2="$(ls -d "$SDKH"/build-tools/*/aapt2 2>/dev/null | sort -V | tail -1)"
  PKG="$("$AAPT2" dump badging ci-out/downloaded-sender.apk 2>&1 | grep -o "package: name='[^']*'" | head -1)"
  [ -n "$PKG" ] || PKG="(aapt2=$AAPT2: $("$AAPT2" dump badging ci-out/downloaded-sender.apk 2>&1 | head -2 | tr '\n' ' '))"
  if echo "$PKG" | grep -q "dev.petercast.sender"; then echo "[PASS] Q1 download del sender dal QR ($PKG, $(stat -c %s ci-out/downloaded-sender.apk) byte)" >> ci-out/cast-e2e.txt
  else echo "[FAIL] Q1 APK scaricato ma pacchetto inatteso: '$PKG'" >> ci-out/cast-e2e.txt; rc=1; fi
else
  echo "[FAIL] Q1 download del sender dal QR non riuscito (porta 7251)" >> ci-out/cast-e2e.txt; rc=1
fi
if curl -s --path-as-is -m 5 -o /dev/null -w "%{http_code}" http://127.0.0.1:7251/../../etc/passwd | grep -q "^40[04]$"; then
  echo "[PASS] Q2 percorsi diversi da / e dall'APK rifiutati" >> ci-out/cast-e2e.txt
else echo "[FAIL] Q2 percorso arbitrario non rifiutato" >> ci-out/cast-e2e.txt; rc=1; fi
ST="$(curl -sf -m 5 http://127.0.0.1:7251/status.json)"
if echo "$ST" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["app"]=="petercast" and isinstance(d["adbEnabled"],bool) and isinstance(d["adbListening"],bool)' 2>/dev/null; then
  echo "[PASS] Q3 stato del Debug ADB esposto dalla TV per il Sender: $ST" >> ci-out/cast-e2e.txt
else echo "[FAIL] Q3 /status.json non valido: '$ST'" >> ci-out/cast-e2e.txt; rc=1; fi
"${A[@]}" forward --remove tcp:7251 || true
# ---- AirPlay sull'app reale (libpetercast_airplay.so) ----
APORT="$(grep -o "AirPlay attivo su TCP [0-9]*" ci-out/logcat-cast.txt | tail -1 | grep -o "[0-9]*$")"
if [ -z "$APORT" ]; then
  echo "[FAIL] D1 server AirPlay non avviato: $(grep -E "PeterCast/AirPlay|AirPlayJNI|UnsatisfiedLink" ci-out/logcat-cast.txt | tail -3 | tr '\n' ' ')" >> ci-out/cast-e2e.txt; rc=1
else
  if grep -q "pubblicato .*_raop._tcp" ci-out/logcat-cast.txt && grep -q "pubblicato .*_airplay._tcp" ci-out/logcat-cast.txt; then
    echo "[PASS] D1 AirPlay su TCP $APORT, _raop._tcp e _airplay._tcp pubblicati con NsdManager" >> ci-out/cast-e2e.txt
  else
    echo "[FAIL] D1 AirPlay su TCP $APORT ma servizi mDNS non pubblicati" >> ci-out/cast-e2e.txt; rc=1
  fi
  "${A[@]}" forward tcp:17000 tcp:"$APORT"
  python3 - >> ci-out/cast-e2e.txt 2>&1 <<'PY' || rc=1
import plistlib, socket, re, sys
def rtsp(method, path, body=b"", ctype=None):
    s = socket.create_connection(("127.0.0.1", 17000), timeout=10)
    h = f"{method} {path} RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: AirPlay/625.3.1\r\n"
    if ctype: h += f"Content-Type: {ctype}\r\n"
    s.sendall((h + f"Content-Length: {len(body)}\r\n\r\n").encode() + body)
    d = b""
    while b"\r\n\r\n" not in d:
        c = s.recv(4096)
        if not c: break
        d += c
    head, _, rest = d.partition(b"\r\n\r\n")
    m = re.search(rb"Content-Length: (\d+)", head, re.I); n = int(m.group(1)) if m else 0
    while len(rest) < n:
        c = s.recv(4096)
        if not c: break
        rest += c
    s.close()
    return int(head.split(b" ")[1]) if head.startswith(b"RTSP/") else -1, rest[:n]
bad = 0
st, body = rtsp("GET", "/info")
info = plistlib.loads(body) if st == 200 and body else {}
ok = st == 200 and "deviceID" in info and "features" in info
print(f"[{'PASS' if ok else 'FAIL'}] D2 GET /info sull'app: status={st} name={info.get('name')} deviceID={info.get('deviceID')}")
bad += not ok
st, body = rtsp("POST", "/pair-setup-pin", plistlib.dumps({"method": "pin", "user": "AA:BB"}, fmt=plistlib.FMT_BINARY),
                "application/x-apple-binary-plist")
srp = False
try: srp = "salt" in plistlib.loads(body)
except Exception: pass
print(f"[{'PASS' if not srp else 'FAIL'}] D3 abbinamento senza PIN mostrato rifiutato: status={st}")
bad += srp
sys.exit(1 if bad else 0)
PY
  "${A[@]}" forward --remove tcp:17000 || true
  sleep 1
  if "${A[@]}" shell pidof dev.petercast.receiver >/dev/null; then echo "[PASS] D4 app viva dopo le richieste AirPlay" >> ci-out/cast-e2e.txt
  else echo "[FAIL] D4 l'app si e' chiusa durante il collaudo AirPlay" >> ci-out/cast-e2e.txt; rc=1; fi
fi
"${A[@]}" logcat -d > ci-out/logcat-cast.txt 2>&1
if grep -E "FATAL EXCEPTION|Fatal signal|AndroidRuntime: Process: dev.petercast" ci-out/logcat-cast.txt >/dev/null; then
  echo "[FAIL] crash (Java o nativo) nel logcat: $(grep -E "FATAL EXCEPTION|Fatal signal" ci-out/logcat-cast.txt | head -2 | tr '\n' ' ')" >> ci-out/cast-e2e.txt; rc=1
fi
echo $rc > ci-out/cast-e2e.exit
"${A[@]}" forward --remove tcp:18009 || true
kill $HTTP_PID 2>/dev/null || true

echo "== 5. Installazione dal telefono: client ADB del sender contro l'adbd reale dell'emulatore"
# L'emulatore espone il suo adbd su localhost:<porta seriale+1>. Il server adb dell'host lo occupa:
# lo si ferma, il client del sender si collega con la chiave gia' autorizzata dell'host, poi si riavvia.
EPORT=$(( ${SER#emulator-} + 1 ))
REL="$PWD/app/build/outputs/apk/release/app-release.apk"
adb kill-server >/dev/null 2>&1; sleep 2
PETERCAST_ADB_TARGET="127.0.0.1:$EPORT" PETERCAST_ADB_APK="$REL" ./gradlew --no-daemon -q \
  :sender:testDebugUnitTest --tests 'dev.petercast.sender.adb.AdbClientTest' --rerun > ci-out/adb-install.txt 2>&1
rc_i=$?
adb start-server >/dev/null 2>&1; "${A[@]}" wait-for-device; sleep 3
python3 - "$rc_i" >> ci-out/adb-install.txt <<'PY'
import glob, sys, xml.etree.ElementTree as ET
ok = sys.argv[1] == "0"
for p in glob.glob("sender/build/test-results/testDebugUnitTest/*AdbClientTest.xml"):
    r = ET.parse(p).getroot()
    for tc in r.iter("testcase"):
        st = "SKIP" if tc.find("skipped") is not None else ("FAIL" if tc.find("failure") is not None or tc.find("error") is not None else "PASS")
        print(f"[{st}] I {tc.get('name')}")
        if tc.get("name") == "realDevice" and st != "PASS": ok = False
    out = r.find("system-out")
    if out is not None and out.text: print(out.text.strip())
print("[PASS] I1 installazione via client ADB del sender" if ok else "[FAIL] I1 installazione via client ADB del sender")
sys.exit(0 if ok else 1)
PY
rc_i=$?
if "${A[@]}" shell pm list packages dev.petercast.receiver | grep -q dev.petercast.receiver; then
  echo "[PASS] I2 pacchetto dev.petercast.receiver presente dopo l'installazione dal client" >> ci-out/adb-install.txt
else echo "[FAIL] I2 pacchetto assente dopo l'installazione" >> ci-out/adb-install.txt; rc_i=1; fi
echo $rc_i > ci-out/adb-install.exit

for f in preflight-device preflight-device-release sender-e2e cast-e2e adb-install; do
  echo "---- $f (exit $(cat ci-out/$f.exit))"; cat "ci-out/$f.txt"
  [ "$(cat ci-out/$f.exit)" = "0" ] || rc_all=1
done
cat ci-out/screenshots.txt
exit $rc_all
