#!/usr/bin/env python3
"""Genera l'icona di PeterCast (vector drawable Android + SVG/PNG di anteprima) e il banner Fire TV.

Disegno originale nello stile "Pop" dell'app: Peter, un bambino sorridente, regge in alto uno schermo con il
tasto play. Contorni neri spessi, rosso e blu pieni su giallo chiaro. Ogni arto e' disegnato due volte (tratto
nero largo, poi tratto colorato piu' stretto sopra) per avere una sagoma piena con contorno continuo.

Uso:  python3 tools/make_icons.py            (scrive i file in app/ e sender/, anteprime in docs/img/)
"""
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

YELLOW = "#FFF1A6"   # sfondo (giallo chiaro della grafica Pop)
RED = "#FF453A"      # Peter
BLUE = "#0A84FF"     # schermo
BLACK = "#111111"
WHITE = "#FFFFFF"

LIMB_OUT, LIMB_IN = 10.5, 6.0
BODY_OUT, BODY_IN = 19.0, 14.5

# --- Peter (viewport 108x108) ---------------------------------------------------------------------
ARMS = [[(54, 74), (41, 64), (37, 46)], [(54, 74), (67, 64), (71, 46)]]
LEGS = [[(50, 86), (48, 100)], [(58, 86), (60, 100)]]
BODY = [(54, 72), (54, 86)]
HEAD = (54, 60, 10.0)


def poly_d(pts):
    return "M" + " L".join(f"{x:.2f},{y:.2f}" for x, y in pts)


def circle_d(cx, cy, r):
    return (f"M{cx - r:.2f},{cy:.2f} a{r:.2f},{r:.2f} 0 1,0 {2 * r:.2f},0 "
            f"a{r:.2f},{r:.2f} 0 1,0 {-2 * r:.2f},0 Z")


def rr(x, y, w, h, r):
    return (f"M{x + r},{y} H{x + w - r} Q{x + w},{y} {x + w},{y + r} V{y + h - r} Q{x + w},{y + h} {x + w - r},{y + h} "
            f"H{x + r} Q{x},{y + h} {x},{y + h - r} V{y + r} Q{x},{y} {x + r},{y} Z")


def layers(bg=True):
    """Lista di (tipo, d, fill, stroke, larghezza), dal piano piu' basso al piu' alto."""
    L = []
    if bg:
        L.append(("fill", "M0,0 H108 V108 H0 Z", YELLOW, None, 0))
    # schermo con il tasto play
    L.append(("fill", rr(26, 14, 56, 36, 6), BLUE, BLACK, 3.4))
    L.append(("fill", rr(32, 19, 44, 26, 3), WHITE, BLACK, 2.6))
    L.append(("fill", "M50,26 L60,32 L50,38 Z", RED, BLACK, 2.4))
    # sagoma: contorni neri, poi riempimento rosso
    for limb in ARMS + LEGS:
        L.append(("stroke", poly_d(limb), None, BLACK, LIMB_OUT))
    L.append(("stroke", poly_d(BODY), None, BLACK, BODY_OUT))
    L.append(("fill", circle_d(HEAD[0], HEAD[1], HEAD[2] + 2.5), BLACK, None, 0))
    for limb in ARMS + LEGS:
        L.append(("stroke", poly_d(limb), None, RED, LIMB_IN))
    L.append(("stroke", poly_d(BODY), None, RED, BODY_IN))
    # testa con contorno, occhi e sorriso
    L.append(("fill", circle_d(*HEAD), RED, BLACK, 2.6))
    L.append(("fill", circle_d(50.5, 58, 1.6), BLACK, None, 0))
    L.append(("fill", circle_d(57.5, 58, 1.6), BLACK, None, 0))
    L.append(("stroke", "M50.5,63 Q54,66 57.5,63", None, BLACK, 1.8))
    return L


def to_svg(L, size=512):
    parts = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{size}" height="{size}" viewBox="0 0 108 108">']
    for kind, d, fill, stroke, w in L:
        if kind == "stroke":
            parts.append(f'<path d="{d}" fill="none" stroke="{stroke}" stroke-width="{w}" '
                         'stroke-linecap="round" stroke-linejoin="round"/>')
        else:
            s = f' stroke="{stroke}" stroke-width="{w}" stroke-linejoin="round"' if stroke else ""
            parts.append(f'<path d="{d}" fill="{fill}"{s}/>')
    parts.append("</svg>")
    return "\n".join(parts)


def argb(c):
    return "#FF" + c[1:].upper()


def to_vector(L, dp=48):
    out = ['<?xml version="1.0" encoding="utf-8"?>',
           '<!-- Generato da tools/make_icons.py: non modificare a mano. -->',
           '<vector xmlns:android="http://schemas.android.com/apk/res/android"',
           f'    android:width="{dp}dp"', f'    android:height="{dp}dp"',
           '    android:viewportWidth="108"', '    android:viewportHeight="108">']
    for kind, d, fill, stroke, w in L:
        attrs = [f'android:pathData="{d}"']
        if kind == "stroke":
            attrs += [f'android:strokeColor="{argb(stroke)}"', f'android:strokeWidth="{w}"',
                      'android:strokeLineCap="round"', 'android:strokeLineJoin="round"']
        else:
            attrs.append(f'android:fillColor="{argb(fill)}"')
            if stroke:
                attrs += [f'android:strokeColor="{argb(stroke)}"', f'android:strokeWidth="{w}"',
                          'android:strokeLineJoin="round"']
        out.append("    <path " + "\n        ".join(attrs) + " />")
    out.append("</vector>")
    return "\n".join(out) + "\n"


def write(path, text):
    full = os.path.join(ROOT, path)
    os.makedirs(os.path.dirname(full), exist_ok=True)
    with open(full, "w") as f:
        f.write(text)
    print("scritto", path)


def font(size):
    from PIL import ImageFont
    for p in (os.path.join(ROOT, "app/src/main/assets/fonts/archivo_black.ttf"),
              "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"):
        if os.path.exists(p):
            return ImageFont.truetype(p, size)
    return ImageFont.load_default()


def banner_png(icon_svg, path, w=320, h=180):
    """Banner Fire TV (xhdpi 320x180) nello stile Pop: giallo chiaro, icona con bordo spesso, scritta PeterCast."""
    import io
    import cairosvg
    from PIL import Image, ImageDraw
    img = Image.new("RGB", (w, h), (0xFF, 0xF1, 0xA6))
    d = ImageDraw.Draw(img)
    side = 128
    x0, y0 = 20, (h - side) // 2 - 3
    d.rounded_rectangle([x0 + 6, y0 + 6, x0 + side + 6, y0 + side + 6], radius=30, fill=(0x11, 0x11, 0x11))   # ombra netta
    icon = Image.open(io.BytesIO(cairosvg.svg2png(bytestring=icon_svg.encode(), output_width=side * 2,
                                                  output_height=side * 2))).convert("RGBA").resize((side, side))
    mask = Image.new("L", (side, side), 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, side - 1, side - 1], radius=30, fill=255)
    img.paste(icon, (x0, y0), mask)
    d.rounded_rectangle([x0, y0, x0 + side, y0 + side], radius=30, outline=(0x11, 0x11, 0x11), width=4)
    f = font(32)
    d.text((168, 48), "Peter", font=f, fill=(0x11, 0x11, 0x11))
    d.text((168, 90), "Cast", font=f, fill=(0xD1, 0x2A, 0x1F))
    img.save(os.path.join(ROOT, path), optimize=True)
    print("scritto", path)


def main():
    L = layers()
    vec = to_vector(L)
    write("app/src/main/res/drawable/ic_launcher.xml", vec)
    write("sender/src/main/res/drawable/ic_sender.xml", vec)
    svg = to_svg(L)
    write("docs/img/icona-petercast.svg", svg)
    try:
        import cairosvg
        cairosvg.svg2png(bytestring=svg.encode(), write_to=os.path.join(ROOT, "docs/img/icona-petercast.png"),
                         output_width=512, output_height=512)
        print("scritto docs/img/icona-petercast.png")
        banner_png(svg, "app/src/main/res/drawable-xhdpi/banner.png")
    except ImportError:
        print("cairosvg non installato: PNG e banner non rigenerati", file=sys.stderr)


if __name__ == "__main__":
    main()
