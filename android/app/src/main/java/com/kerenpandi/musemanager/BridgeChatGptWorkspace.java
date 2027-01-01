package com.kerenpandi.musemanager;

import android.content.Context;
import android.os.Environment;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Workspace bangun aplikasi khusus ChatGPT.
 *
 * Batasnya sengaja sempit: file hanya di filesDir/chatgpt-workspace,
 * perintah jalan di Termux terintegrasi dengan folder itu sebagai HOME
 * dan tanpa bind /sdcard, build panjang jalan sebagai job latar yang
 * bisa dipantau, dan install APK hanya file .apk dari workspace ini
 * ke Android user 0. Ini bukan akses bebas ke data profil Muse,
 * layar utama, bridge, pairing, atau aplikasi Shizuku/root.
 */
public final class BridgeChatGptWorkspace {
    private static final int MAX_READ_BYTES = 256 * 1024;
    private static final int MAX_WRITE_CHARS = 512 * 1024;
    private static final int MAX_COMMAND_CHARS = 8000;
    private static final int MAX_OUTPUT_CHARS = 64 * 1024;
    private static final long MAX_APK_BYTES = 200L * 1024 * 1024;
    private static final long MAX_JOB_LOG_BYTES = 2L * 1024 * 1024;

    private static final Pattern[] BLOCKED_COMMAND = {
        Pattern.compile("(?i)(^|[;&|]\\s*)(su|sudo|mount|umount|chroot|proot|adb)(\\s|$)"),
        Pattern.compile("(?i)\\bpm\\s+(install|uninstall|clear)\\b"),
        Pattern.compile("(?i)\\bcmd\\s+package\\s+(install|uninstall|clear)\\b"),
        Pattern.compile("(?i)(^|\\s)/(sdcard|storage)(/|\\s|$)"),
        Pattern.compile("(?i)/data/(data|user)/com\\.kerenpandi\\.musemanager\\b"),
        Pattern.compile("(?i)(^|\\s)/(proc|dev|vendor|apex)(/|\\s|$)"),
        Pattern.compile("(?i)(^|[;&|]\\s*)cd\\s+/(\\s|;|&|\\||$)"),
        Pattern.compile("(?i)\\bchmod\\s+(-R\\s+)?777\\b"),
        Pattern.compile("(?i)\\bchown\\b"),
        Pattern.compile("(?i)\\bln\\s+-s\\s+/(?!data/data/com\\.termux/files/usr\\b|usr\\b|system/bin\\b)"),
    };

    private static Job currentJob;
    private static Job lastJob;

    private BridgeChatGptWorkspace() {}

    private static final class Job {
        String id;
        String label;
        String command;
        File logFile;
        Process process;
        long startedAt;
        long finishedAt;
        int exitCode = -1;
        boolean timedOut;
        boolean stopped;
        int timeoutSec;
    }

    public static File root(Context ctx) {
        File root = new File(ctx.getFilesDir(), "chatgpt-workspace");
        if (!root.exists()) root.mkdirs();
        new File(root, ".tmp").mkdirs();
        new File(root, ".jobs").mkdirs();
        new File(root, ".trash").mkdirs();
        return root;
    }

    public static JSONObject status(Context ctx, BridgeAuditLogger audit) {
        JSONObject out = new JSONObject();
        try {
            File root = root(ctx);
            JSONObject tools = new JSONObject();
            String[] names = {"java", "javac", "aapt2", "apksigner", "d8",
                    "git", "python3", "zip", "unzip", "curl",
                    "gradle", "kotlin", "kotlinc"};
            for (String name : names) {
                // Binari Termux banyak berupa symlink ke path guest
                // (/data/data/com.termux/...) yang tidak ada dari sisi
                // host; isFile() mengikuti symlink dan bilang false
                // padahal tool jalan di guest. Cek keberadaan entri
                // tanpa mengikuti target symlink.
                java.nio.file.Path tool = new File(BridgeTermux.usrDir(ctx),
                        "bin/" + name).toPath();
                tools.put(name, Files.exists(tool,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS));
            }
            File androidJar = new File(root,
                    "android-sdk/platforms/android-35/android.jar");
            tools.put("androidJar", androidJar.isFile()
                    && androidJar.length() > 1024 * 1024);
            out.put("ok", true)
                    .put("workspace", "~")
                    .put("guestHome", "/data/data/com.termux/files/home")
                    .put("isolated", true)
                    .put("sdcardBound", false)
                    .put("termuxInstalled", BridgeTermux.isInstalled(ctx))
                    .put("toolchain", tools)
                    .put("toolchainReady", tools.optBoolean("javac")
                            && tools.optBoolean("aapt2")
                            && tools.optBoolean("apksigner")
                            && tools.optBoolean("d8")
                            && tools.optBoolean("zip")
                            && tools.optBoolean("androidJar"))
                    .put("androidJarPath",
                            "~/android-sdk/platforms/android-35/android.jar")
                    .put("diskBytes", dirSize(root, 20000))
                    .put("limits", new JSONObject()
                            .put("readBytes", MAX_READ_BYTES)
                            .put("writeChars", MAX_WRITE_CHARS)
                            .put("commandChars", MAX_COMMAND_CHARS)
                            .put("syncRunMaxSec", 180)
                            .put("jobMaxSec", 1800)
                            .put("apkMaxBytes", MAX_APK_BYTES))
                    .put("job", jobJson(currentJob != null
                            && currentJob.process != null
                            && currentJob.process.isAlive()
                            ? currentJob : lastJob))
                    .put("note", "Workspace khusus ChatGPT. File dan "
                            + "perintah hanya di workspace ini; HOME "
                            + "guest adalah workspace, /sdcard tidak "
                            + "di-bind. Bila toolchainReady=false, "
                            + "panggil workspace_toolchain_install "
                            + "sekali lalu pantau workspace_job_status. "
                            + "Build panjang pakai workspace_run_async. "
                            + "Install hasil build pakai "
                            + "workspace_install_apk (user 0 saja).");
        } catch (Exception e) {
            putError(out, e);
        }
        return out;
    }

    public static JSONObject list(Context ctx, JSONObject body) {
        JSONObject out = new JSONObject();
        try {
            File dir = resolve(ctx, body == null ? "" : body.optString("path", ""));
            if (!dir.isDirectory()) throw new Exception("folder tidak ada: "
                    + rel(ctx, dir));
            File[] kids = dir.listFiles();
            if (kids == null) kids = new File[0];
            Arrays.sort(kids, Comparator
                    .comparing((File f) -> !f.isDirectory())
                    .thenComparing(f -> f.getName().toLowerCase(Locale.US)));
            JSONArray items = new JSONArray();
            int shown = 0;
            for (File kid : kids) {
                if (shown++ >= 500) break;
                items.put(new JSONObject()
                        .put("name", kid.getName())
                        .put("path", rel(ctx, kid))
                        .put("directory", kid.isDirectory())
                        .put("bytes", kid.isFile() ? kid.length() : 0)
                        .put("modifiedAt", kid.lastModified()));
            }
            out.put("ok", true).put("path", rel(ctx, dir))
                    .put("items", items)
                    .put("truncated", kids.length > 500);
        } catch (Exception e) {
            putError(out, e);
        }
        return out;
    }

    public static JSONObject read(Context ctx, JSONObject body) {
        JSONObject out = new JSONObject();
        try {
            File file = resolve(ctx, body == null ? "" : body.optString("path", ""));
            if (!file.isFile()) throw new Exception("file tidak ada: "
                    + rel(ctx, file));
            if (file.length() > MAX_READ_BYTES) {
                throw new Exception("file terlalu besar buat dibaca sekali: "
                        + file.length() + " byte, maks " + MAX_READ_BYTES);
            }
            byte[] data = Files.readAllBytes(file.toPath());
            out.put("ok", true).put("path", rel(ctx, file))
                    .put("bytes", data.length)
                    .put("sha256", sha256(data))
                    .put("content", new String(data, StandardCharsets.UTF_8));
        } catch (Exception e) {
            putError(out, e);
        }
        return out;
    }

    public static JSONObject write(Context ctx, BridgeAuditLogger audit,
                                   JSONObject body) {
        JSONObject out = new JSONObject();
        try {
            String path = body == null ? "" : body.optString("path", "");
            String content = body == null ? "" : body.optString("content", "");
            boolean append = body != null && body.optBoolean("append");
            if (content.length() > MAX_WRITE_CHARS) {
                throw new Exception("content terlalu panjang: "
                        + content.length() + " karakter, maks "
                        + MAX_WRITE_CHARS + "; tulis bertahap append=true");
            }
            File file = resolveForWrite(ctx, path);
            if (file.isDirectory()) throw new Exception("path adalah folder: "
                    + rel(ctx, file));
            File parent = file.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw new Exception("gagal buat folder induk");
            }
            try (FileOutputStream fos = new FileOutputStream(file, append)) {
                fos.write(content.getBytes(StandardCharsets.UTF_8));
            }
            audit.log("workspace ChatGPT tulis " + rel(ctx, file)
                    + " append=" + append + " chars=" + content.length());
            out.put("ok", true).put("path", rel(ctx, file))
                    .put("bytes", file.length())
                    .put("sha256", sha256(Files.readAllBytes(file.toPath())));
        } catch (Exception e) {
            putError(out, e);
        }
        return out;
    }

    public static JSONObject mkdir(Context ctx, JSONObject body) {
        JSONObject out = new JSONObject();
        try {
            File dir = resolveForWrite(ctx,
                    body == null ? "" : body.optString("path", ""));
            if (!dir.exists() && !dir.mkdirs()) {
                throw new Exception("gagal buat folder");
            }
            if (!dir.isDirectory()) throw new Exception("path bukan folder");
            out.put("ok", true).put("path", rel(ctx, dir));
        } catch (Exception e) {
            putError(out, e);
        }
        return out;
    }

    public static JSONObject deleteToTrash(Context ctx,
                                           BridgeAuditLogger audit,
                                           JSONObject body) {
        JSONObject out = new JSONObject();
        try {
            File file = resolve(ctx, body == null ? "" : body.optString("path", ""));
            String rel = rel(ctx, file);
            if (rel.isEmpty() || ".trash".equals(rel) || ".jobs".equals(rel)
                    || ".tmp".equals(rel)) {
                throw new Exception("path ini tidak boleh dihapus");
            }
            if (!file.exists()) throw new Exception("path tidak ada: " + rel);
            File trash = new File(root(ctx), ".trash/"
                    + System.currentTimeMillis() + "-" + file.getName());
            Files.move(file.toPath(), trash.toPath());
            audit.log("workspace ChatGPT hapus ke trash " + rel);
            out.put("ok", true).put("path", rel)
                    .put("trashPath", rel(ctx, trash));
        } catch (Exception e) {
            putError(out, e);
        }
        return out;
    }

    public static JSONObject run(Context ctx, BridgeAuditLogger audit,
                                 JSONObject body) {
        String command = body == null ? "" : body.optString("command", "");
        int timeout = body == null ? 60 : body.optInt("timeoutSec", 60);
        timeout = Math.max(5, Math.min(180, timeout));
        return runSync(ctx, audit, command, timeout);
    }

    public static JSONObject runAsync(Context ctx, BridgeAuditLogger audit,
                                      JSONObject body) {
        String command = body == null ? "" : body.optString("command", "");
        int timeout = body == null ? 900 : body.optInt("timeoutSec", 900);
        timeout = Math.max(30, Math.min(1800, timeout));
        String label = body == null ? "build" : body.optString("label", "build");
        return startJob(ctx, audit, label, command, timeout);
    }

    public static JSONObject toolchainInstall(Context ctx,
                                              BridgeAuditLogger audit) {
        // Sekalian siapkan android.jar resmi platform 35 + zip/unzip
        // supaya build manual ChatGPT tidak mentok di tengah jalan.
        // Unduhan hanya android.jar yang disimpan (zip platform
        // dibuang sesudah ekstrak) buat hemat ruang HP.
        String command = "export DEBIAN_FRONTEND=noninteractive; "
                + "pkg update -y && pkg install -y openjdk-17 aapt2 "
                + "apksigner d8 android-tools git zip unzip curl python && "
                + "mkdir -p \"$HOME/android-sdk/platforms/android-35\" .tmp && "
                + "if [ ! -f \"$HOME/android-sdk/platforms/android-35/android.jar\" ]; then "
                + "curl -L --retry 3 --connect-timeout 30 "
                + "-o .tmp/platform-35.zip "
                + "https://dl.google.com/android/repository/platform-35_r02.zip && "
                + "unzip -o -j .tmp/platform-35.zip "
                + "android-35/android.jar "
                + "-d \"$HOME/android-sdk/platforms/android-35\" && "
                + "rm -f .tmp/platform-35.zip; fi && "
                + "test -f \"$HOME/android-sdk/platforms/android-35/android.jar\" && "
                + "java -version && javac -version && aapt2 version && "
                + "apksigner --version && d8 --version && zip -v | head -1";
        return startJob(ctx, audit, "toolchain-install", command, 1800);
    }

    public static synchronized JSONObject jobStatus(Context ctx,
                                                    JSONObject body) {
        JSONObject out = new JSONObject();
        try {
            String id = body == null ? "" : body.optString("job_id",
                    body.optString("jobId", ""));
            Job job = findJob(id);
            if (job == null) throw new Exception("job tidak ditemukan: " + id);
            out.put("ok", true).put("job", jobJson(job))
                    .put("logTail", tail(job.logFile, 12000));
        } catch (Exception e) {
            putError(out, e);
        }
        return out;
    }

    public static synchronized JSONObject jobStop(BridgeAuditLogger audit,
                                                  JSONObject body) {
        JSONObject out = new JSONObject();
        try {
            String id = body == null ? "" : body.optString("job_id",
                    body.optString("jobId", ""));
            Job job = findJob(id);
            if (job == null) throw new Exception("job tidak ditemukan: " + id);
            boolean running = job.process != null && job.process.isAlive();
            if (running) {
                job.stopped = true;
                job.process.destroy();
                try {
                    if (!job.process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                        job.process.destroyForcibly();
                    }
                } catch (Exception ignored) {}
            }
            audit.log("workspace ChatGPT job stop " + job.id
                    + " running=" + running);
            out.put("ok", true).put("job", jobJson(job));
        } catch (Exception e) {
            putError(out, e);
        }
        return out;
    }

    public static JSONObject installApk(Context ctx, BridgeAuditLogger audit,
                                        JSONObject body) {
        JSONObject out = new JSONObject();
        try {
            File apk = resolve(ctx, body == null ? "" : body.optString("path", ""));
            String rel = rel(ctx, apk);
            if (!apk.isFile() || !apk.getName().toLowerCase(Locale.US)
                    .endsWith(".apk")) {
                throw new Exception("APK tidak ada di workspace: " + rel);
            }
            if (rel.startsWith(".trash/") || rel.startsWith(".jobs/")) {
                throw new Exception("APK di trash/jobs tidak boleh diinstall");
            }
            if (apk.length() <= 0 || apk.length() > MAX_APK_BYTES) {
                throw new Exception("ukuran APK tidak valid: " + apk.length());
            }
            try (ZipFile zip = new ZipFile(apk)) {
                if (zip.getEntry("AndroidManifest.xml") == null
                        || zip.getEntry("classes.dex") == null) {
                    throw new Exception("APK tidak lengkap: manifest/classes.dex tidak ada");
                }
            }
            // Package dibaca parser resmi PackageManager dari arsip,
            // bukan tebakan substring manifest biner (kata "android"
            // selalu ada di manifest sehingga APK sah ikut tertolak).
            android.content.pm.PackageInfo archive = ctx.getPackageManager()
                    .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
            String apkPackage = archive == null ? "" : archive.packageName;
            if (apkPackage == null || apkPackage.isEmpty()) {
                throw new Exception("package APK tidak terbaca dari manifest");
            }
            String[] blockedPackages = {
                    "com.kerenpandi.musemanager", "android",
                    "com.android.systemui", "com.android.settings"};
            for (String pkg : blockedPackages) {
                if (pkg.equals(apkPackage)) {
                    throw new Exception("install ditolak untuk package "
                            + pkg + " dari workspace ChatGPT");
                }
            }
            // Tanda tangan wajib sama bila package sudah terpasang:
            // APK bertanda tangan beda (mis. debug CI) tidak boleh
            // menimpa aplikasi sehat dan mengunci update berikutnya.
            try {
                android.content.pm.PackageInfo installed = ctx
                        .getPackageManager().getPackageInfo(apkPackage,
                                android.content.pm.PackageManager
                                        .GET_SIGNING_CERTIFICATES);
                android.content.pm.PackageInfo archiveSigned = ctx
                        .getPackageManager().getPackageArchiveInfo(
                                apk.getAbsolutePath(),
                                android.content.pm.PackageManager
                                        .GET_SIGNING_CERTIFICATES);
                java.util.Set<String> a = signerDigests(installed);
                java.util.Set<String> b = signerDigests(archiveSigned);
                if (a.isEmpty() || b.isEmpty() || !a.equals(b)) {
                    throw new Exception("install ditolak: tanda tangan APK "
                            + "beda dari package terpasang " + apkPackage);
                }
            } catch (android.content.pm.PackageManager.NameNotFoundException e) {
                // Package baru: belum ada tanda tangan pembanding.
            }
            File staged = stageForInstall(ctx, apk);
            // system_server tidak boleh membaca APK langsung dari
            // /sdcard (SELinux fuse). Daemon shell menyalin dulu ke
            // /data/local/tmp, jalur install ADB yang sah.
            String command = "cp " + shellQuote(staged.getAbsolutePath())
                    + " /data/local/tmp/muse-chatgpt-install.apk && "
                    + "pm install -r --user 0 "
                    + "/data/local/tmp/muse-chatgpt-install.apk; "
                    + "code=$?; rm -f /data/local/tmp/muse-chatgpt-install.apk; "
                    + "exit $code";
            String shellOut = DaemonHelper.get(ctx, audit)
                    .terminalViaService(command, true, 120);
            if (shellOut == null || shellOut.isEmpty()) {
                throw new Exception("daemon ADB belum terikat; "
                        + "pastikan Debugging nirkabel nyala lalu Mulai Kerja");
            }
            JSONObject parsed = new JSONObject(shellOut);
            String output = parsed.optString("output", "");
            boolean success = output.contains("Success");
            audit.log("workspace ChatGPT install APK " + rel
                    + " success=" + success);
            out.put("ok", success)
                    .put("package", apkPackage)
                    .put("path", rel)
                    .put("bytes", apk.length())
                    .put("sha256", sha256(Files.readAllBytes(apk.toPath())))
                    .put("stagedPath", staged.getAbsolutePath())
                    .put("output", output)
                    .put("exitCode", parsed.optInt("exitCode", -1));
            if (!success) out.put("error", "pm install gagal: " + output.trim());
        } catch (Exception e) {
            putError(out, e);
        }
        return out;
    }


    private static java.util.Set<String> signerDigests(
            android.content.pm.PackageInfo info) throws Exception {
        java.util.Set<String> out = new java.util.HashSet<>();
        if (info == null || info.signingInfo == null) return out;
        android.content.pm.Signature[] sigs = info.signingInfo
                .getApkContentsSigners();
        if (sigs == null) return out;
        for (android.content.pm.Signature sig : sigs) {
            out.add(sha256(sig.toByteArray()));
        }
        return out;
    }

    private static JSONObject runSync(Context ctx, BridgeAuditLogger audit,
                                      String command, int timeoutSec) {
        JSONObject out = new JSONObject();
        long started = System.currentTimeMillis();
        try {
            checkCommand(ctx, command);
            audit.log("workspace ChatGPT run sync timeout=" + timeoutSec);
            Process process = BridgeTermux.workspaceProcessBuilder(
                    ctx, root(ctx), command).start();
            StringBuilder output = new StringBuilder();
            boolean[] truncated = {false};
            Thread reader = readerThread(process, line -> {
                synchronized (output) {
                    if (output.length() < MAX_OUTPUT_CHARS) {
                        output.append(line).append('\n');
                    } else {
                        truncated[0] = true;
                    }
                }
            });
            reader.start();
            boolean finished = process.waitFor(timeoutSec,
                    java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) process.destroyForcibly();
            reader.join(2000);
            out.put("ok", finished && process.exitValue() == 0)
                    .put("exitCode", finished ? process.exitValue() : -1)
                    .put("timedOut", !finished)
                    .put("durationMs", System.currentTimeMillis() - started)
                    .put("output", output.toString())
                    .put("truncated", truncated[0]);
            if (!finished) out.put("error", "timeout " + timeoutSec
                    + " detik; build panjang pakai workspace_run_async");
        } catch (Exception e) {
            putError(out, e);
        }
        return out;
    }

    private static synchronized JSONObject startJob(Context ctx,
                                                    BridgeAuditLogger audit,
                                                    String label,
                                                    String command,
                                                    int timeoutSec) {
        JSONObject out = new JSONObject();
        try {
            checkCommand(ctx, command);
            if (currentJob != null && currentJob.process != null
                    && currentJob.process.isAlive()) {
                throw new Exception("job lain masih jalan: " + currentJob.id
                        + " (" + currentJob.label + "); pantau/stop dulu");
            }
            Job job = new Job();
            job.id = "job-" + System.currentTimeMillis();
            job.label = label == null || label.trim().isEmpty()
                    ? "build" : label.trim();
            if (job.label.length() > 80) job.label = job.label.substring(0, 80);
            job.command = command;
            job.timeoutSec = timeoutSec;
            job.startedAt = System.currentTimeMillis();
            job.logFile = new File(root(ctx), ".jobs/" + job.id + ".log");
            job.process = BridgeTermux.workspaceProcessBuilder(
                    ctx, root(ctx), command).start();
            currentJob = job;
            lastJob = job;
            audit.log("workspace ChatGPT job mulai " + job.id
                    + " label=" + job.label + " timeout=" + timeoutSec);
            Thread worker = new Thread(() -> {
                try (FileOutputStream log = new FileOutputStream(job.logFile)) {
                    log.write(("$ " + command + "\n")
                            .getBytes(StandardCharsets.UTF_8));
                    log.flush();
                    Thread reader = readerThread(job.process, line -> {
                        try {
                            synchronized (log) {
                                if (log.getChannel().size() < MAX_JOB_LOG_BYTES) {
                                    log.write((line + "\n")
                                            .getBytes(StandardCharsets.UTF_8));
                                    log.flush();
                                }
                            }
                        } catch (Exception ignored) {}
                    });
                    reader.start();
                    boolean finished = job.process.waitFor(timeoutSec,
                            java.util.concurrent.TimeUnit.SECONDS);
                    if (!finished) {
                        job.timedOut = true;
                        job.process.destroyForcibly();
                    }
                    reader.join(2000);
                    job.exitCode = finished ? job.process.exitValue() : -1;
                } catch (Exception e) {
                    job.exitCode = -1;
                } finally {
                    job.finishedAt = System.currentTimeMillis();
                    audit.log("workspace ChatGPT job selesai " + job.id
                            + " exit=" + job.exitCode
                            + " timeout=" + job.timedOut
                            + " stopped=" + job.stopped);
                }
            }, "muse-chatgpt-workspace-job");
            worker.setDaemon(true);
            worker.start();
            out.put("ok", true).put("job", jobJson(job))
                    .put("note", "Pantau dengan workspace_job_status "
                            + "job_id=" + job.id);
        } catch (Exception e) {
            putError(out, e);
        }
        return out;
    }

    private interface LineSink { void accept(String line); }

    private static Thread readerThread(Process process, LineSink sink) {
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sink.accept(line);
            } catch (Exception ignored) {}
        }, "muse-chatgpt-workspace-reader");
        reader.setDaemon(true);
        return reader;
    }

    private static void checkCommand(Context ctx, String command)
            throws Exception {
        if (!BridgeTermux.isInstalled(ctx)) {
            throw new Exception("Termux terintegrasi belum aktif; "
                    + "minta pengguna tap Aktifkan Termux di panel Terminal");
        }
        String cmd = command == null ? "" : command.trim();
        if (cmd.isEmpty()) throw new Exception("perintah kosong");
        if (cmd.length() > MAX_COMMAND_CHARS) {
            throw new Exception("perintah terlalu panjang, maks "
                    + MAX_COMMAND_CHARS + " karakter");
        }
        String reason = BridgeTerminal.destructiveReason(cmd);
        if (reason != null) {
            throw new Exception("perintah ditolak di workspace ChatGPT: "
                    + reason);
        }
        if (cmd.contains("../") || cmd.contains("..\\")
                || cmd.endsWith("/..") || cmd.equals("..")) {
            throw new Exception("perintah ditolak: path .. keluar workspace");
        }
        for (Pattern pattern : BLOCKED_COMMAND) {
            if (pattern.matcher(cmd).find()) {
                throw new Exception("perintah ditolak di workspace "
                        + "ChatGPT: di luar batas workspace/terlarang");
            }
        }
    }

    private static Job findJob(String id) {
        if (id == null || id.trim().isEmpty()) {
            return currentJob != null ? currentJob : lastJob;
        }
        if (currentJob != null && id.equals(currentJob.id)) return currentJob;
        if (lastJob != null && id.equals(lastJob.id)) return lastJob;
        return null;
    }

    private static JSONObject jobJson(Job job) throws Exception {
        if (job == null) return new JSONObject().put("state", "none");
        boolean running = job.process != null && job.process.isAlive();
        return new JSONObject()
                .put("id", job.id)
                .put("label", job.label)
                .put("state", running ? "running"
                        : job.timedOut ? "timeout"
                        : job.stopped ? "stopped" : "finished")
                .put("running", running)
                .put("exitCode", running ? -1 : job.exitCode)
                .put("timedOut", job.timedOut)
                .put("startedAt", job.startedAt)
                .put("finishedAt", job.finishedAt)
                .put("timeoutSec", job.timeoutSec);
    }

    private static File resolve(Context ctx, String path) throws Exception {
        File root = root(ctx).getCanonicalFile();
        String clean = cleanPath(path);
        File target = clean.isEmpty() ? root : new File(root, clean);
        File canonical = target.getCanonicalFile();
        if (!canonical.getPath().equals(root.getPath())
                && !canonical.getPath().startsWith(root.getPath() + File.separator)) {
            throw new Exception("path keluar workspace ditolak: " + path);
        }
        return canonical;
    }

    private static File resolveForWrite(Context ctx, String path)
            throws Exception {
        String clean = cleanPath(path);
        if (clean.isEmpty()) throw new Exception("path wajib diisi");
        File target = resolve(ctx, clean);
        if (Files.isSymbolicLink(target.toPath())) {
            throw new Exception("menulis lewat symlink ditolak: " + path);
        }
        File parent = target.getParentFile();
        if (parent != null && parent.exists()) {
            File root = root(ctx).getCanonicalFile();
            File parentCanonical = parent.getCanonicalFile();
            if (!parentCanonical.getPath().equals(root.getPath())
                    && !parentCanonical.getPath().startsWith(
                            root.getPath() + File.separator)) {
                throw new Exception("folder induk keluar workspace ditolak");
            }
        }
        return target;
    }

    private static String cleanPath(String path) throws Exception {
        String clean = path == null ? "" : path.trim().replace('\\', '/');
        if (clean.equals(".") || clean.equals("./")) return "";
        if (clean.startsWith("/") || clean.startsWith("~")
                || clean.matches("^[A-Za-z]:.*")) {
            throw new Exception("path absolut ditolak, pakai path relatif "
                    + "di workspace: " + path);
        }
        List<String> parts = new ArrayList<>();
        for (String part : clean.split("/")) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) {
                throw new Exception("path .. keluar workspace ditolak");
            }
            parts.add(part);
        }
        return String.join("/", parts);
    }

    private static String rel(Context ctx, File file) throws Exception {
        File root = root(ctx).getCanonicalFile();
        File canonical = file.getCanonicalFile();
        if (canonical.getPath().equals(root.getPath())) return "";
        String prefix = root.getPath() + File.separator;
        return canonical.getPath().startsWith(prefix)
                ? canonical.getPath().substring(prefix.length())
                        .replace(File.separatorChar, '/')
                : canonical.getPath();
    }

    private static File stageForInstall(Context ctx, File apk)
            throws Exception {
        String safeName = apk.getName().replaceAll("[^A-Za-z0-9._-]", "_");
        List<File> candidates = new ArrayList<>();
        File downloads = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS);
        if (downloads != null) {
            candidates.add(new File(downloads,
                    "MuseManager-ChatGPT-" + safeName));
        }
        File external = ctx.getExternalFilesDir(null);
        if (external != null) candidates.add(new File(external, safeName));
        Exception last = null;
        for (File staged : candidates) {
            try {
                File parent = staged.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                Files.copy(apk.toPath(), staged.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                return staged;
            } catch (Exception e) {
                last = e;
            }
        }
        throw new Exception("gagal staging APK buat install: "
                + (last == null ? "tidak ada folder" : last.getMessage()));
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static String tail(File file, int maxChars) throws Exception {
        if (file == null || !file.isFile()) return "";
        byte[] data = Files.readAllBytes(file.toPath());
        String text = new String(data, StandardCharsets.UTF_8);
        return text.length() <= maxChars ? text
                : text.substring(text.length() - maxChars);
    }

    private static long dirSize(File file, int[] budget) {
        if (file == null || budget[0]-- <= 0) return 0;
        if (file.isFile()) return file.length();
        long total = 0;
        File[] kids = file.listFiles();
        if (kids != null) {
            for (File kid : kids) {
                if (!Files.isSymbolicLink(kid.toPath())) {
                    total += dirSize(kid, budget);
                }
            }
        }
        return total;
    }

    private static long dirSize(File file, int budget) {
        return dirSize(file, new int[]{budget});
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static void putError(JSONObject out, Exception e) {
        try {
            out.put("ok", false).put("error",
                    e.getClass().getSimpleName() + ": "
                            + String.valueOf(e.getMessage()));
        } catch (Exception ignored) {}
    }
}
