# Neon Tron (2D Offline Kotlin)

Sıfır ağır oyun motoru, sıfır reklam, sıfır internet gerektiren ultra hafif (~1-2 MB) 2D Tron oyunu.

## Özellikler
- **Sabit 60 FPS:** Işık izleri arka planda tek bir katman (bitmap) üzerine artımlı çizildiği için oyun uzasa bile FPS düşmez.
- **2 - 8 Motor Seçeneği:** 1v1 düellodan 8 motorlu kaotik arenaya kadar dinamik boyutlanan harita:
  - 2 motor: `40×52`
  - 3 motor: `46×60`
  - 4 motor: `52×68`
  - 5 motor: `58×76`
  - 6 motor: `64×84`
  - 7 motor: `68×90`
  - 8 motor: `74×96`
- **Zeki Yapay Zeka (`KOLAY`, `ORTA`, `ZEKİ`):**
  - `ZEKİ` modda **Flood Fill (alan sayma)** + **çok kaynaklı Voronoi (alan hakimiyeti)** çalışır. Kendi çizgisinin içinde ölmez, çıkmaz sokaktan kaçar ve seni köşeye sıkıştırmaya oynar.
- **4 Yön Joystick + Swipe:** Alt kısımdaki sanal joystick/D-pad veya arena üzerinde parmak kaydırma. 180° ters yöne basıp anında ölme kilitlidir, ayrıca hızlı dönüşler için giriş tamponu (input buffer) vardır.

## GitHub Actions ile APK Derleme
Bilgisayarına Android Studio kurmana gerek yok:

1. GitHub'da yeni bir repository (depo) aç.
2. Bu klasörün içindeki **tüm dosya ve klasörleri** (gizli `.github` klasörü dahil!) deponun ana dizinine yükle / `git push` yap.
3. GitHub'da **Actions** sekmesine gir. `Build Android APK` iş akışı otomatik çalışır (~1-2 dakika sürer).
4. İşlem yeşil tik olunca içine gir, en alttaki **Artifacts** bölümünden **`NeonTron-APK`** dosyasını indir.
5. Zip'ten `app-debug.apk` dosyasını çıkarıp telefonuna kur ve oyna!
