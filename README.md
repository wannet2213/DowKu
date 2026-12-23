<img src="design/dowku.svg" width="72" alt="Logo Dowku">

# Dowku — Pengunduh video, audio, dan gambar untuk Android

Dowku membantu kamu menyimpan video, musik, foto, dan playlist dari tautan ke perangkat Android. Tempel tautan atau pilih **Bagikan → Dowku**, lalu pilih media, format, dan resolusi yang tersedia.

**Android media downloader** for videos, audio, photos, and playlists. Dowku supports Android's share menu, desktop browser cookie imports, parallel downloads, pause and resume, and dark mode.

**[Unduh APK Dowku](https://github.com/wannet2213/DowKu/releases/latest)** · **[Laporkan masalah](https://github.com/wannet2213/DowKu/issues)**

## Instalasi

Dowku mendukung **Android 11 (API 30) ke atas**. Unduh salah satu APK dari GitHub Releases dan buka file tersebut di perangkat. Jika Android meminta izin, izinkan instalasi dari browser atau pengelola file yang sedang kamu gunakan. Aktifkan notifikasi Dowku untuk melihat progres dan pemberitahuan selesai.

| APK | Perangkat |
| --- | --- |
| `arm64-v8a` | Sebagian besar ponsel dan tablet Android |
| `armeabi-v7a` | Perangkat ARM 32-bit |
| `x86` atau `x86_64` | Emulator dan perangkat dengan arsitektur Intel atau AMD yang sesuai |
| `universal` | Semua arsitektur di atas, dengan ukuran APK lebih besar |

## Cara menggunakan Dowku

1. Tempel tautan di Beranda, lalu ketuk **Periksa tautan**. Dari YouTube, Instagram, browser, atau aplikasi lain, pilih **Bagikan → Dowku**. Dowku membuka popup kecil di atas aplikasi asal dan langsung memeriksa tautan.
2. Pilih video, audio, atau gambar beserta format dan resolusinya. Jika muncul **Daftar media**, tandai item yang diinginkan atau ketuk **Pilih semua**. Gunakan **Format** pada item untuk memilih kualitasnya sendiri.
3. Ketuk **Unduh pilihan** atau tombol unduh pada daftar. Popup menutup setelah unduhan masuk antrean.
4. Buka tab **Unduhan** untuk melihat progres. Menu setiap unduhan memuat tindakan yang tersedia, seperti **Jeda**, **Lanjutkan**, **Batalkan**, atau **Coba lagi**.

File tersimpan di `Download/Dowku/Video`, `Download/Dowku/Gambar`, `Download/Dowku/Audio`, atau `Download/Dowku/Lainnya`, sesuai jenis hasil akhirnya. Di bagian **Riwayat**, ketuk **Pilih riwayat**, tandai entri di daftar, lalu ketuk **Hapus pilihan**. Untuk membersihkan seluruh riwayat, ketuk **Hapus semua riwayat**. Centang **Hapus juga file unduhan dari perangkat** pada konfirmasi jika ingin menghapus file yang terkait.

Untuk mengubah tampilan, buka **Pengaturan (⋮) → Tema** dan pilih **Terang**, **Gelap**, atau **Ikuti sistem**. Mulai Android 12, palet warna Dowku mengikuti warna sistem yang dipilih di pengaturan wallpaper dan gaya.

Untuk memakai sesi web milikmu, buka **Pengaturan (⋮) → Cookie situs → Tambah file**. Pilih satu atau beberapa file `cookies.txt` berformat Netscape. Satu file boleh memuat beberapa situs. Impor berikutnya menambahkan cookie baru dan memperbarui cookie dengan domain, jalur, serta nama yang sama. Cookie dari situs lain tetap tersimpan.

Pemeriksaan dari beranda dan popup **Bagikan → Dowku** memilih cookie sesuai situs. Cookie dapat digunakan oleh yt-dlp, serta oleh pemeriksaan web Threads dan Instagram. Daftar situs tersimpan tersedia di menu yang sama. Pilih **Hapus per situs** untuk menghapus satu sesi.

## Platform dan media yang didukung

| Sumber | Media yang dapat ditampilkan |
| --- | --- |
| YouTube | Video, Shorts, playlist, gambar Komunitas, serta foto dan audio dari postingan yang dibagikan lewat feed Shorts |
| Instagram | Reels, foto, carousel, sesi web yang diimpor, dan trek yang disediakan lewat tautan audio atau data publik postingan |
| TikTok | Video, galeri foto, dan trek audio yang tersedia di data publik postingan |
| Facebook | Video dan foto dari postingan publik, termasuk tautan berbagi yang dapat dialihkan ke postingannya |
| Bilibili | Video dan media lain yang disediakan halaman atau ekstraktor |
| Threads | Foto, video, dan carousel yang tersedia lewat halaman publik atau sesi web Threads yang diimpor |
| WeTV | Video dari tautan episode publik tanpa DRM. Kualitas mengikuti stream yang tersedia. |
| Situs web dan tautan file | Video, audio, atau gambar yang disediakan melalui URL langsung, halaman web, atau ekstraktor yt-dlp |

Untuk mengambil audio dari postingan foto YouTube, gunakan tautan lengkap yang dibagikan lewat feed **Shorts**. Untuk Instagram, tempel tautan halaman audio (`/reels/audio/…`) jika tautan postingan hanya menampilkan gambar.

Dowku menampilkan format dan resolusi berdasarkan pilihan yang tersedia pada sumber. Video dapat disimpan dalam format seperti **MP4, WebM, atau MKV**. Audio dapat disimpan dalam format sumber atau dikonversi ke **MP3, M4A, Opus, FLAC, atau WAV**. Untuk foto dan galeri, Dowku mencari versi terbaik yang tersedia dan mempertahankan format serta rasio gambar sumber yang dipilih.

Setiap item playlist atau galeri masuk ke antrean secara terpisah. Gunakan **Format terbaik** untuk mengikuti kualitas yang tersedia pada tiap item, atau **Audio MP3** untuk mengonversi item yang menyediakan audio.

Ketersediaan media, resolusi, dan foto tanpa potongan bergantung pada file yang disediakan platform dan dukungan ekstraktornya. Media yang dilindungi DRM berada di luar cakupan. Gunakan Dowku untuk menyimpan media yang kamu miliki atau diizinkan untuk diunduh. Daftar ekstraktor yt-dlp mencakup lebih banyak situs dan dapat berubah. [Daftar situs yt-dlp](https://github.com/yt-dlp/yt-dlp/blob/2026.12.06/supportedsites.md)

## Cara kerja

1. **Pemeriksaan tautan.** Dowku memeriksa URL dan pengalihan untuk mengenali file langsung. Untuk beberapa jenis postingan, Dowku membaca galeri publik atau halaman embed agar setiap media dapat dipilih. Untuk halaman lain, yt-dlp mencari video, audio, format, dan playlist.
2. **Jalur cadangan.** Jika hasil utama gagal atau galeri belum lengkap, Dowku mencoba sumber publik lain bila tersedia. Jalur ini mencakup pemutar HTML, Open Graph, JSON-LD, dan ekstraktor Lux untuk Instagram, Facebook, TikTok, serta Bilibili. Saat mengganti sumber untuk sebuah unduhan, Dowku memeriksa apakah item dan kualitas yang dipilih masih cocok.
3. **Transfer paralel.** Maksimal dua file berjalan bersamaan. Unduhan HTTP langsung dapat memakai hingga empat koneksi saat server mendukung HTTP Range dan menyediakan identitas file yang bisa divalidasi. Untuk HLS atau DASH, yt-dlp dapat mengambil hingga tiga fragmen sekaligus.
4. **Jeda dan lanjutkan.** Dowku menggunakan kembali data parsial jika format serta server mengizinkannya. Saat server mengabaikan Range atau identitas file belum bisa divalidasi, transfer dapat dimulai dari awal.
5. **Pemrosesan dan penyimpanan.** FFmpeg menggabungkan stream video dan audio atau mengonversi audio jika diperlukan. Dowku memproses unduhan di perangkat dan menyimpan hasil melalui MediaStore. Permintaan jaringan menuju platform, server media, atau CDN sumber.

## Build dari kode sumber

Siapkan **JDK 17** dan **Android SDK 36**, lalu atur `ANDROID_HOME` atau `sdk.dir` sesuai lokasi SDK.

```sh
git clone https://github.com/wannet2213/DowKu.git
cd DowKu
./gradlew :app:assembleDebug :app:lintDebug
```

APK debug tersedia di `app/build/outputs/apk/debug/`. Ekstraktor Lux sudah dibundel untuk empat arsitektur. Untuk membangun ulang, pasang Go 1.26.3 dan Python 3, lalu jalankan `./tools/lux/build.sh` sebelum Gradle.

## Referensi dan lisensi

- Referensi Android untuk pemilihan format dan penggabungan stream. [Seal](https://github.com/JunkFood02/Seal)
- Referensi pemeriksaan HTTP Range, validasi file, dan pengelolaan unduhan per bagian. [Mister Download Manager](https://github.com/anefzaoui/misterdownloadmanager)
- Mesin ekstraksi utama. Dowku membundel yt-dlp 2026.12.06 dengan penyesuaian untuk halaman episode WeTV dan cakupan host cookie impor. SHA-256 arsipnya `6f2ef097645a6f722e49c7afaadc098fef2f9e629a0d3f6c28fb4468089b2e5b`. [Rilis dan kode sumber yt-dlp](https://github.com/yt-dlp/yt-dlp/releases/tag/2026.12.06) · [Patch WeTV](tools/ytdlp/wetv-episode-metadata.patch) · [Patch cakupan cookie](tools/ytdlp/host-only-cookies.patch)
- Guava menyediakan pengelompokan domain berdasarkan Public Suffix List. [Lisensi Guava](app/src/main/assets/licenses/guava-LICENSE.txt)
- Runtime Python, QuickJS, dan FFmpeg dari youtubedl-android 0.18.1. [Rilis dan kode sumber youtubedl-android](https://github.com/yausername/youtubedl-android/releases/tag/0.18.1) · [Petunjuk build FFmpeg](https://github.com/yausername/youtubedl-android/blob/0.18.1/BUILD_FFMPEG.md)
- Ekstraktor cadangan Lux 0.24.1. Skrip build Dowku memuat penyesuaian yang digunakan saat membundelnya. [Kode sumber Lux](https://github.com/iawia002/lux/tree/v0.24.1) · [Skrip build Dowku](tools/lux/build.sh)

Kode aplikasi Dowku didistribusikan dengan GPL-3.0. Komponen pihak ketiga mengikuti lisensi masing-masing. [Lisensi Dowku](LICENSE) · [Pemberitahuan lisensi komponen](app/src/main/assets/licenses)
