#!/usr/bin/env bash
# End-to-end dell'app PeterCast Sender (build debug) su emulatore/dispositivo adb.
#   S1  sender Android -> ricevitore di riferimento Linux (host, via 10.0.2.2 dall'emulatore): HELLO+PIN, video decodificabile
#   S2  PIN errato -> T_ERROR 'auth', il sender mostra l'errore e non trasmette
#   S3  sender Android -> app PeterCast Receiver sullo stesso dispositivo (PIN letto dallo schermo): sessione e decoder avviati
#   S5  rete persa a meta' trasmissione: il sender si riconnette da solo e riprende con un IDR
#   S6  rotazione del telefono (wm size): lo stream cambia risoluzione senza interrompersi
# Uso: tools/sender_e2e.sh <serial> <apk-sender-debug> <cartella-output> [host-dal-dispositivo=10.0.2.2]
set -u
SER="${1:?serial}"; APK="${2:?apk sender}"; OUTD="${3:?output}"; HOSTIP="${4:-10.0.2.2}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
A=(adb -s "$SER"); SPKG=dev.petercast.sender; RPKG=dev.petercast.receiver
mkdir -p "$OUTD"; FAIL=0
rec() { printf '  %-4s %-4s %s\n' "$1" "$2" "$3"; if [ "$2" = FAIL ]; then FAIL=$((FAIL+1)); fi; return 0; }
sh() { "${A[@]}" shell "$@" 2>/dev/null | tr -d '\r'; }
jl() { python3 -c 'import json,sys
rows=[json.loads(l) for l in open(sys.argv[1]) if l.strip()]
r=rows[int(sys.argv[2])] if rows else {}
print(r.get(sys.argv[3],""))' "$@"; }

if "${A[@]}" install -r -g "$APK" >/dev/null; then rec S0 PASS "installato $(basename "$APK")"; else rec S0 FAIL "installazione sender"; exit 1; fi
sh appops set $SPKG PROJECT_MEDIA allow           # consenso di cattura automatico (solo test)
sh pm grant $SPKG android.permission.RECORD_AUDIO
sh pm grant $SPKG android.permission.POST_NOTIFICATIONS

start_sender() { # host port pin stop_after
  sh am start -n $SPKG/.SenderActivity --es host "$1" --ei port "$2" --es pin "$3" --ei stop_after_s "$4" --ez autostart true >/dev/null
}

# ---- S1: verso il ricevitore di riferimento Linux
PIN=135790
python3 "$ROOT/tools/petercast_ref_receiver.py" --port 7290 --pin $PIN --outdir "$OUTD/ref" 2>"$OUTD/ref.log" &
RX=$!; sleep 1
"${A[@]}" logcat -c
start_sender "$HOSTIP" 7290 $PIN 15
for _ in $(seq 40); do [ -s "$OUTD/ref/sessions.jsonl" ] && break; sleep 1; done
sleep 1
S="$OUTD/ref/sessions.jsonl"
"${A[@]}" logcat -d -s PeterCast/Sender:V PeterCast/SenderUI:V > "$OUTD/logcat-s1.txt"
if [ -s "$S" ]; then
  hs="$(jl "$S" -1 handshake)"; vf="$(jl "$S" -1 video_frames)"; sps="$(jl "$S" -1 first_au_has_sps)"; er="$(jl "$S" -1 end_reason)"
  af="$(jl "$S" -1 audio_frames)"; sid="$(jl "$S" -1 session)"
  dec="$(ffmpeg -v error -xerror -i "$OUTD/ref/session-$sid.h264" -f null - 2>&1 | head -3)"
  res="$(ffprobe -v error -select_streams v:0 -show_entries stream=codec_name,width,height -of csv=p=0 "$OUTD/ref/session-$sid.h264" 2>/dev/null)"
  opts="$(grep -oE 'opzioni=[A-Za-z_,]+' "$OUTD/logcat-s1.txt" | head -1)"
  if [ "$hs" = "True" ] && [ "${vf:-0}" -ge 15 ] && [ "$sps" = "True" ] && [ -z "$dec" ]; then
    echo "$opts" | grep -q REPEAT_FRAME || rec S1b WARN "encoder senza ripetizione frame a schermo fermo ($opts)"
    [ "${vf:-0}" -ge 100 ] || rec S1c WARN "solo $vf frame in ~14 s: con schermo fermo e ripetizione a 100 ms se ne attendono >= 100"
    rec S1 PASS "sender -> ricevitore Linux: handshake con PIN, $vf frame ($res), SPS nella prima AU, decodifica ok, audio $af frame, chiusura: $er"
  else rec S1 FAIL "sender -> ricevitore Linux: handshake=$hs frame=$vf sps=$sps errori='$dec' chiusura='$er' (log: logcat-s1.txt)"; fi
else rec S1 FAIL "nessuna sessione arrivata al ricevitore Linux (log: logcat-s1.txt, ref.log)"; fi
[ "${af:-0}" -gt 0 ] || rec S1a WARN "nessun frame audio (emulatore senza audio / app senza riproduzione): audio da verificare su dispositivo reale"

# ---- S2: PIN errato
sleep 3
n0="$(wc -l <"$S" 2>/dev/null || echo 0)"
"${A[@]}" logcat -c
start_sender "$HOSTIP" 7290 000001 10
sleep 8
"${A[@]}" logcat -d -s PeterCast/Sender:V > "$OUTD/logcat-s2.txt"
n1="$(wc -l <"$S" 2>/dev/null || echo 0)"
auth="$(jl "$S" -1 auth_failure)"
if [ "$n1" -gt "$n0" ] && [ "$auth" = "auth" ] && grep -q "rifiutato dal ricevitore: auth" "$OUTD/logcat-s2.txt"; then
  rec S2 PASS "PIN errato: il ricevitore risponde T_ERROR 'auth', il sender si ferma e lo segnala"
else rec S2 FAIL "PIN errato: sessioni $n0->$n1 auth='$auth' (log: logcat-s2.txt)"; fi
kill $RX 2>/dev/null; wait $RX 2>/dev/null

# ---- S5: rete persa a meta' trasmissione (telefono in un'altra stanza) -> riconnessione automatica
python3 "$ROOT/tools/petercast_ref_receiver.py" --port 7291 --pin $PIN --outdir "$OUTD/ref5" --stall-after 6 --stall-for 15 2>"$OUTD/ref5.log" &
RX=$!; sleep 1
"${A[@]}" logcat -c
start_sender "$HOSTIP" 7291 $PIN 40
sleep 46
"${A[@]}" logcat -d -s PeterCast/Sender:V > "$OUTD/logcat-s5.txt"
S5="$OUTD/ref5/sessions.jsonl"
n5="$(wc -l <"$S5" 2>/dev/null || echo 0)"
r1="$(jl "$S5" 0 end_reason 2>/dev/null)"; h2="$(jl "$S5" 1 handshake 2>/dev/null)"; v2="$(jl "$S5" 1 video_frames 2>/dev/null)"
k2="$(jl "$S5" 1 first_au_has_sps 2>/dev/null)"
if [ "$n5" -ge 2 ] && [ "$h2" = "True" ] && [ "${v2:-0}" -ge 30 ] && [ "$k2" = "True" ] && grep -q "riconnesso a" "$OUTD/logcat-s5.txt"; then
  rec S5 PASS "rete persa: riconnessione automatica ($(grep -o 'riconnesso a .*' "$OUTD/logcat-s5.txt" | head -1)), 2a sessione $v2 frame con IDR iniziale"
else rec S5 FAIL "riconnessione: sessioni=$n5 fine1='$r1' handshake2=$h2 frame2=$v2 sps2=$k2 (log: logcat-s5.txt, ref5.log)"; fi
kill $RX 2>/dev/null; wait $RX 2>/dev/null

# ---- S6: rotazione del telefono a meta' trasmissione -> nuova risoluzione nello stream (simulata con wm size)
python3 "$ROOT/tools/petercast_ref_receiver.py" --port 7292 --pin $PIN --outdir "$OUTD/ref6" 2>"$OUTD/ref6.log" &
RX=$!; sleep 1
"${A[@]}" logcat -c
start_sender "$HOSTIP" 7292 $PIN 26
sleep 8;  sh wm size 1080x1920
sleep 8;  sh wm size reset
sleep 14
"${A[@]}" logcat -d -s PeterCast/Sender:V > "$OUTD/logcat-s6.txt"
sid6="$(jl "$OUTD/ref6/sessions.jsonl" -1 session 2>/dev/null)"
sizes="$(ffprobe -v error -select_streams v:0 -show_entries frame=width,height -of csv=p=0 "$OUTD/ref6/session-${sid6:-1}.h264" 2>/dev/null | sort -u | tr '\n' ' ')"
nsz="$(echo "$sizes" | wc -w)"
if [ "$nsz" -ge 2 ] && grep -q "rotazione: risoluzione" "$OUTD/logcat-s6.txt"; then
  rec S6 PASS "rotazione: lo stream cambia risoluzione ($sizes) e resta decodificabile"
else rec S6 FAIL "rotazione: risoluzioni nello stream '$sizes' (log: logcat-s6.txt)"; fi
kill $RX 2>/dev/null; wait $RX 2>/dev/null

# ---- S3: verso l'app PeterCast Receiver sullo stesso dispositivo
if sh pm path $RPKG | grep -q package; then
  sh am start -W -n $RPKG/.MainActivity >/dev/null; sleep 3
  sh uiautomator dump /sdcard/e2e.xml >/dev/null
  RPIN="$("${A[@]}" exec-out cat /sdcard/e2e.xml | python3 -c '
import sys,re,xml.etree.ElementTree as ET
for n in ET.fromstring(sys.stdin.read()).iter("node"):
    if n.get("resource-id","").endswith("/pin"):
        d=re.sub(r"\D","",n.get("text",""))
        if len(d)==6: print(d)')"
  "${A[@]}" logcat -c
  start_sender 127.0.0.1 7250 "$RPIN" 15
  sleep 6
  sh am start -n $RPKG/.MainActivity >/dev/null    # il ricevitore torna in primo piano e mostra lo stream
  sleep 12
  "${A[@]}" logcat -d -s PeterCast/Net:V PeterCast/Video:V PeterCast/Stats:V PeterCast/Sender:V > "$OUTD/logcat-s3.txt"
  if grep -q "HELLO da" "$OUTD/logcat-s3.txt" && grep -qE "decoder .* avviato" "$OUTD/logcat-s3.txt"; then
    rec S3 PASS "sender -> app ricevitore sullo stesso dispositivo: HELLO autenticato e decoder avviato (PIN $RPIN letto dallo schermo)"
  else rec S3 FAIL "sender -> app ricevitore: sessione/decoder non visti (log: logcat-s3.txt)"; fi
else rec S3 SKIP "app ricevitore non installata"; fi

crash="$("${A[@]}" logcat -d -b crash | grep -c -E "$SPKG|$RPKG")"
[ "$crash" -eq 0 ] && rec S4 PASS "nessun crash di sender/ricevitore" || rec S4 FAIL "$crash righe di crash (logcat -b crash)"
echo "== sender e2e: $FAIL FAIL"
exit $([ $FAIL -eq 0 ] && echo 0 || echo 1)
