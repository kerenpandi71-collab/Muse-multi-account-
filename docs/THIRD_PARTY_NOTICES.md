# Third-party notices

## libadb-android 3.1.1
Source vendored under `io/github/muntashirakon/adb/` (both source copies),
from https://github.com/MuntashirAkon/libadb-android tag 3.1.1.
Dual-licensed GPL-3.0-or-later OR Apache-2.0; this project elects
**Apache-2.0** (see `LICENSE-libadb-Apache-2.0.txt`).
Local modifications: androidx.annotation annotations stripped;
BouncyCastle calls replaced with JCE (HKDF-SHA256 via HmacSHA256,
AES-128-GCM via Cipher, Base64 via android.util.Base64).

## spake2-java 2.2.1 (spake2-android)
Java wrapper vendored under `io/github/muntashirakon/crypto/spake2/`,
native `libspake2.so` (arm64-v8a) bundled unmodified from the
official AAR, from https://github.com/MuntashirAkon/spake2-java
tag 2.2.1. Licensed **LGPL-3.0** (see `LICENSE-spake2-LGPL-3.0.txt`);
used as a separate dynamically-loaded library.

## Conscrypt Android 2.5.3
Bundled unmodified from Maven Central
`org.conscrypt:conscrypt-android:2.5.3` (classes.jar in
`android/app/libs/`, `libconscrypt_jni.so` arm64-v8a in jniLibs).
Required by libadb pairing: platform Conscrypt on Android 15 GSI does
not expose `exportKeyingMaterial`, so pairing failed with
`SSLException: NoSuchMethodException`. Licensed **Apache-2.0**.

## codex-go (inspirasi arsitektur virtual display)
Virtual-display upgrade v7.5 was inspired by studying
https://github.com/chongyangzhang92-hub/codex-go (Apache-2.0,
Copyright (c) 2026 codex go): flag ladder tiers, adaptive preview
pacing, geometry/density approach and honest FPS probing. No
codex-go source code was copied; the implementation here is a
clean rewrite in this project's own classes. Apache-2.0 license
text: see `LICENSE-libadb-Apache-2.0.txt` (same license).
