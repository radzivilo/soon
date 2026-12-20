#!/usr/bin/env python3
"""Иконка и заставка «Soon.»: белый билет + красная точка на чёрном.
Исходник — tools/icon.svg; рендеры 1024×1024 с прозрачным фоном:
  tools/icon-glyph-full.png — для обычной и круглой иконки (крупнее),
  tools/icon-glyph-fg.png   — для адаптивной иконки (в безопасной зоне 66/108).
Запуск: python3 tools/make_icons.py  (нужен Pillow)"""
import pathlib
from PIL import Image, ImageDraw

ROOT = pathlib.Path(__file__).resolve().parent.parent
RES = ROOT / "android" / "app" / "src" / "main" / "res"
BG = (0, 0, 0)
S = 1024
full = Image.open(ROOT / "tools" / "icon-glyph-full.png").convert("RGBA").resize((S, S), Image.LANCZOS)
fgl = Image.open(ROOT / "tools" / "icon-glyph-fg.png").convert("RGBA").resize((S, S), Image.LANCZOS)

def save(img, path, size):
    path.parent.mkdir(parents=True, exist_ok=True)
    img.resize((size, size), Image.LANCZOS).save(path)

dens = {"mdpi": 1, "hdpi": 1.5, "xhdpi": 2, "xxhdpi": 3, "xxxhdpi": 4}
for name, k in dens.items():
    save(fgl, RES / f"mipmap-{name}" / "ic_launcher_foreground.png", int(108 * k))
    sq = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(sq).rounded_rectangle([0, 0, S - 1, S - 1], radius=int(S * .22), fill=BG + (255,))
    sq.alpha_composite(full)
    save(sq, RES / f"mipmap-{name}" / "ic_launcher.png", int(48 * k))
    rd = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(rd).ellipse([0, 0, S - 1, S - 1], fill=BG + (255,))
    rd.alpha_composite(full)
    save(rd, RES / f"mipmap-{name}" / "ic_launcher_round.png", int(48 * k))

(RES / "values" / "ic_launcher_background.xml").write_text(
    '<?xml version="1.0" encoding="utf-8"?>\n<resources>\n    <color name="ic_launcher_background">#000000</color>\n</resources>\n', encoding="utf-8")
# адаптивная иконка + монохромный слой для тематических иконок Android 13+
for f in ("ic_launcher.xml", "ic_launcher_round.xml"):
    (RES / "mipmap-anydpi-v26" / f).write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
        '    <background android:drawable="@color/ic_launcher_background"/>\n'
        '    <foreground android:drawable="@mipmap/ic_launcher_foreground"/>\n'
        '    <monochrome android:drawable="@mipmap/ic_launcher_foreground"/>\n</adaptive-icon>\n', encoding="utf-8")

for p in RES.glob("drawable*/splash.png"):
    w, h = Image.open(p).size
    sp = Image.new("RGB", (w, h), BG)
    side = int(min(w, h) * .42)
    g = fgl.resize((side, side), Image.LANCZOS)
    sp.paste(g, ((w - side) // 2, (h - side) // 2), g)
    sp.save(p)
print("icons ok")
