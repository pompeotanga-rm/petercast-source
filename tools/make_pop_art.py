#!/usr/bin/env python3
"""Genera i disegni vettoriali della grafica "Pop" (TV e telefono), versioni giorno e sera.

Disegno originale a tratto spesso: un telefono che invia l'immagine a una TV, con onde e tratti di energia.
Onde e tratti sono file separati, cosi' l'app li anima (pulsazione delle onde, vibrazione dei tratti).
Sera (drawable-night): contorni color crema invece che neri, riempimenti invariati.

Uso:  python3 tools/make_pop_art.py   (solo versione gialla: niente drawable-night)
"""
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
INK_DAY = "#FF111111"
INK_NIGHT = "#FFFFF1A6"
RED, BLUE, WHITE, YELLOW = "#FFFF453A", "#FF0A84FF", "#FFFFFFFF", "#FFFFF1A6"


def rr(x, y, w, h, r):
    x2, y2 = x + w, y + h
    return (f"M{x + r},{y} H{x2 - r} Q{x2},{y} {x2},{y + r} V{y2 - r} Q{x2},{y2} {x2 - r},{y2} "
            f"H{x + r} Q{x},{y2} {x},{y2 - r} V{y + r} Q{x},{y} {x + r},{y} Z")


# (pathData, fill o None, larghezza tratto)
ART = {
    "pop_art_base": [
        (rr(14, 52, 58, 104, 12), RED, 7),
        (rr(24, 66, 38, 66, 4), WHITE, 5),
        ("M38,144 H48", None, 5),
        ("M186,14 L204,36 M232,14 L214,36", None, 6),
        (rr(132, 36, 156, 104, 14), BLUE, 7),
        (rr(148, 50, 124, 76, 6), WHITE, 5),
        ("M200,74 L228,88 L200,102 Z", RED, 5),
        ("M170,140 L160,160 M250,140 L260,160 M150,162 H270", None, 7),
    ],
    "pop_art_wave1": [("M84,92 C94,100 94,116 84,124", None, 6)],
    "pop_art_wave2": [("M98,82 C116,96 116,120 98,134", None, 6)],
    "pop_art_wave3": [("M112,72 C138,92 138,124 112,144", None, 6)],
    "pop_art_rays": [("M120,30 L108,20 M300,30 L312,18 M302,96 H318 M300,150 L312,160 M6,40 L0,28 M4,166 L-2,174", None, 5)],
}
VIEW = (-4, 0, 324, 178)   # x, y, w, h (i tratti escono un poco dal riquadro del disegno)

NOTV = [  # telefono: "nessuna TV trovata"
    (rr(95, 40, 156, 104, 14), WHITE, 7),
    (rr(111, 54, 124, 76, 6), YELLOW, 5),
    ("M133,144 L123,166 M213,144 L223,166", None, 7),
    ("M160,78 C160,62 186,62 186,78 C186,90 173,90 173,104", RED, 0),   # placeholder sostituito sotto
    ("M70,40 L56,30 M66,90 H48 M290,40 L304,30 M294,90 H312", None, 5),
]


def vector(paths, ink, view=VIEW, dp_w=324, dp_h=178):
    vx, vy, vw, vh = view
    out = ['<?xml version="1.0" encoding="utf-8"?>',
           '<!-- Generato da tools/make_pop_art.py: non modificare a mano. -->',
           '<vector xmlns:android="http://schemas.android.com/apk/res/android"',
           f'    android:width="{dp_w}dp" android:height="{dp_h}dp"',
           f'    android:viewportWidth="{vw}" android:viewportHeight="{vh}">',
           f'    <group android:translateX="{-vx}" android:translateY="{-vy}">']
    for d, fill, w in paths:
        a = [f'android:pathData="{d}"']
        if fill:
            a.append(f'android:fillColor="{fill}"')
        if w:
            a += [f'android:strokeColor="{ink}"', f'android:strokeWidth="{w}"',
                  'android:strokeLineCap="round"', 'android:strokeLineJoin="round"']
        out.append("        <path " + " ".join(a) + " />")
    out += ["    </group>", "</vector>", ""]
    return "\n".join(out)


def write(rel, text):
    p = os.path.join(ROOT, rel)
    os.makedirs(os.path.dirname(p), exist_ok=True)
    with open(p, "w") as f:
        f.write(text)


def main():
    notv = [p for p in NOTV if p[2] != 0]
    # punto interrogativo rosso a tratto spesso (contorno nero sotto, rosso sopra)
    q = "M160,80 C160,62 188,62 188,80 C188,94 174,94 174,108 M174,124 L174,125"
    for module in ("app", "sender"):
        for night, ink in ((False, INK_DAY),):   # solo versione gialla (la serale e' stata tolta)
            d = f"{module}/src/main/res/drawable{'-night' if night else ''}"
            for name, paths in ART.items():
                write(f"{d}/{name}.xml", vector(paths, ink))
            if module == "sender":
                p = notv + [(q, None, 15)]
                txt = vector(p, ink, view=(40, 20, 290, 172), dp_w=290, dp_h=172)
                # secondo tratto rosso sopra il contorno del punto interrogativo
                txt = txt.replace("    </group>", f'        <path android:pathData="{q}" android:strokeColor="{RED}" '
                                  'android:strokeWidth="8" android:strokeLineCap="round" android:strokeLineJoin="round" />\n    </group>')
                write(f"{d}/pop_notv.xml", txt)
            # freccia disegnata a mano verso il QR (TV)
            if module == "app":
                arrow = [("M8,6 C12,32 30,46 58,48 M44,36 L58,48 L42,56", None, 5)]
                write(f"{d}/pop_arrow.xml", vector(arrow, ink, view=(0, 0, 70, 60), dp_w=70, dp_h=60))
    print("disegni Pop generati")


if __name__ == "__main__":
    main()
