package com.kerenpandi.musemanager;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.view.Surface;
import java.util.ArrayList;
import java.util.List;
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
    /** Naik tiap kode UserService berubah supaya proses shell lama tidak dipakai ulang. */
    public static final int USER_SERVICE_VERSION = 13; // v13: daemon bawaan + force-stop
    private static final long BIND_TIMEOUT_MS = 8_000;
    private static ShizukuHelper instance;

    private final Context context;
    private final BridgeAuditLogger audit;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile IBinder userService;
    // Sumber UserService terikat: "daemon" (bawaan Muse Manager,
    // jalur utama) atau "shizuku" (aplikasi Shizuku, cadangan).
    private volatile String userServiceSource = "";
    private volatile boolean binding;
    private volatile String state = "belum dicek";
    private Runnable onGranted;
    // Listener persisten: dipanggil tiap UserService (ter)ikat, bukan sekali,
    // supaya layar privat fallback selalu upgrade sendiri sesudah rebind
    // tanpa pengguna tap Mulai Kerja ulang.
    private final List<Runnable> boundCallbacks = new ArrayList<>();
    private int bindAttempt;
    private int bindGeneration;
    private boolean retryScheduled;
    private volatile String lastBindError = "";
    private volatile String lastCreateError = "";
    private volatile String lastDisplayMode = "";
    // Mode/error per slot: buat 4 layar paralel tidak saling menimpa.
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
                // Binder baru datang (mis. autostart balapan dengan Shizuku):
                // langsung coba ikat lagi, jangan tunggu Mulai Kerja ulang.
                if (granted()) tryBind();
            });
            Shizuku.addBinderDeadListener(() -> {
                audit.log("shizuku binder mati");
                synchronized (ShizukuHelper.this) {
                    if ("daemon".equals(userServiceSource)) return;
                    state = "Shizuku berhenti";
                    userService = null;
                    userServiceSource = "";
                    binding = false;
                    bindGeneration++;
                }
                scheduleRetry();
            });
            Shizuku.addRequestPermissionResultListener((requestCode, grantResult) -> {
                boolean ok = grantResult == PackageManager.PERMISSION_GRANTED;
                state = ok ? "izin Shizuku diberikan" : "izin Shizuku ditolak";
                audit.log("shizuku request permission hasil=" + (ok ? "granted" : "denied"));
                if (ok) tryBind();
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

    public boolean daemonBound() {
        return userService != null && "daemon".equals(userServiceSource);
    }

    public String userServiceSource() { return userServiceSource; }

    /** Binder daemon bawaan diterima: jalur utama, gantikan cadangan. */
    public void onDaemonBinder(IBinder binder) {
        List<Runnable> callbacks;
        synchronized (this) {
            if (userService == binder && daemonBound()) return;
            // Layar yang dibuat UserService Shizuku lama mati bila
            // diganti di tengah sesi; daemon hanya mengambil alih
            // bila belum ada yang terikat atau sumbernya daemon juga.
            if (userService != null && !daemonBound()) {
                audit.log("daemon bawaan siap, UserService Shizuku "
                        + "yang sedang dipakai tidak diganti di tengah sesi");
                return;
            }
            userService = binder;
            userServiceSource = "daemon";
            binding = false;
            bindAttempt = 0;
            lastBindError = "";
            callbacks = new ArrayList<>(boundCallbacks);
        }
        state = "daemon bawaan Muse Manager jalan (UID 2000), "
                + "tanpa aplikasi Shizuku";
        audit.log("daemon bawaan terikat, UserService versi="
                + USER_SERVICE_VERSION);
        try {
            binder.linkToDeath(() -> {
                synchronized (ShizukuHelper.this) {
                    if (userService != binder) return;
                    userService = null;
                    userServiceSource = "";
                }
                audit.log("daemon bawaan mati, hidupkan ulang");
                MuseDaemon.get(context, audit).onDaemonDead();
                scheduleRetry();
            }, 0);
        } catch (Exception ignored) {}
        for (Runnable r : callbacks) {
            try { r.run(); } catch (Exception ignored) {}
        }
    }

    /** Spawn daemon gagal (ADB belum pairing/mati): coba cadangan. */
    public void onDaemonSpawnFailed() {
        scheduleRetry();
    }

    public boolean binderAlive() {
        if (daemonBound()) return true;
        try { return Shizuku.pingBinder(); } catch (Exception e) { return false; }
    }

    private boolean shizukuGranted() {
        try {
            return Shizuku.pingBinder()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean granted() {
        return daemonBound() || shizukuGranted();
    }

    /**
     * Minta izin sekali. Mengembalikan true bila sudah granted (boleh lanjut),
     * false bila sedang menunggu pop-up izin / Shizuku belum jalan.
     */
    public synchronized boolean ensurePermission(Runnable whenGranted) {
        initListeners();
        if (daemonBound()) {
            state = "daemon bawaan Muse Manager jalan (UID 2000), "
                    + "tanpa aplikasi Shizuku";
            return true;
        }
        // Jalur utama: hidupkan daemon bawaan sendiri lewat ADB
        // nirkabel (pairing sekali, tanpa root). Tidak menunggu
        // aplikasi Shizuku sama sekali.
        MuseDaemon.get(context, audit).ensureStarted();
        if (shizukuGranted()) {
            state = "izin Shizuku sudah diberikan (cadangan)";
            return true;
        }
        if (!binderAlive()) {
            state = "menghidupkan daemon bawaan Muse Manager…";
            audit.log("daemon bawaan dihidupkan saat Mulai Kerja");
            return false;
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
        if (daemonBound()) {
            return "daemon bawaan Muse Manager jalan (UID 2000), "
                    + "tanpa aplikasi Shizuku";
        }
        if (userService != null) return "izin Shizuku sudah diberikan, UserService terikat (cadangan)";
        MuseDaemon daemon = MuseDaemon.get(context, audit);
        if (!daemon.spawnFailed()) return daemon.state();
        if (binderAlive() && granted()) {
            return binding || retryScheduled
                    ? "izin Shizuku sudah diberikan, UserService sedang diikat ulang"
                            + (bindAttempt > 0 ? " (percobaan " + bindAttempt + ")" : "")
                    : "izin Shizuku sudah diberikan";
        }
        return state;
    }

    /**
     * Ikat UserService (proses shell). Callback bersifat persisten dan
     * dipanggil tiap kali terikat/terikat ulang. Bind yang menggantung
     * (mis. proses shell mati saat update aplikasi) tidak boleh macet
     * selamanya: ada timeout + retry backoff sampai terikat, tanpa perlu
     * pengguna tap Mulai Kerja ulang.
     */
    public void bindUserService(Runnable whenBound) {
        boolean alreadyBound;
        synchronized (this) {
            if (whenBound != null && !boundCallbacks.contains(whenBound)) {
                boundCallbacks.add(whenBound);
            }
            alreadyBound = userService != null;
            if (!alreadyBound) bindAttempt = 0;
        }
        if (alreadyBound) {
            if (whenBound != null) {
                try { whenBound.run(); } catch (Exception ignored) {}
            }
            return;
        }
        initListeners();
        tryBind();
    }

    private void tryBind() {
        final int generation;
        synchronized (this) {
            if (userService != null || binding) return;
            if (boundCallbacks.isEmpty()) return;
            if (!MuseDaemon.get(context, audit).spawnFailed()) {
                // Daemon bawaan jalur utama: hidupkan + tunggu binder.
                // Shizuku tidak disentuh selama daemon belum gagal.
                MuseDaemon.get(context, audit).ensureStarted();
                state = MuseDaemon.get(context, audit).state();
                scheduleRetryLocked();
                return;
            }
            if (!shizukuGranted()) {
                state = binderAlive()
                        ? "izin Shizuku belum diberikan (cadangan)"
                        : MuseDaemon.get(context, audit).state();
                scheduleRetryLocked();
                return;
            }
            binding = true;
            bindAttempt++;
            generation = ++bindGeneration;
        }
        Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                new ComponentName(context.getPackageName(), BridgeUserService.class.getName()))
                .daemon(false)
                .processNameSuffix("bridge")
                .version(USER_SERVICE_VERSION)
                .tag("muse-bridge");
        ServiceConnection connection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                List<Runnable> callbacks;
                synchronized (ShizukuHelper.this) {
                    if (userService != null && generation != bindGeneration) return;
                    userService = service;
                    userServiceSource = "shizuku";
                    binding = false;
                    bindAttempt = 0;
                    lastBindError = "";
                    callbacks = new ArrayList<>(boundCallbacks);
                }
                state = "izin Shizuku sudah diberikan, UserService terikat";
                audit.log("shizuku UserService terikat versi=" + USER_SERVICE_VERSION);
                for (Runnable r : callbacks) {
                    try { r.run(); } catch (Exception ignored) {}
                }
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                synchronized (ShizukuHelper.this) {
                    if (generation != bindGeneration) return;
                    userService = null;
                    userServiceSource = "";
                    binding = false;
                }
                audit.log("shizuku UserService terputus, bind ulang dijadwalkan");
                scheduleRetry();
            }
        };
        // Timeout: onServiceConnected tidak datang = bind menggantung.
        // Lepaskan status binding dan coba lagi dengan koneksi baru.
        handler.postDelayed(() -> {
            synchronized (ShizukuHelper.this) {
                if (!binding || generation != bindGeneration) return;
                binding = false;
                lastBindError = "bind UserService timeout percobaan " + bindAttempt;
            }
            audit.log(lastBindError + ", retry dijadwalkan");
            scheduleRetry();
        }, BIND_TIMEOUT_MS);
        try {
            audit.log("bind UserService percobaan " + bindAttempt
                    + " versi=" + USER_SERVICE_VERSION);
            Shizuku.bindUserService(args, connection);
        } catch (Exception e) {
            synchronized (this) { binding = false; }
            lastBindError = e.getClass().getSimpleName() + ": " + e.getMessage();
            audit.log("bind UserService gagal: " + lastBindError + ", retry dijadwalkan");
            scheduleRetry();
        }
    }

    private void scheduleRetry() {
        synchronized (this) { scheduleRetryLocked(); }
    }

    /** Panggil hanya sambil memegang lock this. Backoff 2,4,8,15,30 detik. */
    private void scheduleRetryLocked() {
        if (retryScheduled || userService != null || boundCallbacks.isEmpty()) return;
        retryScheduled = true;
        long delay = bindAttempt <= 1 ? 2_000
                : bindAttempt == 2 ? 4_000
                : bindAttempt == 3 ? 8_000
                : bindAttempt == 4 ? 15_000 : 30_000;
        handler.postDelayed(() -> {
            synchronized (ShizukuHelper.this) { retryScheduled = false; }
            tryBind();
        }, delay);
    }

    public String lastBindError() { return lastBindError; }

    public boolean userServiceBound() { return userService != null; }

    /** Buat layar slot ini lewat UserService shell. Return displayId/-1. */
    public int createDisplayViaService(Surface surface, int width, int height,
                                       int dpi, int slot) {
        IBinder binder = userService;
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
            binder.transact(BridgeUserService.TX_CREATE_DISPLAY, data, reply, 0);
            int id = reply.readInt();
            String error = reply.readString();
            String diag = reply.dataAvail() > 0 ? reply.readString() : "";
            String mode = reply.dataAvail() > 0 ? reply.readString() : "";
            lastDisplayMode = mode == null ? "" : mode;
            lastCreateError = error == null ? "" : error;
            modeBySlot.put(slot, lastDisplayMode);
            errorBySlot.put(slot, lastCreateError);
            lastCreateDiag = diag == null ? "" : diag;
            audit.log("UserService createDisplay layar " + slot + " id=" + id
                    + (error == null || error.isEmpty() ? "" : " error=" + error)
                    + (lastCreateDiag.isEmpty() ? "" : " diag=" + lastCreateDiag));
            return id;
        } catch (Throwable e) {
            lastCreateError = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
            errorBySlot.put(slot, lastCreateError);
            audit.log("UserService createDisplay layar " + slot + " gagal: " + lastCreateError);
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** Launch lewat shell ke layar slot ini. Return "" bila terkirim. */
    public String launchViaService(String packageName, int slot) {
        IBinder binder = userService;
        if (binder == null) return "UserService belum terikat";
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeString(packageName);
            data.writeInt(slot);
            binder.transact(BridgeUserService.TX_LAUNCH, data, reply, 0);
            int ok = reply.readInt();
            String error = reply.readString();
            audit.log("UserService launch layar " + slot + " pkg=" + packageName + " ok=" + (ok == 1)
                    + (error == null || error.isEmpty() ? "" : " error=" + error));
            return ok == 1 ? "" : (error == null ? "launch ditolak" : error);
        } catch (Throwable e) {
            audit.log("UserService launch throwable: " + e.getClass().getSimpleName()
                    + ": " + String.valueOf(e.getMessage()));
            return e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** Daftar aplikasi launcher via shell (visibilitas penuh). Null bila belum terikat. */
    public String appsViaService() {
        IBinder binder = userService;
        if (binder == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            binder.transact(BridgeUserService.TX_APPS, data, reply, 0);
            return reply.readString();
        } catch (Exception e) {
            audit.log("UserService apps gagal: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** Teks UI layar kedua via shell (uiautomator dump). Null bila belum terikat. */
    public String uiViaService(String expectedPackage, int width, int height,
                               int slot) {
        IBinder binder = userService;
        if (binder == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeString(expectedPackage == null ? "" : expectedPackage);
            data.writeInt(width);
            data.writeInt(height);
            data.writeInt(slot);
            binder.transact(BridgeUserService.TX_UI, data, reply, 0);
            return reply.readString();
        } catch (Exception e) {
            audit.log("UserService ui gagal: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** Laporan RAM via shell. Null bila belum terikat. */
    public String ramViaService() {
        IBinder binder = userService;
        if (binder == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            binder.transact(BridgeUserService.TX_RAM, data, reply, 0);
            return reply.readString();
        } catch (Exception e) {
            audit.log("UserService ram gagal: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** Terminal shell via UserService. Null bila belum terikat. */
    public String terminalViaService(String command, boolean confirmed, int timeoutSec) {
        IBinder binder = userService;
        if (binder == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeString(command);
            data.writeInt(confirmed ? 1 : 0);
            data.writeInt(timeoutSec);
            binder.transact(BridgeUserService.TX_TERMINAL, data, reply, 0);
            return reply.readString();
        } catch (Exception e) {
            audit.log("UserService terminal gagal: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
            return null;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** Force-stop aplikasi via daemon/UserService shell. Null bila belum terikat. */
    public String forceStopViaService(String packageName) {
        IBinder binder = userService;
        if (binder == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeString(packageName);
            binder.transact(BridgeUserService.TX_FORCE_STOP, data, reply, 0);
            String out = reply.readString();
            audit.log("force-stop " + packageName + " via " + userServiceSource);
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
        IBinder binder = userService;
        if (binder == null) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            binder.transact(BridgeUserService.TX_TERMINAL_STOP, data, reply, 0);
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
        IBinder binder = userService;
        if (binder == null) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInt(slot);
            binder.transact(BridgeUserService.TX_RELEASE_DISPLAY, data, reply, 0);
        } catch (Throwable ignored) {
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
            out.put("uid", daemonBound()
                    ? MuseDaemon.get(context, audit).daemonUid()
                    : binderAlive() ? safeUid() : -1);
            out.put("userServiceSource", userServiceSource);
            out.put("daemon", MuseDaemon.get(context, audit).statusJson());
            out.put("userServiceVersion", USER_SERVICE_VERSION);
            out.put("userServiceBinding", binding || retryScheduled);
            out.put("userServiceBindAttempt", bindAttempt);
            out.put("lastBindError", lastBindError);
            out.put("displayMode", lastDisplayMode);
            out.put("lastCreateDiag", lastCreateDiag);
        } catch (Exception ignored) {}
        return out;
    }

    private int safeUid() {
        try { return Shizuku.getUid(); } catch (Exception e) { return -1; }
    }
}
