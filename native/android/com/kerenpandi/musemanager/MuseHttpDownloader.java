package com.kerenpandi.musemanager;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.webkit.CookieManager;
import android.webkit.MimeTypeMap;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/**
 * Downloader HTTP sendiri untuk file muse.ai / URL bertanda tangan.
 *
 * Akar kegagalan sebelumnya: DownloadManager sistem mengunduh
 * Alpine-VM-v0.bin selama ~6 menit lalu ERROR_HTTP_DATA_ERROR, tanpa
 * resume yang bisa diandalkan untuk URL bertanda tangan, dan nama file
 * terpotong jadi .bin. Downloader ini:
 *  - memakai cookie sesi profil WebView yang benar per host redirect,
 *  - User-Agent/Referer/Accept sama seperti halaman,
 *  - follow redirect manual (cookie tidak bocor ke host lain),
 *  - Range resume dari file .part + retry otomatis saat terputus,
 *  - nama file utuh dari Content-Disposition/URL, ekstensi diperbaiki
 *    dari MIME (APK tidak lagi jadi .bin),
 *  - verifikasi ukuran, lalu publish MediaStore folder Download,
 *  - log tahap sanitized (tanpa URL/token) ke panel + bar + notifikasi.
 * URL bertanda tangan yang kedaluwarsa (401/403) dilaporkan jujur:
 * pengguna tap unduh lagi di chat untuk URL segar; file .part dipertahankan
 * per profil+nama, jadi unduhan segar dengan nama sama melanjutkan resume.
 */
final class MuseHttpDownloader {
    private static final ExecutorService POOL = Executors.newFixedThreadPool(2);
    private static final int MAX_ATTEMPTS = 10;
    private static final int MAX_REDIRECTS = 10;

    private MuseHttpDownloader() { }

    static void start(Context context, final int profileId, final String url,
                      final String userAgent, final String referer,
                      final String contentDisposition, final String mimeType,
                      final CookieManager profileCookies) {
        final Context app = context.getApplicationContext();
        MuseDownloadKeeper.init(app);
        POOL.execute(() -> run(app, profileId, url, userAgent, referer,
                contentDisposition, mimeType, profileCookies));
    }

    private static void run(Context app, int profileId, String url, String userAgent,
                            String referer, String contentDisposition, String mimeType,
                            CookieManager profileCookies) {
        String fileName = initialName(url, contentDisposition, mimeType);
        File dir = new File(app.getFilesDir(), "muse-downloads");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        String key = sha256(profileId + "|" + fileName.toLowerCase(Locale.US));
        File part = new File(dir, key + ".part");
        File meta = new File(dir, key + ".json");
        long total = -1;
        String etag = null;
        String lastModified = null;
        try {
            if (meta.exists()) {
                JSONObject saved = new JSONObject(new String(
                        readAll(meta), StandardCharsets.UTF_8));
                total = saved.optLong("total", -1);
                etag = saved.optString("etag", null);
                lastModified = saved.optString("lastModified", null);
                String savedName = saved.optString("fileName", "");
                if (!savedName.isEmpty()) fileName = savedName;
            }
        } catch (Exception ignored) { }

        long have = part.exists() ? part.length() : 0;
        MuseDownloadKeeper.stage("http mulai " + fileName + " (profil " + profileId
                + (have > 0 ? ", lanjut dari " + have + " byte" : "") + ")");
        MuseDownloadKeeper.ui("⬇ Mengunduh " + fileName + " …", true, false);
        MuseDownloadKeeper.warnIfNotificationsOff();
        int nid = 7400 + (Math.abs(key.hashCode()) % 400);

        String lastError = "koneksi terputus";
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                Result result = attemptOnce(app, profileId, url, userAgent, referer,
                        mimeType, profileCookies, part, fileName, total, etag,
                        lastModified, nid);
                fileName = result.fileName;
                total = result.total;
                etag = result.etag;
                lastModified = result.lastModified;
                saveMeta(meta, fileName, total, etag, lastModified);
                if (result.complete) {
                    publish(app, part, meta, fileName, mimeType, total, nid, profileId);
                    return;
                }
                lastError = result.error == null ? "data terputus" : result.error;
            } catch (ExpiredException expired) {
                // Signed URL kedaluwarsa: retry URL lama tidak ada gunanya.
                saveMeta(meta, fileName, total, etag, lastModified);
                String reason = "tautan unduhan kedaluwarsa (server menolak "
                        + expired.code + "). Tap unduh lagi di chat untuk tautan segar"
                        + " — progres " + (part.exists() ? part.length() : 0)
                        + " byte dipertahankan dan akan dilanjutkan.";
                MuseDownloadKeeper.stage("http kedaluwarsa " + fileName + ": kode " + expired.code);
                MuseDownloadKeeper.ui("❌ Unduhan gagal: " + fileName + " · tautan kedaluwarsa", false, true);
                MuseDownloadKeeper.notifyExternalFailed(nid, fileName, profileId, reason);
                return;
            } catch (Exception error) {
                lastError = friendly(error);
            }
            have = part.exists() ? part.length() : 0;
            if (attempt < MAX_ATTEMPTS) {
                long waitSeconds = Math.min(30L, 2L << Math.min(attempt - 1, 4));
                MuseDownloadKeeper.stage("http terputus " + fileName + " di " + have
                        + " byte (" + lastError + "), coba lagi " + (attempt + 1)
                        + "/" + MAX_ATTEMPTS + " dalam " + waitSeconds + " detik");
                MuseDownloadKeeper.ui("⬇ Mengunduh " + fileName + " · terputus di "
                        + human(have) + ", melanjutkan…", true, false);
                MuseDownloadKeeper.notifyExternalProgress(nid, fileName,
                        total > 0 ? (int) Math.min(99, have * 100 / total) : 0,
                        total <= 0, "Terputus, melanjutkan dari " + human(have));
                try { Thread.sleep(waitSeconds * 1000L); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        have = part.exists() ? part.length() : 0;
        saveMeta(meta, fileName, total, etag, lastModified);
        String reason = lastError + " sesudah " + MAX_ATTEMPTS + " percobaan. Progres "
                + have + " byte dipertahankan; tap unduh lagi di chat untuk melanjutkan.";
        MuseDownloadKeeper.stage("http gagal " + fileName + ": " + reason);
        MuseDownloadKeeper.ui("❌ Unduhan gagal: " + fileName + " · " + lastError, false, true);
        MuseDownloadKeeper.notifyExternalFailed(nid, fileName, profileId, reason);
    }

    private static final class ExpiredException extends Exception {
        final int code;
        ExpiredException(int code) { super("HTTP " + code); this.code = code; }
    }

    private static final class Result {
        boolean complete;
        String fileName;
        long total;
        String etag;
        String lastModified;
        String error;
    }

    private static Result attemptOnce(Context app, int profileId, String startUrl,
                                      String userAgent, String referer, String mimeType,
                                      CookieManager profileCookies, File part,
                                      String fileName, long knownTotal, String etag,
                                      String lastModified, int nid) throws Exception {
        Result result = new Result();
        result.fileName = fileName;
        result.total = knownTotal;
        result.etag = etag;
        result.lastModified = lastModified;
        String current = startUrl;
        for (int redirect = 0; redirect <= MAX_REDIRECTS; redirect++) {
            long have = part.exists() ? part.length() : 0;
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(30000);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("Accept", "*/*");
            conn.setRequestProperty("Accept-Encoding", "identity");
            if (userAgent != null && !userAgent.isEmpty()) {
                conn.setRequestProperty("User-Agent", userAgent);
            }
            if (referer != null && !referer.isEmpty()) {
                conn.setRequestProperty("Referer", referer);
            }
            String cookie = cookieFor(profileCookies, current);
            if (cookie != null && !cookie.isEmpty()) {
                conn.setRequestProperty("Cookie", cookie);
            }
            if (have > 0) {
                conn.setRequestProperty("Range", "bytes=" + have + "-");
                String validator = etag != null && !etag.isEmpty() ? etag : lastModified;
                if (validator != null && !validator.isEmpty()) {
                    conn.setRequestProperty("If-Range", validator);
                }
            }
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isEmpty()) {
                    result.error = "redirect tanpa tujuan";
                    return result;
                }
                current = new URL(new URL(current), location).toString();
                continue;
            }
            if (code == 401 || code == 403) {
                conn.disconnect();
                throw new ExpiredException(code);
            }
            if (code == 416 && have > 0) {
                conn.disconnect();
                if (knownTotal > 0 && have >= knownTotal) {
                    result.complete = true;
                    result.total = have;
                    return result;
                }
                // Range tidak valid lagi: mulai dari awal pada percobaan berikut.
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                result.error = "server menolak melanjutkan, mengulang dari awal";
                return result;
            }
            if (code != 200 && code != 206) {
                conn.disconnect();
                result.error = "server menjawab kode " + code;
                return result;
            }
            // Nama file final dari Content-Disposition respons (utuh).
            String dispositionName = nameFromDisposition(
                    conn.getHeaderField("Content-Disposition"));
            if (dispositionName != null) result.fileName = dispositionName;
            result.fileName = fixExtension(result.fileName,
                    firstNonEmpty(conn.getContentType(), mimeType));
            String newEtag = conn.getHeaderField("ETag");
            if (newEtag != null) result.etag = newEtag;
            String newModified = conn.getHeaderField("Last-Modified");
            if (newModified != null) result.lastModified = newModified;

            boolean append = false;
            long total = knownTotal;
            if (code == 206) {
                long[] range = parseContentRange(conn.getHeaderField("Content-Range"));
                if (range != null && range[0] == have) {
                    append = have > 0;
                    if (range[2] > 0) total = range[2];
                } else {
                    conn.disconnect();
                    result.error = "server melanjutkan dari posisi yang salah";
                    return result;
                }
            } else {
                // 200: server mengirim dari awal (Range diabaikan/validator beda).
                have = 0;
                long length = conn.getContentLengthLong();
                if (length > 0) total = length;
            }
            if (total <= 0 && conn.getContentLengthLong() > 0) {
                total = have + conn.getContentLengthLong();
            }
            result.total = total;
            MuseDownloadKeeper.stage("http terhubung " + result.fileName
                    + (append ? ", resume di " + have + " byte" : ", dari awal")
                    + (total > 0 ? ", total " + total + " byte" : ", total tidak diketahui"));

            long written = have;
            int lastPercent = -1;
            long lastUiAt = 0;
            try (InputStream in = conn.getInputStream();
                 OutputStream out = new FileOutputStream(part, append)) {
                byte[] buffer = new byte[65536];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                    written += read;
                    long now = System.currentTimeMillis();
                    int percent = total > 0
                            ? (int) Math.min(99, written * 100 / total) : 0;
                    if ((percent != lastPercent || now - lastUiAt > 2000)
                            && now - lastUiAt > 400) {
                        lastPercent = percent;
                        lastUiAt = now;
                        String text = total > 0
                                ? "⬇ Mengunduh " + result.fileName + " · " + percent
                                        + "% (" + human(written) + "/" + human(total) + ")"
                                : "⬇ Mengunduh " + result.fileName + " · " + human(written);
                        MuseDownloadKeeper.ui(text, true, false);
                        MuseDownloadKeeper.notifyExternalProgress(nid, result.fileName,
                                percent, total <= 0,
                                total > 0 ? percent + "% · " + human(written)
                                        + "/" + human(total) : human(written));
                    }
                }
                out.flush();
            } finally {
                conn.disconnect();
            }
            if (total > 0 && written < total) {
                result.error = "data terputus di " + written + "/" + total + " byte";
                return result;
            }
            if (total > 0 && written > total) {
                result.error = "data melebihi ukuran yang dijanjikan server";
                return result;
            }
            result.total = written;
            result.complete = true;
            return result;
        }
        result.error = "terlalu banyak redirect";
        return result;
    }

    private static void publish(Context app, File part, File meta, String fileName,
                                String mimeType, long expected, int nid, int profileId) {
        try {
            long size = part.length();
            if (expected > 0 && size != expected) {
                throw new IllegalStateException(
                        "ukuran tidak utuh: " + size + "/" + expected + " byte");
            }
            String unique = uniqueMediaName(app, fileName);
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, unique);
            values.put(MediaStore.Downloads.MIME_TYPE,
                    mimeType == null || mimeType.isEmpty()
                            ? "application/octet-stream" : mimeType);
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            if (Build.VERSION.SDK_INT >= 29) values.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = app.getContentResolver()
                    .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new IllegalStateException("MediaStore menolak file");
            long copied = 0;
            try (InputStream in = new FileInputStream(part);
                 OutputStream out = app.getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new IllegalStateException("tidak bisa menulis ke Download");
                byte[] buffer = new byte[65536];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                    copied += read;
                }
                out.flush();
            }
            if (copied != size) {
                app.getContentResolver().delete(uri, null, null);
                throw new IllegalStateException("salinan tidak utuh: " + copied + "/" + size);
            }
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.Downloads.IS_PENDING, 0);
                int rows = app.getContentResolver().update(uri, done, null, null);
                if (rows <= 0) {
                    throw new IllegalStateException("file selesai tapi gagal ditampilkan");
                }
            }
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            //noinspection ResultOfMethodCallIgnored
            meta.delete();
            MuseDownloadKeeper.stage("http selesai " + unique + " (" + size + " byte)");
            MuseDownloadKeeper.ui("✅ Unduhan selesai: " + unique + " · folder Download",
                    false, false);
            MuseDownloadKeeper.notifyExternalDone(nid, unique, size);
        } catch (Exception error) {
            String reason = "gagal menyimpan file: " + error.getMessage()
                    + ". Data unduhan dipertahankan, tap unduh lagi untuk mencoba menyimpan.";
            MuseDownloadKeeper.stage("http gagal publish " + fileName + ": " + error);
            MuseDownloadKeeper.ui("❌ Unduhan gagal: " + fileName + " · " + reason, false, true);
            MuseDownloadKeeper.notifyExternalFailed(nid, fileName, profileId, reason);
        }
    }

    private static String uniqueMediaName(Context app, String fileName) {
        try {
            String[] projection = {MediaStore.Downloads.DISPLAY_NAME};
            String selection = MediaStore.Downloads.DISPLAY_NAME + "=?";
            int dot = fileName.lastIndexOf('.');
            String stem = dot > 0 ? fileName.substring(0, dot) : fileName;
            String ext = dot > 0 ? fileName.substring(dot) : "";
            for (int i = 0; i < 1000; i++) {
                String candidate = i == 0 ? fileName : stem + " (" + i + ")" + ext;
                try (Cursor cursor = app.getContentResolver().query(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection,
                        selection, new String[]{candidate}, null)) {
                    if (cursor == null || !cursor.moveToFirst()) return candidate;
                }
            }
        } catch (Exception ignored) { }
        return fileName;
    }

    static String initialName(String url, String contentDisposition, String mimeType) {
        String name = nameFromDisposition(contentDisposition);
        if (name == null && url != null) {
            try {
                String path = new URL(url).getPath();
                if (path != null && !path.isEmpty() && !path.endsWith("/")) {
                    String last = path.substring(path.lastIndexOf('/') + 1);
                    name = URLDecoder.decode(last, "UTF-8");
                }
            } catch (Exception ignored) { }
        }
        if (name == null || name.trim().isEmpty()) name = "muse-download";
        return fixExtension(sanitize(name), mimeType);
    }

    static String nameFromDisposition(String disposition) {
        if (disposition == null) return null;
        try {
            String lower = disposition.toLowerCase(Locale.US);
            int star = lower.indexOf("filename*=");
            if (star >= 0) {
                String value = disposition.substring(star + 10).trim();
                int semi = value.indexOf(';');
                if (semi >= 0) value = value.substring(0, semi).trim();
                // RFC 5987: charset'lang'percent-encoded
                int firstQuote = value.indexOf('\'');
                int secondQuote = firstQuote >= 0 ? value.indexOf('\'', firstQuote + 1) : -1;
                if (secondQuote >= 0) value = value.substring(secondQuote + 1);
                value = value.replaceAll("^\"|\"$", "");
                return sanitize(URLDecoder.decode(value, "UTF-8"));
            }
            int plain = lower.indexOf("filename=");
            if (plain >= 0) {
                String value = disposition.substring(plain + 9).trim();
                if (value.startsWith("\"")) {
                    int end = value.indexOf('"', 1);
                    if (end > 0) value = value.substring(1, end);
                } else {
                    int semi = value.indexOf(';');
                    if (semi >= 0) value = value.substring(0, semi).trim();
                }
                return sanitize(value);
            }
        } catch (Exception ignored) { }
        return null;
    }

    private static String sanitize(String name) {
        if (name == null) return null;
        name = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        while (name.startsWith(".")) name = name.substring(1).trim();
        return name.isEmpty() ? null : name;
    }

    /** Alpine-VM-v0.bin padahal APK: ekstensi generik diganti dari MIME. */
    static String fixExtension(String name, String mimeType) {
        if (name == null || name.isEmpty()) name = "muse-download";
        String mime = mimeType == null ? "" : mimeType.split(";")[0].trim()
                .toLowerCase(Locale.US);
        String ext = null;
        if ("application/vnd.android.package-archive".equals(mime)) ext = "apk";
        else if (!mime.isEmpty() && !"application/octet-stream".equals(mime)) {
            try {
                ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
            } catch (Exception ignored) { }
        }
        if (ext == null || ext.isEmpty()) return name;
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith("." + ext)) return name;
        int dot = name.lastIndexOf('.');
        String currentExt = dot > 0 ? lower.substring(dot + 1) : "";
        if (currentExt.isEmpty() || currentExt.equals("bin")
                || currentExt.equals("download") || currentExt.equals("tmp")) {
            return (dot > 0 ? name.substring(0, dot) : name) + "." + ext;
        }
        return name;
    }

    private static long[] parseContentRange(String header) {
        // bytes start-end/total
        try {
            if (header == null) return null;
            String value = header.trim().toLowerCase(Locale.US);
            if (!value.startsWith("bytes ")) return null;
            value = value.substring(6);
            int dash = value.indexOf('-');
            int slash = value.indexOf('/');
            if (dash < 0 || slash < 0) return null;
            long start = Long.parseLong(value.substring(0, dash).trim());
            long end = Long.parseLong(value.substring(dash + 1, slash).trim());
            String totalText = value.substring(slash + 1).trim();
            long total = totalText.equals("*") ? -1 : Long.parseLong(totalText);
            return new long[]{start, end, total};
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String cookieFor(CookieManager profileCookies, String url) {
        try {
            if (profileCookies != null) {
                String cookie = profileCookies.getCookie(url);
                if (cookie != null && !cookie.isEmpty()) return cookie;
            }
        } catch (Exception ignored) { }
        try {
            return CookieManager.getInstance().getCookie(url);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String firstNonEmpty(String a, String b) {
        return a != null && !a.isEmpty() ? a : b;
    }

    private static String friendly(Exception error) {
        String message = error.getMessage();
        String type = error.getClass().getSimpleName();
        if (message == null || message.isEmpty()) return type;
        // Jangan bocorkan URL bertanda tangan ke log/pesan.
        message = message.replaceAll("https?://\\S+", "(tautan)");
        return type + ": " + message;
    }

    private static String human(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
    }

    private static void saveMeta(File meta, String fileName, long total,
                                 String etag, String lastModified) {
        try {
            JSONObject json = new JSONObject();
            json.put("fileName", fileName);
            json.put("total", total);
            if (etag != null) json.put("etag", etag);
            if (lastModified != null) json.put("lastModified", lastModified);
            try (OutputStream out = new FileOutputStream(meta)) {
                out.write(json.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) { }
    }

    private static byte[] readAll(File file) throws Exception {
        try (InputStream in = new FileInputStream(file)) {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int read;
            while ((read = in.read(chunk)) != -1) buffer.write(chunk, 0, read);
            return buffer.toByteArray();
        }
    }

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            for (byte b : digest) out.append(String.format(Locale.US, "%02x", b));
            return out.toString();
        } catch (Exception ignored) {
            return String.valueOf(Math.abs(text.hashCode()));
        }
    }
}
