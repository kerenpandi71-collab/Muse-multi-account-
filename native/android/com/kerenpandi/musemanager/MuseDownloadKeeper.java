package com.kerenpandi.musemanager;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.WebView;
import android.widget.Toast;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.ArrayDeque;

/**
 * Unduhan blob/data dari WebView profil.
 * State statis application-scope: pindah profil, tombol Back, atau keluar
 * aplikasi tidak lagi menutup stream dan menghapus file seperti sebelumnya
 * (onDestroy lama menutup + menghapus semua unduhan berjalan).
 * WebView yang sedang mengunduh dipertahankan (tidak di-destroy) sampai
 * unduhan selesai/gagal, supaya stream JS di halaman tetap hidup.
 * Catatan jujur: ini bukan foreground service (manifest APK tidak punya
 * service/izinnya), jadi kalau proses aplikasi dibunuh sistem/pengguna
 * (swipe dari recents), unduhan blob tidak bisa dilanjutkan dari tengah
 * karena sumbernya hanya ada di memori halaman; notifikasi gagal memberi
 * tombol Coba Lagi yang membuka profilnya lagi.
 */
final class MuseDownloadKeeper {
    private static final String CHANNEL = "muse_downloads_v2";
    private static Context appContext;
    private static final HashMap<String, OutputStream> streams = new HashMap<>();
    private static final HashMap<String, Uri> uris = new HashMap<>();
    private static final HashMap<String, Integer> notificationIds = new HashMap<>();
    private static final HashMap<String, Long> expectedBytes = new HashMap<>();
    private static final HashMap<String, Long> writtenBytes = new HashMap<>();
    private static final HashMap<String, String> names = new HashMap<>();
    private static final HashMap<String, Integer> profileIds = new HashMap<>();
    private static final HashMap<String, Integer> lastPercent = new HashMap<>();
    private static final Set<WebView> keptWebViews = new HashSet<>();
    private static final HashMap<String, WebView> webViewById = new HashMap<>();

    private MuseDownloadKeeper() { }

    interface UiListener { void onDownloadUi(String text, boolean active, boolean failed); }
    private static volatile UiListener uiListener;
    private static final ArrayDeque<String> stageHistory = new ArrayDeque<>();
    static void setUiListener(UiListener listener) { uiListener = listener; }
    static synchronized String stageLogText() {
        return stageHistory.isEmpty() ? "(belum ada log unduhan)" : String.join("\n", stageHistory);
    }
    static void ui(String text, boolean active, boolean failed) {
        UiListener listener = uiListener;
        if (listener != null) {
            new Handler(Looper.getMainLooper()).post(() -> {
                try { listener.onDownloadUi(text, active, failed); } catch (Exception ignored) { }
            });
        }
    }
    /** Dipanggil JS SEBELUM fetch: indikator langsung muncul, tidak menunggu. */
    static void begin(Context context, String fileName) {
        init(context);
        String name = fileName == null || fileName.trim().isEmpty() ? "file" : fileName;
        stage("terdeteksi " + name + ", mengambil data dari halaman");
        ui("⬇ Mengunduh " + name + " … mengambil data", true, false);
        toastMain("Unduhan dimulai · " + name);
        warnIfNotificationsOff();
    }
    static void warnIfNotificationsOff() {
        try {
            NotificationManager nm = (NotificationManager) appContext.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && !nm.areNotificationsEnabled()) {
                stage("notifikasi aplikasi MATI di Pengaturan, progres hanya tampil di bar aplikasi");
                toastMain("Notifikasi Muse Manager mati. Aktifkan di Pengaturan > Aplikasi agar progres tampil di notifikasi.");
            }
        } catch (Exception ignored) { }
    }

    /** Log tahap unduhan ke log aktivitas panel (sanitized, tanpa URL/token). */
    static void stage(String event) {
        synchronized (MuseDownloadKeeper.class) {
            String stamp = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                    .format(new java.util.Date());
            stageHistory.addLast(stamp + " unduhan: " + event);
            while (stageHistory.size() > 40) stageHistory.removeFirst();
        }
        try {
            if (appContext != null) new BridgeAuditLogger(appContext).log("unduhan: " + event);
        } catch (Exception ignored) { }
    }

    private static void toastMain(final String text) {
        try {
            new Handler(Looper.getMainLooper()).post(() -> {
                try { Toast.makeText(appContext, text, Toast.LENGTH_LONG).show(); }
                catch (Exception ignored) { }
            });
        } catch (Exception ignored) { }
    }

    static synchronized void init(Context context) {
        if (appContext == null) appContext = context.getApplicationContext();
    }

    static synchronized boolean hasActiveDownloads() {
        return !streams.isEmpty();
    }

    static synchronized boolean isKept(WebView web) {
        return keptWebViews.contains(web);
    }

    static synchronized String start(Context context, WebView web, int profileId,
                                     String fileName, String mimeType, long totalBytes) {
        init(context);
        try {
            String safeName = fileName == null || fileName.trim().isEmpty() ? "muse-download" : fileName;
            safeName = safeName.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
            if (safeName.isEmpty() || safeName.equals(".") || safeName.equals("..")) safeName = "muse-download";
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, safeName);
            values.put(MediaStore.Downloads.MIME_TYPE,
                    mimeType == null || mimeType.isEmpty() ? "application/octet-stream" : mimeType);
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            if (Build.VERSION.SDK_INT >= 29) values.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = appContext.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                stage("gagal membuat file " + safeName + " (MediaStore menolak)");
                toastMain("Unduhan gagal: tidak bisa membuat file di folder Download");
                return "";
            }
            OutputStream output = appContext.getContentResolver().openOutputStream(uri);
            if (output == null) {
                appContext.getContentResolver().delete(uri, null, null);
                stage("gagal membuka stream " + safeName);
                toastMain("Unduhan gagal: tidak bisa menulis ke folder Download");
                return "";
            }
            String id = java.util.UUID.randomUUID().toString();
            streams.put(id, output);
            uris.put(id, uri);
            names.put(id, safeName);
            profileIds.put(id, profileId);
            expectedBytes.put(id, Math.max(0L, totalBytes));
            writtenBytes.put(id, 0L);
            lastPercent.put(id, -1);
            notificationIds.put(id, (int) (System.currentTimeMillis() & 0x7fffffff));
            if (web != null) {
                keptWebViews.add(web);
                webViewById.put(id, web);
            }
            postProgress(id, 0, totalBytes <= 0);
            ui("⬇ Mengunduh " + safeName + " · 0%", true, false);
            stage("mulai " + safeName + " (" + Math.max(0L, totalBytes) + " byte, profil " + profileId + ")");
            return id;
        } catch (Exception error) {
            stage("gagal mulai " + fileName + ": " + error);
            toastMain("Unduhan gagal dimulai: " + error.getMessage());
            return "";
        }
    }

    static synchronized boolean write(String id, String chunk) {
        try {
            OutputStream output = streams.get(id);
            if (output == null) return false;
            if (chunk == null) return false;
            byte[] data = Base64.decode(chunk, Base64.DEFAULT);
            output.write(data);
            long written = writtenBytes.get(id) + data.length;
            writtenBytes.put(id, written);
            long expected = expectedBytes.get(id);
            int percent = expected > 0 ? (int) Math.min(99L, (written * 100L) / expected) : 0;
            if (percent != lastPercent.get(id)) {
                lastPercent.put(id, percent);
                postProgress(id, percent, expected <= 0);
                ui("⬇ Mengunduh " + names.get(id) + " · " + percent + "%", true, false);
            }
            return true;
        } catch (Exception error) {
            failLocked(id, "Gagal menulis file: " + error.getMessage());
            return false;
        }
    }

    static synchronized void finish(String id) {
        OutputStream output = streams.remove(id);
        Uri uri = uris.remove(id);
        Integer nid = notificationIds.remove(id);
        Long expected = expectedBytes.remove(id);
        Long written = writtenBytes.remove(id);
        String name = names.remove(id);
        Integer profileId = profileIds.remove(id);
        lastPercent.remove(id);
        releaseWebView(id);
        if (output == null && uri == null) return;
        try {
            if (output != null) output.close();
        } catch (Exception error) {
            deleteQuietly(uri);
            notifyFailed(nid, name, profileId, "Gagal menutup file: " + error.getMessage());
            return;
        }
        long exp = expected == null ? 0L : expected;
        long got = written == null ? 0L : written;
        if (exp > 0 && got != exp) {
            deleteQuietly(uri);
            stage("tidak utuh " + name + ": " + got + "/" + exp + " byte");
            notifyFailed(nid, name, profileId,
                    "File tidak utuh: diterima " + got + " dari " + exp + " byte");
            return;
        }
        try {
            if (uri != null && Build.VERSION.SDK_INT >= 29) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.Downloads.IS_PENDING, 0);
                int rows = appContext.getContentResolver().update(uri, done, null, null);
                if (rows <= 0) {
                    // Pending tidak ter-publish = file tidak kelihatan di Download.
                    stage("gagal publish " + name + " (update 0 baris)");
                    notifyFailed(nid, name, profileId, "File selesai tapi tidak bisa ditampilkan di folder Download");
                    return;
                }
            }
        } catch (Exception error) {
            stage("gagal publish " + name + ": " + error);
            notifyFailed(nid, name, profileId, "Gagal menampilkan file: " + error.getMessage());
            return;
        }
        stage("selesai " + name + " (" + got + " byte)");
        ui("✅ Unduhan selesai: " + name + " · folder Download", false, false);
        notifyDone(nid, name, got);
    }

    static synchronized void fail(String id, String reason) {
        failLocked(id, reason);
    }

    private static void failLocked(String id, String reason) {
        OutputStream output = streams.remove(id);
        if (output == null && !uris.containsKey(id)) return;
        Uri uri = uris.remove(id);
        Integer nid = notificationIds.remove(id);
        String name = names.remove(id);
        Integer profileId = profileIds.remove(id);
        expectedBytes.remove(id);
        writtenBytes.remove(id);
        lastPercent.remove(id);
        releaseWebView(id);
        try { if (output != null) output.close(); } catch (Exception ignored) { }
        deleteQuietly(uri);
        stage("gagal " + name + ": " + reason);
        ui("❌ Unduhan gagal: " + name + " · " + reason, false, true);
        notifyFailed(nid, name, profileId,
                reason == null || reason.isEmpty() ? "Unduhan terputus" : reason);
    }

    private static void releaseWebView(String id) {
        WebView web = webViewById.remove(id);
        if (web != null && !webViewById.containsValue(web)) keptWebViews.remove(web);
    }

    private static void deleteQuietly(Uri uri) {
        try {
            if (uri != null && appContext != null) appContext.getContentResolver().delete(uri, null, null);
        } catch (Exception ignored) { }
    }

    private static Notification.Builder builder(String title, String text, boolean ongoing) {
        NotificationManager nm = (NotificationManager) appContext.getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL, "Unduhan Muse AI", NotificationManager.IMPORTANCE_DEFAULT));
            return new Notification.Builder(appContext, CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle(title).setContentText(text)
                    .setOngoing(ongoing).setOnlyAlertOnce(true);
        }
        return new Notification.Builder(appContext)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title).setContentText(text)
                .setOngoing(ongoing).setOnlyAlertOnce(true);
    }

    private static void postProgress(String id, int percent, boolean indeterminate) {
        Integer nid = notificationIds.get(id);
        if (nid == null || appContext == null) return;
        try {
            NotificationManager nm = (NotificationManager) appContext.getSystemService(Context.NOTIFICATION_SERVICE);
            Notification.Builder n = builder(names.get(id),
                    indeterminate ? "Mengunduh…" : percent + "% · jangan hapus aplikasi dari recents", true);
            n.setProgress(100, percent, indeterminate);
            nm.notify(nid, n.build());
        } catch (Exception ignored) { }
    }

    /** Notifikasi untuk downloader HTTP sendiri (MuseHttpDownloader). */
    static void notifyExternalProgress(int nid, String name, int percent,
                                       boolean indeterminate, String text) {
        if (appContext == null) return;
        try {
            NotificationManager nm = (NotificationManager) appContext.getSystemService(Context.NOTIFICATION_SERVICE);
            Notification.Builder n = builder(name == null ? "Mengunduh" : name, text, true);
            n.setProgress(100, percent, indeterminate);
            nm.notify(nid, n.build());
        } catch (Exception ignored) { }
    }

    static void notifyExternalDone(int nid, String name, long bytes) {
        notifyDone(nid, name, bytes);
    }

    static void notifyExternalFailed(int nid, String name, int profileId, String reason) {
        notifyFailed(nid, name, profileId, reason);
    }

    private static void notifyDone(Integer nid, String name, long bytes) {
        if (appContext == null) return;
        try {
            NotificationManager nm = (NotificationManager) appContext.getSystemService(Context.NOTIFICATION_SERVICE);
            Notification.Builder n = builder("Unduhan selesai",
                    (name == null ? "File" : name) + " · " + bytes + " byte · folder Download", false);
            n.setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setProgress(0, 0, false).setAutoCancel(true);
            nm.notify(nid == null ? 7319 : nid, n.build());
            toastMain("Unduhan selesai · folder Download");
        } catch (Exception ignored) { }
    }

    private static void notifyFailed(Integer nid, String name, Integer profileId, String reason) {
        if (appContext == null) return;
        try {
            NotificationManager nm = (NotificationManager) appContext.getSystemService(Context.NOTIFICATION_SERVICE);
            Notification.Builder n = builder("Unduhan gagal",
                    (name == null ? "File" : name) + " · " + reason, false);
            n.setSmallIcon(android.R.drawable.stat_notify_error)
                    .setProgress(0, 0, false).setAutoCancel(true)
                    .setStyle(new Notification.BigTextStyle().bigText(
                            (name == null ? "File" : name) + "\n" + reason
                                    + "\nTap Coba Lagi untuk membuka profilnya, lalu tap unduh lagi di chat."));
            Intent retry = new Intent(appContext, MuseWebActivity.class);
            retry.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (profileId != null) retry.putExtra(MuseWebActivity.EXTRA_PROFILE_ID, profileId);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
            PendingIntent pending = PendingIntent.getActivity(appContext, 7320, retry, flags);
            n.setContentIntent(pending);
            n.addAction(new Notification.Action.Builder(
                    android.R.drawable.ic_menu_rotate, "Coba Lagi", pending).build());
            nm.notify(nid == null ? 7321 : nid, n.build());
            toastMain("Unduhan gagal: " + reason);
        } catch (Exception ignored) { }
    }
}
