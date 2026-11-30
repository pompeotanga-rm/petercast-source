#!/usr/bin/env bash
# =============================================================================
# verify_stream_pipeline.sh — validazione LAN di discovery, rete, protocollo,
# stream e decodifica di PeterCast PRIMA di installare l'APK sulla Fire TV.
#
# Modalità locale (default): avvia il ricevitore di riferimento Linux
#   (tools/petercast_ref_receiver.py, stesso protocollo e stesse regole di sessione dell'app),
#   lo pubblica via Avahi e gli invia uno stream sintetico ffmpeg.
# Modalità remota (--target IP): testa un ricevitore già attivo in LAN
#   (Fire TV con l'app, o un altro host Linux con il ricevitore di riferimento).
#
# Exit code: 0 = nessun FAIL (WARN/SKIP ammessi) · 1 = almeno un FAIL · 2 = dipendenze mancanti
#
# Uso:
#   ./verify_stream_pipeline.sh                      # tutto in locale
#   sudo ./verify_stream_pipeline.sh                 # + tcpdump mDNS, netem, regole nft
#   ./verify_stream_pipeline.sh --target 192.168.1.50   # ricevitore remoto (Fire TV)
#   ./verify_stream_pipeline.sh --matrix             # stampa la matrice di diagnosi
# =============================================================================
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TOOLS="$SCRIPT_DIR/tools"
SENDER="$TOOLS/petercast_sender.py"
REFRX="$TOOLS/petercast_ref_receiver.py"

PORT=7250
TARGET=""
IFACE=""
DURATION=10
FPS=30
WIDTH=1280
HEIGHT=720
GOP=1          # secondi tra keyframe
BITRATE=4      # Mbit/s
NETEM=auto     # auto | off
KEEP=0
OUT="/tmp/petercast-verify-$$"
SVC_NAME="PeterCast-Verify-$(hostname -s 2>/dev/null || echo host)"
PIN="${PETERCAST_PIN:-$(printf '%06d' $(( (RANDOM * 32768 + RANDOM) % 1000000 )))}"

PASS=0; FAIL=0; WARN=0; SKIP=0
RESULTS=()
RX_PID=""; PUB_PID=""; NETEM_DEV=""

if [ -t 1 ]; then G=$'\e[32m'; R=$'\e[31m'; Y=$'\e[33m'; B=$'\e[36m'; N=$'\e[0m'; else G=; R=; Y=; B=; N=; fi

usage() {
  sed -n '2,21p' "$0" | sed 's/^# \{0,1\}//'
  echo "Opzioni: --target IP --pin PIN --port N --iface IF --duration S --fps N --size WxH --gop S --bitrate MBIT --no-netem --keep --matrix"
  echo "Con --target serve il PIN mostrato sulla TV (--pin o variabile PETERCAST_PIN)."
}

matrix() {
cat <<'EOF'
SINTOMO                                   | CAUSA PROBABILE                               | COMANDO DI ISOLAMENTO
------------------------------------------|-----------------------------------------------|---------------------------------------------------------------
Ricevitore non compare nel sender         | mDNS: avahi spento, multicast filtrato,       | avahi-browse -rpt _petercast._tcp ; ip maddr show dev IF | grep 224.0.0.251
                                          | client isolation AP / VLAN diverse            | sudo tcpdump -i IF -nn udp port 5353   (si vedono le query?)
Compare ma "connessione rifiutata"        | porta non in ascolto / app non avviata        | ss -Hltnp 'sport = :7250' (host) ; adb shell netstat -tln | grep 7250 (Fire TV)
Connessione in timeout (SYN senza risposta)| firewall host, AP isolation, IP errato        | nc -vz -w2 IP 7250 ; sudo tcpdump -i IF -nn 'tcp port 7250 and tcp[tcpflags]&tcp-syn!=0'
"HELLO_ACK non ricevuto"                  | versione/JSON HELLO errati, porta di un altro | ./tools/petercast_sender.py --host IP --duration 3 ; adb logcat -s PeterCast/Net
                                          | servizio                                      |
Sessione chiusa con "timeout 6 s"         | sender bloccato (cattura/encoder fermo),      | sender con --stall-after 2 riproduce il caso; controlla PING ogni 2 s
                                          | rete satura                                   |
Schermo nero, audio OK                    | decoder non avviato: niente SPS/PPS sull'IDR, | ffprobe -show_frames session-N.h264 | grep -c key_frame=1 ; adb logcat -s PeterCast/Video
                                          | Surface assente, profilo/livello non supp.    | (cerca "decoder ... avviato" / "nessun decoder AVC")
Immagine a blocchi / verde                | AU spezzate o corrotte, B-frame               | ffmpeg -v error -xerror -i session-N.h264 -f null - ; verifica -bf 0 e AUD
Latenza che cresce nel tempo              | banda insufficiente, decoder lento, WiFi PS   | lag_growth_ms in sessions.jsonl ; tc netem rate per riprodurre ; Stats "drop(queue)"
Scatti periodici ogni N secondi           | keyframe troppo grandi per la banda           | keyframe_interval_s e mbps ; riduci --bitrate o allunga --gop
Audio assente                             | AAC non decodificato / csd errato, BlackHole  | ffprobe session-N.aac ; adb logcat -s PeterCast/Audio
                                          | non selezionato sul Mac                       |
Audio fuori sync costante                 | ritardo encoder audio vs video                | --av-offset-ms sul sender ; confronta clap test
Audio che deriva nel tempo                | clock sender/ricevitore, underrun             | Stats "underrun" ; adb logcat -s PeterCast/Audio | grep discontinu
Dopo disconnessione non si ricollega      | socket in CLOSE-WAIT, sessione non chiusa     | ss -Htn state close-wait 'sport = :7250' ; adb logcat -s PeterCast/Net
Memoria/thread che crescono a ogni sessione| leak in chiusura sessione/decoder            | sezione R3 dello script (fd/Threads/VmRSS prima e dopo)
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --target) TARGET="$2"; shift 2 ;;
    --pin) PIN="$2"; shift 2 ;;
    --port) PORT="$2"; shift 2 ;;
    --iface) IFACE="$2"; shift 2 ;;
    --duration) DURATION="$2"; shift 2 ;;
    --fps) FPS="$2"; shift 2 ;;
    --size) WIDTH="${2%x*}"; HEIGHT="${2#*x}"; shift 2 ;;
    --gop) GOP="$2"; shift 2 ;;
    --bitrate) BITRATE="$2"; shift 2 ;;
    --no-netem) NETEM=off; shift ;;
    --keep) KEEP=1; shift ;;
    --matrix) matrix; exit 0 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "opzione sconosciuta: $1"; usage; exit 2 ;;
  esac
done

mkdir -p "$OUT"
LOG="$OUT/verify.log"

record() { # id status messaggio
  local id="$1" st="$2" msg="$3" col
  case "$st" in PASS) col=$G; PASS=$((PASS+1));; FAIL) col=$R; FAIL=$((FAIL+1));;
                WARN) col=$Y; WARN=$((WARN+1));; *) col=$B; SKIP=$((SKIP+1));; esac
  printf '  %-5s %s%-4s%s %s\n' "$id" "$col" "$st" "$N" "$msg"
  RESULTS+=("$id|$st|$msg")
  echo "$id $st $msg" >>"$LOG"
}
section() { printf '\n%s== %s ==%s\n' "$B" "$1" "$N"; }
have() { command -v "$1" >/dev/null 2>&1; }
is_root() { [ "$(id -u)" -eq 0 ]; }
jget() { python3 -c 'import json,sys
try:
    d=json.loads(open(sys.argv[1]).read().strip().splitlines()[-1])
    v=d
    for k in sys.argv[2].split("."): v=v[k]
    print("" if v is None else v)
except Exception: print("")' "$1" "$2"; }
fcmp() { python3 -c "import sys; a=float(sys.argv[1] or 'nan'); b=float(sys.argv[3]); op=sys.argv[2]; sys.exit(0 if {'lt':a<b,'le':a<=b,'gt':a>b,'ge':a>=b}[op] else 1)" "$1" "$2" "$3" 2>/dev/null; }
within() { python3 -c "import sys; v=float(sys.argv[1] or 'nan'); t=float(sys.argv[2]); p=float(sys.argv[3]); sys.exit(0 if abs(v-t)<=t*p else 1)" "$1" "$2" "$3" 2>/dev/null; }

count_state() { # stato (established|close-wait|...) -> numero socket sulla porta
  ss -Htn state "$1" "( sport = :$PORT or dport = :$PORT )" 2>/dev/null | wc -l | tr -d ' '
}
listening() { ss -Hltn "( sport = :$PORT )" 2>/dev/null | grep -q .; }

cleanup() {
  [ -n "$NETEM_DEV" ] && tc qdisc del dev "$NETEM_DEV" root 2>/dev/null
  [ -n "$PUB_PID" ] && kill "$PUB_PID" 2>/dev/null
  [ -n "$RX_PID" ] && kill "$RX_PID" 2>/dev/null
  pkill -f "lavfi -i testsrc2=size=${WIDTH}x${HEIGHT}" 2>/dev/null
  if [ "$KEEP" -eq 0 ] && [ "$FAIL" -eq 0 ]; then rm -rf "$OUT"; fi
}
trap cleanup EXIT INT TERM

run_sender() { # nome_output args... -> exit code; JSON in $OUT/<nome>.json, log in .log
  local name="$1"; shift
  python3 "$SENDER" --port "$PORT" --name "verify" --pin "$PIN" --source test \
    --width "$WIDTH" --height "$HEIGHT" --fps "$FPS" --gop "$GOP" --bitrate "$BITRATE" \
    --encoder x264 "$@" >"$OUT/$name.json" 2>"$OUT/$name.log"
}
last_session() { tail -n1 "$OUT/rx/sessions.jsonl" 2>/dev/null >"$OUT/last_session.json"; echo "$OUT/last_session.json"; }
session_count() { [ -f "$OUT/rx/sessions.jsonl" ] && wc -l <"$OUT/rx/sessions.jsonl" | tr -d ' ' || echo 0; }
wait_sessions() { # attende che le sessioni chiuse raggiungano N (max S secondi)
  local n="$1" t="${2:-10}" i=0
  while [ "$(session_count)" -lt "$n" ] && [ $i -lt $((t*10)) ]; do sleep 0.1; i=$((i+1)); done
}
proc_metric() { # pid campo(fd|threads|rss_kb)
  case "$2" in
    fd) ls "/proc/$1/fd" 2>/dev/null | wc -l | tr -d ' ' ;;
    threads) awk '/^Threads:/{print $2}' "/proc/$1/status" 2>/dev/null ;;
    rss_kb) awk '/^VmRSS:/{print $2}' "/proc/$1/status" 2>/dev/null ;;
  esac
}

echo "PeterCast verify — output in $OUT  (modalità: ${TARGET:+remota $TARGET}${TARGET:-locale})"

# =============================================================================
section "D · Dipendenze"
# =============================================================================
REQ=(python3 ffmpeg ffprobe ip ss timeout awk)
OPT=(avahi-browse avahi-publish-service nc tcpdump tc nft ufw adb)
missing=()
for c in "${REQ[@]}"; do have "$c" || missing+=("$c"); done
if [ ${#missing[@]} -eq 0 ]; then record D1 PASS "obbligatori presenti: ${REQ[*]}"
else record D1 FAIL "mancano: ${missing[*]}"; fi
optmiss=(); for c in "${OPT[@]}"; do have "$c" || optmiss+=("$c"); done
[ ${#optmiss[@]} -eq 0 ] && record D2 PASS "opzionali presenti" || record D2 WARN "opzionali mancanti (test relativi in SKIP): ${optmiss[*]}"
if have ffmpeg; then
  ffmpeg -hide_banner -encoders 2>/dev/null | grep -q ' libx264 ' && record D3 PASS "ffmpeg con libx264" || record D3 FAIL "ffmpeg senza libx264"
  ffmpeg -hide_banner -bsfs 2>/dev/null | grep -qx 'h264_metadata' && ffmpeg -hide_banner -bsfs 2>/dev/null | grep -qx 'dump_extra' \
    && record D4 PASS "bitstream filter h264_metadata + dump_extra" || record D4 FAIL "bsf h264_metadata/dump_extra assenti"
fi
if [ ${#missing[@]} -gt 0 ] || [ "$FAIL" -gt 0 ]; then
  cat <<'EOF'

  Installazione:
    Debian/Ubuntu: sudo apt install -y python3 ffmpeg iproute2 avahi-daemon avahi-utils libnss-mdns \
                     netcat-openbsd tcpdump nftables adb && sudo systemctl enable --now avahi-daemon
    Arch:          sudo pacman -S --needed python ffmpeg iproute2 avahi nss-mdns openbsd-netcat tcpdump \
                     nftables android-tools && sudo systemctl enable --now avahi-daemon
EOF
  exit 2
fi

# =============================================================================
section "N · Interfaccia, subnet, firewall"
# =============================================================================
[ -z "$IFACE" ] && IFACE="$(ip -4 route show default 2>/dev/null | awk '{for(i=1;i<=NF;i++) if($i=="dev"){print $(i+1); exit}}')"
CIDR=""; LANIP=""
if [ -n "$IFACE" ]; then
  CIDR="$(ip -4 -o addr show dev "$IFACE" 2>/dev/null | awk '{print $4; exit}')"
  LANIP="${CIDR%/*}"
fi
if [ -n "$CIDR" ]; then record N1 PASS "interfaccia $IFACE con $CIDR (route di default)"
else record N1 FAIL "nessuna interfaccia IPv4 con route di default (usa --iface)"; fi
if [ -n "$IFACE" ]; then
  fl="$(ip link show dev "$IFACE" 2>/dev/null | head -1)"
  if echo "$fl" | grep -q 'UP' && echo "$fl" | grep -q 'MULTICAST'; then record N2 PASS "$IFACE UP con flag MULTICAST"
  else record N2 FAIL "$IFACE senza UP/MULTICAST: $fl"; fi
fi
if [ -n "$TARGET" ] && [ -n "$CIDR" ]; then
  python3 -c "import ipaddress,sys; sys.exit(0 if ipaddress.ip_address(sys.argv[1]) in ipaddress.ip_network(sys.argv[2],strict=False) else 1)" "$TARGET" "$CIDR" \
    && record N3 PASS "target $TARGET nella stessa subnet $CIDR (mDNS link-local raggiungibile)" \
    || record N3 FAIL "target $TARGET fuori da $CIDR: mDNS non attraversa il router (serve stessa subnet/VLAN o reflector)"
fi
if have ufw && is_root && ufw status 2>/dev/null | grep -q 'Status: active'; then
  u="$(ufw status)"
  ok=1; echo "$u" | grep -Eq "^$PORT(/tcp)?[[:space:]]+ALLOW" || ok=0
  echo "$u" | grep -Eq '^5353(/udp)?[[:space:]]+ALLOW' || ok=0
  [ $ok -eq 1 ] && record N4 PASS "ufw attivo: $PORT/tcp e 5353/udp consentiti" \
    || record N4 FAIL "ufw attivo senza regole: sudo ufw allow $PORT/tcp && sudo ufw allow 5353/udp"
elif have ufw && ! is_root; then record N4 SKIP "ufw: serve root per leggere lo stato"
else record N4 PASS "ufw non attivo/non installato"; fi
if have nft && is_root; then
  rs="$(nft list ruleset 2>/dev/null)"
  if echo "$rs" | grep -Eq 'hook input .*policy drop'; then
    if echo "$rs" | grep -Eq "dport (\{[^}]*)?$PORT" && echo "$rs" | grep -Eq 'dport (\{[^}]*)?5353'; then
      record N5 PASS "nftables policy drop ma $PORT e 5353 presenti nelle regole"
    else
      record N5 FAIL "nftables input policy drop senza $PORT/tcp o 5353/udp: nft add rule inet filter input tcp dport $PORT accept; nft add rule inet filter input udp dport 5353 accept"
    fi
  else record N5 PASS "nftables: nessuna catena input con policy drop"; fi
elif have nft; then record N5 SKIP "nftables: serve root per leggere il ruleset"
else record N5 SKIP "nft non installato"; fi

# =============================================================================
section "M · mDNS / multicast"
# =============================================================================
AVAHI_OK=0
if pgrep -x avahi-daemon >/dev/null 2>&1; then record M1 PASS "avahi-daemon in esecuzione"; AVAHI_OK=1
else record M1 FAIL "avahi-daemon non attivo: sudo systemctl enable --now avahi-daemon"; fi
if grep -Eq '^hosts:.*mdns' /etc/nsswitch.conf 2>/dev/null; then record M2 PASS "nss-mdns in /etc/nsswitch.conf (risoluzione .local)"
else record M2 WARN "nss-mdns assente: i nomi .local non si risolvono (non blocca _petercast._tcp)"; fi
if [ -n "$IFACE" ] && ip maddr show dev "$IFACE" 2>/dev/null | grep -q '224.0.0.251'; then
  record M3 PASS "$IFACE iscritta al gruppo mDNS 224.0.0.251"
else
  record M3 FAIL "$IFACE non iscritta a 224.0.0.251 (avahi non usa l'interfaccia? controlla allow-interfaces in /etc/avahi/avahi-daemon.conf)"
fi
if ss -Hulpn 2>/dev/null | grep -q ':5353 '; then record M4 PASS "UDP 5353 in ascolto: $(ss -Hulpn 2>/dev/null | grep ':5353 ' | grep -o 'users:(("[^"]*' | head -1 | cut -d'"' -f2)"
else record M4 FAIL "nessun processo su UDP 5353"; fi

# =============================================================================
section "P · Porte e raggiungibilità"
# =============================================================================
if [ -z "$TARGET" ]; then
  if listening; then
    record P1 FAIL "porta $PORT già occupata: $(ss -Hltnp "( sport = :$PORT )" | head -1)"
  else
    python3 "$REFRX" --port "$PORT" --outdir "$OUT/rx" --name "$SVC_NAME" --pin "$PIN" 2>"$OUT/rx.log" &
    RX_PID=$!
    for _ in $(seq 30); do listening && break; sleep 0.1; done
    if listening; then record P1 PASS "ricevitore di riferimento in ascolto su TCP $PORT (pid $RX_PID)"
    else record P1 FAIL "ricevitore non in ascolto (vedi $OUT/rx.log)"; fi
  fi
  HOST="${LANIP:-127.0.0.1}"
else
  HOST="$TARGET"
fi
if have nc; then nc -z -w2 "$HOST" "$PORT" >/dev/null 2>&1; rc=$?
else timeout 2 bash -c "exec 3<>/dev/tcp/$HOST/$PORT" 2>/dev/null; rc=$?; fi
# nc -z apre e chiude subito: il ricevitore la vede come sessione senza HELLO (atteso).
[ $rc -eq 0 ] && record P2 PASS "TCP $HOST:$PORT raggiungibile" || record P2 FAIL "TCP $HOST:$PORT non raggiungibile (rc=$rc)"
[ -z "$TARGET" ] && wait_sessions 1 3
if [ -z "$TARGET" ]; then
  echo "    nota: da un altro PC della LAN verifica il firewall reale con: nc -vz -w2 $LANIP $PORT"
fi

# mDNS: pubblicazione locale + browse, oppure ricerca del target remoto
if [ $AVAHI_OK -eq 1 ] && have avahi-browse; then
  if [ -z "$TARGET" ] && have avahi-publish-service; then
    avahi-publish-service "$SVC_NAME" _petercast._tcp "$PORT" proto=1 vcodec=h264 acodec=aac >"$OUT/publish.log" 2>&1 &
    PUB_PID=$!
    sleep 2
    if have tcpdump && is_root; then
      timeout 5 tcpdump -i "$IFACE" -nn -c 2 udp port 5353 >"$OUT/tcpdump.txt" 2>&1 &
      TD=$!
    fi
    br="$(timeout 8 avahi-browse -rpt _petercast._tcp 2>/dev/null | grep "^=;" | grep ";IPv4;$SVC_NAME;")"
    if [ -n "$br" ]; then
      addr="$(echo "$br" | head -1 | cut -d';' -f8)"; bport="$(echo "$br" | head -1 | cut -d';' -f9)"
      txt="$(echo "$br" | head -1 | cut -d';' -f10)"
      if [ "$bport" = "$PORT" ]; then record M5 PASS "record _petercast._tcp '$SVC_NAME' risolto: $addr:$bport TXT $txt"
      else record M5 FAIL "record trovato ma porta $bport != $PORT"; fi
      case "$addr" in 127.*) record M6 WARN "il record risolve su loopback ($addr): i client LAN non lo useranno";;
                       *) record M6 PASS "il record risolve su indirizzo LAN ($addr)";; esac
    else
      record M5 FAIL "record _petercast._tcp non visibile con avahi-browse (vedi $OUT/publish.log)"
    fi
    if [ -n "${TD:-}" ]; then
      wait "$TD" 2>/dev/null
      n="$(grep -c 'UDP\|\.5353' "$OUT/tcpdump.txt" 2>/dev/null)"
      [ "${n:-0}" -ge 1 ] && record M7 PASS "traffico mDNS visto su $IFACE con tcpdump ($n pacchetti)" \
                         || record M7 FAIL "nessun pacchetto mDNS su $IFACE: multicast filtrato"
    else record M7 SKIP "tcpdump non disponibile o non root"; fi
  elif [ -n "$TARGET" ]; then
    br="$(timeout 8 avahi-browse -rpt _petercast._tcp 2>/dev/null | grep "^=;" | grep ";IPv4;" | awk -F';' -v t="$TARGET" '$8==t')"
    [ -n "$br" ] && record M5 PASS "target annunciato via mDNS: $(echo "$br" | head -1 | cut -d';' -f4) $(echo "$br" | head -1 | cut -d';' -f8,9 | tr ';' ':')" \
                 || record M5 FAIL "nessun record _petercast._tcp con indirizzo $TARGET (app non avviata? multicast bloccato dall'AP?)"
  fi
  others="$(timeout 6 avahi-browse -rpt _airplay._tcp _raop._tcp _googlecast._tcp 2>/dev/null; true)"
  others="$(for t in _airplay._tcp _raop._tcp _googlecast._tcp; do timeout 4 avahi-browse -rpt "$t" 2>/dev/null; done | grep '^=;' | grep ';IPv4;' | cut -d';' -f4,5,8 | sort -u)"
  if [ -n "$others" ]; then
    record M8 PASS "multicast da altri host ricevuto (AirPlay/Cast in LAN): $(echo "$others" | wc -l | tr -d ' ') record"
    echo "$others" | sed 's/^/          /' | head -10
  else
    record M8 WARN "nessun record _airplay/_raop/_googlecast da altri host: normale se non ci sono Mac/Apple TV/Chromecast accesi, altrimenti multicast in ingresso filtrato"
  fi
else
  record M5 SKIP "avahi non disponibile: discovery non verificabile"
fi

# =============================================================================
section "S · Stream sintetico, handshake, codec e decodifica"
# =============================================================================
EXP_FRAMES=$((DURATION * FPS))
run_sender main --host "$HOST" --audio test --duration "$DURATION"; rc=$?
SJ="$OUT/main.json"
if [ $rc -eq 0 ] && [ -n "$(jget "$SJ" receiver.name)" ]; then
  record S1 PASS "handshake HELLO/HELLO_ACK con '$(jget "$SJ" receiver.name)', RTT p50 $(jget "$SJ" rtt_ms.p50) ms"
else
  record S1 FAIL "sender rc=$rc (vedi $OUT/main.log)"
fi
sent="$(jget "$SJ" video_frames)"
fcmp "${sent:-0}" ge "$(python3 -c "print($EXP_FRAMES*0.9)")" && record S2 PASS "inviati $sent frame (attesi ~$EXP_FRAMES)" \
  || record S2 FAIL "inviati solo ${sent:-0} frame su ~$EXP_FRAMES: sender/encoder troppo lento"

if [ -z "$TARGET" ]; then
  wait_sessions 2 5
  L="$(last_session)"
  [ "$(jget "$L" handshake)" = "True" ] && [ "$(jget "$L" protocol_errors)" = "0" ] \
    && record S3 PASS "ricevitore: handshake ok, 0 errori di protocollo, chiusura: $(jget "$L" end_reason)" \
    || record S3 FAIL "ricevitore: handshake=$(jget "$L" handshake) errori=$(jget "$L" protocol_errors)"
  [ "$(jget "$L" video_frames)" = "$sent" ] && record S4 PASS "frame ricevuti = inviati ($sent), nessuna perdita applicativa" \
    || record S4 FAIL "ricevuti $(jget "$L" video_frames) vs inviati $sent"
  [ "$(jget "$L" non_monotonic_pts)" = "0" ] && [ "$(jget "$L" first_au_has_sps)" = "True" ] \
    && record S5 PASS "PTS monotoni e prima AU con SPS/PPS (decoder avviabile subito)" \
    || record S5 FAIL "PTS non monotoni=$(jget "$L" non_monotonic_pts), SPS nella prima AU=$(jget "$L" first_au_has_sps)"
  within "$(jget "$L" fps)" "$FPS" 0.10 && record S6 PASS "fps a regime $(jget "$L" fps) (atteso $FPS ±10%)" \
    || record S6 FAIL "fps $(jget "$L" fps), atteso $FPS"
  within "$(jget "$L" keyframe_interval_s)" "$GOP" 0.15 && record S7 PASS "intervallo keyframe $(jget "$L" keyframe_interval_s) s (GOP $GOP s)" \
    || record S7 FAIL "intervallo keyframe $(jget "$L" keyframe_interval_s) s, atteso $GOP"
  fcmp "$(jget "$L" lag_growth_ms)" lt 100 && record S8 PASS "nessun accumulo di latenza: lag_growth $(jget "$L" lag_growth_ms) ms, jitter p95 $(jget "$L" jitter_p95_ms) ms" \
    || record S8 FAIL "accumulo di latenza: lag_growth $(jget "$L" lag_growth_ms) ms"

  sid="$(jget "$L" session)"; V="$OUT/rx/session-$sid.h264"; A="$OUT/rx/session-$sid.aac"
  if [ -s "$V" ]; then
    info="$(ffprobe -v error -select_streams v:0 -show_entries stream=codec_name,profile,width,height -of default=nw=1 "$V")"
    codec="$(echo "$info" | awk -F= '/codec_name/{print $2}')"; w="$(echo "$info" | awk -F= '/^width/{print $2}')"; h="$(echo "$info" | awk -F= '/^height/{print $2}')"
    prof="$(echo "$info" | awk -F= '/profile/{print $2}')"
    [ "$codec" = "h264" ] && [ "$w" = "$WIDTH" ] && [ "$h" = "$HEIGHT" ] \
      && record S9 PASS "ffprobe: $codec $prof ${w}x${h}" || record S9 FAIL "ffprobe: codec=$codec ${w}x${h} (atteso h264 ${WIDTH}x${HEIGHT})"
    ffprobe -v error -select_streams v:0 -show_entries frame=key_frame,pict_type -of csv=p=0 "$V" >"$OUT/frames.csv" 2>/dev/null
    nf="$(wc -l <"$OUT/frames.csv" | tr -d ' ')"; nk="$(grep -c '^1' "$OUT/frames.csv")"; nb="$(grep -c ',B' "$OUT/frames.csv")"
    gopf="$(python3 -c "print(round($nf/max($nk,1),1))")"
    [ "$nb" -eq 0 ] && within "$gopf" "$((GOP*FPS))" 0.15 \
      && record S10 PASS "frame decodificabili $nf, keyframe $nk, GOP medio $gopf frame, 0 B-frame" \
      || record S10 FAIL "frame $nf keyframe $nk GOP $gopf B-frame $nb (servono -bf 0 e GOP $((GOP*FPS)))"
    errs="$(ffmpeg -v error -xerror -i "$V" -f null - 2>&1 | head -5)"
    [ -z "$errs" ] && record S11 PASS "decodifica completa senza errori (ffmpeg -xerror)" || record S11 FAIL "errori di decodifica: $errs"
  else record S9 FAIL "nessun video salvato dal ricevitore"; fi
  if [ -s "$A" ]; then
    ai="$(ffprobe -v error -select_streams a:0 -show_entries stream=codec_name,sample_rate,channels -of csv=p=0 "$A")"
    aerr="$(ffmpeg -v error -xerror -i "$A" -f null - 2>&1 | head -3)"
    af="$(jget "$L" audio_frames)"; expaf="$(python3 -c "print($DURATION*48000/1024)")"
    if echo "$ai" | grep -q '^aac,48000,2' && [ -z "$aerr" ] && within "$af" "$expaf" 0.10; then
      record S12 PASS "audio AAC 48 kHz stereo, $af frame (attesi ~${expaf%.*}), decodifica ok"
    else record S12 FAIL "audio: '$ai' frame=$af errori='$aerr'"; fi
  else record S12 FAIL "nessun audio salvato"; fi
fi

# =============================================================================
section "R · Resilienza e ciclo di vita"
# =============================================================================
if [ -z "$TARGET" ]; then
  base_fd="$(proc_metric "$RX_PID" fd)"; base_th="$(proc_metric "$RX_PID" threads)"; base_rss="$(proc_metric "$RX_PID" rss_kb)"
fi

# R1: chiusura brusca (RST) + riconnessione immediata
n0="$(session_count)"
run_sender abort --host "$HOST" --duration 10 --abort-after 3
sleep 1
if [ -z "$TARGET" ]; then
  wait_sessions $((n0+1)) 3
  est="$(count_state established)"; cw="$(count_state close-wait)"
  reason="$(jget "$(last_session)" end_reason)"
  if [ "$est" = "0" ] && [ "$cw" = "0" ] && listening; then
    record R1 PASS "dopo RST: 0 ESTABLISHED, 0 CLOSE-WAIT, ricevitore ancora in ascolto (chiusura: $reason)"
  else record R1 FAIL "dopo RST: ESTABLISHED=$est CLOSE-WAIT=$cw listening=$(listening && echo si || echo no)"; fi
fi
t0=$(date +%s.%N); run_sender reconnect --host "$HOST" --duration 2; rc=$?; t1=$(date +%s.%N)
[ $rc -eq 0 ] && record R2 PASS "riconnessione immediata dopo RST riuscita (sessione da $(python3 -c "print(round($t1-$t0,1))") s)" \
              || record R2 FAIL "riconnessione dopo RST fallita rc=$rc"

# R3: sender bloccato con socket aperto -> il ricevitore deve chiudere entro 6 s (+margine)
n0="$(session_count)"
t0=$(date +%s.%N); run_sender stall --host "$HOST" --duration 20 --stall-after 2; t1=$(date +%s.%N)
el="$(python3 -c "print(round($t1-$t0,1))")"
if [ -z "$TARGET" ]; then
  wait_sessions $((n0+1)) 3
  reason="$(jget "$(last_session)" end_reason)"
  echo "$reason" | grep -q timeout && fcmp "$el" lt 11 && [ "$(count_state established)" = "0" ] \
    && record R3 PASS "sessione muta chiusa per timeout dopo $el s, nessun socket appeso" \
    || record R3 FAIL "sessione muta: chiusura '$reason' dopo $el s, ESTABLISHED=$(count_state established)"
else
  fcmp "$el" lt 11 && record R3 PASS "il ricevitore remoto ha chiuso la sessione muta dopo $el s" \
                   || record R3 FAIL "il ricevitore remoto non chiude le sessioni mute (sender terminato dopo $el s)"
fi

# R4: 5 riconnessioni rapide consecutive + controllo leak
okc=0
for i in 1 2 3 4 5; do run_sender "cycle$i" --host "$HOST" --duration 2 && okc=$((okc+1)); done
[ $okc -eq 5 ] && record R4 PASS "5/5 sessioni consecutive con handshake ok" || record R4 FAIL "$okc/5 sessioni riuscite"
if [ -z "$TARGET" ]; then
  sleep 1
  fd="$(proc_metric "$RX_PID" fd)"; th="$(proc_metric "$RX_PID" threads)"; rss="$(proc_metric "$RX_PID" rss_kb)"
  dfd=$((fd-base_fd)); dth=$((th-base_th)); drss=$(((rss-base_rss)/1024))
  if [ $dfd -le 2 ] && [ $dth -le 1 ] && [ $drss -lt 20 ]; then
    record R5 PASS "nessun leak dopo 7 sessioni: fd $base_fd→$fd, thread $base_th→$th, RSS +${drss} MB"
  else record R5 FAIL "possibile leak: fd $base_fd→$fd, thread $base_th→$th, RSS +${drss} MB"; fi
  [ "$(count_state close-wait)" = "0" ] && record R6 PASS "0 socket in CLOSE-WAIT" || record R6 FAIL "$(count_state close-wait) socket in CLOSE-WAIT"

  # R7: sostituzione di sessione (passaggio Mac -> Pixel)
  run_sender replA --host "$HOST" --duration 8 & pa=$!
  sleep 2
  run_sender replB --host "$HOST" --duration 3; rb=$?
  wait $pa
  grep -q 'sostituita' "$OUT/rx/sessions.jsonl" && [ $rb -eq 0 ] \
    && record R7 PASS "nuova connessione sostituisce la sessione attiva senza riavvio" \
    || record R7 FAIL "sostituzione sessione non avvenuta (rc B=$rb)"
fi

# R8/R9: jitter e perdita (tc netem) — richiede root e modulo sch_netem
if [ "$NETEM" = "off" ]; then record R8 SKIP "netem disabilitato (--no-netem)"
elif ! is_root || ! have tc; then record R8 SKIP "netem: serve root e 'tc' (iproute2)"
else
  if [ -z "$TARGET" ]; then NETEM_DEV=lo; else NETEM_DEV="$IFACE"; fi
  if tc qdisc add dev "$NETEM_DEV" root netem delay 20ms 10ms distribution normal loss 1% 2>"$OUT/netem.err"; then
    nb="$(session_count)"
    run_sender netem --host "$HOST" --duration 8; rc=$?
    tc qdisc del dev "$NETEM_DEV" root 2>/dev/null
    if [ -z "$TARGET" ]; then
      wait_sessions $((nb+1)) 5
      L="$(last_session)"; sid="$(jget "$L" session)"
      derr="$(ffmpeg -v error -xerror -i "$OUT/rx/session-$sid.h264" -f null - 2>&1 | head -3)"
      fr="$(jget "$L" video_frames)"
      if [ $rc -eq 0 ] && [ -z "$derr" ] && fcmp "$fr" ge "$(python3 -c "print(8*$FPS*0.85)")" && fcmp "$(jget "$L" lag_growth_ms)" lt 300; then
        record R8 PASS "netem 20±10 ms, 1% perdita: sessione stabile, $fr frame, 0 errori, lag_growth $(jget "$L" lag_growth_ms) ms, jitter p95 $(jget "$L" jitter_p95_ms) ms"
      else record R8 FAIL "netem: rc=$rc frame=$fr lag_growth=$(jget "$L" lag_growth_ms) errori='$derr'"; fi
    else
      [ $rc -eq 0 ] && record R8 PASS "netem su $NETEM_DEV: sessione verso il target completata" || record R8 FAIL "netem: sessione fallita rc=$rc"
    fi
    # R9: banda insufficiente -> il ricevitore DEVE rilevare l'accumulo (metrica lag_growth)
    if [ -z "$TARGET" ] && tc qdisc add dev lo root netem rate "$(python3 -c "print(int($BITRATE*1000*0.6))")kbit" 2>/dev/null; then
      nb="$(session_count)"
      run_sender starve --host "$HOST" --duration 6
      tc qdisc del dev lo root 2>/dev/null
      wait_sessions $((nb+1)) 10
      lg="$(jget "$(last_session)" lag_growth_ms)"
      fcmp "$lg" gt 300 && record R9 PASS "banda al 60%: accumulo rilevato (lag_growth $lg ms) → in app scatta svuotamento coda + IDR" \
                        || record R9 WARN "banda al 60% ma lag_growth solo $lg ms (verifica la metrica)"
    fi
    NETEM_DEV=""
  else
    record R8 SKIP "tc netem non applicabile: $(head -1 "$OUT/netem.err") (modprobe sch_netem?)"
    NETEM_DEV=""
  fi
fi

# R12: fuzz/abuso del protocollo (input malformati, slowloris, flood, hijack, rate limit)
fz="$(python3 "$TOOLS/protocol_fuzz.py" --host "$HOST" --port "$PORT" --pin "$PIN" --json 2>&1)"; frc=$?
fsum="$(echo "$fz" | python3 -c 'import json,sys
try:
    d=json.loads(sys.stdin.read().strip().splitlines()[-1])
    print("{}/{} casi".format(d["pass"], d["cases"]) + ("; falliti: " + ", ".join(r["case"] for r in d["results"] if r["result"]=="FAIL") if d["fail"] else ""))
except Exception as e: print("output non valido")' )"
[ $frc -eq 0 ] && record R12 PASS "fuzz protocollo: $fsum (malformati, 4 GiB dichiarati, slowloris, 60 connessioni mute, H.264 corrotto, hijack, rate limit)" \
               || record R12 FAIL "fuzz protocollo: $fsum"

# R10: arresto pulito del ricevitore, niente processi orfani
if [ -z "$TARGET" ] && [ -n "$RX_PID" ]; then
  kill -TERM "$RX_PID" 2>/dev/null
  for _ in $(seq 30); do kill -0 "$RX_PID" 2>/dev/null || break; sleep 0.1; done
  if kill -0 "$RX_PID" 2>/dev/null; then record R10 FAIL "il ricevitore non termina entro 3 s da SIGTERM (thread bloccati)"; kill -9 "$RX_PID"
  else record R10 PASS "ricevitore terminato entro 3 s da SIGTERM, porta liberata: $(listening && echo NO || echo si)"; fi
  RX_PID=""
  orphans="$(pgrep -fc "lavfi -i testsrc2=size=${WIDTH}x${HEIGHT}" 2>/dev/null || true)"
  [ "${orphans:-0}" = "0" ] && record R11 PASS "nessun processo ffmpeg orfano" || record R11 FAIL "$orphans processi ffmpeg orfani"
fi

# =============================================================================
section "Riepilogo"
# =============================================================================
printf '  %sPASS %d%s · %sFAIL %d%s · %sWARN %d%s · %sSKIP %d%s\n' "$G" $PASS "$N" "$R" $FAIL "$N" "$Y" $WARN "$N" "$B" $SKIP "$N"
if [ $FAIL -gt 0 ]; then
  echo "  Falliti:"; for r in "${RESULTS[@]}"; do [ "$(echo "$r" | cut -d'|' -f2)" = FAIL ] && echo "   - $(echo "$r" | cut -d'|' -f1): $(echo "$r" | cut -d'|' -f3)"; done
  echo "  Artefatti conservati in $OUT  ·  matrice di diagnosi: $0 --matrix"
  exit 1
fi
[ "$KEEP" -eq 1 ] && echo "  Artefatti in $OUT"
exit 0
