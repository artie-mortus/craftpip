#!/usr/bin/env python3
"""Draw the CraftPiP icon as 32x32 pixel art and export upscaled PNGs.

Usage: python3 tools/make_icon.py [out_dir]
Writes icon-32.png, icon-64.png and icon-512.png (nearest-neighbour scaling).
"""
import random
import sys
from pathlib import Path

from PIL import Image

N = 32
img = Image.new("RGBA", (N, N), (0, 0, 0, 0))
px = img.load()


def hexc(h, a=255):
    h = h.lstrip("#")
    return (int(h[0:2], 16), int(h[2:4], 16), int(h[4:6], 16), a)


def put(x, y, c):
    if 0 <= x < N and 0 <= y < N:
        px[x, y] = hexc(c) if isinstance(c, str) else c


def rect(x0, y0, x1, y1, c):
    for y in range(y0, y1 + 1):
        for x in range(x0, x1 + 1):
            put(x, y, c)


def blend(x, y, rgba):
    r, g, b, a = px[x, y]
    sr, sg, sb, sa = rgba
    t = sa / 255
    px[x, y] = (round(r * (1 - t) + sr * t), round(g * (1 - t) + sg * t),
                round(b * (1 - t) + sb * t), max(a, sa))


rng = random.Random(7)

# Vanilla GUI panel: black outline, white top-left bevel, grey bottom-right.
rect(0, 0, N - 1, N - 1, "#000000")
rect(1, 1, N - 2, N - 2, "#C6C6C6")
rect(1, 1, N - 3, 1, "#FFFFFF")
rect(1, 1, 1, N - 3, "#FFFFFF")
rect(2, N - 2, N - 2, N - 2, "#555555")
rect(N - 2, 2, N - 2, N - 2, "#555555")
# Rounded outer corners.
for x, y in [(0, 0), (N - 1, 0), (0, N - 1), (N - 1, N - 1)]:
    put(x, y, (0, 0, 0, 0))
put(1, 1, "#000000"); put(N - 2, 1, "#000000")
put(1, N - 2, "#000000"); put(N - 2, N - 2, "#000000")

# Inset viewport (slot style: dark top-left, white bottom-right).
V0, V1 = 4, 27
rect(V0 - 1, V0 - 1, V1 + 1, V0 - 1, "#373737")
rect(V0 - 1, V0 - 1, V0 - 1, V1 + 1, "#373737")
rect(V0, V1 + 1, V1 + 1, V1 + 1, "#FFFFFF")
rect(V1 + 1, V0, V1 + 1, V1 + 1, "#FFFFFF")

# Sky gradient.
sky_top, sky_bot = hexc("#6E9DFA"), hexc("#B4D0FF")
for y in range(V0, V1 + 1):
    t = (y - V0) / (V1 - V0)
    c = tuple(round(sky_top[i] * (1 - t) + sky_bot[i] * t) for i in range(3)) + (255,)
    rect(V0, y, V1, y, c)

# Sun.
rect(22, 6, 25, 9, "#FFF27A")
rect(23, 7, 24, 8, "#FFFFFF")

# Blocky cloud.
rect(10, 7, 18, 8, "#FFFFFF")
rect(12, 6, 15, 6, "#FFFFFF")
rect(10, 9, 18, 9, "#DCE6F5")

# Terrain: grass block columns of varying height.
heights = [17, 17, 16, 16, 16, 17, 18, 18, 17, 17, 18, 19, 19, 19, 18, 18,
           18, 19, 19, 20, 20, 19, 19, 19]
for i, top in enumerate(heights):
    x = V0 + i
    for y in range(top, V1 + 1):
        d = y - top
        if d == 0:
            c = rng.choice(["#6DB33F", "#5EA03A", "#79C04A"])
        elif d == 1:
            c = rng.choice(["#4E8A2E", "#5EA03A"])
        elif d < 6:
            c = rng.choice(["#866043", "#866043", "#6C4C33", "#9A7050"])
        else:
            c = rng.choice(["#7D7D7D", "#6E6E6E", "#8F8F8F"])
        put(x, y, c)

# Tree on the left hill.
rect(8, 13, 8, 15, "#6B5133")
rect(6, 10, 10, 12, "#3E7F2A")
rect(7, 9, 9, 9, "#3E7F2A")
put(7, 10, "#4F9A35"); put(9, 11, "#2F6420")

# Floating PiP window, breaking out of the frame's bottom-right corner.
W0x, W0y, W1x, W1y = 13, 14, 29, 28
# Drop shadow.
for y in range(W0y + 2, W1y + 3):
    for x in range(W0x + 2, W1x + 3):
        if 0 <= x < N and 0 <= y < N and px[x, y][3] > 0:
            blend(x, y, (0, 0, 0, 110))
rect(W0x, W0y, W1x, W1y, "#000000")
# Screen with a subtle vertical gradient.
s_top, s_bot = hexc("#3A3A46"), hexc("#16161C")
for y in range(W0y + 1, W1y):
    t = (y - W0y - 1) / (W1y - W0y - 2)
    c = tuple(round(s_top[i] * (1 - t) + s_bot[i] * t) for i in range(3)) + (255,)
    rect(W0x + 1, y, W1x - 1, y, c)
# Top highlight line on the screen glass.
rect(W0x + 1, W0y + 1, W1x - 1, W0y + 1, "#55556A")

# Play triangle (white with a grey shaded lower edge).
cx, cy = 19, 20  # left edge column, middle row
widths = [1, 2, 3, 4, 5, 4, 3, 2, 1]
for i, w in enumerate(widths):
    y = cy - 4 + i
    for dx in range(w):
        put(cx + dx, y, "#FFFFFF" if i < 5 else "#E2E2E2")

# Progress bar with scrubber.
by = W1y - 2
rect(W0x + 2, by, W1x - 2, by, "#4A4A56")
rect(W0x + 2, by, W0x + 9, by, "#E8413B")
rect(W0x + 9, by - 1, W0x + 10, by + 1, "#FFFFFF")

out = Path(sys.argv[1] if len(sys.argv) > 1 else ".")
out.mkdir(parents=True, exist_ok=True)
img.save(out / "icon-32.png")
for size in (64, 512):
    img.resize((size, size), Image.NEAREST).save(out / f"icon-{size}.png")
print("wrote", *(out / f"icon-{s}.png" for s in (32, 64, 512)))
