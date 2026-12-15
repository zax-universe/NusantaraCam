# NSC Nusantara Cam

[English](./README_EN.md) | [简体中文](./README_CN.md) | [日本語](./README_JA.md)

NSC adalah aplikasi kamera dan pengolah foto/video untuk Android. Aplikasi ini menggunakan Camera2 untuk capture, Jetpack Compose untuk antarmuka, dan pemrosesan GPU untuk sejumlah alur gambar. Nama proyek Gradle adalah `NusantaraCam`; label aplikasi default adalah `NSC`.

Fitur yang tersedia bergantung pada kemampuan kamera, sensor, codec, versi Android, dan varian aplikasi. Perangkat harus memiliki kamera; autofocus bersifat opsional. Aplikasi menyertakan native library untuk `arm64-v8a`.

## Fitur

### Kamera dan kontrol capture

Aplikasi menyediakan mode foto dan video. Mode Professional pada foto menawarkan capture RAW hanya jika kamera aktif melaporkan output RAW yang dapat digunakan. Capture RAW ditangani melalui Camera2 dan disimpan sebagai DNG. Mode Professional tidak tersedia pada kamera yang tidak mendukung RAW.

Kontrol mencakup ISO dan shutter manual, kompensasi exposure saat auto exposure aktif, autofocus atau jarak fokus manual, pilihan metering, serta flash. Rentang kontrol dibatasi oleh kemampuan kamera. Point AF dan area metering hanya digunakan jika kamera mendukung region terkait. Video menggunakan torch; pilihan single flash berlaku untuk foto. Mode portrait belum tersedia secara umum.

### RAW dan pemrosesan multi-frame

Alur RAW mengembangkan berkas DNG dan menyediakan RAWmax serta mode resolusi tinggi pada kamera dan format yang mendukungnya. Penggabungan RAW multi-frame dibatasi hingga 20 frame. Bracketing exposure opsional memerlukan sedikitnya dua frame. Dukungan bergantung pada output RAW kamera, format sensor, dan metadata yang tersedia.

Pemrosesan mencakup denoising yang dituning berdasarkan noise/SNR dan sharpening. Hasilnya bergantung pada metadata dan model noise yang tersedia. Output dapat memakai Lanczos-3 pada skala 1–2×, atau MGC RAISR pada 2× tetap. RAISR adalah pembesaran perangkat lunak dan dapat kembali ke Lanczos-3 bila prosesnya gagal.

Render HDR dan capture dengan exposure bracket merupakan jalur berbeda. Penempelan gainmap Ultra HDR JPEG memerlukan Android 14 (API 34) atau lebih baru. Ekspor sidecar HDR dari RAW memiliki batasan jalur render tambahan; SDR tetap dapat disimpan jika keluaran HDR tidak berhasil.

### LUT dan color recipe

LUT dapat diimpor dari tabel 3D `.cube`, `.plut`, gambar PNG berformat HALD atau unwrapped-cube, serta XMP Adobe Camera Raw yang memuat RGBTable 3D. Parser `.cube` tidak mendukung LUT 1D. Berkas PNG atau XMP lain yang tidak sesuai struktur tersebut tidak otomatis menjadi LUT yang dapat digunakan.

Pratinjau LUT dan penyesuaian warna dirender secara langsung. Pratinjau dapat menyederhanakan beberapa efek spasial. Color recipe mencakup pengaturan tonal dan warna, kurva, color grading, serta efek seperti vignette, grain, bloom, red halation, dan chromatic aberration.

Profil kurva dan gamut warna penting saat menggunakan LUT video Log. LUT video harus cocok dengan profil Log yang dipilih; ketidakcocokan dapat membatalkan LUT aktif. Video Log dan ekspor efek video bergantung pada dukungan kamera dan codec perangkat. Ekspor LUT baked `.cube` atau HALD PNG tidak menyertakan efek spasial/tekstur dan sharpness yang tidak dapat direpresentasikan sebagai LUT 3D.

### Motion Photo dan video

Motion Photo merekam klip pendek di sekitar pengambilan foto. Format keluaran diarahkan berdasarkan produsen, termasuk format Oplus, Vivo, Huawei/Honor, dan format Google/XMP umum. Pemutaran dan kompatibilitas kontainer bergantung pada perangkat lunak galeri dan codec. Bila perekam klip tidak siap, capture dapat menghasilkan foto saja. Motion Photo tidak digunakan bersama JPG Max atau multiple-exposure capture.

Perekaman video menyimpan MP4 dan menyediakan pilihan codec, resolusi, frame rate, dan rasio aspek sesuai kemampuan kamera serta perangkat. Galeri dapat memutar video dan Motion Photo. Editor video dapat menerapkan LUT/color recipe dan mengekspor MP4 terpisah; ekspor efek memerlukan Android 12 (API 31) atau lebih baru. Resolusi yang ditawarkan tetap bergantung pada ukuran sumber dan codec, dan ekspor dapat gagal bila perangkat tidak mendukung kombinasi tersebut.

### Galeri, impor, dan ekspor

Galeri menampilkan media aplikasi dan, dengan izin media yang sesuai, media dari galeri sistem. Foto atau video dapat dipilih melalui pemilih berkas Android. Berkas RAW yang dikenali dapat dikembangkan untuk pratinjau, tetapi dukungan impor tidak mencakup semua format RAW atau semua jenis gambar.

Edit foto disimpan sebagai metadata di salinan yang dikelola aplikasi; menyimpan edit dari item galeri sistem terlebih dahulu mengimpornya ke penyimpanan aplikasi. Ekspor foto menggunakan JPEG secara default. HEIC memerlukan Android 9 (API 28) atau lebih baru dan encoder HEIC perangkat; jika tidak tersedia atau gagal, aplikasi kembali ke JPEG. JPEG 4:4:4 juga bergantung pada encoder native. Ekspor DNG hanya tersedia untuk item RAW dengan sumber DNG yang dapat digunakan.

Ekspor video menghasilkan MP4 baru dan tidak menimpa sumber. Ukuran keluaran serta codec H.264/H.265 bergantung pada dimensi sumber, versi Android, dan kemampuan encoder perangkat. Pilihan resolusi tinggi, termasuk 4K atau 8K, tidak dijamin tersedia atau berhasil pada setiap perangkat.

### Depth blur, stabilisasi, dan Phantom

Efek bokeh foto menggunakan estimasi depth relatif dari Depth Anything V3 yang diunduh saat diperlukan (sekitar 55 MB), atau sumber matte potret. Estimasi relatif ini membantu membuat blur latar simulasi; hasilnya bergantung pada adegan dan model, bukan pengukuran depth presisi. Pemrosesan mencoba GPU bila tersedia dan dapat beralih ke CPU. Apple Depth Pro 2 opsional berukuran sekitar 194 MB, tidak tersedia pada varian Google, dan lisensinya membatasi penggunaan pada riset/akademik nonkomersial.

EIS+ adalah fitur terpisah dari bokeh. Jalur ini memerlukan kamera belakang, giroskop, metadata kalibrasi dan timestamp yang sesuai, serta jalur video YUV. Deteksi konflik stabilisasi Camera HAL dapat menonaktifkannya. Stabilisasi foto hanya memengaruhi viewfinder, bukan berkas foto yang disimpan.

Phantom memantau foto terbaru yang memenuhi syarat setelah disimpan oleh aplikasi kamera sistem, lalu menerapkan look yang dipilih. Phantom bukan jalur capture kamera langsung. Fitur ini memerlukan izin overlay dan akses semua berkas, memproses folder kamera tertentu saat antarmuka kamera NSC tidak berada di depan, dan tidak tersedia pada varian Google. Perilaku kamera dan penyimpanan berbeda antarperangkat.

### AI Color Match

Galeri menyediakan pencocokan warna satu foto terhadap gambar referensi menggunakan model ColorFM-L yang diunduh dan dijalankan secara lokal setelah pemasangan. Fitur ini dibatasi pembelian. Model sekitar 62 MB dan bobotnya berlisensi CC BY-NC 4.0 (nonkomersial). Proses ini membuat LUT untuk foto terkait. Berbagi gambar ke aplikasi untuk menerapkan LUT yang sudah ada merupakan alur terpisah.

## Konfigurasi RAW

Templat tuning menjelaskan pengaturan frame count, pemrosesan RAW, denoising, sharpening, dan skala keluaran. Salin templat, sesuaikan nilainya, lalu impor berkas UTF-8 `.jsonc` melalui pengaturan RAW/Professional di aplikasi.

- [Templat tuning RAW bahasa Inggris](./docs/examples/raw-tuning-template.en.jsonc)
- [Templat tuning RAW bahasa Mandarin](./docs/examples/raw-tuning-template.zh-CN.jsonc)
- [Panduan tuning RAW dan pencitraan](./docs/photon-core-imaging-tuning.md)

Nilai dapat ditetapkan secara umum dan ditimpa berdasarkan kelompok ukuran sensor atau Camera ID. Rentang nilai dan perilaku fallback dijelaskan dalam templat serta panduan.

## Persyaratan dan build

Konfigurasi proyek menetapkan `minSdk 26` (Android 8.0), `compileSdk 36`, dan `targetSdk 36`. Build memakai Gradle Wrapper 8.13, Android Gradle Plugin 8.13.2, JDK 21 untuk toolchain Gradle, dan target bytecode Java/Kotlin 17. NDK 29.0.14206865 serta CMake 3.22.1 diperlukan untuk native library. Pasang Android SDK Platform 36 dan komponen NDK/CMake tersebut melalui Android Studio SDK Manager atau Android SDK Manager.

Untuk membuat dan memasang build debug varian default:

```bash
./gradlew :app:assembleDefaultDebug
./gradlew :app:installDefaultDebug
```

Build debug menambahkan akhiran `.debug` pada application ID. Untuk varian lain, gunakan nama flavor yang tersedia (`dev`, `google`, `default`, `samsung`, atau `meitu`), misalnya `./gradlew :app:assembleGoogleDebug`.

Untuk build release lokal, sediakan kredensial signing melalui properti Gradle berikut sebelum menjalankan task release:

```text
RELEASE_STORE_FILE
RELEASE_STORE_PASSWORD
RELEASE_KEY_ALIAS
RELEASE_KEY_PASSWORD
```

Contoh task release yang juga digunakan workflow CI:

```bash
./gradlew :app:assembleDefaultRelease
./gradlew :app:assembleSamsungRelease
./gradlew :app:assembleMeituRelease
```

Workflow CI menandatangani APK release menggunakan keystore dan rahasia GitHub Actions. Jangan menyimpan keystore atau kata sandinya dalam repositori.

## Kontribusi

Perubahan kode, dokumentasi, dan laporan bug dapat diajukan melalui issue atau pull request di hosting repositori. Sertakan langkah reproduksi, versi Android, model perangkat, serta informasi kamera atau codec yang relevan. Hapus data pribadi seperti lokasi dan metadata foto sebelum melampirkan berkas contoh.

## Lisensi

Berkas [`LICENSE`](./LICENSE) memuat teks Apache License 2.0 dan atribusi hak cipta kepada Hinnka serta kontributor Photon Camera. Bagian kode turunan PhotonCamera yang dicakup GPLv3 tetap tunduk pada persyaratan dan atribusi GPLv3 yang berlaku; README ini mencatat atribusi ke [eszdman/PhotonCamera](https://github.com/eszdman/PhotonCamera). Komponen pihak ketiga, model, font, LUT, dan aset dapat memiliki lisensi atau pemberitahuan tersendiri. Periksa pemberitahuan yang menyertai tiap komponen sebelum mendistribusikan ulang.
