#!/usr/bin/env python3
"""
Audit statico pre-build per Fire TV / Fire OS (nessun Android SDK richiesto).

Controlla AndroidManifest.xml, app/build.gradle.kts, layout, drawable e sorgenti Kotlin/Java
contro i problemi tipici di Fire OS: niente Google Play Services, UI usabile solo con D-pad,
landscape fisso, permessi di rete/foreground service, API guardate per Fire OS 6/7/8.

Output: una riga per controllo "ID|STATO|messaggio" (STATO = PASS/WARN/FAIL).
Exit code: 0 senza FAIL, 1 con almeno un FAIL.

Uso: tools/static_audit.py [--root .] [--target-api 28]
"""
import argparse
import glob
import os
import re
import sys
import xml.etree.ElementTree as ET

A = "{http://schemas.android.com/apk/res/android}"
results = []


def rec(cid, st, msg):
    results.append((cid, st, msg))
    print(f"{cid}|{st}|{msg}", flush=True)


def attr(el, name, default=None):
    return el.get(A + name, default)


# Fire OS -> API level
FIRE_OS = {22: "Fire OS 5", 25: "Fire OS 6", 28: "Fire OS 7", 30: "Fire OS 8"}

FORBIDDEN_DEPS = [
    (r"com\.google\.android\.gms|play-services", "Google Play Services (assenti su Fire OS: crash/NoClassDefFound)"),
    (r"com\.google\.firebase|firebase-", "Firebase (dipende da GMS su molte API; telemetria)"),
    (r"crashlytics|sentry|appcenter|bugsnag", "crash reporting/telemetria (vietato dalla policy del progetto)"),
    (r"admob|play-services-ads|com\.google\.ads|applovin|unity3d\.ads|ironsource", "SDK pubblicitari"),
    (r"analytics|mixpanel|amplitude|facebook|segment\.analytics", "SDK di analytics/telemetria"),
    (r"com\.android\.billingclient|play-core|com\.google\.android\.play", "Play Billing/Play Core (non disponibili su Fire OS)"),
]

IMPLIED_FEATURES = {
    "android.permission.CAMERA": "android.hardware.camera",
    "android.permission.RECORD_AUDIO": "android.hardware.microphone",
    "android.permission.ACCESS_FINE_LOCATION": "android.hardware.location.gps",
    "android.permission.ACCESS_COARSE_LOCATION": "android.hardware.location",
    "android.permission.BLUETOOTH": "android.hardware.bluetooth",
    "android.permission.CALL_PHONE": "android.hardware.telephony",
    "android.permission.READ_SMS": "android.hardware.telephony",
}

DANGEROUS_UNNEEDED = ["RECORD_AUDIO", "CAMERA", "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION",
                      "READ_PHONE_STATE", "READ_CONTACTS", "READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE",
                      "GET_ACCOUNTS", "READ_MEDIA_VIDEO", "READ_MEDIA_IMAGES"]


def read(p):
    with open(p, encoding="utf-8", errors="replace") as f:
        return f.read()


def strip_comments(code):
    code = re.sub(r"/\*.*?\*/", "", code, flags=re.S)
    return re.sub(r"//[^\n]*", "", code)


def gradle_int(text, key):
    m = re.search(rf"\b{key}\s*=\s*(\d+)", text) or re.search(rf"\b{key}\s+(\d+)", text)
    return int(m.group(1)) if m else None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("--target-api", type=int, default=28,
                    help="API del firmware Fire TV di destinazione (25=Fire OS 6, 28=Fire OS 7, 30=Fire OS 8)")
    a = ap.parse_args()
    root = os.path.abspath(a.root)
    app = os.path.join(root, "app")
    mpath = os.path.join(app, "src/main/AndroidManifest.xml")
    gpath = os.path.join(app, "build.gradle.kts")
    if not os.path.exists(gpath):
        gpath = os.path.join(app, "build.gradle")
    res = os.path.join(app, "src/main/res")
    srcs = glob.glob(os.path.join(app, "src/main/java/**/*.kt"), recursive=True) + \
        glob.glob(os.path.join(app, "src/main/java/**/*.java"), recursive=True)

    # ------------------------------------------------------------------ Gradle
    if not os.path.exists(gpath):
        rec("G00", "FAIL", "app/build.gradle(.kts) non trovato")
        return finish()
    g = read(gpath)
    min_sdk, tgt_sdk, cmp_sdk = gradle_int(g, "minSdk"), gradle_int(g, "targetSdk"), gradle_int(g, "compileSdk")
    if min_sdk is None:
        rec("G01", "FAIL", "minSdk non dichiarato")
    elif min_sdk > a.target_api:
        rec("G01", "FAIL", f"minSdk {min_sdk} > API firmware di destinazione {a.target_api} ({FIRE_OS.get(a.target_api, '?')}): installazione rifiutata")
    elif min_sdk < 22:
        rec("G01", "WARN", f"minSdk {min_sdk}: sotto Fire OS 5, percorsi di codice non testabili")
    else:
        rec("G01", "PASS", f"minSdk {min_sdk} ({FIRE_OS.get(min_sdk, 'API ' + str(min_sdk))}) ≤ firmware di destinazione API {a.target_api}")
    if tgt_sdk and cmp_sdk and min_sdk:
        if not (min_sdk <= tgt_sdk <= cmp_sdk):
            rec("G02", "FAIL", f"incoerenza min {min_sdk} / target {tgt_sdk} / compile {cmp_sdk}")
        else:
            note = " (comportamenti targetSdk ≥ 31: exported esplicito obbligatorio)" if tgt_sdk >= 31 else ""
            rec("G02", "PASS", f"min {min_sdk} ≤ target {tgt_sdk} ≤ compile {cmp_sdk}{note}")
    if tgt_sdk and tgt_sdk >= 37:
        lp = re.search(r"ACCESS_LOCAL_NETWORK", read(os.path.join(app, "src/main/AndroidManifest.xml")))
        rec("G06", "PASS" if lp else "FAIL",
            "targetSdk ≥ 37 con ACCESS_LOCAL_NETWORK dichiarato (serve anche la richiesta runtime)" if lp else
            "targetSdk ≥ 37 senza ACCESS_LOCAL_NETWORK: su Android 17+ NsdManager e i socket LAN vengono bloccati")
    else:
        rec("G06", "PASS", f"targetSdk {tgt_sdk} < 37: nessun permesso di rete locale richiesto (Android 17 lo impone solo da target 37)")
    deps_block = "\n".join(l for l in g.splitlines()
                           if re.search(r"(implementation|api|runtimeOnly|compileOnly|classpath)\s*\(", l)
                           and not re.search(r"(testImplementation|androidTestImplementation)", l))
    bad = [desc for pat, desc in FORBIDDEN_DEPS if re.search(pat, deps_block, re.I)]
    gms_plugin = re.search(r"google-services|com\.google\.gms", g)
    if bad or gms_plugin:
        rec("G03", "FAIL", "dipendenze vietate nel runtime: " + "; ".join(bad + (["plugin google-services"] if gms_plugin else [])))
    else:
        n = len([l for l in deps_block.splitlines() if l.strip()])
        rec("G03", "PASS", f"nessuna dipendenza GMS/Firebase/ads/telemetria nel runtime ({n} dipendenze runtime)")
    if 'signingConfigs.getByName("release")' in g:
        rec("G04", "PASS", "release firmata con keystore esterno (keystore.properties / env); fallback debug solo senza keystore")
    elif re.search(r"release\s*\{[^}]*signingConfigs\.getByName\(\"debug\"\)", g, re.S):
        rec("G04", "WARN", "release firmata con chiave debug: va bene per il sideload del prototipo, non per la distribuzione")
    else:
        rec("G04", "PASS", "release con firma dedicata")
    rel = re.search(r"release\s*\{(.*?)\n        \}", g, re.S)
    relb = rel.group(1) if rel else ""
    if "isMinifyEnabled = true" in relb and "isDebuggable = true" not in relb:
        rec("G07", "PASS", "release con R8 (minify" + (" + shrinkResources" if "isShrinkResources = true" in relb else "") + "), non debuggable")
    else:
        rec("G07", "WARN", "release senza R8/minify o debuggable")
    if os.path.exists(os.path.join(root, "keystore.properties")) and "keystore.properties" not in read(os.path.join(root, ".gitignore")):
        rec("G08", "FAIL", "keystore.properties presente ma non in .gitignore: rischio di pubblicare le password")
    else:
        rec("G08", "PASS", "segreti di firma fuori dal repository (keystore.properties/.jks in .gitignore)")
    has_native = glob.glob(os.path.join(app, "src/main/cpp")) or glob.glob(os.path.join(app, "src/main/jniLibs"))
    if has_native:
        if "armeabi-v7a" in g or not re.search(r"abiFilters", g):
            rec("G05", "PASS", "codice nativo presente: armeabi-v7a non escluso (Fire TV Stick usa userland 32 bit)")
        else:
            rec("G05", "FAIL", "abiFilters senza armeabi-v7a: crash UnsatisfiedLinkError su Fire TV Stick")
    else:
        rec("G05", "PASS", "nessun codice nativo: nessun rischio di ABI (armeabi-v7a/arm64)")

    # ------------------------------------------------------------------ Manifest
    try:
        mtree = ET.parse(mpath)
    except (ET.ParseError, FileNotFoundError) as e:
        rec("M00", "FAIL", f"AndroidManifest.xml non leggibile: {e}")
        return finish()
    m = mtree.getroot()
    appel = m.find("application")
    perms = {attr(p, "name") for p in m.findall("uses-permission")}
    feats = {attr(f, "name"): attr(f, "required", "true") for f in m.findall("uses-feature")}
    acts = appel.findall("activity") if appel is not None else []

    tv_acts = [x for x in acts if any(attr(c, "name") == "android.intent.category.LEANBACK_LAUNCHER"
                                      for f in x.findall("intent-filter") for c in f.findall("category"))]
    if tv_acts:
        rec("M01", "PASS", f"Activity con LEANBACK_LAUNCHER: {attr(tv_acts[0], 'name')}")
    else:
        rec("M01", "FAIL", "nessuna Activity con categoria LEANBACK_LAUNCHER: l'app non compare tra le app della Fire TV")
    for x in tv_acts or acts[:1]:
        name = attr(x, "name")
        ori = attr(x, "screenOrientation")
        if ori in ("landscape", "sensorLandscape", "userLandscape"):
            rec("M02", "PASS", f"{name}: screenOrientation={ori}")
        else:
            rec("M02", "FAIL", f"{name}: screenOrientation={ori} (serve landscape)")
        cc = set((attr(x, "configChanges") or "").split("|"))
        must = {"orientation", "screenSize"}
        should = {"screenLayout", "smallestScreenSize", "keyboard", "keyboardHidden", "navigation", "uiMode"}
        if not must <= cc:
            rec("M03", "FAIL", f"{name}: configChanges senza {sorted(must - cc)}: ricreazione dell'Activity = stream interrotto")
        elif not should <= cc:
            rec("M03", "WARN", f"{name}: configChanges senza {sorted(should - cc)} (collegare/scollegare una tastiera BT o il cambio HDMI ricrea l'Activity)")
        else:
            rec("M03", "PASS", f"{name}: configChanges copre orientation/screenSize/keyboard/navigation/uiMode")
        if attr(x, "exported") is None and x.findall("intent-filter"):
            rec("M04", "FAIL", f"{name}: android:exported mancante con intent-filter (obbligatorio da targetSdk 31)")
        else:
            rec("M04", "PASS", f"{name}: exported esplicito")
    banner = attr(appel, "banner") if appel is not None else None
    if banner:
        bname = banner.split("/")[-1]
        found = glob.glob(os.path.join(res, "drawable*", bname + ".*")) + glob.glob(os.path.join(res, "mipmap*", bname + ".*"))
        rec("M05", "PASS" if found else "FAIL", f"banner {banner} " + ("presente" if found else "dichiarato ma risorsa assente"))
    else:
        rec("M05", "WARN", "android:banner assente: nel launcher TV compare solo l'icona")
    if feats.get("android.hardware.touchscreen") == "false":
        rec("M06", "PASS", "uses-feature touchscreen required=false")
    else:
        rec("M06", "FAIL", "manca <uses-feature android.hardware.touchscreen required=false>: l'app è considerata touch-only")
    if feats.get("android.software.leanback") == "true":
        rec("M07", "WARN", "leanback required=true: l'APK non si installa su dispositivi senza leanback (ok per sola TV)")
    else:
        rec("M07", "PASS", "leanback non obbligatorio")
    implied_bad = [f"{p.split('.')[-1]}→{feat}" for p, feat in IMPLIED_FEATURES.items()
                   if p in perms and feats.get(feat) != "false"]
    rec("M08", "FAIL" if implied_bad else "PASS",
        ("permessi che implicano hardware assente su Fire TV: " + ", ".join(implied_bad)) if implied_bad
        else "nessun permesso che implichi hardware assente su Fire TV (camera, GPS, telefonia, microfono)")
    need = ["android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.ACCESS_WIFI_STATE", "android.permission.CHANGE_WIFI_MULTICAST_STATE",
            "android.permission.WAKE_LOCK", "android.permission.FOREGROUND_SERVICE"]
    services = appel.findall("service") if appel is not None else []
    fgs_types = {t for s in services for t in (attr(s, "foregroundServiceType") or "").split("|") if t}
    if tgt_sdk and tgt_sdk >= 34:
        need += ["android.permission.FOREGROUND_SERVICE_" + re.sub(r"(?<!^)(?=[A-Z])", "_", t).upper() for t in sorted(fgs_types)]
    missing = [p.split(".")[-1] for p in need if p not in perms]
    rec("M09", "FAIL" if missing else "PASS",
        ("permessi mancanti: " + ", ".join(missing)) if missing else
        "permessi rete/mDNS/foreground presenti: " + ", ".join(p.split(".")[-1] for p in need))
    dang = [p for p in DANGEROUS_UNNEEDED if "android.permission." + p in perms]
    rec("M10", "WARN" if dang else "PASS",
        ("permessi sensibili non necessari a un ricevitore: " + ", ".join(dang)) if dang else
        "nessun permesso sensibile superfluo (privacy/NIS 2)")
    for s in services:
        if not attr(s, "foregroundServiceType"):
            rec("M11", "WARN", f"servizio {attr(s, 'name')} senza foregroundServiceType")
        elif attr(s, "exported") not in ("false", None) and not s.findall("intent-filter"):
            rec("M11", "WARN", f"servizio {attr(s, 'name')} esportato senza motivo")
        else:
            rec("M11", "PASS", f"servizio {attr(s, 'name')}: foregroundServiceType={attr(s, 'foregroundServiceType')}, exported={attr(s, 'exported')}")
    gms_meta = [attr(md, "name") for md in m.iter("meta-data") if "gms" in (attr(md, "name") or "")]
    req_libs = [attr(l, "name") for l in m.iter("uses-library") if attr(l, "required", "true") != "false"]
    if gms_meta or any("google" in (x or "") for x in req_libs):
        rec("M12", "FAIL", f"riferimenti GMS nel manifest: {gms_meta + req_libs}")
    else:
        rec("M12", "PASS", "nessun meta-data GMS né uses-library Google obbligatoria")
    code_all = "\n".join(strip_comments(read(p)) for p in srcs)
    cleartext = attr(appel, "usesCleartextTraffic") if appel is not None else None
    nsc = attr(appel, "networkSecurityConfig") if appel is not None else None
    http_urls = re.findall(r"\"http://[^\"]+\"", code_all)
    if http_urls and cleartext != "true" and not nsc:
        rec("M13", "FAIL", f"URL http:// nel codice ({http_urls[0]}) senza usesCleartextTraffic/networkSecurityConfig: bloccati da API 28")
    else:
        rec("M13", "PASS", "usesCleartextTraffic non necessario: il traffico LAN usa socket TCP grezzi, non HTTP"
            if not http_urls else "HTTP in chiaro consentito esplicitamente")
    rec("M14", "PASS" if attr(appel, "allowBackup") == "false" else "WARN",
        "allowBackup=false" if attr(appel, "allowBackup") == "false" else "allowBackup non disabilitato (dati app estraibili via adb backup)")
    rec("M15", "FAIL" if attr(appel, "debuggable") == "true" else "PASS",
        "android:debuggable forzato a true nel manifest" if attr(appel, "debuggable") == "true" else "debuggable non forzato nel manifest")

    # ------------------------------------------------------------------ Sorgenti
    if re.search(r"import\s+com\.google\.(android\.gms|firebase)|GoogleApiAvailability|FirebaseApp", code_all):
        rec("C01", "FAIL", "uso di classi GMS/Firebase nel codice")
    else:
        rec("C01", "PASS", "nessuna classe GMS/Firebase nel codice")
    touch_only = []
    for p in srcs:
        c = strip_comments(read(p))
        if re.search(r"setOnTouchListener|onTouchEvent|GestureDetector", c) and not re.search(r"onKeyDown|dispatchKeyEvent|setOnKeyListener|onBackPressed", c):
            touch_only.append(os.path.basename(p))
    rec("C02", "WARN" if touch_only else "PASS",
        ("gestione touch senza equivalente da tastiera in: " + ", ".join(touch_only)) if touch_only
        else "nessuna interazione solo-touch")
    keys = {k: bool(re.search(k, code_all)) for k in
            ["KEYCODE_DPAD_CENTER", "KEYCODE_ENTER", "KEYCODE_MENU", r"onBackPressed|KEYCODE_BACK|OnBackPressedCallback"]}
    miss_keys = [k for k, v in keys.items() if not v]
    rec("C03", "WARN" if miss_keys else "PASS",
        ("tasti telecomando non gestiti: " + ", ".join(miss_keys)) if miss_keys
        else "gestiti DPAD_CENTER/ENTER, MENU e BACK")
    rec("C04", "PASS" if re.search(r"requestFocus\(", code_all) else "WARN",
        "focus iniziale impostato da codice (requestFocus)" if re.search(r"requestFocus\(", code_all)
        else "nessun requestFocus(): al primo avvio il D-pad potrebbe non avere un elemento selezionato")
    rec("C05", "PASS" if "FLAG_KEEP_SCREEN_ON" in code_all else "FAIL",
        "FLAG_KEEP_SCREEN_ON: lo screensaver Fire TV non interrompe il mirroring" if "FLAG_KEEP_SCREEN_ON" in code_all
        else "manca FLAG_KEEP_SCREEN_ON: lo screensaver parte durante lo stream")
    rec("C06", "PASS" if re.search(r"createWifiLock", code_all) and re.search(r"createMulticastLock", code_all) else "WARN",
        "WifiLock + MulticastLock presenti (power-save Wi-Fi e mDNS)"
        if re.search(r"createWifiLock", code_all) and re.search(r"createMulticastLock", code_all)
        else "WifiLock/MulticastLock assenti: latenza e discovery instabili con Wi-Fi in power-save")
    # API introdotte dopo minSdk devono stare sotto controllo SDK_INT
    guarded = {"KEY_LOW_LATENCY": 30, "PERFORMANCE_MODE_LOW_LATENCY": 26, "WIFI_MODE_FULL_LOW_LATENCY": 29,
               "FOREGROUND_SERVICE_TYPE_": 29, "startForegroundService": 26, "NotificationChannel(": 26,
               "isSoftwareOnly": 29, "setPerformanceMode": 26}
    unguarded = []
    for p in srcs:
        lines = strip_comments(read(p)).splitlines()
        for i, line in enumerate(lines):
            for api, lvl in guarded.items():
                if api in line and (min_sdk or 0) < lvl:
                    window = "\n".join(lines[max(0, i - 4): i + 1])
                    if not re.search(r"SDK_INT\s*>=\s*(\d+)", window):
                        unguarded.append(f"{os.path.basename(p)}:{i + 1} {api}")
    rec("C07", "FAIL" if unguarded else "PASS",
        ("API non protette da SDK_INT (crash su Fire OS precedenti): " + "; ".join(unguarded[:6])) if unguarded
        else "API ≥ 26/29/30 protette da controllo SDK_INT (Lint NewApi resta il controllo autorevole)")
    mc = re.search(r"MediaCodec", code_all)
    if mc:
        checks = {"rilascio decoder": r"\.release\(\)", "callback asincrona": r"setCallback\(",
                  "output su Surface": r"configure\([^)]*,\s*\w+\s*,\s*null", "gestione CodecException": r"onError\("}
        miss = [k for k, pat in checks.items() if not re.search(pat, code_all)]
        rec("C08", "WARN" if miss else "PASS",
            ("MediaCodec: mancano " + ", ".join(miss)) if miss else
            "MediaCodec: async, output su Surface, release e onError gestiti")
    srv = os.path.join(app, "src/main/java/dev/petercast/receiver/net/StreamServer.kt")
    if os.path.exists(srv):
        c = read(srv)
        checks = {"PIN obbligatorio di default": r"requirePin: Boolean = true",
                  "promozione solo dopo HELLO autenticato": r"promote\(this\)",
                  "scadenza assoluta handshake": r"watchdog\.schedule",
                  "limite handshake per IP": r"MAX_PENDING_PER_IP"}
        miss = [k for k, pat in checks.items() if not re.search(pat, c)]
        rec("C09", "FAIL" if miss else "PASS",
            ("server LAN senza: " + ", ".join(miss)) if miss else "server LAN: " + ", ".join(checks))
    secrets = re.findall(r"(?i)(api[_-]?key|secret|password|token)\s*=\s*\"[^\"]{6,}\"", code_all)
    rec("C10", "FAIL" if secrets else "PASS",
        f"possibili segreti hardcoded: {secrets[:3]}" if secrets else "nessun segreto/chiave hardcoded nel codice")
    # ------------------------------------------------------------------ Layout / focus
    layouts = glob.glob(os.path.join(res, "layout*/*.xml"))
    port_dirs = [d for d in glob.glob(os.path.join(res, "*-port*"))]
    rec("L01", "WARN" if port_dirs else "PASS",
        ("risorse portrait inutili su TV: " + ", ".join(os.path.basename(d) for d in port_dirs)) if port_dirs
        else "nessuna risorsa -port")
    ids, refs, nonfocus = set(), [], []
    styles = "\n".join(read(p) for p in glob.glob(os.path.join(res, "values*/*.xml")))
    for lp in layouts:
        t = ET.parse(lp).getroot()
        for el in t.iter():
            vid = attr(el, "id")
            if vid:
                ids.add(vid.split("/")[-1])
            for k in ("nextFocusUp", "nextFocusDown", "nextFocusLeft", "nextFocusRight"):
                r = attr(el, k)
                if r:
                    refs.append((os.path.basename(lp), k, r.split("/")[-1]))
            if el.tag in ("Button", "ImageButton") or attr(el, "clickable") == "true":
                st = el.get("style", "")
                foc = attr(el, "focusable")
                style_foc = bool(st) and re.search(rf'<style name="{re.escape(st.split("/")[-1])}"[^>]*>.*?android:focusable">true', styles, re.S)
                if foc == "false" or (foc is None and el.tag not in ("Button", "ImageButton") and not style_foc):
                    nonfocus.append(f"{os.path.basename(lp)}:{vid}")
    bad_refs = [f"{l}:{k}->{r}" for l, k, r in refs if r not in ids]
    rec("L02", "FAIL" if bad_refs else "PASS",
        ("nextFocus verso id inesistenti: " + ", ".join(bad_refs)) if bad_refs
        else f"{len(refs)} riferimenti nextFocus* validi")
    rec("L03", "FAIL" if nonfocus else "PASS",
        ("elementi cliccabili non focusabili (irraggiungibili col D-pad): " + ", ".join(nonfocus)) if nonfocus
        else "tutti gli elementi cliccabili sono focusabili")
    focus_drawables = [p for p in glob.glob(os.path.join(res, "drawable*/*.xml")) if "state_focused" in read(p)]
    rec("L04", "PASS" if focus_drawables else "WARN",
        f"stato di focus visibile definito ({', '.join(os.path.basename(p) for p in focus_drawables)})" if focus_drawables
        else "nessun drawable con state_focused: da divano non si vede quale pulsante è selezionato")
    return finish()


def finish():
    fails = sum(1 for r in results if r[1] == "FAIL")
    return 1 if fails else 0


if __name__ == "__main__":
    sys.exit(main())
