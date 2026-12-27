# Muse Account Manager

Dashboard lokal untuk mengelola hingga 100 profil Muse sebagai catatan/metadata. Aplikasi ini **tidak** membuat akun, melakukan login otomatis, menyimpan password/token, mengisolasi sesi browser, atau mengakali batas layanan Meta.

## Fitur
- 100 slot profil terpisah
- Label, email pengenal (opsional), catatan, dan status manual
- Pencarian dan filter
- Penyimpanan lokal di perangkat melalui localStorage
- Ekspor/impor cadangan JSON
- Tema gelap/terang dan layout responsif
- PWA installable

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
Data profil disimpan di browser/perangkat. Jangan masukkan password, kode verifikasi, cookie, atau token Meta ke aplikasi ini.