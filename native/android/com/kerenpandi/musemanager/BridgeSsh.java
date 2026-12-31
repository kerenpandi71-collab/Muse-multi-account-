package com.kerenpandi.musemanager;

import android.content.Context;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * SSH server di mode Termux (openssh dari pkg), port 8022.
 *
 * Keamanan: hanya dengar di alamat Tailscale perangkat (100.x) +
 * localhost, TIDAK di Wi-Fi/internet bebas. Login kunci publik saja,
 * password mati total. Host key ed25519 persisten di home Termux
 * (~/.ssh/ssh_host_ed25519_key), update APK / reinstall paket tidak
 * menggantinya. Kunci publik agent ditambah lewat panel (tempel) atau
 * endpoint terautentikasi POST /v1/ssh/authorized-key; format divalidasi,
 * duplikat ditolak. STOP bridge menghentikan sshd juga.
 */
public final class BridgeSsh {
    public static final int PORT = 8022;
    private static volatile boolean starting;
    private static volatile String lastError = "";
    private static volatile String listenAddress = "";
    private static volatile boolean logTrimmerStarted;
    // Log SSH dibatasi kecil: pangkas berkala, simpan ekor 64 KB saja.
    // Tanpa ini sshd.log pernah membengkak 1,07 GB di HP pengguna.
    private static final long SSH_LOG_MAX_BYTES = 256L * 1024L;
    private static final int SSH_LOG_KEEP_BYTES = 64 * 1024;
    private static final String PREFS = "muse_bridge_ssh";

    /** SSH sebelumnya aktif? Dicatat commit() supaya selamat dari restart. */
    public static boolean wasActive(Context ctx) {
        try {
            return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getBoolean("was_active", false);
        } catch (Exception e) { return false; }
    }

    private static void rememberWasActive(Context ctx, boolean active) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean("was_active", active).commit();
        } catch (Exception ignored) {}
    }

    private BridgeSsh() {}

    private static File sshDir(Context ctx) {
        return new File(BridgeTermux.homeDir(ctx), ".ssh");
    }
    private static File authorizedKeys(Context ctx) {
        return new File(sshDir(ctx), "authorized_keys");
    }
    private static File hostKey(Context ctx) {
        return new File(sshDir(ctx), "ssh_host_ed25519_key");
    }
    private static boolean opensshInstalled(Context ctx) {
        return new File(BridgeTermux.usrDir(ctx), "bin/sshd").isFile()
                || new File(BridgeTermux.usrDir(ctx), "sbin/sshd").isFile();
    }

    public static int authorizedKeyCount(Context ctx) {
        try {
            File f = authorizedKeys(ctx);
            if (!f.isFile()) return 0;
            int count = 0;
            for (String line : Files.readAllLines(f.toPath(),
                    StandardCharsets.UTF_8)) {
                String t = line.trim();
                if (!t.isEmpty() && !t.startsWith("#")) count++;
            }
            return count;
        } catch (Exception e) { return 0; }
    }

    /** Fingerprint host key dari file .pub, tanpa shell (cepat, panel). */
    public static String hostKeyFingerprint(Context ctx) {
        try {
            File pub = new File(sshDir(ctx), "ssh_host_ed25519_key.pub");
            if (!pub.isFile()) return "";
            String[] parts = new String(Files.readAllBytes(pub.toPath()),
                    StandardCharsets.UTF_8).trim().split("\\s+");
            if (parts.length < 2) return "";
            byte[] blob = android.util.Base64.decode(parts[1],
                    android.util.Base64.DEFAULT);
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(blob);
            return "SHA256:" + android.util.Base64.encodeToString(digest,
                    android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
        } catch (Exception e) { return ""; }
    }

    public static JSONObject statusJson(Context ctx) {
        JSONObject out = new JSONObject();
        try {
            boolean termux = BridgeTermux.isInstalled(ctx);
            boolean running = BridgeTermux.daemonAlive()
                    && "ssh".equals(BridgeTermux.daemonLabel());
            out.put("ok", true);
            out.put("termuxInstalled", termux);
            out.put("opensshInstalled", termux && opensshInstalled(ctx));
            out.put("running", running);
            out.put("starting", starting);
            out.put("wasActive", wasActive(ctx));
            out.put("autostartOnBridgeStart", wasActive(ctx));
            out.put("port", PORT);
            out.put("listenAddress", running ? listenAddress : "");
            out.put("authorizedKeys", authorizedKeyCount(ctx));
            out.put("hostKeyFingerprint", hostKeyFingerprint(ctx));
            out.put("passwordLogin", false);
            out.put("scope", "Tailscale (100.x) + localhost saja");
            out.put("lastError", lastError);
            out.put("note", !termux
                    ? "Aktifkan Termux dulu di panel Terminal."
                    : running
                    ? "SSH jalan. Login: ssh -p " + PORT + " <user>@"
                            + listenAddress + " (kunci saja, password mati)."
                    : "SSH mati. Tap Aktifkan SSH; openssh diinstall "
                            + "otomatis bila belum ada.");
        } catch (Exception ignored) {}
        return out;
    }

    /** Alamat Tailscale (100.x) perangkat, atau null bila Tailscale mati. */
    static String tailscaleAddress(AndroidControlBridge bridge) {
        List<String> hosts = bridge.hostAddresses();
        for (String host : hosts) {
            if (host.startsWith("100.")) return host;
        }
        return null;
    }

    /** Pangkas sshd.log ke ekor kecil; aman saat sshd append (O_APPEND). */
    static void trimSshLog(Context ctx) {
        try {
            java.io.File log = new java.io.File(sshDir(ctx), "sshd.log");
            if (!log.isFile() || log.length() <= SSH_LOG_MAX_BYTES) return;
            byte[] tail;
            try (java.io.RandomAccessFile raf =
                         new java.io.RandomAccessFile(log, "r")) {
                long start = Math.max(0, raf.length() - SSH_LOG_KEEP_BYTES);
                raf.seek(start);
                tail = new byte[(int) (raf.length() - start)];
                raf.readFully(tail);
            }
            try (java.io.FileOutputStream out =
                         new java.io.FileOutputStream(log, false)) {
                out.write(tail);
            }
        } catch (Exception ignored) {}
    }

    private static void startLogTrimmer(final Context ctx) {
        if (logTrimmerStarted) return;
        logTrimmerStarted = true;
        Thread t = new Thread(() -> {
            while (true) {
                try { Thread.sleep(60_000); } catch (Exception ignored) {}
                trimSshLog(ctx);
            }
        }, "muse-ssh-log-trimmer");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Nyalakan sshd di latar: install openssh bila perlu (pkg), buat
     * host key persisten bila belum ada, tulis config kunci-saja,
     * dengar hanya di IP Tailscale + localhost.
     */
    public static JSONObject startAsync(AndroidControlBridge bridge,
                                        BridgeAuditLogger audit) {
        Context ctx = bridge.context();
        JSONObject out = new JSONObject();
        try {
            if (!BridgeTermux.isInstalled(ctx)) {
                return out.put("ok", false).put("error",
                        "Termux belum aktif. Aktifkan Termux di panel "
                        + "Terminal dulu, baru SSH.");
            }
            trimSshLog(ctx);
            startLogTrimmer(ctx.getApplicationContext());
            if (BridgeTermux.daemonAlive()
                    && "ssh".equals(BridgeTermux.daemonLabel())) {
                rememberWasActive(ctx, true);
                return statusJson(ctx).put("alreadyRunning", true);
            }
            if (starting) {
                return out.put("ok", true).put("starting", true)
                        .put("note", "SSH sedang disiapkan…");
            }
            String tailscale = tailscaleAddress(bridge);
            if (tailscale == null) {
                return out.put("ok", false).put("error",
                        "Tailscale belum nyala (tidak ada alamat 100.x). "
                        + "SSH hanya dibuka lewat Tailscale, tidak di "
                        + "Wi-Fi/internet. Nyalakan Tailscale lalu coba lagi.");
            }
            if (authorizedKeyCount(ctx) == 0) {
                return out.put("ok", false).put("error",
                        "Belum ada kunci publik terdaftar. Tempel kunci "
                        + "publik agent/komputer di panel SSH dulu "
                        + "(login password dimatikan).");
            }
            starting = true;
            // Catat SEBELUM thread jalan: bila proses mati di tengah
            // persiapan/restart, bridge start berikutnya menyalakan lagi.
            rememberWasActive(ctx, true);
            lastError = "";
            listenAddress = tailscale;
            audit.log("ssh: menyalakan sshd port " + PORT
                    + " dengar " + tailscale + " + localhost, kunci saja");
            final String listen = tailscale;
            new Thread(() -> {
                try {
                    String setup = setupScript(listen);
                    JSONObject prep = BridgeTermux.runGuest(ctx, audit, setup, 600);
                    String output = prep.optString("output", "");
                    if (!output.contains("__SSH_READY__")) {
                        lastError = "persiapan SSH gagal: "
                                + tail(output, 400);
                        audit.log("ssh: " + lastError);
                        return;
                    }
                    BridgeTermux.startDaemon(ctx, "ssh",
                            "exec \"$PREFIX/bin/sshd\" -D -e "
                            + "-f \"$HOME/.ssh/sshd_config_muse\" "
                            + ">> \"$HOME/.ssh/sshd.log\" 2>&1");
                    Thread.sleep(1500);
                    if (BridgeTermux.daemonAlive()) {
                        audit.log("ssh: sshd jalan port " + PORT
                                + " dengar " + listen);
                    } else {
                        lastError = "sshd langsung mati; lihat "
                                + "~/.ssh/sshd.log di terminal Termux";
                        audit.log("ssh: " + lastError);
                    }
                } catch (Exception e) {
                    lastError = e.getClass().getSimpleName() + ": "
                            + e.getMessage();
                    audit.log("ssh: gagal nyala: " + lastError);
                } finally {
                    starting = false;
                }
            }, "muse-ssh-start").start();
            return out.put("ok", true).put("starting", true)
                    .put("port", PORT).put("listenAddress", tailscale)
                    .put("note", "SSH disiapkan di latar (install openssh "
                            + "bila perlu). Cek status sebentar lagi.");
        } catch (Exception e) {
            starting = false;
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) {}
            return out;
        }
    }

    /**
     * Autostart saat bridge start bila SSH sebelumnya aktif dan pengguna
     * tidak menekan Stop SSH. Tailscale sesudah restart HP sering telat
     * nyala, jadi coba beberapa kali berjeda; gagal akhir jujur di
     * status lastError, flag was_active tidak dihapus (start berikut
     * mencoba lagi).
     */
    public static void autostartIfWasActive(AndroidControlBridge bridge,
                                            BridgeAuditLogger audit) {
        Context ctx = bridge.context();
        if (!wasActive(ctx)) return;
        new Thread(() -> {
            long[] waitsMs = {0, 30_000, 60_000, 120_000};
            for (long wait : waitsMs) {
                if (wait > 0) {
                    try { Thread.sleep(wait); } catch (Exception ignored) {}
                }
                if (!bridge.isRunning() || !wasActive(ctx)) return;
                if (BridgeTermux.daemonAlive()
                        && "ssh".equals(BridgeTermux.daemonLabel())) return;
                JSONObject r = startAsync(bridge, audit);
                if (r.optBoolean("ok")) {
                    audit.log("ssh: autostart sesudah bridge start");
                    return;
                }
                lastError = "autostart SSH belum bisa: "
                        + r.optString("error", "gagal");
                audit.log("ssh: " + lastError);
            }
        }, "muse-ssh-autostart").start();
    }

    private static String setupScript(String listen) {
        return "set -e\n"
                + "mkdir -p \"$HOME/.ssh\" && chmod 700 \"$HOME/.ssh\"\n"
                + "if [ ! -x \"$PREFIX/bin/sshd\" ] && [ ! -x \"$PREFIX/sbin/sshd\" ]; then\n"
                + "  pkg install -y openssh\n"
                + "fi\n"
                + "SSHD=\"$PREFIX/bin/sshd\"; [ -x \"$SSHD\" ] || SSHD=\"$PREFIX/sbin/sshd\"\n"
                + "mkdir -p \"$PREFIX/var/empty\" \"$PREFIX/var/run\" 2>/dev/null || true\n"
                + "if [ ! -f \"$HOME/.ssh/ssh_host_ed25519_key\" ]; then\n"
                + "  ssh-keygen -t ed25519 -N '' -f \"$HOME/.ssh/ssh_host_ed25519_key\"\n"
                + "fi\n"
                + "chmod 600 \"$HOME/.ssh/ssh_host_ed25519_key\"\n"
                + "[ -f \"$HOME/.ssh/authorized_keys\" ] && chmod 600 \"$HOME/.ssh/authorized_keys\" || true\n"
                + "USER_NAME=$(whoami)\n"
                + "cat > \"$HOME/.ssh/sshd_config_muse\" <<EOF\n"
                + "Port " + PORT + "\n"
                + "ListenAddress " + listen + "\n"
                + "ListenAddress 127.0.0.1\n"
                + "HostKey /data/data/com.termux/files/home/.ssh/ssh_host_ed25519_key\n"
                + "AuthorizedKeysFile .ssh/authorized_keys\n"
                + "PasswordAuthentication no\n"
                + "ChallengeResponseAuthentication no\n"
                + "KbdInteractiveAuthentication no\n"
                + "PubkeyAuthentication yes\n"
                + "PermitRootLogin no\n"
                + "LogLevel ERROR\n"
                + "UsePAM no\n"
                + "StrictModes no\n"
                + "PidFile /data/data/com.termux/files/home/.ssh/sshd.pid\n"
                + "Subsystem sftp internal-sftp\n"
                + "AllowUsers $USER_NAME\n"
                + "EOF\n"
                + "ln -sf \"$SSHD\" \"$PREFIX/bin/sshd\" 2>/dev/null || true\n"
                + "\"$SSHD\" -t -f \"$HOME/.ssh/sshd_config_muse\"\n"
                + "echo __SSH_READY__ user=$USER_NAME\n";
    }

    /**
     * Matikan sshd. userStop=true hanya untuk STOP SSH eksplisit
     * (panel/endpoint): autostart dimatikan. STOP bridge memakai
     * userStop=false supaya SSH yang sebelumnya aktif hidup lagi
     * saat bridge start berikutnya (termasuk sesudah restart HP).
     */
    public static JSONObject stop(Context ctx, BridgeAuditLogger audit,
                                  boolean userStop) {
        JSONObject out = new JSONObject();
        try {
            boolean stopped = "ssh".equals(BridgeTermux.daemonLabel())
                    && BridgeTermux.stopDaemon();
            listenAddress = "";
            if (userStop && ctx != null) rememberWasActive(ctx, false);
            audit.log("ssh: STOP diminta (pengguna=" + userStop
                    + "), hasil=" + stopped);
            out.put("ok", true).put("stopped", stopped);
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) {}
        }
        return out;
    }

    /** Tambah kunci publik (validasi format, tanpa duplikat). */
    public static JSONObject addAuthorizedKey(Context ctx,
                                              BridgeAuditLogger audit,
                                              String publicKey) {
        JSONObject out = new JSONObject();
        try {
            String key = publicKey == null ? "" : publicKey.trim()
                    .replace('\n', ' ').replace('\r', ' ');
            String[] parts = key.split("\\s+");
            boolean typeOk = parts.length >= 2
                    && (parts[0].equals("ssh-ed25519")
                    || parts[0].equals("ssh-rsa")
                    || parts[0].startsWith("ecdsa-sha2-")
                    || parts[0].equals("sk-ssh-ed25519@openssh.com"));
            boolean blobOk = false;
            if (typeOk) {
                try {
                    byte[] blob = android.util.Base64.decode(parts[1],
                            android.util.Base64.DEFAULT);
                    blobOk = blob.length >= 32;
                } catch (Exception ignored) {}
            }
            if (!typeOk || !blobOk) {
                return out.put("ok", false).put("error",
                        "format kunci publik tidak dikenal. Tempel satu "
                        + "baris ssh-ed25519/ssh-rsa/ecdsa dari file .pub");
            }
            if (!BridgeTermux.isInstalled(ctx)) {
                return out.put("ok", false).put("error",
                        "Termux belum aktif; kunci disimpan di home Termux.");
            }
            File dir = sshDir(ctx);
            dir.mkdirs();
            dir.setReadable(true, true);
            dir.setWritable(true, true);
            dir.setExecutable(true, true);
            File file = authorizedKeys(ctx);
            String existing = file.isFile()
                    ? new String(Files.readAllBytes(file.toPath()),
                            StandardCharsets.UTF_8) : "";
            String normalized = parts[0] + " " + parts[1]
                    + (parts.length > 2 ? " " + parts[2] : " muse-agent");
            for (String line : existing.split("\n")) {
                String[] p = line.trim().split("\\s+");
                if (p.length >= 2 && p[0].equals(parts[0])
                        && p[1].equals(parts[1])) {
                    return out.put("ok", true).put("duplicate", true)
                            .put("authorizedKeys", authorizedKeyCount(ctx))
                            .put("note", "kunci sudah terdaftar");
                }
            }
            String updated = existing
                    + (existing.isEmpty() || existing.endsWith("\n") ? "" : "\n")
                    + normalized + "\n";
            Files.write(file.toPath(), updated.getBytes(StandardCharsets.UTF_8));
            file.setReadable(true, true);
            file.setWritable(true, true);
            audit.log("ssh: kunci publik ditambah (" + parts[0] + "), total "
                    + authorizedKeyCount(ctx));
            return out.put("ok", true).put("duplicate", false)
                    .put("authorizedKeys", authorizedKeyCount(ctx));
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) {}
            return out;
        }
    }

    /** Instruksi SSH siap salin, tanpa kunci rahasia apa pun. */
    public static String instructions(AndroidControlBridge bridge) {
        String tailscale = tailscaleAddress(bridge);
        String host = tailscale == null ? "<IP-Tailscale-HP>" : tailscale;
        JSONObject status = statusJson(bridge.context());
        StringBuilder sb = new StringBuilder();
        sb.append("SSH ke Termux Muse Manager (HP saya)\n\n");
        sb.append("Host: ").append(host).append(" (Tailscale saja)\n");
        sb.append("Port: ").append(PORT).append('\n');
        sb.append("Login: kunci publik saja, password dimatikan.\n");
        String fp = status.optString("hostKeyFingerprint", "");
        if (!fp.isEmpty()) {
            sb.append("Fingerprint host key: ").append(fp).append('\n');
        }
        sb.append("\nCara:\n");
        sb.append("1. Buat kunci: ssh-keygen -t ed25519\n");
        sb.append("2. Kirim isi file .pub ke saya buat ditempel di panel ")
          .append("SSH Muse Manager (atau agent paired kirim via ")
          .append("POST /v1/ssh/authorized-key).\n");
        sb.append("3. Saya tap Aktifkan SSH, lalu kamu masuk:\n");
        sb.append("   ssh -p ").append(PORT).append(" <user-termux>@")
          .append(host).append('\n');
        sb.append("User Termux terlihat dari perintah whoami di terminal ")
          .append("Termux panel / status SSH.\n");
        sb.append("Jangan kirim private key ke siapa pun.");
        return sb.toString();
    }

    private static String tail(String s, int max) {
        if (s == null) return "";
        String one = s.trim().replace('\n', ' ');
        return one.length() <= max ? one
                : "…" + one.substring(one.length() - max);
    }
}
