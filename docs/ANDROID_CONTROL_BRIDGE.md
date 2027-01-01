# Android Control Bridge — Security and Integration Plan

## Update v7.8: reconnect ChatGPT sembuh (multi-token)

ChatGPT mengirim request paralel; token OAuth satu slot lama membuat
refresh satu request membunuh access token request lain sehingga
ChatGPT membaca 401 sebagai koneksi kedaluwarsa dan minta reconnect
berulang. v7.8 menyimpan set multi-token ChatGPT (maks 16 access
token 24 jam + 16 refresh token 30 hari, hash terenkripsi Keystore):
refresh/authorize tidak lagi membunuh token sesi paralel, retry
exchange authorization code dengan PKCE yang sama mengembalikan
pasangan token yang sama selama 5 menit, rate limit 600/menit
membalas 429 (bukan 401), respons /oauth/token no-store, dan audit
log mencatat alasan penolakan tanpa token. Pencabutan agent di panel
tetap membunuh semua tokennya. Token satu slot lama tetap diterima
dan dimigrasikan otomatis, jadi plugin ChatGPT tidak perlu pairing
ulang atau ganti URL.

## Update v7.7: virtual display dihapus, Termux asli buat ChatGPT

Atas permintaan pengguna semua virtual display Muse Manager dihapus:
tidak ada lagi layar kedua, slot agent, preview melayang, kontrol UI/
aksesibilitas, screenshot/OCR layar, lock/launch/input/batch. Yang
tetap: 100 profil WebView, bridge pairing/OAuth ChatGPT, terminal
daemon ADB UID 2000 (am/pm/dumpsys, tanpa Python/Git/pkg), Termux
terintegrasi asli lewat tool `termux_run`/`termux_run_async`/
`termux_job_status`/`termux_job_stop` (bash PRoot, Python/Git/pkg/pip,
HOME Termux, /sdcard ter-bind, destruktif ditolak), workspace ChatGPT
terisolasi buat bangun aplikasi, SSH Termux, tunnel Funnel.


## Goal
Provide a controlled Android automation bridge for Muse Manager on the Redmi 12C. The bridge must not silently take over the user's primary screen.

## Connectivity
- Prefer an in-process Capacitor/native bridge when the Muse agent is running in the same Android app.
- For remote peers, use an authenticated HTTPS relay or a verified Tailscale-reachable HTTPS endpoint.
- Do not assume a cloud-hosted agent can route to a private Tailscale address.
- Never expose an unauthenticated HTTP control port to LAN or the internet.

## Authentication and authorization
- Pair devices explicitly; issue a high-entropy, revocable token.
- Store token material using Android Keystore-backed encryption.
- Require TLS for network transport and reject invalid certificates.
- Scope tokens to approved commands and rate-limit requests.
- Provide immediate STOP/revoke controls and an audit log that excludes secrets.

## Execution priority
1. App-specific APIs and in-process actions that do not manipulate the screen.
2. Isolated virtual-display automation only after verifying Android/ROM support and input routing.
3. Accessibility interaction on the primary display only as an explicit fallback, with a visible active-control indicator.
4. Never claim that SurfaceControl mirroring alone provides independent input or background control.

## Initial command contract
- `GET /v1/status`: bridge state, pairing state, active mode, and capabilities.
- `POST /v1/stop`: stop pending automation and revoke the active control session.
- Future commands must be allowlisted, schema-validated, bounded by timeouts, and logged.
- Destructive actions, permission changes, account changes, and purchases require direct user confirmation.

## Muse agent integration gate
The Muse web app is not this repository's source code. A working end-to-end integration requires a supported custom-tool/API connector in the Muse agent runtime. Until that is verified, this repository can provide the Android-side bridge but cannot claim that the Muse agent can invoke it.

## Acceptance tests
- No control request succeeds without a valid paired token.
- Invalid TLS certificates are rejected.
- STOP terminates active work promptly.
- App-specific operations do not steal the primary screen.
- Primary-display Accessibility fallback is clearly indicated and opt-in.
- Android 15 / Redmi 12C build succeeds; unsupported capabilities are reported rather than silently emulated.

## Implementation status (2026-12-29)

Implemented in native Android code under `native/android/com/kerenpandi/musemanager/`:

- `AndroidControlBridge` — HTTPS (TLS) server on port 8765, started only from the
  dashboard. The self-signed certificate is generated on-device; its SHA-256
  fingerprint is shown in the dashboard for client pinning. No plain HTTP, no shell.
- `BridgeAuthentication` — explicit pairing with a short-lived one-time code;
  issued tokens are stored only as SHA-256 hashes encrypted with an Android
  Keystore AES-GCM key; revocable; request rate limiting.
- `BridgeCommandRouter` — allowlisted endpoints only: `POST /v1/pair`,
  `GET /v1/status`, `POST /v1/stop`, `POST /v1/display/start`,
  `POST /v1/display/stop`, `POST /v1/launch`, `POST /v1/input`.
  Every endpoint except pairing requires a Bearer token.
- `SecondaryDisplayManager` — official `DisplayManager.createVirtualDisplay`
  (720x1280 @320dpi) with an `ImageReader` preview surface; activity launch via
  `ActivityOptions.setLaunchDisplayId`; cleanup on stop; main display untouched.
- `SecondaryInputController` — tap/long-press/swipe/scroll/key/text with an
  explicit target displayId, validated to never be display 0 and to match the
  active secondary display. Injection is attempted via `InputManager`; without
  system permission or a Shizuku UserService the honest result is `unsupported`.
  Input is never redirected to the main display.
- `BridgeAuditLogger` — bounded audit log, secrets redacted.
- `BridgeDashboard` — native dashboard (sidebar "Bridge" button): bridge/auth/
  Shizuku/secondary-display/input status, Start, STOP, Revoke Pairing, pairing
  code, certificate fingerprint, preview toggle, activity log.

### Honest limitations

- Shizuku binder/UserService is **not** bound in this build: the current GitHub
  Actions workflow generates the Capacitor Android project and only copies native
  Java files, so there is no Shizuku API dependency or manifest provider yet.
  The dashboard reports this instead of pretending. Adding the Shizuku API
  dependency + `ShizukuProvider` manifest entry (workflow change) is the next
  step for privileged input injection.
- Independent input is therefore **not claimed proven** until tested on the
  Redmi 12C; failures surface as `unsupported`, never as main-display fallback.
- Activity launch to the virtual display is reported `launched_unverified`
  when the ROM provides no way to verify another app's task placement.
- Muse runtime integration remains unverified: no supported custom-tool/API
  connector has been confirmed, so no fake integration is shipped. A client
  that can pin the certificate fingerprint and present the pairing token can
  call the endpoints above; cloud Muse cannot be assumed to reach a private
  Tailscale address — use an authenticated HTTPS relay for remote access.

### Pairing instructions

1. Open Muse Manager, tap **Profil** then **Bridge**, tap **Start**.
2. Note the pairing code (valid 5 minutes, one use) and certificate fingerprint.
3. `POST https://<phone-ip>:8765/v1/pair` with JSON `{"pairingCode":"..."}`,
   pinning the shown fingerprint; store the returned token securely.
4. Call `GET /v1/status` with `Authorization: Bearer <token>`.
5. `POST /v1/stop` or the dashboard STOP button stops the bridge and releases
   the secondary display. Revoke Pairing invalidates the token immediately.

## Update: satu tap + Shizuku terdaftar

- Panel disederhanakan jadi "Ruang Kerja Muse": tombol **Mulai Kerja**,
  **Sembunyikan** (panel hilang total, pill kecil "Muse" untuk membuka lagi,
  bridge + layar kedua tetap jalan, notifikasi kecil dengan STOP), dan **STOP**.
  Detail teknis (pairing manual, fingerprint, log, preview) ada di menu
  **Lanjutan** yang tertutup secara default. Pairing klien lokal otomatis
  (token terenkripsi Android Keystore, tetap bisa dicabut); pengguna tidak
  menyalin kode apa pun.
- Muse Manager sekarang **terdaftar ke Shizuku**: plugin Capacitor lokal
  `plugins/muse-shizuku` membawa `dev.rikka.shizuku:api/provider` dan
  `ShizukuProvider` + izin `API_V23` ke manifest hasil generate, tanpa
  mengubah workflow GitHub Actions. Saat **Mulai Kerja**, bila binder Shizuku
  hidup dan izin belum diberikan, aplikasi memicu request permission sekali
  dan menampilkan status menunggu izin; sesudah granted, UserService
  (shell/root) diikat untuk membuat layar kedua dan menyuntik input hanya ke
  display kedua.
- Akar kegagalan layar kedua sebelumnya: flag `VIRTUAL_DISPLAY_FLAG_PUBLIC`
  memicu izin screen-sharing (`ADD_MIRROR_DISPLAY`/`CAPTURE_VIDEO_OUTPUT`).
  Jalur aplikasi biasa sekarang `OWN_CONTENT_ONLY|PRESENTATION`; jalur utama
  lewat UserService Shizuku mencoba flag publik lebih dulu.
- Belum terbukti di perangkat sampai uji di Redmi 12C: pop-up izin Shizuku,
  layar kedua aktif, input hanya display kedua, panel disembunyikan bridge
  tetap jalan, STOP membersihkan display.

## Update: tanpa aplikasi tambahan (tanpa Agent-VScreen)

- Ruang Kerja Muse Manager sendiri adalah jalur kerja Muse: tidak perlu
  Agent-VScreen atau aplikasi kontrol lain yang berat, dan tidak perlu
  SSH/root Termux untuk memakainya.
- Cara pakai: install APK menimpa, buka Bridge, tap **Mulai Kerja**, izinkan
  Shizuku sekali, lalu **Sembunyikan** panel. Kode pairing sekali pakai
  tampil besar di panel selama 5 menit; kirim kode itu ke Muse sekali saja,
  Muse menukarnya jadi token lewat `POST /v1/pair` (pinning fingerprint),
  token disimpan privat di sisi Muse, tidak di repo.
- Sesudah pairing, Muse memanggil langsung lewat Tailscale:
  `GET /v1/status`, `POST /v1/display/start`, `POST /v1/launch`,
  `POST /v1/input` (displayId eksplisit layar kedua), `POST /v1/stop`.
- Token klien jarak jauh tidak ditimpa token lokal saat bridge restart.

## Update v3.5: empat layar, satu per agent

- Maks **4 layar kedua aktif bersamaan** (720x1280, trusted, IME hide),
  satu layar per agent berdasarkan identitas ed25519 persisten. Layar
  dibuat malas saat agent pertama butuh (lock/launch/input/tree/look/
  ui/windows/batch/display-start), bukan saat Mulai Kerja.
- Agent kelima **antre FIFO**: `POST /v1/lock` membalas
  `locked=false, position=N` (ulangi sebagai heartbeat), perintah layar
  lain ditolak 409 yang jelas. Layar agent lain tidak pernah direbut;
  begitu slot bebas, antrean terdepan dipromosikan.
- Semua perintah layar memakai layar agent pemanggil saja dan
  diserialkan per layar, jadi agent berbeda jalan paralel. Baca teks,
  tree, windows, look, dan input fail-closed ke layar sendiri;
  displayId layar utama/agent lain ditolak.
- `GET /v1/status` melaporkan `displays[]` (slot, agent pemilik,
  aplikasi, aktif/kosong), `mySlot`, `myDisplayId`, dan antrean.
  `secondaryDisplay` tetap ada untuk klien lama, isinya layar pemanggil.
- Layar dilepas saat agent idle >10 menit, `unlock`, `display/stop`,
  STOP per layar di panel/preview, atau identitas dicabut. STOP satu
  layar tidak mematikan layar lain/bridge; STOP bridge melepas semua.
  Task di layar yang dilepas ditutup dulu supaya tidak pindah ke
  layar utama.
- Panel tab Agent menampilkan empat layar (nomor, pemilik, aplikasi,
  aktif/kosong) dengan tombol **Lihat melayang** dan **STOP layar** per
  layar. Preview melayang per layar bisa dibuka bersamaan maks 4 kotak
  berlabel "Layar N · Agent", bertumpuk rapi di pojok, bisa digeser/
  resize per kotak, sentuhan tiap kotak hanya ke layarnya.
- MCP tetap jalan lewat jalur yang sama; tool lock/unlock/display_stop
  sekarang berarti layar agent pemanggil sendiri.

## Update v7.5: virtual display ala codex-go + workspace ChatGPT

- Geometri layar kedua **720x1440 @360dpi** (320x640dp), mendekati
  layar fisik Redmi 12C 720x1650@360 tetapi sengaja tetap lebih
  pendek: verifikasi tree/dump fail-closed membedakan layar kedua
  dari layar utama lewat bounds, geometri 1:1 persis akan merusak
  pembeda privasi itu.
- Flag ladder: basis `PUBLIC|OWN_CONTENT_ONLY|SUPPORTS_TOUCH|
  ROTATES_WITH_CONTENT|DESTROY_CONTENT_ON_REMOVAL`, tier trusted/
  own-focus turun bertahap bila ROM menolak, tier terakhir jalur
  lama terbukti. `setRequestedRefreshRate(60)` diminta eksplisit.
  Display di ROM ini tetap untrusted (shell ditolak
  `ADD_TRUSTED_DISPLAY`); status melaporkan flag/refresh nyata.
- Status per layar kini melaporkan `frameFps` (frame yang benar-
  benar diproduksi display = FPS render aplikasi/game),
  `frameCount`, `lastFrameAgeMs`, `displayRefreshRate`,
  `displayFlags`. FPS preview melayang terpisah dan dilabeli.
- Capture frame pindah ke thread khusus (bukan main thread),
  `maxImages=2`, pacing adaptif: preview terlihat salin 33ms,
  tersembunyi 100ms; kotak besar refresh 33ms, kecil 80ms.
- Workspace ChatGPT: deteksi toolchain tidak lagi tertipu symlink
  guest Termux, `workspace_install_apk` membaca package lewat
  PackageManager resmi (bukan substring manifest), dan
  `workspace_toolchain_install` sekalian menyiapkan zip/unzip/curl/
  python + `android.jar` resmi platform 35 di
  `~/android-sdk/platforms/android-35/android.jar`.
