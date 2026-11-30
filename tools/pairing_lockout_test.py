#!/usr/bin/env python3
"""
Test dei limiti che richiedono PIÙ indirizzi IP sorgente (non verificabili da un solo IP né via adb forward):
  --mode lockout : 5 PIN errati da ciascuno di >= 4 IP entro un minuto  -> oltre 20 errori globali:
                   attesi 'auth' fino al 20°, poi 'rate_limited' anche da un IP NUOVO con PIN giusto
                   (blocco globale 5 min) e un PIN DIVERSO sullo schermo della TV.
  --mode flood   : connessioni mute da più IP -> al massimo 16 handshake contemporanei accettati (4 per IP).

Prerequisito (Linux, rete di TEST o indirizzi liberi certi, mai IP in uso):
  sudo ip addr add 192.168.1.201/24 dev eth0   # ... ripetere per .202 .203 .204 .205
  python3 tools/pairing_lockout_test.py --host 192.168.1.50 --pin 123456 --sources 192.168.1.201,192.168.1.202,192.168.1.203,192.168.1.204,192.168.1.205
  sudo ip addr del 192.168.1.201/24 dev eth0   # ... pulizia
Exit 0 = comportamento atteso.
"""
import argparse
import json
import socket
import struct
import sys
import time

HDR = struct.Struct(">HBBqI")


def hello(pin):
    p = json.dumps({"name": "lockout-test", "proto": 1, "pin": pin,
                    "video": {"codec": "h264", "width": 1280, "height": 720, "fps": 30}, "audio": None}).encode()
    return HDR.pack(0x5043, 1, 0, 0, len(p)) + p


def attempt(host, port, src, pin):
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.settimeout(4)
    s.bind((src, 0))
    s.connect((host, port))
    s.sendall(hello(pin))
    h = s.recv(16)
    code = "chiusa"
    if len(h) == 16:
        _, t, _, _, ln = HDR.unpack(h)
        data = b""
        while len(data) < ln:
            c = s.recv(ln - len(data))
            if not c:
                break
            data += c
        code = "ok" if t == 0x81 else (json.loads(data or b"{}").get("code") if t == 0x83 else f"tipo{t:#x}")
        if t == 0x81:
            s.sendall(HDR.pack(0x5043, 5, 0, 0, 0))
    s.close()
    return code


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", required=True)
    ap.add_argument("--port", type=int, default=7250)
    ap.add_argument("--pin", required=True, help="PIN corretto attualmente sulla TV")
    ap.add_argument("--sources", required=True, help="IP sorgente locali separati da virgola (>= 5)")
    ap.add_argument("--mode", choices=["lockout", "flood"], default="lockout")
    a = ap.parse_args()
    srcs = [x.strip() for x in a.sources.split(",") if x.strip()]
    wrong = "000000" if a.pin != "000000" else "111111"

    if a.mode == "flood":
        socks, accepted = [], 0
        for src in srcs:
            for _ in range(8):
                s = socket.socket(); s.settimeout(2); s.bind((src, 0))
                try:
                    s.connect((a.host, a.port)); socks.append(s)
                except OSError:
                    pass
        time.sleep(0.5)
        for s in socks:
            s.settimeout(0.2)
            try:
                if s.recv(1) == b"":
                    continue
            except socket.timeout:
                accepted += 1
            except OSError:
                pass
        for s in socks:
            s.close()
        exp = min(16, 4 * len(srcs))
        ok = accepted <= 16 and accepted <= 4 * len(srcs)
        print(json.dumps({"mode": "flood", "connessioni": len(socks), "handshake_tenuti_aperti": accepted, "massimo_atteso": exp}))
        print("PASS" if ok else "FAIL", f"handshake contemporanei accettati: {accepted} (limite 16 totali, 4 per IP)")
        sys.exit(0 if ok else 1)

    if len(srcs) < 5:
        sys.exit("servono almeno 5 IP sorgente (4 per superare 20 errori + 1 'pulito' per verificare il blocco globale)")
    codes = []
    for src in srcs[:4]:
        for _ in range(5):
            codes.append((src, attempt(a.host, a.port, src, wrong)))
    fresh = attempt(a.host, a.port, srcs[4], a.pin)
    print(json.dumps({"errori": [c for _, c in codes], "ip_nuovo_con_pin_giusto": fresh}))
    n_auth = sum(1 for _, c in codes if c == "auth")
    ok = n_auth >= 19 and fresh == "rate_limited"
    print("PASS" if ok else "FAIL",
          f"{n_auth} 'auth' su 20 tentativi errati; IP nuovo con PIN corretto -> '{fresh}' (atteso 'rate_limited': blocco globale 5 min)")
    print("Verifica a schermo: messaggio 'Troppi tentativi ... pairing sospeso, nuovo PIN' e PIN DIVERSO da", a.pin)
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
