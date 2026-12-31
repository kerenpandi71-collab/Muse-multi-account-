package com.kerenpandi.musemanager;

import android.content.Context;
import android.hardware.input.InputManager;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import java.lang.reflect.Method;
import org.json.JSONObject;

/**
 * Input khusus layar agent pemanggil. Setiap operasi wajib displayId
 * eksplisit yang sama dengan layar agent itu sendiri (expectedDisplayId
 * dari sesi alokasi): display layar utama (0) dan layar agent lain
 * ditolak fail-closed. Tanpa izin sistem/daemon ADB hasil jujurnya
 * "unsupported" — TIDAK PERNAH dialihkan ke layar utama/lain.
 */
public final class SecondaryInputController {
    private final Context context;
    private final BridgeDisplayPool displays;
    private final BridgeAuditLogger audit;
    private volatile String lastResult = "belum diuji";

    public SecondaryInputController(Context context, BridgeDisplayPool displays, BridgeAuditLogger audit) {
        this.context = context.getApplicationContext();
        this.displays = displays;
        this.audit = audit;
    }

    /** Input panel/preview: target harus layar pool yang aktif. */
    public JSONObject input(JSONObject body) {
        int target = body == null ? -1 : body.optInt("displayId", -1);
        return input(body, target);
    }

    /** Input agent: target wajib sama dengan layar agent itu sendiri. */
    public JSONObject input(JSONObject body, int expectedDisplayId) {
        JSONObject out = new JSONObject();
        try {
            if (body == null) throw new IllegalArgumentException("body kosong");
            int target = body.optInt("displayId", expectedDisplayId);
            validateTarget(target, expectedDisplayId);
            String type = body.optString("type", "");
            long now = SystemClock.uptimeMillis();
            boolean injected;
            switch (type) {
                case "tap": {
                    float x = clamp(body.optDouble("x", -1), SecondaryDisplayManager.WIDTH);
                    float y = clamp(body.optDouble("y", -1), SecondaryDisplayManager.HEIGHT);
                    // Jalur akurat: gesture aksesibilitas display kedua,
                    // fallback injeksi daemon ADB bila belum aktif/gagal.
                    injected = BridgeAccessibilityService.gestureTapSwipe(
                            context, target, x, y, x, y, 80);
                    if (!injected) {
                        injected = injectMotion(target, MotionEvent.ACTION_DOWN, x, y, now)
                                && injectMotion(target, MotionEvent.ACTION_UP, x, y, now + 60);
                    }
                    break;
                }
                case "doubleTap": {
                    float x = clamp(body.optDouble("x", -1), SecondaryDisplayManager.WIDTH);
                    float y = clamp(body.optDouble("y", -1), SecondaryDisplayManager.HEIGHT);
                    // Satu gesture atomik (stroke 0ms + 130ms) agar emulator
                    // Windows/desktop mengenali klik ganda; dua tap HTTP
                    // terpisah jaraknya terlalu jauh, hanya memilih ikon.
                    injected = BridgeAccessibilityService.gestureDoubleTap(
                            context, target, x, y);
                    if (!injected) {
                        injected = injectMotion(target, MotionEvent.ACTION_DOWN, x, y, now);
                        Thread.sleep(50);
                        injected = injectMotion(target, MotionEvent.ACTION_UP, x, y,
                                SystemClock.uptimeMillis()) && injected;
                        Thread.sleep(80);
                        injected = injectMotion(target, MotionEvent.ACTION_DOWN, x, y,
                                SystemClock.uptimeMillis()) && injected;
                        Thread.sleep(50);
                        injected = injectMotion(target, MotionEvent.ACTION_UP, x, y,
                                SystemClock.uptimeMillis()) && injected;
                    }
                    break;
                }
                case "longPress": {
                    float x = clamp(body.optDouble("x", -1), SecondaryDisplayManager.WIDTH);
                    float y = clamp(body.optDouble("y", -1), SecondaryDisplayManager.HEIGHT);
                    injected = BridgeAccessibilityService.gestureTapSwipe(
                            context, target, x, y, x, y, 600);
                    if (!injected) {
                        injected = injectMotion(target, MotionEvent.ACTION_DOWN, x, y, now);
                        Thread.sleep(550);
                        injected = injectMotion(target, MotionEvent.ACTION_UP, x, y, SystemClock.uptimeMillis()) && injected;
                    }
                    break;
                }
                case "swipe":
                case "scroll": {
                    float x1 = clamp(body.optDouble("x1", -1), SecondaryDisplayManager.WIDTH);
                    float y1 = clamp(body.optDouble("y1", -1), SecondaryDisplayManager.HEIGHT);
                    float x2 = clamp(body.optDouble("x2", -1), SecondaryDisplayManager.WIDTH);
                    float y2 = clamp(body.optDouble("y2", -1), SecondaryDisplayManager.HEIGHT);
                    injected = BridgeAccessibilityService.gestureTapSwipe(
                            context, target, x1, y1, x2, y2, 300);
                    if (injected) break;
                    int steps = Math.max(2, Math.min(30, body.optInt("steps", 12)));
                    injected = injectMotion(target, MotionEvent.ACTION_DOWN, x1, y1, now);
                    for (int i = 1; i <= steps && injected; i++) {
                        float x = x1 + (x2 - x1) * i / steps;
                        float y = y1 + (y2 - y1) * i / steps;
                        injected = injectMotion(target, MotionEvent.ACTION_MOVE, x, y, now + i * 16L);
                    }
                    injected = injectMotion(target, MotionEvent.ACTION_UP, x2, y2, now + (steps + 1) * 16L) && injected;
                    break;
                }
                case "key": {
                    int keyCode = body.optInt("keyCode", -1);
                    if (!isAllowedKey(keyCode)) throw new IllegalArgumentException("keyCode tidak diizinkan: " + keyCode);
                    injected = injectKey(target, keyCode, now);
                    break;
                }
                case "text": {
                    String text = body.optString("text", "");
                    if (text.isEmpty() || text.length() > 200) throw new IllegalArgumentException("teks 1-200 karakter");
                    injected = true;
                    for (char c : text.toCharArray()) {
                        KeyEvent event = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_UNKNOWN, 0);
                        // Karakter unicode dikirim sebagai KeyEvent multiple; tetap target display sama.
                        KeyEvent multi = new KeyEvent(now, String.valueOf(c), 0, 0);
                        setDisplayId(multi, target);
                        injected = injectEvent(multi) && injected;
                        if (!injected) break;
                    }
                    break;
                }
                default:
                    throw new IllegalArgumentException("type tidak dikenal: " + type);
            }
            lastResult = injected ? "injected displayId=" + target : "unsupported: injeksi ditolak sistem";
            audit.log("input " + type + " displayId=" + target + " -> " + lastResult);
            out.put("ok", injected);
            out.put("supported", injected);
            out.put("displayId", target);
            out.put("result", lastResult);
            if (!injected) out.put("note", "Input independen belum tersedia (perlu izin sistem/daemon ADB daemon service). Tidak dialihkan ke layar utama.");
        } catch (Exception e) {
            lastResult = "error: " + e.getMessage();
            audit.log("input ditolak: " + lastResult);
            try { out.put("ok", false).put("supported", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) {}
        }
        return out;
    }

    private void validateTarget(int target, int expectedDisplayId) {
        if (target == 0) throw new IllegalArgumentException("displayId 0 adalah layar utama; ditolak");
        if (expectedDisplayId <= 0 || target != expectedDisplayId) {
            throw new IllegalArgumentException(
                    "displayId bukan layar agent ini; ditolak (layar agent lain tidak disentuh)");
        }
        if (!displays.isPoolDisplay(target)) {
            throw new IllegalStateException("layar agent ini tidak aktif");
        }
    }

    private float clamp(double value, int max) {
        if (value < 0 || value > max) throw new IllegalArgumentException("koordinat di luar display: " + value);
        return (float) value;
    }

    private boolean isAllowedKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_HOME
                || keyCode == KeyEvent.KEYCODE_APP_SWITCH
                || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_DEL
                || keyCode == KeyEvent.KEYCODE_TAB || keyCode == KeyEvent.KEYCODE_ESCAPE
                || keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                || keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                || keyCode == KeyEvent.KEYCODE_DPAD_CENTER;
    }

    private boolean injectMotion(int displayId, int action, float x, float y, long when) {
        if (DaemonHelper.get(context, audit).injectMotionViaService(displayId, action, x, y)) {
            return true;
        }
        MotionEvent event = MotionEvent.obtain(when, when, action, x, y, 0);
        try {
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            if (!setDisplayId(event, displayId)) return false;
            return injectEvent(event);
        } finally {
            event.recycle();
        }
    }

    private boolean injectKey(int displayId, int keyCode, long when) {
        DaemonHelper helper = DaemonHelper.get(context, audit);
        if (helper.daemonBound()) {
            return helper.injectKeyViaService(displayId, keyCode, KeyEvent.ACTION_DOWN)
                    && helper.injectKeyViaService(displayId, keyCode, KeyEvent.ACTION_UP);
        }
        boolean ok = true;
        for (int action : new int[]{KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP}) {
            KeyEvent event = new KeyEvent(when, when, action, keyCode, 0);
            if (!setDisplayId(event, displayId)) return false;
            ok = injectEvent(event) && ok;
        }
        return ok;
    }

    private boolean setDisplayId(Object event, int displayId) {
        try {
            Method method = event.getClass().getMethod("setDisplayId", int.class);
            method.invoke(event, displayId);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean injectEvent(Object event) {
        try {
            InputManager manager = (InputManager) context.getSystemService(Context.INPUT_SERVICE);
            Method method = manager.getClass().getMethod("injectInputEvent",
                    android.view.InputEvent.class, int.class);
            Object result = method.invoke(manager, event, 0); // INJECT_INPUT_EVENT_MODE_ASYNC
            return Boolean.TRUE.equals(result);
        } catch (Exception e) {
            return false;
        }
    }

    public JSONObject status() {
        JSONObject out = new JSONObject();
        try {
            out.put("mode", "explicit_display_only");
            out.put("fallbackToMainDisplay", false);
            out.put("lastResult", lastResult);
            out.put("note", "Injeksi memerlukan izin sistem atau daemon ADB daemon service; kegagalan dilaporkan unsupported, bukan dialihkan.");
        } catch (Exception ignored) {}
        return out;
    }
}
