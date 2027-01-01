package com.kerenpandi.musemanager;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONObject;

/**
 * Preview melayang PER LAYAR: tiap layar (slot 1..4) punya kotak mini
 * sendiri, bisa dibuka bersamaan maks 4 kotak, label "Layar N · Agent".
 * Posisi awal bertumpuk rapi di pojok kanan (geser turun per slot),
 * tiap kotak bisa digeser lewat header dan di-resize -/+ sendiri.
 * Sentuhan tiap kotak diteruskan hanya ke display layar itu
 * (displayId eksplisit, diskalakan ke ukuran layar kedua); di luar kotak layar
 * utama bebas. Tutup (✕) hanya menutup kotak; STOP hanya menghentikan
 * layar itu, layar lain + bridge tetap jalan.
 *
 * Hemat RAM: frame kotak kecil (salinan 240px), refresh 10 fps per
 * slot (100ms, stagger awal per slot), scaling di thread background
 * bersama single-flight per kotak (frame telat dibuang, tidak antre),
 * bitmap lama di-recycle sesudah drawable diganti + satu loop (anti
 * recycled bitmap). Label menampilkan fps aktual frame baru; layar
 * statis memang fps-nya turun karena tidak ada frame baru.
 * Panel disembunyikan sebelum preview dibuka dari panel, jadi kotak
 * tidak menutupi panel dan panel tidak tampil rekursif di dalamnya
 * (preview adalah frame layar kedua, bukan tangkapan layar utama).
 */
public final class BridgeFloatingPreview {
    private static final int MAX_BOXES = BridgeDisplayPool.MAX_DISPLAYS;
    private static final BridgeFloatingPreview[] INSTANCES =
            new BridgeFloatingPreview[MAX_BOXES];

    private final Context context;
    private final AndroidControlBridge bridge;
    private final WindowManager wm;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final int slot;
    private LinearLayout root;
    private ImageView image;
    private TextView title;
    private WindowManager.LayoutParams params;
    private Bitmap currentBitmap;
    private boolean showing;
    private boolean big;
    private int widthDp = 132;

    /** Pacing preview adaptif: kotak besar/ambil-alih 33ms,
     *  kotak kecil 80ms; salin frame manager mengikuti visibilitas. */
    /** Scaling bitmap semua kotak di satu thread background bersama:
     *  main thread bebas, 4 kotak tidak berebut CPU. */
    private static final java.util.concurrent.ExecutorService SCALER =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "preview-scaler");
                t.setDaemon(true);
                return t;
            });
    private final java.util.concurrent.atomic.AtomicBoolean scaling =
            new java.util.concurrent.atomic.AtomicBoolean();
    private volatile int generation;
    private long lastFrameAtMs;
    private long fpsWindowStartMs;
    private int fpsFrameCount;
    private int fpsShown = -1;

    private final Runnable refresher = new Runnable() {
        @Override public void run() {
            if (!showing) return;
            refreshFrame();
            handler.postDelayed(this, big ? 33 : 80);
        }
    };

    private BridgeFloatingPreview(Context context, int slot) {
        this.context = context.getApplicationContext();
        this.bridge = AndroidControlBridge.get(this.context);
        this.wm = (WindowManager) this.context
                .getSystemService(Context.WINDOW_SERVICE);
        this.slot = slot;
    }

    private static synchronized BridgeFloatingPreview instance(
            Context context, int slot) {
        int index = Math.max(1, Math.min(MAX_BOXES, slot)) - 1;
        if (INSTANCES[index] == null) {
            INSTANCES[index] = new BridgeFloatingPreview(context, index + 1);
        }
        return INSTANCES[index];
    }

    /** Buka/tutup kotak layar utama (kompat tombol lama). */
    public static synchronized void toggle(Context context) {
        AndroidControlBridge bridge = AndroidControlBridge.get(context);
        SecondaryDisplayManager primary = bridge.displays().primaryManager();
        int slot = primary == null ? 1 : primary.slot();
        toggleSlot(context, slot);
    }

    public static synchronized void show(Context context) {
        AndroidControlBridge bridge = AndroidControlBridge.get(context);
        SecondaryDisplayManager primary = bridge.displays().primaryManager();
        showSlot(context, primary == null ? 1 : primary.slot());
    }

    public static synchronized void toggleSlot(Context context, int slot) {
        BridgeFloatingPreview preview = instance(context, slot);
        if (preview.showing) preview.hide();
        else showSlot(context, slot);
    }

    public static synchronized void showSlot(Context context, int slot) {
        if (!Settings.canDrawOverlays(context)) {
            Toast.makeText(context,
                    "Izinkan tampil di atas aplikasi lain dulu",
                    Toast.LENGTH_LONG).show();
            try {
                android.content.Intent intent = new android.content.Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:" + context.getPackageName()));
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(intent);
            } catch (Exception ignored) {
            }
            return;
        }
        instance(context, slot).showInternal();
    }

    public static synchronized boolean isShowing(int slot) {
        if (slot < 1 || slot > MAX_BOXES) return false;
        BridgeFloatingPreview preview = INSTANCES[slot - 1];
        return preview != null && preview.showing;
    }

    public static synchronized void hideSlot(int slot) {
        if (slot < 1 || slot > MAX_BOXES) return;
        BridgeFloatingPreview preview = INSTANCES[slot - 1];
        if (preview != null) preview.hide();
    }

    public static synchronized void hideAll() {
        for (BridgeFloatingPreview preview : INSTANCES) {
            if (preview != null) preview.hide();
        }
    }

    public static synchronized void hideIfShowing() {
        hideAll();
    }

    private int dp(int value) {
        return Math.round(value * context.getResources()
                .getDisplayMetrics().density);
    }

    private Button smallButton(String label, int bg) {
        Button button = new Button(context);
        button.setText(label);
        button.setTextSize(12);
        button.setTextColor(Color.WHITE);
        button.setBackgroundColor(bg);
        button.setPadding(dp(6), dp(2), dp(6), dp(2));
        button.setMinHeight(dp(36));
        button.setMinimumHeight(dp(36));
        return button;
    }

    private SecondaryDisplayManager manager() {
        return bridge.displays().managerForSlotPanel(slot);
    }

    private String label() {
        String owner = bridge.displays().ownerLabel(slot);
        return "Layar " + slot + (owner.isEmpty() ? "" : " · " + owner);
    }

    private void showInternal() {
        if (showing) return;
        root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(22, 22, 22));
        root.setPadding(dp(6), dp(6), dp(6), dp(6));

        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        title = new TextView(context);
        title.setText(label());
        title.setTextColor(Color.WHITE);
        title.setTextSize(12);
        title.setSingleLine(true);
        header.addView(title, new LinearLayout.LayoutParams(0, dp(36), 1));
        Button minus = smallButton("−", Color.rgb(38, 38, 38));
        minus.setOnClickListener(v -> resize(widthDp - 36));
        header.addView(minus, new LinearLayout.LayoutParams(dp(36), dp(36)));
        Button plus = smallButton("+", Color.rgb(38, 38, 38));
        plus.setOnClickListener(v -> resize(widthDp + 36));
        header.addView(plus, new LinearLayout.LayoutParams(dp(36), dp(36)));
        Button close = smallButton("✕", Color.rgb(38, 38, 38));
        close.setOnClickListener(v -> hide());
        header.addView(close, new LinearLayout.LayoutParams(dp(36), dp(36)));
        root.addView(header);
        attachDrag(header);

        image = new ImageView(context);
        image.setBackgroundColor(Color.BLACK);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        root.addView(image, new LinearLayout.LayoutParams(-1, imageHeight()));
        attachTouchForward(image);

        LinearLayout actions = new LinearLayout(context);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(0, dp(6), 0, 0);
        Button stop = smallButton("STOP", Color.rgb(176, 42, 36));
        stop.setOnClickListener(v -> {
            // STOP layar ini saja; layar lain + bridge tetap jalan.
            hide();
            bridge.stopDisplaySlot(slot);
            Toast.makeText(context, "Layar " + slot + " berhenti",
                    Toast.LENGTH_SHORT).show();
        });
        actions.addView(stop, new LinearLayout.LayoutParams(0, dp(40), 1));
        Button takeOver = smallButton("Ambil alih", Color.rgb(38, 128, 82));
        takeOver.setOnClickListener(v -> {
            big = !big;
            takeOver.setText(big ? "Kecilkan" : "Ambil alih");
            resize(big ? 300 : 132);
        });
        LinearLayout.LayoutParams takeLp =
                new LinearLayout.LayoutParams(0, dp(40), 1);
        takeLp.setMargins(dp(6), 0, 0, 0);
        actions.addView(takeOver, takeLp);
        root.addView(actions);

        params = new WindowManager.LayoutParams(
                dp(widthDp), WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.END;
        // Bertumpuk rapi pojok kanan: tiap slot geser turun + sedikit
        // ke kiri supaya label semua kotak terlihat.
        params.x = dp(8 + (slot - 1) * 14);
        params.y = dp(48 + (slot - 1) * 42);
        try {
            wm.addView(root, params);
            showing = true;
            generation++;
            lastFrameAtMs = 0;
            fpsWindowStartMs = System.currentTimeMillis();
            fpsFrameCount = 0;
            fpsShown = -1;
            refreshFrame();
            // Stagger awal: 4 kotak tidak scaling di milidetik sama.
            SecondaryDisplayManager m = manager();
            if (m != null) m.setPreviewVisible(true);
            handler.postDelayed(refresher, 25L * slot);
        } catch (Exception e) {
            Toast.makeText(context, "Preview gagal: " + e.getMessage(),
                    Toast.LENGTH_LONG).show();
            root = null;
        }
    }

    private int imageHeight() {
        return dp(Math.round(widthDp * (float) SecondaryDisplayManager.HEIGHT
                    / SecondaryDisplayManager.WIDTH));
    }

    private void resize(int newWidthDp) {
        widthDp = Math.max(108, Math.min(320, newWidthDp));
        if (!showing || root == null) return;
        params.width = dp(widthDp);
        image.setLayoutParams(new LinearLayout.LayoutParams(-1, imageHeight()));
        try {
            wm.updateViewLayout(root, params);
        } catch (Exception ignored) {
        }
    }

    private void attachDrag(View handle) {
        final float[] start = new float[4];
        handle.setOnTouchListener((view, event) -> {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    start[0] = event.getRawX();
                    start[1] = event.getRawY();
                    start[2] = params.x;
                    start[3] = params.y;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    // gravity END: geser kanan = x mengecil.
                    params.x = (int) (start[2] - (event.getRawX() - start[0]));
                    params.y = (int) (start[3] + (event.getRawY() - start[1]));
                    try {
                        wm.updateViewLayout(root, params);
                    } catch (Exception ignored) {
                    }
                    return true;
                default:
                    return true;
            }
        });
    }

    private void attachTouchForward(View view) {
        final float[] down = new float[2];
        final long[] downAt = new long[1];
        view.setOnTouchListener((v, event) -> {
            SecondaryDisplayManager manager = manager();
            if (manager == null || !manager.isActive()) return true;
            // Sentuhan kotak ini hanya ke display layar ini.
            int displayId = manager.displayId();
            if (displayId <= 0) return true;
            float scaleX = SecondaryDisplayManager.WIDTH
                    / (float) Math.max(1, v.getWidth());
            float scaleY = SecondaryDisplayManager.HEIGHT
                    / (float) Math.max(1, v.getHeight());
            float x = event.getX() * scaleX;
            float y = event.getY() * scaleY;
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    down[0] = x;
                    down[1] = y;
                    downAt[0] = System.currentTimeMillis();
                    return true;
                case MotionEvent.ACTION_UP:
                    try {
                        JSONObject body = new JSONObject();
                        body.put("displayId", displayId);
                        float dx = Math.abs(x - down[0]);
                        float dy = Math.abs(y - down[1]);
                        if (dx < 24 && dy < 24) {
                            body.put("type", "tap");
                            body.put("x", x);
                            body.put("y", y);
                        } else {
                            body.put("type", "swipe");
                            body.put("x1", down[0]);
                            body.put("y1", down[1]);
                            body.put("x2", x);
                            body.put("y2", y);
                            body.put("durationMs",
                                    Math.max(120, System.currentTimeMillis()
                                            - downAt[0]));
                        }
                        new Thread(() -> bridge.input()
                                .input(body, displayId)).start();
                    } catch (Exception ignored) {
                    }
                    return true;
                default:
                    return true;
            }
        });
    }

    private void refreshFrame() {
        if (image == null) return;
        SecondaryDisplayManager manager = manager();
        if (!bridge.isRunning() || manager == null || !manager.isActive()) {
            title.setText(label() + " belum aktif");
            return;
        }
        // Single-flight: scaling sebelumnya belum selesai, lewati
        // giliran ini (frame berikutnya lebih baru) daripada antre.
        if (!scaling.compareAndSet(false, true)) return;
        final int gen = generation;
        SCALER.execute(() -> {
            Bitmap bitmap = null;
            try {
                // Kotak kecil: salinan 240px cukup, hemat RAM 4 kotak.
                bitmap = manager.previewSnapshot(240);
            } catch (Throwable ignored) {
            }
            final Bitmap frame = bitmap;
            final long frameAt = manager.previewAtMs();
            handler.post(() -> {
                scaling.set(false);
                if (!showing || gen != generation || image == null) {
                    if (frame != null && !frame.isRecycled()) frame.recycle();
                    return;
                }
                updateFpsLabel(frameAt);
                if (frame == null) return;
                Bitmap old = currentBitmap;
                currentBitmap = frame;
                image.setImageBitmap(frame);
                if (old != null && old != frame) {
                    // Lepas sesudah drawable diganti + satu loop,
                    // anti recycled bitmap.
                    handler.post(() -> {
                        if (old != currentBitmap && !old.isRecycled()) {
                            old.recycle();
                        }
                    });
                }
            });
        });
    }

    /** Label "Layar N · Agent · X fps" dari frame BARU per detik.
     *  Layar statis tidak menghasilkan frame, fps turun jujur. */
    private void updateFpsLabel(long frameAtMs) {
        long now = System.currentTimeMillis();
        if (frameAtMs > 0 && frameAtMs != lastFrameAtMs) {
            lastFrameAtMs = frameAtMs;
            fpsFrameCount++;
        }
        if (now - fpsWindowStartMs >= 1000) {
            fpsShown = (int) Math.round(fpsFrameCount * 1000.0
                    / Math.max(1, now - fpsWindowStartMs));
            fpsFrameCount = 0;
            fpsWindowStartMs = now;
        }
        String text = label() + (fpsShown >= 0 ? " · " + fpsShown + " fps" : "");
        if (!text.equals(title.getText().toString())) title.setText(text);
    }

    private synchronized void hide() {
        SecondaryDisplayManager m = manager();
        if (m != null) m.setPreviewVisible(false);
        handler.removeCallbacks(refresher);
        showing = false;
        generation++; // hasil scaling yang telat dibuang + di-recycle
        big = false;
        if (root != null) {
            try {
                wm.removeView(root);
            } catch (Exception ignored) {
            }
            root = null;
        }
        if (image != null) image.setImageBitmap(null);
        image = null;
        if (currentBitmap != null && !currentBitmap.isRecycled()) {
            currentBitmap.recycle();
        }
        currentBitmap = null;
    }
}
