package com.kerenpandi.musemanager;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.Parcel;
import android.view.Surface;
import org.json.JSONObject;
import rikka.shizuku.Shizuku;

/**
 * Registrasi + izin Shizuku yang sebenarnya: provider di manifest (plugin
 * Capacitor lokal) membuat server Shizuku mengirim binder ke aplikasi ini,
 * lalu Mulai Kerja memicu request permission sekali. Sesudah granted,
 * UserService diikat untuk layar kedua + input shell.
 */
public final class ShizukuHelper {
    private static final int REQUEST_CODE = 1001;
    private static ShizukuHelper instance;

    private final Context context;
    private final BridgeAuditLogger audit;
    private volatile IBinder userService;
    private volatile boolean binding;
    private volatile String state = "belum dicek";
    private Runnable onGranted;
    private boolean listenersAdded;

    private ShizukuHelper(Context context, BridgeAuditLogger audit) {
        this.context = context.getApplicationContext();
        this.audit = audit;
    }

    public static synchronized ShizukuHelper get(Context context, BridgeAuditLogger audit) {
        if (instance == null) instance = new ShizukuHelper(context, audit);
        return instance;
    }

    public synchronized void initListeners() {
        if (listenersAdded) return;
        listenersAdded = true;
        try {
            Shizuku.addBinderReceivedListenerSticky(() -> {
                state = granted() ? "izin Shizuku sudah diberikan" : "Shizuku jalan, izin belum diberikan";
                audit.log("shizuku binder diterima, granted=" + granted());
            });
            Shizuku.addBinderDeadListener(() -> {
                state = "Shizuku berhenti";
                userService = null;
                audit.log("shizuku binder mati");
            });
            Shizuku.addRequestPermissionResultListener((requestCode, grantResult) -> {
                boolean ok = grantResult == PackageManager.PERMISSION_GRANTED;
                state = ok ? "izin Shizuku diberikan" : "izin Shizuku ditolak";
                audit.log("shizuku request permission hasil=" + (ok ? "granted" : "denied"));
                if (ok && onGranted != null) {
                    Runnable r = onGranted;
                    onGranted = null;
                    r.run();
                }
            });
        } catch (Exception e) {
            state = "Shizuku tidak tersedia: " + e.getClass().getSimpleName();
        }
    }

    public boolean binderAlive() {
        try { return Shizuku.pingBinder(); } catch (Exception e) { return false; }
    }

    public boolean granted() {
        try {
            return binderAlive()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Minta izin sekali. Mengembalikan true bila sudah granted (boleh lanjut),
     * false bila sedang menunggu pop-up izin / Shizuku belum jalan.
     */
    public synchronized boolean ensurePermission(Runnable whenGranted) {
        initListeners();
        if (!binderAlive()) {
            state = "Shizuku belum jalan — buka aplikasi Shizuku lalu Start";
            audit.log("shizuku binder tidak hidup saat Mulai Kerja");
            return false;
        }
        if (granted()) {
            state = "izin Shizuku sudah diberikan";
            return true;
        }
        try {
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                state = "izin Shizuku pernah ditolak — izinkan Muse Manager di aplikasi Shizuku > Apps";
                audit.log("shizuku rationale: izin pernah ditolak permanen");
                return false;
            }
        } catch (Exception ignored) {}
        onGranted = whenGranted;
        state = "menunggu izin Shizuku — ketuk Izinkan di pop-up";
        audit.log("shizuku request permission diminta");
        try {
            Shizuku.requestPermission(REQUEST_CODE);
        } catch (Exception e) {
            state = "gagal meminta izin Shizuku: " + e.getClass().getSimpleName();
            audit.log(state);
        }
        return false;
    }

    public String state() {
        if (binderAlive() && granted()) return "izin Shizuku sudah diberikan";
        return state;
    }

    /** Ikat UserService (proses shell). Callback di thread binder. */
    public synchronized void bindUserService(Runnable whenBound) {
        if (userService != null) {
            if (whenBound != null) whenBound.run();
            return;
        }
        if (binding || !granted()) return;
        binding = true;
        Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                new ComponentName(context.getPackageName(), BridgeUserService.class.getName()))
                .daemon(false)
                .processNameSuffix("bridge")
                .version(1)
                .tag("muse-bridge");
        ServiceConnection connection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                userService = service;
                binding = false;
                audit.log("shizuku UserService terikat");
                if (whenBound != null) whenBound.run();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                userService = null;
                binding = false;
                audit.log("shizuku UserService terputus");
            }
        };
        try {
            Shizuku.bindUserService(args, connection);
        } catch (Exception e) {
            binding = false;
            audit.log("bind UserService gagal: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    public boolean userServiceBound() { return userService != null; }

    /** Buat layar kedua lewat UserService shell. Return displayId atau -1. */
    public int createDisplayViaService(Surface surface, int width, int height, int dpi) {
        IBinder binder = userService;
        if (binder == null) return -1;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeParcelable(surface, 0);
            data.writeInt(width);
            data.writeInt(height);
            data.writeInt(dpi);
            binder.transact(BridgeUserService.TX_CREATE_DISPLAY, data, reply, 0);
            int id = reply.readInt();
            String error = reply.readString();
            audit.log("UserService createDisplay id=" + id
                    + (error == null || error.isEmpty() ? "" : " error=" + error));
            return id;
        } catch (Exception e) {
            audit.log("UserService createDisplay gagal: " + e.getClass().getSimpleName());
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public void releaseDisplayViaService() {
        IBinder binder = userService;
        if (binder == null) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            binder.transact(BridgeUserService.TX_RELEASE_DISPLAY, data, reply, 0);
        } catch (Exception ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public boolean injectMotionViaService(int displayId, int action, float x, float y) {
        return transactInput(BridgeUserService.TX_INJECT_MOTION, displayId, action, x, y, 0);
    }

    public boolean injectKeyViaService(int displayId, int keyCode, int action) {
        return transactInput(BridgeUserService.TX_INJECT_KEY, displayId, keyCode, 0, 0, action);
    }

    private boolean transactInput(int tx, int displayId, int a, float x, float y, int action) {
        IBinder binder = userService;
        if (binder == null || displayId <= 0) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInt(displayId);
            if (tx == BridgeUserService.TX_INJECT_MOTION) {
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

    public JSONObject statusJson(boolean installed) {
        JSONObject out = new JSONObject();
        try {
            out.put("installed", installed);
            out.put("binderAvailable", binderAlive());
            out.put("granted", granted());
            out.put("userServiceBound", userServiceBound());
            out.put("state", state());
            out.put("uid", binderAlive() ? safeUid() : -1);
        } catch (Exception ignored) {}
        return out;
    }

    private int safeUid() {
        try { return Shizuku.getUid(); } catch (Exception e) { return -1; }
    }
}
