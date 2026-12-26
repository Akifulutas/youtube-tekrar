# YouTube Tekrar

Ultra minimalist YouTube kesme, tekrarlama (loop) ve MP3/MP4 indirme aracı — **GitHub Actions** + **GitHub Pages** + yerel terminal (`ytloop.py`).

## 1. GitHub Actions ile Buluttan Kullanım

1. Repo içindeki **Actions → YouTube Tekrar → Run workflow** ekranını aç (veya GitHub Pages arayüzünü kullan).
2. YouTube linkini, süreyi (`full` / `range`), tekrar sayısını ve formatı (`mp3` / `mp4`) gir.
3. İşlem bittiğinde **Artifacts** bölümünden hazır dosyanı indir.

> **Önemli not (YouTube bot kısıtlaması):** YouTube, GitHub Actions veri merkezi IP'lerinden gelen kimlik doğrulamasız indirmelerde *"Sign in to confirm you're not a bot"* hatası verebilir. Gerekirse kendi `cookies.txt` içeriğini **Settings → Secrets and variables → Actions → `YT_COOKIES`** olarak ekleyebilirsin (çerez dosyası repoya yazılmaz, yalnızca çalışma anında geçici olarak kullanılır ve hemen silinir).

## 2. Kendi Bilgisayarında Yerel Kullanım (Ev İnternetinle)

Bilgisayarında `yt-dlp` ve `ffmpeg` kuruluysa ek kurulum olmadan doğrudan çalıştırabilirsin:

```bash
# İnteraktif kullanım
python3 ytloop.py

# Tek satırda hızlı kullanım
python3 ytloop.py "https://youtu.be/VIDEO_ID" --mode range --start 0:30 --end 2:00 --repeat 10 --format mp3
```
