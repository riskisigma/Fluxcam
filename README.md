# FluxCam (POCO M6 Pro / Redmi Note 13 Pro 4G)

Aplikasi kamera Android kustom dengan transisi zoom mulus **0.6x (Ultrawide) ke 1x (Main)** menggunakan teknik *FoV-Matched Digital Crop Bridge + Cross-Fade Overlay*, **EIS aktif**, dukungan **Pinch-to-Zoom**, dan **rekam video MP4 + audio** tanpa terputus saat pindah lensa.

## Cara Build Jadi `.apk` Langsung dari HP (Tanpa PC)

### Opsi 1: Otomatis via GitHub Actions (Paling Praktis)
1. Ekstrak file `FluxCam-M6Pro.zip` di HP.
2. Buka [github.com](https://github.com) di browser HP, login, lalu buat **New Repository** (misal: `FluxCam`).
3. Upload seluruh isi folder proyek (pastikan folder `.github` ikut ter-upload) ke repository tersebut.
4. Buka tab **Actions** di repository GitHub Anda -> pilih workflow **Build FluxCam APK** -> tunggu ±2 menit sampai centang hijau.
5. Klik hasil build tersebut, scroll ke bagian **Artifacts**, lalu download **`FluxCam-M6Pro-APK`** (di dalamnya berisi `app-debug.apk` siap install).

### Opsi 2: Build Lokal di HP pakai AndroidIDE
1. Install **AndroidIDE** di HP.
2. Ekstrak `FluxCam-M6Pro.zip` ke penyimpanan internal.
3. Buka AndroidIDE -> **Open Project** -> arahkan ke folder `FluxCam`.
4. Tekan tombol **Run / Build** di toolbar atas untuk meng-compile dan meng-install `.apk` langsung ke HP.
