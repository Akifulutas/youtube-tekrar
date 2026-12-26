# Yasemin'in Kuran Tekrarlayıcısı

YouTube'daki bir Kuran kaydını (tamamını veya bir dakika aralığını) istediğin kadar tekrarlatıp MP3 ya da MP4 olarak telefona kaydeden, ekran kapalıyken de çalan sade Android uygulaması.

Her şey telefonda olur: sunucu, hesap, reklam ve ücret yoktur.

- 1–10 videoyu sıralayıp tek kayıtta birleştirme
- 1–500 tekrar, saniyesi saniyesine dakika aralığı
- Kütüphane: yeniden adlandırma, paylaşma, kaldığın yerden devam
- YouTube uygulamasından **Paylaş** ile doğrudan link gönderme

Android 7.0 ve üstü.

## Geliştirme

Gerekenler: JDK 17 veya 21 ve Android SDK 35 (en kolayı Android Studio).

```bash
cd android
./gradlew testDebugUnitTest      # birim testleri
tools/release.sh                 # test + imzalı APK + sertifika kontrolü
tools/release.sh --publish "Not" # ayrıca GitHub Release oluşturur
```

İmza bilgileri depoda tutulmaz. `android/keystore.properties` dosyasını oluştur (git yok sayar):

```properties
storeFile=/yol/kurantekrar-release.jks
storePassword=...
keyAlias=kurantekrar
```

Anahtar yoksa APK imzasız çıkar. Debug anahtarıyla imzalanmış bir APK kurulu uygulamayı güncelleyemez, bu yüzden bilerek ona düşülmez.

## YouTube indirmesi bozulursa

Uygulama hata alınca yt-dlp'yi kendisi güncellemeyi dener. Kalıcı çözüm yeni yt-dlp'yi APK'ya gömmektir:

```bash
uv run --python 3.12 android/tools/update-ytdlp.py
```

Betik resmi sürümü SHA-256 ile doğrular, hızlı açılması için önceden derler ve sürüm numarasını koda yazar. Sonra `versionCode` / `versionName` artırılıp yeni APK çıkarılır.

## Kod haritası

`android/app/src/main/java/com/yasemin/kurantekrar/`

| Dosya | Görevi |
|---|---|
| `MediaEngine.kt` | yt-dlp ile indirme, FFmpeg ile kesme/birleştirme/tekrar, kaydetme |
| `DownloadForegroundService.kt` | İndirmeyi arka planda yürütür, bildirim gösterir |
| `KuranPlaybackService.kt` | Media3 oynatıcı, kilit ekranı, kalınan yer |
| `LibraryRepository.kt` | Kütüphane kaydı (`kuran_library.json`) ve klasör taraması |
| `MainActivity.kt` | Tek ekran: Kütüphanem + Yenisini üret + oynatıcı |
| `TimeUtils.kt` | Süre, link ve dosya adı yardımcıları |
