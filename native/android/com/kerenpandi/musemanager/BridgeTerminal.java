package com.kerenpandi.musemanager;

import android.content.Context;
import java.util.Locale;
import java.util.regex.Pattern;
import org.json.JSONObject;

/**
 * Terminal serba guna Ruang Kerja: perintah jalan di daemon service daemon ADB
 * (shell uid 2000), bukan root Termux dan bukan proses aplikasi.
 *
 * Pengaman: perintah destruktif TIDAK jalan diam-diam. Dari bridge wajib
 * flag confirmDestructive (artinya pengguna sudah konfirmasi eksplisit di
 * chat); dari panel wajib dialog konfirmasi. daemon service memeriksa ulang
 * dengan classifier yang sama (defense in depth). Proses sistem tidak
 * boleh disentuh.
 */
public final class BridgeTerminal {
    public static final int DEFAULT_TIMEOUT_SEC = 30;
    public static final int MAX_TIMEOUT_SEC = 120;
    public static final int MAX_OUTPUT_BYTES = 64 * 1024;

    private BridgeTerminal() {}

    private static final Pattern[] DESTRUCTIVE = {
        // rm rekursif paksa ke akar / folder sistem / seluruh penyimpanan
        Pattern.compile("(?i)(^|[;&|]\\s*)rm\\s+(-[a-z]*r[a-z]*f|-[a-z]*f[a-z]*r|--recursive[^;&|]*--force|--force[^;&|]*--recursive)\\s+(/|/\\*|/system\\b|/data\\b|/sdcard/?\\s*$|/storage\\b|~/?\\s*$)"),
        Pattern.compile("(?i)\\bmkfs(\\.|\\s)"),
        Pattern.compile("(?i)\\bdd\\b[^;&|]*\\bof=/dev/"),
        Pattern.compile("(?i)(^|[;&|]\\s*)(reboot|shutdown|poweroff|halt)(\\s|$)"),
        Pattern.compile("(?i)\\bpm\\s+(clear|uninstall|install|install-multiple|install-existing)\\b"),
        Pattern.compile("(?i)\\bcmd\\s+package\\s+(clear|uninstall|install|install-multiple|install-existing)\\b"),
        Pattern.compile("(?i)\\bsettings\\s+put\\s+global\\b"),
        Pattern.compile("(?i)\\bsvc\\s+(data|wifi)\\s+(disable|off)\\b"),
        Pattern.compile("(?i)\\b(wipe|format)\\s+(/|/data|/system|/cache|userdata|cache|system)\\b"),
        Pattern.compile("(?i)\\bsetenforce\\s+0\\b"),
        Pattern.compile("(?i)\\bfastboot\\b"),
        // Sentuh proses sistem: dilarang, bukan sekadar konfirmasi.
        Pattern.compile("(?i)\\b(kill|killall|pkill)\\b[^;&|]*(system_server|systemui|surfaceflinger|zygote|servicemanager|hwservicemanager|vold|netd|installd)"),
        Pattern.compile("(?i)\\bkill\\s+(-9\\s+)?1(\\s|$)"),
    };

    private static final String[] REASONS = {
        "hapus rekursif paksa ke folder sistem/akar",
        "format filesystem (mkfs)",
        "tulis mentah ke block device (dd)",
        "matikan/restart perangkat",
        "hapus data / copot / install mentah aplikasi (pm clear/uninstall/install) — install APK lewat workspace_install_apk yang memeriksa tanda tangan",
        "hapus data / copot / install mentah aplikasi (cmd package)",
        "ubah pengaturan global sistem",
        "matikan data/wifi",
        "wipe/format partisi",
        "matikan SELinux (setenforce 0)",
        "perintah fastboot",
        "sentuh proses sistem",
        "bunuh proses init (pid 1)",
    };

    /** Alasan destruktif, atau null bila perintah biasa. */
    public static String destructiveReason(String command) {
        if (command == null) return null;
        String cmd = command.trim();
        for (int i = 0; i < DESTRUCTIVE.length; i++) {
            if (DESTRUCTIVE[i].matcher(cmd).find()) return REASONS[i];
        }
        return null;
    }

    public static int clampTimeout(int requested) {
        if (requested <= 0) return DEFAULT_TIMEOUT_SEC;
        return Math.min(requested, MAX_TIMEOUT_SEC);
    }

    /**
     * Jalankan lewat daemon service. confirmed = pengguna sudah konfirmasi
     * eksplisit (dialog panel / flag bridge sesudah konfirmasi chat).
     */
    public static JSONObject run(Context context, BridgeAuditLogger audit,
                                 String command, boolean confirmed, int timeoutSec) {
        return run(context, audit, command, confirmed, timeoutSec, "daemon");
    }

    /** shell: "daemon" (shell uid 2000) atau "termux" (bash PRoot). */
    public static JSONObject run(Context context, BridgeAuditLogger audit,
                                 String command, boolean confirmed, int timeoutSec,
                                 String shell) {
        JSONObject out = new JSONObject();
        try {
            String cmd = command == null ? "" : command.trim();
            if (cmd.isEmpty()) {
                return out.put("ok", false).put("error", "perintah kosong");
            }
            if (cmd.length() > 4000) {
                return out.put("ok", false).put("error", "perintah terlalu panjang (maks 4000 karakter)");
            }
            String reason = destructiveReason(cmd);
            if (reason != null && !confirmed) {
                audit.log("terminal ditolak tanpa konfirmasi: " + reason);
                return out.put("ok", false)
                        .put("needsConfirmation", true)
                        .put("reason", reason)
                        .put("error", "perintah destruktif (" + reason
                                + ") butuh konfirmasi eksplisit pengguna");
            }
            boolean termux = "termux".equals(shell);
            audit.log("terminal jalan [" + (termux ? "termux" : "daemon") + "]"
                    + (reason != null ? " [destruktif terkonfirmasi: "
                    + reason + "]" : ""));
            if (termux) {
                if (!BridgeTermux.isInstalled(context)) {
                    return out.put("ok", false).put("shell", "termux").put("error",
                            "Termux terintegrasi belum aktif. POST "
                                    + "/v1/termux/install atau tap Aktifkan Termux "
                                    + "di panel Terminal (bootstrap resmi ±35 MB "
                                    + "di dalam Muse Manager). JANGAN install "
                                    + "aplikasi Termux terpisah.");
                }
                JSONObject guest = BridgeTermux.runGuest(
                        context, audit, cmd, clampTimeout(timeoutSec));
                audit.log("terminal termux selesai exit="
                        + guest.optInt("exitCode", -1)
                        + " durasi=" + guest.optLong("durationMs") + "ms"
                        + (guest.optBoolean("timedOut") ? " TIMEOUT" : ""));
                return guest;
            }
            String shellOut = DaemonHelper.get(context, audit)
                    .terminalViaService(cmd, confirmed, clampTimeout(timeoutSec));
            if (shellOut == null || shellOut.isEmpty()) {
                return out.put("ok", false).put("error",
                        "terminal belum bisa: daemon bawaan belum terikat "
                                + "sesudah ditunggu 40 detik ("
                                + DaemonHelper.get(context, audit).state()
                                + "). Pastikan Debugging nirkabel nyala, "
                                + "tap Mulai Kerja, pairing ADB sekali bila "
                                + "pop-up muncul.");
            }
            JSONObject parsed = new JSONObject(shellOut);
            audit.log("terminal selesai exit=" + parsed.optInt("exitCode", -1)
                    + " durasi=" + parsed.optLong("durationMs") + "ms"
                    + (parsed.optBoolean("timedOut") ? " TIMEOUT" : "")
                    + (parsed.optBoolean("truncated") ? " output-dipotong" : ""));
            return parsed;
        } catch (Exception e) {
            try {
                out.put("ok", false).put("error",
                        e.getClass().getSimpleName() + ": " + e.getMessage());
            } catch (Exception ignored) {}
            return out;
        }
    }

    public static JSONObject stop(Context context, BridgeAuditLogger audit) {
        JSONObject out = new JSONObject();
        try {
            boolean stopped = DaemonHelper.get(context, audit).terminalStopViaService()
                    | BridgeTermux.stopRunning();
            audit.log("terminal STOP proses diminta, hasil=" + stopped);
            out.put("ok", true).put("stopped", stopped);
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) {}
        }
        return out;
    }

    private static String truncate(String s, int max) {
        String oneLine = s.replace('\n', ' ').replace('\r', ' ');
        return oneLine.length() <= max ? oneLine : oneLine.substring(0, max) + "…";
    }

    static String lower(String s) { return s == null ? "" : s.toLowerCase(Locale.US); }
}
