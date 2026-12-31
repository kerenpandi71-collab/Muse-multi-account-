package com.kerenpandi.musemanager;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import org.json.JSONObject;

/**
 * Daemon privileged BAWAAN Muse Manager ("daemon ADB sendiri"): proses
 * app_process yang dihidupkan aplikasi lewat ADB TCP Wireless
 * Debugging (pairing SPAKE2+TLS sekali, auto-reconnect mDNS, TANPA
 * root) sebagai uid shell 2000 persis daemon ADB, lalu menyerahkan
 * binder BridgeDaemonService ke aplikasi lewat broadcast eksplisit
 * ber-token. Tidak bergantung aplikasi daemon ADB; 
 *
 * Auto hidup: Mulai Kerja / boot / binder mati -> spawn ulang. Daemon
 * mengirim ulang binder berkala, jadi aplikasi yang restart/update
 * langsung terhubung lagi tanpa tap apa pun.
 */
public final class MuseDaemon {
    public static final String ACTION_BINDER =
            "com.kerenpandi.musemanager.DAEMON_BINDER";
    public static final int DAEMON_VERSION = 14; // naik tiap kode daemon/daemon service berubah
    static final String TOKEN_FILE = "daemon.token";
    private static final long RESPAWN_MIN_INTERVAL_MS = 10_000;
    private static final long SPAWN_TIMEOUT_MS = 60_000;

    private static MuseDaemon instance;

    private final Context context;
    private final BridgeAuditLogger audit;
    private volatile boolean spawning;
    private volatile long lastSpawnAt;
    private volatile String state = "belum dimulai";
    private volatile String lastError = "";
    private volatile int daemonUid = -1;
    private volatile int daemonPid = -1;
    private volatile boolean spawnFailed;

    private MuseDaemon(Context context, BridgeAuditLogger audit) {
        this.context = context.getApplicationContext();
        this.audit = audit;
    }

    public static synchronized MuseDaemon get(Context context,
                                              BridgeAuditLogger audit) {
        if (instance == null) instance = new MuseDaemon(context, audit);
        return instance;
    }

    public String state() { return state; }
    public String lastError() { return lastError; }
    public int daemonUid() { return daemonUid; }
    public int daemonPid() { return daemonPid; }
    public boolean spawnFailed() { return spawnFailed; }

    private File tokenFile() {
        return new File(context.getFilesDir(), TOKEN_FILE);
    }

    private String readToken() {
        try {
            byte[] bytes = java.nio.file.Files.readAllBytes(
                    tokenFile().toPath());
            return new String(bytes, StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Token persisten di file privat aplikasi; diserahkan ke daemon
     * lewat shell ADB (file /data/local/tmp chmod 600, dihapus
     * daemon sesudah dibaca). Persisten supaya daemon yang sudah
     * hidup tetap diterima sesudah aplikasi restart/update.
     */
    private String rotateToken() {
        String existing = readToken();
        if (existing.length() >= 32) return existing;
        byte[] raw = new byte[24];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder();
        for (byte b : raw) sb.append(String.format("%02x", b));
        String token = sb.toString();
        try (FileOutputStream out = new FileOutputStream(tokenFile())) {
            out.write(token.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            lastError = "tulis token daemon gagal: " + e.getMessage();
        }
        return token;
    }

    /**
     * Hidupkan daemon bila belum terikat. Aman dipanggil berulang;
     * spawn di background (mDNS + koneksi ADB bisa menunggu).
     */
    public void ensureStarted() {
        DaemonHelper helper = DaemonHelper.get(context, audit);
        if (helper.daemonBound()) return;
        long now = System.currentTimeMillis();
        synchronized (this) {
            if (spawning) return;
            if (now - lastSpawnAt < RESPAWN_MIN_INTERVAL_MS) return;
            spawning = true;
            lastSpawnAt = now;
        }
        new Thread(this::spawn, "muse-daemon-spawn").start();
    }

    private boolean waitBound(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (DaemonHelper.get(context, audit).daemonBound()) {
                return true;
            }
            try { Thread.sleep(250); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return DaemonHelper.get(context, audit).daemonBound();
    }

    private MuseAdb adb;

    public synchronized MuseAdb adb() {
        if (adb == null) adb = new MuseAdb(context, audit);
        return adb;
    }

    /** Pairing sekali dari panel/notifikasi; null = sukses. */
    public String pairWithCode(int port, String code) {
        String error = adb().pairWithCode(port, code);
        if (error == null) {
            spawnFailed = false;
            synchronized (this) { lastSpawnAt = 0; }
            ensureStarted();
        }
        return error;
    }

    public void startPairing() { adb().startPairingDiscovery(); }

    private void spawn() {
        try {
            state = "menghidupkan daemon bawaan lewat ADB nirkabel…";
            String token = rotateToken();
            String apk = context.getApplicationInfo().sourceDir;
            audit.log("daemon bawaan: spawn via ADB Wireless Debugging");
            String error = adb().spawnDaemon(apk, token);
            if (error == null) {
                spawnFailed = false;
                state = "daemon bawaan dimulai via ADB, menunggu binder…";
                audit.log("daemon bawaan: ADB ok, menunggu binder");
                // Binder dikirim daemon tiap 15 detik. Bila 25 detik
                // tidak diterima, daemon lama kemungkinan zombie
                // (token/sender macet): bunuh dan hidupkan ulang
                // sekali, jangan menunggu selamanya.
                if (waitBound(12_000)) return;
                audit.log("daemon bawaan: binder tidak diterima 12 "
                        + "detik, bunuh daemon lama dan spawn ulang");
                adb().killDaemon();
                error = adb().spawnDaemon(apk, token);
                if (error == null && waitBound(12_000)) return;
                if (error == null) {
                    lastError = "binder daemon tidak diterima sesudah "
                            + "spawn ulang: " + adb().daemonDiag();
                    state = "daemon bawaan dimulai via ADB, menunggu "
                            + "binder… (" + lastError + ")";
                    synchronized (this) { lastSpawnAt = 0; }
                    return;
                }
            }
            spawnFailed = true;
            lastError = error;
            if ("PAIRING_REQUIRED".equals(error) || !adb().wasPaired()) {
                state = "daemon bawaan butuh pairing ADB sekali: tap "
                        + "Pairing ADB, nyalakan Debugging nirkabel > "
                        + "Pasangkan dengan kode, ketik kode 6 digit di "
                        + "notifikasi Muse Manager";
                adb().startPairingDiscovery();
            } else {
                state = "daemon bawaan gagal via ADB: " + error
                        + ". Pastikan Debugging nirkabel nyala "
                        + "(Pengaturan > Opsi pengembang), lalu tap "
                        + "Mulai Kerja lagi";
            }
            audit.log("daemon bawaan: " + state);
            DaemonHelper.get(context, audit).onDaemonSpawnFailed();
        } catch (Exception e) {
            spawnFailed = true;
            lastError = e.getClass().getSimpleName() + ": "
                    + String.valueOf(e.getMessage());
            state = "daemon bawaan gagal: " + lastError;
            audit.log("daemon bawaan spawn gagal: " + lastError);
            DaemonHelper.get(context, audit).onDaemonSpawnFailed();
        } finally {
            synchronized (this) { spawning = false; }
        }
    }

    /**
     * Terima binder dari daemon (broadcast eksplisit). Verifikasi token
     * + uid pengirim yang diklaim daemon; token 192-bit hanya
     * diserahkan lewat shell ADB ke daemon, jadi aplikasi lain
     * tidak bisa memalsukan.
     */
    public static void acceptBinder(Context context, Intent intent) {
        try {
            Bundle extras = intent == null ? null : intent.getExtras();
            if (extras == null) return;
            IBinder binder = extras.getBinder("binder");
            String token = extras.getString("token", "");
            int uid = extras.getInt("uid", -1);
            int version = extras.getInt("version", -1);
            int pid = extras.getInt("pid", -1);
            if (binder == null || version != DAEMON_VERSION) return;
            if (uid != 2000 && uid != 0) return;
            AndroidControlBridge bridge = AndroidControlBridge.get(context);
            MuseDaemon daemon = get(context, bridge.audit());
            String expected = daemon.readToken();
            if (expected.isEmpty() || !expected.equals(token)) {
                bridge.audit().log("daemon bawaan: binder ditolak, "
                        + "token tidak cocok");
                return;
            }
            daemon.daemonUid = uid;
            daemon.daemonPid = pid;
            daemon.spawnFailed = false;
            daemon.lastError = "";
            daemon.state = "daemon bawaan jalan (UID " + uid
                    + "), tanpa aplikasi pihak ketiga";
            DaemonHelper.get(context, bridge.audit())
                    .onDaemonBinder(binder);
        } catch (Exception ignored) {}
    }

    void onDaemonDead() {
        daemonUid = -1;
        daemonPid = -1;
        state = "daemon bawaan mati, dihidupkan ulang…";
        // Izinkan respawn segera sesudah kematian terdeteksi.
        synchronized (this) { lastSpawnAt = 0; }
        ensureStarted();
    }

    public JSONObject statusJson() {
        JSONObject out = new JSONObject();
        try {
            out.put("builtIn", true);
            out.put("version", DAEMON_VERSION);
            out.put("state", state);
            out.put("uid", daemonUid);
            out.put("pid", daemonPid);
            out.put("spawnFailed", spawnFailed);
            out.put("lastError", lastError);
            out.put("adbPaired", adb().wasPaired());
            out.put("pairingPort", adb().pairingPort());
            out.put("lastPairError", adb().lastPairError());
            out.put("lastConnectError", adb().lastConnectError());
            out.put("note", "Daemon privileged bawaan Muse Manager "
                    + "(ADB Wireless Debugging pairing sekali, tanpa "
                    + "root, jalan sebagai shell UID 2000). "
                    + "Aplikasi daemon ADB hanya cadangan.");
        } catch (Exception ignored) {}
        return out;
    }
}
