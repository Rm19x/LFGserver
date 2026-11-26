# LAN File & Gallery Server

Server lokal berbasis HTTP di port **1901** menggunakan Android `Foreground Service` , dipasangkan dengan pemindai jaringan Python  untuk akses dari **Termux** maupun **PC** di jaringan Wi-Fi/LAN yang sama.

## Informasi Utama
* **Port Server:** `1901` (`http://<IP-HP2>:1901`)
* **PIN Akses Web:** `1919` (menggunakan *session cookie*)
* **Folder Sampah Internal:** `/trashbyramdanganteng` (mendukung *restore*, hapus permanen per item, dan kosongkan sampah)
* **Izin Penting di `AndroidManifest.xml`:** `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `WAKE_LOCK`, `CAMERA` (untuk fitur ambil foto jarak jauh), izin *foreground service*, notifikasi, dan penyimpanan/media.

## Fitur Utama
* **Manajemen File & Galeri:**
  * Jelajah folder & file, *thumbnail* foto otomatis, tampilan *Timeline* (`Tahun → Bulan → Hari`), pengelompokan sesi waktu, serta **Mode Kiosk**.
  * Filter orientasi foto (*Portrait*, *Landscape*, *Square*) dan pengurutan (nama, ukuran terbesar, terlama, terbaru).
  * Penampil file teks/log/JSON serta daftar isi arsip `.zip`.
  * *Upload* multi-file / *drag-and-drop* dengan *progress bar* dan opsi penamaan otomatis `YYYYMMDD_HHMMSS`.
  * *Batch* unduh arsip `.zip` *on-the-fly* dan **Hapus Terpilih** massal (masuk ke `/trashbyramdanganteng`).
  * Pembersih file kosong / `.tmp` / folder kosong (dengan pratinjau) dan *rename* massal (dengan pratinjau).
* **Analisis & Media:**
  * Deteksi duplikat foto persis (**SHA-256**) dan foto mirip visual (**dHash**).
  * Konversi format gambar (`JPG`, `WEBP`, dll.) dan pemutaran video (`HTTP 206 Partial Content` *range seek*) serta audio langsung di browser.
* **Kontrol Jarak Jauh & Telemetri HP #2:**
  * Kontrol senter/torch (`ON`/`OFF`), kirim pengumuman ke layar/notifikasi HP #2, dan ambil foto jarak jauh (jika izin `CAMERA` aktif dan kamera tidak dipakai aplikasi lain).
  * Pantauan baterai, suhu, status *thermal throttling* otomatis, sisa RAM, penyimpanan, serta riwayat sampel berkala.
  * Tema **Gelap**, **Terang**, dan **Kontras Tinggi** (tersimpan di `localStorage`) serta pembaruan otomatis IP lokal di notifikasi saat jaringan berubah.

## Menjalankan & Menguji
1. **Di HP #2:**
   * *Build* dan instal APK dari Android Studio (`ServerService.kt` + `AndroidManifest.xml`).
   * Berikan izin *runtime* yang diperlukan (penyimpanan/media, notifikasi, dan kamera).
   * Atur penggunaan baterai aplikasi ke **Tidak dibatasi** agar *service* tidak mudah dihentikan sistem saat di latar belakang.
   * Jalankan aplikasi hingga notifikasi **LAN Server :1901 Aktif** muncul.
2. **Di Termux / PC:**
   * Pastikan berada di jaringan Wi-Fi/LAN yang sama dengan HP #2.
   * Jalankan skrip pemindai Python (`scanner_1901.py`) untuk mendeteksi perangkat aktif di port `1901`.
   * Buka alamat yang tampil di browser lalu masuk menggunakan PIN **`1919`**.

## Catatan Troubleshooting Cepat
* **APK terhenti di latar belakang:** Cek kembali pengaturan baterai HP #2 ke **Tidak dibatasi**, pastikan tidak ada pembatas latar belakang agresif, dan hindari membuka kamera bersamaan dengan aplikasi kamera lain saat memakai fitur *snap*.
* **Error baris 1 saat jalankan Python di Termux:** Pastikan file `.py` hanya berisi kode Python murni tanpa sisa teks penjelasan, tanda kutip/markdown, atau karakter aneh di baris pertama; cek dengan `head -n 10 nama_file.py` dan `python -m py_compile nama_file.py`.
