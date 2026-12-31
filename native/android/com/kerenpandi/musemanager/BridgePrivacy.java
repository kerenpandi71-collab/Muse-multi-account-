package com.kerenpandi.musemanager;

import android.content.Context;

/** Mode privasi Ruang Kerja: blokir teks.
 *  Saat aktif agent hanya boleh melihat gambar/video layar kedua
 *  (screen.jpg/look/preview) dan tap koordinat; tree/ui/windows/
 *  tap-text/node/set-text/wait-for/ocr ditolak router. Buat login
 *  penting: teks layar tidak keluar ke agent. */
public final class BridgePrivacy {
    private static final String PREFS = "muse_bridge_privacy";
    private static final String KEY = "text_blocked";

    private BridgePrivacy() {}

    public static boolean isTextBlocked(Context context) {
        try {
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getBoolean(KEY, false);
        } catch (Exception ignored) { return false; }
    }

    public static void setTextBlocked(Context context, boolean blocked) {
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY, blocked).commit();
        } catch (Exception ignored) {}
    }
}
