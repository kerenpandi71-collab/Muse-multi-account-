package com.kerenpandi.musemanager;

import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.view.Display;
import java.nio.ByteBuffer;
import org.json.JSONObject;

/**
 * Satu layar kedua virtual khusus satu agent (slot 1..4, lihat
 * BridgeDisplayPool). Tidak pernah mengubah resolusi/density/launcher
 * layar utama. Preview berasal dari ImageReader milik slot ini saja
 * (rendering saja, bukan jalur input), dibuat malas saat agent pertama
 * butuh layar dan dilepas saat idle lama/STOP per layar/revoke.
 */
public final class SecondaryDisplayManager {
    // Geometri mendekati layar fisik Redmi 12C (720x1650, density
    // 360) supaya aplikasi di layar kedua melihat ukuran/density
    // seperti HP asli, TETAPI tinggi sengaja tetap di bawah layar
    // utama: verifikasi tree/dump fail-closed membedakan layar
    // kedua dari layar utama lewat bounds, geometri 1:1 persis
    // akan merusak pembeda privasi itu. 720x1440@360 = 320x640dp.
    public static final int WIDTH = 720;
    public static final int HEIGHT = 1440;
    public static final int DENSITY_DPI = 360;

    private final Context context;
    private final BridgeAuditLogger audit;
    private final int slot;
    private volatile String ownerKey = "";
    private volatile String ownerLabel = "";
    private volatile long lastCaptureMs;
    // Capture frame di thread khusus bersama, bukan main thread:
    // salin bitmap 720x1440 10x/detik di main thread bikin panel
    // tersendat/ANR saat 4 slot aktif.
    private static final android.os.HandlerThread CAPTURE_THREAD =
            new android.os.HandlerThread("muse-vd-capture");
    static { CAPTURE_THREAD.start(); }
    private final Handler captureHandler =
            new Handler(CAPTURE_THREAD.getLooper());
    // Probe FPS jujur: timestamp frame yang benar-benar diproduksi
    // display (sebelum throttle salin preview 10fps). Ini FPS
    // render aplikasi/game di layar kedua, bukan FPS preview.
    private final java.util.ArrayDeque<Long> frameTimesMs =
            new java.util.ArrayDeque<>();
    private volatile long frameCount;
    private volatile long lastFrameMs;
    // Pacing adaptif ala codex-go: preview melayang terlihat ->
    // salin frame 33ms (~30fps); tersembunyi -> 100ms hemat CPU.
    private volatile boolean previewVisible;
    public void setPreviewVisible(boolean visible) {
        previewVisible = visible;
    }
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private volatile Bitmap preview;
    private volatile long previewAtMs;
    private volatile String lastError = "";
    private volatile String launchedPackage = "";
    private volatile boolean launchVerified;
    private volatile int externalDisplayId = -1;
    private volatile boolean viaDaemon;
    private volatile String daemonDisplayError = "";
    private volatile String daemonDisplayMode = "";
    private volatile String imeDiag = "";
    private volatile String lastScreenshotId = "";
    private volatile int screenshotCounter = 0;

    public String lastScreenshotId() { return lastScreenshotId; }

    public SecondaryDisplayManager(Context context, BridgeAuditLogger audit) {
        this(context, audit, 1);
    }

    public SecondaryDisplayManager(Context context, BridgeAuditLogger audit,
                                   int slot) {
        this.context = context.getApplicationContext();
        this.audit = audit;
        this.slot = slot;
    }

    public int slot() { return slot; }
    public String ownerKey() { return ownerKey; }
    public String ownerLabel() { return ownerLabel; }

    public void setOwner(String key, String label) {
        ownerKey = key == null ? "" : key;
        ownerLabel = label == null ? "" : label;
    }

    public synchronized JSONObject start() {
        JSONObject out = new JSONObject();
        try {
            if (virtualDisplay != null && display() != null) {
                return status().put("alreadyRunning", true);
            }
            releaseLocked();
            // maxImages=2: satu buffer cadangan supaya producer tidak
            // macet saat consumer menyalin; tetap hemat RAM 4 slot.
            imageReader = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 2);
            // Jalur utama: daemon service daemon ADB (shell) membuat layar kedua publik.
            DaemonHelper daemon = DaemonHelper.get(context, audit);
            // Daemon sedang dihidupkan via ADB: tunggu binder dulu
            // supaya layar langsung publik, bukan private fallback
            // yang menolak launch aplikasi lain.
            if (!daemon.daemonBound()) daemon.awaitBound(30_000);
            if (daemon.daemonBound()) {
                int id = daemon.createDisplayViaService(
                        imageReader.getSurface(), WIDTH, HEIGHT, DENSITY_DPI,
                        slot);
                if (id > 0) {
                    externalDisplayId = id;
                    viaDaemon = true;
                    daemonDisplayMode = daemon.lastDisplayMode(slot);
                    imeDiag = daemon.lastCreateDiag();
                    daemonDisplayError = "";
                    lastError = "";
                    imageReader.setOnImageAvailableListener(reader -> capture(reader), captureHandler);
                    audit.log("layar " + slot + " (" + ownerLabel + ") via daemon ADB id=" + id);
                    return status();
                }
                // Jangan telan errornya: fallback privat di bawah hanya
                // status jujur, tidak bisa launch aplikasi lain.
                daemonDisplayError = daemon.lastCreateError(slot);
                audit.log("layar daemon ADB gagal, fallback privat: " + daemonDisplayError);
            } else {
                daemonDisplayError = "daemon service belum terikat (" + daemon.state()
                        + "); bind/retry otomatis berjalan, layar upgrade sendiri begitu terikat";
            }
            imageReader.setOnImageAvailableListener(reader -> capture(reader), captureHandler);
            DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            // OWN_CONTENT_ONLY|PRESENTATION: layar kedua isi sendiri, bukan
            // screen-sharing/mirror. Flag PUBLIC memicu izin
            // ADD_MIRROR_DISPLAY/CAPTURE_VIDEO_OUTPUT (SecurityException di ROM ini).
            int[] flagSets = {
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                        | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                0
            };
            Exception last = null;
            for (int flags : flagSets) {
                try {
                    virtualDisplay = dm.createVirtualDisplay(
                            "Muse Layar " + slot, WIDTH, HEIGHT, DENSITY_DPI,
                            imageReader.getSurface(), flags);
                    if (virtualDisplay != null) break;
                } catch (Throwable e) {
                    last = e instanceof Exception ? (Exception) e
                            : new IllegalStateException(String.valueOf(e));
                    virtualDisplay = null;
                }
            }
            if (virtualDisplay == null && last != null) throw last;
            if (virtualDisplay == null) throw new IllegalStateException("createVirtualDisplay mengembalikan null");
            viaDaemon = false;
            lastError = daemonDisplayError.isEmpty() ? ""
                    : "layar privat fallback (tidak bisa buka aplikasi lain): " + daemonDisplayError;
            audit.log("layar " + slot + " privat dibuat id=" + virtualDisplay.getDisplay().getDisplayId());
            return status();
        } catch (Throwable e) {
            lastError = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
            audit.log("secondary display gagal: " + lastError);
            releaseLocked();
            try { out.put("ok", false).put("supported", false).put("error", lastError); } catch (Exception ignored) {}
            return out;
        }
    }

    private final Object previewLock = new Object();

    private void capture(ImageReader reader) {
        Image image = null;
        Bitmap bitmap = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) return;
            long frameNow = System.currentTimeMillis();
            synchronized (frameTimesMs) {
                frameTimesMs.addLast(frameNow);
                while (frameTimesMs.size() > 240) frameTimesMs.removeFirst();
                while (!frameTimesMs.isEmpty()
                        && frameNow - frameTimesMs.peekFirst() > 3000) {
                    frameTimesMs.removeFirst();
                }
            }
            frameCount++;
            lastFrameMs = frameNow;
            // Hemat CPU/RAM 4 layar: salin frame maks 10x/detik per
            // layar (preview melayang 10 fps); frame lain cukup dibuang
            // (drain) supaya producer tidak macet. Layar statis tidak
            // menghasilkan frame baru, jadi tidak ada salinan sia-sia.
            long nowMs = System.currentTimeMillis();
            if (nowMs - lastCaptureMs < (previewVisible ? 33 : 100)) return;
            lastCaptureMs = nowMs;
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int rowPadding = rowStride - pixelStride * WIDTH;
            bitmap = Bitmap.createBitmap(WIDTH + rowPadding / pixelStride, HEIGHT, Bitmap.Config.ARGB_8888);
            bitmap.copyPixelsFromBuffer(buffer);
            Bitmap frame = Bitmap.createBitmap(bitmap, 0, 0, WIDTH, HEIGHT);
            // createBitmap subset bisa mengembalikan bitmap sumber itu
            // sendiri bila ukurannya persis; finally di bawah me-recycle
            // bitmap sumber, jadi frame harus salinan terpisah.
            if (frame == bitmap) frame = bitmap.copy(Bitmap.Config.ARGB_8888, false);
            synchronized (previewLock) {
                Bitmap old = preview;
                preview = frame;
                previewAtMs = System.currentTimeMillis();
                // Bitmap lama dilepas eksplisit: tanpa ini frame
                // frame layar kedua menumpuk dan OOM (Error, bukan Exception)
                // crash proses aplikasi -> dialog "terus berhenti".
                if (old != null && old != frame) old.recycle();
            }
        } catch (Throwable e) {
            // Termasuk OutOfMemoryError: mata boleh bolong satu frame,
            // proses aplikasi tidak boleh crash.
            lastError = "capture frame gagal: " + e.getClass().getSimpleName();
        } finally {
            if (bitmap != null) bitmap.recycle();
            if (image != null) {
                try { image.close(); } catch (Throwable ignored) {}
            }
        }
    }

    public Display display() {
        if (virtualDisplay == null) return null;
        try { return virtualDisplay.getDisplay(); } catch (Exception e) { return null; }
    }

    public int displayId() {
        if (externalDisplayId > 0) return externalDisplayId;
        Display d = display();
        return d == null ? -1 : d.getDisplayId();
    }

    public boolean isActive() {
        if (externalDisplayId > 0) {
            DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            Display d = dm == null ? null : dm.getDisplay(externalDisplayId);
            return d != null && d.getState() != Display.STATE_OFF;
        }
        Display d = display();
        return d != null && d.getState() != Display.STATE_OFF;
    }

    public boolean viaDaemon() { return viaDaemon; }

    public String launchedPackage() { return launchedPackage; }

    /** Mark launch as verified only after Accessibility observes that exact package on this display. */
    public synchronized void markLaunchVerified(String packageName) {
        if (packageName != null && packageName.equals(launchedPackage)) {
            launchVerified = true;
        }
    }

    /** Clear stale launch metadata after a successful force-stop of that package. */
    public synchronized void clearLaunchedPackage(String packageName) {
        if (packageName != null && packageName.equals(launchedPackage)) {
            launchedPackage = "";
            launchVerified = false;
        }
    }

    /**
     * Salinan frame buat panel. Bitmap internal TIDAK pernah diekspos:
     * capture() me-recycle frame lama tiap frame baru, jadi bitmap yang
     * dipasang ke ImageView dari referensi internal bisa ter-recycle saat
     * masih digambar -> FATAL "Canvas: trying to use a recycled bitmap".
     * Salinan ini milik pemanggil sepenuhnya; pemanggil yang me-recycle
     * sesudah drawable-nya diganti.
     */
    public Bitmap previewSnapshot() {
        return previewSnapshot(WIDTH / 2);
    }

    /** Salinan preview selebar maxWidth (kotak melayang kecil hemat RAM). */
    public Bitmap previewSnapshot(int maxWidth) {
        synchronized (previewLock) {
            Bitmap frame = preview;
            if (frame == null || frame.isRecycled()) return null;
            try {
                int w = Math.max(90, Math.min(WIDTH, maxWidth));
                int h = Math.round(w * (float) HEIGHT / WIDTH);
                return Bitmap.createScaledBitmap(frame, w, h, true);
            } catch (Throwable e) {
                return null;
            }
        }
    }

    /** Waktu frame preview terakhir disalin (buat hitung fps aktual). */
    public long previewAtMs() { return previewAtMs; }

    public long previewAgeMs() {
        return previewAtMs == 0 ? -1 : System.currentTimeMillis() - previewAtMs;
    }

    /**
     * Mata layar kedua: tangkapan frame ImageReader terakhir HANYA dari
     * display kedua ini (bukan layar utama), diskalakan lebar 540.
     * Return null bila layar belum aktif / belum ada frame.
     */
    public byte[] screenBytes(boolean png) { return screenBytes(png, false); }

    /** full=true: resolusi penuh layar kedua. */
    public byte[] screenBytes(boolean png, boolean full) {
        if (!isActive()) return null;
        synchronized (previewLock) {
        Bitmap frame = preview;
        if (frame == null || frame.isRecycled()) return null;
        try {
            Bitmap scaled = full ? frame
                    : Bitmap.createScaledBitmap(frame, 540,
                            Math.round(540f * HEIGHT / WIDTH), true);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            scaled.compress(png ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG,
                    png ? 100 : 72, out);
            if (scaled != frame) scaled.recycle();
            byte[] bytes = out.toByteArray();
            lastScreenshotId = "shot-" + (++screenshotCounter) + "-"
                    + Integer.toHexString(java.util.Arrays.hashCode(bytes));
            return bytes;
        } catch (Throwable e) {
            return null;
        }
        }
    }

    /**
     * Screenshot grid ala DroidPod: garis + label koordinat tiap 120px
     * di atas frame layar kedua penuh, buat tap koordinat yang terukur.
     * Header X-Screenshot-Id mengidentifikasi tangkapan ini.
     */
    public byte[] screenGridBytes(boolean png) {
        if (!isActive()) return null;
        synchronized (previewLock) {
        Bitmap frame = preview;
        if (frame == null || frame.isRecycled()) return null;
        try {
            Bitmap copy = frame.copy(Bitmap.Config.ARGB_8888, true);
            Canvas canvas = new Canvas(copy);
            Paint line = new Paint();
            line.setColor(Color.argb(160, 255, 64, 64));
            line.setStrokeWidth(2f);
            Paint text = new Paint();
            text.setColor(Color.WHITE);
            text.setTextSize(26f);
            text.setShadowLayer(4f, 2f, 2f, Color.BLACK);
            for (int x = 0; x <= WIDTH; x += 120) {
                canvas.drawLine(x, 0, x, HEIGHT, line);
                canvas.drawText(String.valueOf(x), x + 4, 30, text);
            }
            for (int y = 0; y <= HEIGHT; y += 120) {
                canvas.drawLine(0, y, WIDTH, y, line);
                canvas.drawText(String.valueOf(y), 4, y + 28, text);
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            copy.compress(png ? Bitmap.CompressFormat.PNG
                    : Bitmap.CompressFormat.JPEG, png ? 100 : 80, out);
            copy.recycle();
            byte[] bytes = out.toByteArray();
            lastScreenshotId = "shot-" + (++screenshotCounter) + "-grid-"
                    + Integer.toHexString(java.util.Arrays.hashCode(bytes));
            return bytes;
        } catch (Throwable e) {
            return null;
        }
        }
    }

    /**
     * Jalankan aplikasi pada display kedua. Hasil jujur: "launched_unverified"
     * bila ROM tidak memberi cara memastikan task benar-benar di display itu.
     * Tidak ada fallback ke layar utama.
     */
    public synchronized JSONObject launch(String packageName) {
        JSONObject out = new JSONObject();
        try {
            if (!isActive()) throw new IllegalStateException("secondary display belum aktif");
            if (packageName == null || !packageName.matches("[A-Za-z0-9_.]+")) {
                throw new IllegalArgumentException("nama paket tidak valid");
            }
            if (packageName.equals(context.getPackageName())) {
                // Dashboard Muse Manager singleTask di layar utama:
                // memindahkannya ke layar kedua mengganggu pengguna,
                // dan activity profilnya tidak exported sehingga
                // launch lama selalu SecurityException yang dibaca
                // ChatGPT sebagai internal error. Jawab jujur dan
                // jelas, agent pakai status/tools buat inspeksi.
                // JANGAN set launchedPackage: aplikasi ini tidak ada di
                // layar kedua, label app/tree jadi bohong (akar tree
                // ChatGPT gagal verifikasi display 27).
                out.put("ok", true)
                   .put("result", "already_running_main_display")
                   .put("package", packageName)
                   .put("displayId", displayId())
                   .put("note", "Muse Manager sudah jalan dan panelnya "
                           + "di layar utama pengguna, tidak dipindah "
                           + "ke layar kedua. Inspeksi dashboard lewat "
                           + "tool status; aplikasi lain tetap bisa "
                           + "dibuka di layar kamu.");
                return out;
            }
            if (!viaDaemon) {
                // Layar private fallback dari saat daemon belum
                // terikat: tunggu binder, upgrade layar ini sendiri,
                // lalu launch. Tanpa ini launch ditolak selamanya
                // sampai agent unlock/lock ulang.
                DaemonHelper helper = DaemonHelper.get(context, audit);
                if (helper.awaitBound(30_000)) {
                    releaseLocked();
                    start();
                }
            }
            if (viaDaemon) {
                // Launch dari shell pemilik display, bukan dari aplikasi ini.
                String error = DaemonHelper.get(context, audit).launchViaService(packageName, slot);
                if (!error.isEmpty()) throw new IllegalStateException(error);
                launchedPackage = packageName;
                launchVerified = false;
                out.put("ok", true).put("result", "launched_unverified_via_daemon")
                   .put("package", packageName).put("displayId", displayId())
                   .put("viaDaemon", true)
                   .put("note", "Intent dikirim shell ke display kedua; tidak ada fallback layar utama.");
                return out;
            }
            if (!viaDaemon) {
                throw new IllegalStateException(
                        "layar kedua masih privat fallback, aplikasi lain tidak bisa dibuka di sana. "
                        + "Mulai Kerja ulang sesudah daemon ADB terikat. " + daemonDisplayError);
            }
            PackageManager pm = context.getPackageManager();
            Intent intent;
            if (packageName.equals(context.getPackageName())) {
                // Activity sendiri eksplisit: launcher intent MainActivity ditolak
                // Permission Denial saat diarahkan ke layar kedua.
                intent = new Intent(context, MuseWebActivity.class);
            } else {
                intent = pm.getLaunchIntentForPackage(packageName);
            }
            if (intent == null) throw new IllegalStateException("aplikasi tidak punya launcher activity: " + packageName);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                    | Intent.FLAG_ACTIVITY_NEW_DOCUMENT);
            ActivityOptions options = ActivityOptions.makeBasic();
            options.setLaunchDisplayId(displayId());
            BridgeDaemonService.fullscreenOptions(options);
            context.startActivity(intent, options.toBundle());
            launchedPackage = packageName;
            launchVerified = false;
            audit.log("launch layar " + slot + " pkg=" + packageName + " displayId=" + displayId());
            out.put("ok", true).put("result", "launched_unverified")
               .put("package", packageName).put("displayId", displayId())
               .put("note", "Intent dikirim ke display kedua; ROM tidak memberi verifikasi task pihak ketiga. Tidak ada fallback layar utama.");
        } catch (Throwable e) {
            lastError = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
            audit.log("launch gagal: " + lastError);
            try { out.put("ok", false).put("error", lastError); } catch (Exception ignored) {}
        }
        return out;
    }

    /** STOP layar ini saja; layar agent lain + bridge tidak disentuh. */
    public synchronized void stop() {
        releaseLocked();
        audit.log("layar " + slot + " dibersihkan");
    }

    private void releaseLocked() {
        // Release HANYA slot ini di daemon service. Guard sisa overlay di
        // sana berjalan saat layar terakhir dilepas / STOP semua.
        try { DaemonHelper.get(context, audit).releaseDisplayViaService(slot); } catch (Throwable ignored) {}
        externalDisplayId = -1;
        viaDaemon = false;
        daemonDisplayMode = "";
        try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Throwable ignored) {}
        virtualDisplay = null;
        try { if (imageReader != null) imageReader.close(); } catch (Throwable ignored) {}
        imageReader = null;
        synchronized (previewLock) {
            if (preview != null) preview.recycle();
            preview = null;
        }
        previewAtMs = 0;
        synchronized (frameTimesMs) { frameTimesMs.clear(); }
        frameCount = 0;
        lastFrameMs = 0;
        launchedPackage = "";
        launchVerified = false;
    }

    public JSONObject status() {
        JSONObject out = new JSONObject();
        try {
            Display d = display();
            if (d == null && externalDisplayId > 0) {
                DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
                d = dm == null ? null : dm.getDisplay(externalDisplayId);
            }
            out.put("ok", true);
            out.put("slot", slot);
            out.put("number", slot);
            out.put("label", "Layar " + slot);
            out.put("agent", ownerLabel);
            out.put("owner", ownerLabel);
            out.put("active", isActive());
            out.put("stateLabel", isActive() ? "aktif"
                    : ownerLabel.isEmpty() ? "kosong" : "dipesan");
            out.put("displayId", displayId());
            out.put("width", WIDTH).put("height", HEIGHT).put("densityDpi", DENSITY_DPI);
            // FPS render nyata display (frame diproduksi), terpisah
            // dari FPS preview melayang yang dibatasi 10fps.
            double fps = 0;
            synchronized (frameTimesMs) {
                if (frameTimesMs.size() > 1) {
                    long span = frameTimesMs.peekLast()
                            - frameTimesMs.peekFirst();
                    if (span > 0) fps = (frameTimesMs.size() - 1)
                            * 1000.0 / span;
                }
            }
            out.put("frameFps", Math.round(fps * 10) / 10.0);
            out.put("frameCount", frameCount);
            out.put("lastFrameAgeMs", lastFrameMs == 0 ? -1
                    : System.currentTimeMillis() - lastFrameMs);
            out.put("displayRefreshRate", d == null ? 0
                    : Math.round(d.getRefreshRate() * 10) / 10.0);
            out.put("displayFlags", d == null ? -1 : d.getFlags());
            out.put("state", d == null ? "none" : String.valueOf(d.getState()));
            out.put("launchedPackage", launchedPackage);
            out.put("app", launchedPackage);
            out.put("launchVerified", launchVerified);
            out.put("lastError", lastError);
            out.put("mainDisplayTouched", false);
            out.put("viaDaemon", viaDaemon);
            out.put("launchOtherAppsAllowed", viaDaemon && isActive());
            out.put("displayMode", !isActive() ? "none"
                    : viaDaemon ? (daemonDisplayMode.isEmpty()
                            ? "daemon_public_untrusted" : daemonDisplayMode)
                    : "private_fallback");
            // Jujur: jalur utama VirtualDisplay binder tidak tampil di
            // layar utama. Overlay display sistem hanya opt-in dan
            // jendelanya bisa tampil di layar utama; status apa adanya.
            out.put("overlayWindowOnMainPossible",
                    daemonDisplayMode.startsWith("daemon_overlay_display"));
            out.put("overlayOptIn", false);
            out.put("daemonDisplayError", daemonDisplayError);
            out.put("imeDiag", imeDiag);
        } catch (Exception ignored) {}
        return out;
    }

    public JSONObject daemonStatus() {
        return DaemonHelper.get(context, audit).statusJson();
    }
}
