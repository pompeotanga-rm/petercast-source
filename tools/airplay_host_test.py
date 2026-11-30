#!/usr/bin/env python3
"""Collaudo del nucleo AirPlay di PeterCast (harness Linux airplay_host, stesso codice C dell'app).

  A1 avvio + porta TCP
  A2 mDNS: _raop._tcp e _airplay._tcp con TXT attesi (pw=true, features, pk, deviceid)
  A3 GET /info → 200 + plist binario con deviceID, features, pk, name
  A4 pair-pin-start → PIN a 4 cifre mostrato (evento display_pin)
  A5 pair-setup-pin SENZA pair-pin-start → rifiutato (patch: niente PIN implicito "0000")
  A6 pair-setup-pin dopo pair-pin-start → risposta SRP (salt + pk)
  A7 dopo 5 pair-pin-start in 60 s il 6° non mostra un PIN (limite tentativi)
  A8 richieste malformate/garbage: il server resta vivo
  A9 arresto pulito con ritiro dei servizi mDNS

Uso: python3 tools/airplay_host_test.py /percorso/airplay_host
"""
import os
import plistlib
import re
import socket
import subprocess
import sys
import tempfile
import threading
import time

results = []


def rec(step, ok, detail=""):
    results.append((step, ok))
    print(f"[{'PASS' if ok else 'FAIL'}] {step} {detail}".rstrip(), flush=True)


class Host:
    def __init__(self, binary, *args):
        self.keyfile = tempfile.mktemp(suffix=".pem")
        self.p = subprocess.Popen([binary, "--keyfile", self.keyfile, "--log", "6", *args],
                                  stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, bufsize=1)
        self.lines = []
        self.t = threading.Thread(target=self._read, daemon=True)
        self.t.start()

    def _read(self):
        for line in self.p.stdout:
            self.lines.append(line.rstrip("\n"))

    def wait(self, pattern, timeout=5.0, start=0):
        end = time.monotonic() + timeout
        rx = re.compile(pattern)
        while time.monotonic() < end:
            for i, l in enumerate(self.lines[start:], start):
                m = rx.search(l)
                if m:
                    return m, i
            time.sleep(0.05)
        return None, len(self.lines)

    def stop(self):
        self.p.terminate()
        try:
            self.p.wait(5)
        except subprocess.TimeoutExpired:
            self.p.kill()
        self.t.join(2)


def rtsp(port, method, path, body=b"", ctype=None, cseq=1, sock=None, timeout=5):
    s = sock or socket.create_connection(("127.0.0.1", port), timeout=timeout)
    hdr = f"{method} {path} RTSP/1.0\r\nCSeq: {cseq}\r\nUser-Agent: AirPlay/625.3.1\r\n"
    if ctype:
        hdr += f"Content-Type: {ctype}\r\n"
    hdr += f"Content-Length: {len(body)}\r\n\r\n"
    s.sendall(hdr.encode() + body)
    data = b""
    while b"\r\n\r\n" not in data:
        chunk = s.recv(4096)
        if not chunk:
            break
        data += chunk
    head, _, rest = data.partition(b"\r\n\r\n")
    m = re.search(rb"Content-Length: (\d+)", head, re.I)
    n = int(m.group(1)) if m else 0
    while len(rest) < n:
        chunk = s.recv(4096)
        if not chunk:
            break
        rest += chunk
    status = int(head.split(b" ", 2)[1]) if head.startswith(b"RTSP/") else -1
    return status, rest[:n], s


def pin_setup_body():
    return plistlib.dumps({"method": "pin", "user": "AA:BB:CC:DD:EE:FF"}, fmt=plistlib.FMT_BINARY)


def main():
    binary = sys.argv[1] if len(sys.argv) > 1 else "build-host/airplay_host"

    # ---- server con PIN ----
    h = Host(binary, "--name", "PeterCast-CI")
    m, _ = h.wait(r"EVT port (\d+)")
    rec("A1 avvio server AirPlay", m is not None, f"porta {m.group(1) if m else '?'}")
    if not m:
        print("\n".join(h.lines[-20:]))
        h.stop()
        return finish()
    port = int(m.group(1))

    raop = next((l for l in h.lines if " _raop._tcp " in l), "")
    air = next((l for l in h.lines if " _airplay._tcp " in l), "")
    ok = ("pw=true" in raop and "pk=" in raop and "ft=0x" in raop and "@PeterCast-CI" in raop and
          "pw=true" in air and "deviceid=02:50:43:00:00:01" in air and "features=0x" in air)
    rec("A2 mDNS _raop/_airplay con TXT attesi", ok, f"raop={'ok' if raop else 'mancante'} airplay={'ok' if air else 'mancante'}")

    try:
        st, body, s = rtsp(port, "GET", "/info")
        s.close()
        info = plistlib.loads(body) if body else {}
        ok = st == 200 and info.get("deviceID") == "02:50:43:00:00:01" and "features" in info and "pk" in info
        rec("A3 GET /info", ok, f"status={st} name={info.get('name')} keys={len(info)}")
    except Exception as e:
        rec("A3 GET /info", False, repr(e))

    # A5 prima di qualsiasi pin-start: niente PIN implicito
    try:
        st, body, s = rtsp(port, "POST", "/pair-setup-pin", pin_setup_body(), "application/x-apple-binary-plist")
        s.close()
        has_srp = False
        try:
            d = plistlib.loads(body)
            has_srp = "salt" in d and "pk" in d
        except Exception:
            pass
        rec("A5 pair-setup-pin senza PIN mostrato → rifiutato", not has_srp, f"status={st} srp={has_srp}")
    except Exception as e:
        rec("A5 pair-setup-pin senza PIN mostrato → rifiutato", True, f"connessione chiusa ({type(e).__name__})")

    # A4 + A6
    try:
        mark = len(h.lines)
        st, _, s = rtsp(port, "POST", "/pair-pin-start")
        mp, _ = h.wait(r"EVT pin (\d{4})$", 3, mark)
        rec("A4 pair-pin-start → PIN a schermo", mp is not None, f"status={st} pin={'****' if mp else 'nessuno'}")
        st, body, s = rtsp(port, "POST", "/pair-setup-pin", pin_setup_body(), "application/x-apple-binary-plist", cseq=2, sock=s)
        d = plistlib.loads(body) if body else {}
        rec("A6 pair-setup-pin dopo il PIN → SRP salt+pk", st == 200 and "salt" in d and "pk" in d,
            f"status={st} chiavi={sorted(d.keys())}")
        s.close()
    except Exception as e:
        rec("A4/A6 abbinamento con PIN", False, repr(e))

    # A7: limite (A4 ha già usato 1 tentativo; ne restano 4, poi il 6° è bloccato)
    shown = 0
    for i in range(5):
        mark = len(h.lines)
        try:
            _, _, s = rtsp(port, "POST", "/pair-pin-start", cseq=10 + i)
            s.close()
        except Exception:
            pass
        mp, _ = h.wait(r"EVT pin (\d{4})$", 1.5, mark)
        shown += 1 if mp else 0
    rec("A7 6° tentativo in 60 s bloccato", shown == 4, f"PIN mostrati negli ultimi 5 tentativi: {shown} (attesi 4)")

    # A10 abbinamento completo con un client SRP indipendente (pyatv, usato con le Apple TV reali), ripetuto:
    # copre anche i casi rari (sale/verificatore con zeri iniziali) che facevano fallire UxPlay originale.
    a10 = full_pairing_rounds(h, port, rounds=int(os.environ.get("AIRPLAY_PAIR_ROUNDS", "40")))
    if a10 is not None:
        ok_n, total, detail = a10
        rec("A10 abbinamento SRP completo con client indipendente", ok_n == total, f"{ok_n}/{total} riusciti {detail}")

    # A8 robustezza
    for junk in [b"\x00" * 64, b"GARBAGE / RTSP/1.0\r\n\r\n", b"GET /" + b"a" * 9000 + b" RTSP/1.0\r\n\r\n",
                 b"POST /pair-setup-pin RTSP/1.0\r\nContent-Length: 999999\r\n\r\nxx"]:
        try:
            s = socket.create_connection(("127.0.0.1", port), timeout=3)
            s.sendall(junk)
            try:
                s.recv(100)
            except Exception:
                pass
            s.close()
        except Exception:
            pass
    try:
        st, body, s = rtsp(port, "GET", "/info")
        s.close()
        rec("A8 input malformati: server vivo", st == 200 and h.p.poll() is None, f"status={st}")
    except Exception as e:
        rec("A8 input malformati: server vivo", False, repr(e))

    h.stop()
    ok = any("EVT service del 1" in l for l in h.lines) and any("EVT service del 2" in l for l in h.lines) \
        and any(l.startswith("EVT stopped") for l in h.lines)
    rec("A9 arresto pulito (servizi ritirati)", ok and h.p.returncode == 0, f"rc={h.p.returncode}")
    try:
        os.unlink(h.keyfile)
    except OSError:
        pass
    return finish()



def full_pairing_rounds(h, port, rounds=40):
    """pair-pin-start → PIN dal log → pair-setup-pin (SRP Apple legacy, pyatv) → prova del server → epk/authTag."""
    try:
        import binascii
        from pyatv.protocols.airplay.srp import LegacySRPAuthHandler, new_credentials
    except Exception as e:  # pragma: no cover
        print(f"[SKIP] A10 pyatv non disponibile ({e})", flush=True)
        return None
    _fix_pyatv_client()
    ok = 0
    fails = []
    for i in range(rounds):
        reset_pin_limiter(h)
        try:
            mark = len(h.lines)
            _, _, s = rtsp(port, "POST", "/pair-pin-start", cseq=100)
            mp, _ = h.wait(r"EVT pin (\d{4})$", 3, mark)
            if not mp:
                fails.append(f"#{i}: nessun PIN"); s.close(); continue
            pin = mp.group(1)
            srp = LegacySRPAuthHandler(new_credentials())
            srp.initialize()
            cid = binascii.hexlify(srp.credentials.client_id).decode().upper()
            srp.step1(cid, pin)
            st, body, s = rtsp(port, "POST", "/pair-setup-pin", plistlib.dumps({"method": "pin", "user": cid},
                               fmt=plistlib.FMT_BINARY), "application/x-apple-binary-plist", cseq=101, sock=s)
            d = plistlib.loads(body) if st == 200 and body else {}
            if "pk" not in d or "salt" not in d:
                fails.append(f"#{i}: step1 status={st}"); s.close(); continue
            pub, proof = srp.step2(d["pk"], d["salt"])
            m1 = binascii.unhexlify(proof)  # SHA-1: i client la inviano da 20 B o in un campo da 64 B
            if i % 2:
                m1 = m1.ljust(64, b"\0")
            st, body, s = rtsp(port, "POST", "/pair-setup-pin", plistlib.dumps({"pk": binascii.unhexlify(pub),
                               "proof": m1}, fmt=plistlib.FMT_BINARY),
                               "application/x-apple-binary-plist", cseq=102, sock=s)
            d2 = plistlib.loads(body) if st == 200 and body else {}
            if "proof" not in d2:
                fails.append(f"#{i}: proof rifiutata status={st} salt={len(d['salt'])}B"); s.close(); continue
            epk, tag = srp.step3()
            st, body, s = rtsp(port, "POST", "/pair-setup-pin", plistlib.dumps({"epk": epk, "authTag": tag},
                               fmt=plistlib.FMT_BINARY), "application/x-apple-binary-plist", cseq=103, sock=s)
            s.close()
            if st != 200:
                fails.append(f"#{i}: step3 status={st}"); continue
            ok += 1
        except Exception as e:
            import traceback
            fails.append(f"#{i}: {type(e).__name__} {e} @ {traceback.extract_tb(e.__traceback__)[-1].name}")
    return ok, rounds, ("; ".join(fails[:3]) if fails else "")



def _fix_pyatv_client():
    """srptools converte H(I) e H(N)^H(g) in interi e li riserializza senza zeri iniziali: quando l'hash inizia
    con 0x00 (1 volta su 256) il client calcola una M sbagliata. Server e dispositivi Apple usano digest a
    lunghezza fissa, quindi il client di test viene allineato a loro (il difetto e' del client, non del server)."""
    from pyatv.protocols.airplay.srp import AtvSRPContext
    from srptools.utils import int_to_bytes

    def proof(self, session_key, salt, server_public, client_public):
        h = self.hash
        hn = h(self._prime, as_bytes=True)
        hg = h(self._gen, as_bytes=True)
        hxor = bytes(x ^ y for x, y in zip(hn, hg))
        return h(hxor, h(self._user, as_bytes=True), int_to_bytes(salt), int_to_bytes(client_public),
                 int_to_bytes(server_public), session_key, as_bytes=True)
    AtvSRPContext.get_common_session_key_proof = proof

    # step3 di pyatv fa tmp[-1] + 1 senza riporto: con 0xFF (1 volta su 256) va in ValueError. Il server
    # (aesIV[15]++ su unsigned char) passa correttamente a 0x00: il client di test fa lo stesso.
    import binascii
    from pyatv.protocols.airplay.srp import LegacySRPAuthHandler
    from pyatv.support.chacha20 import Chacha20Cipher  # noqa: F401  (verifica che pyatv sia completo)
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    import hashlib

    def step3(self):
        key = binascii.unhexlify(self.session.key)
        aes_key = hashlib.sha512(b"Pair-Setup-AES-Key" + key).digest()[:16]
        iv = bytearray(hashlib.sha512(b"Pair-Setup-AES-IV" + key).digest()[:16])
        iv[-1] = (iv[-1] + 1) & 0xFF
        ct = AESGCM(aes_key).encrypt(bytes(iv), self._auth_public, None)
        return ct[:-16], ct[-16:]
    LegacySRPAuthHandler.step3 = step3

def reset_pin_limiter(h):
    """Il limite di 5 PIN/minuto bloccherebbe le ripetizioni: l'harness lo azzera con SIGUSR1."""
    import signal as _s
    mark = len(h.lines)
    h.p.send_signal(_s.SIGUSR1)
    h.wait(r"EVT limiter_reset", 2, mark)

def finish():
    bad = [s for s, ok in results if not ok]
    print(f"== AirPlay host: {len(results) - len(bad)} PASS, {len(bad)} FAIL", flush=True)
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
