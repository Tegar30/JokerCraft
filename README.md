# Local Server Launcher (Closed Beta)

Android Foreground Service + Chaquopy launcher untuk menjalankan server lokal Python pada `127.0.0.1` (port `3000`, `4000`, dan Admin UI `8080`) di proses terpisah (`:server`).

## Spesifikasi Versi
- **Gradle:** `8.11.1`
- **Android Gradle Plugin (AGP):** `8.7.3`
- **Kotlin:** `2.0.21`
- **Chaquopy:** `16.1.0` (Python `3.11`)
- **ABI:** `arm64-v8a`, `armeabi-v7a` (`minSdk 24`, `targetSdk 35`)
- **Dependensi pip:** `zstandard` (AES-128-CBC memakai `javax.crypto.Cipher` Android dengan `AES/CBC/NoPadding`)

> **Catatan Build CI untuk `zstandard`:**
> Jika suatu saat wheel `zstandard` untuk `armeabi-v7a` gagal diresolusi di GitHub Actions, ubah `abiFilters += listOf("arm64-v8a", "armeabi-v7a")` di `app/build.gradle.kts` menjadi `abiFilters += listOf("arm64-v8a")` saja (hampir semua HP Android modern memakai ARM64).

## Build APK lewat GitHub Actions
1. Push repositori ini ke repositori **GitHub Private** baru.
2. Buka tab **Actions** -> pilih workflow **Build Launcher APK** -> klik **Run workflow** (atau otomatis berjalan saat `push` ke `main`/`master`).
3. Secara default workflow membangun `assembleDebug`. Keempat secret keystore berikut bersifat **opsional** untuk build debug beta—jika belum diisi, workflow tetap sukses dan menghasilkan artifact debug APK (`local-server-launcher-apk`). Jika ingin `assembleRelease` bertanda tangan, tambahkan 4 Repository Secrets berikut:
   - `ANDROID_KEYSTORE_B64` (base64 file `.jks`)
   - `ANDROID_KEYSTORE_PASSWORD`
   - `ANDROID_KEY_ALIAS`
   - `ANDROID_KEY_PASSWORD`
4. Setelah selesai, unduh artifact **`local-server-launcher-apk`** dari halaman run workflow.

## Pengaturan Baterai Tanpa Batasan (Wajib untuk Tester)
Agar sistem Android (Samsung One UI, Xiaomi HyperOS/MIUI, Oppo ColorOS, Vivo FuntouchOS) tidak mematikan proses `:server` saat berpindah ke aplikasi lain:
1. Ketuk tombol **Baterai Tanpa Batasan** di layar utama Launcher.
2. Pilih **Unrestricted / Tidak dibatasi / Izinkan aktivitas latar belakang**.
3. Jika perlu di Xiaomi/Oppo/Vivo, aktifkan juga **Autostart** dan kunci aplikasi di Recent Apps.

## Alur Import ZIP untuk Tester
1. Siapkan paket `ace_server_full_<versi>.zip` (wajib untuk pemasangan pertama) atau `ace_server_code_<versi>.zip` (untuk update kode harian).
2. Di Launcher, ketuk **Import ZIP** lalu pilih file `.zip` dari penyimpanan HP.
3. Launcher memvalidasi path (anti Zip Slip) dan struktur paket, mencadangkan `offline_save.json` ke `filesDir/backups/`, menyimpan kode aktif lama di `server_code/previous`, lalu menyalakan ulang `:server`.
4. Jika port `3000`, `4000`, dan `8080` gagal aktif dalam 10 detik, Launcher otomatis mengembalikan `server_code/previous`.
5. Ketuk **Buka Admin UI** dan gunakan tombol **Salin PIN** di toolbar atas untuk masuk.
