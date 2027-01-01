# Muse Account Manager

Dashboard lokal untuk mengelola hingga 100 profil Muse. Login dilakukan manual melalui situs resmi Muse dari Meta di https://muse.ai/. Aplikasi tidak membuat akun, mengotomatisasi login, membaca/menyimpan password atau kode verifikasi, maupun melewati pembatasan layanan.

## Fitur
- 100 slot profil terpisah dengan sesi WebView Android terisolasi jika didukung System WebView
- Label, email pengenal (opsional), catatan, dan status manual
- Pencarian dan filter
- Penyimpanan lokal di perangkat melalui localStorage
- Ekspor/impor cadangan JSON
- Tema gelap/terang dan layout responsif
- PWA installable
- Android Control Bridge: terminal daemon ADB UID 2000 + Termux terintegrasi asli (Python/Git/pkg) + workspace bangun aplikasi ChatGPT (pairing token, HTTPS pinning, STOP; lihat docs/ANDROID_CONTROL_BRIDGE.md). Virtual display dihapus di v7.7 atas permintaan pengguna.

## Jalankan
```bash
npm install
npm run dev
```

## Build web
```bash
npm run build
```

## Build Android
Workflow GitHub Actions `Android APK` akan membuat APK debug dan menyimpannya sebagai artifact pada setiap push ke `main` atau saat dijalankan manual. APK debug cocok untuk pengujian pribadi, bukan distribusi Play Store.

## Privasi
Metadata profil disimpan di browser/perangkat. Kredensial login ditangani langsung oleh halaman resmi Muse; jangan menyalin password, kode verifikasi, cookie, atau token ke catatan aplikasi.