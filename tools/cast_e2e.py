#!/usr/bin/env python3
"""Collaudo del ricevitore Google Cast di PeterCast con pychromecast (sender reale, protobuf ufficiale).

Uso sulla Fire TV in rete:
    pip install pychromecast
    python3 tools/cast_e2e.py --discover --url http://IP_PC:8000/test.mp4
Uso con emulatore (adb forward tcp:8009 tcp:8009):
    python3 tools/cast_e2e.py --host 127.0.0.1 --url http://10.0.2.2:8000/test.mp4

Passi (PASS/FAIL, exit 0 solo se tutti PASS):
  C1 discovery mDNS _googlecast._tcp (solo con --discover)
  C2 TLS sulla porta 8009 + RECEIVER_STATUS
  C3 deviceauth → AuthError, il server resta vivo
  C4 LOAD dell'URL → stato PLAYING (decodifica reale sul dispositivo)
  C5 PAUSE / SEEK / PLAY / volume
  C6 LOAD con file:// rifiutato
  C7 STOP + chiusura app → IDLE, app non più in esecuzione
  C8 frame protobuf malformato: connessione chiusa, server ancora raggiungibile
"""
import argparse
import socket
import ssl
import sys
import threading
import time
import uuid

import pychromecast
from pychromecast.generated import cast_channel_pb2 as pb

results = []


def rec(step, ok, detail=""):
    results.append((step, ok))
    print(f"[{'PASS' if ok else 'FAIL'}] {step} {detail}".rstrip(), flush=True)


def wait_for(pred, timeout):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        try:
            if pred():
                return True
        except Exception:
            pass
        time.sleep(0.2)
    return False


def tls_socket(host, port):
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE  # certificato autofirmato per costruzione
    return ctx.wrap_socket(socket.create_connection((host, port), timeout=10))


def send_pb(s, m):
    b = m.SerializeToString()
    s.sendall(len(b).to_bytes(4, "big") + b)


def recv_pb(s):
    def exact(n):
        buf = b""
        while len(buf) < n:
            chunk = s.recv(n - len(buf))
            if not chunk:
                raise ConnectionError("chiuso")
            buf += chunk
        return buf
    n = int.from_bytes(exact(4), "big")
    m = pb.CastMessage()
    m.ParseFromString(exact(n))
    return m


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host")
    ap.add_argument("--port", type=int, default=8009)
    ap.add_argument("--discover", action="store_true", help="trova PeterCast via mDNS (rete reale)")
    ap.add_argument("--name", help="nome (fn) atteso in discovery; default: il primo con modello 'PeterCast'")
    ap.add_argument("--url", required=True, help="URL video di test raggiungibile DAL ricevitore")
    ap.add_argument("--content-type", default="video/mp4")
    ap.add_argument("--play-timeout", type=float, default=40)
    ap.add_argument("--expect-ours", action="store_true",
                    help="fallisce se a rispondere e' un Chromecast certificato (AuthResponse) invece di PeterCast")
    a = ap.parse_args()

    host, port = a.host, a.port
    if a.discover:
        found = {}
        zc = pychromecast.discovery.zeroconf.Zeroconf()
        browser = pychromecast.discovery.CastBrowser(
            pychromecast.discovery.SimpleCastListener(add_callback=lambda u, s: found.__setitem__(u, browser.devices[u])), zc)
        browser.start_discovery()
        ok = wait_for(lambda: any(("PeterCast" in (d.model_name or "")) and (not a.name or d.friendly_name == a.name)
                                  for d in found.values()), 20)
        browser.stop_discovery()
        dev = next((d for d in found.values() if "PeterCast" in (d.model_name or "")
                    and (not a.name or d.friendly_name == a.name)), None)
        rec("C1 discovery mDNS", ok and dev is not None,
            f"{dev.friendly_name} {dev.host}:{dev.port}" if dev else f"trovati: {[d.friendly_name for d in found.values()]}")
        if not dev:
            return finish()
        host, port = dev.host, dev.port
    if not host:
        ap.error("serve --host oppure --discover")

    # C3 prima di pychromecast: una sessione deviceauth non deve rompere il server.
    try:
        s = tls_socket(host, port)
        ch = pb.DeviceAuthMessage()
        ch.challenge.SetInParent()
        send_pb(s, pb.CastMessage(protocol_version=0, source_id="sender-auth", destination_id="receiver-0",
                                  namespace="urn:x-cast:com.google.cast.tp.deviceauth", payload_type=1,
                                  payload_binary=ch.SerializeToString()))
        r = recv_pb(s)
        d = pb.DeviceAuthMessage()
        d.ParseFromString(r.payload_binary)
        s.close()
        if a.expect_ours and d.HasField("response"):
            print("!! sulla porta risponde un ricevitore Cast certificato (non PeterCast): collaudo non valido", flush=True)
        rec("C3 deviceauth → AuthError", d.HasField("error") and not d.HasField("response"),
            f"ns={r.namespace} type={r.payload_type} bin={r.payload_binary.hex()} utf8={r.payload_utf8[:80]!r}")
    except Exception as e:
        rec("C3 deviceauth → AuthError", False, repr(e))

    try:
        cc = pychromecast.get_chromecast_from_host((host, port, uuid.uuid4(), "PeterCast", "PeterCast"), timeout=10)
        cc.wait(timeout=15)
        rec("C2 TLS 8009 + RECEIVER_STATUS", cc.status is not None, f"volume={cc.status.volume_level}")
    except Exception as e:
        rec("C2 TLS 8009 + RECEIVER_STATUS", False, repr(e))
        return finish()

    mc = cc.media_controller
    try:
        mc.play_media(a.url, a.content_type, title="PeterCast test")
        mc.block_until_active(timeout=15)
        ok = wait_for(lambda: mc.status.player_state == "PLAYING", a.play_timeout)
        rec("C4 LOAD → PLAYING", ok, f"stato={mc.status.player_state} idle={mc.status.idle_reason}")
    except Exception as e:
        rec("C4 LOAD → PLAYING", False, repr(e))

    try:
        mc.pause()
        p = wait_for(lambda: mc.status.player_state == "PAUSED", 10)
        mc.seek(2)
        mc.play()
        q = wait_for(lambda: mc.status.player_state == "PLAYING", 10)
        cc.set_volume(0.4)
        v = wait_for(lambda: abs((cc.status.volume_level or 0) - 0.4) < 0.01, 10)
        rec("C5 PAUSE/SEEK/PLAY/volume", p and q and v, f"pause={p} play={q} volume={v}")
    except Exception as e:
        rec("C5 PAUSE/SEEK/PLAY/volume", False, repr(e))

    failed = threading.Event()
    try:
        mc.play_media("file:///etc/hosts", "video/mp4",
                      callback_function=lambda ok, resp: failed.set() if (not ok or (resp or {}).get("type") == "LOAD_FAILED") else None)
        rec("C6 LOAD file:// rifiutato", failed.wait(10))
    except Exception as e:
        rec("C6 LOAD file:// rifiutato", False, repr(e))

    try:
        mc.stop()
        cc.quit_app()
        ok = wait_for(lambda: cc.status.app_id in (None, ""), 10)
        rec("C7 STOP + quit_app → idle", ok, f"app={cc.status.app_id}")
    except Exception as e:
        rec("C7 STOP + quit_app → idle", False, repr(e))
    finally:
        cc.disconnect(timeout=5)

    try:
        s = tls_socket(host, port)
        s.sendall((8).to_bytes(4, "big") + b"\xff" * 8)
        s.settimeout(5)
        closed = s.recv(1) == b""
        s.close()
        s2 = tls_socket(host, port)
        s2.close()
        rec("C8 protobuf malformato → chiusura, server vivo", closed)
    except Exception as e:
        rec("C8 protobuf malformato → chiusura, server vivo", False, repr(e))
    return finish()


def finish():
    bad = [s for s, ok in results if not ok]
    print(f"== Cast e2e: {len(results) - len(bad)} PASS, {len(bad)} FAIL")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
