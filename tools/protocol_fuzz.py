#!/usr/bin/env python3
"""
Fuzz/abuse test del ricevitore PeterCast (app Fire TV via adb forward, oppure ricevitore di riferimento).

Ogni caso invia input malevolo o anomalo, poi verifica che il ricevitore:
  1) chiuda la connessione offensiva (o la rifiuti) entro un tempo limite;
  2) resti vivo e accetti subito dopo una sessione valida (con PIN corretto).
I casi "hijack" verificano che una connessione non autenticata NON interrompa una sessione attiva.
Il caso rate-limit è l'ultimo, perché blocca l'IP del tester per ~60 s.

Uso: protocol_fuzz.py --host 127.0.0.1 --port 7250 --pin 123456 [--json]
Exit code: 0 tutti PASS, 1 almeno un FAIL.
"""
import argparse
import json
import os
import socket
import struct
import sys
import time

MAGIC = 0x5043
HDR = struct.Struct(">HBBqI")
T_HELLO, T_VIDEO, T_AUDIO, T_PING, T_BYE = 1, 2, 3, 4, 5
T_HELLO_ACK, T_REQ_KEYFRAME, T_ERROR, T_PONG = 0x81, 0x82, 0x83, 0x84

A = None


def pkt(t, payload=b"", flags=0, pts=0, length=None):
    return HDR.pack(MAGIC, t, flags, pts, len(payload) if length is None else length) + payload


def hello(pin=None, **video):
    v = {"codec": "h264", "width": 1280, "height": 720, "fps": 30}
    v.update(video)
    h = {"name": "fuzz", "proto": 1, "video": v, "audio": None}
    if pin is not None:
        h["pin"] = pin
    return json.dumps(h).encode()


def conn(timeout=5.0):
    s = socket.create_connection((A.host, A.port), timeout=timeout)
    s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    return s


def read_pkt(s, timeout=3.0):
    s.settimeout(timeout)
    buf = b""
    while len(buf) < 16:
        c = s.recv(16 - len(buf))
        if not c:
            raise EOFError
        buf += c
    magic, t, _, pts, ln = HDR.unpack(buf)
    data = b""
    while len(data) < ln:
        c = s.recv(ln - len(data))
        if not c:
            raise EOFError
        data += c
    return t, data


def closed_within(s, seconds):
    """True se il peer chiude (EOF/RST) entro `seconds`, scartando eventuali dati (es. T_ERROR)."""
    s.settimeout(0.25)
    end = time.time() + seconds
    while time.time() < end:
        try:
            if not s.recv(65536):
                return True
        except socket.timeout:
            continue
        except OSError:
            return True
    return False


def valid_session_ok(retry_s=6.0):
    """Health check: una sessione autenticata deve ottenere HELLO_ACK (riprova per retry_s)."""
    end = time.time() + retry_s
    last = ""
    while time.time() < end:
        try:
            s = conn()
            s.sendall(pkt(T_HELLO, hello(A.pin)))
            t, data = read_pkt(s)
            ok = t == T_HELLO_ACK
            last = f"tipo {t:#x} {data[:80]!r}"
            s.sendall(pkt(T_BYE))
            s.close()
            if ok:
                return True, ""
        except (OSError, EOFError) as e:
            last = str(e)
        time.sleep(0.5)
    return False, last


results = []


def case(name, expect, fn):
    t0 = time.time()
    try:
        ok, detail = fn()
    except Exception as e:  # il fuzzer non deve mai fermarsi
        ok, detail = False, f"eccezione nel test: {e!r}"
    alive, why = valid_session_ok() if name != "rate_limit" else (True, "")
    passed = ok and alive
    results.append({"case": name, "result": "PASS" if passed else "FAIL", "expect": expect,
                    "detail": detail + ("" if alive else f" · ricevitore NON più disponibile: {why}"),
                    "seconds": round(time.time() - t0, 2)})
    if not A.json:
        print(f"  {'PASS' if passed else 'FAIL'}  {name:24} {expect} — {results[-1]['detail']}", flush=True)


def c_garbage():
    s = conn(); s.sendall(os.urandom(65536))
    return closed_within(s, 4), "64 KiB casuali"


def c_bad_magic():
    s = conn(); s.sendall(struct.pack(">HBBqI", 0xDEAD, T_HELLO, 0, 0, 10) + b"x" * 10)
    return closed_within(s, 4), "magic 0xDEAD"


def c_huge_length():
    s = conn(); s.sendall(pkt(T_HELLO, length=0xFFFFFFF0))
    return closed_within(s, 4), "lunghezza dichiarata ~4 GiB (rifiuto prima dell'allocazione)"


def c_hello_oversized():
    s = conn(); s.sendall(pkt(T_HELLO, b"{" + b" " * 5000 + b"}"))
    return closed_within(s, 4), "HELLO da 5 KB (limite 4 KB)"


def c_hello_bad_json():
    s = conn(); s.sendall(pkt(T_HELLO, b"{not json"))
    return closed_within(s, 4), "JSON malformato"


def c_hello_bad_values():
    s = conn(); s.sendall(pkt(T_HELLO, hello(A.pin, width=100000, height=-5, fps=10000)))
    return closed_within(s, 4), "risoluzione/fps fuori range"


def c_hello_control_chars():
    h = json.loads(hello(A.pin)); h["name"] = "‮\u0000evil\u0007" * 40
    s = conn(); s.sendall(pkt(T_HELLO, json.dumps(h).encode()))
    t, _ = read_pkt(s)
    s.sendall(pkt(T_BYE)); s.close()
    return t == T_HELLO_ACK, "nome con caratteri di controllo/bidi: accettato e normalizzato"


def c_video_before_hello():
    s = conn(); s.sendall(pkt(T_VIDEO, b"\x00\x00\x00\x01\x65" * 10))
    return closed_within(s, 4), "VIDEO prima di HELLO"


def c_no_pin():
    s = conn(); s.sendall(pkt(T_HELLO, hello(None)))
    t, data = read_pkt(s)
    return t == T_ERROR and closed_within(s, 3), f"HELLO senza PIN → {data[:60]!r}"


def c_slowloris():
    s = conn()
    t0 = time.time()
    for b in pkt(T_HELLO, hello(A.pin))[:10]:
        try:
            s.sendall(bytes([b]))
        except OSError:
            break
        time.sleep(0.6)
        if closed_within(s, 0.05):
            break
    el = time.time() - t0
    return el <= 5.0 and closed_within(s, 2), f"header a 1 byte ogni 0,6 s: chiuso dopo {el:.1f} s (handshake max 3 s)"


def c_flood_pending():
    socks = []
    for _ in range(60):
        try:
            socks.append(conn(timeout=2))
        except OSError:
            break
    t0 = time.time()
    closed = sum(1 for s in socks if closed_within(s, 0.01))
    time.sleep(3.5)  # gli handshake pendenti scadono
    alive_after = sum(1 for s in socks if not closed_within(s, 0.05))
    for s in socks:
        s.close()
    return alive_after == 0, f"60 connessioni mute: {closed} rifiutate subito, {alive_after} ancora aperte dopo 3,5 s"


def c_oversized_video():
    s = conn(); s.sendall(pkt(T_HELLO, hello(A.pin)))
    read_pkt(s)
    s.sendall(pkt(T_VIDEO, length=8 * 1024 * 1024))
    return closed_within(s, 4), "AU video dichiarata da 8 MiB (limite 4 MiB)"


def c_corrupt_h264():
    s = conn(); s.sendall(pkt(T_HELLO, hello(A.pin)))
    read_pkt(s)
    sps_pps = b"\x00\x00\x00\x01\x67\x4d\x40\x1f\xff\xff\x00\x00\x00\x01\x68\xee\x3c\x80"
    for i in range(60):
        s.sendall(pkt(T_VIDEO, b"\x00\x00\x00\x01\x09\xf0" + sps_pps + b"\x00\x00\x01\x65" + os.urandom(2000),
                      flags=1, pts=i * 33333))
    s.sendall(pkt(T_BYE)); s.close()
    return True, "60 IDR con SPS/slice casuali: il decoder deve fallire senza crash"


def c_unknown_types():
    s = conn(); s.sendall(pkt(T_HELLO, hello(A.pin)))
    read_pkt(s)
    for _ in range(40):
        try:
            s.sendall(pkt(0x7E, b"z" * 100))
        except OSError:
            break
    return closed_within(s, 4), "40 pacchetti di tipo sconosciuto (limite 16)"


def c_hijack_wrong_pin():
    a = conn(); a.sendall(pkt(T_HELLO, hello(A.pin)))
    t, _ = read_pkt(a)
    b = conn(); b.sendall(pkt(T_HELLO, hello("000000" if A.pin != "000000" else "111111")))
    tb, data = read_pkt(b)
    time.sleep(0.5)
    a.sendall(pkt(T_PING, struct.pack(">q", 7), pts=7))
    got_pong = False
    end = time.time() + 3
    while time.time() < end:
        tt, _ = read_pkt(a)
        if tt == T_PONG:
            got_pong = True
            break
    a.sendall(pkt(T_BYE)); a.close(); b.close()
    return t == T_HELLO_ACK and tb == T_ERROR and got_pong, "PIN errato mentre una sessione è attiva: la sessione resta viva (PONG ricevuto)"


def c_hijack_unauth_flood():
    a = conn(); a.sendall(pkt(T_HELLO, hello(A.pin)))
    read_pkt(a)
    for _ in range(10):
        try:
            x = conn(timeout=2); x.sendall(b"GET / HTTP/1.1\r\n\r\n"); x.close()
        except OSError:
            pass
    a.sendall(pkt(T_PING, struct.pack(">q", 9), pts=9))
    ok = False
    end = time.time() + 3
    while time.time() < end:
        if read_pkt(a)[0] == T_PONG:
            ok = True
            break
    a.sendall(pkt(T_BYE)); a.close()
    return ok, "10 connessioni HTTP/spazzatura durante lo stream: la sessione attiva non viene interrotta"


def c_rate_limit():
    codes = []
    for i in range(7):
        s = conn(); s.sendall(pkt(T_HELLO, hello(f"{i:06d}" if f"{i:06d}" != A.pin else "999999")))
        try:
            t, data = read_pkt(s)
            codes.append(json.loads(data or b"{}").get("code") if t == T_ERROR else f"tipo{t:#x}")
        except (EOFError, OSError):
            codes.append("chiusa")
        s.close()
    return codes[-1] == "rate_limited" and codes[0] == "auth", f"7 PIN errati dallo stesso IP → {codes}"


def main():
    global A
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=7250)
    ap.add_argument("--pin", required=True)
    ap.add_argument("--json", action="store_true")
    ap.add_argument("--skip-rate-limit", action="store_true")
    A = ap.parse_args()
    ok, why = valid_session_ok()
    if not ok:
        print(json.dumps({"error": f"sessione valida impossibile prima dei test: {why}"}))
        sys.exit(1)
    case("garbage", "chiusura", c_garbage)
    case("bad_magic", "chiusura", c_bad_magic)
    case("huge_length", "chiusura", c_huge_length)
    case("hello_oversized", "chiusura", c_hello_oversized)
    case("hello_bad_json", "chiusura", c_hello_bad_json)
    case("hello_bad_values", "chiusura", c_hello_bad_values)
    case("hello_control_chars", "normalizzazione", c_hello_control_chars)
    case("video_before_hello", "chiusura", c_video_before_hello)
    case("no_pin", "errore auth", c_no_pin)
    case("slowloris", "timeout handshake", c_slowloris)
    case("flood_pending", "limite handshake", c_flood_pending)
    case("oversized_video", "chiusura", c_oversized_video)
    case("corrupt_h264", "nessun crash", c_corrupt_h264)
    case("unknown_types", "chiusura", c_unknown_types)
    case("hijack_wrong_pin", "sessione intatta", c_hijack_wrong_pin)
    case("hijack_unauth_flood", "sessione intatta", c_hijack_unauth_flood)
    if not A.skip_rate_limit:
        case("rate_limit", "blocco IP", c_rate_limit)
    fails = [r for r in results if r["result"] == "FAIL"]
    summary = {"cases": len(results), "pass": len(results) - len(fails), "fail": len(fails), "results": results}
    if A.json:
        print(json.dumps(summary))
    else:
        print(f"  totale: {summary['pass']}/{summary['cases']} PASS")
    sys.exit(1 if fails else 0)


if __name__ == "__main__":
    main()
