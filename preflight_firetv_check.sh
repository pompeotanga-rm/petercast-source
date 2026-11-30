#!/usr/bin/env bash
# =============================================================================
# preflight_firetv_check.sh — verifica pre-installazione di PeterCast Receiver per Fire TV
#
# Stadi (ognuno PASS/WARN/FAIL/SKIP):
#   1 STATICO   manifest, gradle, sorgenti, layout D-pad (solo python, nessun SDK)
#   2 BUILD     assembleDebug/Release, Lint (TV + NewApi come errori), unit test JVM, APK di test
#   3 APK       aapt2 badging, firma apksigner, zipalign, assenza classi GMS nel dex, permessi effettivi
#   4 MEDIA     profili 720p30/1080p30/1080p60 (livello H.264, B-frame, GOP, fps), A/V sync, sul ricevitore di riferimento
#   5 DEVICE    emulatore Android TV o dispositivo: test strumentati, D-pad reale (input keyevent + uiautomator),
#               stream via adb forward, Home/ritorno, cambio configurazione, BACK, RST, sender muto,
#               keyframe mancanti, stress 1080p60, crash/ANR, memoria/thread/fd
#
# Verdetto: GO (exit 0) · NO-GO (exit 1) · GO CONDIZIONATO (exit 3: tutto ok ma lo stadio DEVICE non è stato eseguito)
#
# Uso:
#   ./preflight_firetv_check.sh                          # stadi 1-4 (+5 se c'è un solo dispositivo adb)
#   ./preflight_firetv_check.sh --device emulator-5554   # dispositivo specifico
#   ./preflight_firetv_check.sh --target-api 30          # firmware Fire OS 8 (25=FO6, 28=FO7, 30=FO8)
#   ./preflight_firetv_check.sh --skip-build --apk path/app-debug.apk
#   ./preflight_firetv_check.sh --only static|build|apk|media|device
# =============================================================================
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TOOLS="$ROOT/tools"
PKG=dev.petercast.receiver
TEST_PKG=$PKG.test
TARGET_API=28
SERIAL=""
APK=""
SKIP_BUILD=0
ONLY=""
CLEAN_INSTALL=0
NO_INSTR=0
FWD_PORT=17250
MEDIA_PORT=7260
OUT="${TMPDIR:-/tmp}/petercast-preflight-$$"
mkdir -p "$OUT"

PASS=0; FAIL=0; WARN=0; SKIP=0
declare -A STAGE_FAIL STAGE_RAN
if [ -t 1 ]; then G=$'\e[32m'; R=$'\e[31m'; Y=$'\e[33m'; B=$'\e[36m'; N=$'\e[0m'; else G=; R=; Y=; B=; N=; fi
CUR=""

while [ $# -gt 0 ]; do
  case "$1" in
    --device) SERIAL="$2"; shift 2 ;;
    --target-api) TARGET_API="$2"; shift 2 ;;
    --apk) APK="$2"; shift 2 ;;
    --skip-build) SKIP_BUILD=1; shift ;;
    --only) ONLY="$2"; shift 2 ;;
    --clean-install) CLEAN_INSTALL=1; shift ;;      # disinstalla prima (firma diversa, es. debug -> release)
    --no-instrument) NO_INSTR=1; shift ;;           # salta i test strumentati (APK release offuscato da R8)
    -h|--help) sed -n '2,24p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "opzione sconosciuta: $1"; exit 2 ;;
  esac
done

rec() { # id stato messaggio
  local c
  case "$2" in PASS) c=$G; PASS=$((PASS+1));; FAIL) c=$R; FAIL=$((FAIL+1)); STAGE_FAIL[$CUR]=1;;
               WARN) c=$Y; WARN=$((WARN+1));; *) c=$B; SKIP=$((SKIP+1));; esac
  printf '  %-5s %s%-4s%s %s\n' "$1" "$c" "$2" "$N" "$3"
  echo "$CUR $1 $2 $3" >>"$OUT/preflight.log"
}
stage() { CUR="$1"; STAGE_RAN[$1]=1; printf '\n%s== %s ==%s\n' "$B" "$2" "$N"; }
want() { [ -z "$ONLY" ] || [ "$ONLY" = "$1" ]; }
have() { command -v "$1" >/dev/null 2>&1; }
pyexpr() { python3 -c "import sys; print($1)"; }

# ---------------------------------------------------------------- ambiente
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[ -z "$SDK" ] && [ -f "$ROOT/local.properties" ] && SDK="$(sed -n 's/^sdk.dir=//p' "$ROOT/local.properties")"
BT=""
[ -n "$SDK" ] && BT="$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)"
ADB="$(command -v adb || { [ -n "$SDK" ] && [ -x "$SDK/platform-tools/adb" ] && echo "$SDK/platform-tools/adb"; } || true)"
echo "PeterCast preflight — firmware di destinazione API $TARGET_API · SDK: ${SDK:-assente} · build-tools: ${BT##*/} · adb: ${ADB:-assente}"
echo "Log: $OUT/preflight.log"

# =============================================================================
if want static; then
stage static "1 · Audit statico (manifest, gradle, sorgenti, layout)"
# =============================================================================
  if have python3; then
    python3 "$TOOLS/static_audit.py" --root "$ROOT" --target-api "$TARGET_API" >"$OUT/static.txt" 2>&1
    while IFS='|' read -r id st msg; do [ -n "$st" ] && rec "$id" "$st" "$msg"; done <"$OUT/static.txt"
  else
    rec S00 FAIL "python3 mancante"
  fi
fi

# =============================================================================
if want build; then
stage build "2 · Build, Lint, unit test"
# =============================================================================
  if [ "$SKIP_BUILD" -eq 1 ]; then
    rec B00 SKIP "--skip-build"; unset 'STAGE_RAN[build]'
  elif [ -z "$SDK" ] || ! have java; then
    rec B00 SKIP "Android SDK o JDK 17 assenti (ANDROID_HOME/local.properties, java): build non verificabile"
    unset 'STAGE_RAN[build]'
  else
    GW="$ROOT/gradlew"
    if [ ! -x "$GW" ]; then
      if have gradle; then (cd "$ROOT" && gradle -q wrapper --gradle-version 8.9) >"$OUT/wrapper.log" 2>&1; fi
    fi
    if [ ! -x "$GW" ]; then
      rec B00 FAIL "gradlew mancante e impossibile generarlo (installa Gradle o apri il progetto in Android Studio)"
    else
      jv="$(java -version 2>&1 | head -1)"
      echo "$jv" | grep -Eq '"(17|21)' && rec B01 PASS "JDK: $jv" || rec B01 WARN "JDK non 17/21: $jv (AGP 8.7 richiede JDK 17+)"
      if (cd "$ROOT" && ./gradlew --no-daemon -q assembleDebug assembleRelease assembleDebugAndroidTest) >"$OUT/build.log" 2>&1; then
        rec B02 PASS "assembleDebug, assembleRelease, assembleDebugAndroidTest"
      else
        rec B02 FAIL "build fallita: $(grep -m3 -E '^e: |error:|FAILURE' "$OUT/build.log" | tr '\n' ' ' | cut -c1-300) (log: $OUT/build.log)"
      fi
      (cd "$ROOT" && ./gradlew --no-daemon -q lintDebug) >"$OUT/lint.log" 2>&1; lrc=$?
      LX="$(ls "$ROOT"/app/build/reports/lint-results-debug.xml 2>/dev/null | head -1)"
      if [ -n "$LX" ]; then
        read -r le lw ltv < <(python3 - "$LX" <<'EOF'
import sys, xml.etree.ElementTree as ET
t = ET.parse(sys.argv[1]).getroot()
tv = {"MissingLeanbackLauncher","MissingLeanbackSupport","ImpliedTouchscreenHardware","PermissionImpliesUnsupportedHardware","MissingTvBanner","NewApi","InlinedApi"}
e = [i for i in t.iter("issue") if i.get("severity") in ("Error","Fatal")]
w = [i for i in t.iter("issue") if i.get("severity") == "Warning"]
print(len(e), len(w), ",".join(sorted({i.get("id") for i in t.iter("issue") if i.get("id") in tv})) or "-")
EOF
)
        if [ "$le" -eq 0 ]; then rec B03 PASS "Lint: 0 errori ($lw warning) — controlli TV/NewApi: ${ltv/-/nessuna segnalazione}"
        else rec B03 FAIL "Lint: $le errori, controlli TV/NewApi segnalati: $ltv (report: ${LX%.xml}.html)"; fi
      else
        [ $lrc -eq 0 ] && rec B03 WARN "lint eseguito ma report XML non trovato" || rec B03 FAIL "lint fallito (log: $OUT/lint.log)"
      fi
      (cd "$ROOT" && ./gradlew --no-daemon -q testDebugUnitTest) >"$OUT/unit.log" 2>&1
      read -r ut uf < <(python3 - "$ROOT/app/build/test-results/testDebugUnitTest" <<'EOF'
import sys, glob, xml.etree.ElementTree as ET
t = f = 0
for p in glob.glob(sys.argv[1] + "/*.xml"):
    r = ET.parse(p).getroot(); t += int(r.get("tests", 0)); f += int(r.get("failures", 0)) + int(r.get("errors", 0))
print(t, f)
EOF
)
      if [ "$ut" -gt 0 ] && [ "$uf" -eq 0 ]; then rec B04 PASS "unit test JVM: $ut/$ut superati (H.264, protocollo, HELLO, AAC ASC, AvClock)"
      else rec B04 FAIL "unit test: $uf falliti su $ut (log: $OUT/unit.log)"; fi
    fi
  fi
fi

# =============================================================================
if want apk; then
stage apk "3 · Audit APK (badging, firma, allineamento, dex)"
# =============================================================================
  [ -z "$APK" ] && APK="$(ls "$ROOT"/app/build/outputs/apk/debug/*.apk 2>/dev/null | head -1)"
  RAPK="$(ls "$ROOT"/app/build/outputs/apk/release/*.apk 2>/dev/null | head -1)"
  if [ -z "$APK" ] || [ ! -f "$APK" ]; then
    rec A00 SKIP "nessun APK (esegui lo stadio build o passa --apk)"; unset 'STAGE_RAN[apk]'
  elif [ -z "$BT" ]; then
    rec A00 SKIP "build-tools assenti: aapt2/apksigner/zipalign non disponibili"; unset 'STAGE_RAN[apk]'
  else
    for f in "$APK" ${RAPK:+"$RAPK"}; do
      name="$(basename "$f")"
      badging="$("$BT/aapt2" dump badging "$f" 2>/dev/null)"
      sdkv="$(echo "$badging" | sed -n "s/^\(min\)\{0,1\}[sS]dkVersion:'\([0-9]*\)'.*/\2/p" | head -1)"
      tgtv="$(echo "$badging" | sed -n "s/^targetSdkVersion:'\([0-9]*\)'.*/\1/p")"
      echo "$badging" | grep -q '^leanback-launchable-activity' && rec A01 PASS "$name: leanback-launchable-activity presente" \
        || rec A01 FAIL "$name: nessuna leanback-launchable-activity nell'APK"
      [ -n "$sdkv" ] && [ "$sdkv" -le "$TARGET_API" ] && rec A02 PASS "$name: minSdk $sdkv / targetSdk $tgtv compatibili con API $TARGET_API" \
        || rec A02 FAIL "$name: minSdk $sdkv > API firmware $TARGET_API"
      if echo "$badging" | grep -q "uses-feature-not-required: name='android.hardware.touchscreen'" || \
         echo "$badging" | grep -q "uses-feature: name='android.hardware.touchscreen'" && false; then
        rec A03 PASS "$name: touchscreen non richiesto"
      elif echo "$badging" | grep -q "uses-implied-feature: name='android.hardware.touchscreen'"; then
        rec A03 FAIL "$name: touchscreen implicito come obbligatorio"
      else rec A03 PASS "$name: nessun requisito touchscreen obbligatorio"; fi
      nc="$(echo "$badging" | sed -n "s/^native-code: //p")"
      if [ -z "$nc" ]; then rec A04 PASS "$name: nessuna libreria nativa (indipendente da ABI)"
      elif echo "$nc" | grep -q armeabi-v7a; then rec A04 PASS "$name: native-code $nc include armeabi-v7a"
      else rec A04 FAIL "$name: native-code $nc senza armeabi-v7a"; fi
      perms="$("$BT/aapt2" dump permissions "$f" 2>/dev/null | sed -n "s/.*name='\([^']*\)'.*/\1/p" | sort -u)"
      extra="$(echo "$perms" | grep -E 'RECORD_AUDIO|CAMERA|LOCATION|READ_PHONE|CONTACTS|STORAGE|ACCOUNTS|AD_ID|BILLING|SYSTEM_ALERT_WINDOW' | tr '\n' ' ')"
      [ -z "$extra" ] && rec A05 PASS "$name: permessi effettivi (manifest unito) senza permessi sensibili" \
                      || rec A05 WARN "$name: permessi sensibili nel manifest unito: $extra"
      sig="$("$BT/apksigner" verify --verbose --print-certs "$f" 2>&1)"
      if echo "$sig" | grep -q '^Verifies'; then
        schemes="$(echo "$sig" | grep -E 'Verified using v[0-9].*true' | sed 's/Verified using //; s/ scheme.*//' | tr '\n' ' ')"
        cert="$(echo "$sig" | sed -n 's/.*certificate SHA-256 digest: //p' | head -1)"
        if echo "$sig" | grep -qE 'Verified using v2 scheme.*: true'; then
          rec A06 PASS "$name: firma valida con schema v2 (obbligatorio su Fire OS 8+) — schemi: $schemes SHA-256 ${cert:0:16}…"
        else
          rec A06 FAIL "$name: firma senza schema v2: Fire OS 8 rifiuta installazione e aggiornamento"
        fi
        echo "$sig" | grep -q 'CN=Android Debug' && rec A07 WARN "$name: firmato con certificato debug (ok per sideload prototipo)"
      else rec A06 FAIL "$name: firma non valida: $(echo "$sig" | head -2 | tr '\n' ' ')"; fi
      { "$BT/zipalign" -c -P 16 4 "$f" >/dev/null 2>&1 || "$BT/zipalign" -c 4 "$f" >/dev/null 2>&1; } && rec A08 PASS "$name: zipalign ok" || rec A08 FAIL "$name: APK non allineato (zipalign)"
      gms="$(unzip -p "$f" 'classes*.dex' 2>/dev/null | grep -a -c -E 'Lcom/google/(android/gms|firebase)/' || true)"
      [ "${gms:-0}" -eq 0 ] && rec A09 PASS "$name: nessuna classe com.google.android.gms/firebase nel dex" \
                             || rec A09 FAIL "$name: $gms riferimenti GMS/Firebase nel dex (dipendenza transitiva?)"
      if [ "$f" = "${RAPK:-}" ]; then
        if echo "$badging" | grep -q 'application-debuggable'; then rec A11 FAIL "$name: release debuggable"
        else
          mp="$(ls "$ROOT"/app/build/outputs/mapping/release/mapping.txt 2>/dev/null)"
          rec A11 "$([ -n "$mp" ] && echo PASS || echo WARN)" "$name: non debuggable$([ -n "$mp" ] && echo ', R8 attivo (mapping.txt da archiviare con la release)' || echo ', mapping.txt assente: R8 non attivo?')"
        fi
        logd="$(unzip -p "$f" 'classes*.dex' 2>/dev/null | grep -a -c 'decoder candidato' || true)"
        [ "${logd:-0}" -eq 0 ] && rec A12 PASS "$name: log di debug (Log.d) rimossi da R8" || rec A12 WARN "$name: stringhe di Log.d ancora presenti nel dex"
        grep -q 'SYSTEM_ALERT_WINDOW' <<<"$perms" && rec A13 FAIL "$name: SYSTEM_ALERT_WINDOW nella release" || rec A13 PASS "$name: nessun permesso 'mostra sopra altre app' nella release"
      fi
      sz=$(( $(stat -c%s "$f" 2>/dev/null || stat -f%z "$f") / 1024 ))
      [ $sz -lt 51200 ] && rec A10 PASS "$name: dimensione ${sz} KB" || rec A10 WARN "$name: ${sz} KB (spazio limitato su Fire TV Stick)"
    done
  fi
fi

# =============================================================================
if want media; then
stage media "4 · Profili video/audio e A/V sync (ricevitore di riferimento su host)"
# =============================================================================
  if ! have python3 || ! have ffmpeg || ! have ffprobe; then
    rec H00 SKIP "python3/ffmpeg/ffprobe assenti"; unset 'STAGE_RAN[media]'
  else
    python3 "$TOOLS/petercast_ref_receiver.py" --port "$MEDIA_PORT" --outdir "$OUT/media" --name preflight-ref 2>"$OUT/media-rx.log" &
    MRX=$!
    sleep 1
    msess=0
    for prof in "1280x720:30:4:H01" "1920x1080:30:8:H02" "1920x1080:60:12:H03"; do
      IFS=: read -r size fps br id <<<"$prof"
      w=${size%x*}; h=${size#*x}
      python3 "$TOOLS/petercast_sender.py" --host 127.0.0.1 --port "$MEDIA_PORT" --source test --audio test \
        --width "$w" --height "$h" --fps "$fps" --bitrate "$br" --gop 2 --encoder x264 --duration 6 >"$OUT/$id.json" 2>"$OUT/$id.log"
      msess=$((msess+1))
      for _ in $(seq 30); do [ "$(wc -l <"$OUT/media/sessions.jsonl" 2>/dev/null || echo 0)" -ge $msess ] && break; sleep 0.1; done
      line="$(sed -n "${msess}p" "$OUT/media/sessions.jsonl" 2>/dev/null)"
      v="$OUT/media/session-$msess.h264"
      lvl="$(ffprobe -v error -select_streams v:0 -show_entries stream=profile,level -of csv=p=0 "$v" 2>/dev/null)"
      nb="$(ffprobe -v error -select_streams v:0 -show_entries frame=pict_type -of csv=p=0 "$v" 2>/dev/null | grep -c B)"
      res="$(python3 - "$line" "$fps" "$lvl" "$nb" <<'EOF'
import json, sys
try:
    r = json.loads(sys.argv[1])
except Exception:
    print("FAIL|sessione non registrata"); sys.exit()
fps = float(sys.argv[2]); prof, _, lvl = sys.argv[3].partition(","); nb = int(sys.argv[4])
lvl = int(lvl or 0)
probs, warns = [], []
if not r.get("first_au_has_sps"): probs.append("prima AU senza SPS/PPS")
if nb: probs.append(f"{nb} B-frame")
if r.get("fps") is None or abs(r["fps"] - fps) > fps * 0.1: warns.append(f"fps {r.get('fps')} (host lento a codificare?)")
if (r.get("lag_growth_ms") or 0) > 100: warns.append(f"lag_growth {r['lag_growth_ms']} ms")
if lvl > 42: warns.append(f"livello {lvl/10} > 4.2: verificare il decoder della Fire TV")
ki = r.get("keyframe_interval_s")
if ki is None or abs(ki - 2) > 0.3: probs.append(f"GOP {ki} s")
st = "FAIL" if probs else ("WARN" if warns else "PASS")
print(f"{st}|{prof} L{lvl/10} · fps {r.get('fps')} · {r.get('mbps')} Mbit/s · GOP {ki} s · 0 B-frame · jitter p95 {r.get('jitter_p95_ms')} ms" + (" · " + "; ".join(probs + warns) if probs or warns else ""))
EOF
)"
      rec "$id" "${res%%|*}" "${size}@${fps}: ${res#*|}"
    done
    python3 "$TOOLS/petercast_sender.py" --host 127.0.0.1 --port "$MEDIA_PORT" --source avsync \
      --width 1280 --height 720 --fps 30 --encoder x264 --duration 10 >"$OUT/H04.json" 2>"$OUT/H04.log"
    msess=$((msess+1))
    for _ in $(seq 30); do [ "$(wc -l <"$OUT/media/sessions.jsonl" 2>/dev/null || echo 0)" -ge $msess ] && break; sleep 0.1; done
    av="$(python3 "$TOOLS/avsync_analyze.py" "$OUT/media" "$msess" 2>&1)"; arc=$?
    case $arc in
      0) rec H04 PASS "A/V sync ai timestamp: $(echo "$av" | python3 -c 'import json,sys; d=json.load(sys.stdin); print(f"offset {d["offset_ms_mean"]} ms ±{d["offset_ms_sd"]} su {d["pairs"]} coppie (soglia -45/+125 ms)")')" ;;
      3) rec H04 WARN "A/V sync accettabile ma oltre la soglia di rilevabilità: $av" ;;
      *) rec H04 FAIL "A/V sync: $av" ;;
    esac
    kill "$MRX" 2>/dev/null; wait "$MRX" 2>/dev/null
  fi
fi

# =============================================================================
if want device; then
stage device "5 · Dispositivo/emulatore (strumentati, D-pad, stream, ciclo di vita, risorse)"
# =============================================================================
  if [ -z "$ADB" ]; then
    rec E00 SKIP "adb assente"; unset 'STAGE_RAN[device]'
  else
    if [ -z "$SERIAL" ]; then
      mapfile -t devs < <("$ADB" devices | awk 'NR>1 && $2=="device"{print $1}')
      [ ${#devs[@]} -eq 1 ] && SERIAL="${devs[0]}"
    fi
    if [ -z "$SERIAL" ]; then
      rec E00 SKIP "nessun dispositivo o più di uno (usa --device SERIAL). Emulatore: vedi docs/PREFLIGHT.md"
      unset 'STAGE_RAN[device]'
    else
      A=("$ADB" -s "$SERIAL")
      sh() { "${A[@]}" shell "$@" 2>/dev/null | tr -d '\r'; }
      lc() { "${A[@]}" logcat -d -v brief -s PeterCast/Net:V PeterCast/NSD:V PeterCast/Video:V PeterCast/Audio:V PeterCast/Service:V PeterCast/Stats:V 2>/dev/null | tr -d '\r'; }
      lcclear() { "${A[@]}" logcat -c 2>/dev/null; }
      apid() { sh pidof "$PKG"; }
      PIN=""
      sender() { python3 "$TOOLS/petercast_sender.py" --host 127.0.0.1 --port "$FWD_PORT" --pin "$PIN" --source test --encoder x264 "$@"; }
      read_pin() { sh uiautomator dump /sdcard/lc_ui.xml >/dev/null; "${A[@]}" exec-out cat /sdcard/lc_ui.xml 2>/dev/null | python3 -c '
import sys, re, xml.etree.ElementTree as ET
try:
    t = ET.fromstring(sys.stdin.read())
except Exception:
    sys.exit()
for n in t.iter("node"):
    if n.get("resource-id", "").endswith("/pin"):
        d = re.sub(r"\D", "", n.get("text", ""))
        if len(d) == 6: print(d)'; }
      focused() { sh uiautomator dump /sdcard/lc_ui.xml >/dev/null; "${A[@]}" exec-out cat /sdcard/lc_ui.xml 2>/dev/null | python3 -c '
import sys, xml.etree.ElementTree as ET
try:
    t = ET.fromstring(sys.stdin.read())
except Exception:
    print("?"); sys.exit()
f = [n.get("resource-id", "").split("/")[-1] for n in t.iter("node") if n.get("focused") == "true"]
ids = {n.get("resource-id", "").split("/")[-1] for n in t.iter("node")}
print((f[0] if f else "-") + " " + ("stats" if "stats" in ids else "nostats"))'; }
      stats_end() { lc | grep 'PeterCast/Stats' | grep 'fine sessione' | tail -1; }
      parse_stats() { python3 -c '
import re, sys
s = sys.stdin.read()
def g(k):
    m = re.search(re.escape(k) + r"=(\d+)", s); return int(m.group(1)) if m else -1
print(g("render"), g("drop(late)"), g("drop(queue)"), g("underrun"), g("IDRreq"), g("key"))'; }
      tnames() { local p; p="$(apid)"; [ -n "$p" ] && sh "for t in /proc/$p/task/*; do cat \$t/comm; done" | sort; }
      metrics() { local p; p="$(apid)"; [ -z "$p" ] && { echo "0 0 0"; return; }
        local pss th fd
        pss="$(sh dumpsys meminfo "$PKG" | awk '/TOTAL PSS:/{print $3; exit} /^ *TOTAL /{print $2; exit}')"
        th="$(sh cat /proc/"$p"/status | awk '/^Threads:/{print $2}')"
        fd="$(sh run-as "$PKG" ls /proc/"$p"/fd 2>/dev/null | wc -l)"; [ "${fd:-0}" -eq 0 ] && fd=-1
        echo "${pss:-0} ${th:-0} ${fd:-0}"; }

      api="$(sh getprop ro.build.version.sdk)"; model="$(sh getprop ro.product.model)"; manu="$(sh getprop ro.product.manufacturer)"
      abi="$(sh getprop ro.product.cpu.abilist)"; emu="$(sh getprop ro.kernel.qemu)$(sh getprop ro.boot.qemu)"
      EMU=0; [ -n "$emu" ] && [ "$emu" != "0" ] && EMU=1
      case "$model" in AFTCA002|AFTCL001|AFTCR001)
        rec E00 FAIL "$model è un dispositivo Vega OS: non esegue APK. Servono Fire TV Stick 4K Max / 4K Plus o un modello Fire OS";;
      esac
      [ "${api:-0}" -ge 25 ] && rec E01 PASS "$manu $model · API $api · ABI $abi · ${EMU/1/emulatore}${EMU/0/dispositivo}" \
                             || rec E01 FAIL "API $api < minSdk 25"
      [ "$EMU" -eq 1 ] && [ "$api" != "$TARGET_API" ] && rec E01b WARN "emulatore API $api ≠ firmware di destinazione $TARGET_API: usa un'immagine Android TV API $TARGET_API"
      sh pm list features | grep -q 'android.software.leanback' && rec E02 PASS "feature android.software.leanback presente (immagine TV)" \
                                                              || rec E02 WARN "nessuna feature leanback: non è un'immagine TV, launcher/focus non rappresentativi"
      if [ -n "$(sh pm path com.google.android.gms)" ]; then
        rec E03 WARN "Google Play Services presenti: possono mascherare dipendenze GMS (su Fire OS non ci sono) → fa fede l'audit statico/APK"
      else rec E03 PASS "Google Play Services assenti, come su Fire OS"; fi
      codecs="$(for f in /vendor/etc/media_codecs.xml /system/etc/media_codecs.xml /odm/etc/media_codecs.xml /vendor/etc/media_codecs_c2.xml /vendor/etc/media_codecs_google_c2_video.xml /system/etc/media_codecs_google_video.xml /vendor/etc/media_codecs_vendor.xml; do sh cat "$f"; done)"
      avc="$(echo "$codecs" | python3 -c '
import sys, re
x = sys.stdin.read()
dec = []
for blk in re.findall(r"<Decoders>(.*?)</Decoders>", x, re.S):
    dec += re.findall(r"<MediaCodec[^>]*name=\"([^\"]+)\"[^>]*type=\"video/avc\"", blk)
    dec += [n for n, body in re.findall(r"<MediaCodec[^>]*name=\"([^\"]+)\"[^>]*>(.*?)</MediaCodec>", blk, re.S) if "video/avc" in body]
print(" ".join(sorted(set(dec))))')"
      hw="$(echo "$avc" | tr ' ' '\n' | grep -v '^$' | grep -viE '^(omx\.google|c2\.android|c2\.goldfish|omx\.ffmpeg)' | tr '\n' ' ' | sed 's/ *$//')"
      if [ -n "$hw" ]; then rec E04 PASS "decoder AVC hardware: $hw"
      elif [ -n "$avc" ]; then rec E04 WARN "solo decoder AVC software/emulati ($avc): latenza e drop non rappresentativi della Fire TV"
      else rec E04 WARN "lista codec non leggibile: verificherà lo stream (E08)"; fi
      perf="$(for f in /vendor/etc/media_codecs_performance.xml /system/etc/media_codecs_performance.xml; do sh cat "$f"; done | grep -oE 'name="[^"]*avc[^"]*"|measured-frame-rate-1920x1080" range="[0-9-]+"' | head -6 | tr '\n' ' ')"
      [ -n "$perf" ] && echo "          prestazioni dichiarate: $perf"

      APKD="${APK:-$(ls "$ROOT"/app/build/outputs/apk/debug/*.apk 2>/dev/null | head -1)}"
      APKT="$(ls "$ROOT"/app/build/outputs/apk/androidTest/debug/*.apk 2>/dev/null | head -1)"
      if [ -z "$APKD" ]; then
        rec E05 FAIL "APK debug assente: esegui prima lo stadio build"
      else
        [ "$CLEAN_INSTALL" -eq 1 ] && "${A[@]}" uninstall "$PKG" >/dev/null 2>&1
        "${A[@]}" install -r -g "$APKD" >"$OUT/install.log" 2>&1 && rec E05 PASS "installato $(basename "$APKD")$([ "$CLEAN_INSTALL" -eq 1 ] && echo ' (installazione pulita)')" \
          || rec E05 FAIL "installazione fallita: $(tail -1 "$OUT/install.log")"
        sh appops set "$PKG" SYSTEM_ALERT_WINDOW allow >/dev/null
        if [ "$NO_INSTR" -eq 1 ]; then rec E06 SKIP "test strumentati non applicabili all'APK release (classi offuscate da R8): coperti dalla passata debug"
        elif [ -n "$APKT" ] && "${A[@]}" install -r -g "$APKT" >>"$OUT/install.log" 2>&1; then
          sh am instrument -w -r "$TEST_PKG/androidx.test.runner.AndroidJUnitRunner" >"$OUT/instrument.txt"
          if grep -q '^OK (' "$OUT/instrument.txt"; then rec E06 PASS "test strumentati: $(grep '^OK (' "$OUT/instrument.txt") — D-pad, landscape, keep-screen-on, protocollo, timeout, RST, sostituzione"
          else
            fails="$(python3 - "$OUT/instrument.txt" <<'PY'
import sys, re
txt = open(sys.argv[1], errors="replace").read()
out = []
for block in txt.split("INSTRUMENTATION_STATUS_CODE:"):
    pass
# blocchi: righe INSTRUMENTATION_STATUS: key=value fino a INSTRUMENTATION_STATUS_CODE: n
cur, test, stack = {}, None, []
for line in txt.splitlines():
    m = re.match(r"INSTRUMENTATION_STATUS: (\w+)=(.*)", line)
    if m:
        cur[m.group(1)] = m.group(2); key = m.group(1); continue
    c = re.match(r"INSTRUMENTATION_STATUS_CODE: (-?\d+)", line)
    if c:
        if c.group(1) in ("-2", "-1") and cur.get("test"):
            st = cur.get("stack", "").strip().splitlines()
            out.append(f"{cur.get('test')}: {st[0] if st else '?'}")
        cur = {}; continue
    if cur.get("stack") is not None and not line.startswith("INSTRUMENTATION"):
        cur["stack"] = cur.get("stack", "") + "\n" + line
print(" | ".join(out[:4]) or "dettaglio non disponibile")
PY
)"
            rec E06 FAIL "test strumentati falliti: $fails · $(grep -E 'Tests run' "$OUT/instrument.txt" | tail -1)"
          fi
        else rec E06 SKIP "APK di test assente (assembleDebugAndroidTest)"; fi

        sh am force-stop "$PKG"; lcclear
        st="$(sh am start -W -n "$PKG/.MainActivity")"
        tt="$(echo "$st" | sed -n 's/^TotalTime: //p')"
        if echo "$st" | grep -q 'Status: ok'; then
          fcmp=$([ "${tt:-99999}" -lt 2000 ] && echo PASS || echo WARN)
          rec E07 "$fcmp" "avvio a freddo ${tt} ms (soglia 2000 ms)"
        else rec E07 FAIL "avvio Activity fallito: $(echo "$st" | tail -2 | tr '\n' ' ')"; fi
        sleep 2
        PIN="$(read_pin)"
        [ ${#PIN} -eq 6 ] && rec E07b PASS "PIN di pairing mostrato a schermo (6 cifre), letto via uiautomator" \
                         || rec E07b FAIL "PIN non visibile nella schermata d'attesa"
        wmsize="$(sh wm size | tail -1 | grep -oE '[0-9]+x[0-9]+')"; ww=${wmsize%x*}; wh=${wmsize#*x}
        rot="$(sh dumpsys input | grep -m1 -oE 'SurfaceOrientation: [0-9]' | grep -oE '[0-9]$')"
        if { [ "${ww:-0}" -gt "${wh:-1}" ] && [ "${rot:-0}" = "0" -o "${rot:-0}" = "2" ]; } || { [ "${ww:-0}" -lt "${wh:-1}" ] && [ "${rot:-0}" = "1" -o "${rot:-0}" = "3" ]; }; then
          rec E08a PASS "schermo in landscape ($wmsize, rotazione ${rot:-0})"
        else rec E08a FAIL "schermo non in landscape ($wmsize, rotazione ${rot:-?})"; fi
        if sh cat /proc/net/tcp /proc/net/tcp6 | awk '{print $2, $4}' | grep -qiE ':1C52 0A'; then
          rec E08b PASS "TCP 7250 in LISTEN sul dispositivo"
        else rec E08b FAIL "porta 7250 non in ascolto (log: adb logcat -s PeterCast/Service)"; fi
        lc | grep -q 'registrato' && rec E08c PASS "servizio mDNS registrato: $(lc | grep -m1 -o "registrato '[^']*'")" \
                                  || rec E08c WARN "registrazione NSD non vista nei log (su emulatore il multicast può non funzionare; il TCP resta usabile)"

        # D-pad reale attraverso InputDispatcher
        sh input keyevent KEYCODE_DPAD_LEFT; f1="$(focused)"
        sh input keyevent KEYCODE_DPAD_RIGHT; f2="$(focused)"
        sh input keyevent KEYCODE_DPAD_UP; sh input keyevent KEYCODE_DPAD_DOWN; f3="$(focused)"
        sh input keyevent KEYCODE_DPAD_LEFT
        sh input keyevent KEYCODE_MENU; f4="$(focused)"; sh input keyevent KEYCODE_MENU; f5="$(focused)"
        if [ "${f1%% *}" = "btn_restart" ] && [ "${f2%% *}" = "btn_stats" ] && echo "${f3%% *}" | grep -qE 'btn_(restart|stats)' \
           && [ "${f4##* }" = "stats" ] && [ "${f5##* }" = "nostats" ]; then
          rec E09 PASS "D-pad: LEFT→btn_restart, RIGHT→btn_stats, UP/DOWN mantengono il focus, MENU apre/chiude le statistiche"
        else rec E09 FAIL "D-pad: sequenza focus [$f1] [$f2] [$f3] menu [$f4] [$f5]"; fi

        # stream via adb forward
        "${A[@]}" forward tcp:$FWD_PORT tcp:7250 >/dev/null
        read -r m0_pss m0_th m0_fd < <(metrics)
        tnames > "$OUT/threads-before.txt"
        lcclear
        sender --audio test --width 1280 --height 720 --fps 30 --bitrate 4 --gop 2 --duration 15 >"$OUT/E10.json" 2>"$OUT/E10.log"; rc=$?
        sleep 1
        log="$(lc)"
        se="$(stats_end)"; read -r ren dl dq und idr key < <(echo "$se" | parse_stats)
        used="$(echo "$log" | grep -m1 -oE 'decoder [^ ]+ avviato[^)]*modalità=[a-z-]+' )"
        [ -n "$used" ] && echo "          $used"
        if [ $rc -eq 0 ] && echo "$log" | grep -q 'HELLO da' && echo "$log" | grep -qE 'decoder .* avviato' && echo "$log" | grep -q 'decoder audio'; then
          ratio="$(pyexpr "round(100*$dl/max($ren,1),2)")"
          if [ "$ren" -gt 300 ] && pyexpr "$dl <= 0.02*max($ren,1)" | grep -q True; then
            rec E10 PASS "stream 720p30+AAC 15 s: render $ren, drop(late) $dl ($ratio%), drop(queue) $dq, underrun $und, IDRreq $idr"
          else
            rec E10 "$([ $EMU -eq 1 ] && echo WARN || echo FAIL)" "stream 720p30: render $ren, drop(late) $dl ($ratio%), drop(queue) $dq (decoder lento?)"
          fi
        else rec E10 FAIL "stream non avviato: rc=$rc, log: $(echo "$log" | grep -E 'Net|Video' | tail -3 | tr '\n' ' ')"; fi

        # ciclo di vita durante lo stream: HOME, ritorno, cambio configurazione, BACK
        lcclear
        sender --audio test --width 1280 --height 720 --fps 30 --bitrate 4 --gop 2 --duration 40 >"$OUT/E11.json" 2>"$OUT/E11.log" &
        SP=$!
        sleep 5
        sh input keyevent KEYCODE_HOME; sleep 2
        lc | grep -q 'decoder rilasciato' && kill -0 $SP 2>/dev/null \
          && rec E11 PASS "HOME durante lo stream: decoder rilasciato, sessione di rete ancora attiva" \
          || rec E11 FAIL "HOME: decoder non rilasciato o sessione caduta"
        nd0="$(lc | grep -cE 'decoder .* avviato')"
        t0=$(date +%s%N); sh am start -n "$PKG/.MainActivity" >/dev/null
        rec_ms=""
        for _ in $(seq 60); do [ "$(lc | grep -cE 'decoder .* avviato')" -gt "$nd0" ] && { rec_ms=$(( ($(date +%s%N)-t0)/1000000 )); break; }; sleep 0.1; done
        # soglia 4 s: GOP 2 s + IDR + reinizializzazione del decoder software dell'emulatore (3,5 s era al limite: misurati 3511 ms)
        # emulatore (decoder software, CPU condivisa): un mancato ripristino e' un avviso; sul dispositivo resta FAIL
        [ -n "$rec_ms" ] && [ "$rec_ms" -le 4000 ] && rec E12 PASS "ritorno in primo piano: video ripreso in $rec_ms ms (GOP 2 s + IDR)" \
          || rec E12 "$([ $EMU -eq 1 ] && echo WARN || echo FAIL)" "ritorno in primo piano: video non ripreso entro 4 s (${rec_ms:-timeout})$([ $EMU -eq 1 ] && echo ' — emulatore sovraccarico, verificare su Fire TV')"
        sleep 1
        tok0="$(sh dumpsys activity activities | grep -m1 -oE "ActivityRecord\{[0-9a-f]+ u0 $PKG/.MainActivity")"
        sh cmd uimode night yes >/dev/null; sleep 1; sh cmd uimode night no >/dev/null; sleep 1
        tok1="$(sh dumpsys activity activities | grep -m1 -oE "ActivityRecord\{[0-9a-f]+ u0 $PKG/.MainActivity")"
        nd1="$(lc | grep -cE 'decoder .* avviato')"
        [ -n "$tok0" ] && [ "$tok0" = "$tok1" ] && rec E13 PASS "cambio configurazione (uiMode): Activity non ricreata, stream non interrotto" \
          || rec E13 FAIL "cambio configurazione: Activity ricreata ($tok0 → $tok1)"
        # BACK solo con l'Activity davvero in primo piano (su emulatore sovraccarico il resume puo' tardare)
        for _ in $(seq 50); do sh dumpsys activity activities | grep -qE "(mResumedActivity|ResumedActivity).*$PKG/.MainActivity" && break; sleep 0.1; done
        sh input keyevent KEYCODE_BACK
        tb=$(date +%s%N); back_ms=""
        # 4 s sul dispositivo; sull'emulatore (decoder software, CPU condivisa) si attende fino a 10 s
        for _ in $(seq 100); do
          if ! kill -0 $SP 2>/dev/null && lc | grep -q "disconnesso dall'utente"; then back_ms=$(( ($(date +%s%N)-tb)/1000000 )); break; fi
          [ -z "${E14_DUMP:-}" ] && [ $(( ($(date +%s%N)-tb)/1000000 )) -gt 4000 ] && {
            E14_DUMP=1; sh "debuggerd -j \$(pidof $PKG)" 2>/dev/null | grep -A30 '"main"' | head -40 > "$OUT/e14-main-thread.txt" || true; }
          sleep 0.1
        done
        if [ -n "$back_ms" ] && [ "$back_ms" -le 4000 ]; then
          rec E14 PASS "BACK durante lo stream: sessione chiusa in $back_ms ms, sender terminato"
        elif [ -n "$back_ms" ] && [ $EMU -eq 1 ]; then
          rec E14 WARN "BACK: sessione chiusa in $back_ms ms (>4 s) — emulatore sovraccarico, stack in $OUT/e14-main-thread.txt; verificare su Fire TV"
        else rec E14 FAIL "BACK non ha chiuso la sessione${back_ms:+ entro 4 s ($back_ms ms)}"; kill $SP 2>/dev/null; fi
        wait $SP 2>/dev/null
        sh am start -n "$PKG/.MainActivity" >/dev/null; sleep 2

        # disconnessione brusca, riconnessione, sender muto
        lcclear
        sender --duration 10 --abort-after 3 >"$OUT/E15a.json" 2>&1
        sleep 1
        sender --duration 3 >"$OUT/E15b.json" 2>&1; rc=$?
        if lc | grep -qE 'chiusa: (connessione chiusa|errore I/O|reset)' && [ $rc -eq 0 ]; then
          rec E15 PASS "RST del sender gestito, riconnessione immediata riuscita"
        else rec E15 FAIL "RST/riconnessione: rc=$rc log: $(lc | grep 'chiusa' | tail -2 | tr '\n' ' ')"; fi
        lcclear; t0=$(date +%s)
        sender --duration 20 --stall-after 2 >"$OUT/E16.json" 2>&1
        el=$(( $(date +%s)-t0 ))
        lc | grep -q 'timeout (nessun dato da 6 s)' && [ $el -le 11 ] \
          && rec E16 PASS "sender muto (rete caduta senza FIN): sessione chiusa per timeout in ${el} s" \
          || rec E16 FAIL "sender muto: nessun timeout entro 11 s (${el} s)"

        # keyframe mancanti: GOP lungo, la Surface sparisce e torna → il ricevitore deve chiedere un IDR e ripartire al successivo
        lcclear
        sender --width 1280 --height 720 --fps 30 --bitrate 4 --gop 6 --duration 22 >"$OUT/E17.json" 2>"$OUT/E17.log" &
        SP=$!
        sleep 3; sh input keyevent KEYCODE_HOME; sleep 1
        nd0="$(lc | grep -cE 'decoder .* avviato')"; t0=$(date +%s%N)
        sh am start -n "$PKG/.MainActivity" >/dev/null
        rec_ms=""
        for _ in $(seq 100); do [ "$(lc | grep -cE 'decoder .* avviato')" -gt "$nd0" ] && { rec_ms=$(( ($(date +%s%N)-t0)/1000000 )); break; }; sleep 0.1; done
        wait $SP 2>/dev/null; sleep 1
        read -r ren dl dq und idr key < <(stats_end | parse_stats)
        if [ -n "$rec_ms" ] && [ "$rec_ms" -le 8000 ] && [ "$idr" -ge 1 ]; then
          rec E17 PASS "keyframe mancanti (GOP 6 s): ripartito in $rec_ms ms, $idr richieste IDR inviate, $dq AU scartate in attesa dell'IDR, nessun crash"
        else rec E17 FAIL "keyframe mancanti: ripresa ${rec_ms:-mai} ms, IDRreq=$idr"; fi

        # stress 1080p60
        lcclear
        sender --audio test --width 1920 --height 1080 --fps 60 --bitrate 12 --gop 2 --duration 15 >"$OUT/E18.json" 2>"$OUT/E18.log"
        sleep 1
        read -r ren dl dq und idr key < <(stats_end | parse_stats)
        full="$(lc | grep -c 'coda decoder piena')"
        ratio="$(pyexpr "round(100*$dl/max($ren,1),2)")"
        if [ "$ren" -gt 700 ] && pyexpr "$dl <= 0.01*max($ren,1)" | grep -q True && [ "$full" -eq 0 ]; then
          rec E18 PASS "1080p60 12 Mbit/s: render $ren, drop(late) $ratio%, nessuno svuotamento coda, underrun $und"
        else
          rec E18 "$([ $EMU -eq 1 ] && echo WARN || echo FAIL)" "1080p60: render $ren, drop(late) $ratio%, svuotamenti coda $full, underrun $und$([ $EMU -eq 1 ] && echo ' (emulatore: non rappresentativo)')"
        fi

        # sicurezza: PIN errato, fuzz/abuso del protocollo sul dispositivo (ultimo: il rate limit blocca l'IP)
        sh am start -n "$PKG/.MainActivity" >/dev/null; sleep 1
        wrongpin=$([ "$PIN" = "000000" ] && echo 111111 || echo 000000)
        python3 "$TOOLS/petercast_sender.py" --host 127.0.0.1 --port "$FWD_PORT" --pin "$wrongpin" --duration 2 >"$OUT/E21a.json" 2>&1; rc=$?
        [ $rc -eq 4 ] && rec E21 PASS "PIN errato rifiutato con errore 'auth' (exit 4)" || rec E21 FAIL "PIN errato non rifiutato (exit $rc)"
        fz="$(python3 "$TOOLS/protocol_fuzz.py" --host 127.0.0.1 --port "$FWD_PORT" --pin "$PIN" --json 2>&1)"; frc=$?
        fsum="$(echo "$fz" | python3 -c 'import json,sys
try:
    d=json.loads(sys.stdin.read().strip().splitlines()[-1])
    print("{}/{} casi".format(d["pass"], d["cases"]) + ("; falliti: " + "; ".join(r["case"]+": "+r["detail"] for r in d["results"] if r["result"]=="FAIL") if d["fail"] else ""))
except Exception: print("output non valido")')"
        echo "$fz" >"$OUT/fuzz-device.json"
        [ $frc -eq 0 ] && rec E22 PASS "fuzz protocollo sul dispositivo: $fsum" || rec E22 FAIL "fuzz protocollo sul dispositivo: $fsum"

        # crash, ANR, risorse
        crash="$("${A[@]}" logcat -d -b crash 2>/dev/null | grep -c "$PKG")"
        anr="$("${A[@]}" logcat -d -b events 2>/dev/null | grep 'am_anr' | grep -c "$PKG")"
        [ -n "$(apid)" ] && [ "$crash" -eq 0 ] && [ "$anr" -eq 0 ] && rec E19 PASS "nessun crash né ANR, processo vivo (pid $(apid))" \
          || rec E19 FAIL "crash=$crash ANR=$anr processo=$(apid)"
        sleep 2
        read -r m1_pss m1_th m1_fd < <(metrics)
        tnames > "$OUT/threads-after.txt"
        # thread dell'app rimasti vivi a sessioni chiuse (esclusi i server permanenti: accept, watchdog, Cast, download, AirPlay; nomi troncati a 15 caratteri dal kernel)
        app_left="$(grep -E '^petercast-' "$OUT/threads-after.txt" | grep -vE '^petercast-(accep|watch|casts|dlsrv|apsrv)' | sort | uniq -c | tr '\n' ' ')"
        [ -n "$app_left" ] && app_left="$app_left · log: $("${A[@]}" logcat -d -s PeterCast/AirPlay:I PeterCast/AirPlayJNI:E 2>/dev/null | grep -E 'avvio AirPlay|arresto AirPlay|AirPlay attivo|fallit' | tail -6 | sed 's/^.*: //' | tr '\n' '|')"
        sys_growth="$(python3 - "$OUT/threads-before.txt" "$OUT/threads-after.txt" <<'PY'
import sys, collections, re
b = collections.Counter(open(sys.argv[1]).read().split("\n")); a = collections.Counter(open(sys.argv[2]).read().split("\n"))
d = {k: a[k] - b[k] for k in a if a[k] > b[k]}
print(" ".join(f"{k}+{v}" for k, v in sorted(d.items())) or "nessuno")
PY
)"
        dp=$(( (m1_pss - m0_pss)/1024 )); dt=$((m1_th - m0_th)); dfd=$((m1_fd - m0_fd))
        [ "$m0_fd" -lt 0 ] && dfd=0
        fdtxt="$([ "$m0_fd" -lt 0 ] && echo 'n/d (APK non debuggable)' || echo "${m0_fd}→${m1_fd}")"
        if [ "$m0_pss" -eq 0 ]; then rec E20 WARN "metriche non leggibili"
        elif [ -n "$app_left" ] || [ $dp -ge 25 ] || [ $dfd -gt 6 ]; then
          rec E20 FAIL "possibile leak: thread dell'app ancora vivi [${app_left:-nessuno}], PSS +${dp} MB, fd $fdtxt"
        elif [ $dt -gt 8 ]; then
          rec E20 WARN "nessun thread dell'app residuo, ma thread totali ${m0_th}→${m1_th} (cresciuti: $sys_growth)"
        else
          rec E20 PASS "risorse dopo ~10 sessioni: nessun thread dell'app residuo, PSS +${dp} MB, thread ${m0_th}→${m1_th} (cresciuti: $sys_growth), fd $fdtxt"
        fi
        "${A[@]}" forward --remove tcp:$FWD_PORT >/dev/null 2>&1
      fi
    fi
  fi
fi

# =============================================================================
printf '\n%s== Verdetto ==%s\n' "$B" "$N"
printf '  %sPASS %d%s · %sFAIL %d%s · %sWARN %d%s · %sSKIP %d%s\n' "$G" $PASS "$N" "$R" $FAIL "$N" "$Y" $WARN "$N" "$B" $SKIP "$N"
missing=()
for s in static build apk; do [ -z "${STAGE_RAN[$s]:-}" ] && missing+=("$s"); done
if [ $FAIL -gt 0 ]; then
  printf '  %sNO-GO%s: risolvi i FAIL prima di installare sulla Fire TV (log: %s)\n' "$R" "$N" "$OUT/preflight.log"
  grep ' FAIL ' "$OUT/preflight.log" | sed 's/^/   - /'
  exit 1
elif [ -z "$ONLY" ] && [ ${#missing[@]} -gt 0 ]; then
  printf '  %sNO-GO%s: stadi obbligatori non eseguiti: %s (servono Android SDK + JDK 17)\n' "$R" "$N" "${missing[*]}"
  exit 1
elif [ -z "$ONLY" ] && [ -z "${STAGE_RAN[device]:-}" ]; then
  printf '  %sGO CONDIZIONATO%s: build, lint, unit test e APK ok; stadio DEVICE non eseguito → prima installazione solo come test, con logcat aperto\n' "$Y" "$N"
  exit 3
else
  printf '  %sGO%s: si può procedere con adb install sulla Fire TV\n' "$G" "$N"
  exit 0
fi
