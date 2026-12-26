# YouTube Tekrar

Ultra minimalist 2 kademeli ses/video kesme, tekrarlama (loop) ve MP3/MP4 indirme web uygulaması + doğrudan YouTube linkiyle çalışan yerel terminal yedek aracı.

## Online Kullanım (Sıfır Ücret, Sıfır Bot Hatası)

1. Sayfadaki `yt1s.com.co` bağlantısından YouTube videonu veya sesini indir.
2. İndirdiğin MP3/MP4 dosyasını sayfaya yükle (süresi otomatik algılanır).
3. **Videonun tamamı** veya **Dakika aralığı** seç.
4. **Kaç tekrar** yaz (sağ tarafta toplam saat/dakika anında hesaplanır).
5. **MP3** veya **MP4** seçip **İndir** tuşuna bas.

## Yerel Terminal Yedeği (Kendi Bilgisayarında Doğrudan YouTube Linkiyle)

Bilgisayarında `yt-dlp` ve `ffmpeg` kuruluysa doğrudan terminalden YouTube linki vererek çalıştırabilirsin:

```bash
python3 ytloop.py
```
