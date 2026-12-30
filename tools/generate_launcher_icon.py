#!/usr/bin/env python3
"""
Gera o icone do Ocarina Mobile a partir da imagem fotorrealista
recriada guardada em tools/icon-source.webp (ocarina azul-violeta
metalica com faixa dourada e emblema, repousando na grama).

Recorte quadrado centrado na ocarina (bocal e ponta inteiros, ela
preenche bem o icone) e saidas relativas a raiz do repo:
  - Adaptive icon: foreground PNG com a imagem recortada dentro da
    safe zone (60% do canvas de 108dp, para bocal e ponta nao serem
    cortados pela mascara) sobre background PNG da propria imagem
    estendida espelhando as bordas (grama continua, sem costura), em res/mipmap-*/ic_launcher_{foreground,background}.png
    (108/162/216/324/432 px), referenciados pelos XML em
    res/mipmap-anydpi-v26/; cor de fundo coerente (verde-escuro da
    grama) em res/values/ic_launcher_background.xml.
  - Legados: ic_launcher.png (quadrado, imagem cheia) e
    ic_launcher_round.png (mascara circular) em 48/72/96/144/192 px.
  - Remove .webp antigos correspondentes (conflito de recurso).
  - Previa (legado grande + adaptive mascarado + 48px) em
    <repo>/../icone-ocarina-preview.png (ou --preview CAMINHO).

Uso: python3 tools/generate_launcher_icon.py [--preview CAMINHO]
Requer apenas Pillow.
"""

import argparse
import os

from PIL import Image, ImageDraw, ImageEnhance, ImageFilter

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = os.path.join(REPO, "Android", "app", "src", "main", "res")
SOURCE = os.path.join(REPO, "tools", "icon-source.webp")

FOREGROUND_SIZES = {  # adaptive icon: 108dp em cada densidade
    "mipmap-mdpi": 108,
    "mipmap-hdpi": 162,
    "mipmap-xhdpi": 216,
    "mipmap-xxhdpi": 324,
    "mipmap-xxxhdpi": 432,
}
LEGACY_SIZES = {  # icone legado: 48dp em cada densidade
    "mipmap-mdpi": 48,
    "mipmap-hdpi": 72,
    "mipmap-xhdpi": 96,
    "mipmap-xxhdpi": 144,
    "mipmap-xxxhdpi": 192,
}

# Recorte quadrado na imagem-fonte (1616x1408): centrado na ocarina,
# que vai de x~242 (bocal) a x~1378 (ponta) e de y~150 a y~1330.
CROP_BOX = (150, 60, 1470, 1380)  # 1320x1320

# Fracao do canvas adaptive ocupada pela imagem no foreground. Com a
# ocarina ocupando ~86% da largura do recorte, 0.60 mantem bocal e
# ponta dentro do circulo visivel (~72dp) mesmo na mascara circular,
# com uma moldura fina de grama desfocada ao redor.
FOREGROUND_SCALE = 0.60
FOREGROUND_DY = 0.025  # desce um pouco: bocal/ponta sao o topo

BACKGROUND_COLOR = "#0C2412"  # verde-escuro da grama


def load_crop():
    src = Image.open(SOURCE).convert("RGB")
    return src.crop(CROP_BOX)


def make_background(crop, size):
    """Grama continua: a imagem na mesma escala/posicao do foreground,
    estendida para fora espelhando as bordas (sem costura), levemente
    desfocada e escurecida para dar profundidade."""
    inner = int(size * FOREGROUND_SCALE)
    img = crop.resize((inner, inner), Image.LANCZOS)
    flip_x = img.transpose(Image.FLIP_LEFT_RIGHT)
    flip_y = img.transpose(Image.FLIP_TOP_BOTTOM)
    flip_xy = img.transpose(Image.ROTATE_180)
    tiled = Image.new("RGB", (inner * 3, inner * 3))
    for row, tiles in enumerate(((flip_xy, flip_y, flip_xy),
                                 (flip_x, img, flip_x),
                                 (flip_xy, flip_y, flip_xy))):
        for col, tile in enumerate(tiles):
            tiled.paste(tile, (col * inner, row * inner))
    off = (size - inner) // 2
    x0 = inner - off
    y0 = inner - off - int(size * FOREGROUND_DY)
    bg = tiled.crop((x0, y0, x0 + size, y0 + size))
    bg = bg.filter(ImageFilter.GaussianBlur(radius=max(1, size * 0.008)))
    bg = ImageEnhance.Brightness(bg).enhance(0.95)
    return bg


def make_foreground(crop, size):
    """Imagem recortada na safe zone, bordas suavizadas, transparente
    ao redor (o background de grama aparece nas bordas)."""
    inner = int(size * FOREGROUND_SCALE)
    img = crop.resize((inner, inner), Image.LANCZOS).convert("RGBA")
    mask = Image.new("L", (inner, inner), 0)
    d = ImageDraw.Draw(mask)
    r = int(inner * 0.08)
    d.rounded_rectangle([0, 0, inner - 1, inner - 1], radius=r, fill=255)
    mask = mask.filter(ImageFilter.GaussianBlur(radius=max(1, inner * 0.028)))
    img.putalpha(mask)
    fg = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    off = (size - inner) // 2
    fg.alpha_composite(img, (off, off + int(size * FOREGROUND_DY)))
    return fg


def make_legacy(crop, size, round_mask=False):
    img = crop.resize((size, size), Image.LANCZOS).convert("RGBA")
    if round_mask:
        mask = Image.new("L", (size * 4, size * 4), 0)
        ImageDraw.Draw(mask).ellipse([0, 0, size * 4 - 1, size * 4 - 1],
                                     fill=255)
        img.putalpha(mask.resize((size, size), Image.LANCZOS))
    return img


def save(img, path):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    img.save(path, optimize=True)
    webp = os.path.splitext(path)[0] + ".webp"
    if os.path.exists(webp):
        os.remove(webp)


def write_xml():
    adaptive = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        "<!-- Adaptive icon do Ocarina Mobile: imagem fotorrealista\n"
        "     recriada (tools/icon-source.webp) na safe zone sobre\n"
        "     grama espelhada da propria imagem. Gerado por\n"
        "     tools/generate_launcher_icon.py; nao editar a mao. -->\n"
        '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
        '    <background android:drawable="@mipmap/ic_launcher_background"/>\n'
        '    <foreground android:drawable="@mipmap/ic_launcher_foreground"/>\n'
        "</adaptive-icon>\n"
    )
    for name in ("ic_launcher.xml", "ic_launcher_round.xml"):
        path = os.path.join(RES, "mipmap-anydpi-v26", name)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as f:
            f.write(adaptive)
    values = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        "<resources>\n"
        "    <!-- Verde-escuro da grama do fundo do icone. -->\n"
        f'    <color name="ic_launcher_background">{BACKGROUND_COLOR}</color>\n'
        "</resources>\n"
    )
    with open(os.path.join(RES, "values", "ic_launcher_background.xml"),
              "w", encoding="utf-8") as f:
        f.write(values)


def make_preview(crop, path):
    panel = 480
    pad = 24
    width = panel * 2 + 240 + pad * 4
    height = panel + pad * 2 + 28
    canvas = Image.new("RGB", (width, height), (24, 26, 24))
    d = ImageDraw.Draw(canvas)

    legacy = make_legacy(crop, panel)
    canvas.paste(legacy, (pad, pad), legacy)
    d.text((pad, pad + panel + 8), "legado (quadrado)", fill=(220, 220, 220))

    # Adaptive como o launcher mostra: composicao mascarada em circulo
    # sobre a janela visivel central (~72dp dos 108dp).
    size = 432
    comp = make_background(crop, size).convert("RGBA")
    comp.alpha_composite(make_foreground(crop, size))
    visible = int(size * 72 / 108)
    off = (size - visible) // 2
    comp = comp.crop((off, off, off + visible, off + visible))
    comp = comp.resize((panel, panel), Image.LANCZOS)
    mask = Image.new("L", (panel * 4, panel * 4), 0)
    ImageDraw.Draw(mask).ellipse([0, 0, panel * 4 - 1, panel * 4 - 1],
                                 fill=255)
    comp.putalpha(mask.resize((panel, panel), Image.LANCZOS))
    x2 = pad * 2 + panel
    canvas.paste(comp, (x2, pad), comp)
    d.text((x2, pad + panel + 8), "adaptive (mascara circular)",
           fill=(220, 220, 220))

    x3 = pad * 3 + panel * 2
    small = make_legacy(crop, 48)
    canvas.paste(small, (x3, pad), small)
    d.text((x3 + 56, pad + 18), "48px real", fill=(220, 220, 220))
    zoom = small.resize((192, 192), Image.NEAREST)
    canvas.paste(zoom, (x3, pad + 84), zoom)
    d.text((x3, pad + 84 + 200), "48px ampliado 4x", fill=(220, 220, 220))

    canvas.save(path, optimize=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--preview",
                    default=os.path.join(REPO, "..",
                                         "icone-ocarina-preview.png"))
    args = ap.parse_args()

    crop = load_crop()
    for folder, size in FOREGROUND_SIZES.items():
        save(make_background(crop, size),
             os.path.join(RES, folder, "ic_launcher_background.png"))
        save(make_foreground(crop, size),
             os.path.join(RES, folder, "ic_launcher_foreground.png"))
    for folder, size in LEGACY_SIZES.items():
        save(make_legacy(crop, size),
             os.path.join(RES, folder, "ic_launcher.png"))
        save(make_legacy(crop, size, round_mask=True),
             os.path.join(RES, folder, "ic_launcher_round.png"))
    write_xml()
    make_preview(crop, os.path.abspath(args.preview))
    print("Icone gerado a partir de", SOURCE)
    print("Previa:", os.path.abspath(args.preview))


if __name__ == "__main__":
    main()
