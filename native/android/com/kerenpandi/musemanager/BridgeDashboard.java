package com.kerenpandi.musemanager;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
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

/** Dashboard native pengendali bridge. Preview hanya gambar; bukan jalur input. */
public final class BridgeDashboard {
    private final Activity activity;
    private final AndroidControlBridge bridge;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView statusView;
    private TextView pairingView;
    private TextView logView;
    private ImageView previewView;
    private boolean previewVisible;
    private boolean attached;

    public BridgeDashboard(Activity activity) {
        this.activity = activity;
        this.bridge = AndroidControlBridge.get(activity);
    }

    public View buildView(Runnable onClose) {
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(16, 19, 28));
        root.setPadding(dp(16), dp(16), dp(16), dp(16));

        TextView title = text("Android Control Bridge", 20, Color.WHITE, true);
        root.addView(title);
        TextView subtitle = text("Layar kedua terisolasi untuk Muse. Layar utama tidak disentuh; "
                + "input tidak pernah dialihkan ke layar utama.", 12, Color.rgb(184, 166, 255), false);
        root.addView(subtitle);

        statusView = text("", 12, Color.WHITE, false);
        statusView.setPadding(0, dp(12), 0, dp(8));
        root.addView(statusView);

        pairingView = text("", 13, Color.rgb(255, 213, 128), true);
        root.addView(pairingView);

        LinearLayout row1 = row();
        row1.addView(button("▶ Start", v -> { bridge.start(); refresh(); }));
        row1.addView(button("■ STOP", v -> { bridge.stop(); refresh(); }));
        row1.addView(button("Revoke Pairing", v -> { bridge.revokePairing(); refresh(); }));
        root.addView(row1);

        LinearLayout row2 = row();
        row2.addView(button("Kode Pairing Baru", v -> { bridge.newPairingCode(); refresh(); }));
        row2.addView(button("Preview Layar Kedua", v -> {
            previewVisible = !previewVisible;
            previewView.setVisibility(previewVisible ? View.VISIBLE : View.GONE);
            refresh();
        }));
        root.addView(row2);

        LinearLayout row3 = row();
        row3.addView(button("Buka Muse di Layar Kedua", v -> {
            bridge.displays().launch(activity.getPackageName());
            refresh();
        }));
        row3.addView(button("Uji Tap Tengah", v -> new Thread(() -> {
            try {
                JSONObject body = new JSONObject()
                        .put("type", "tap")
                        .put("displayId", bridge.displays().displayId())
                        .put("x", SecondaryDisplayManager.WIDTH / 2)
                        .put("y", SecondaryDisplayManager.HEIGHT / 2);
                bridge.input().input(body);
            } catch (Exception ignored) {}
            handler.post(this::refresh);
        }).start()));
        root.addView(row3);

        previewView = new ImageView(activity);
        previewView.setAdjustViewBounds(true);
        previewView.setVisibility(View.GONE);
        previewView.setBackgroundColor(Color.BLACK);
        root.addView(previewView, new LinearLayout.LayoutParams(-1, dp(420)));

        TextView logTitle = text("Log aktivitas", 13, Color.WHITE, true);
        logTitle.setPadding(0, dp(12), 0, dp(4));
        root.addView(logTitle);
        logView = text("", 11, Color.rgb(205, 207, 220), false);
        root.addView(logView);

        Button close = button("Tutup Dashboard", v -> { detach(); onClose.run(); });
        root.addView(close);

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(root);
        attached = true;
        refresh();
        scheduleRefresh();
        return scroll;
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
        if (statusView == null) return;
        try {
            JSONObject s = bridge.statusJson();
            JSONObject display = s.optJSONObject("secondaryDisplay");
            JSONObject shizuku = s.optJSONObject("shizuku");
            JSONObject input = s.optJSONObject("input");
            StringBuilder sb = new StringBuilder();
            sb.append("Bridge: ").append(s.optBoolean("bridgeRunning") ? "AKTIF https port " + s.optInt("port") : "mati").append('\n');
            sb.append("Autentikasi: ").append(s.optBoolean("paired") ? "paired" : "belum paired").append('\n');
            sb.append("Shizuku: ").append(shizuku != null && shizuku.optBoolean("installed")
                    ? "terpasang " + shizuku.optString("version") + ", binder " + (shizuku.optBoolean("binderAvailable") ? "tersedia" : "belum terikat")
                    : "tidak terdeteksi").append('\n');
            if (display != null) {
                sb.append("Layar kedua: ").append(display.optBoolean("active") ? "aktif" : "tidak aktif")
                  .append(" · ID ").append(display.optInt("displayId"))
                  .append(" · ").append(display.optInt("width")).append('×').append(display.optInt("height"))
                  .append(" @").append(display.optInt("densityDpi")).append("dpi\n");
                String pkg = display.optString("launchedPackage", "");
                sb.append("Aplikasi layar kedua: ").append(pkg.isEmpty() ? "-" : pkg)
                  .append(display.optBoolean("launchVerified") ? " (terverifikasi)" : " (belum terverifikasi ROM)").append('\n');
            }
            sb.append("Input independen: ").append(input == null ? "-" : input.optString("lastResult")).append('\n');
            sb.append("Integrasi runtime Muse: belum terverifikasi (tidak ada custom tool/connector yang terbukti)");
            statusView.setText(sb.toString());
            String code = bridge.pairingCode();
            pairingView.setText(code == null || code.isEmpty()
                    ? (bridge.fingerprint().isEmpty() ? "" : "Fingerprint sertifikat (pinning):\n" + bridge.fingerprint())
                    : "Kode pairing (5 menit, sekali pakai): " + code
                      + "\nFingerprint sertifikat (pinning):\n" + bridge.fingerprint());
            logView.setText(bridge.audit().text());
            if (previewVisible) {
                Bitmap bitmap = bridge.displays().preview();
                if (bitmap != null) previewView.setImageBitmap(bitmap);
            }
        } catch (Exception ignored) {}
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(4), 0, dp(4));
        return row;
    }

    private Button button(String label, View.OnClickListener listener) {
        Button button = new Button(activity);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(12);
        button.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1);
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
