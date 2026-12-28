package com.kerenpandi.musemanager;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONObject;

/**
 * Panel sederhana: ini "ruang kerja kedua" untuk Muse.
 * Pengguna cukup tap Mulai Kerja sekali; panel bisa disembunyikan dan
 * bridge + layar kedua tetap jalan. Detail teknis ada di menu Lanjutan.
 */
public final class BridgeDashboard {
    private final Activity activity;
    private final AndroidControlBridge bridge;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView bigStatus;
    private TextView detailStatus;
    private TextView advancedView;
    private TextView logView;
    private ImageView previewView;
    private LinearLayout advancedBox;
    private boolean previewVisible;
    private boolean attached;
    private Runnable onHide;

    public BridgeDashboard(Activity activity) {
        this.activity = activity;
        this.bridge = AndroidControlBridge.get(activity);
    }

    public View buildView(Runnable onClose, Runnable onHide) {
        this.onHide = onHide;
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(16, 19, 28));
        root.setPadding(dp(18), dp(18), dp(18), dp(18));

        root.addView(text("Ruang Kerja Muse", 22, Color.WHITE, true));
        TextView explain = text(
                "Ini layar kedua khusus buat Muse kerja di belakang. "
                        + "Layar utamamu tetap bebas kamu pakai, tidak diambil alih.",
                13, Color.rgb(205, 207, 220), false);
        explain.setPadding(0, dp(6), 0, dp(14));
        root.addView(explain);

        bigStatus = text("Belum mulai", 20, Color.rgb(184, 166, 255), true);
        root.addView(bigStatus);
        detailStatus = text("", 13, Color.WHITE, false);
        detailStatus.setPadding(0, dp(4), 0, dp(14));
        root.addView(detailStatus);

        Button start = bigButton("▶  Mulai Kerja", Color.rgb(112, 79, 226), Color.WHITE);
        start.setOnClickListener(v -> mulaiKerja());
        root.addView(start);

        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(8), 0, 0);
        Button hide = button("Sembunyikan", v -> {
            detach();
            if (this.onHide != null) this.onHide.run();
        });
        Button stop = button("■ STOP", v -> {
            bridge.stop();
            refresh();
        });
        row.addView(hide, new LinearLayout.LayoutParams(0, dp(52), 1));
        row.addView(stop, new LinearLayout.LayoutParams(0, dp(52), 1));
        root.addView(row);

        TextView hideNote = text(
                "Sembunyikan = panel ini hilang, Muse tetap kerja di belakang. "
                        + "Ketuk pill kecil “Muse” di kanan bawah buat membuka lagi.",
                12, Color.rgb(160, 163, 180), false);
        hideNote.setPadding(0, dp(8), 0, dp(4));
        root.addView(hideNote);

        Button advancedToggle = button("Lanjutan ▾", v -> {
            boolean show = advancedBox.getVisibility() != View.VISIBLE;
            advancedBox.setVisibility(show ? View.VISIBLE : View.GONE);
            refresh();
        });
        root.addView(advancedToggle, new LinearLayout.LayoutParams(-1, dp(44)));

        advancedBox = new LinearLayout(activity);
        advancedBox.setOrientation(LinearLayout.VERTICAL);
        advancedBox.setVisibility(View.GONE);
        advancedView = text("", 12, Color.rgb(255, 213, 128), false);
        advancedView.setPadding(0, dp(8), 0, dp(8));
        advancedBox.addView(advancedView);

        LinearLayout advRow1 = new LinearLayout(activity);
        advRow1.setOrientation(LinearLayout.HORIZONTAL);
        advRow1.addView(button("Lihat Layar Kedua", v -> {
            previewVisible = !previewVisible;
            previewView.setVisibility(previewVisible ? View.VISIBLE : View.GONE);
            refresh();
        }), new LinearLayout.LayoutParams(0, dp(48), 1));
        advRow1.addView(button("Uji Tap Tengah", v -> new Thread(() -> {
            try {
                JSONObject body = new JSONObject()
                        .put("type", "tap")
                        .put("displayId", bridge.displays().displayId())
                        .put("x", SecondaryDisplayManager.WIDTH / 2)
                        .put("y", SecondaryDisplayManager.HEIGHT / 2);
                bridge.input().input(body);
            } catch (Exception ignored) {}
            handler.post(this::refresh);
        }).start()), new LinearLayout.LayoutParams(0, dp(48), 1));
        advancedBox.addView(advRow1);

        LinearLayout advRow2 = new LinearLayout(activity);
        advRow2.setOrientation(LinearLayout.HORIZONTAL);
        advRow2.addView(button("Kode Pairing Baru", v -> {
            bridge.newPairingCode();
            refresh();
        }), new LinearLayout.LayoutParams(0, dp(48), 1));
        advRow2.addView(button("Cabut Pairing", v -> {
            bridge.revokePairing();
            refresh();
        }), new LinearLayout.LayoutParams(0, dp(48), 1));
        advancedBox.addView(advRow2);

        previewView = new ImageView(activity);
        previewView.setAdjustViewBounds(true);
        previewView.setVisibility(View.GONE);
        previewView.setBackgroundColor(Color.BLACK);
        advancedBox.addView(previewView, new LinearLayout.LayoutParams(-1, dp(420)));

        TextView logTitle = text("Log aktivitas", 13, Color.WHITE, true);
        logTitle.setPadding(0, dp(12), 0, dp(4));
        advancedBox.addView(logTitle);
        logView = text("", 11, Color.rgb(205, 207, 220), false);
        advancedBox.addView(logView);
        root.addView(advancedBox);

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(root);
        attached = true;
        bridge.shizuku().initListeners();
        refresh();
        scheduleRefresh();
        return scroll;
    }

    private void mulaiKerja() {
        ShizukuHelper shizuku = bridge.shizuku();
        shizuku.initListeners();
        if (shizuku.binderAlive() && !shizuku.granted()) {
            // Minta izin Shizuku sekali; sesudah granted baru mulai kerja.
            boolean already = shizuku.ensurePermission(() -> handler.post(() -> {
                bridge.startWork();
                refresh();
            }));
            if (!already) {
                refresh();
                return;
            }
        }
        bridge.startWork();
        refresh();
    }

    private void scheduleRefresh() {
        handler.postDelayed(() -> {
            if (!attached) return;
            refresh();
            scheduleRefresh();
        }, 2000);
    }

    public void detach() { attached = false; }

    private void refresh() {
        if (bigStatus == null) return;
        try {
            JSONObject s = bridge.statusJson();
            JSONObject display = s.optJSONObject("secondaryDisplay");
            JSONObject shizuku = s.optJSONObject("shizuku");
            boolean running = s.optBoolean("bridgeRunning");
            boolean displayActive = display != null && display.optBoolean("active");
            if (running && displayActive) {
                bigStatus.setText("● Sedang kerja");
                detailStatus.setText("Layar kedua aktif. Kamu bisa Sembunyikan panel ini; "
                        + "layar utama bebas dipakai.");
            } else if (running) {
                bigStatus.setText("● Menyiapkan layar kedua…");
                String err = display == null ? "" : display.optString("lastError", "");
                detailStatus.setText(err.isEmpty()
                        ? "Bridge jalan, layar kedua sedang dibuat."
                        : "Layar kedua belum bisa dibuat. Buka Lanjutan buat lihat log.");
            } else {
                bigStatus.setText("Belum mulai");
                detailStatus.setText("Ketuk Mulai Kerja sekali saja. "
                        + "Kalau Shizuku minta izin, ketuk Izinkan.");
            }
            StringBuilder sb = new StringBuilder();
            sb.append("Shizuku: ").append(shizuku == null ? "-"
                    : shizuku.optString("state", "-")).append('\n');
            sb.append("Bridge: ").append(running ? "aktif https port " + s.optInt("port") : "mati")
                    .append(" · pairing: ").append(s.optBoolean("paired") ? "otomatis terhubung" : "belum")
                    .append('\n');
            if (display != null) {
                sb.append("Layar kedua: ").append(displayActive ? "aktif" : "tidak aktif")
                        .append(" · ID ").append(display.optInt("displayId"))
                        .append(" · ").append(display.optInt("width")).append('×')
                        .append(display.optInt("height"))
                        .append(display.optBoolean("viaShizuku") ? " · via Shizuku" : "")
                        .append('\n');
            }
            String code = bridge.pairingCode();
            if (code != null && !code.isEmpty()) {
                sb.append("Kode pairing manual (5 menit): ").append(code).append('\n');
            }
            if (!bridge.fingerprint().isEmpty()) {
                sb.append("Fingerprint sertifikat:\n").append(bridge.fingerprint());
            }
            advancedView.setText(sb.toString());
            logView.setText(bridge.audit().text());
            if (previewVisible) {
                Bitmap bitmap = bridge.displays().preview();
                if (bitmap != null) previewView.setImageBitmap(bitmap);
            }
        } catch (Exception ignored) {}
    }

    private Button bigButton(String label, int bg, int fg) {
        Button button = new Button(activity);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(17);
        button.setTextColor(fg);
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(bg);
        drawable.setCornerRadius(dp(14));
        button.setBackground(drawable);
        button.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(60)));
        return button;
    }

    private Button button(String label, View.OnClickListener listener) {
        Button button = new Button(activity);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(13);
        button.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(52), 1);
        lp.setMargins(dp(3), 0, dp(3), 0);
        button.setLayoutParams(lp);
        return button;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(null, android.graphics.Typeface.BOLD);
        return view;
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
