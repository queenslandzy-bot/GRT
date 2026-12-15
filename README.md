# APF Workbench (Android)

Membuka file `.apf` (Vector Unit) dari game milik Anda sendiri, mengekstrak tekstur jadi PNG,
dan repack. Kode orisinal; format APF dan tekstur dianalisis dari file `Assets.apf`
(lihat komentar di `Apf.kt` dan `TextureCodec.java`).

## Build lewat GitHub
1. Buat repo baru, upload seluruh isi folder ini (termasuk `.github/`).
2. Tab **Actions** → workflow **Build APK** (otomatis atau jalankan manual).
3. Unduh artifact `apf-workbench-debug`, pasang `app-debug.apk`.

## Cara pakai
1. Buka aplikasi, beri izin akses penyimpanan (folder `ApfWorkbench` dibuat otomatis).
2. Salin file `.apf` ke `/storage/emulated/0/ApfWorkbench/input/`.
3. Buka aplikasi → ketuk file APF → **Ekstrak ke PNG** (bisa difilter dengan kolom cari,
   misalnya `Car/Decal`).
4. PNG ada di `ApfWorkbench/work/<nama>/textures/…`. Edit, atau hapus lalu tempel PNG baru
   dengan nama yang sama. Ukuran berbeda akan diskalakan otomatis ke ukuran asli.
5. **Repack** → hasil di `ApfWorkbench/output/<nama>.apf`. Hanya PNG yang berubah sejak
   diekstrak yang diganti; repack selalu dari APF asli di folder `input`.
6. Backup APF asli, lalu salin hasilnya ke folder data game.

## Format tekstur yang didukung
8-bit (1), 2 kanal bertanda/normal map (3), RGBA8 (5), ETC1 (16), ETC2 RGB+A1 (35), ETC2 RGBA (36).
Encoder ETC ditulis sendiri (kualitas bagus, bukan setara encoder komersial).

## Belum diketahui
Sumber hash di header offset 0x08 belum ketemu, nilai lama dipertahankan. Jika game menolak
APF hasil modifikasi, kemungkinan di sini. Tekstur cube, model 3D, audio belum didukung.
