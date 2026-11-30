#!/usr/bin/env python3
"""Controllo statico delle risorse Android dei due moduli (app TV e sender), senza SDK.

Trova prima della CI gli errori che fanno fallire la build o l'avvio dell'app:
  - XML non ben formati (layout, drawable, values, manifest);
  - riferimenti @drawable/@color/@string/@style/@font/@layout/@dimen... a risorse inesistenti;
  - R.<tipo>.<nome> usati nel codice Kotlin ma non definiti (id compresi);
  - risorse presenti solo in una cartella qualificata (es. values-night) senza la versione di base;
  - stili con parent inesistente.

Uso: python3 tools/check_android_res.py   (esce con 1 se trova problemi)
"""
import glob
import os
import re
import sys
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ANDROID = "{http://schemas.android.com/apk/res/android}"
VALUE_TYPES = {"string": "string", "color": "color", "dimen": "dimen", "bool": "bool", "integer": "integer",
               "style": "style", "string-array": "array", "integer-array": "array", "array": "array",
               "plurals": "plurals", "declare-styleable": "styleable", "attr": "attr", "item": None}
FILE_TYPES = {"drawable", "color", "font", "layout", "mipmap", "raw", "xml", "anim", "animator", "menu"}


def check_module(mod):
    problems = []
    res = os.path.join(ROOT, mod, "src/main/res")
    defined = {}            # (tipo, nome) -> set di qualificatori
    xml_files = []
    for d in sorted(os.listdir(res)):
        full = os.path.join(res, d)
        base, _, qual = d.partition("-")
        for f in sorted(os.listdir(full)):
            p = os.path.join(full, f)
            name = f.split(".")[0]
            if base in FILE_TYPES:
                defined.setdefault((base, name), set()).add(qual)
            if f.endswith(".xml"):
                xml_files.append(p)
                try:
                    tree = ET.parse(p)
                except ET.ParseError as e:
                    problems.append(f"XML non valido: {os.path.relpath(p, ROOT)}: {e}")
                    continue
                if base == "values":
                    for el in tree.getroot():
                        t = VALUE_TYPES.get(el.tag, "?")
                        if el.tag == "item":
                            t = el.get("type")
                        if t and el.get("name"):
                            defined.setdefault((t, el.get("name")), set()).add(qual)
                for el in tree.iter():
                    for k, v in el.attrib.items():
                        if isinstance(v, str) and v.startswith("@+id/"):
                            defined.setdefault(("id", v[5:]), set()).add("")
    manifest = os.path.join(ROOT, mod, "src/main/AndroidManifest.xml")
    xml_files.append(manifest)
    try:
        ET.parse(manifest)
    except ET.ParseError as e:
        problems.append(f"XML non valido: {mod} manifest: {e}")

    def exists(t, n):
        return (t, n) in defined

    ref = re.compile(r"@(?!android:)(?:\+)?([a-z]+)/([A-Za-z0-9_.]+)")
    for p in xml_files:
        text = open(p, encoding="utf-8").read()
        for t, n in ref.findall(text):
            if t == "id" or t in ("tools",):
                continue
            nn = n.replace(".", "_") if t != "style" else n
            if not exists(t, nn) and not (t == "style" and exists("style", n)):
                problems.append(f"{os.path.relpath(p, ROOT)}: riferimento a @{t}/{n} inesistente")
        # parent degli stili
        if "/values" in p:
            for m in re.finditer(r'<style name="([^"]+)"(?: parent="([^"]*)")?', text):
                parent = m.group(2)
                if parent and not parent.startswith("@android:") and not parent.startswith("android:"):
                    pn = parent.replace("@style/", "")
                    if not exists("style", pn):
                        problems.append(f"{os.path.relpath(p, ROOT)}: stile {m.group(1)} con parent inesistente {parent}")
    # risorse solo qualificate (manca la versione base): crash fuori da quella configurazione
    for (t, n), quals in defined.items():
        if t in ("id", "attr", "styleable"):
            continue
        if "" not in quals and not all(q.startswith(("v2", "v3")) or q in ("nodpi", "xhdpi", "hdpi", "xxhdpi", "mdpi", "xxxhdpi") for q in quals):
            problems.append(f"{mod}: @{t}/{n} esiste solo in {sorted(quals)} (manca la versione di base)")
    # R.<tipo>.<nome> nel codice
    for kt in glob.glob(os.path.join(ROOT, mod, "src/main/java/**/*.kt"), recursive=True):
        code = open(kt, encoding="utf-8").read()
        for t, n in re.findall(r"(?<![A-Za-z.])R\.([a-z]+)\.([A-Za-z0-9_]+)", code):
            if not exists(t, n):
                problems.append(f"{os.path.relpath(kt, ROOT)}: R.{t}.{n} inesistente")
    return problems, len(xml_files)


def main():
    all_problems = []
    for mod in ("app", "sender"):
        p, n = check_module(mod)
        print(f"{mod}: {n} file XML controllati, {len(p)} problemi")
        all_problems += p
    for p in all_problems:
        print("  - " + p)
    sys.exit(1 if all_problems else 0)


if __name__ == "__main__":
    main()
