#!/usr/bin/env python3
"""
Audit della release per Amazon Appstore, sugli ARTEFATTI reali (non sui sorgenti):
  APK di release  · permessi esatti, componenti esportati, debuggable/backup, firme, contenuto del dex,
                    librerie native, file estranei, nota di licenza identica a THIRD_PARTY_NOTICES.txt
  asset store     · dimensioni/formato, area sicura 882x448 dell'App Icon Fire TV
  screenshot      · 3-10 file 1920x1080 RGB (esclusi quelli con prefisso 90- = diagnostica)
  testi store     · nessun marchio di terzi, limite DRM dichiarato, nota firma Amazon, lunghezze, segnaposto [..]
Uso: release_audit.py --apk app-release.apk [--screenshots DIR] [--root .]
Exit: 0 nessun FAIL · 1 almeno un FAIL. Richiede: androguard, Pillow.
"""
import argparse
import glob
import os
import re
import sys
import zipfile

R = []



def elf_min_load_align(data):
    """Minimo p_align dei segmenti PT_LOAD di un ELF (32 o 64 bit, little endian)."""
    import struct
    if data[:4] != b"\x7fELF":
        return 0
    is64 = data[4] == 2
    if is64:
        phoff, = struct.unpack_from("<Q", data, 0x20); phentsize, phnum = struct.unpack_from("<HH", data, 0x36)
    else:
        phoff, = struct.unpack_from("<I", data, 0x1C); phentsize, phnum = struct.unpack_from("<HH", data, 0x2A)
    aligns = []
    for i in range(phnum):
        off = phoff + i * phentsize
        p_type, = struct.unpack_from("<I", data, off)
        if p_type == 1:  # PT_LOAD
            aligns.append(struct.unpack_from("<Q", data, off + 0x30)[0] if is64 else struct.unpack_from("<I", data, off + 0x1C)[0])
    return min(aligns) if aligns else 0

def rec(cid, st, msg):
    R.append((cid, st))
    print(f"  {cid:5} {st:4} {msg}", flush=True)


ALLOWED_PERMS = {
    "android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE", "android.permission.ACCESS_WIFI_STATE",
    "android.permission.CHANGE_WIFI_MULTICAST_STATE", "android.permission.WAKE_LOCK",
    "android.permission.FOREGROUND_SERVICE", "android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK",
}
TRADEMARKS = ["airplay", "chromecast", "google cast", "miracast", "apple tv", "iphone", "ipad", "macbook",
              "netflix", "disney", "prime video", "youtube", "spotify", "hbo", "dazn", "pixel"]
ALLOWED_FILE = re.compile(r"^(AndroidManifest\.xml|resources\.arsc|classes\d*\.dex|res/.*|assets/sender\.apk|assets/fonts/archivo_black\.ttf|lib/[a-z0-9_-]+/libpetercast_airplay\.so|kotlin/[a-z/]+\.kotlin_builtins|"
                          r"META-INF/(MANIFEST\.MF|[A-Z0-9_-]+\.(SF|RSA|EC|DSA)|com/android/build/gradle/app-metadata\.properties))$")


def audit_apk(apk_path, root):
    from loguru import logger
    logger.remove()
    from androguard.core.apk import APK
    from androguard.core.dex import DEX
    a = APK(apk_path)
    ns = "{http://schemas.android.com/apk/res/android}"
    perms = set(a.get_permissions())
    extra, missing = perms - ALLOWED_PERMS, ALLOWED_PERMS - perms
    if extra or missing:
        rec("P01", "FAIL", f"permessi: {len(perms)}" + (f" · in più: {sorted(extra)}" if extra else "") + (f" · mancanti: {sorted(missing)}" if missing else ""))
    else:
        rec("P01", "PASS", f"permessi: {len(perms)} = esattamente i 7 necessari")
    m = a.get_android_manifest_xml()
    exported = []
    for tag in ("activity", "activity-alias", "service", "receiver", "provider"):
        for el in m.iter(tag):
            exp = el.get(ns + "exported")
            if exp == "true" or (exp is None and el.find("intent-filter") is not None):
                exported.append(f"{tag}:{el.get(ns + 'name').split('.')[-1]}")
    rec("P02", "PASS" if exported == ["activity:MainActivity"] else "FAIL", f"componenti esportati: {exported}")
    app = m.find("application")
    dbg, bkp = app.get(ns + "debuggable"), app.get(ns + "allowBackup")
    rec("P03", "PASS" if dbg != "true" and bkp == "false" else "FAIL", f"debuggable={dbg or 'false'} allowBackup={bkp}")
    rec("P04", "PASS", f"versione {a.get_androidversion_name()} ({a.get_androidversion_code()}), minSdk {a.get_min_sdk_version()}, targetSdk {a.get_target_sdk_version()}")
    v1, v2, v3 = a.is_signed_v1(), a.is_signed_v2(), a.is_signed_v3()
    certs = a.get_certificates()
    subj = certs[0].subject.human_friendly if certs else "?"
    if not (v2 or v3):
        rec("P05", "FAIL", f"nessuna firma v2/v3 (obbligatoria su Fire OS 8+): {subj}")
    elif "Android Debug" in subj:
        rec("P05", "WARN", f"firma v1={v1} v2={v2} con certificato DEBUG ({subj})")
    elif "CI test" in subj:
        rec("P05", "WARN", f"firma v1={v1} v2={v2} con chiave di PROVA della CI ({subj}): percorso di firma verificato, non è la chiave di upload")
    else:
        rec("P05", "PASS", f"firma v1={v1} v2={v2} certificato: {subj}")
    with zipfile.ZipFile(apk_path) as z:
        names = z.namelist()
        so = [n for n in names if n.endswith(".so")]
        expected = {f"lib/{abi}/libpetercast_airplay.so" for abi in ("armeabi-v7a", "arm64-v8a", "x86", "x86_64")}
        unexpected = [n for n in so if n not in expected]
        if not so:
            rec("P06", "WARN", "nessuna libreria nativa: AirPlay disattivato in questa build (-PenableAirPlay=false)")
        elif unexpected:
            rec("P06", "FAIL", f"librerie native inattese: {unexpected}")
        else:
            missing = sorted(expected - set(so))
            bad = []
            for n in so:
                info = z.getinfo(n)
                al = elf_min_load_align(z.read(n))
                # extractNativeLibs=false: la .so deve essere non compressa e allineata a 16 KB nel file (Android 15+)
                if info.compress_type != zipfile.ZIP_STORED or al < 16384:
                    bad.append(f"{n} (compressa={info.compress_type != zipfile.ZIP_STORED}, p_align={al})")
            if bad:
                rec("P06", "FAIL", f"librerie non conformi alle pagine da 16 KB: {bad}")
            elif missing:
                rec("P06", "WARN", f"AirPlay: ABI mancanti {missing}")
            else:
                sizes = ", ".join(f"{n.split('/')[1]}={z.getinfo(n).file_size // 1024} KiB" for n in sorted(so))
                rec("P06", "PASS", f"solo libpetercast_airplay.so (4 ABI, non compressa, allineata 16 KB): {sizes}")
        odd = [n for n in names if not ALLOWED_FILE.match(n)]
        rec("P07", "WARN" if odd else "PASS", f"file inattesi nell'APK: {odd[:8]}" if odd else "nessun file estraneo (solo dex, risorse, manifest, builtins Kotlin, firma)")
        defined = []
        for n in names:
            if re.match(r"classes\d*\.dex$", n):
                defined += [c.get_name() for c in DEX(z.read(n)).get_classes()]
        def allowed(pkg):
            # nostro codice, Kotlin stdlib in chiaro, oppure package offuscati da R8 (segmenti di 1-2 lettere)
            return pkg.startswith(("dev/petercast", "kotlin", "io/nayuki")) or re.fullmatch(r"[a-z]{1,2}(/[a-z]{1,2})*", pkg)
        foreign = sorted({c[1:].rsplit("/", 1)[0] for c in defined if "/" in c and not allowed(c[1:].rsplit("/", 1)[0])})
        rec("P08", "FAIL" if foreign else "PASS",
            f"package estranei nel dex: {foreign[:8]}" if foreign else f"{len(defined)} classi: solo dev.petercast.* e classi rinominate da R8 (Kotlin stdlib)")
        if "assets/sender.apk" in names:
            rec("P10", "WARN", "APK di PeterCast Sender incluso (download via QR): per l'Amazon Appstore conviene la build "
                               "con -PembedSender=false, i revisori possono contestare un APK eseguibile dentro l'app")
        else:
            rec("P10", "PASS", "nessun APK incluso negli asset (build adatta all'Amazon Appstore)")
        notices_ref = open(os.path.join(root, "THIRD_PARTY_NOTICES.txt"), encoding="utf-8").read()
        found = None
        for n in names:
            if n.startswith("res/") and n.endswith(".txt"):
                t = z.read(n).decode("utf-8", "replace")
                if "SOFTWARE DI TERZE PARTI" in t:
                    found = (n, t)
        if not found:
            rec("P09", "FAIL", "nota di licenza non trovata nell'APK")
        else:
            same = found[1].strip() == notices_ref.strip()
            rec("P09", "PASS" if same and "Apache License" in found[1] else "FAIL",
                f"nota di licenza {found[0]}: " + ("identica a THIRD_PARTY_NOTICES.txt (kotlin-stdlib, Apache-2.0)" if same else "DIVERSA dal file del repository"))


def audit_assets(root):
    from PIL import Image
    st = os.path.join(root, "store")
    spec = {"icon-114.png": ((114, 114), "RGBA"), "icon-512.png": ((512, 512), "RGBA"),
            "firetv-app-icon-1280x720.png": ((1280, 720), "RGB"), "firetv-background-1920x1080.jpg": ((1920, 1080), "RGB")}
    for f, (size, mode) in spec.items():
        p = os.path.join(st, f)
        if not os.path.exists(p):
            rec("S01", "FAIL", f"{f} mancante")
            continue
        im = Image.open(p)
        rec("S01", "PASS" if im.size == size and im.mode == mode else "FAIL", f"{f}: {im.size[0]}x{im.size[1]} {im.mode} (atteso {size[0]}x{size[1]} {mode})")
    im = Image.open(os.path.join(st, "firetv-app-icon-1280x720.png")).convert("RGB")
    px = im.load()
    W, H = im.size
    # contenuto = pixel diversi dallo sfondo (colore dell'angolo), qualunque sia lo sfondo (chiaro o scuro)
    bg = px[0, 0]
    xs, ys = [], []
    for y in range(0, H, 2):
        for x in range(0, W, 2):
            if sum(abs(px[x, y][i] - bg[i]) for i in range(3)) > 60:
                xs.append(x); ys.append(y)
    sx0, sx1, sy0, sy1 = (W - 882) // 2, (W + 882) // 2, (H - 448) // 2, (H + 448) // 2
    ok = xs and min(xs) >= sx0 and max(xs) <= sx1 and min(ys) >= sy0 and max(ys) <= sy1
    rec("S02", "PASS" if ok else "FAIL", f"App Icon: contenuto x {min(xs)}-{max(xs)} y {min(ys)}-{max(ys)} · area sicura x {sx0}-{sx1} y {sy0}-{sy1}")


def audit_screens(d):
    from PIL import Image
    files = sorted(glob.glob(os.path.join(d, "*.png")))
    store = [f for f in files if not os.path.basename(f).startswith("90-")]
    bad = []
    for f in store:
        im = Image.open(f)
        if im.size != (1920, 1080) or im.mode != "RGB":
            bad.append(f"{os.path.basename(f)} {im.size} {im.mode}")
    rec("S03", "FAIL" if bad or not 3 <= len(store) <= 10 else "PASS",
        f"screenshot per lo store: {len(store)} ({', '.join(os.path.basename(f) for f in store)})" + (f" · non conformi: {bad}" if bad else " · tutti 1920x1080 RGB"))
    diag = [os.path.basename(f) for f in files if os.path.basename(f).startswith("90-")]
    rec("S04", "PASS", f"esclusi come diagnostica: {diag or 'nessuno'}")


def audit_listing(root):
    L = os.path.join(root, "store", "listing")
    texts = {os.path.basename(p): open(p, encoding="utf-8").read() for p in glob.glob(os.path.join(L, "*.txt"))}
    texts["PRIVACY_POLICY.md"] = open(os.path.join(root, "docs", "PRIVACY_POLICY.md"), encoding="utf-8").read()
    hits = [f"{f}:{tm}" for f, t in texts.items() for tm in TRADEMARKS if re.search(rf"\b{re.escape(tm)}\b", t, re.I)]
    rec("T01", "FAIL" if hits else "PASS", f"marchi di terzi nei testi: {hits}" if hits else "nessun marchio di terzi in scheda, note revisore e informativa")
    need_drm = ["short_it.txt", "short_en.txt", "long_it.txt", "long_en.txt"]
    miss = [f for f in need_drm if "DRM" not in texts.get(f, "")]
    rec("T02", "FAIL" if miss else "PASS", f"limite DRM/HDCP mancante in: {miss}" if miss else "limite DRM/HDCP dichiarato in descrizioni brevi e lunghe IT/EN")
    trusted = [f for f in ("long_it.txt", "long_en.txt") if not re.search(r"non è cifrato|not encrypted", texts.get(f, ""))]
    rec("T03", "FAIL" if trusted else "PASS", f"avviso stream non cifrato mancante in: {trusted}" if trusted else "avviso 'stream non cifrato / rete fidata' presente")
    firma = "firma" in texts.get("release_notes.txt", "").lower()
    rec("T04", "PASS" if firma else "FAIL", "note di rilascio: nota su firma Amazon / sideload presente" if firma else "note di rilascio senza nota sulla firma")
    lim = {"title.txt": 60, "short_it.txt": 1200, "short_en.txt": 1200, "long_it.txt": 4000, "long_en.txt": 4000, "testing_instructions.txt": 4000}
    over = [f"{f} {len(texts[f].strip())}/{n}" for f, n in lim.items() if f in texts and len(texts[f].strip()) > n]
    rec("T05", "FAIL" if over else "PASS", f"testi troppo lunghi: {over}" if over else "lunghezze entro i limiti usati (titolo 60, breve 1200, lunga 4000)")
    ph = sorted({f"{f}: {m}" for f, t in texts.items() for m in re.findall(r"\[[A-ZÀ-Ù][A-ZÀ-Ù0-9 /_-]{2,}\]", t)})
    rec("T06", "WARN" if ph else "PASS", f"segnaposto da compilare prima dell'invio: {ph}" if ph else "nessun segnaposto")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--apk")
    ap.add_argument("--screenshots")
    ap.add_argument("--root", default=".")
    a = ap.parse_args()
    print("== Audit di release (artefatti)")
    if a.apk:
        audit_apk(a.apk, a.root)
    audit_assets(a.root)
    if a.screenshots:
        audit_screens(a.screenshots)
    audit_listing(a.root)
    f = sum(1 for _, s in R if s == "FAIL"); w = sum(1 for _, s in R if s == "WARN")
    print(f"== {len(R) - f - w} PASS · {f} FAIL · {w} WARN")
    sys.exit(1 if f else 0)


if __name__ == "__main__":
    main()
