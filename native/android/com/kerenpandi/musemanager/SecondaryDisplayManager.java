package com.kerenpandi.musemanager;

import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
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
 * Layar kedua virtual khusus Muse memakai DisplayManager resmi.
 * Tidak pernah mengubah resolusi/density/launcher layar utama.
 * Preview berasal dari ImageReader (rendering saja, bukan jalur input).
 */
public final class SecondaryDisplayManager {
    public static final int WIDTH = 720;
    public static final int HEIGHT = 1280;
    public static final int DENSITY_DPI = 320;

    private final Context context;
    private final BridgeAuditLogger audit;
    private final Handler main = new Handler(Looper.getMainLooper());
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private volatile Bitmap preview;
    private volatile String lastError = "";
    private volatile String launchedPackage = "";
    private volatile boolean launchVerified;

    public SecondaryDisplayManager(Context context, BridgeAuditLogger audit) {
        this.context = context.getApplicationContext();
        this.audit = audit;
    }

    public synchronized JSONObject start() {
        JSONObject out = new JSONObject();
        try {
            if (virtualDisplay != null && display() != null) {
                return status().put("alreadyRunning", true);
            }
            releaseLocked();
            imageReader = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 2);
            imageReader.setOnImageAvailableListener(reader -> capture(reader), main);
            DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION;
            virtualDisplay = dm.createVirtualDisplay(
                    "Muse Secondary Display", WIDTH, HEIGHT, DENSITY_DPI,
                    imageReader.getSurface(), flags);
            if (virtualDisplay == null) throw new IllegalStateException("createVirtualDisplay mengembalikan null");
            lastError = "";
            audit.log("secondary display dibuat id=" + virtualDisplay.getDisplay().getDisplayId());
            return status();
        } catch (Exception e) {
            lastError = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
            audit.log("secondary display gagal: " + lastError);
            releaseLocked();
            try { out.put("ok", false).put("supported", false).put("error", lastError); } catch (Exception ignored) {}
            return out;
        }
    }

    private void capture(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) return;
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int rowPadding = rowStride - pixelStride * WIDTH;
            Bitmap bitmap = Bitmap.createBitmap(WIDTH + rowPadding / pixelStride, HEIGHT, Bitmap.Config.ARGB_8888);
            bitmap.copyPixelsFromBuffer(buffer);
            preview = Bitmap.createBitmap(bitmap, 0, 0, WIDTH, HEIGHT);
        } catch (Exception ignored) {
        } finally {
            if (image != null) image.close();
        }
    }

    public Display display() {
        if (virtualDisplay == null) return null;
        try { return virtualDisplay.getDisplay(); } catch (Exception e) { return null; }
    }

    public int displayId() {
        Display d = display();
        return d == null ? -1 : d.getDisplayId();
    }

    public boolean isActive() {
        Display d = display();
        return d != null && d.getState() != Display.STATE_OFF;
    }

    public Bitmap preview() { return preview; }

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
            PackageManager pm = context.getPackageManager();
            Intent intent = pm.getLaunchIntentForPackage(packageName);
            if (intent == null) throw new IllegalStateException("aplikasi tidak punya launcher activity: " + packageName);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
            ActivityOptions options = ActivityOptions.makeBasic();
            options.setLaunchDisplayId(displayId());
            context.startActivity(intent, options.toBundle());
            launchedPackage = packageName;
            launchVerified = false;
            audit.log("launch diminta pkg=" + packageName + " displayId=" + displayId());
            out.put("ok", true).put("result", "launched_unverified")
               .put("package", packageName).put("displayId", displayId())
               .put("note", "Intent dikirim ke display kedua; ROM tidak memberi verifikasi task pihak ketiga. Tidak ada fallback layar utama.");
        } catch (Exception e) {
            lastError = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
            audit.log("launch gagal: " + lastError);
            try { out.put("ok", false).put("error", lastError); } catch (Exception ignored) {}
        }
        return out;
    }

    public synchronized void stop() {
        releaseLocked();
        audit.log("secondary display dibersihkan");
    }

    private void releaseLocked() {
        try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Exception ignored) {}
        virtualDisplay = null;
        try { if (imageReader != null) imageReader.close(); } catch (Exception ignored) {}
        imageReader = null;
        preview = null;
        launchedPackage = "";
        launchVerified = false;
    }

    public JSONObject status() {
        JSONObject out = new JSONObject();
        try {
            Display d = display();
            out.put("ok", true);
            out.put("active", isActive());
            out.put("displayId", displayId());
            out.put("width", WIDTH).put("height", HEIGHT).put("densityDpi", DENSITY_DPI);
            out.put("state", d == null ? "none" : String.valueOf(d.getState()));
            out.put("launchedPackage", launchedPackage);
            out.put("launchVerified", launchVerified);
            out.put("lastError", lastError);
            out.put("mainDisplayTouched", false);
        } catch (Exception ignored) {}
        return out;
    }

    public JSONObject shizukuStatus() {
        JSONObject out = new JSONObject();
        try {
            boolean installed = true;
            String version = "";
            try {
                version = context.getPackageManager().getPackageInfo("moe.shizuku.privileged.api", 0).versionName;
            } catch (PackageManager.NameNotFoundException e) {
                installed = false;
            }
            boolean apiPresent = true;
            try { Class.forName("rikka.shizuku.Shizuku"); }
            catch (ClassNotFoundException e) { apiPresent = false; }
            out.put("installed", installed);
            out.put("version", version == null ? "" : version);
            out.put("apiDependencyPresent", apiPresent);
            out.put("binderAvailable", false);
            out.put("note", apiPresent
                    ? "API Shizuku terdeteksi; binder belum diikat pada build ini."
                    : "Shizuku terpasang/tidak terdeteksi, tetapi dependensi API + provider manifest belum ada di workflow build saat ini, jadi UserService belum bisa diikat. Input tidak dialihkan ke layar utama.");
        } catch (Exception ignored) {}
        return out;
    }
}
