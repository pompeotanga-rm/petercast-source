#!/usr/bin/env bash
# Cattura screenshot 1920x1080 (landscape, senza trasparenza) per la scheda Amazon Appstore
# da un emulatore Android TV o da una Fire TV collegata via adb.
# Uso: tools/capture_store_screenshots.sh <serial> <cartella-output>
set -u
SER="${1:?serial adb}"; OUTD="${2:?cartella output}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PKG=dev.petercast.receiver; FWD=17251
A=(adb -s "$SER")
mkdir -p "$OUTD"
shot() { "${A[@]}" exec-out screencap -p > "$OUTD/$1.png"; echo "  $1.png"; }
pin() { "${A[@]}" shell uiautomator dump /sdcard/s.xml >/dev/null 2>&1; "${A[@]}" exec-out cat /sdcard/s.xml | python3 -c '
import sys,re,xml.etree.ElementTree as ET
for n in ET.fromstring(sys.stdin.read()).iter("node"):
    if n.get("resource-id","").endswith("/pin"):
        d=re.sub(r"\D","",n.get("text",""))
        if len(d)==6: print(d)'; }

"${A[@]}" shell am force-stop $PKG
"${A[@]}" shell am start -W -n $PKG/.MainActivity >/dev/null
sleep 3
shot 01-attesa-pin
P="$(pin)"
"${A[@]}" forward tcp:$FWD tcp:7250 >/dev/null
python3 "$ROOT/tools/petercast_sender.py" --host 127.0.0.1 --port $FWD --pin "$P" --source test --audio test \
  --width 1920 --height 1080 --fps 30 --bitrate 8 --encoder x264 --duration 30 >/dev/null 2>&1 &
SP=$!
sleep 6
shot 02-mirroring
"${A[@]}" shell input keyevent KEYCODE_MENU; sleep 3
shot 90-diagnostica-statistiche   # solo diagnostica: NON per lo store (prefisso 90-)
"${A[@]}" shell input keyevent KEYCODE_MENU
"${A[@]}" shell input keyevent KEYCODE_BACK; sleep 2
kill $SP 2>/dev/null; wait $SP 2>/dev/null
for k in DPAD_LEFT DPAD_LEFT DPAD_RIGHT DPAD_RIGHT; do "${A[@]}" shell input keyevent KEYCODE_$k; done
"${A[@]}" shell input keyevent KEYCODE_DPAD_CENTER; sleep 2
shot 04-info-licenze
"${A[@]}" shell input keyevent KEYCODE_BACK
"${A[@]}" forward --remove tcp:$FWD >/dev/null 2>&1
python3 - "$OUTD" <<'EOF'
import sys, glob, struct
for p in sorted(glob.glob(sys.argv[1] + "/*.png")):
    with open(p, "rb") as f:
        h = f.read(26)
    w, hh = struct.unpack(">II", h[16:24]); ct = h[25]
    print(f"  {p.split('/')[-1]:24} {w}x{hh} catturato {'RGBA → da appiattire in RGB (passo successivo della CI)' if ct == 6 else 'RGB'}")
EOF
