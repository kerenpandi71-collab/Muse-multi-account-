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
import android.os.Looper;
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
    public static final int WIDTH = 720;
    public static final int HEIGHT = 1280;
    public static final int DENSITY_DPI = 320;

    private final Context context;
    private final BridgeAuditLogger audit;
    private final int slot;
    private volatile String ownerKey = "";
    private volatile String ownerLabel = "";
    private volatile long lastCaptureMs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private volatile Bitmap preview;
    private volatile long previewAtMs;
    private volatile String lastError = "";
    private volatile String launchedPackage = "";
    private volatile boolean launchVerified;
    private volatile int externalDisplayId = -1;
    private volatile boolean viaShizuku;
    private volatile String shizukuDisplayError = "";
    private volatile String shizukuDisplayMode = "";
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
            // maxImages=1: hemat RAM (4 layar x buffer 720x1280).
            // Frame lama dibuang acquireLatestImage, preview tetap jalan.
            imageReader = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 1);
            // Jalur utama: UserService Shizuku (shell) membuat layar kedua publik.
            ShizukuHelper shizuku = ShizukuHelper.get(context, audit);
            if (shizuku.userServiceBound()) {
                int id = shizuku.createDisplayViaService(
                        imageReader.getSurface(), WIDTH, HEIGHT, DENSITY_DPI,
                        slot);
                if (id > 0) {
                    externalDisplayId = id;
                    viaShizuku = true;
                    shizukuDisplayMode = shizuku.lastDisplayMode(slot);
                    imeDiag = shizuku.lastCreateDiag();
                    shizukuDisplayError = "";
                    lastError = "";
                    imageReader.setOnImageAvailableListener(reader -> capture(reader), main);
                    audit.log("layar " + slot + " (" + ownerLabel + ") via Shizuku id=" + id);
                    return status();
                }
                // Jangan telan errornya: fallback privat di bawah hanya
                // status jujur, tidak bisa launch aplikasi lain.
                shizukuDisplayError = shizuku.lastCreateError(slot);
                audit.log("layar Shizuku gagal, fallback privat: " + shizukuDisplayError);
            } else {
                shizukuDisplayError = "UserService belum terikat (" + shizuku.state()
                        + "); bind/retry otomatis berjalan, layar upgrade sendiri begitu terikat";
            }
            imageReader.setOnImageAvailableListener(reader -> capture(reader), main);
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
            viaShizuku = false;
            lastError = shizukuDisplayError.isEmpty() ? ""
                    : "layar privat fallback (tidak bisa buka aplikasi lain): " + shizukuDisplayError;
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
            // Hemat CPU/RAM 4 layar: salin frame maks 10x/detik per
            // layar (preview melayang 10 fps); frame lain cukup dibuang
            // (drain) supaya producer tidak macet. Layar statis tidak
            // menghasilkan frame baru, jadi tidak ada salinan sia-sia.
            long nowMs = System.currentTimeMillis();
            if (nowMs - lastCaptureMs < 100) return;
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
                // 720x1280 menumpuk dan OOM (Error, bukan Exception)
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

    public boolean viaShizuku() { return viaShizuku; }

    public String launchedPackage() { return launchedPackage; }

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
     * display kedua ini (bukan layar utama), diskalakan 540x960.
     * Return null bila layar belum aktif / belum ada frame.
     */
    public byte[] screenBytes(boolean png) { return screenBytes(png, false); }

    /** full=true: resolusi penuh 720x1280 ala Agent-VScreen. */
    public byte[] screenBytes(boolean png, boolean full) {
        if (!isActive()) return null;
        synchronized (previewLock) {
        Bitmap frame = preview;
        if (frame == null || frame.isRecycled()) return null;
        try {
            Bitmap scaled = full ? frame
                    : Bitmap.createScaledBitmap(frame, 540, 960, true);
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
            if (viaShizuku) {
                // Launch dari shell pemilik display, bukan dari aplikasi ini.
                String error = ShizukuHelper.get(context, audit).launchViaService(packageName, slot);
                if (!error.isEmpty()) throw new IllegalStateException(error);
                launchedPackage = packageName;
                launchVerified = false;
                out.put("ok", true).put("result", "launched_unverified_via_shizuku")
                   .put("package", packageName).put("displayId", displayId())
                   .put("viaShizuku", true)
                   .put("note", "Intent dikirim shell ke display kedua; tidak ada fallback layar utama.");
                return out;
            }
            if (!viaShizuku) {
                throw new IllegalStateException(
                        "layar kedua masih privat fallback, aplikasi lain tidak bisa dibuka di sana. "
                        + "Mulai Kerja ulang sesudah Shizuku terikat. " + shizukuDisplayError);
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
            BridgeUserService.fullscreenOptions(options);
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
        // Release HANYA slot ini di UserService. Guard sisa overlay di
        // sana berjalan saat layar terakhir dilepas / STOP semua.
        try { ShizukuHelper.get(context, audit).releaseDisplayViaService(slot); } catch (Throwable ignored) {}
        externalDisplayId = -1;
        viaShizuku = false;
        shizukuDisplayMode = "";
        try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Throwable ignored) {}
        virtualDisplay = null;
        try { if (imageReader != null) imageReader.close(); } catch (Throwable ignored) {}
        imageReader = null;
        synchronized (previewLock) {
            if (preview != null) preview.recycle();
            preview = null;
        }
        previewAtMs = 0;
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
            out.put("state", d == null ? "none" : String.valueOf(d.getState()));
            out.put("launchedPackage", launchedPackage);
            out.put("app", launchedPackage);
            out.put("launchVerified", launchVerified);
            out.put("lastError", lastError);
            out.put("mainDisplayTouched", false);
            out.put("viaShizuku", viaShizuku);
            out.put("launchOtherAppsAllowed", viaShizuku && isActive());
            out.put("displayMode", !isActive() ? "none"
                    : viaShizuku ? (shizukuDisplayMode.isEmpty()
                            ? "shizuku_public_untrusted" : shizukuDisplayMode)
                    : "private_fallback");
            // Jujur: jalur utama VirtualDisplay binder tidak tampil di
            // layar utama. Overlay display sistem hanya opt-in dan
            // jendelanya bisa tampil di layar utama; status apa adanya.
            out.put("overlayWindowOnMainPossible",
                    shizukuDisplayMode.startsWith("shizuku_overlay_display"));
            out.put("overlayOptIn", false);
            out.put("shizukuDisplayError", shizukuDisplayError);
            out.put("imeDiag", imeDiag);
        } catch (Exception ignored) {}
        return out;
    }

    public JSONObject shizukuStatus() {
        JSONObject out = new JSONObject();
        try {
            boolean installed = false;
            String version = "";
            PackageManager pm = context.getPackageManager();
            try {
                version = pm.getPackageInfo("moe.shizuku.privileged.api", 0).versionName;
                installed = true;
            } catch (PackageManager.NameNotFoundException e) {
                // Android 11+ package visibility menyembunyikan paket Shizuku dari
                // getPackageInfo; izin API_V23 + intent manager tetap terdeteksi.
                try {
                    pm.getPermissionInfo("moe.shizuku.manager.permission.API_V23", 0);
                    installed = true;
                } catch (Exception ignored) {}
                if (!installed) {
                    try {
                        Intent probe = new Intent("moe.shizuku.privileged.api.action.REQUEST_PERMISSION");
                        probe.setPackage("moe.shizuku.privileged.api");
                        installed = pm.resolveActivity(probe, 0) != null
                                || pm.resolveContentProvider("moe.shizuku.privileged.api.shizuku", 0) != null;
                    } catch (Exception ignored) {}
                }
            }
            boolean apiPresent = true;
            try { Class.forName("rikka.shizuku.Shizuku"); }
            catch (ClassNotFoundException e) { apiPresent = false; }
            out.put("installed", installed);
            out.put("version", version == null ? "" : version);
            out.put("apiDependencyPresent", apiPresent);
            JSONObject helper = ShizukuHelper.get(context, audit).statusJson(installed);
            out.put("binderAvailable", helper.optBoolean("binderAvailable"));
            out.put("granted", helper.optBoolean("granted"));
            out.put("userServiceBound", helper.optBoolean("userServiceBound"));
            out.put("state", helper.optString("state"));
            out.put("uid", helper.optInt("uid", -1));
            out.put("userServiceSource", helper.optString("userServiceSource"));
            out.put("daemon", helper.optJSONObject("daemon"));
            out.put("note", !installed
                    ? "Shizuku tidak terpasang."
                    : apiPresent
                    ? "Daemon bawaan Muse Manager jalur utama (UID 2000); "
                            + "aplikasi Shizuku hanya cadangan."
                    : "Shizuku terpasang. Binder/UserService butuh dependensi API + provider di manifest (workflow build), jadi input sistem belum bisa lewat Shizuku. Input tidak dialihkan ke layar utama.");
        } catch (Exception ignored) {}
        return out;
    }
}
