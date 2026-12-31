package com.kerenpandi.musemanager;

import android.content.Context;
import android.content.SharedPreferences;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** Audit log bridge: tidak pernah menyimpan token, kode pairing, atau rahasia. */
public final class BridgeAuditLogger {
    private static final int MAX_LINES = 200;
    private final ArrayDeque<String> lines = new ArrayDeque<>();
    private final SharedPreferences prefs;

    public BridgeAuditLogger(Context context) {
        prefs = context.getSharedPreferences("muse_bridge_audit", Context.MODE_PRIVATE);
        String saved = prefs.getString("log", "");
        if (saved != null && !saved.isEmpty()) {
            for (String line : saved.split("\n")) if (!line.isEmpty()) lines.addLast(line);
        }
    }

    public synchronized void log(String event) {
        String clean = sanitize(event);
        String stamp = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        lines.addLast(stamp + " " + clean);
        while (lines.size() > MAX_LINES) lines.removeFirst();
        prefs.edit().putString("log", String.join("\n", lines)).apply();
    }

    public synchronized String text() {
        return lines.isEmpty() ? "(belum ada aktivitas)" : String.join("\n", lines);
    }

    static String sanitize(String value) {
        if (value == null) return "";
        String out = value.replaceAll("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]+", "$1[redacted]");
        out = out.replaceAll("(?i)(token|pairing[_ ]?code|password|secret)[\"' ]*[:=][\"' ]*[^\\s,}\"]+", "$1=[redacted]");
        // Potongan base64/data mentah panjang tidak masuk log panel.
        out = out.replaceAll("[A-Za-z0-9+/=_-]{40,}", "[data]");
        if (out.length() > 200) out = out.substring(0, 200);
        return out.replace('\n', ' ');
    }
}
