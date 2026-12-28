package com.kerenpandi.musemanager;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.input.InputManager;
import android.os.Binder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import java.lang.reflect.Method;

/**
 * UserService Shizuku: berjalan sebagai shell (uid 2000) / root sesuai cara
 * Shizuku dimulai. Membuat layar kedua dan menyuntik input HANYA ke display
 * kedua yang dibuat di sini. Protokol Binder manual sederhana (tanpa AIDL).
 */
public final class BridgeUserService extends Binder {
    public static final int TX_CREATE_DISPLAY = 1;
    public static final int TX_RELEASE_DISPLAY = 2;
    public static final int TX_INJECT_MOTION = 3;
    public static final int TX_INJECT_KEY = 4;
    public static final int TX_STATUS = 5;
    private static final int TX_DESTROY = 16777115;

    private final Context context;
    private VirtualDisplay virtualDisplay;

    public BridgeUserService(Context context) {
        this.context = context;
    }

    public BridgeUserService() {
        this.context = null;
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
            throws RemoteException {
        try {
            switch (code) {
                case TX_CREATE_DISPLAY: {
                    Surface surface = data.readParcelable(Surface.class.getClassLoader());
                    int width = data.readInt();
                    int height = data.readInt();
                    int dpi = data.readInt();
                    String error = createDisplay(surface, width, height, dpi);
                    int id = virtualDisplay != null && virtualDisplay.getDisplay() != null
                            ? virtualDisplay.getDisplay().getDisplayId() : -1;
                    reply.writeInt(id);
                    reply.writeString(error);
                    return true;
                }
                case TX_RELEASE_DISPLAY: {
                    releaseDisplay();
                    reply.writeInt(1);
                    return true;
                }
                case TX_INJECT_MOTION: {
                    int displayId = data.readInt();
                    int action = data.readInt();
                    float x = data.readFloat();
                    float y = data.readFloat();
                    reply.writeInt(injectMotion(displayId, action, x, y) ? 1 : 0);
                    return true;
                }
                case TX_INJECT_KEY: {
                    int displayId = data.readInt();
                    int keyCode = data.readInt();
                    int action = data.readInt();
                    reply.writeInt(injectKey(displayId, keyCode, action) ? 1 : 0);
                    return true;
                }
                case TX_STATUS: {
                    reply.writeInt(android.os.Process.myUid());
                    reply.writeInt(virtualDisplay != null && virtualDisplay.getDisplay() != null
                            ? virtualDisplay.getDisplay().getDisplayId() : -1);
                    return true;
                }
                case TX_DESTROY: {
                    releaseDisplay();
                    new Thread(() -> {
                        try { Thread.sleep(200); } catch (Exception ignored) {}
                        System.exit(0);
                    }).start();
                    return true;
                }
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        } catch (Exception e) {
            if (reply != null) {
                reply.writeInt(-1);
                reply.writeString(e.getClass().getSimpleName() + ": " + e.getMessage());
            }
            return true;
        }
    }

    private String createDisplay(Surface surface, int width, int height, int dpi) {
        releaseDisplay();
        if (context == null) return "context UserService kosong";
        DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        int[][] flagSets = {
            {DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY},
            {DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION},
            {DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION},
            {DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION},
        };
        String last = "";
        for (int[] set : flagSets) {
            try {
                virtualDisplay = dm.createVirtualDisplay(
                        "Muse Secondary Display", width, height, dpi, surface, set[0]);
                if (virtualDisplay != null) return "";
            } catch (Exception e) {
                last = e.getClass().getSimpleName() + ": " + e.getMessage();
                virtualDisplay = null;
            }
        }
        return last.isEmpty() ? "createVirtualDisplay null" : last;
    }

    private void releaseDisplay() {
        try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Exception ignored) {}
        virtualDisplay = null;
    }

    private boolean injectMotion(int displayId, int action, float x, float y) {
        if (displayId <= 0) return false;
        long now = SystemClock.uptimeMillis();
        MotionEvent event = MotionEvent.obtain(now, now, action, x, y, 0);
        try {
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            if (!setDisplayId(event, displayId)) return false;
            return inject(event);
        } finally {
            event.recycle();
        }
    }

    private boolean injectKey(int displayId, int keyCode, int action) {
        if (displayId <= 0) return false;
        long now = SystemClock.uptimeMillis();
        KeyEvent event = new KeyEvent(now, now, action, keyCode, 0);
        if (!setDisplayId(event, displayId)) return false;
        return inject(event);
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

    private boolean inject(Object event) {
        try {
            if (context == null) return false;
            InputManager manager = (InputManager) context.getSystemService(Context.INPUT_SERVICE);
            Method method = manager.getClass().getMethod("injectInputEvent",
                    android.view.InputEvent.class, int.class);
            Object result = method.invoke(manager, event, 0);
            return Boolean.TRUE.equals(result);
        } catch (Exception e) {
            return false;
        }
    }
}
