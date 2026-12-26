# Ezberle

**[İndir / Download](https://github.com/Akifulutas/youtube-tekrar/releases/latest)** · [Türkçe](#türkçe) · [English](#english)

## Türkçe

Ezberlemek istediğin bölümü istediğin kadar tekrarlatan sade Android uygulaması. Bir YouTube videosunun tamamını veya bir dakika aralığını seç, kaç kez tekrarlanacağını söyle. Ezberle onu MP3 ya da MP4 olarak kaydeder ve ekran kapalıyken de çalar. Sure, şiir, konuşma, yabancı dil, şarkı sözü: ne öğreniyorsan.

- 1–10 videoyu sıralayıp tek kayıtta birleştirme
- 1–500 tekrar, saniyesi saniyesine dakika aralığı
- Kütüphane: yeniden adlandırma, paylaşma, kaldığın yerden devam
- YouTube'da **Paylaş** ile link gönderme, başka uygulamalardan ses ve video ekleme
- Türkçe ve İngilizce, açık ve koyu tema, telefon ve tablet

Her şey telefonunda olur: hesap, reklam ve takip yoktur. Uygulama yalnızca YouTube'a bağlanır, bir de indirme bozulursa indiriciyi güncellemek için GitHub'a.

### Kurulum

1. [Son sürümden](https://github.com/Akifulutas/youtube-tekrar/releases/latest) `Ezberle-arm64.apk` dosyasını indir. Android 7.0 ve üstü, 64 bit telefonlarda çalışır (son yıllardaki telefonların neredeyse hepsi).
2. Dosyayı aç. Android sorarsa tarayıcına "bilinmeyen uygulama yükleme" izni ver.
3. Güncellerken eski uygulamayı silme, yenisini üzerine kur.

Yalnızca kullanma hakkın olan videoları indir. İndirme, YouTube'un kullanım koşullarına veya ülkendeki telif kurallarına aykırı olabilir, sorumluluk sana aittir.

## English

A calm Android app that repeats the part you want to memorize, as many times as you need. Pick a whole YouTube video or a time range and a number of repeats. Ezberle (Turkish for "memorize") saves it as MP3 or MP4 and keeps playing with the screen off. Scripture, poems, speeches, languages, lyrics: whatever you are learning.

- Join 1–10 videos into one recording, in any order
- 1–500 repeats, time ranges exact to the second
- Library with renaming, sharing and resume
- Send links with **Share** in YouTube, or add audio and video from other apps
- English and Turkish, light and dark theme, phones and tablets

Everything happens on your phone: no account, no ads, no tracking. The app only connects to YouTube and, when a download breaks, to GitHub to update its downloader.

### Install

1. Download `Ezberle-arm64.apk` from the [latest release](https://github.com/Akifulutas/youtube-tekrar/releases/latest). It runs on 64-bit phones with Android 7.0 or newer (nearly every phone of recent years).
2. Open the file. If Android asks, allow your browser to install unknown apps.
3. To update, install the new version over the old one. Do not uninstall first.

Only download videos you have the right to use. Downloading may be against YouTube's terms or the copyright rules of your country, and is your own responsibility.

## Geliştirme / Development

JDK 17 veya 21 ve Android SDK 35 gerekir (en kolayı Android Studio).

```bash
cd android
./gradlew testDebugUnitTest          # birim testleri
./gradlew assembleShrunk             # yayınla aynı kod, emülatörde denemek için
tools/release.sh                     # test + imzalı APK + sertifika kontrolü
tools/release.sh --publish notlar.md # ayrıca GitHub Release oluşturur
```

İmza anahtarı ve parolası depoda tutulmaz. `android/keystore.properties` dosyasını oluştur (git yok sayar):

```properties
storeFile=/yol/anahtar
storePassword=...
keyAlias=ezberle
```

Sertifikanın SHA-256 değeri `android/signing-cert.sha256` içindedir ve `release.sh` her APK'yı onunla karşılaştırır. Anahtar yoksa APK imzasız çıkar. Bilerek debug anahtarına düşülmez, çünkü öyle bir APK kurulu uygulamayı güncelleyemez.

### YouTube indirmesi bozulursa

Uygulama hata alınca yt-dlp'yi kendisi güncellemeyi dener. Kalıcı çözüm yeni yt-dlp'yi APK'ya gömmektir:

```bash
uv run --python 3.12 android/tools/update-ytdlp.py
```

Betik resmi sürümü SHA-256 ile doğrular, hızlı açılması için önceden derler ve sürüm numarasını koda yazar. Sonra `versionCode` / `versionName` artırılıp yeni APK çıkarılır.

### Kod haritası

`android/app/src/main/java/app/ezberle/`

| Dosya | Görevi |
|---|---|
| `MediaEngine.kt` | yt-dlp ile indirme, FFmpeg ile kesme/birleştirme/tekrar, kaydetme |
| `DownloadForegroundService.kt` | İndirmeyi arka planda yürütür, bildirim gösterir |
| `PlaybackService.kt` | Media3 oynatıcı, kilit ekranı, kalınan yer |
| `LibraryRepository.kt` | Kütüphane kaydı (`library.json`) ve klasör taraması |
| `LibraryImporter.kt` | Başka uygulamalardan paylaşılan ses ve videoları ekler |
| `MainActivity.kt` | Tek ekran: Kütüphanem + Yenisini üret + oynatıcı |
| `TimeUtils.kt` | Süre, link ve dosya adı yardımcıları |

Metinler `res/values` (İngilizce) ve `res/values-tr` (Türkçe) içindedir, koda metin yazılmaz.

### Kullanılan yazılımlar / Third-party software

[youtubedl-android](https://github.com/JunkFood02/youtubedl-android) · [yt-dlp](https://github.com/yt-dlp/yt-dlp) · [FFmpeg](https://ffmpeg.org) · [AndroidX Media3](https://github.com/androidx/media)

### Lisans / License

[GPL-3.0](LICENSE). Kodu kullanabilir, değiştirebilir ve aynı lisansla dağıtabilirsin. / You may use, change and share the code under the same license.
