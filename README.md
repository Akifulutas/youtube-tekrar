# YouTube Tekrar

Ultra minimalist tek sayfalık YouTube kesme, tekrarlama (loop) ve MP3/MP4 indirme aracı + yerel yedek terminal betiği.

## Özellikler

- YouTube bağlantısı yapıştırıldığında video süresini otomatik algılar.
- **Videonun tamamı** veya **Dakika aralığı** (yazarak veya sürgü ile) seçimi.
- Tekrar sayısı girildiğinde toplam süreyi (saat/dakika) anında hesaplar.
- Yeniden kodlama yapmadan (`ffmpeg -c copy`) hızlıca **MP3** veya **MP4** olarak indirir.

## Yerel Yedek Kullanım (Kendi Bilgisayarında)

Bilgisayarında `yt-dlp` ve `ffmpeg` kuruluysa doğrudan terminalden çalıştırabilirsin (ek kurulum gerekmez):

```bash
# İnteraktif kullanım (soru-cevap)
python3 ytloop.py

# Tek satırda hızlı kullanım
python3 ytloop.py "https://youtu.be/VIDEO_ID" --start 0:30 --end 2:00 --repeat 10 --format mp3
```

### Aynı Web Arayüzünü Yerel Olarak Açma

```bash
npm install
npm start
# http://localhost:8080
```
