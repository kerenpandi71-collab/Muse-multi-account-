package com.kerenpandi.musemanager;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.json.JSONObject;

/**
 * Update sendiri lewat bridge: Muse (klien terautentikasi) mengunggah APK,
 * aplikasi memverifikasi SHA-256 + paket + sertifikat + versionCode, lalu
 * pengguna tap Update sekali dan PackageInstaller memasang menimpa dengan
 * konfirmasi sistem. Data/profil tidak disentuh; APK paket/sertifikat beda
 * selalu ditolak. Tidak ada install diam-diam tanpa tap pengguna.
 */
public final class BridgeUpdateManager {
    static final long MAX_APK_BYTES = 128L * 1024 * 1024;
    private static final String PREFS = "bridge_update";
    private static final String FILE_NAME = "bridge-update.apk";

    private static long verifiedStamp = -1;
    private static JSONObject verifiedInfo;

    private BridgeUpdateManager() {}

    static File pendingFile(Context context) {
        return new File(context.getCacheDir(), FILE_NAME);
    }

    /** Terima aliran APK dari klien terautentikasi, verifikasi, simpan sebagai update pending. */
    public static JSONObject receive(Context context, InputStream in, long contentLength,
                                     String expectedSha256, BridgeAuditLogger audit) {
        JSONObject out = new JSONObject();
        File part = new File(context.getCacheDir(), FILE_NAME + ".part");
        try {
            if (contentLength <= 0 || contentLength > MAX_APK_BYTES) {
                return fail(out, "ukuran APK tidak valid: " + contentLength);
            }
            String expected = expectedSha256 == null ? ""
                    : expectedSha256.trim().toLowerCase(Locale.US);
            if (!expected.matches("[0-9a-f]{64}")) {
                return fail(out, "header X-Update-Sha256 wajib 64 hex");
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long written = 0;
            byte[] buffer = new byte[64 * 1024];
            try (OutputStream fileOut = new FileOutputStream(part)) {
                while (written < contentLength) {
                    int want = (int) Math.min(buffer.length, contentLength - written);
                    int read = in.read(buffer, 0, want);
                    if (read < 0) break;
                    fileOut.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    written += read;
                }
                fileOut.flush();
            }
            if (written != contentLength) {
                part.delete();
                return fail(out, "unggahan terputus di " + written + "/" + contentLength + " byte");
            }
            String actualSha = hex(digest.digest());
            if (!actualSha.equals(expected)) {
                part.delete();
                audit.log("update ditolak: SHA-256 tidak cocok");
                return fail(out, "SHA-256 tidak cocok dengan yang dikirim klien");
            }
            JSONObject info = verify(context, part);
            if (!info.optBoolean("ok")) {
                part.delete();
                audit.log("update ditolak: " + info.optString("error"));
                return info;
            }
            File pending = pendingFile(context);
            if (pending.exists()) pending.delete();
            if (!part.renameTo(pending)) {
                part.delete();
                return fail(out, "gagal menyimpan APK update di cache");
            }
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            prefs.edit()
                    .putString("sha256", actualSha)
                    .putLong("size", written)
                    .putLong("versionCode", info.optLong("versionCode"))
                    .putString("versionName", info.optString("versionName"))
                    .putLong("receivedAt", System.currentTimeMillis())
                    .apply();
            verifiedStamp = -1;
            audit.log("update diterima dan terverifikasi: versi "
                    + info.optString("versionName") + " (" + info.optLong("versionCode")
                    + ") " + written + " byte, menunggu tap Update pengguna");
            out.put("ok", true);
            out.put("updateAvailable", true);
            out.put("versionName", info.optString("versionName"));
            out.put("versionCode", info.optLong("versionCode"));
            out.put("size", written);
            out.put("sha256", actualSha);
            out.put("note", "Panel menampilkan Update tersedia; pengguna tap Update sekali.");
            return out;
        } catch (Exception e) {
            try { part.delete(); } catch (Exception ignored) {}
            return fail(out, "terima update gagal: " + e.getMessage());
        }
    }

    /** Verifikasi paket sama, sertifikat sama dengan terinstall, versionCode tidak turun. */
    static JSONObject verify(Context context, File apk) {
        JSONObject out = new JSONObject();
        try {
            PackageManager pm = context.getPackageManager();
            int flags = Build.VERSION.SDK_INT >= 28
                    ? PackageManager.GET_SIGNING_CERTIFICATES
                    : PackageManager.GET_SIGNATURES;
            PackageInfo archive = pm.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
            if (archive == null) return fail(out, "file bukan APK yang bisa dibaca");
            if (!context.getPackageName().equals(archive.packageName)) {
                return fail(out, "paket beda ditolak: " + archive.packageName);
            }
            PackageInfo installed = pm.getPackageInfo(context.getPackageName(), flags);
            long archiveCode = versionCode(archive);
            long installedCode = versionCode(installed);
            if (archiveCode < installedCode) {
                return fail(out, "versionCode turun ditolak: " + archiveCode
                        + " < terinstall " + installedCode);
            }
            Set<String> archiveCerts = certDigests(archive);
            Set<String> installedCerts = certDigests(installed);
            if (archiveCerts.isEmpty() || !archiveCerts.equals(installedCerts)) {
                return fail(out, "sertifikat beda dari aplikasi terinstall, ditolak");
            }
            out.put("ok", true);
            out.put("package", archive.packageName);
            out.put("versionCode", archiveCode);
            out.put("versionName", archive.versionName == null ? "" : archive.versionName);
            return out;
        } catch (Exception e) {
            return fail(out, "verifikasi APK gagal: " + e.getMessage());
        }
    }

    /** Info update pending untuk panel/status; diverifikasi ulang bila file berubah. */
    public static JSONObject pendingInfo(Context context) {
        JSONObject out = new JSONObject();
        try {
            File pending = pendingFile(context);
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String sha = prefs.getString("sha256", "");
            if (!pending.isFile() || sha == null || sha.isEmpty()) {
                out.put("available", false);
                return out;
            }
            long stamp = pending.lastModified() * 31 + pending.length();
            if (stamp == verifiedStamp && verifiedInfo != null) return verifiedInfo;
            String actualSha = sha256Of(pending);
            JSONObject info = actualSha.equals(sha) ? verify(context, pending)
                    : fail(new JSONObject(), "SHA-256 file pending berubah");
            if (!info.optBoolean("ok")) {
                out.put("available", false);
                out.put("error", info.optString("error"));
                return out;
            }
            out.put("available", true);
            out.put("versionName", prefs.getString("versionName", info.optString("versionName")));
            out.put("versionCode", info.optLong("versionCode"));
            out.put("size", pending.length());
            out.put("sha256", sha);
            out.put("receivedAt", prefs.getLong("receivedAt", 0));
            verifiedStamp = stamp;
            verifiedInfo = out;
            return out;
        } catch (Exception e) {
            try {
                out.put("available", false);
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {}
            return out;
        }
    }

    /** Dipanggil hanya dari tap pengguna di panel. Install menimpa, data tetap. */
    public static void install(Activity activity, BridgeAuditLogger audit) {
        Context context = activity.getApplicationContext();
        JSONObject info = pendingInfo(context);
        if (!info.optBoolean("available")) {
            Toast.makeText(activity, "Tidak ada update yang terverifikasi",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (Build.VERSION.SDK_INT >= 26
                && !context.getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(activity,
                    "Izinkan Muse Manager menginstall aplikasi, lalu tap Update lagi",
                    Toast.LENGTH_LONG).show();
            Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + context.getPackageName()));
            settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(settings);
            audit.log("update: menunggu izin install unknown apps dari pengguna");
            return;
        }
        File pending = pendingFile(context);
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        PackageInstaller.Session session = null;
        try {
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(context.getPackageName());
            if (Build.VERSION.SDK_INT >= 31) {
                params.setRequireUserAction(
                        PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
            }
            int sessionId = installer.createSession(params);
            session = installer.openSession(sessionId);
            try (OutputStream sessionOut = session.openWrite("update", 0, pending.length());
                 InputStream fileIn = new FileInputStream(pending)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = fileIn.read(buffer)) > 0) sessionOut.write(buffer, 0, read);
                session.fsync(sessionOut);
            }
            Intent statusIntent = new Intent(context, BridgeUpdateReceiver.class);
            statusIntent.setAction(BridgeUpdateReceiver.ACTION);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            PendingIntent pendingIntent =
                    PendingIntent.getBroadcast(context, sessionId, statusIntent, flags);
            audit.log("update: pengguna tap Update, PackageInstaller commit sesi " + sessionId);
            session.commit(pendingIntent.getIntentSender());
            Toast.makeText(activity, "Menginstall update, ikuti konfirmasi sistem",
                    Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            if (session != null) {
                try { session.abandon(); } catch (Exception ignored) {}
            }
            audit.log("update install gagal dimulai: " + e.getMessage());
            Toast.makeText(activity, "Update gagal dimulai: " + e.getMessage(),
                    Toast.LENGTH_LONG).show();
        } finally {
            if (session != null) {
                try { session.close(); } catch (Exception ignored) {}
            }
        }
    }

    static void clearPending(Context context) {
        try { pendingFile(context).delete(); } catch (Exception ignored) {}
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply();
        verifiedStamp = -1;
        verifiedInfo = null;
    }

    private static long versionCode(PackageInfo info) {
        return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
    }

    private static Set<String> certDigests(PackageInfo info) throws Exception {
        Set<String> digests = new HashSet<>();
        Signature[] signatures = null;
        if (Build.VERSION.SDK_INT >= 28) {
            SigningInfo signing = info.signingInfo;
            if (signing != null) {
                signatures = signing.hasMultipleSigners()
                        ? signing.getApkContentsSigners()
                        : signing.getSigningCertificateHistory();
            }
        }
        if (signatures == null) signatures = info.signatures;
        if (signatures == null) return digests;
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (Signature signature : signatures) {
            digests.add(hex(digest.digest(signature.toByteArray())));
        }
        return digests;
    }

    private static String sha256Of(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) digest.update(buffer, 0, read);
        }
        return hex(digest.digest());
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format(Locale.US, "%02x", b));
        return out.toString();
    }

    private static JSONObject fail(JSONObject out, String message) {
        try {
            out.put("ok", false);
            out.put("error", message);
        } catch (Exception ignored) {}
        return out;
    }
}
