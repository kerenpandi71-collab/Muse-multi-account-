package com.kerenpandi.musemanager;

import android.content.Context;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.view.Surface;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/**
 * Binder daemon ADB bawaan Muse Manager: satu-satunya jalur
 * privileged (shell UID 2000 lewat ADB Wireless Debugging, pairing
 * sekali, tanpa root, tanpa aplikasi pihak ketiga). Daemon
 * mengirim binder berkala; kelas ini menyimpannya, memberi tahu
 * callback saat terikat, menghidupkan ulang daemon saat binder
 * mati, dan meneruskan perintah layar/input/terminal ke daemon.
 */
public final class DaemonHelper {
    private static DaemonHelper instance;

    private final Context context;
    private final BridgeAuditLogger audit;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile IBinder service;
    private volatile String state = "daemon ADB belum dimulai";
    // Callback persisten: dipanggil tiap daemon (ter)ikat, supaya
    // layar privat fallback upgrade sendiri sesudah daemon hidup.
    private final List<Runnable> boundCallbacks = new ArrayList<>();
    private boolean retryScheduled;
    private volatile String lastCreateError = "";
    private volatile String lastDisplayMode = "";
    private final java.util.Map<Integer, String> modeBySlot =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<Integer, String> errorBySlot =
            new java.util.concurrent.ConcurrentHashMap<>();
    public String lastDisplayMode() { return lastDisplayMode; }
    public String lastCreateError() { return lastCreateError; }
    public String lastDisplayMode(int slot) {
        String m = modeBySlot.get(slot);
        return m == null ? "" : m;
    }
    public String lastCreateError(int slot) {
        String e = errorBySlot.get(slot);
        return e == null ? "" : e;
    }
    private volatile String lastCreateDiag = "";
    public String lastCreateDiag() { return lastCreateDiag; }

    private DaemonHelper(Context context, BridgeAuditLogger audit) {
        this.context = context.getApplicationContext();
        this.audit = audit;
    }

    public static synchronized DaemonHelper get(Context context,
                                                BridgeAuditLogger audit) {
        if (instance == null) instance = new DaemonHelper(context, audit);
        return instance;
    }

    public boolean daemonBound() { return service != null; }

    /**
     * Tunggu binder daemon sampai batas waktu, hidupkan daemon
     * bila belum. Perintah agent tidak boleh langsung ditolak
     * "daemon belum terikat" padahal daemon sedang dihidupkan
     * via ADB dan binder-nya dikirim berkala.
     */
    public boolean awaitBound(long timeoutMs) {
        if (service != null) return true;
        MuseDaemon.get(context, audit).ensureStarted();
        long deadline = System.currentTimeMillis() + timeoutMs;
        long nextEnsure = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            if (service != null) return true;
            if (System.currentTimeMillis() >= nextEnsure) {
                MuseDaemon.get(context, audit).ensureStarted();
                nextEnsure = System.currentTimeMillis() + 5_000;
            }
            try { Thread.sleep(200); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return service != null;
    }

    /** Binder daemon diterima dari broadcast ber-token MuseDaemon. */
    public void onDaemonBinder(IBinder binder) {
        List<Runnable> callbacks;
        synchronized (this) {
            if (service == binder) return;
            service = binder;
            callbacks = new ArrayList<>(boundCallbacks);
        }
        state = "daemon ADB Muse Manager jalan (UID 2000)";
        audit.log("daemon ADB terikat");
        try {
            binder.linkToDeath(() -> {
                synchronized (DaemonHelper.this) {
                    if (service != binder) return;
                    service = null;
                }
                audit.log("daemon ADB mati, hidupkan ulang");
                MuseDaemon.get(context, audit).onDaemonDead();
                scheduleRetry();
            }, 0);
        } catch (Exception ignored) {}
        for (Runnable r : callbacks) {
            try { r.run(); } catch (Exception ignored) {}
        }
    }

    public void onDaemonSpawnFailed() { scheduleRetry(); }

    public String state() {
        if (service != null) return "daemon ADB Muse Manager jalan (UID 2000)";
        return MuseDaemon.get(context, audit).state();
    }

    /** Daftarkan callback terikat + hidupkan daemon sekarang. */
    public void onBound(Runnable whenBound) {
        boolean alreadyBound;
        synchronized (this) {
            if (whenBound != null && !boundCallbacks.contains(whenBound)) {
                boundCallbacks.add(whenBound);
            }
            alreadyBound = service != null;
        }
        if (alreadyBound) {
            if (whenBound != null) {
                try { whenBound.run(); } catch (Exception ignored) {}
            }
            return;
        }
        MuseDaemon.get(context, audit).ensureStarted();
        scheduleRetry();
    }

    private void scheduleRetry() {
        synchronized (this) {
            if (retryScheduled || service != null
                    || boundCallbacks.isEmpty()) return;
            retryScheduled = true;
        }
        handler.postDelayed(() -> {
            synchronized (DaemonHelper.this) { retryScheduled = false; }
            if (service == null) {
                MuseDaemon.get(context, audit).ensureStarted();
                scheduleRetry();
            }
        }, 10_000);
    }

    /** Buat layar slot ini lewat daemon shell. Return displayId/-1. */
    public int createDisplayViaService(Surface surface, int width, int height,
                                       int dpi, int slot) {
        IBinder binder = service;
        if (binder == null) return -1;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeParcelable(surface, 0);
            data.writeInt(width);
            data.writeInt(height);
            data.writeInt(dpi);
            // allowOverlay=0 selalu: overlay display sistem menampilkan
            // jendela di layar utama, tidak pernah fallback otomatis.
            data.writeInt(0);
            data.writeInt(slot);
            binder.transact(BridgeDaemonService.TX_CREATE_DISPLAY, data, reply, 0);
            int id = reply.readInt();
            String error = reply.readString();
            String diag = reply.dataAvail() > 0 ? reply.readString() : "";
            String mode = reply.dataAvail() > 0 ? reply.readString() : "";
            lastDisplayMode = mode == null ? "" : mode;
            lastCreateError = error == null ? "" : error;
            modeBySlot.put(slot, lastDisplayMode);
            errorBySlot.put(slot, lastCreateError);
            lastCreateDiag = diag == null ? "" : diag;
            audit.log("daemon createDisplay layar " + slot + " id=" + id
                    + (error == null || error.isEmpty() ? "" : " error=" + error)
                    + (lastCreateDiag.isEmpty() ? "" : " diag=" + lastCreateDiag));
            return id;
        } catch (Throwable e) {
            lastCreateError = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
            errorBySlot.put(slot, lastCreateError);
            audit.log("daemon createDisplay layar " + slot + " gagal: " + lastCreateError);
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** Launch lewat shell ke layar slot ini. Return "" bila terkirim. */
    public String launchViaService(String packageName, int slot) {
        awaitBound(40_000);
        IBinder binder = service;
        if (binder == null) return "daemon belum terikat";
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeString(packageName);
            data.writeInt(slot);
            binder.transact(BridgeDaemonService.TX_LAUNCH, data, reply, 0);
            int ok = reply.readInt();
            String error = reply.readString();
            audit.log("daemon launch layar " + slot + " pkg=" + packageName + " ok=" + (ok == 1)
                    + (error == null || error.isEmpty() ? "" : " error=" + error));
            return ok == 1 ? "" : (error == null ? "launch ditolak" : error);
        } catch (Throwable e) {
            audit.log("daemon launch throwable: " + e.getClass().getSimpleName()
                    + ": " + String.valueOf(e.getMessage()));
            return e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** Daftar aplikasi launcher via shell (visibilitas penuh). Null bila belum terikat. */
    public String appsViaService() {
        IBinder binder = service;
        if (binder == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            binder.transact(BridgeDaemonService.TX_APPS, data, reply, 0);
            return reply.readString();
        } catch (Exception e) {
            audit.log("daemon apps gagal: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** Teks UI layar kedua via shell (uiautomator dump). Null bila belum terikat. */
    public String uiViaService(String expectedPackage, int width, int height,
                               int slot) {
        IBinder binder = service;
        if (binder == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeString(expectedPackage == null ? "" : expectedPackage);
            data.writeInt(width);
            data.writeInt(height);
            data.writeInt(slot);
            binder.transact(BridgeDaemonService.TX_UI, data, reply, 0);
            return reply.readString();
        } catch (Exception e) {
            audit.log("daemon ui gagal: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** Laporan RAM via shell. Null bila belum terikat. */
    public String ramViaService() {
        IBinder binder = service;
        if (binder == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            binder.transact(BridgeDaemonService.TX_RAM, data, reply, 0);
            return reply.readString();
        } catch (Exception e) {
            audit.log("daemon ram gagal: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** Terminal shell via daemon. Null bila belum terikat. */
    public String terminalViaService(String command, boolean confirmed, int timeoutSec) {
        awaitBound(40_000);
        IBinder binder = service;
        if (binder == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeString(command);
            data.writeInt(confirmed ? 1 : 0);
            data.writeInt(timeoutSec);
            binder.transact(BridgeDaemonService.TX_TERMINAL, data, reply, 0);
            return reply.readString();
        } catch (Exception e) {
            audit.log("daemon terminal gagal: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
            return null;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** Force-stop aplikasi via daemon/daemon shell. Null bila belum terikat. */
    public String forceStopViaService(String packageName) {
        awaitBound(40_000);
        IBinder binder = service;
        if (binder == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeString(packageName);
            binder.transact(BridgeDaemonService.TX_FORCE_STOP, data, reply, 0);
            String out = reply.readString();
            audit.log("force-stop " + packageName + " via daemon ADB");
            return out;
        } catch (Exception e) {
            audit.log("force-stop gagal: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
            return null;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public boolean terminalStopViaService() {
        IBinder binder = service;
        if (binder == null) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            binder.transact(BridgeDaemonService.TX_TERMINAL_STOP, data, reply, 0);
            return reply.readInt() == 1;
        } catch (Exception e) {
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** Lepas satu slot (1..4); slot 0 = semua layar (STOP bridge). */
    public void releaseDisplayViaService(int slot) {
        IBinder binder = service;
        if (binder == null) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInt(slot);
            binder.transact(BridgeDaemonService.TX_RELEASE_DISPLAY, data, reply, 0);
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public boolean injectMotionViaService(int displayId, int action, float x, float y) {
        return transactInput(BridgeDaemonService.TX_INJECT_MOTION, displayId, action, x, y, 0);
    }

    public boolean injectKeyViaService(int displayId, int keyCode, int action) {
        return transactInput(BridgeDaemonService.TX_INJECT_KEY, displayId, keyCode, 0, 0, action);
    }

    private boolean transactInput(int tx, int displayId, int a, float x, float y, int action) {
        IBinder binder = service;
        if (binder == null || displayId <= 0) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInt(displayId);
            if (tx == BridgeDaemonService.TX_INJECT_MOTION) {
                data.writeInt(a);
                data.writeFloat(x);
                data.writeFloat(y);
            } else {
                data.writeInt(a);
                data.writeInt(action);
            }
            binder.transact(tx, data, reply, 0);
            return reply.readInt() == 1;
        } catch (Exception e) {
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public JSONObject statusJson() {
        JSONObject out = new JSONObject();
        try {
            MuseDaemon daemon = MuseDaemon.get(context, audit);
            boolean bound = daemonBound();
            out.put("bound", bound);
            // Alias eksplisit: klien lama/ChatGPT membaca daemonBound,
            // granted, dan userServiceBound. Semua dari sumber yang
            // sama supaya status tidak lagi bertentangan dengan
            // terminal UID 2000 yang sebenarnya jalan.
            out.put("daemonBound", bound);
            out.put("granted", bound);
            out.put("userServiceBound", bound);
            out.put("state", state());
            out.put("uid", bound ? daemon.daemonUid() : -1);
            out.put("pid", daemon.daemonPid());
            out.put("adbPaired", daemon.adb().wasPaired());
            out.put("spawnFailed", daemon.spawnFailed());
            out.put("lastError", daemon.lastError());
            out.put("displayMode", lastDisplayMode);
            out.put("lastCreateDiag", lastCreateDiag);
            out.put("note", "Daemon ADB bawaan Muse Manager "
                    + "(Wireless Debugging pairing sekali, tanpa root, "
                    + "shell UID 2000).");
        } catch (Exception ignored) {}
        return out;
    }
}
