package com.kerenpandi.musemanager;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Binder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Daemon service Muse Manager: berjalan sebagai shell (UID 2000)
 * lewat ADB Wireless Debugging bawaan (pairing sekali, tanpa root).
 * Tugasnya terminal shell UID 2000, daftar aplikasi, laporan RAM,
 * dan force-stop. Protokol Binder manual sederhana (tanpa AIDL).
 */
public final class BridgeDaemonService extends Binder {
    public static final int TX_STATUS = 5;
    public static final int TX_APPS = 7;
    public static final int TX_RAM = 9;
    public static final int TX_TERMINAL = 10;
    public static final int TX_TERMINAL_STOP = 11;
    public static final int TX_FORCE_STOP = 12;
    private static final int TX_DESTROY = 16777115;

    private final Context context;
    private String lastDiag = "";

    public BridgeDaemonService(Context context) {
        this.context = context;
    }

    public BridgeDaemonService() {
        this.context = null;
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
            throws RemoteException {
        // Hanya aplikasi Muse Manager sendiri yang boleh memakai
        // binder ini.
        int caller = Binder.getCallingUid();
        if (caller != appUid() && caller != 2000 && caller != 0) {
            return false;
        }
        try {
            switch (code) {
                case TX_APPS: {
                    // Shell UID 2000 melihat semua paket; proses aplikasi
                    // terpotong visibilitas paket Android 11+ tanpa <queries>.
                    reply.writeString(launcherAppsJson());
                    return true;
                }
                case TX_RAM: {
                    reply.writeString(ramJson());
                    return true;
                }
                case TX_TERMINAL: {
                    String command = data.readString();
                    boolean confirmed = data.readInt() == 1;
                    int timeoutSec = data.readInt();
                    reply.writeString(terminalJson(command, confirmed, timeoutSec));
                    return true;
                }
                case TX_TERMINAL_STOP: {
                    reply.writeInt(stopTerminal() ? 1 : 0);
                    return true;
                }
                case TX_FORCE_STOP: {
                    String pkg = data.readString();
                    reply.writeString(forceStopJson(pkg));
                    return true;
                }
                case TX_STATUS: {
                    reply.writeInt(android.os.Process.myUid());
                    reply.writeString(lastDiag);
                    return true;
                }
                case TX_DESTROY: {
                    new Thread(() -> {
                        try { Thread.sleep(200); } catch (Exception ignored) {}
                        System.exit(0);
                    }).start();
                    return true;
                }
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        } catch (Throwable e) {
            // Error (OOM/NoClassDefFound/dll) juga ditangkap: daemon
            // tidak boleh crash dan memicu dialog "terus berhenti".
            lastDiag = "transact " + code + " gagal: "
                    + e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
            try {
                if (reply != null) {
                    reply.writeInt(-1);
                    reply.writeString(lastDiag);
                }
            } catch (Throwable ignored) {}
            return true;
        }
    }

    /** Daftar aplikasi launcher (nama + package) sebagai JSON string. */
    private String launcherAppsJson() {
        try {
            Context ctx = shellContext();
            if (ctx == null) ctx = context;
            if (ctx == null) return "{\"ok\":false,\"error\":\"context daemon service kosong\"}";
            PackageManager pm = ctx.getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> found = pm.queryIntentActivities(main, 0);
            Set<String> seen = new HashSet<>();
            List<JSONObject> apps = new ArrayList<>();
            if (found != null) {
                for (ResolveInfo ri : found) {
                    if (ri == null || ri.activityInfo == null) continue;
                    String pkg = ri.activityInfo.packageName;
                    if (pkg == null || !seen.add(pkg)) continue;
                    CharSequence label = ri.loadLabel(pm);
                    boolean system = ri.activityInfo.applicationInfo != null
                            && (ri.activityInfo.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                    apps.add(new JSONObject()
                            .put("label", label == null ? pkg : label.toString())
                            .put("package", pkg)
                            .put("system", system));
                }
            }
            Collections.sort(apps, new Comparator<JSONObject>() {
                @Override public int compare(JSONObject a, JSONObject b) {
                    return a.optString("label").compareToIgnoreCase(b.optString("label"));
                }
            });
            JSONArray arr = new JSONArray();
            for (JSONObject app : apps) arr.put(app);
            return new JSONObject().put("ok", true).put("source", "daemon_shell")
                    .put("count", arr.length()).put("apps", arr).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"daftar aplikasi shell gagal: "
                    + String.valueOf(e.getMessage()).replace("\"", "'") + "\"}";
        }
    }

    /**
     * Laporan RAM dari shell: /proc/meminfo + dumpsys meminfo (proses
     * teratas PSS). Hanya membaca; tidak membunuh proses apa pun.
     */
    private String ramJson() {
        try {
            JSONObject out = new JSONObject().put("ok", true).put("source", "daemon_shell");
            java.util.Map<String, Long> mem = new java.util.HashMap<>();
            for (String line : readFile("/proc/meminfo").split("\n")) {
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("^(\\w+):\\s+(\\d+) kB").matcher(line.trim());
                if (m.find()) mem.put(m.group(1), Long.parseLong(m.group(2)));
            }
            long total = mem.containsKey("MemTotal") ? mem.get("MemTotal") : 0;
            long avail = mem.containsKey("MemAvailable") ? mem.get("MemAvailable") : 0;
            long free = mem.containsKey("MemFree") ? mem.get("MemFree") : 0;
            long swapTotal = mem.containsKey("SwapTotal") ? mem.get("SwapTotal") : 0;
            long swapFree = mem.containsKey("SwapFree") ? mem.get("SwapFree") : 0;
            out.put("totalKb", total).put("availableKb", avail).put("freeKb", free)
               .put("cachedKb", mem.containsKey("Cached") ? mem.get("Cached") : 0)
               .put("swapTotalKb", swapTotal).put("swapFreeKb", swapFree)
               .put("swapUsedKb", Math.max(0, swapTotal - swapFree));
            int availPct = total > 0 ? (int) (avail * 100 / total) : 0;
            out.put("availablePercent", availPct);
            boolean kandas = availPct < 15 || avail < 512 * 1024;
            out.put("kandas", kandas);
            out.put("warning", kandas
                    ? "RAM kandas: sisa tersedia " + (avail / 1024) + " MB (" + availPct
                            + "%); tutup aplikasi berat dari daftar proses teratas"
                    : "");
            String dump = "";
            try {
                Process proc = new ProcessBuilder("dumpsys", "meminfo")
                        .redirectErrorStream(true).start();
                dump = new String(readAll(proc.getInputStream()),
                        java.nio.charset.StandardCharsets.UTF_8);
                proc.waitFor();
            } catch (Exception ignored) {}
            // Baris ringkasan ZRAM / total dari dumpsys bila ada.
            for (String key : new String[]{"ZRAM", "Total RAM", "Free RAM", "Used RAM", "Lost RAM"}) {
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("(?m)^\\s*" + key + ":.*$").matcher(dump);
                if (m.find()) out.put(key.replace(" ", "").toLowerCase(), m.group().trim());
            }
            JSONArray top = new JSONArray();
            JSONObject watched = new JSONObject();
            boolean inPss = false;
            for (String line : dump.split("\n")) {
                if (line.contains("Total PSS by process")) { inPss = true; continue; }
                if (inPss && line.contains("Total PSS by OOM")) break;
                if (!inPss) continue;
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("^\\s*([\\d,]+)K:\\s+(\\S+)(?:\\s+\\(pid\\s+(\\d+))?").matcher(line);
                if (!m.find()) continue;
                long pss = Long.parseLong(m.group(1).replace(",", ""));
                String name = m.group(2);
                JSONObject row = new JSONObject().put("process", name).put("pssKb", pss);
                if (m.group(3) != null) row.put("pid", Integer.parseInt(m.group(3)));
                if (top.length() < 15) top.put(row);
                if (name.startsWith("com.kerenpandi.musemanager")
                        || name.startsWith("com.google.android.youtube")) {
                    watched.put(name, pss);
                }
            }
            out.put("topProcesses", top);
            out.put("watchedPssKb", watched);
            return out.toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"ram gagal: "
                    + String.valueOf(e.getMessage()).replace("\"", "'") + "\"}";
        }
    }

    private static String readFile(String path) {
        try {
            return new String(java.nio.file.Files.readAllBytes(
                    java.nio.file.Paths.get(path)), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) { return ""; }
    }


    private Context shellContext() {
        if (context == null) return null;
        if (android.os.Process.myUid() == 2000) {
            try {
                return context.createPackageContext(
                        "com.android.shell", Context.CONTEXT_IGNORE_SECURITY);
            } catch (Exception ignored) {
                // Jatuh ke konteks aplikasi; error aslinya akan dilaporkan.
            }
        }
        return context;
    }

    private String shellCmd(String... cmd) {
        try {
            Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String out = new String(readAll(proc.getInputStream()),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
            return proc.waitFor() == 0 ? out : "error";
        } catch (Exception e) { return "error"; }
    }

    private static byte[] readAll(java.io.InputStream in) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    // ---- Terminal shell (uid proses ini, biasanya 2000) ----
    private volatile Process terminalProcess;

    private volatile int cachedAppUid = -1;

    private int appUid() {
        if (cachedAppUid > 0) return cachedAppUid;
        try {
            Context ctx = context != null ? context : shellContext();
            if (ctx != null) {
                cachedAppUid = ctx.getPackageManager().getPackageUid(
                        "com.kerenpandi.musemanager", 0);
            }
        } catch (Exception ignored) {}
        return cachedAppUid;
    }

    /**
     * Force-stop aplikasi sebagai shell UID 2000 (daemon bawaan /
     * daemon ADB). Paket sistem kritis dan Muse Manager sendiri ditolak;
     * hasil diverifikasi pidof sesudahnya.
     */
    private String forceStopJson(String pkg) {
        try {
            if (pkg == null || !pkg.matches("[A-Za-z0-9_.]+")) {
                return new JSONObject().put("ok", false)
                        .put("error", "nama paket tidak valid").toString();
            }
            java.util.Set<String> blocked = new java.util.HashSet<>(
                    java.util.Arrays.asList("android",
                            "com.android.systemui",
                            "com.kerenpandi.musemanager",
                            "com.android.settings",
                            "moe.daemon.privileged.api"));
            if (blocked.contains(pkg)) {
                return new JSONObject().put("ok", false)
                        .put("error", "paket kritis tidak boleh di-force-stop: "
                                + pkg).toString();
            }
            String before = shellCmd("pidof", pkg);
            String out = shellCmd("am", "force-stop", pkg);
            Thread.sleep(400);
            String after = shellCmd("pidof", pkg);
            boolean stopped = "error".equals(after) || after.isEmpty();
            return new JSONObject().put("ok", stopped)
                    .put("package", pkg)
                    .put("uid", android.os.Process.myUid())
                    .put("pidBefore", "error".equals(before) ? "" : before)
                    .put("pidAfter", stopped ? "" : after)
                    .put("error", stopped ? ""
                            : "force-stop terkirim tapi proses masih hidup: "
                                    + after)
                    .toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"force-stop gagal: "
                    + String.valueOf(e.getMessage()).replace("\"", "'")
                    + "\"}";
        }
    }

    private String terminalJson(String command, boolean confirmed, int timeoutSec) {
        long started = SystemClock.elapsedRealtime();
        try {
            String cmd = command == null ? "" : command.trim();
            if (cmd.isEmpty()) {
                return new JSONObject().put("ok", false)
                        .put("error", "perintah kosong").toString();
            }
            // Periksa ulang di shell: jangan percaya pemanggil saja.
            String reason = BridgeTerminal.destructiveReason(cmd);
            if (reason != null && !confirmed) {
                return new JSONObject().put("ok", false)
                        .put("needsConfirmation", true).put("reason", reason)
                        .put("error", "perintah destruktif (" + reason
                                + ") butuh konfirmasi eksplisit pengguna")
                        .toString();
            }
            synchronized (this) {
                if (terminalProcess != null && terminalProcess.isAlive()) {
                    return new JSONObject().put("ok", false)
                            .put("error", "terminal sedang menjalankan perintah lain; "
                                    + "tap STOP proses dulu")
                            .toString();
                }
            }
            int timeout = BridgeTerminal.clampTimeout(timeoutSec);
            Process proc = new ProcessBuilder("/system/bin/sh", "-c", cmd)
                    .redirectErrorStream(true)
                    .directory(new java.io.File("/sdcard"))
                    .start();
            terminalProcess = proc;
            final java.io.ByteArrayOutputStream captured =
                    new java.io.ByteArrayOutputStream();
            final boolean[] truncated = {false};
            Thread reader = new Thread(() -> {
                try {
                    byte[] buf = new byte[4096];
                    int n;
                    java.io.InputStream in = proc.getInputStream();
                    while ((n = in.read(buf)) > 0) {
                        synchronized (captured) {
                            int room = BridgeTerminal.MAX_OUTPUT_BYTES - captured.size();
                            if (room > 0) captured.write(buf, 0, Math.min(n, room));
                            if (n > room) truncated[0] = true;
                        }
                    }
                } catch (Exception ignored) {}
            }, "muse-terminal-reader");
            reader.setDaemon(true);
            reader.start();
            boolean finished = proc.waitFor(timeout, java.util.concurrent.TimeUnit.SECONDS);
            boolean timedOut = !finished;
            if (timedOut) {
                proc.destroyForcibly();
                proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
            }
            reader.join(1500);
            int exit = -1;
            try { exit = proc.exitValue(); } catch (Exception ignored) {}
            String output;
            synchronized (captured) {
                output = new String(captured.toByteArray(),
                        java.nio.charset.StandardCharsets.UTF_8);
            }
            if (truncated[0]) {
                output += "\n…[output dipotong di "
                        + (BridgeTerminal.MAX_OUTPUT_BYTES / 1024) + " KB]";
            }
            return new JSONObject()
                    .put("ok", true)
                    .put("uid", android.os.Process.myUid())
                    .put("exitCode", exit)
                    .put("timedOut", timedOut)
                    .put("truncated", truncated[0])
                    .put("durationMs", SystemClock.elapsedRealtime() - started)
                    .put("output", output)
                    .toString();
        } catch (Exception e) {
            try {
                return new JSONObject().put("ok", false)
                        .put("error", e.getClass().getSimpleName() + ": " + e.getMessage())
                        .put("durationMs", SystemClock.elapsedRealtime() - started)
                        .toString();
            } catch (Exception ignored) {
                return "{\"ok\":false,\"error\":\"terminal gagal\"}";
            }
        } finally {
            terminalProcess = null;
        }
    }

    private boolean stopTerminal() {
        Process proc = terminalProcess;
        if (proc == null || !proc.isAlive()) return false;
        proc.destroyForcibly();
        return true;
    }

}
