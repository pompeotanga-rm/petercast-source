#!/usr/bin/env python3
"""
Genera gli asset grafici per la scheda Amazon Appstore (Fire TV + tablet), con le dimensioni richieste:
  store/icon-114.png               114x114  PNG trasparente (small icon)
  store/icon-512.png               512x512  PNG trasparente (large icon)
  store/firetv-app-icon-1280x720.png  1280x720 PNG senza trasparenza (App Icon Fire TV; soggetto nell'area sicura 882x448)
  store/firetv-background-1920x1080.jpg  1920x1080 JPEG (Background Image)
Disegno originale (schermo + simbolo play + onde LAN), nessun marchio di terzi.
Uso: tools/make_store_assets.py [--out store]   (richiede Pillow)
"""
import argparse
import os

from PIL import Image, ImageDraw, ImageFont

import io
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import make_icons  # noqa: E402  (icona di Peter, stessa fonte delle app)

BG = (0xFF, 0xF1, 0xA6)      # giallo chiaro della grafica Pop
INK = (0x11, 0x11, 0x11)
RED = (0xD1, 0x2A, 0x1F)
SS = 4  # supersampling per bordi puliti


BRAND = "PeterCast"


def font(size, bold=True):
    return make_icons.font(size) if bold else ImageFont.truetype("/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf", size)


def icon_image(px, rounded=True):
    """Icona di Peter (make_icons) renderizzata a px lato, eventualmente con angoli arrotondati."""
    import cairosvg
    svg = make_icons.to_svg(make_icons.layers())
    im = Image.open(io.BytesIO(cairosvg.svg2png(bytestring=svg.encode(), output_width=px, output_height=px))).convert("RGBA")
    if rounded:
        mask = Image.new("L", (px, px), 0)
        ImageDraw.Draw(mask).rounded_rectangle([0, 0, px - 1, px - 1], radius=int(px * 0.22), fill=255)
        im.putalpha(mask)
    return im


def square_icon(size, out):
    icon_image(size * SS).resize((size, size), Image.LANCZOS).save(out, optimize=True)


def pop_card(im, x, y, side, radius):
    """Icona con contorno spesso e ombra netta (stile Pop)."""
    d = ImageDraw.Draw(im)
    sh = max(6, side // 22)
    d.rounded_rectangle([x + sh, y + sh, x + side + sh, y + side + sh], radius=radius, fill=INK)
    im.paste(icon_image(side), (x, y), icon_image(side))
    d.rounded_rectangle([x, y, x + side, y + side], radius=radius, outline=INK, width=max(4, side // 40))


def app_icon(out):
    """App Icon Fire TV 1280x720: giallo pieno, icona con ombra e titolo nell'area sicura 882x448."""
    W, H = 1280, 720
    im = Image.new("RGB", (W, H), BG)
    side = 300
    pop_card(im, 230, (H - side) // 2 - 6, side, 66)
    d = ImageDraw.Draw(im)
    f = font(92)
    x = 580
    bbox = d.textbbox((x, 250), "Peter", font=f)
    d.text((x, 250), "Peter", font=f, fill=INK)
    d.text((x, 360), "Cast", font=f, fill=RED)
    bbox2 = d.textbbox((x, 360), "Cast", font=f)
    right = max(bbox[2], bbox2[2])
    assert right <= (W + 882) / 2 and bbox[1] >= (H - 448) / 2 and bbox2[3] <= (H + 448) / 2, f"titolo fuori area sicura: {bbox} {bbox2}"
    im.save(out, optimize=True)


def logo_lockup(im, right, top):
    """Icona in stile Pop con il nome accanto, allineati al bordo destro `right`."""
    side, gap = 140, 40
    d = ImageDraw.Draw(im)
    f = font(78)
    first_width = d.textlength("Peter", font=f)
    text_x = right - first_width - d.textlength("Cast", font=f)
    pop_card(im, int(text_x) - gap - side, top, side, 31)
    d.text((text_x, top + side // 2), "Peter", font=f, fill=INK, anchor="lm")
    d.text((text_x + first_width, top + side // 2), "Cast", font=f, fill=RED, anchor="lm")


def background(out):
    """Sfondo Fire TV 1920x1080: giallo chiaro, logo in alto a destra e tratti di energia ai bordi (centro libero)."""
    W, H = 1920, 1080
    im = Image.new("RGB", (W, H), BG)
    d = ImageDraw.Draw(im)
    marks = [((120, 160), (60, 110)), ((190, 90), (170, 30)), ((260, 140), (300, 80)), ((1700, 920), (1780, 970)),
             ((1760, 860), (1840, 850)), ((1640, 990), (1660, 1050)), ((140, 940), (80, 990))]
    for a, b in marks:
        d.line([a, b], fill=INK, width=12)
        for p in (a, b):
            d.ellipse([p[0] - 6, p[1] - 6, p[0] + 6, p[1] + 6], fill=INK)
    for (cx, cy, r, c) in [(1840, 520, 22, (0xFF, 0x45, 0x3A)), (80, 560, 18, (0x0A, 0x84, 0xFF))]:
        d.ellipse([cx - r, cy - r, cx + r, cy + r], fill=c, outline=INK, width=6)
    logo_lockup(im, W - 100, 80)
    im.save(out, quality=92, optimize=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="store")
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    square_icon(114, os.path.join(a.out, "icon-114.png"))
    square_icon(512, os.path.join(a.out, "icon-512.png"))
    app_icon(os.path.join(a.out, "firetv-app-icon-1280x720.png"))
    background(os.path.join(a.out, "firetv-background-1920x1080.jpg"))
    # il banner del launcher (drawable-xhdpi/banner.png) lo genera tools/make_icons.py
    for f in sorted(os.listdir(a.out)):
        p = os.path.join(a.out, f)
        if f.endswith((".png", ".jpg")):
            with Image.open(p) as im:
                print(f"{f:36} {im.size[0]}x{im.size[1]} {im.mode}")


if __name__ == "__main__":
    main()
