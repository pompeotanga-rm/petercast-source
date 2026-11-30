#!/usr/bin/env python3
"""
PeterCast sender di riferimento (macOS / Linux).

Cattura (schermo macOS via avfoundation, oppure sorgente sintetica lavfi) -> ffmpeg H.264
Annex-B (+ AAC-LC opzionale) -> protocollo PeterCast v1 su TCP.

Esempi:
  # stream sintetico 1080p60 per 10 s verso un ricevitore (Linux di test o Fire TV)
  ./petercast_sender.py --host 192.168.1.50 --pin 123456 --source test --audio test --duration 10

  # mirroring dello schermo del Mac (serve permesso "Registrazione schermo" al Terminale)
  ./petercast_sender.py --host 192.168.1.50 --source screen --screen 1 --encoder videotoolbox

  # audio di sistema del Mac: installare BlackHole e impostarlo come uscita
  ./petercast_sender.py --discover --source screen --audio "device:BlackHole 2ch"

Exit code: 0 = sessione completata, 2 = connessione/handshake fallito, 3 = errore ffmpeg,
           4 = rifiutato dal ricevitore (PIN errato/mancante, troppi tentativi, HELLO non valido).
"""
import argparse
import json
import os
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time

MAGIC = 0x5043
HDR = struct.Struct(">HBBqI")  # 16 byte
T_HELLO, T_VIDEO, T_AUDIO, T_PING, T_BYE = 0x01, 0x02, 0x03, 0x04, 0x05
T_HELLO_ACK, T_REQ_KEYFRAME, T_ERROR, T_PONG = 0x81, 0x82, 0x83, 0x84
F_KEYFRAME, F_CONFIG = 0x01, 0x02
SAMPLE_RATES = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350]


def now_us() -> int:
    return time.monotonic_ns() // 1000


def log(msg: str) -> None:
    print(f"[sender {time.strftime('%H:%M:%S')}] {msg}", file=sys.stderr, flush=True)


# ---------------------------------------------------------------- parsing elementare

def nal_types(au: bytes):
    types, i = [], 0
    while True:
        i = au.find(b"\x00\x00\x01", i)
        if i < 0 or i + 3 >= len(au):
            return types
        types.append(au[i + 3] & 0x1F)
        i += 3


class AUSplitter:
    """Divide lo stream Annex-B in access unit usando gli AUD (NAL 9) inseriti da ffmpeg."""
    PAT = b"\x00\x00\x01\x09"

    def __init__(self):
        self.buf = bytearray()

    def _find(self, start: int) -> int:
        p = self.buf.find(self.PAT, start)
        if p > 0 and self.buf[p - 1] == 0:
            p -= 1
        return p

    def feed(self, chunk: bytes):
        self.buf += chunk
        out = []
        while True:
            s = self._find(0)
            if s < 0:
                if len(self.buf) > 8 * 1024 * 1024:
                    raise RuntimeError("nessun AUD nello stream: manca -bsf h264_metadata=aud=insert?")
                return out
            n = self._find(s + 4)
            if n < 0:
                if s > 0:
                    del self.buf[:s]
                return out
            out.append(bytes(self.buf[s:n]))
            del self.buf[:n]

    def flush(self):
        rest, self.buf = bytes(self.buf), bytearray()
        return [rest] if rest else []


class ADTSParser:
    def __init__(self):
        self.buf = bytearray()

    def feed(self, chunk: bytes):
        self.buf += chunk
        out = []
        while len(self.buf) >= 7:
            if not (self.buf[0] == 0xFF and (self.buf[1] & 0xF0) == 0xF0):
                i = self.buf.find(b"\xff", 1)
                del self.buf[: (i if i > 0 else len(self.buf))]
                continue
            prot_absent = self.buf[1] & 0x01
            hlen = 7 if prot_absent else 9
            flen = ((self.buf[3] & 0x03) << 11) | (self.buf[4] << 3) | (self.buf[5] >> 5)
            if flen < hlen:
                del self.buf[:1]
                continue
            if len(self.buf) < flen:
                break
            sr_idx = (self.buf[2] >> 2) & 0x0F
            ch = ((self.buf[2] & 0x01) << 2) | (self.buf[3] >> 6)
            out.append((bytes(self.buf[hlen:flen]), SAMPLE_RATES[sr_idx], ch))
            del self.buf[:flen]
        return out


# ---------------------------------------------------------------- comandi ffmpeg

def ffmpeg_bin() -> str:
    b = shutil.which("ffmpeg")
    if not b:
        log("ffmpeg non trovato nel PATH")
        sys.exit(3)
    return b


def has_encoder(name: str) -> bool:
    try:
        out = subprocess.run([ffmpeg_bin(), "-hide_banner", "-encoders"], capture_output=True, text=True, timeout=10).stdout
        return f" {name} " in out
    except Exception:
        return False


def video_cmd(a) -> list:
    w, h, fps = a.width, a.height, a.fps
    gop = max(1, int(round(a.gop * fps)))
    cmd = [ffmpeg_bin(), "-hide_banner", "-loglevel", "error", "-nostdin"]
    if a.source == "test":
        cmd += ["-re", "-f", "lavfi", "-i", f"testsrc2=size={w}x{h}:rate={fps}"]
    else:
        cmd += ["-fflags", "nobuffer", "-f", "avfoundation", "-capture_cursor", "1",
                "-framerate", str(fps), "-i", f"{a.screen}:none"]
    vf = (f"scale={w}:{h}:force_original_aspect_ratio=decrease,"
          f"pad={w}:{h}:(ow-iw)/2:(oh-ih)/2,format=yuv420p")
    cmd += ["-vf", vf, "-an"]
    cmd += video_encoder_args(a)
    cmd += ["-flush_packets", "1", "-f", "h264", "pipe:1"]
    return cmd


def video_encoder_args(a) -> list:
    """Opzioni encoder H.264 comuni (bassa latenza, niente B-frame, AUD, SPS/PPS su ogni IDR)."""
    gop = max(1, int(round(a.gop * a.fps)))
    enc = a.encoder
    if enc == "auto":
        enc = "videotoolbox" if has_encoder("h264_videotoolbox") else "x264"
    if enc == "videotoolbox":
        out = ["-c:v", "h264_videotoolbox", "-realtime", "1", "-profile:v", "main"]
    else:
        out = ["-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
               "-profile:v", "main", "-x264-params", "repeat-headers=1"]
    br = f"{a.bitrate}M"
    return out + ["-b:v", br, "-maxrate", br, "-bufsize", f"{a.bitrate / 2}M",
                  "-g", str(gop), "-keyint_min", str(gop), "-bf", "0",
                  "-bsf:v", "dump_extra=freq=keyframe,h264_metadata=aud=insert"]


def avsync_cmd(a, audio_fd: int) -> list:
    """Un solo processo: video e audio partono dallo stesso t=0, quindi flash e beep sono allineati alla sorgente."""
    w, h, fps = a.width, a.height, a.fps
    video_src = (f"color=c=black:s={w}x{h}:r={fps},"
                 f"drawbox=x=0:y=0:w=iw:h=ih:color=white:t=fill:enable='lt(mod(t,1),0.1)'")
    audio_src = "sine=frequency=1000:sample_rate=48000,volume=volume=0:enable='gte(mod(t,1),0.1)'"
    return [ffmpeg_bin(), "-hide_banner", "-loglevel", "error", "-nostdin",
            "-re", "-f", "lavfi", "-i", video_src,
            "-re", "-f", "lavfi", "-i", audio_src,
            "-map", "0:v", "-vf", "format=yuv420p", *video_encoder_args(a),
            "-flush_packets", "1", "-f", "h264", "pipe:1",
            "-map", "1:a", "-ac", "2", "-ar", "48000", "-c:a", "aac", "-profile:a", "aac_low", "-b:a", "160k",
            "-flush_packets", "1", "-f", "adts", f"pipe:{audio_fd}"]


def audio_cmd(a) -> list:
    cmd = [ffmpeg_bin(), "-hide_banner", "-loglevel", "error", "-nostdin"]
    if a.audio == "test":
        cmd += ["-re", "-f", "lavfi", "-i", "sine=frequency=1000:sample_rate=48000"]
    else:
        dev = a.audio.split(":", 1)[1]
        cmd += ["-f", "avfoundation", "-i", f":{dev}"]
    cmd += ["-vn", "-ac", "2", "-ar", "48000", "-c:a", "aac", "-profile:a", "aac_low", "-b:a", "160k",
            "-flush_packets", "1", "-f", "adts", "pipe:1"]
    return cmd


# ---------------------------------------------------------------- discovery

def discover(timeout: float):
    """Trova un ricevitore _petercast._tcp: avahi-browse (Linux), dns-sd (macOS) o modulo zeroconf."""
    if shutil.which("avahi-browse"):
        try:
            out = subprocess.run(["avahi-browse", "-rpt", "_petercast._tcp"], capture_output=True,
                                 text=True, timeout=timeout + 5).stdout
            for line in out.splitlines():
                f = line.split(";")
                if f[0] == "=" and len(f) >= 9 and f[2] == "IPv4":
                    return f[7], int(f[8]), f[3]
        except subprocess.TimeoutExpired:
            pass
    try:
        from zeroconf import ServiceBrowser, Zeroconf  # pip install zeroconf
        found = {}

        class L:
            def add_service(self, zc, t, name):
                info = zc.get_service_info(t, name, 3000)
                if info and info.parsed_addresses():
                    found["r"] = (info.parsed_addresses()[0], info.port, name)

            def update_service(self, *a):
                pass

            def remove_service(self, *a):
                pass

        zc = Zeroconf()
        ServiceBrowser(zc, "_petercast._tcp.local.", L())
        t0 = time.time()
        while "r" not in found and time.time() - t0 < timeout:
            time.sleep(0.1)
        zc.close()
        if "r" in found:
            return found["r"]
    except ImportError:
        log("discovery: né avahi-browse né il modulo python 'zeroconf' disponibili; usa --host "
            "(su macOS: dns-sd -B _petercast._tcp per vedere il ricevitore)")
    return None


# ---------------------------------------------------------------- sessione

class Sender:
    def __init__(self, a):
        self.a = a
        self.sock = None
        self.lock = threading.Lock()
        self.stop = threading.Event()
        self.acked = threading.Event()
        self.error = None
        self.stalled = False
        self.stats = {"video_frames": 0, "keyframes": 0, "video_bytes": 0, "audio_frames": 0,
                      "keyframe_requests": 0, "rtt_ms": [], "receiver": None}
        self.procs = []
        # PTS: "count" = t0 comune + n/fps e n*1024/sr (sorgenti sintetiche a rate costante, A/V allineati
        # per costruzione, invio cadenzato in tempo reale); "arrival" = istante di arrivo (cattura live).
        self.count_mode = (a.pts_mode == "count") or (a.pts_mode == "auto" and a.source != "screen")
        self.t0 = 0
        self.vn = 0
        self.fds_to_close = []

    @staticmethod
    def pace(pts):
        d = pts - now_us()
        if d > 0:
            time.sleep(d / 1e6)

    def send(self, t, flags, pts, payload: bytes):
        if self.stalled:
            return
        data = HDR.pack(MAGIC, t, flags, pts, len(payload)) + payload
        with self.lock:
            self.sock.sendall(data)

    def reader(self):
        f = self.sock.makefile("rb")
        try:
            while not self.stop.is_set():
                h = f.read(16)
                if len(h) < 16:
                    break
                magic, t, flags, pts, ln = HDR.unpack(h)
                if magic != MAGIC:
                    log(f"magic errato dal ricevitore: {magic:#x}")
                    break
                payload = f.read(ln) if ln else b""
                if t == T_HELLO_ACK:
                    self.stats["receiver"] = json.loads(payload.decode())
                    self.acked.set()
                elif t == T_ERROR:
                    self.error = json.loads(payload.decode() or "{}")
                    log(f"ERRORE dal ricevitore: {self.error.get('code')} — {self.error.get('message')}")
                    self.acked.set()
                elif t == T_REQ_KEYFRAME:
                    self.stats["keyframe_requests"] += 1
                elif t == T_PONG and len(payload) == 8:
                    sent = struct.unpack(">q", payload)[0]
                    self.stats["rtt_ms"].append((now_us() - sent) / 1000)
        except (OSError, ValueError):
            pass
        if not self.stop.is_set():
            log("connessione chiusa dal ricevitore")
        self.stop.set()

    def pinger(self):
        while not self.stop.wait(2.0):
            try:
                self.send(T_PING, 0, now_us(), struct.pack(">q", now_us()))
            except OSError:
                self.stop.set()

    def video_loop(self, fd=None):
        if fd is None:
            p = subprocess.Popen(video_cmd(self.a), stdout=subprocess.PIPE)
            self.procs.append(p)
            fd = p.stdout.fileno()
        sp = AUSplitter()
        try:
            while not self.stop.is_set():
                chunk = os.read(fd, 1 << 16)
                if not chunk:
                    break
                for au in sp.feed(chunk):
                    types = nal_types(au)
                    flags = (F_KEYFRAME if 5 in types else 0) | (F_CONFIG if 7 in types else 0)
                    if self.count_mode:
                        pts = self.t0 + self.vn * 1_000_000 // self.a.fps
                        self.vn += 1
                        self.pace(pts)
                    else:
                        pts = now_us()
                    self.send(T_VIDEO, flags, pts, au)
                    self.stats["video_frames"] += 1
                    self.stats["video_bytes"] += len(au)
                    if flags & F_KEYFRAME:
                        self.stats["keyframes"] += 1
        except (OSError, ValueError) as e:
            if not self.stop.is_set():
                log(f"invio video interrotto: {e}")
        self.stop.set()

    def audio_loop(self, fd=None):
        if fd is None:
            p = subprocess.Popen(audio_cmd(self.a), stdout=subprocess.PIPE)
            self.procs.append(p)
            fd = p.stdout.fileno()
        ap = ADTSParser()
        base, n = None, 0
        offset = int(self.a.av_offset_ms * 1000)
        try:
            while not self.stop.is_set():
                chunk = os.read(fd, 1 << 14)
                if not chunk:
                    break
                for payload, sr, ch in ap.feed(chunk):
                    if base is None:
                        base = (self.t0 if self.count_mode else now_us()) + offset
                    pts = base + n * 1024 * 1_000_000 // sr
                    n += 1
                    if self.count_mode:
                        self.pace(pts - offset)
                    self.send(T_AUDIO, 0, pts, payload)
                    self.stats["audio_frames"] += 1
        except (OSError, ValueError):
            pass

    def run(self) -> int:
        a = self.a
        try:
            self.sock = socket.create_connection((a.host, a.port), timeout=5)
        except OSError as e:
            log(f"connessione a {a.host}:{a.port} fallita: {e}")
            return 2
        self.sock.settimeout(None)
        self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        hello = {"name": a.name, "proto": 1,
                 "video": {"codec": "h264", "width": a.width, "height": a.height, "fps": a.fps},
                 "audio": None if (a.audio == "none" and a.source != "avsync") else {"codec": "aac", "sampleRate": 48000, "channels": 2}}
        if a.pin:
            hello["pin"] = a.pin.replace(" ", "")
        threading.Thread(target=self.reader, daemon=True).start()
        t_hello = time.monotonic()
        self.send(T_HELLO, 0, now_us(), json.dumps(hello).encode())
        if not self.acked.wait(4.0):
            log("HELLO_ACK non ricevuto entro 4 s")
            self.sock.close()
            return 2
        if self.error:
            self.sock.close()
            print(json.dumps({"error": self.error}), flush=True)
            return 4
        log(f"handshake OK in {(time.monotonic() - t_hello) * 1000:.1f} ms, ricevitore={self.stats['receiver']}")

        threading.Thread(target=self.pinger, daemon=True).start()
        self.t0 = now_us()
        log(f"PTS mode: {'count (t0 comune, invio cadenzato)' if self.count_mode else 'arrival'}")
        if a.source == "avsync":
            r_fd, w_fd = os.pipe()
            p = subprocess.Popen(avsync_cmd(a, w_fd), stdout=subprocess.PIPE, pass_fds=(w_fd,))
            os.close(w_fd)
            self.procs.append(p)
            self.fds_to_close.append(r_fd)
            threads = [threading.Thread(target=self.video_loop, args=(p.stdout.fileno(),), daemon=True),
                       threading.Thread(target=self.audio_loop, args=(r_fd,), daemon=True)]
        else:
            threads = [threading.Thread(target=self.video_loop, daemon=True)]
            if a.audio != "none":
                threads.append(threading.Thread(target=self.audio_loop, daemon=True))
        for t in threads:
            t.start()

        t0 = time.monotonic()
        mode = "normal"
        while not self.stop.is_set():
            el = time.monotonic() - t0
            if a.abort_after and el >= a.abort_after:
                mode = "abort"
                break
            if a.stall_after and el >= a.stall_after and not self.stalled:
                log("STALL: smetto di inviare (socket aperto, nessun ping)")
                self.stalled = True
            if a.duration and el >= a.duration:
                break
            time.sleep(0.05)

        if mode == "abort":
            # chiusura brusca: RST immediato, niente BYE
            self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
            log("ABORT: chiusura brusca con RST")
        elif not self.stop.is_set():
            # ferma prima i thread di invio: nessun frame deve partire dopo il BYE
            self.stop.set()
            for t in threads:
                t.join(1.0)
            try:
                self.send(T_BYE, 0, now_us(), b"")
            except OSError:
                pass
        self.stop.set()
        # chiude prima le pipe: ffmpeg bloccato in write() su una pipe piena riceve EPIPE ed esce subito
        for fd in self.fds_to_close:
            try:
                os.close(fd)
            except OSError:
                pass
        for p in self.procs:
            try:
                p.stdout.close()
            except Exception:
                pass
            p.terminate()
        for p in self.procs:
            try:
                p.wait(3)
            except subprocess.TimeoutExpired:
                p.kill()
        failed = any(p.returncode not in (0, -15, 255, None) for p in self.procs)
        try:
            self.sock.close()
        except OSError:
            pass
        rtt = sorted(self.stats["rtt_ms"])
        summary = dict(self.stats)
        summary["rtt_ms"] = {"n": len(rtt), "p50": rtt[len(rtt) // 2] if rtt else None,
                             "max": rtt[-1] if rtt else None}
        summary["mode"] = mode
        print(json.dumps(summary), flush=True)
        if self.stats["video_frames"] == 0 and failed:
            log("ffmpeg non ha prodotto video (controlla encoder/permessi cattura)")
            return 3
        return 0


def main():
    ap = argparse.ArgumentParser(description="PeterCast sender di riferimento")
    ap.add_argument("--host")
    ap.add_argument("--port", type=int, default=7250)
    ap.add_argument("--discover", action="store_true", help="trova il ricevitore via mDNS")
    ap.add_argument("--name", default=socket.gethostname()[:40])
    ap.add_argument("--pin", default=os.environ.get("PETERCAST_PIN", ""), help="PIN mostrato sulla TV (o variabile PETERCAST_PIN)")
    ap.add_argument("--source", choices=["test", "screen", "avsync"], default="test",
                    help="avsync = flash bianco + beep 1 kHz ogni secondo, dallo stesso processo ffmpeg (misura lip-sync)")
    ap.add_argument("--screen", default="1", help="indice avfoundation dello schermo (ffmpeg -f avfoundation -list_devices true -i \"\")")
    ap.add_argument("--audio", default="none", help="none | test | device:<nome avfoundation>")
    ap.add_argument("--encoder", choices=["auto", "videotoolbox", "x264"], default="auto")
    ap.add_argument("--width", type=int, default=1920)
    ap.add_argument("--height", type=int, default=1080)
    ap.add_argument("--fps", type=int, default=60)
    ap.add_argument("--bitrate", type=float, default=8.0, help="Mbit/s")
    ap.add_argument("--gop", type=float, default=2.0, help="intervallo keyframe in secondi")
    ap.add_argument("--av-offset-ms", type=float, default=0.0, help="sposta i PTS audio (+ = audio più tardi)")
    ap.add_argument("--pts-mode", choices=["auto", "count", "arrival"], default="auto",
                    help="auto: count per test/avsync, arrival per screen")
    ap.add_argument("--duration", type=float, default=0.0, help="secondi (0 = infinito)")
    ap.add_argument("--abort-after", type=float, default=0.0, help="chiusura brusca (RST) dopo N s")
    ap.add_argument("--stall-after", type=float, default=0.0, help="smette di inviare dopo N s tenendo il socket aperto")
    a = ap.parse_args()
    if a.discover and not a.host:
        r = discover(5.0)
        if not r:
            log("nessun ricevitore _petercast._tcp trovato")
            sys.exit(2)
        a.host, a.port, name = r
        log(f"trovato '{name}' su {a.host}:{a.port}")
    if not a.host:
        ap.error("serve --host oppure --discover")
    sys.exit(Sender(a).run())


if __name__ == "__main__":
    main()
