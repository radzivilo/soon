#!/usr/bin/env python3
"""Собирает www/index.html (Android) из src/app.html — того же файла, что и прототип в Claude.
  * шрифты — локально (работает офлайн);
  * capacitor.js подключается до основного скрипта (в нём NATIVE=true и данные идут из SoonPlugin);
  * APP_VERSION = 1.0.<номер сборки GitHub Actions>.
Запуск: python3 tools/build_www.py"""
import json, os, pathlib, re, shutil, sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
s = (ROOT / "src" / "app.html").read_text(encoding="utf-8")
s = re.sub(r'\s*<link rel="preconnect"[^>]*>', "", s)
s, n = re.subn(r'<link href="https://fonts\.googleapis\.com[^"]*" rel="stylesheet">', '<link rel="stylesheet" href="fonts/fonts.css">', s)
if n != 1:
    sys.exit("build_www: не нашёл ссылку на Google Fonts")
s = s.replace('<meta name="viewport"', '<meta name="theme-color" content="#f2f2ef">\n<meta name="viewport"', 1)
i = s.rfind("<script>\n{")
if i < 0:
    sys.exit("build_www: не найден основной скрипт")
ver = "1.0." + os.environ.get("GITHUB_RUN_NUMBER", "0")
s = s[:i] + f'<script src="capacitor.js"></script>\n<script>window.APP_VERSION={json.dumps(ver)};</script>\n' + s[i:]
out = ROOT / "www" / "index.html"
out.write_text(s, encoding="utf-8")
shutil.copy(ROOT / "node_modules" / "@capacitor" / "core" / "dist" / "capacitor.js", ROOT / "www" / "capacitor.js")
print(f"build_www: {out.relative_to(ROOT)} готов ({len(s)//1024} КБ), версия {ver}")
