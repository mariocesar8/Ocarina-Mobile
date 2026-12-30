#!/usr/bin/env python3
"""
Gera o vídeo de fundo ORIGINAL do launcher do Ocarina Mobile:
"Uma noite em Hyrule" — 100% desenhado por código (PIL + numpy + ffmpeg).
Nenhum frame, logo, personagem ou asset de terceiros: lua procedural,
campo noturno em camadas com parallax, castelo genérico em silhueta,
vagalumes, névoa e um cavalo livre em cânter calmo.

Saída: 1280x720, 24 fps, 24 s, loop perfeito (todo movimento é periódico
no ciclo), sem áudio, H.264 yuv420p com faststart.

Uso:
    python3 tools/generate_background_video.py [saida.mp4]

Sem argumento, grava em Android/app/src/main/assets/fundo.mp4 (asset
embutido que o launcher usa quando não há fundo.mp4 na pasta raiz).
"""
import math
import subprocess
import sys
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFilter

SEED = 20261229
W, H = 1280, 720          # resolução final
S = 1.25                  # supersampling da composição (1600x900)
CW, CH = int(W * S), int(H * S)
FPS = 24
SECONDS = 24
FRAMES = FPS * SECONDS
MARGIN = 90               # margem lateral p/ parallax (em px de composição)

rng = np.random.default_rng(SEED)


def sc(v):
    return v * S


# ---------------------------------------------------------------- utilidades
def lerp(a, b, t):
    return a + (b - a) * t


def mix(c1, c2, t):
    return tuple(int(round(lerp(c1[i], c2[i], t))) for i in range(3))


def vertical_gradient(w, h, stops):
    """stops: lista de (pos 0..1, (r,g,b)). Retorna imagem RGB."""
    ys = np.linspace(0.0, 1.0, h, dtype=np.float32)
    cols = np.zeros((h, 3), dtype=np.float32)
    for (p0, c0), (p1, c1) in zip(stops, stops[1:]):
        m = (ys >= p0) & (ys <= p1)
        t = np.clip((ys[m] - p0) / max(p1 - p0, 1e-6), 0, 1)[:, None]
        cols[m] = np.array(c0, np.float32) * (1 - t) + np.array(c1, np.float32) * t
    cols[ys < stops[0][0]] = stops[0][1]
    cols[ys > stops[-1][0]] = stops[-1][1]
    img = np.repeat(cols[:, None, :], w, axis=1)
    return Image.fromarray(np.clip(img, 0, 255).astype(np.uint8), "RGB")


def ridge_points(w, base_y, amps, phase0=0.0):
    """Linha de crista suave (soma de senos) ao longo da largura w."""
    xs = np.arange(w, dtype=np.float64)
    y = np.full(w, float(base_y))
    for k, amp, ph in amps:
        y += amp * np.sin(2 * math.pi * k * xs / w + ph + phase0)
    return xs, y


def silhouette_from_ridge(w, h, base_y, amps, color, alpha=255):
    """Camada RGBA: tudo abaixo da crista preenchido com `color`."""
    img = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    xs, y = ridge_points(w, base_y, amps)
    pts = [(float(xs[i]), float(y[i])) for i in range(0, w, 4)]
    pts += [(w, h), (0, h)]
    d.polygon(pts, fill=color + (alpha,))
    return img, y


def draw_pine(d, x, base_y, height, color):
    """Pinheiro em silhueta: tronco + 3-4 saias triangulares sobrepostas."""
    w = height * 0.34
    d.rectangle([x - height * 0.02, base_y - height * 0.12,
                 x + height * 0.02, base_y], fill=color)
    tiers = 4
    for i in range(tiers):
        t = i / tiers
        tw = w * (1.0 - 0.62 * t)
        ty_top = base_y - height * (0.30 + 0.70 * t)
        ty_bot = base_y - height * (0.06 + 0.58 * t)
        d.polygon([(x - tw / 2, ty_bot), (x + tw / 2, ty_bot), (x, ty_top)],
                  fill=color)


def glow_sprite(radius, color, peak=255):
    """Sprite radial suave (RGBA) para vagalumes/janelas/halo."""
    size = radius * 2 + 1
    yy, xx = np.mgrid[0:size, 0:size].astype(np.float32)
    dist = np.sqrt((xx - radius) ** 2 + (yy - radius) ** 2) / radius
    a = np.clip(1.0 - dist, 0, 1) ** 2.2 * peak
    arr = np.zeros((size, size, 4), np.uint8)
    arr[..., 0], arr[..., 1], arr[..., 2] = color
    arr[..., 3] = a.astype(np.uint8)
    return Image.fromarray(arr, "RGBA")


# ---------------------------------------------------------------- lua
def make_moon(radius):
    """Lua realista procedural: iluminação esférica, mares difusos,
    crateras com sombra/realce e textura fina. Retorna RGBA 2r x 2r."""
    r = radius
    size = r * 2
    yy, xx = np.mgrid[0:size, 0:size].astype(np.float64)
    nx = (xx - r) / r
    ny = (yy - r) / r
    d2 = nx ** 2 + ny ** 2
    inside = d2 <= 1.0
    nz = np.sqrt(np.clip(1.0 - d2, 0, 1))
    # luz vindo do alto-esquerda
    lx, ly, lz = -0.45, -0.55, 0.70
    ln = math.sqrt(lx * lx + ly * ly + lz * lz)
    lambert = np.clip((nx * lx + ny * ly + nz * lz) / ln, 0, 1)
    bright = 0.44 + 0.66 * lambert ** 1.2

    # mares lunares: manchas escuras suaves (gaussianas somadas)
    maria = np.zeros((size, size))
    maria_spots = [(-0.30, -0.28, 0.42, 0.30), (0.05, -0.42, 0.34, 0.26),
                   (0.38, -0.10, 0.30, 0.24), (-0.12, 0.05, 0.46, 0.30),
                   (0.30, 0.28, 0.28, 0.20), (-0.45, 0.30, 0.26, 0.18),
                   (0.02, 0.48, 0.30, 0.16), (-0.55, -0.05, 0.22, 0.16)]
    for cx, cy, sig, depth in maria_spots:
        maria += depth * np.exp(-(((nx - cx) ** 2 + (ny - cy) ** 2)
                                  / (2 * sig ** 2)))
    maria = np.clip(maria, 0, 0.52)

    # textura fina: ruído suavizado em duas escalas
    def smooth_noise(cells, amp):
        small = rng.random((cells, cells)).astype(np.float32)
        im = Image.fromarray((small * 255).astype(np.uint8)).resize(
            (size, size), Image.BICUBIC).filter(ImageFilter.GaussianBlur(2))
        return (np.asarray(im, np.float32) / 255.0 - 0.5) * amp

    tex = smooth_noise(48, 0.07) + smooth_noise(160, 0.035)

    base = np.array([226, 232, 238], np.float64)   # cinza-azulado pálido
    shade = bright * (1.0 - maria) + tex
    rgb = np.clip(base[None, None, :] * shade[..., None], 0, 255)

    # crateras: tigela escura + realce na borda do lado da luz
    crater_layer = np.zeros((size, size))
    for _ in range(90):
        ang = rng.uniform(0, 2 * math.pi)
        rad = math.sqrt(rng.uniform(0, 0.82))
        cx, cy = rad * math.cos(ang), rad * math.sin(ang)
        cr = rng.uniform(0.015, 0.075)
        dist = np.sqrt((nx - cx) ** 2 + (ny - cy) ** 2)
        bowl = np.clip(1 - dist / cr, 0, 1)
        rim = np.exp(-((dist - cr) ** 2) / (2 * (cr * 0.35) ** 2))
        light_side = np.clip(((nx - cx) * lx + (ny - cy) * ly)
                             / (cr + 1e-6), -1, 1)
        crater_layer += -0.16 * bowl ** 1.5 + 0.13 * rim * np.clip(light_side, 0, 1)
    rgb = np.clip(rgb * (1.0 + crater_layer[..., None]), 0, 255)

    # limbo: escurece e suaviza a borda (anti-alias)
    edge = np.clip((1.0 - np.sqrt(d2)) * r / 1.6, 0, 1)
    alpha = (inside * edge * 255).astype(np.uint8)
    arr = np.dstack([rgb.astype(np.uint8), alpha])
    return Image.fromarray(arr, "RGBA")


# ---------------------------------------------------------------- camadas
LW = CW + 2 * MARGIN  # largura das camadas com parallax


def make_sky():
    img = vertical_gradient(LW, CH, [
        (0.00, (3, 12, 22)),
        (0.35, (5, 24, 34)),
        (0.62, (8, 38, 40)),
        (0.80, (11, 48, 42)),
        (1.00, (9, 36, 30)),
    ]).convert("RGBA")
    # brilho atmosférico atrás da lua
    halo = glow_sprite(int(sc(330)), (150, 180, 175), peak=66)
    img.alpha_composite(halo, (int(sc(950) + MARGIN - sc(330)),
                               int(sc(185) - sc(330))))
    halo2 = glow_sprite(int(sc(180)), (190, 205, 195), peak=52)
    img.alpha_composite(halo2, (int(sc(950) + MARGIN - sc(180)),
                                int(sc(185) - sc(180))))
    return img


def make_stars(count=420):
    stars = []
    for _ in range(count):
        x = rng.uniform(0, LW)
        y = rng.uniform(0, CH * 0.66) ** 1.15 / (CH * 0.66) ** 0.15
        # evita o disco da lua
        if (x - (sc(950) + MARGIN)) ** 2 + (y - sc(185)) ** 2 < sc(125) ** 2:
            continue
        stars.append({
            "x": x, "y": y,
            "r": rng.uniform(0.7, 1.9) * S,
            "base": rng.uniform(0.25, 0.95),
            "k": int(rng.integers(1, 5)),          # cintilação periódica
            "ph": rng.uniform(0, 2 * math.pi),
            "warm": rng.random() < 0.25,
        })
    return stars


TILE = 356  # período horizontal de nuvens/névoa (LW = 5 tiles exatos)


def tile_horizontally(tile_img):
    img = Image.new("RGBA", (LW, CH), (0, 0, 0, 0))
    for x in range(0, LW, TILE):
        img.alpha_composite(tile_img, (x, 0))
    return img


def make_cloud_layer(seed_off, blobs, color, alpha):
    """Nuvens finas periódicas (tile de TILE px): viajar tiles inteiros
    por loop mantém a emenda perfeita."""
    local = np.random.default_rng(SEED + seed_off)
    tile = Image.new("RGBA", (TILE, CH), (0, 0, 0, 0))
    d = ImageDraw.Draw(tile)
    for _ in range(blobs):
        cx = local.uniform(0, TILE)
        cy = local.uniform(CH * 0.04, CH * 0.42)
        bw = local.uniform(sc(140), sc(360))
        bh = bw * local.uniform(0.10, 0.20)
        a = int(alpha * local.uniform(0.5, 1.0))
        for dx in (-TILE, 0, TILE):
            d.ellipse([cx + dx - bw / 2, cy - bh / 2,
                       cx + dx + bw / 2, cy + bh / 2], fill=color + (a,))
    triple = Image.new("RGBA", (TILE * 3, CH), (0, 0, 0, 0))
    for x in (0, TILE, TILE * 2):
        triple.alpha_composite(tile, (x, 0))
    triple = triple.filter(ImageFilter.GaussianBlur(sc(14)))
    return tile_horizontally(triple.crop((TILE, 0, TILE * 2, CH)))


def make_castle():
    """Castelo distante genérico em silhueta, janelinhas acesas.
    Desenho próprio: muralha, torres cilíndricas, telhados cônicos."""
    w, h = int(sc(300)), int(sc(230))
    img = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    col = (6, 20, 24, 255)
    base = h
    # colina
    d.polygon([(0, base), (w * 0.18, base - sc(46)), (w * 0.82, base - sc(46)),
               (w, base)], fill=(7, 24, 26, 255))
    gy = base - sc(44)  # chão do castelo
    # muralha
    d.rectangle([w * 0.24, gy - sc(52), w * 0.76, gy], fill=col)
    for i in range(9):  # ameias
        x = w * 0.24 + i * (w * 0.52 / 8)
        d.rectangle([x - sc(4), gy - sc(60), x + sc(4), gy - sc(52)], fill=col)
    # torres laterais
    for tx, th, tw in [(w * 0.26, sc(104), sc(34)), (w * 0.74, sc(92), sc(30))]:
        d.rectangle([tx - tw / 2, gy - th, tx + tw / 2, gy], fill=col)
        d.polygon([(tx - tw * 0.72, gy - th), (tx + tw * 0.72, gy - th),
                   (tx, gy - th - sc(38))], fill=col)
    # torre central alta
    tx, th, tw = w * 0.50, sc(148), sc(44)
    d.rectangle([tx - tw / 2, gy - th, tx + tw / 2, gy], fill=col)
    d.polygon([(tx - tw * 0.75, gy - th), (tx + tw * 0.75, gy - th),
               (tx, gy - th - sc(54))], fill=col)
    d.line([tx, gy - th - sc(54), tx, gy - th - sc(72)], fill=col, width=2)
    d.polygon([(tx, gy - th - sc(72)), (tx + sc(17), gy - th - sc(66)),
               (tx, gy - th - sc(60))], fill=(10, 34, 38, 255))
    # janelas acesas (posições devolvidas p/ cintilação)
    windows = []
    spots = [(0.50, 118), (0.50, 88), (0.26, 78), (0.74, 66),
             (0.38, 34), (0.62, 34), (0.50, 30)]
    for fx, up in spots:
        wx, wy = w * fx, gy - sc(up)
        windows.append((wx, wy))
        d.rounded_rectangle([wx - sc(2.6), wy - sc(4.2), wx + sc(2.6),
                             wy + sc(4.2)], radius=sc(2.4),
                            fill=(255, 196, 110, 255))
    return img, windows


def make_far_layer():
    """Montanhas distantes + castelo sobre a crista."""
    img, ridge = silhouette_from_ridge(
        LW, CH, sc(468),
        [(2, sc(26), 0.7), (3, sc(18), 2.4), (5, sc(9), 4.1), (9, sc(4), 1.2)],
        (9, 34, 38))
    castle, windows = make_castle()
    cx = int(sc(300) + MARGIN - castle.width / 2)
    # assenta o castelo na crista local
    local_ridge = ridge[min(max(cx + castle.width // 2, 0), LW - 1)]
    cy = int(local_ridge - castle.height + sc(40))
    img.alpha_composite(castle, (cx, cy))
    win_abs = [(cx + wx, cy + wy) for wx, wy in windows]
    return img, win_abs


def make_mid_layer():
    """Colinas médias com pinheiros esparsos."""
    img, ridge = silhouette_from_ridge(
        LW, CH, sc(536),
        [(2, sc(20), 3.3), (4, sc(11), 0.4), (7, sc(5), 5.0)],
        (6, 26, 26))
    d = ImageDraw.Draw(img)
    col = (5, 22, 22, 255)
    local = np.random.default_rng(SEED + 7)
    for _ in range(46):
        x = local.uniform(0, LW)
        y = ridge[min(int(x), LW - 1)] + local.uniform(0, sc(26))
        h = local.uniform(sc(26), sc(58))
        draw_pine(d, x, y + h * 0.06, h, col)
    return img, ridge


def make_field_layer():
    """Campo em primeiro plano: gradiente, caminho de terra suave,
    tufos de grama em silhueta na base."""
    img = Image.new("RGBA", (LW, CH), (0, 0, 0, 0))
    xs, ridge = ridge_points(
        LW, sc(566), [(2, sc(14), 1.9), (3, sc(8), 5.2), (6, sc(3), 0.8)])
    # gradiente do campo recortado pela crista
    grad = vertical_gradient(LW, CH, [
        (0.72, (10, 40, 32)), (0.86, (7, 32, 25)), (1.00, (4, 20, 16)),
    ]).convert("RGBA")
    mask = Image.new("L", (LW, CH), 0)
    md = ImageDraw.Draw(mask)
    pts = [(float(xs[i]), float(ridge[i])) for i in range(0, LW, 4)]
    md.polygon(pts + [(LW, CH), (0, CH)], fill=255)
    img.paste(grad, (0, 0), mask)
    d = ImageDraw.Draw(img)
    # caminho claro serpenteando (luz da lua na terra)
    path = []
    for i in range(41):
        t = i / 40
        px = LW * (0.60 - 0.16 * t) + math.sin(t * 5.2) * sc(26) * t
        py = sc(566) + (CH - sc(566)) * t ** 1.35
        path.append((px, py, sc(3) + sc(46) * t ** 2))
    left = [(px - pw / 2, py) for (px, py, pw) in path]
    right = [(px + pw / 2, py) for (px, py, pw) in reversed(path)]
    d.polygon(left + right, fill=(86, 92, 70, 40))
    img = img.filter(ImageFilter.GaussianBlur(0.6))
    # tufos de grama e flores pálidas na base
    d = ImageDraw.Draw(img)
    local = np.random.default_rng(SEED + 11)
    for _ in range(650):
        x = local.uniform(0, LW)
        y = local.uniform(sc(590), CH)
        depth = (y - sc(590)) / (CH - sc(590))
        h = sc(4) + sc(17) * depth * local.uniform(0.5, 1.1)
        sway = local.uniform(-sc(4), sc(4))
        col = mix((8, 34, 26), (14, 46, 33), local.random()) + (190,)
        d.line([x, y, x + sway, y - h], fill=col, width=max(1, int(sc(1.6))))
    for _ in range(38):
        x = local.uniform(0, LW)
        y = local.uniform(sc(610), CH - 6)
        r = sc(local.uniform(1.2, 2.6))
        d.ellipse([x - r, y - r, x + r, y + r], fill=(196, 205, 180, 105))
    return img, ridge


def make_foreground_pines():
    """Pinheiros grandes emoldurando as bordas (parallax mais forte)."""
    img = Image.new("RGBA", (LW, CH), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    col = (3, 14, 14, 255)
    local = np.random.default_rng(SEED + 13)
    for x, h in [(MARGIN + sc(26), sc(330)), (MARGIN + sc(96), sc(240)),
                 (LW - MARGIN - sc(30), sc(300)), (LW - MARGIN - sc(104), sc(215)),
                 (MARGIN - sc(30), sc(260)), (LW - MARGIN + sc(34), sc(250))]:
        draw_pine(d, x + local.uniform(-6, 6), CH + sc(6), h, col)
    return img


def _tapered(d, a, b, w0, w1, col):
    """Segmento de silhueta afunilado entre dois pontos (membro/pescoço)."""
    ax, ay = a; bx, by = b
    dx, dy = bx - ax, by - ay
    ln = max(math.hypot(dx, dy), 1e-6)
    nx, ny = -dy / ln, dx / ln
    d.polygon([(ax + nx * w0 / 2, ay + ny * w0 / 2),
               (bx + nx * w1 / 2, by + ny * w1 / 2),
               (bx - nx * w1 / 2, by - ny * w1 / 2),
               (ax - nx * w0 / 2, ay - ny * w0 / 2)], fill=col)
    d.ellipse([ax - w0 / 2, ay - w0 / 2, ax + w0 / 2, ay + w0 / 2], fill=col)
    d.ellipse([bx - w1 / 2, by - w1 / 2, bx + w1 / 2, by + w1 / 2], fill=col)


def _ik(a, target, l1, l2, bend):
    """Cinemática inversa de 2 segmentos; bend=+1 articulação p/ frente,
    -1 p/ trás. Retorna o ponto da articulação do meio."""
    ax, ay = a; tx, ty = target
    dx, dy = tx - ax, ty - ay
    dist = min(max(math.hypot(dx, dy), abs(l1 - l2) + 0.1), l1 + l2 - 0.1)
    ang = math.atan2(dy, dx)
    cos_a = max(-1.0, min(1.0, (l1 * l1 + dist * dist - l2 * l2)
                          / (2 * l1 * dist)))
    mid_ang = ang + bend * math.acos(cos_a)
    return (ax + l1 * math.cos(mid_ang), ay + l1 * math.sin(mid_ang))


def _hoof_path(cycle, stride):
    """Trajetória do casco num ciclo de galope: apoio no chão varrendo
    para trás (sem patinar) e balanço no ar dobrando a perna.
    Retorna (dx relativo ao quadril/ombro, altura acima do chão, apoio?)."""
    stance = 0.34
    if cycle < stance:
        t = cycle / stance
        return lerp(stride / 2, -stride / 2, t), 0.0, True
    t = (cycle - stance) / (1.0 - stance)
    ease = 0.5 - 0.5 * math.cos(math.pi * t)
    dx = lerp(-stride / 2, stride / 2, ease) - 9.0 * math.sin(math.pi * t)
    lift = 24.0 * math.sin(math.pi * t) ** 0.85
    return dx, lift, False


# chão do sprite e varredura do casco no apoio (px do sprite). O cavalo é
# pequeno e distante: escala 0.5 na cena. A varredura casa com a velocidade
# de travessia (velocidade x fração de apoio / cadência), sem patinar.
HORSE_GROUND_Y = 146.0
HORSE_STRIDE = 44.0
HORSE_SCALE = 0.5
HORSE_CYCLES_PER_TRAVERSAL = 30
HORSE_TRAVERSALS = 1
HORSE_TRAVEL = 1880.0  # px de composição por travessia (24 s, calmo)


def make_horse_sprite(gallop_phase):
    """Silhueta genérica de cavalo livre em cânter articulado (desenho próprio).

    Ciclo contínuo (qualquer fase, interpolação suave): sequência de galope
    traseira -> traseira -> dianteira -> dianteira -> suspensão, pernas com
    ombro/quadril, cotovelo/joelho (IK) e boleto, corpo subindo/descendo e
    inclinando, pescoço/cabeça, crina e cauda com atraso. Sem cavaleiro. Supersample 3x."""
    ss = 3
    w, h = 252 * ss, 178 * ss
    img = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    # silhueta azul-esverdeada da cena (não preto chapado), lavada pela
    # distância; o rim light da lua entra no pós-processo abaixo
    col = (8, 27, 29, 246)
    col_far = (6, 20, 22, 246)
    p = gallop_phase % 1.0
    two_pi = 2 * math.pi

    # corpo: sobe na suspensão (~0.8), desce no apoio (~0.3), inclina junto
    bob = -4.0 * math.cos(two_pi * (p - 0.80))
    pitch = 0.040 * math.sin(two_pi * (p - 0.62))
    cx, cy = 120.0, 76.0
    cos_p, sin_p = math.cos(pitch), math.sin(pitch)

    def pt(x, y):
        """Ponto do corpo -> sprite (pitch+bob), já em supersample."""
        dx, dy = x - cx, y - cy
        return ((cx + dx * cos_p - dy * sin_p) * ss,
                (cy + bob + dx * sin_p + dy * cos_p) * ss)

    def seg(a, b, w0, w1, c=col):
        _tapered(d, (a[0] * ss, a[1] * ss), (b[0] * ss, b[1] * ss),
                 w0 * ss, w1 * ss, c)

    # ---- pernas (atrás do corpo as do lado distante) -------------------
    # ordem do galope: traseira distante, traseira próxima,
    # dianteira distante, dianteira próxima, suspensão
    legs = [
        # (ombro/quadril, fase, dianteira?, distante?)
        ((74, 84), 0.00, False, True),
        ((68, 86), 0.10, False, False),
        ((172, 84), 0.42, True, True),
        ((166, 86), 0.52, True, False),
    ]

    def draw_leg(hip, phase_off, front, far):
        c = col_far if far else col
        hip_s = pt(*hip)
        hip_l = (hip_s[0] / ss, hip_s[1] / ss)
        dx, lift, stance = _hoof_path((p + phase_off) % 1.0, HORSE_STRIDE)
        hoof = (hip[0] + dx, HORSE_GROUND_Y - lift)
        # boleto: no apoio inclina p/ trás sob carga; no balanço dobra
        fold = 0.0 if stance else math.sin(
            math.pi * min(1.0, ((p + phase_off) % 1.0 - 0.34) / 0.66))
        fetlock = (hoof[0] - 7.0 - 8.0 * fold, hoof[1] - 13.0 + 5.0 * fold)
        bend = 1 if front else -1
        mid = _ik(hip_l, fetlock, 37.0, 39.0, bend)
        w_up = 19.0 if not front else 15.0
        seg(hip_l, mid, w_up, 8.5, c)          # coxa/braço
        seg(mid, fetlock, 8.5, 5.2, c)         # canela
        seg(fetlock, hoof, 5.2, 4.4, c)        # boleto -> casco
        seg(hoof, (hoof[0] + 8.0, hoof[1] + 1.5), 4.2, 3.4, c)  # casco

    for hip, off, front, far in legs:
        if far:
            draw_leg(hip, off, front, far)

    # ---- cauda: curva segmentada ondulando com atraso ------------------
    tail_base = pt(56, 62)
    tail_pts = [tail_base]
    for i in range(1, 6):
        t = i / 5
        wave = math.sin(two_pi * (p - 0.18 * t)) * 7.0 * t
        tail_pts.append(pt(56 - 44 * t, 62 + 30 * t + wave
                           - 10 * math.sin(math.pi * t)))
    for i in range(len(tail_pts) - 1):
        a = (tail_pts[i][0] / ss, tail_pts[i][1] / ss)
        b = (tail_pts[i + 1][0] / ss, tail_pts[i + 1][1] / ss)
        seg(a, b, 11.0 - 1.5 * i, 9.5 - 1.5 * i)

    # ---- corpo ----------------------------------------------------------
    body = [pt(52, 68), pt(62, 56), pt(92, 50), pt(132, 50), pt(162, 54),
            pt(180, 64), pt(182, 78), pt(168, 90), pt(132, 95), pt(92, 94),
            pt(64, 88), pt(54, 80)]
    d.polygon(body, fill=col)
    # garupa e peito arredondados
    for ex, ey, rx, ry in [(70, 72, 21, 20), (164, 72, 17, 19)]:
        cpt = pt(ex, ey)
        d.ellipse([cpt[0] - rx * ss, cpt[1] - ry * ss,
                   cpt[0] + rx * ss, cpt[1] + ry * ss], fill=col)

    # ---- pescoço/cabeça: estica na suspensão, recolhe no apoio ---------
    neck_swing = math.sin(two_pi * (p - 0.72))
    head_base = (196 + 7 * neck_swing, 38 - 4 * neck_swing)
    # pescoço com transform do corpo
    nb = pt(162, 58); hb = pt(*head_base)
    _tapered(d, nb, hb, 27 * ss, 15 * ss, col)
    muzzle = pt(head_base[0] + 34, head_base[1] + 13 - 3 * neck_swing)
    jaw = pt(head_base[0] + 8, head_base[1] + 17)
    d.polygon([hb, muzzle, (muzzle[0] - 3 * ss, muzzle[1] + 7 * ss), jaw],
              fill=col)
    ear = pt(head_base[0] - 3, head_base[1] - 13)
    d.polygon([pt(head_base[0] - 7, head_base[1] - 2), ear,
               pt(head_base[0] + 4, head_base[1] - 4)], fill=col)
    # crina ondulando com atraso ao longo do pescoço
    mane = []
    for i in range(7):
        t = i / 6
        mx = lerp(160, head_base[0] - 4, t)
        my = lerp(50, head_base[1] - 6, t)
        wave = math.sin(two_pi * (p - 0.22 * t) + 0.8) * 4.5 * (0.4 + t)
        mane.append(pt(mx - 8 - 7 * math.sin(math.pi * t), my + wave))
    mane += [pt(162, 66), pt(150, 54)]
    d.polygon(mane, fill=col)

    # ---- pernas próximas (sobre o corpo) --------------------------------
    for hip, off, front, far in legs:
        if not far:
            draw_leg(hip, off, front, far)

    img = img.resize((w // ss, h // ss), Image.LANCZOS)
    # luz da lua (alto-direita): rim prateado nas bordas voltadas p/ ela
    # + brilho suave no topo do corpo, recortados pela silhueta
    arr = np.asarray(img).astype(np.float32)
    alpha = arr[..., 3]
    neighbor = np.zeros_like(alpha)
    neighbor[3:, :-3] = alpha[:-3, 3:]  # vizinho alto-direita
    rim = ((alpha > 60) & (neighbor < 60)).astype(np.float32)
    rim_img = Image.fromarray((rim * 72).astype(np.uint8)).filter(
        ImageFilter.GaussianBlur(1.1))
    rim_a = np.asarray(rim_img, np.float32) / 255.0
    top = np.linspace(1.0, 0.0, img.height, dtype=np.float32)[:, None] ** 2
    sheen_a = (alpha / 255.0) * top * 0.07
    for ch, val in enumerate((168, 202, 198)):
        arr[..., ch] = np.clip(
            arr[..., ch] * (1 - rim_a) + val * rim_a
            + (val - arr[..., ch]) * sheen_a, 0, 255)
    img = Image.fromarray(arr.astype(np.uint8), "RGBA")
    # pequeno e distante na cena
    return img.resize((int(img.width * HORSE_SCALE),
                       int(img.height * HORSE_SCALE)), Image.LANCZOS)


# ---------------------------------------------------------------- cena
class Scene:
    def __init__(self):
        self.sky = make_sky()
        self.stars = make_stars()
        self.moon = make_moon(int(sc(105)))
        self.clouds_back = make_cloud_layer(21, 26, (20, 42, 48), 115)
        self.clouds_front = make_cloud_layer(23, 18, (12, 30, 36), 150)
        self.far, self.windows = make_far_layer()
        self.mid, self.mid_ridge = make_mid_layer()
        self.field, self.field_ridge = make_field_layer()
        self.pines = make_foreground_pines()
        self.firefly_glow = glow_sprite(int(sc(13)), (255, 214, 120))
        self.window_glow = glow_sprite(int(sc(15)), (255, 190, 100))
        self.fireflies = [{
            "x": rng.uniform(0.04, 0.96), "y": rng.uniform(0.62, 0.94),
            "ax": rng.uniform(0.008, 0.03), "ay": rng.uniform(0.006, 0.02),
            "kx": int(rng.integers(1, 4)), "ky": int(rng.integers(1, 4)),
            "ph": rng.uniform(0, 2 * math.pi),
            "pulse_k": int(rng.integers(2, 7)),
            "size": rng.uniform(0.55, 1.15),
        } for _ in range(42)]
        # névoa: faixas tileáveis
        self.mist = self._make_mist()
        self._doubled = {}
        for name in ("clouds_back", "clouds_front", "mist"):
            layer = getattr(self, name)
            dbl = Image.new("RGBA", (LW * 2, CH), (0, 0, 0, 0))
            dbl.alpha_composite(layer, (0, 0))
            dbl.alpha_composite(layer, (LW, 0))
            self._doubled[name] = dbl
        # vinheta + dithering fino pré-calculados
        self.vignette = self._make_vignette()
        self.dither = (rng.random((H, W)).astype(np.float32) - 0.5) * 2.4

    def _make_mist(self):
        tile = Image.new("RGBA", (TILE, CH), (0, 0, 0, 0))
        d = ImageDraw.Draw(tile)
        local = np.random.default_rng(SEED + 31)
        for band_y, alpha in [(sc(520), 34), (sc(585), 44), (sc(650), 30)]:
            for _ in range(9):
                cx = local.uniform(0, TILE)
                bw = local.uniform(sc(220), sc(460))
                bh = local.uniform(sc(16), sc(34))
                for dx in (-TILE, 0, TILE):
                    d.ellipse([cx + dx - bw / 2, band_y - bh / 2,
                               cx + dx + bw / 2, band_y + bh / 2],
                              fill=(168, 196, 190, int(alpha * local.uniform(0.5, 1))))
        triple = Image.new("RGBA", (TILE * 3, CH), (0, 0, 0, 0))
        for x in (0, TILE, TILE * 2):
            triple.alpha_composite(tile, (x, 0))
        triple = triple.filter(ImageFilter.GaussianBlur(sc(16)))
        return tile_horizontally(triple.crop((TILE, 0, TILE * 2, CH)))

    def _make_vignette(self):
        yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
        dist = np.sqrt(((xx - W / 2) / (W * 0.72)) ** 2
                       + ((yy - H / 2) / (H * 0.78)) ** 2)
        return np.clip(1.0 - 0.34 * np.clip(dist - 0.55, 0, 1) ** 1.6,
                       0.62, 1.0).astype(np.float32)

    @staticmethod
    def _crop(layer, offset_x):
        """Recorta CW x CH da camada larga com deslocamento de parallax."""
        x0 = int(round(MARGIN + offset_x))
        return layer.crop((x0, 0, x0 + CW, CH))

    def render(self, phase):
        """phase 0..1 no ciclo; tudo periódico => loop perfeito."""
        two_pi = 2 * math.pi
        # câmera: desliza devagar e volta (velocidade zero nas pontas)
        pan = (1 - math.cos(two_pi * phase)) / 2  # 0 -> 1 -> 0
        frame = self._crop(self.sky, pan * sc(10)).copy()

        # estrelas cintilando
        d = ImageDraw.Draw(frame, "RGBA")
        star_pan = pan * sc(12)
        for st in self.stars:
            tw = 0.55 + 0.45 * math.sin(two_pi * st["k"] * phase + st["ph"])
            a = int(255 * st["base"] * tw)
            x = st["x"] - MARGIN - star_pan
            if x < -4 or x > CW + 4:
                continue
            col = (255, 226, 190, a) if st["warm"] else (214, 230, 255, a)
            r = st["r"]
            d.ellipse([x - r, st["y"] - r, x + r, st["y"] + r], fill=col)

        # lua (parallax quase nulo, respiro vertical mínimo)
        moon_x = int(sc(950) - self.moon.width / 2 - pan * sc(6))
        moon_y = int(sc(185) - self.moon.height / 2
                     + math.sin(two_pi * phase) * sc(2))
        frame.alpha_composite(self.moon, (moon_x, moon_y))

        # nuvens atrás e na frente da lua (wrap horizontal = loop)
        for name, tiles in [("clouds_back", 1), ("clouds_front", 2)]:
            off = int((phase * tiles * TILE) % LW)
            x0 = off + int(round(MARGIN + pan * sc(14)))
            frame.alpha_composite(
                self._doubled[name].crop((x0, 0, x0 + CW, CH)))

        # montanhas + castelo, com janelas cintilando de leve
        far_off = pan * sc(20)
        frame.alpha_composite(self._crop(self.far, far_off))
        for i, (wx, wy) in enumerate(self.windows):
            flick = 0.72 + 0.28 * math.sin(two_pi * 3 * phase + i * 1.7)
            glow = self.window_glow.copy()
            glow.putalpha(glow.getchannel("A").point(
                lambda a: int(a * 0.55 * flick)))
            frame.alpha_composite(
                glow, (int(wx - MARGIN - far_off - glow.width / 2),
                       int(wy - glow.height / 2)))

        # colinas médias
        mid_off = pan * sc(34)
        frame.alpha_composite(self._crop(self.mid, mid_off))

        # cavalo livre em cânter calmo atravessando a crista das colinas.
        # 1 travessia por loop de 24 s; velocidade / ciclos = passada do
        # sprite, então o casco em apoio não patina. Fase contínua.
        trav = (phase * HORSE_TRAVERSALS) % 1.0
        sprite = make_horse_sprite(
            (trav * HORSE_CYCLES_PER_TRAVERSAL) % 1.0)
        hx = -sc(112) + HORSE_TRAVEL * trav
        # chão = crista da colina sob o corpo (amostra a faixa do cavalo e
        # usa o ponto mais alto, p/ casco em apoio tocar o terreno)
        xs = [int(min(max(hx + dx + MARGIN + mid_off, 0), LW - 1))
              for dx in (sc(18), sc(46), sc(74), sc(102))]
        ground_y = max(self.mid_ridge[x] for x in xs) + sc(3)
        hy = ground_y - HORSE_GROUND_Y * HORSE_SCALE
        self._hill_trail(frame, mid_off)
        self._horse_shadow(frame, trav, hx, ground_y)
        self._hoof_dust(frame, trav, hx, ground_y)
        frame.alpha_composite(sprite, (int(hx), int(hy)))
        self._hoof_mist_grass(frame, hx, ground_y)

        # campo + ondulação de vento (brilho varrendo a grama)
        field_off = pan * sc(48)
        frame.alpha_composite(self._crop(self.field, field_off))
        self._grass_wind(frame, phase, field_off)

        # névoa baixa deslizando (wrap)
        off = int((phase * TILE) % LW)
        x0 = off + int(round(MARGIN + pan * sc(40)))
        frame.alpha_composite(self._doubled["mist"].crop((x0, 0, x0 + CW, CH)))

        # pinheiros de primeiro plano
        frame.alpha_composite(self._crop(self.pines, pan * sc(64)))

        # vagalumes
        for f in self.fireflies:
            x = (f["x"] + f["ax"] * math.sin(two_pi * f["kx"] * phase + f["ph"])) * CW
            y = (f["y"] + f["ay"] * math.sin(two_pi * f["ky"] * phase + f["ph"] * 1.3)) * CH
            pulse = max(0.0, math.sin(two_pi * f["pulse_k"] * phase + f["ph"])) ** 2
            if pulse < 0.03:
                continue
            size = int(self.firefly_glow.width * f["size"])
            glow = self.firefly_glow.resize((size, size), Image.BILINEAR)
            glow.putalpha(glow.getchannel("A").point(
                lambda a: int(a * pulse)))
            frame.alpha_composite(glow, (int(x - size / 2), int(y - size / 2)))

        # downscale + vinheta + dithering (evita banding no céu)
        frame = frame.convert("RGB").resize((W, H), Image.LANCZOS)
        arr = np.asarray(frame, np.float32) * self.vignette[..., None]
        arr += self.dither[..., None]
        return Image.fromarray(np.clip(arr, 0, 255).astype(np.uint8), "RGB")

    def _hill_trail(self, frame, mid_off):
        """Trilha pálida ao luar seguindo a crista: o caminho do cavalo."""
        overlay = Image.new("RGBA", frame.size, (0, 0, 0, 0))
        d = ImageDraw.Draw(overlay, "RGBA")
        pts = []
        for x in range(0, CW + 1, 16):
            rx = int(min(max(x + MARGIN + mid_off, 0), LW - 1))
            pts.append((x, self.mid_ridge[rx] + sc(6)))
        d.line(pts, fill=(126, 148, 122, 34), width=int(sc(7)))
        frame.alpha_composite(overlay.filter(ImageFilter.GaussianBlur(sc(4))))

    def _horse_shadow(self, frame, trav, hx, ground_y):
        """Sombra de contato: escura e larga no apoio, clara e menor na
        suspensão — é ela que assenta o cavalo no chão."""
        gallop = (trav * HORSE_CYCLES_PER_TRAVERSAL) % 1.0
        lift = 0.5 + 0.5 * math.cos(2 * math.pi * (gallop - 0.80))
        w = sc(96) * (1.0 - 0.16 * lift)
        h = sc(11) * (1.0 - 0.25 * lift)
        cx = hx + sc(63)
        overlay = Image.new("RGBA", frame.size, (0, 0, 0, 0))
        d = ImageDraw.Draw(overlay, "RGBA")
        d.ellipse([cx - w / 2, ground_y - h / 2 + sc(2),
                   cx + w / 2, ground_y + h / 2 + sc(2)],
                  fill=(2, 10, 10, int(118 - 52 * lift)))
        frame.alpha_composite(overlay.filter(ImageFilter.GaussianBlur(sc(5))))

    def _hoof_mist_grass(self, frame, hx, ground_y):
        """Névoa na altura das patas + grama em primeiro plano sobre os
        cascos: integração e profundidade."""
        overlay = Image.new("RGBA", frame.size, (0, 0, 0, 0))
        d = ImageDraw.Draw(overlay, "RGBA")
        d.ellipse([hx - sc(14), ground_y - sc(13), hx + sc(140),
                   ground_y + sc(9)], fill=(168, 196, 190, 30))
        frame.alpha_composite(overlay.filter(ImageFilter.GaussianBlur(sc(7))))
        d = ImageDraw.Draw(frame, "RGBA")
        for i in range(19):
            gx = hx - sc(4) + i * sc(7.1) + math.sin(i * 39.7) * sc(2)
            sway = math.sin(i * 12.9898) * sc(3)
            gh = sc(3) + abs(math.sin(i * 78.233)) * sc(6)
            d.line([gx, ground_y + sc(4), gx + sway, ground_y + sc(4) - gh],
                   fill=(7, 30, 24, 165), width=2)

    def _hoof_dust(self, frame, trav, hx, ground_y):
        """Poeira/grama discreta levantando a cada apoio do galope."""
        speed = HORSE_TRAVEL / (SECONDS / HORSE_TRAVERSALS)  # px comp/s
        freq = HORSE_CYCLES_PER_TRAVERSAL / (SECONDS / HORSE_TRAVERSALS)
        cycle_float = trav * HORSE_CYCLES_PER_TRAVERSAL
        overlay = Image.new("RGBA", frame.size, (0, 0, 0, 0))
        d = ImageDraw.Draw(overlay, "RGBA")
        for off, hoof_dx in [(0.00, 34), (0.10, 37), (0.42, 86), (0.52, 89)]:
            age = ((cycle_float - off) % 1.0) / freq  # segundos desde o apoio
            if age > 0.55:
                continue
            fade = 1.0 - age / 0.55
            ex = hx + hoof_dx + HORSE_STRIDE * HORSE_SCALE / 2 - speed * age
            for k in range(3):
                r = sc(2 + 6 * age + 1.6 * k)
                px = ex - sc(10) * age - k * sc(4.5)
                py = ground_y - sc(2) - sc(8) * age + k * sc(1.6)
                a = int(30 * fade * (1 - 0.28 * k))
                if a > 2:
                    d.ellipse([px - r, py - r * 0.55, px + r, py + r * 0.55],
                              fill=(112, 118, 92, a))
            # tufos de grama chutados
            for k in range(4):
                gx = ex - sc(10) * age - k * sc(5)
                gy = ground_y - sc(10) * age * (0.5 + 0.2 * k)
                d.line([gx, gy, gx - sc(4), gy - sc(6) * fade],
                       fill=(90, 120, 82, int(90 * fade)), width=2)
        frame.alpha_composite(overlay.filter(ImageFilter.GaussianBlur(sc(5))))

    def _grass_wind(self, frame, phase, field_off):
        """Faixas de brilho se movendo sobre o campo (vento na grama)."""
        ow, oh = 640, 200
        yy, xx = np.mgrid[0:oh, 0:ow].astype(np.float32)
        wave = np.sin(xx * 0.045 - 2 * math.pi * 3 * phase
                      + np.sin(yy * 0.05) * 1.6)
        sheen = np.clip(wave - 0.25, 0, 1) ** 2
        fade = (yy / oh) ** 1.4
        alpha = (sheen * fade * 42).astype(np.uint8)
        overlay = np.zeros((oh, ow, 4), np.uint8)
        overlay[..., 0], overlay[..., 1], overlay[..., 2] = 150, 190, 140
        overlay[..., 3] = alpha
        img = Image.fromarray(overlay, "RGBA").resize(
            (CW, int(CH - sc(540))), Image.BILINEAR)
        frame.alpha_composite(img, (0, int(sc(540))))


def main():
    repo = Path(__file__).resolve().parent.parent
    out = Path(sys.argv[1]) if len(sys.argv) > 1 else (
        repo / "Android/app/src/main/assets/fundo.mp4")
    out.parent.mkdir(parents=True, exist_ok=True)
    scene = Scene()
    cmd = [
        "ffmpeg", "-y", "-v", "error",
        "-f", "rawvideo", "-pix_fmt", "rgb24",
        "-s", f"{W}x{H}", "-r", str(FPS), "-i", "-",
        "-an", "-c:v", "libx264", "-profile:v", "high",
        "-pix_fmt", "yuv420p", "-crf", "21", "-preset", "medium",
        "-maxrate", "2100k", "-bufsize", "4200k",
        "-movflags", "+faststart", str(out),
    ]
    proc = subprocess.Popen(cmd, stdin=subprocess.PIPE)
    try:
        for i in range(FRAMES):
            frame = scene.render(i / FRAMES)
            proc.stdin.write(frame.tobytes())
            if i % 96 == 0:
                print(f"frame {i}/{FRAMES}", flush=True)
    finally:
        proc.stdin.close()
        proc.wait()
    if proc.returncode != 0:
        raise SystemExit(f"ffmpeg falhou ({proc.returncode})")
    print(f"OK: {out} ({out.stat().st_size / 1e6:.2f} MB)")


if __name__ == "__main__":
    main()
