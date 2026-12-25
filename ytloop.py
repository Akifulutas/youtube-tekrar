#!/usr/bin/env python3
"""
YouTube Tekrar — Yerel Yedek Terminal Aracı
Bilgisayarında kurulu olan yt-dlp ve ffmpeg ile aynı girdilerle doğrudan MP3/MP4 üretir.

Kullanım (interaktif):
  python3 ytloop.py

Kullanım (tek satır):
  python3 ytloop.py "https://youtu.be/VIDEO_ID" --start 0:30 --end 2:00 --repeat 10 --format mp3
"""

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path


def parse_clock(text: str) -> int:
    clean = text.strip()
    if re.fullmatch(r"\d+", clean):
        return int(clean) * 60
    parts = [p.strip() for p in clean.split(":")]
    if len(parts) not in (2, 3) or any(not re.fullmatch(r"\d+", p) for p in parts):
        raise ValueError("Süreyi dk:sn (ör. 01:30) veya sa:dk:sn biçiminde gir.")
    nums = [int(p) for p in parts]
    if len(nums) == 2:
        m, s = nums
        if s >= 60:
            raise ValueError("Saniye 0-59 arasında olmalıdır.")
        return m * 60 + s
    h, m, s = nums
    if m >= 60 or s >= 60:
        raise ValueError("Dakika ve saniye 0-59 arasında olmalıdır.")
    return h * 3600 + m * 60 + s


def format_clock(sec: int) -> str:
    sec = max(0, int(sec))
    h, rem = divmod(sec, 3600)
    m, s = divmod(rem, 60)
    if h > 0:
        return f"{h}:{m:02d}:{s:02d}"
    return f"{m:02d}:{s:02d}"


def format_section(sec: int) -> str:
    sec = max(0, int(sec))
    h, rem = divmod(sec, 3600)
    m, s = divmod(rem, 60)
    return f"{h:02d}:{m:02d}:{s:02d}"


def format_total_duration(total_sec: int) -> str:
    if total_sec < 60:
        return f"{total_sec} sn"
    h, rem = divmod(total_sec, 3600)
    m, s = divmod(rem, 60)
    if h == 0:
        hr = f"{total_sec / 3600:.2f}".replace(".", ",")
        return f"{m} dk {s} sn ({hr} saat)" if s else f"{m} dk ({hr} saat)"
    if m == 0 and s == 0:
        return f"{h} saat"
    if s == 0:
        return f"{h} saat {m} dk"
    return f"{h} sa {m} dk {s} sn"


def sanitize_filename(title: str, repeats: int, ext: str) -> str:
    safe = re.sub(r"[^\w\s-]", "", title or "youtube").strip()
    safe = re.sub(r"\s+", "-", safe)[:60] or "youtube"
    suffix = f"-{repeats}x" if repeats > 1 else ""
    return f"{safe}{suffix}.{ext}"


def find_bin(name: str, local_rel: str) -> str | None:
    found = shutil.which(name)
    if found:
        return found
    local_path = Path(__file__).resolve().parent / local_rel
    if local_path.exists() and os.access(local_path, os.X_OK):
        return str(local_path)
    return None


def resolve_dependencies() -> tuple[str, str]:
    yt_dlp = find_bin("yt-dlp", "bin/yt-dlp")
    ffmpeg = find_bin("ffmpeg", "node_modules/ffmpeg-static/ffmpeg")
    missing = []
    if not yt_dlp:
        missing.append("yt-dlp")
    if not ffmpeg:
        missing.append("ffmpeg")
    if missing:
        print(f"Eksik araç(lar): {', '.join(missing)}")
        print("Lütfen kurulu ve PATH üzerinde olduğundan emin ol.")
        sys.exit(1)
    return yt_dlp, ffmpeg


def get_video_info(yt_dlp_bin: str, url: str) -> tuple[str, int]:
    proc = subprocess.run(
        [yt_dlp_bin, "--no-playlist", "--no-warnings", "--dump-single-json", "--skip-download", url],
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        raise RuntimeError(proc.stderr.strip() or "Video bilgisi alınamadı.")
    data = json.loads(proc.stdout)
    return data.get("title") or "youtube", int(round(float(data.get("duration") or 0)))


def process_media(
    yt_dlp_bin: str,
    ffmpeg_bin: str,
    url: str,
    title: str,
    mode: str,
    start_sec: int,
    end_sec: int | None,
    repeats: int,
    fmt: str,
    out_dir: Path,
) -> Path:
    out_dir.mkdir(parents=True, exist_ok=True)
    out_file = out_dir / sanitize_filename(title, repeats, fmt)

    with tempfile.TemporaryDirectory(prefix="ytloop_") as tmp:
        tmp_path = Path(tmp)
        raw_tpl = str(tmp_path / "raw.%(ext)s")
        clip_file = tmp_path / f"clip.{fmt}"

        cmd = [yt_dlp_bin, "--no-playlist", "--no-warnings", "--ffmpeg-location", str(Path(ffmpeg_bin).parent), "-o", raw_tpl]
        if fmt == "mp3":
            cmd += ["-f", "bestaudio[protocol^=m3u8]/bestaudio[ext=m4a]/bestaudio/best"]
        else:
            cmd += [
                "-f",
                "bv[protocol^=m3u8][vcodec^=avc1][height<=720]+ba[protocol^=m3u8]/bv[vcodec^=avc1][height<=720]+ba[acodec^=mp4a]/b[ext=mp4][height<=720]/bv[height<=720]+ba/b",
                "--merge-output-format",
                "mp4",
            ]

        cmd.append(url)
        subprocess.run(cmd, check=True)

        candidates = [
            p for p in tmp_path.iterdir()
            if p.name.startswith("raw.") and not p.name.endswith((".part", ".ytdl"))
        ]
        if not candidates:
            raise RuntimeError("İndirilen dosya bulunamadı.")
        raw_file = candidates[0]

        clip_dur = (end_sec - start_sec) if (mode == "range" and end_sec is not None) else None

        if fmt == "mp3":
            ff_cmd = [ffmpeg_bin, "-hide_banner", "-loglevel", "error", "-y"]
            if mode == "range" and clip_dur:
                ff_cmd += ["-ss", str(start_sec), "-t", str(clip_dur)]
            ff_cmd += [
                "-i", str(raw_file), "-vn",
                "-c:a", "libmp3lame", "-b:a", "192k", "-ar", "44100", "-ac", "2",
                str(clip_file),
            ]
            subprocess.run(ff_cmd, check=True)
        else:
            if mode == "range" and clip_dur:
                ff_cmd = [
                    ffmpeg_bin, "-hide_banner", "-loglevel", "error", "-y",
                    "-ss", str(start_sec), "-i", str(raw_file), "-t", str(clip_dur),
                    "-map", "0:v:0", "-map", "0:a:0?",
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", "23", "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-b:a", "128k", "-movflags", "+faststart",
                    str(clip_file),
                ]
                subprocess.run(ff_cmd, check=True)
            else:
                ff_cmd = [
                    ffmpeg_bin, "-hide_banner", "-loglevel", "error", "-y",
                    "-i", str(raw_file), "-map", "0:v:0", "-map", "0:a:0?",
                    "-c", "copy", "-movflags", "+faststart",
                    str(clip_file),
                ]
                res = subprocess.run(ff_cmd, check=False)
                if res.returncode != 0:
                    fb_cmd = [
                        ffmpeg_bin, "-hide_banner", "-loglevel", "error", "-y",
                        "-i", str(raw_file), "-map", "0:v:0", "-map", "0:a:0?",
                        "-c:v", "libx264", "-preset", "veryfast", "-crf", "23", "-pix_fmt", "yuv420p",
                        "-c:a", "aac", "-b:a", "128k", "-movflags", "+faststart",
                        str(clip_file),
                    ]
                    subprocess.run(fb_cmd, check=True)

        if repeats == 1:
            shutil.copy2(clip_file, out_file)
        else:
            list_file = tmp_path / "list.txt"
            list_file.write_text(
                "\n".join(f"file '{clip_file.name}'" for _ in range(repeats)) + "\n",
                encoding="utf-8",
            )
            loop_cmd = [
                ffmpeg_bin, "-hide_banner", "-loglevel", "error", "-y",
                "-f", "concat", "-safe", "0", "-i", str(list_file),
                "-c", "copy",
            ]
            if fmt == "mp4":
                loop_cmd += ["-movflags", "+faststart"]
            loop_cmd.append(str(out_file))
            subprocess.run(loop_cmd, cwd=tmp_path, check=True)

    return out_file


def main() -> None:
    parser = argparse.ArgumentParser(description="YouTube Tekrar — Yerel Terminal Aracı")
    parser.add_argument("url", nargs="?", help="YouTube video bağlantısı")
    parser.add_argument("--start", help="Başlangıç süresi (ör. 00:30)")
    parser.add_argument("--end", help="Bitiş süresi (ör. 05:00)")
    parser.add_argument("--repeat", "-r", type=int, help="Tekrar sayısı")
    parser.add_argument("--format", "-f", choices=["mp3", "mp4"], help="Çıktı formatı (mp3 veya mp4)")
    parser.add_argument("--output", "-o", default=".", help="Kayıt klasörü (varsayılan: mevcut klasör)")
    args = parser.parse_args()

    yt_dlp_bin, ffmpeg_bin = resolve_dependencies()

    url = args.url or input("YouTube linki: ").strip()
    if not url:
        print("Geçerli bir link girilmedi.")
        sys.exit(1)

    print("Video bilgisi alınıyor...")
    title, duration = get_video_info(yt_dlp_bin, url)
    print(f"Video: {title} ({format_clock(duration)})")

    if args.start or args.end:
        mode = "range"
        start_sec = parse_clock(args.start or "00:00")
        end_sec = parse_clock(args.end) if args.end else duration
    elif args.url and args.repeat and args.format:
        mode = "full"
        start_sec, end_sec = 0, duration
    else:
        choice = input("Süre [1: Videonun tamamı, 2: Dakika aralığı] (1): ").strip() or "1"
        if choice == "2":
            mode = "range"
            start_sec = parse_clock(input("Başlangıç (dk:sn, ör. 00:00): ").strip() or "00:00")
            end_sec = parse_clock(input(f"Bitiş (dk:sn, maks {format_clock(duration)}): ").strip())
        else:
            mode = "full"
            start_sec, end_sec = 0, duration

    if mode == "range" and (end_sec is None or end_sec <= start_sec):
        print("Bitiş süresi başlangıçtan büyük olmalıdır.")
        sys.exit(1)

    clip_sec = (end_sec - start_sec) if (mode == "range" and end_sec) else duration

    if args.repeat:
        repeats = args.repeat
    else:
        repeats = int(input("Kaç tekrar (1): ").strip() or "1")
    if repeats < 1:
        print("Tekrar sayısı en az 1 olmalıdır.")
        sys.exit(1)

    print(f"Toplam süre: {format_total_duration(clip_sec * repeats)}")

    fmt = args.format or (input("Format [mp3 / mp4] (mp3): ").strip().lower() or "mp3")
    if fmt not in ("mp3", "mp4"):
        print("Format yalnızca mp3 veya mp4 olabilir.")
        sys.exit(1)

    print("Hazırlanıyor...")
    out_file = process_media(yt_dlp_bin, ffmpeg_bin, url, title, mode, start_sec, end_sec, repeats, fmt, Path(args.output))
    print(f"İndirildi: {out_file.resolve()}")


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("\nİptal edildi.")
        sys.exit(130)
    except Exception as exc:
        print(f"Hata: {exc}", file=sys.stderr)
        sys.exit(1)
