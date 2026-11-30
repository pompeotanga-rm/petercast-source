#!/usr/bin/env python3
"""
PeterCast ricevitore di riferimento per Linux: stesso protocollo e stesse regole di sessione
dell'app Fire TV (sessione singola che viene sostituita, timeout 6 s, PING/PONG,
HELLO_ACK, REQ_KEYFRAME). Serve a validare rete, handshake e stream senza la UI Android.

Per ogni sessione:
  - salva il video Annex-B in <outdir>/session-N.h264 e l'audio in session-N.aac (ADTS ricostruito)
  - misura jitter di arrivo, ritardo accumulato (lag growth), intervallo keyframe, fps, bitrate
  - aggiunge una riga JSON a <outdir>/sessions.jsonl

Uso:
  ./petercast_ref_receiver.py --port 7250 --outdir /tmp/petercast
  (mDNS: pubblicare a parte con avahi-publish-service, vedi verify_stream_pipeline.sh)
"""
import argparse
import json
import os
import signal
import socket
import struct
import sys
import threading
import time

MAGIC = 0x5043
HDR = struct.Struct(">HBBqI")
T_HELLO, T_VIDEO, T_AUDIO, T_PING, T_BYE = 0x01, 0x02, 0x03, 0x04, 0x05
T_HELLO_ACK, T_REQ_KEYFRAME, T_ERROR, T_PONG = 0x81, 0x82, 0x83, 0x84
F_KEYFRAME = 0x01
MAX_PAYLOAD = 4 * 1024 * 1024
SOCKET_TIMEOUT = 6.0
HANDSHAKE_TIMEOUT = 3.0
MAX_PENDING_TOTAL, MAX_PENDING_PER_IP = 16, 4
SAMPLE_RATES_OK = {16000, 22050, 24000, 32000, 44100, 48000}


def max_payload(t):
    """Stessi limiti per tipo dell'app (Protocol.maxPayload)."""
    return {T_HELLO: 4096, T_VIDEO: MAX_PAYLOAD, T_AUDIO: 8192, T_PING: 64, T_BYE: 0}.get(t, 1024)


class Pairing:
    """Stessa politica di PairingManager: 5 errori/min per IP, 20/min globali -> blocco 5 min + nuovo PIN."""

    def __init__(self, pin):
        self.pin = pin
        self.lock = threading.Lock()
        self.by_ip, self.glob, self.locked_until = {}, [], 0.0

    def verify(self, cand, ip):
        if not self.pin:
            return "ok"
        now = time.time()
        with self.lock:
            self.glob = [t for t in self.glob if now - t < 60]
            for k in list(self.by_ip):
                self.by_ip[k] = [t for t in self.by_ip[k] if now - t < 60]
                if not self.by_ip[k]:
                    del self.by_ip[k]
            if now < self.locked_until or len(self.by_ip.get(ip, [])) >= 5:
                return "rate_limited"
            import hmac
            if cand is not None and hmac.compare_digest(str(cand).encode(), self.pin.encode()):
                self.by_ip.pop(ip, None)
                return "ok"
            self.by_ip.setdefault(ip, []).append(now)
            self.glob.append(now)
            if len(self.glob) >= 20:
                self.locked_until = now + 300
                self.glob = []
            return "auth"
SAMPLE_RATES = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350]


def now_us():
    return time.monotonic_ns() // 1000


def log(msg):
    print(f"[receiver {time.strftime('%H:%M:%S')}] {msg}", file=sys.stderr, flush=True)


def adts_header(payload_len, sample_rate, channels):
    flen = payload_len + 7
    sr = SAMPLE_RATES.index(sample_rate)
    return bytes([
        0xFF, 0xF1,
        (1 << 6) | (sr << 2) | ((channels >> 2) & 1),
        ((channels & 3) << 6) | ((flen >> 11) & 3),
        (flen >> 3) & 0xFF,
        ((flen & 7) << 5) | 0x1F,
        0xFC,
    ])


def nal_types(au):
    types, i = [], 0
    while True:
        i = au.find(b"\x00\x00\x01", i)
        if i < 0 or i + 3 >= len(au):
            return types
        types.append(au[i + 3] & 0x1F)
        i += 3


def pct(values, p):
    if not values:
        return None
    s = sorted(values)
    return s[min(len(s) - 1, int(len(s) * p))]


class Session:
    counter = 0

    def __init__(self, server, conn, addr):
        Session.counter += 1
        self.id = Session.counter
        self.server = server
        self.conn = conn
        self.addr = addr
        self.closed = threading.Event()
        self.wlock = threading.Lock()
        self.reason = "?"
        self.hello = None
        self.started = False
        self.pending = True
        self.r = {"session": self.id, "peer": addr[0], "handshake": False, "protocol_errors": 0,
                  "video_frames": 0, "keyframes": 0, "video_bytes": 0, "audio_frames": 0,
                  "pings": 0, "non_monotonic_pts": 0, "first_au_has_sps": None,
                  "keyframe_interval_s": None, "fps": None, "mbps": None,
                  "jitter_p95_ms": None, "lag_growth_ms": None, "max_lag_ms": None,
                  "duration_s": 0.0, "end_reason": None}
        self._arrivals = []
        self._key_pts = []
        self._last_pts = None
        self._t_start = time.monotonic()
        self.vfile = open(os.path.join(server.outdir, f"session-{self.id}.h264"), "wb")
        self.vpts = open(os.path.join(server.outdir, f"session-{self.id}.vpts"), "w")
        self.afile = None
        self.apts = None

    def send(self, t, flags, pts, payload=b""):
        try:
            with self.wlock:
                self.conn.sendall(HDR.pack(MAGIC, t, flags, pts, len(payload)) + payload)
        except OSError as e:
            self.close(f"errore in scrittura: {e}")

    def request_keyframe(self):
        self.send(T_REQ_KEYFRAME, 0, 0)

    def read_exact(self, f, n):
        b = f.read(n)
        if b is None or len(b) < n:
            raise EOFError
        return b

    def end_handshake(self):
        if self.pending:
            self.pending = False
            self.server.handshake_done(self.addr[0])

    def send_error_now(self, code, msg):
        try:
            p = json.dumps({"code": code, "message": msg}).encode()
            self.conn.sendall(HDR.pack(MAGIC, T_ERROR, 0, 0, len(p)) + p)
        except OSError:
            pass

    def run(self):
        reason = "fine stream"
        # scadenza assoluta dell'handshake (il timeout del socket si azzera a ogni byte: slowloris)
        wd = threading.Timer(HANDSHAKE_TIMEOUT, lambda: self.pending and self.close(
            f"handshake non completato entro {HANDSHAKE_TIMEOUT:.0f} s (scadenza assoluta)"))
        wd.daemon = True
        wd.start()
        unknown = 0
        try:
            self.conn.settimeout(HANDSHAKE_TIMEOUT)
            self.conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            f = self.conn.makefile("rb", buffering=1 << 16)
            first = True
            while not self.closed.is_set():
                magic, t, flags, pts, ln = HDR.unpack(self.read_exact(f, 16))
                if magic != MAGIC:
                    self.r["protocol_errors"] += 1
                    raise ValueError(f"magic errato {magic:#x}")
                if ln > max_payload(t):
                    self.r["protocol_errors"] += 1
                    raise ValueError(f"payload {ln} oltre il limite per tipo {t:#x}")
                payload = self.read_exact(f, ln) if ln else b""
                if first:
                    first = False
                    if t != T_HELLO:
                        self.r["protocol_errors"] += 1
                        raise ValueError(f"atteso HELLO, ricevuto {t:#x}")
                    self.on_hello(payload)
                    self.conn.settimeout(SOCKET_TIMEOUT)
                    continue
                if (self.server.stall_after and self.id == 1 and self.started
                        and time.monotonic() - self._t_start > self.server.stall_after):
                    # come un telefono fuori portata: nessun byte letto, nessuna risposta, poi la connessione muore
                    log(f"sessione {self.id}: stallo simulato per {self.server.stall_for:.0f} s")
                    self.closed.wait(self.server.stall_for)
                    reason = "stallo simulato (rete persa)"
                    break
                if t == T_VIDEO:
                    self.on_video(flags, pts, payload)
                elif t == T_AUDIO:
                    self.on_audio(pts, payload)
                elif t == T_PING:
                    self.r["pings"] += 1
                    self.send(T_PONG, 0, pts, payload)
                elif t == T_BYE:
                    reason = "BYE dal sender"
                    break
                elif t == T_HELLO:
                    raise ValueError("HELLO duplicato")
                else:
                    self.r["protocol_errors"] += 1
                    unknown += 1
                    if unknown > 16:
                        raise ValueError("troppi pacchetti sconosciuti")
        except socket.timeout:
            reason = (f"timeout (nessun dato da {SOCKET_TIMEOUT:.0f} s)" if self.started
                      else f"handshake non completato entro {HANDSHAKE_TIMEOUT:.0f} s")
        except EOFError:
            reason = "connessione chiusa dal sender"
        except ConnectionResetError:
            reason = "reset dal sender (RST)"
        except (ValueError, json.JSONDecodeError, KeyError) as e:
            reason = f"errore protocollo: {e}"
        except OSError as e:
            reason = "chiusa localmente" if self.closed.is_set() else f"errore I/O: {e}"
        finally:
            self.end_handshake()
        self.close(reason)

    def on_hello(self, payload):
        try:
            h = json.loads(payload.decode())
            v = h["video"]
            if h.get("proto") != 1:
                raise ValueError(f"versione protocollo {h.get('proto')}")
            if v.get("codec") != "h264":
                raise ValueError("codec video non h264")
            w, hh, fps = int(v["width"]), int(v["height"]), int(v.get("fps", 60))
            if not (16 <= w <= 3840 and 16 <= hh <= 2160 and w % 2 == 0 and hh % 2 == 0 and 1 <= fps <= 120):
                raise ValueError(f"parametri video non validi {w}x{hh}@{fps}")
            a = h.get("audio")
            if a and (a.get("codec") != "aac" or a.get("sampleRate") not in SAMPLE_RATES_OK or a.get("channels") not in (1, 2)):
                raise ValueError("audio non supportato")
        except (ValueError, KeyError, TypeError, json.JSONDecodeError) as e:
            self.r["protocol_errors"] += 1
            self.send_error_now("bad_hello", str(e))
            raise ValueError(f"HELLO non valido: {e}")
        res = self.server.pairing.verify(h.get("pin"), self.addr[0])
        if res != "ok":
            self.r["auth_failure"] = res
            self.send_error_now(res, "PIN errato o mancante" if res == "auth" else "troppi tentativi")
            raise ValueError(f"autenticazione fallita: {res}")
        self.end_handshake()
        self.hello = h
        self.started = True
        self.server.promote(self)
        self.r["handshake"] = True
        self.r["hello"] = h
        if h.get("audio"):
            self.afile = open(os.path.join(self.server.outdir, f"session-{self.id}.aac"), "wb")
            self.apts = open(os.path.join(self.server.outdir, f"session-{self.id}.apts"), "w")
        ack = json.dumps({"name": self.server.name, "proto": 1}).encode()
        self.send(T_HELLO_ACK, 0, 0, ack)
        self.request_keyframe()
        log(f"[s{self.id}] HELLO da '{h.get('name')}' {h['video']['width']}x{h['video']['height']}"
            f"@{h['video'].get('fps')} audio={h.get('audio')}")

    def on_video(self, flags, pts, au):
        arr = now_us()
        self.r["video_frames"] += 1
        self.r["video_bytes"] += len(au)
        types = nal_types(au)
        if self.r["first_au_has_sps"] is None:
            self.r["first_au_has_sps"] = 7 in types and 8 in types
        if (flags & F_KEYFRAME) or 5 in types:
            self.r["keyframes"] += 1
            self._key_pts.append(pts)
        if self._last_pts is not None and pts <= self._last_pts:
            self.r["non_monotonic_pts"] += 1
        self._last_pts = pts
        self._arrivals.append((pts, arr))
        self.vfile.write(au)
        self.vpts.write(f"{pts}\n")

    def on_audio(self, pts, payload):
        self.r["audio_frames"] += 1
        if self.afile and self.hello and self.hello.get("audio"):
            a = self.hello["audio"]
            self.afile.write(adts_header(len(payload), a["sampleRate"], a["channels"]) + payload)
            self.apts.write(f"{pts}\n")

    def finalize(self):
        r = self.r
        r["duration_s"] = round(time.monotonic() - self._t_start, 3)
        if len(self._key_pts) >= 2:
            d = [(b - a) / 1e6 for a, b in zip(self._key_pts, self._key_pts[1:])]
            r["keyframe_interval_s"] = round(sum(d) / len(d), 3)
        arr = self._arrivals
        if len(arr) >= 10:
            # fps/bitrate sul regime: si esclude il primo secondo (burst di avvio dell'encoder)
            steady = [x for x in arr if x[0] >= arr[0][0] + 1_000_000]
            if len(steady) < 10:
                steady = arr
            span = (steady[-1][0] - steady[0][0]) / 1e6
            if span > 0:
                r["fps"] = round((len(steady) - 1) / span, 2)
                r["mbps"] = round(r["video_bytes"] * 8 / ((arr[-1][0] - arr[0][0]) / 1e6 or 1) / 1e6, 2)
            # lag = (arrivo - primo arrivo) - (pts - primo pts): cresce se si accumula buffer
            p0, a0 = arr[0]
            lags = [((a - a0) - (p - p0)) / 1000 for p, a in arr]
            base = min(lags)
            lags = [l - base for l in lags]
            n = max(1, len(lags) // 10)
            head = sum(lags[:n]) / n
            tail = sum(lags[-n:]) / n
            r["lag_growth_ms"] = round(tail - head, 1)
            r["max_lag_ms"] = round(max(lags), 1)
            inter = [(b[1] - a[1]) / 1000 for a, b in zip(arr, arr[1:])]
            exp = [(b[0] - a[0]) / 1000 for a, b in zip(arr, arr[1:])]
            jit = [abs(i - e) for i, e in zip(inter, exp)]
            r["jitter_p95_ms"] = round(pct(jit, 0.95), 2)

    def close(self, reason):
        if self.closed.is_set():
            return
        self.closed.set()
        self.reason = reason
        try:
            self.conn.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            self.conn.close()
        except OSError:
            pass
        self.vfile.close()
        self.vpts.close()
        if self.afile:
            self.afile.close()
            self.apts.close()
        self.r["end_reason"] = reason
        self.finalize()
        log(f"[s{self.id}] chiusa: {reason} | frame={self.r['video_frames']} key={self.r['keyframes']} "
            f"fps={self.r['fps']} lag_growth={self.r['lag_growth_ms']} ms")
        self.server.on_session_end(self)


class Server:
    def __init__(self, a):
        self.port = a.port
        self.name = a.name
        self.outdir = a.outdir
        self.max_sessions = a.max_sessions
        os.makedirs(self.outdir, exist_ok=True)
        self.current = None
        self.lock = threading.Lock()
        self.ended = 0
        self.stop = threading.Event()
        self.jsonl = os.path.join(self.outdir, "sessions.jsonl")
        self.pairing = Pairing(a.pin)
        # Simulazione di rete persa (collaudo della riconnessione): la 1a sessione smette di leggere e rispondere
        self.stall_after = getattr(a, "stall_after", 0.0)
        self.stall_for = getattr(a, "stall_for", 12.0)
        self.pending_total = 0
        self.pending_ip = {}

    def handshake_done(self, ip):
        with self.lock:
            self.pending_total -= 1
            self.pending_ip[ip] = self.pending_ip.get(ip, 1) - 1
            if self.pending_ip[ip] <= 0:
                del self.pending_ip[ip]

    def promote(self, s):
        with self.lock:
            old, self.current = self.current, s
        if old and old is not s:
            old.close(f"sostituita da {s.addr[0]}")

    def on_session_end(self, s):
        with self.lock:
            if self.current is s:
                self.current = None
            with open(self.jsonl, "a") as f:
                f.write(json.dumps(s.r) + "\n")
            self.ended += 1
            if self.max_sessions and self.ended >= self.max_sessions:
                self.stop.set()

    def serve(self):
        ls = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        ls.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        ls.bind(("0.0.0.0", self.port))
        ls.listen(32)
        ls.settimeout(0.5)
        log(f"in ascolto su TCP 0.0.0.0:{self.port} (pid {os.getpid()}), output in {self.outdir}")
        while not self.stop.is_set():
            try:
                conn, addr = ls.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            with self.lock:
                full = self.pending_total >= MAX_PENDING_TOTAL or self.pending_ip.get(addr[0], 0) >= MAX_PENDING_PER_IP
                if not full:
                    self.pending_total += 1
                    self.pending_ip[addr[0]] = self.pending_ip.get(addr[0], 0) + 1
            if full:
                log(f"troppi handshake in corso: rifiutata {addr[0]}:{addr[1]}")
                conn.close()
                continue
            log(f"connessione da {addr[0]}:{addr[1]}")
            s = Session(self, conn, addr)
            threading.Thread(target=s.run, daemon=True).start()
        ls.close()
        with self.lock:
            cur = self.current
        if cur:
            cur.close("ricevitore fermato")
        log("ricevitore fermato")


def main():
    ap = argparse.ArgumentParser(description="PeterCast ricevitore di riferimento (Linux)")
    ap.add_argument("--port", type=int, default=7250)
    ap.add_argument("--name", default=f"PeterCast-Ref-{socket.gethostname()}"[:60])
    ap.add_argument("--outdir", default="/tmp/petercast-ref")
    ap.add_argument("--max-sessions", type=int, default=0, help="esce dopo N sessioni (0 = mai)")
    ap.add_argument("--pin", default="", help="PIN richiesto ai sender (vuoto = nessun PIN)")
    ap.add_argument("--stall-after", type=float, default=0.0,
                    help="collaudo: dopo N s la prima sessione si blocca come una rete persa (0 = mai)")
    ap.add_argument("--stall-for", type=float, default=12.0, help="durata del blocco simulato (s)")
    a = ap.parse_args()
    srv = Server(a)
    signal.signal(signal.SIGTERM, lambda *_: srv.stop.set())
    signal.signal(signal.SIGINT, lambda *_: srv.stop.set())
    srv.serve()


if __name__ == "__main__":
    main()
