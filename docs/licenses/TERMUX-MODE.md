# Mode Termux unduh-saat-diminta — atribusi lisensi

- PRoot 5.1.107.106 (fork termux/proot) — GPL-2.0.
  Source: https://github.com/termux/proot (tag v5.1.107.106),
  recipe: termux/termux-packages packages/proot.
  Dibundel sebagai lib/arm64-v8a/libproot.so + libproot-loader.so
  (DT_NEEDED libtalloc.so.2 diubah jadi libtalloc.so agar diekstrak
  sebagai native lib; tidak ada perubahan kode).
- libtalloc 2.6.0 — GPL-3.0. Source: samba.org, recipe termux-packages.
  Dibundel sebagai libtalloc.so.
- libandroid-shmem 0.7 — BSD-3-Clause. Recipe termux-packages.
  Dibundel sebagai libandroid-shmem.so.
- Bootstrap Termux aarch64 TIDAK dibundel; diunduh saat pengguna
  mengaktifkan, dari rilis resmi termux/termux-packages
  bootstrap-2026.12.27-r1+apt.android-7, diverifikasi SHA-256
  92cdf1e22687cf116b5d8faac6748c47afc3ebd29ec3d7e8c7502a107aa46554.
  Lisensi paket di dalamnya ada di share/LICENSES bootstrap.
