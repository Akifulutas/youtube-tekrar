#!/usr/bin/env python3
"""Gömülü yt-dlp'yi günceller ve telefonda hızlı açılacak hale getirir.

    uv run --python 3.12 android/tools/update-ytdlp.py            # son kararlı sürüm
    uv run --python 3.12 android/tools/update-ytdlp.py 2026.12.12 # belirli sürüm

yt-dlp'nin resmi paketi yalnızca .py içerir; telefon onu her çalıştırmada baştan derler.
Burada YouTube için gereken modüllerin .pyc hali de pakete eklenir (açılış ~3 kat hızlı).
Kaynak .py dosyaları da pakette kalır: Python sürümü değişirse uygulama onlarla çalışmaya devam eder.
"""
import hashlib
import importlib.util
import io
import json
import marshal
import re
import sys
import urllib.request
import zipfile
from pathlib import Path

PHONE_PYTHON = (3, 12)  # youtubedl-android 0.18.1 içindeki Python
REPO = "yt-dlp/yt-dlp"
MAIN = Path(__file__).resolve().parent.parent / "app/src/main"
TARGET = MAIN / "res/raw/ytdlp"
ENGINE = MAIN / "java/com/yasemin/kurantekrar/MediaEngine.kt"
EXTRACTORS = {"__init__", "common", "lazy_extractors", "openload", "adobepass", "afreecatv", "generic"}


def fetch(url: str) -> bytes:
    with urllib.request.urlopen(url, timeout=60) as r:
        return r.read()


def is_needed(name: str) -> bool:
    parts = name.removesuffix(".py").split("/")
    if parts[:2] == ["yt_dlp", "extractor"]:
        return parts[2] == "youtube" or parts[2] in EXTRACTORS
    return True


def precompile(official: bytes) -> bytes:
    src = zipfile.ZipFile(io.BytesIO(official))
    out = io.BytesIO(b"#!/usr/bin/env python3\n")
    out.seek(0, io.SEEK_END)
    with zipfile.ZipFile(out, "a", zipfile.ZIP_DEFLATED, compresslevel=9) as dst:
        def add(name: str, data: bytes) -> None:
            info = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))  # sabit tarih: aynı girdi, aynı çıktı
            dst.writestr(info, data, zipfile.ZIP_DEFLATED)

        for name in sorted(n for n in src.namelist() if not n.endswith("/")):
            data = src.read(name)
            add(name, data)
            if name.endswith(".py") and is_needed(name):
                code = marshal.dumps(compile(data, name, "exec", dont_inherit=True))
                header = importlib.util.MAGIC_NUMBER + (1).to_bytes(4, "little") + importlib.util.source_hash(data)
                add(name + "c", header + code)
    return out.getvalue()


def main() -> None:
    if sys.version_info[:2] != PHONE_PYTHON:
        sys.exit("Python 3.12 gerekli:  uv run --python 3.12 android/tools/update-ytdlp.py")
    version = sys.argv[1] if len(sys.argv) > 1 else \
        json.loads(fetch(f"https://api.github.com/repos/{REPO}/releases/latest"))["tag_name"]
    base = f"https://github.com/{REPO}/releases/download/{version}"

    official = fetch(f"{base}/yt-dlp")
    sums = dict(reversed(line.split()) for line in fetch(f"{base}/SHA2-256SUMS").decode().splitlines())
    if hashlib.sha256(official).hexdigest() != sums["yt-dlp"]:
        sys.exit("DUR: indirilen yt-dlp resmi SHA-256 ile eşleşmiyor.")

    TARGET.write_bytes(precompile(official))
    source = ENGINE.read_text(encoding="utf-8")
    source, count = re.subn(r'(BUNDLED_YTDLP_VERSION = ")[^"]*"', rf'\g<1>{version}-pyc"', source)
    if count != 1:
        sys.exit("DUR: MediaEngine.kt içinde BUNDLED_YTDLP_VERSION bulunamadı.")
    ENGINE.write_text(source, encoding="utf-8")
    print(f"yt-dlp {version}: {len(official) / 1e6:.1f} MB -> {TARGET.stat().st_size / 1e6:.1f} MB")


if __name__ == "__main__":
    main()
