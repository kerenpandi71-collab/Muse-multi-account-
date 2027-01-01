package com.kerenpandi.musemanager;

import android.content.Context;
import android.os.Build;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.json.JSONObject;

/**
 * Mode Termux unduh-saat-diminta (arm64 saja).
 *
 * APK tetap kecil: hanya PRoot + loader + libtalloc + libandroid-shmem
 * (~383 KB) dibundel sebagai native lib. Bootstrap Termux aarch64 resmi
 * (~35 MiB) baru diunduh dari rilis GitHub termux/termux-packages saat
 * pengguna tap Aktifkan, diverifikasi SHA-256 resmi, diekstrak aman
 * (anti zip-slip) ke data aplikasi, symlink SYMLINKS.txt diterapkan,
 * lalu second-stage dijalankan sekali di dalam PRoot.
 *
 * PRoot memetakan folder data aplikasi seolah
 * /data/data/com.termux/files/{usr,home} sehingga prefix hardcoded
 * bootstrap resmi cocok, dan guest binary tidak pernah di-execve
 * langsung dari filesDir (W^X targetSdk 35 terpenuhi karena yang
 * dieksekusi hanya libproot.so + loader dari nativeLibraryDir).
 *
 * Home persisten di filesDir/termux/home; update APK tidak menghapus.
 * Hapus Termux mengembalikan ruang (konfirmasi di panel).
 *
 * Lisensi: PRoot GPL-2.0, libtalloc GPL-3.0, libandroid-shmem
 * BSD-3-Clause, bootstrap campuran per-paket (share/LICENSES di dalam
 * bootstrap). Source: github.com/termux/proot v5.1.107.106 dan
 * recipe termux/termux-packages.
 */
public final class BridgeTermux {
    public static final String BOOTSTRAP_TAG = "bootstrap-2026.12.27-r1+apt.android-7";
    public static final String BOOTSTRAP_URL =
            "https://github.com/termux/termux-packages/releases/download/"
            + "bootstrap-2026.12.27-r1%2Bapt.android-7/bootstrap-aarch64.zip";
    public static final String BOOTSTRAP_SHA256 =
            "92cdf1e22687cf116b5d8faac6748c47afc3ebd29ec3d7e8c7502a107aa46554";
    public static final long BOOTSTRAP_SIZE = 36723296L;
    private static final String PREFIX = "/data/data/com.termux/files/usr";
    private static final String GUEST_HOME = "/data/data/com.termux/files/home";

    private static volatile String state = "belum";
    private static volatile String detail = "";
    private static volatile int progressPct = -1;
    private static volatile Process running;
    private static volatile boolean installing;

    private BridgeTermux() {}

    public static File rootDir(Context ctx) {
        return new File(ctx.getFilesDir(), "termux");
    }
    public static File usrDir(Context ctx) { return new File(rootDir(ctx), "usr"); }
    public static File homeDir(Context ctx) { return new File(rootDir(ctx), "home"); }

    public static boolean isArm64() {
        for (String abi : Build.SUPPORTED_ABIS) {
            if ("arm64-v8a".equals(abi)) return true;
        }
        return false;
    }

    public static boolean isInstalled(Context ctx) {
        return new File(usrDir(ctx), "bin/bash").isFile()
                && new File(rootDir(ctx), ".installed").isFile();
    }

    public static JSONObject statusJson(Context ctx) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("arm64", isArm64());
            out.put("installed", isInstalled(ctx));
            out.put("installing", installing);
            out.put("state", isInstalled(ctx) ? "siap" : state);
            out.put("detail", detail);
            out.put("progressPct", progressPct);
            out.put("bootstrapTag", BOOTSTRAP_TAG);
            out.put("downloadBytes", BOOTSTRAP_SIZE);
            out.put("diskBytes", cachedDiskBytes(ctx));
            out.put("prootBundled", prootFile(ctx).isFile());
            // Tool yang benar-benar ada di usr/bin (cek entri tanpa
            // mengikuti symlink guest) supaya ChatGPT tidak menebak
            // Python/Git/pkg dari terminal daemon UID 2000.
            JSONObject tools = new JSONObject();
            for (String name : new String[]{"bash", "pkg", "apt",
                    "python3", "pip3", "git", "java", "javac", "curl",
                    "wget", "zip", "unzip"}) {
                tools.put(name, Files.exists(new File(usrDir(ctx),
                        "bin/" + name).toPath(),
                        java.nio.file.LinkOption.NOFOLLOW_LINKS));
            }
            out.put("tools", tools);
            out.put("guestHome", GUEST_HOME);
            out.put("prefix", PREFIX);
            out.put("sdcardBound", true);
            out.put("job", termuxJobJson(currentTermuxJob != null
                    && currentTermuxJob.process != null
                    && currentTermuxJob.process.isAlive()
                    ? currentTermuxJob : lastTermuxJob));
            out.put("note", "Termux terintegrasi asli (bash PRoot, "
                    + "bukan terminal daemon UID 2000). Perintah "
                    + "Python/Git/pkg/pip jalan lewat tool termux_run "
                    + "(singkat) atau termux_run_async (pkg install / "
                    + "build panjang, pantau termux_job_status). "
                    + "Bangun aplikasi pakai workspace_* terisolasi.");
        } catch (Exception ignored) {}
        return out;
    }

    // Ukuran folder Termux ribuan file: jangan jalan-jalan filesystem tiap
    // status dipanggil (panel refresh 1 detik = scroll patah). Cache 60 dtk.
    private static volatile long diskBytesCache = -1;
    private static volatile long diskBytesCacheAt = 0;
    private static long cachedDiskBytes(Context ctx) {
        long now = System.currentTimeMillis();
        if (diskBytesCache >= 0 && now - diskBytesCacheAt < 60000) {
            return diskBytesCache;
        }
        long value = dirSize(rootDir(ctx));
        diskBytesCache = value;
        diskBytesCacheAt = now;
        return value;
    }

    private static File prootFile(Context ctx) {
        return new File(ctx.getApplicationInfo().nativeLibraryDir, "libproot.so");
    }

    /** Mulai instalasi di thread latar. Idempoten. */
    public static JSONObject installAsync(Context ctx, BridgeAuditLogger audit) {
        JSONObject out = new JSONObject();
        try {
            if (!isArm64()) {
                return out.put("ok", false).put("error",
                        "Termux mode ini hanya arm64; perangkat bukan arm64.");
            }
            if (isInstalled(ctx)) {
                return out.put("ok", true).put("installed", true)
                        .put("note", "Termux sudah aktif.");
            }
            if (installing) {
                return out.put("ok", true).put("installing", true)
                        .put("state", state).put("progressPct", progressPct);
            }
            installing = true;
            state = "mengunduh";
            detail = "Mengunduh bootstrap Termux aarch64 resmi…";
            progressPct = 0;
            audit.log("termux: instalasi dimulai (unduh bootstrap resmi "
                    + BOOTSTRAP_TAG + ")");
            final Context app = ctx.getApplicationContext();
            new Thread(() -> {
                try {
                    install(app, audit);
                    state = "siap";
                    detail = "Termux aktif.";
                    progressPct = 100;
                    audit.log("termux: instalasi selesai, bash siap");
                } catch (Exception e) {
                    state = "gagal";
                    detail = e.getClass().getSimpleName() + ": " + e.getMessage();
                    audit.log("termux: instalasi gagal: " + detail);
                } finally {
                    installing = false;
                }
            }, "muse-termux-install").start();
            return out.put("ok", true).put("installing", true);
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) {}
            return out;
        }
    }

    private static void install(Context ctx, BridgeAuditLogger audit) throws Exception {
        File root = rootDir(ctx);
        File staging = new File(ctx.getFilesDir(), "termux-staging");
        deleteTree(staging);
        if (!staging.mkdirs()) throw new Exception("gagal buat folder staging");
        File zip = new File(ctx.getCacheDir(), "bootstrap-aarch64.zip");
        download(zip);
        state = "verifikasi";
        detail = "Memverifikasi SHA-256 bootstrap…";
        String sha = sha256(zip);
        if (!BOOTSTRAP_SHA256.equals(sha)) {
            zip.delete();
            throw new Exception("SHA-256 bootstrap tidak cocok, unduhan ditolak");
        }
        audit.log("termux: SHA-256 bootstrap cocok resmi");
        state = "ekstrak";
        detail = "Mengekstrak bootstrap…";
        progressPct = -1;
        File usrStage = new File(staging, "usr");
        usrStage.mkdirs();
        extractZip(zip, usrStage);
        zip.delete();
        applySymlinks(usrStage);
        repairPermissions(usrStage);
        // Pindah staging -> root, home lama dipertahankan.
        File home = homeDir(ctx);
        boolean homeExisted = home.isDirectory();
        File homeKeep = new File(ctx.getFilesDir(), "termux-home-keep");
        deleteTree(homeKeep);
        if (homeExisted && !home.renameTo(homeKeep)) {
            throw new Exception("gagal mengamankan home lama");
        }
        deleteTree(root);
        if (!staging.renameTo(root)) throw new Exception("gagal memindah hasil ekstrak");
        if (homeExisted) {
            if (!homeKeep.renameTo(home)) throw new Exception("gagal memulihkan home");
        } else {
            home.mkdirs();
        }
        new File(root, "tmp").mkdirs();
        state = "second-stage";
        detail = "Menjalankan second-stage Termux sekali…";
        JSONObject second = runGuest(ctx, audit,
                "bash " + PREFIX + "/etc/termux/termux-bootstrap/second-stage/"
                        + "termux-bootstrap-second-stage.sh", 300);
        audit.log("termux: second-stage exit=" + second.optInt("exitCode", -1));
        if (!new File(usrDir(ctx), "bin/bash").isFile()) {
            throw new Exception("bash tidak ditemukan sesudah ekstrak");
        }
        try (FileOutputStream fos = new FileOutputStream(new File(root, ".installed"))) {
            fos.write((BOOTSTRAP_TAG + "\n" + BOOTSTRAP_SHA256 + "\n")
                    .getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void download(File dest) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(BOOTSTRAP_URL).openConnection();
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(60000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "MuseManager-TermuxMode");
        int code = conn.getResponseCode();
        if (code != 200) throw new Exception("unduh bootstrap HTTP " + code);
        long total = conn.getContentLengthLong();
        if (total <= 0) total = BOOTSTRAP_SIZE;
        try (InputStream in = new BufferedInputStream(conn.getInputStream());
             FileOutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[64 * 1024];
            long done = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                progressPct = (int) Math.min(99, done * 100 / total);
                detail = "Mengunduh bootstrap… " + (done / 1048576) + " / "
                        + (total / 1048576) + " MB";
            }
        } finally {
            conn.disconnect();
        }
        if (dest.length() != BOOTSTRAP_SIZE) {
            throw new Exception("ukuran bootstrap " + dest.length()
                    + " != resmi " + BOOTSTRAP_SIZE);
        }
    }

    /** Ekstrak zip dengan penolakan zip-slip. */
    static void extractZip(File zip, File destDir) throws Exception {
        String destCanon = destDir.getCanonicalPath();
        try (ZipInputStream zis = new ZipInputStream(
                new BufferedInputStream(new FileInputStream(zip)))) {
            ZipEntry entry;
            byte[] buf = new byte[64 * 1024];
            while ((entry = zis.getNextEntry()) != null) {
                File out = new File(destDir, entry.getName());
                String canon = out.getCanonicalPath();
                if (!canon.equals(destCanon)
                        && !canon.startsWith(destCanon + File.separator)) {
                    throw new Exception("entri zip di luar folder tujuan ditolak: "
                            + entry.getName());
                }
                if (entry.isDirectory()) {
                    out.mkdirs();
                } else {
                    File parent = out.getParentFile();
                    if (parent != null) parent.mkdirs();
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        int n;
                        while ((n = zis.read(buf)) > 0) fos.write(buf, 0, n);
                    }
                }
                zis.closeEntry();
            }
        }
    }

    /** Terapkan SYMLINKS.txt format target←linkpath (U+2190). */
    static void applySymlinks(File usr) throws Exception {
        File manifest = new File(usr, "SYMLINKS.txt");
        if (!manifest.isFile()) return;
        String usrCanon = usr.getCanonicalPath();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(manifest), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                int sep = line.indexOf('←');
                if (sep <= 0) continue;
                String target = line.substring(0, sep).trim();
                String link = line.substring(sep + 1).trim();
                if (link.startsWith("./")) link = link.substring(2);
                File linkFile = new File(usr, link);
                String canon = linkFile.getCanonicalPath();
                if (!canon.startsWith(usrCanon + File.separator)) continue;
                File parent = linkFile.getParentFile();
                if (parent != null) parent.mkdirs();
                if (Files.isSymbolicLink(linkFile.toPath()) || linkFile.exists()) {
                    linkFile.delete();
                }
                try {
                    Files.createSymbolicLink(linkFile.toPath(),
                            new File(target).toPath());
                } catch (Exception ignored) {
                    // Symlink gagal: salin target relatif bila ada.
                    File src = new File(parent, target);
                    if (src.isFile()) copyFile(src, linkFile);
                }
            }
        }
        manifest.delete();
    }

    private static void copyFile(File src, File dst) throws Exception {
        try (InputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    /**
     * Ekstrak zip kehilangan bit executable. Method apt
     * (lib/apt/methods/https dll) wajib executable, kalau tidak
     * pkg update gagal "Failed to exec method .../https".
     * Dipanggil saat instalasi dan tiap runGuest supaya instalasi
     * lama ikut terperbaiki tanpa unduh ulang.
     */
    static void repairPermissions(File usr) {
        chmodTree(new File(usr, "bin"));
        chmodTree(new File(usr, "libexec"));
        chmodTree(new File(usr, "lib/apt/methods"));
        chmodTree(new File(usr, "lib/apt"));
        chmodTree(new File(usr, "lib/dpkg"));
    }

    /**
     * Folder cache apt wajib ada sebelum pkg install: apt gagal
     * "Archives directory /data/data/com.termux/cache/apt/archives/partial
     * is missing" bila belum dibuat (bootstrap tidak menyediakannya dan
     * PRoot rootfs kita belum punya cache/). Dibuat tiap perintah jalan
     * supaya instalasi lama ikut terperbaiki tanpa unduh ulang.
     */
    static void ensureAptDirs(Context ctx) {
        try {
            File root = rootDir(ctx);
            String[] dirs = {
                "cache/apt/archives/partial",
                "cache/apt/lists/partial",
                // Guest melihat Dir::Cache /data/data/com.termux/cache/apt
                // di rootfs PRoot (= folder termux ini), bukan cache/ host.
                "data/data/com.termux/cache/apt/archives/partial",
                "data/data/com.termux/cache/apt/lists/partial",
                "usr/var/cache/apt/archives/partial",
                "usr/var/lib/apt/lists/partial",
                "usr/var/log/apt",
                "usr/tmp",
                "tmp",
            };
            for (String dir : dirs) {
                File f = new File(root, dir);
                if (!f.isDirectory()) f.mkdirs();
                f.setReadable(true, false);
                f.setWritable(true, false);
                f.setExecutable(true, false);
            }
            // Mirror default packages-cf.termux.dev tidak terjangkau di
            // jaringan pengguna (pkg: "None of the mirrors are
            // accessible") padahal packages.termux.dev jalan. Kunci
            // chosen_mirrors ke host resmi itu bila belum dipilih /
            // masih menunjuk cf, supaya pkg install ChatGPT tidak mentok.
            try {
                File chosen = new File(root,
                        "usr/etc/termux/chosen_mirrors");
                String current = "";
                if (chosen.isFile() && !Files.isSymbolicLink(
                        chosen.toPath())) {
                    current = new String(Files.readAllBytes(
                            chosen.toPath()), StandardCharsets.UTF_8);
                }
                if (current.isEmpty()
                        || current.contains("packages-cf.termux.dev")) {
                    chosen.getParentFile().mkdirs();
                    Files.deleteIfExists(chosen.toPath());
                    try (FileOutputStream fos =
                            new FileOutputStream(chosen)) {
                        fos.write(("WEIGHT=10\n"
                                + "MAIN=\"https://packages.termux.dev"
                                + "/apt/termux-main\"\n"
                                + "ROOT=\"https://packages.termux.dev"
                                + "/apt/termux-root\"\n"
                                + "X11=\"https://packages.termux.dev"
                                + "/apt/termux-x11\"\n")
                                .getBytes(StandardCharsets.UTF_8));
                    }
                }
            } catch (Exception ignored) {}
        } catch (Exception ignored) {}
    }

    /** Konfig apt khusus PRoot: method eksplisit + sandbox user root
     *  (PRoot tidak punya user _apt; drop-privilege apt gagal di sana). */
    static void writeAptProotConfig(File usr) {
        try {
            File dir = new File(usr, "etc/apt/apt.conf.d");
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            File conf = new File(dir, "99-muse-proot.conf");
            String body = "Dir::Bin::Methods \"" + PREFIX + "/lib/apt/methods\";\n"
                    + "Dir::Cache \"/data/data/com.termux/cache/apt\";\n"
                    + "Dir::Cache::Archives \"/data/data/com.termux/cache/apt/archives\";\n"
                    + "APT::Sandbox::User \"root\";\n";
            try (FileOutputStream fos = new FileOutputStream(conf)) {
                fos.write(body.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {}
    }

    private static void chmodTree(File dir) {
        if (dir == null || !dir.isDirectory()) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File kid : kids) {
            kid.setExecutable(true, false);
            kid.setReadable(true, false);
            if (kid.isDirectory() && !Files.isSymbolicLink(kid.toPath())) chmodTree(kid);
        }
    }

    public static JSONObject delete(Context ctx, BridgeAuditLogger audit) {
        JSONObject out = new JSONObject();
        try {
            stopRunning();
            stopDaemon();
            long before = dirSize(rootDir(ctx));
            deleteTree(rootDir(ctx));
            deleteTree(new File(ctx.getFilesDir(), "termux-staging"));
            state = "belum";
            detail = "";
            progressPct = -1;
            audit.log("termux: dihapus, ruang kembali " + before + " byte");
            out.put("ok", true).put("freedBytes", before);
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) {}
        }
        return out;
    }

    public static boolean stopRunning() {
        Process p = running;
        if (p != null) {
            p.destroy();
            return true;
        }
        return false;
    }

    /** ProcessBuilder bash Termux lewat PRoot, dipakai runGuest + daemon SSH. */
    static ProcessBuilder guestProcessBuilder(Context ctx, String command)
            throws Exception {
        return guestProcessBuilder(ctx, command, null);
    }

    /**
     * Workspace ChatGPT: HOME/workdir adalah folder workspace khusus,
     * /home dan /tmp guest ditimpa folder itu, dan /sdcard TIDAK
     * di-bind. Toolchain Termux di PREFIX tetap bisa dipakai buat
     * build, tetapi file profil/penyimpanan bersama tidak ikut.
     */
    static ProcessBuilder workspaceProcessBuilder(Context ctx, File workspace,
                                                  String command)
            throws Exception {
        if (workspace == null) throw new Exception("workspace kosong");
        workspace.mkdirs();
        new File(workspace, ".tmp").mkdirs();
        return guestProcessBuilder(ctx, command, workspace);
    }

    private static ProcessBuilder guestProcessBuilder(Context ctx,
                                                      String command,
                                                      File workspace)
            throws Exception {
        File proot = prootFile(ctx);
        if (!proot.isFile()) {
            throw new Exception("PRoot bawaan tidak ditemukan di nativeLibraryDir");
        }
        File root = rootDir(ctx);
        File tmp = new File(root, "tmp");
        tmp.mkdirs();
        repairPermissions(usrDir(ctx));
        ensureAptDirs(ctx);
        writeAptProotConfig(usrDir(ctx));
        {
            List<String> argv = new ArrayList<>();
            argv.add(proot.getAbsolutePath());
            argv.add("--link2symlink");
            argv.add("--kill-on-exit");
            argv.add("-r"); argv.add(root.getAbsolutePath());
            argv.add("-b"); argv.add(usrDir(ctx).getAbsolutePath() + ":" + PREFIX);
            if (workspace == null) {
                argv.add("-b");
                argv.add(homeDir(ctx).getAbsolutePath() + ":" + GUEST_HOME);
            } else {
                argv.add("-b");
                argv.add(workspace.getAbsolutePath() + ":" + GUEST_HOME);
                argv.add("-b");
                argv.add(workspace.getAbsolutePath() + ":/home");
                argv.add("-b");
                argv.add(new File(workspace, ".tmp").getAbsolutePath()
                        + ":/tmp");
            }
            argv.add("-b"); argv.add("/system:/system");
            argv.add("-b"); argv.add("/vendor:/vendor");
            argv.add("-b"); argv.add("/apex:/apex");
            argv.add("-b"); argv.add("/dev:/dev");
            argv.add("-b"); argv.add("/proc:/proc");
            if (workspace == null) {
                argv.add("-b"); argv.add("/sdcard:/sdcard");
            }
            if (new File("/linkerconfig/ld.config.txt").isFile()) {
                argv.add("-b");
                argv.add("/linkerconfig/ld.config.txt:/linkerconfig/ld.config.txt");
            }
            argv.add("-w"); argv.add(GUEST_HOME);
            argv.add(PREFIX + "/bin/bash");
            argv.add("-lc");
            argv.add(command);

            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.redirectErrorStream(true);
            pb.environment().put("LD_LIBRARY_PATH",
                    ctx.getApplicationInfo().nativeLibraryDir);
            pb.environment().put("PROOT_LOADER",
                    new File(ctx.getApplicationInfo().nativeLibraryDir,
                            "libproot-loader.so").getAbsolutePath());
            pb.environment().put("PROOT_TMP_DIR", tmp.getAbsolutePath());
            pb.environment().put("HOME", GUEST_HOME);
            pb.environment().put("PREFIX", PREFIX);
            pb.environment().put("PATH", PREFIX + "/bin:" + PREFIX
                    + "/bin/applets:/system/bin");
            pb.environment().put("TERM", "xterm-256color");
            pb.environment().put("LANG", "en_US.UTF-8");
            pb.environment().put("TMPDIR",
                    workspace == null ? PREFIX + "/tmp" : "/tmp");
            return pb;
        }
    }

    /**
     * Daemon latar di Termux (SSH): proses PRoot dipegang Java, output
     * dibaca thread pembuang supaya pipe tidak penuh. stopDaemon()
     * menghentikannya; STOP bridge juga memanggilnya.
     */
    private static volatile Process daemon;
    private static volatile String daemonLabel = "";

    public static synchronized Process startDaemon(Context ctx, String label,
                                                   String command)
            throws Exception {
        if (daemon != null && daemon.isAlive()) return daemon;
        Process process = guestProcessBuilder(ctx, command).start();
        daemon = process;
        daemonLabel = label;
        Thread drain = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8))) {
                char[] buf = new char[4096];
                while (br.read(buf) > 0) { /* buang, log sshd ke file */ }
            } catch (Exception ignored) {}
        }, "muse-termux-daemon-reader");
        drain.setDaemon(true);
        drain.start();
        return process;
    }

    public static boolean daemonAlive() {
        Process p = daemon;
        return p != null && p.isAlive();
    }

    public static String daemonLabel() { return daemonLabel; }

    public static synchronized boolean stopDaemon() {
        Process p = daemon;
        daemon = null;
        daemonLabel = "";
        if (p == null) return false;
        p.destroy();
        try {
            if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly();
        } catch (Exception ignored) {}
        return true;
    }

    /**
     * Jalankan perintah di bash Termux lewat PRoot. Pengaman destruktif
     * diperiksa pemanggil (BridgeTerminal) sebelum sampai sini.
     */
    public static JSONObject runGuest(Context ctx, BridgeAuditLogger audit,
                                      String command, int timeoutSec) {
        JSONObject out = new JSONObject();
        long started = System.currentTimeMillis();
        try {
            Process process = guestProcessBuilder(ctx, command).start();
            running = process;
            StringBuilder output = new StringBuilder();
            boolean[] truncated = {false};
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(
                        process.getInputStream(), StandardCharsets.UTF_8))) {
                    char[] buf = new char[4096];
                    int n;
                    while ((n = br.read(buf)) > 0) {
                        if (output.length() < BridgeTerminal.MAX_OUTPUT_BYTES) {
                            output.append(buf, 0, Math.min(n,
                                    BridgeTerminal.MAX_OUTPUT_BYTES - output.length()));
                            if (output.length() >= BridgeTerminal.MAX_OUTPUT_BYTES) {
                                truncated[0] = true;
                            }
                        } else {
                            truncated[0] = true;
                        }
                    }
                } catch (Exception ignored) {}
            }, "muse-termux-reader");
            reader.setDaemon(true);
            reader.start();
            int timeout = BridgeTerminal.clampTimeout(
                    timeoutSec > 120 ? 120 : timeoutSec);
            if (timeoutSec > 120) timeout = Math.min(timeoutSec, 600);
            boolean finished = process.waitFor(timeout, TimeUnit.SECONDS);
            if (!finished) process.destroyForcibly();
            reader.join(2000);
            running = null;
            out.put("ok", finished);
            out.put("shell", "termux");
            out.put("exitCode", finished ? process.exitValue() : -1);
            out.put("output", output.toString());
            out.put("truncated", truncated[0]);
            out.put("timedOut", !finished);
            out.put("durationMs", System.currentTimeMillis() - started);
            if (!finished) out.put("error", "timeout " + timeout + " detik");
            return out;
        } catch (Exception e) {
            running = null;
            try {
                out.put("ok", false).put("shell", "termux")
                        .put("error", e.getClass().getSimpleName() + ": "
                                + e.getMessage())
                        .put("durationMs", System.currentTimeMillis() - started);
            } catch (Exception ignored) {}
            return out;
        }
    }


    // ---- Job latar Termux asli (pkg install / build panjang) ----
    // HOME guest = home Termux persisten, /sdcard di-bind. Satu job
    // sekaligus supaya pkg/apt tidak bentrok lock di HP RAM kecil.
    private static TermuxJob currentTermuxJob;
    private static TermuxJob lastTermuxJob;

    private static final class TermuxJob {
        String id; String label; File logFile; Process process;
        long startedAt; long finishedAt; int exitCode = -1;
        boolean timedOut; boolean stopped; int timeoutSec;
    }

    private static JSONObject termuxJobJson(TermuxJob job) throws Exception {
        if (job == null) return new JSONObject().put("state", "none");
        boolean running = job.process != null && job.process.isAlive();
        return new JSONObject()
                .put("id", job.id).put("label", job.label)
                .put("state", running ? "running" : job.timedOut ? "timeout"
                        : job.stopped ? "stopped" : "finished")
                .put("running", running)
                .put("exitCode", running ? -1 : job.exitCode)
                .put("timedOut", job.timedOut)
                .put("startedAt", job.startedAt)
                .put("finishedAt", job.finishedAt)
                .put("timeoutSec", job.timeoutSec);
    }

    private static TermuxJob findTermuxJob(String id) {
        if (id == null || id.trim().isEmpty()) {
            return currentTermuxJob != null ? currentTermuxJob
                    : lastTermuxJob;
        }
        if (currentTermuxJob != null && id.equals(currentTermuxJob.id)) {
            return currentTermuxJob;
        }
        if (lastTermuxJob != null && id.equals(lastTermuxJob.id)) {
            return lastTermuxJob;
        }
        return null;
    }

    public static synchronized JSONObject runAsyncJob(Context ctx,
            BridgeAuditLogger audit, JSONObject body) {
        JSONObject out = new JSONObject();
        try {
            if (!isInstalled(ctx)) {
                throw new Exception("Termux terintegrasi belum aktif; "
                        + "minta pengguna tap Aktifkan Termux di panel");
            }
            String command = body == null ? ""
                    : body.optString("command", "").trim();
            if (command.isEmpty()) throw new Exception("perintah kosong");
            if (command.length() > 8000) {
                throw new Exception("perintah terlalu panjang, maks 8000");
            }
            String reason = BridgeTerminal.destructiveReason(command);
            if (reason != null) {
                throw new Exception("perintah destruktif ditolak di "
                        + "termux_run_async: " + reason);
            }
            if (currentTermuxJob != null && currentTermuxJob.process != null
                    && currentTermuxJob.process.isAlive()) {
                throw new Exception("job Termux lain masih jalan: "
                        + currentTermuxJob.id + " (" + currentTermuxJob.label
                        + "); pantau termux_job_status / stop dulu");
            }
            int timeout = body == null ? 900 : body.optInt("timeoutSec", 900);
            timeout = Math.max(30, Math.min(1800, timeout));
            TermuxJob job = new TermuxJob();
            job.id = "tjob-" + System.currentTimeMillis();
            String label = body == null ? "termux"
                    : body.optString("label", "termux").trim();
            job.label = label.isEmpty() ? "termux"
                    : label.substring(0, Math.min(80, label.length()));
            job.timeoutSec = timeout;
            job.startedAt = System.currentTimeMillis();
            File jobsDir = new File(homeDir(ctx), ".muse-jobs");
            jobsDir.mkdirs();
            job.logFile = new File(jobsDir, job.id + ".log");
            // pkg/apt jangan interaktif: konfirmasi otomatis di perintah
            // pengguna (pkg install -y ...), stdin ditutup guest.
            job.process = guestProcessBuilder(ctx, command).start();
            try { job.process.getOutputStream().close(); }
            catch (Exception ignored) {}
            currentTermuxJob = job;
            lastTermuxJob = job;
            audit.log("termux job mulai " + job.id + " label=" + job.label
                    + " timeout=" + timeout);
            final int timeoutFinal = timeout;
            Thread worker = new Thread(() -> {
                try (FileOutputStream log =
                        new FileOutputStream(job.logFile)) {
                    log.write(("$ " + command + "\n")
                            .getBytes(StandardCharsets.UTF_8));
                    log.flush();
                    Thread reader = new Thread(() -> {
                        try (BufferedReader br = new BufferedReader(
                                new InputStreamReader(
                                        job.process.getInputStream(),
                                        StandardCharsets.UTF_8))) {
                            String line;
                            while ((line = br.readLine()) != null) {
                                synchronized (log) {
                                    if (log.getChannel().size()
                                            < 2L * 1024 * 1024) {
                                        log.write((line + "\n")
                                                .getBytes(
                                                StandardCharsets.UTF_8));
                                        log.flush();
                                    }
                                }
                            }
                        } catch (Exception ignored) {}
                    }, "muse-termux-job-reader");
                    reader.setDaemon(true);
                    reader.start();
                    boolean finished = job.process.waitFor(timeoutFinal,
                            TimeUnit.SECONDS);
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
                    audit.log("termux job selesai " + job.id + " exit="
                            + job.exitCode + " timeout=" + job.timedOut
                            + " stopped=" + job.stopped);
                }
            }, "muse-termux-job");
            worker.setDaemon(true);
            worker.start();
            out.put("ok", true).put("shell", "termux")
                    .put("job", termuxJobJson(job))
                    .put("note", "Pantau dengan termux_job_status job_id="
                            + job.id);
        } catch (Exception e) {
            try {
                out.put("ok", false).put("shell", "termux")
                        .put("error", e.getClass().getSimpleName() + ": "
                                + e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    public static synchronized JSONObject jobStatus(JSONObject body) {
        JSONObject out = new JSONObject();
        try {
            String id = body == null ? "" : body.optString("job_id",
                    body.optString("jobId", ""));
            TermuxJob job = findTermuxJob(id);
            if (job == null) throw new Exception("job Termux tidak ada: " + id);
            String tail = "";
            if (job.logFile != null && job.logFile.isFile()) {
                byte[] data = Files.readAllBytes(job.logFile.toPath());
                int from = Math.max(0, data.length - 12000);
                tail = new String(data, from, data.length - from,
                        StandardCharsets.UTF_8);
            }
            out.put("ok", true).put("job", termuxJobJson(job))
                    .put("logTail", tail);
        } catch (Exception e) {
            try {
                out.put("ok", false).put("error",
                        e.getClass().getSimpleName() + ": " + e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    public static synchronized JSONObject jobStop(BridgeAuditLogger audit,
                                                  JSONObject body) {
        JSONObject out = new JSONObject();
        try {
            String id = body == null ? "" : body.optString("job_id",
                    body.optString("jobId", ""));
            TermuxJob job = findTermuxJob(id);
            if (job == null) throw new Exception("job Termux tidak ada: " + id);
            boolean running = job.process != null && job.process.isAlive();
            if (running) {
                job.stopped = true;
                job.process.destroy();
                try {
                    if (!job.process.waitFor(3, TimeUnit.SECONDS)) {
                        job.process.destroyForcibly();
                    }
                } catch (Exception ignored) {}
            }
            audit.log("termux job stop " + job.id + " running=" + running);
            out.put("ok", true).put("job", termuxJobJson(job));
        } catch (Exception e) {
            try {
                out.put("ok", false).put("error",
                        e.getClass().getSimpleName() + ": " + e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    static String sha256(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    static long dirSize(File dir) {
        if (dir == null || !dir.exists()) return 0;
        if (dir.isFile()) return dir.length();
        long total = 0;
        File[] kids = dir.listFiles();
        if (kids != null) {
            for (File kid : kids) {
                if (!Files.isSymbolicLink(kid.toPath())) total += dirSize(kid);
            }
        }
        return total;
    }

    static void deleteTree(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory() && !Files.isSymbolicLink(file.toPath())) {
            File[] kids = file.listFiles();
            if (kids != null) for (File kid : kids) deleteTree(kid);
        }
        file.delete();
    }
}
