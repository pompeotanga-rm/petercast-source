#!/usr/bin/env python3
"""
Misura l'offset audio/video dei timestamp PeterCast a partire dai dump del ricevitore di riferimento
(sessione generata con: petercast_sender.py --source avsync).

Per ogni AU video si conosce il PTS (session-N.vpts), per ogni frame AAC idem (session-N.apts).
Il flash bianco (luminanza) e il beep (RMS) vengono individuati dopo la decodifica e confrontati
sui PTS del sender: offset = PTS_beep - PTS_flash (positivo = audio in ritardo).

Criteri ITU-R BT.1359: rilevabilità +45 ms audio in anticipo / -125 ms audio in ritardo,
accettabilità +90 / -185 ms. Qui, con il segno "positivo = audio in ritardo":
  PASS  -45 ≤ offset ≤ +125 ms   ·   WARN  -90 ≤ offset ≤ +185 ms   ·   FAIL oltre.
Anche la stabilità conta: deviazione standard > 20 ms = WARN (deriva o jitter di timestamp).

Uso: avsync_analyze.py <outdir> <session-id>     -> stampa JSON, exit 0 PASS / 1 FAIL / 3 WARN
"""
import json
import os
import statistics
import subprocess
import sys


def decode(cmd):
    return subprocess.run(cmd, capture_output=True, check=True).stdout


def main():
    if len(sys.argv) != 3:
        print(__doc__)
        sys.exit(2)
    d, sid = sys.argv[1], sys.argv[2]
    base = os.path.join(d, f"session-{sid}")
    vpts = [int(x) for x in open(base + ".vpts")]
    apts = [int(x) for x in open(base + ".apts")]

    # video: 16x16 grigio per frame, senza duplicazioni/scarti di frame (passthrough)
    raw = decode(["ffmpeg", "-v", "error", "-f", "h264", "-i", base + ".h264", "-fps_mode", "passthrough",
                  "-vf", "scale=16:16,format=gray", "-f", "rawvideo", "-"])
    nframes = len(raw) // 256
    luma = [sum(raw[i * 256:(i + 1) * 256]) / 256 for i in range(nframes)]
    if abs(nframes - len(vpts)) > 2:
        print(json.dumps({"error": f"frame decodificati {nframes} != PTS {len(vpts)}"}))
        sys.exit(1)
    flashes = [vpts[i] for i in range(1, min(nframes, len(vpts))) if luma[i] > 128 >= luma[i - 1]]

    # audio: PCM mono 48 kHz, 1024 campioni per frame AAC
    pcm = decode(["ffmpeg", "-v", "error", "-i", base + ".aac", "-ac", "1", "-ar", "48000", "-f", "s16le", "-"])
    samples = memoryview(pcm).cast("h")
    peak = max((abs(v) for v in samples), default=0)
    thr = 0.3 * peak if peak > 300 else 32767  # soglia relativa: indipendente dal volume del beep
    beeps, prev_loud = [], False
    for fi in range(min(len(apts), len(samples) // 1024)):
        frame = samples[fi * 1024:(fi + 1) * 1024]
        idx = next((k for k, v in enumerate(frame) if abs(v) > thr), None)
        loud = idx is not None
        if loud and not prev_loud:
            beeps.append(apts[fi] + idx * 1_000_000 // 48000)
        prev_loud = loud and max(abs(v) for v in frame[-64:]) > thr / 4

    pairs = []
    for f in flashes:
        near = min(beeps, key=lambda b: abs(b - f), default=None)
        if near is not None and abs(near - f) < 500_000:
            pairs.append((near - f) / 1000)
    out = {"flashes": len(flashes), "beeps": len(beeps), "pairs": len(pairs)}
    if len(pairs) < 3:
        out["verdict"] = "FAIL"
        out["error"] = "meno di 3 coppie flash/beep: sorgente avsync non usata o stream troppo corto"
        print(json.dumps(out))
        sys.exit(1)
    mean = statistics.mean(pairs)
    sd = statistics.pstdev(pairs)
    out.update({"offset_ms_mean": round(mean, 1), "offset_ms_sd": round(sd, 1),
                "offset_ms_min": round(min(pairs), 1), "offset_ms_max": round(max(pairs), 1)})
    if -45 <= mean <= 125 and sd <= 20:
        out["verdict"], rc = "PASS", 0
    elif -90 <= mean <= 185:
        out["verdict"], rc = "WARN", 3
    else:
        out["verdict"], rc = "FAIL", 1
    print(json.dumps(out))
    sys.exit(rc)


if __name__ == "__main__":
    main()
