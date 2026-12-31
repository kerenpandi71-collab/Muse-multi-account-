package com.kerenpandi.musemanager;

import android.content.Context;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Tunnel ChatGPT persisten dari proses aplikasi (Termux terintegrasi
 * lewat PRoot), bukan sesi terminal agent.
 *
 * Primer URL STABIL gratis tanpa VPS: Tailscale Funnel. tailscaled
 * userspace jalan di Termux terintegrasi (binary statis resmi,
 * state persisten di ~/.muse-tailscale, hostname tetap
 * "muse-manager"), funnel meneruskan
 * https://muse-manager.<tailnet>.ts.net -> 127.0.0.1:8766.
 * Nama ts.net itu tetap sesudah restart tunnel/aplikasi/HP dan
 * update, jadi URL plugin ChatGPT cukup diganti SEKALI terakhir
 * ke URL stabil ini. Syarat sekali saja tangan pengguna: Enable
 * HTTPS + izin funnel di admin console Tailscale, lalu buka link
 * login yang tampil di panel dan setujui node muse-manager.
 * Terbukti di HP: binary arm64 jalan, tailscaled userspace hidup,
 * up mengeluarkan link login.
 *
 * Cadangan bila Funnel belum siap: cloudflared quick tunnel
 * (domain stabil selama proses hidup; verifikasi DNS diperbaiki
 * lewat DoH + metrics /ready supaya resolver HP yang gagal
 * resolve trycloudflare tidak membunuh proses dan mengganti URL),
 * lalu localhost.run terakhir (domain gratisnya berputar berkala
 * dan diperlambat, penyebab internal error lama).
 *
 * Status "hidup" hanya sesudah discovery HTTPS publik
 * /.well-known/oauth-protected-resource benar-benar menjawab 200
 * dengan resource yang cocok (atau, khusus kegagalan DNS lokal,
 * DoH publik resolve + tunnel terbukti terdaftar). Proses mati /
 * verifikasi gagal = restart otomatis selama pengguna belum
 * menekan Stop; pilihan nyala disimpan persisten dan tunnel
 * hidup lagi sendiri sesudah bridge start (update/restart).
 * Listener tujuan tetap hanya 127.0.0.1:8766 dan semua tool
 * ChatGPT tetap wajib OAuth; tunnel hanya meneruskan HTTPS
 * publik ke sana.
 */
public final class BridgeChatGptTunnel {
    private static final Pattern URL_PATTERN = Pattern.compile(
            "https://[a-z0-9][a-z0-9-]*(?:\\.[a-z0-9][a-z0-9-]*)*"
                    + "\\.(?:lhr\\.life|trycloudflare\\.com|ts\\.net)");
    private static final Pattern LOGIN_PATTERN = Pattern.compile(
            "https://login\\.tailscale\\.com/(?:a|f)/[a-z0-9]+");
    private static final String PREFS = "muse_chatgpt_tunnel";
    private static final String DISCOVERY_PATH =
            "/.well-known/oauth-protected-resource";
    // Cloudflare: beri waktu propagasi DNS (12x5 dtk); localhost.run
    // cukup 6x. Recheck cloudflare 2 menit (tanpa kuota throttle),
    // localhost.run 5 menit agar tidak membebani kuota gratisnya.
    private static final int VERIFY_ATTEMPTS_CLOUDFLARE = 12;
    private static final int VERIFY_ATTEMPTS_LOCALHOST = 6;
    private static final long VERIFY_RETRY_MS = 5_000;
    // Cek publik tiap 5 menit saja: cek 60 detik membebani kuota
    // gratis localhost.run sampai delay 60 detik dan ChatGPT timeout.
    private static final long RECHECK_CLOUDFLARE_MS = 120_000;
    private static final long RECHECK_LOCALHOST_MS = 300_000;
    private static final long URL_TIMEOUT_MS = 120_000;

    private static volatile boolean wantRunning;
    private static volatile Process process;
    private static volatile Thread worker;
    private static volatile String state = "mati";
    private static volatile String provider = "tailscale-funnel";
    private static volatile String url = "";
    private static volatile String loginUrl = "";
    private static volatile String setupHint = "";
    // Login/izin Funnel belum selesai = TETAP di Funnel. Rotasi ke
    // cloudflared/localhost.run di tengah setup membuat panel
    // menampilkan URL cadangan DNS-restart dan pengguna mengira
    // Funnel primer tidak jalan (screenshot v5.9).
    private static volatile boolean funnelSetupPending;
    private static volatile boolean verified;
    private static volatile long verifiedAt;
    private static volatile String lastError = "";
    private static volatile long startedAt;
    private static volatile int restarts;
    private static volatile int generation;
    private static final ArrayDeque<String> tail = new ArrayDeque<>();

    private BridgeChatGptTunnel() {}

    public static synchronized JSONObject startAsync(Context ctx,
            BridgeAuditLogger audit) {
        JSONObject out = new JSONObject();
        try {
            if (!BridgeTermux.isInstalled(ctx)) {
                state = "gagal";
                lastError = "Termux terintegrasi belum aktif, "
                        + "tap Aktifkan Termux dulu";
                out.put("ok", false).put("error", lastError);
                return out;
            }
            if (wantRunning && worker != null && worker.isAlive()) {
                out.put("ok", true).put("state", state).put("url", url)
                   .put("verified", verified);
                return out;
            }
            wantRunning = true;
            rememberWant(ctx, true);
            generation++;
            state = "menyiapkan";
            lastError = "";
            loginUrl = "";
            setupHint = "";
            funnelSetupPending = false;
            url = "";
            verified = false;
            verifiedAt = 0;
            restarts = 0;
            startedAt = System.currentTimeMillis();
            final Context app = ctx.getApplicationContext();
            worker = new Thread(() -> loop(app, audit),
                    "muse-chatgpt-tunnel-worker");
            worker.setDaemon(true);
            worker.start();
            if (audit != null) audit.log("panel: Mulai Tunnel ChatGPT");
            out.put("ok", true).put("state", state);
        } catch (Exception e) {
            out = fail(out, e);
        }
        return out;
    }

    /** Pilihan nyala persisten: update/restart tidak mematikan tunnel. */
    private static void rememberWant(Context ctx, boolean want) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean("want_running", want).commit();
        } catch (Exception ignored) {}
    }

    public static void autostartIfWasActive(Context ctx,
            BridgeAuditLogger audit) {
        try {
            boolean want = ctx.getSharedPreferences(PREFS,
                    Context.MODE_PRIVATE)
                    .getBoolean("want_running", false);
            if (want && !wantRunning) startAsync(ctx, audit);
        } catch (Exception ignored) {}
    }

    public static synchronized JSONObject stop(Context ctx,
            BridgeAuditLogger audit) {
        wantRunning = false;
        if (ctx != null) rememberWant(ctx, false);
        generation++;
        Process p = process;
        process = null;
        if (p != null) destroyQuietly(p);
        state = "mati";
        url = "";
        loginUrl = "";
        setupHint = "";
        funnelSetupPending = false;
        verified = false;
        verifiedAt = 0;
        if (audit != null) audit.log("panel: Stop Tunnel ChatGPT");
        JSONObject out = new JSONObject();
        try { out.put("ok", true).put("state", state); }
        catch (Exception ignored) {}
        return out;
    }

    private static void destroyQuietly(Process p) {
        try {
            p.destroy();
            if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
        } catch (Exception ignored) {}
    }

    private static void loop(Context ctx, BridgeAuditLogger audit) {
        int failStreak = 0;
        int attempt = 0;
        while (wantRunning) {
            attempt++;
            // Funnel stabil dulu, cloudflare cadangan, funnel lagi,
            // localhost.run terakhir; berulang hanya selama gagal.
            // Sesudah pernah hidup attempt direset supaya restart
            // berikutnya mulai dari Funnel stabil lagi.
            int slot = attempt % 4;
            provider = funnelSetupPending ? "tailscale-funnel"
                    : slot == 2 ? "cloudflare"
                    : slot == 0 ? "localhost.run" : "tailscale-funnel";
            final String attemptProvider = provider;
            final int gen = ++generation;
            Process p = null;
            try {
                state = url.isEmpty() && restarts == 0
                        ? "menyiapkan" : "restart";
                url = "";
                verified = false;
                verifiedAt = 0;
                lastError = "";
                String command;
                if ("tailscale-funnel".equals(attemptProvider)) {
                    command = funnelCommand();
                } else if ("cloudflare".equals(attemptProvider)) {
                    command = "if ! command -v cloudflared >/dev/null 2>&1; "
                            + "then echo MUSE_INSTALL_TUNNEL; "
                            + "pkg install -y cloudflared || exit 42; fi; "
                            + "echo MUSE_START_CLOUDFLARED; "
                            + "exec cloudflared tunnel --no-autoupdate "
                            + "--protocol http2 "
                            + "--metrics 127.0.0.1:20241 "
                            + "--url http://127.0.0.1:"
                            + AndroidControlBridge.CHATGPT_TUNNEL_PORT;
                } else {
                    command = "mkdir -p \"$HOME/.ssh\"; "
                            + "chmod 700 \"$HOME/.ssh\" 2>/dev/null; "
                            + "if ! command -v ssh >/dev/null 2>&1; "
                            + "then echo MUSE_INSTALL_TUNNEL; "
                            + "pkg install -y openssh || exit 41; fi; "
                            + "echo MUSE_START_LOCALHOST_RUN; "
                            + "exec ssh -4 "
                            + "-o StrictHostKeyChecking=accept-new "
                            + "-o UserKnownHostsFile="
                            + "\"$HOME/.ssh/known_hosts_localhost_run\" "
                            + "-o ExitOnForwardFailure=yes "
                            + "-o ConnectTimeout=20 "
                            + "-o ServerAliveInterval=20 "
                            + "-o ServerAliveCountMax=3 "
                            + "-o TCPKeepAlive=yes "
                            + "-R 80:127.0.0.1:"
                            + AndroidControlBridge.CHATGPT_TUNNEL_PORT
                            + " nokey@localhost.run";
                }
                p = BridgeTermux.guestProcessBuilder(ctx, command)
                        .start();
                process = p;
                final Process proc = p;
                Thread watchdog = new Thread(
                        () -> urlWatchdog(proc, gen, audit),
                        "muse-chatgpt-tunnel-watchdog");
                watchdog.setDaemon(true);
                watchdog.start();
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(p.getInputStream(),
                                StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        remember(line);
                        Matcher login = LOGIN_PATTERN.matcher(line);
                        if (login.find() && gen == generation
                                && wantRunning) {
                            loginUrl = login.group();
                            funnelSetupPending = true;
                            state = "login Tailscale sekali";
                            lastError = "";
                            if (audit != null) {
                                audit.log("tunnel ChatGPT Funnel "
                                        + "menunggu login Tailscale "
                                        + "sekali, link tampil di panel");
                            }
                        }
                        String low = line.toLowerCase(
                                java.util.Locale.ROOT);
                        if (low.contains("funnel not available")
                                || low.contains("no-funnel")
                                || low.contains("funnel")
                                && (low.contains("not enabled")
                                || low.contains("not allowed")
                                || low.contains("enable https")
                                || low.contains("https")
                                && low.contains("enable"))) {
                            funnelSetupPending = true;
                            state = "setup Funnel sekali";
                            setupHint = "Setup sekali di Tailscale: "
                                    + "1) login.tailscale.com/admin/dns "
                                    + "-> Enable HTTPS. "
                                    + "2) login.tailscale.com/admin/acls "
                                    + "-> tambah nodeAttrs funnel "
                                    + "(blok persisnya di Salin Instruksi "
                                    + "ChatGPT) -> Save. "
                                    + "Tunnel tetap menunggu di Funnel, "
                                    + "tidak pindah URL cadangan.";
                        }
                        Matcher m = URL_PATTERN.matcher(line);
                        // localhost.run memutar domain berkala dan
                        // mencetak URL baru di sesi ssh yang sama.
                        // Tangkap juga URL pengganti, jangan hanya
                        // yang pertama, kalau tidak status mengaku
                        // hidup padahal URL lama sudah 502 dan
                        // ChatGPT kena internal error.
                        if (m.find() && !m.group().equals(url)
                                && gen == generation && wantRunning) {
                            boolean rotated = !url.isEmpty();
                            url = m.group();
                            loginUrl = "";
                            verified = false;
                            verifiedAt = 0;
                            state = "memverifikasi";
                            lastError = "";
                            if (audit != null) {
                                audit.log("tunnel ChatGPT URL "
                                        + (rotated ? "berputar ke " : "")
                                        + url + ", verifikasi discovery…"
                                        + (rotated ? " URL MCP di plugin"
                                        + " ChatGPT harus diganti URL baru"
                                        + " ini." : ""));
                            }
                            Thread verifier = new Thread(
                                    () -> verifyLoop(proc, gen, audit,
                                            attemptProvider),
                                    "muse-chatgpt-tunnel-verify");
                            verifier.setDaemon(true);
                            verifier.start();
                        } else if (line.contains("MUSE_INSTALL_TUNNEL")) {
                            state = "menginstall tunnel";
                        }
                    }
                }
                int code = p.waitFor();
                if (process == p) process = null;
                if (!wantRunning) break;
                boolean wasVerified = verified;
                verified = false;
                restarts++;
                if (wasVerified) attempt = 0;
                failStreak = wasVerified ? 0 : failStreak + 1;
                state = "restart";
                if (lastError.isEmpty()) {
                    lastError = "tunnel " + attemptProvider + " berhenti (exit "
                            + code + "), restart otomatis";
                }
                if (audit != null) audit.log("tunnel ChatGPT " + lastError);
                Thread.sleep(backoffMs(failStreak));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                if (p != null && process == p) process = null;
                if (!wantRunning) break;
                restarts++;
                failStreak++;
                state = "restart";
                lastError = e.getClass().getSimpleName() + ": "
                        + e.getMessage() + ", restart otomatis";
                try { Thread.sleep(backoffMs(failStreak)); }
                catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (!wantRunning) {
            state = "mati";
            url = "";
            verified = false;
            verifiedAt = 0;
        }
    }

    private static long backoffMs(int failStreak) {
        long ms = 5_000L << Math.min(Math.max(failStreak - 1, 0), 4);
        return Math.min(ms, 60_000L);
    }

    /**
     * Script Funnel di Termux terintegrasi. Binary statis resmi
     * Tailscale arm64 diunduh sekali (resume + sha256 resmi,
     * tarball dibuang sesudah ekstrak), state node persisten di
     * ~/.muse-tailscale sehingga nama muse-manager.<tailnet>.ts.net
     * sama sesudah restart/update. tailscaled userspace (tanpa TUN,
     * tidak mengganggu VPN Tailscale aplikasi), up hostname tetap
     * (link login sekali tampil di panel), lalu funnel foreground
     * meneruskan 127.0.0.1:8766. PRoot --kill-on-exit membunuh
     * daemon+CLI bersama proses ini; restart berikutnya state sama.
     */
    private static String funnelCommand() {
        String port = String.valueOf(
                AndroidControlBridge.CHATGPT_TUNNEL_PORT);
        return "TS=\"$HOME/.muse-tailscale\"; "
                + "mkdir -p \"$TS/bin\" \"$TS/state\" \"$TS/run\"; "
                + "if [ ! -x \"$TS/bin/tailscale\" ] "
                + "|| [ ! -x \"$TS/bin/tailscaled\" ]; then "
                + "echo MUSE_INSTALL_TUNNEL; cd \"$TS\" || exit 43; "
                + "curl -fsSL 'https://pkgs.tailscale.com/stable/"
                + "?mode=json' -o stable.json || exit 43; "
                + "ver=$(sed -n 's/.*\"TarballsVersion\": *\""
                + "\\([^\"]*\\)\".*/\\1/p' stable.json | head -1); "
                + "[ -n \"$ver\" ] || exit 43; "
                + "f=\"tailscale_${ver}_arm64.tgz\"; "
                + "curl -fsSL -C - -o ts.tgz "
                + "\"https://pkgs.tailscale.com/stable/$f\" || true; "
                + "curl -fsSL -o ts.tgz.sha256 "
                + "\"https://pkgs.tailscale.com/stable/$f.sha256\" "
                + "|| exit 43; "
                + "want=$(cut -c1-64 ts.tgz.sha256); "
                + "got=$(sha256sum ts.tgz 2>/dev/null | cut -c1-64); "
                + "if [ \"$want\" != \"$got\" ]; then rm -f ts.tgz; "
                + "curl -fsSL -o ts.tgz "
                + "\"https://pkgs.tailscale.com/stable/$f\" || exit 43; "
                + "got=$(sha256sum ts.tgz | cut -c1-64); "
                + "[ \"$want\" = \"$got\" ] || exit 43; fi; "
                + "rm -rf \"tailscale_${ver}_arm64\"; "
                + "tar xzf ts.tgz || exit 43; "
                + "cp \"tailscale_${ver}_arm64/tailscale\" "
                + "\"tailscale_${ver}_arm64/tailscaled\" bin/ || exit 43; "
                + "chmod +x bin/tailscale bin/tailscaled; "
                + "rm -rf \"tailscale_${ver}_arm64\" ts.tgz "
                + "ts.tgz.sha256 stable.json; fi; "
                + "echo MUSE_START_TAILSCALE; "
                + "\"$TS/bin/tailscaled\" --tun=userspace-networking "
                + "--socket=\"$TS/run/tailscaled.sock\" "
                + "--statedir=\"$TS/state\" --port=41642 "
                + "> \"$TS/run/tailscaled.log\" 2>&1 & "
                + "for i in $(seq 1 30); do "
                + "\"$TS/bin/tailscale\" "
                + "--socket=\"$TS/run/tailscaled.sock\" status "
                + ">/dev/null 2>&1 && break; sleep 1; done; "
                + "\"$TS/bin/tailscale\" "
                + "--socket=\"$TS/run/tailscaled.sock\" up "
                + "--hostname=muse-manager --accept-dns=false "
                + "--accept-routes=false --timeout=900s || exit 44; "
                + "echo MUSE_START_FUNNEL; "
                + "exec \"$TS/bin/tailscale\" "
                + "--socket=\"$TS/run/tailscaled.sock\" funnel " + port;
    }

    /** URL tidak muncul sesudah ssh jalan = gantung, bunuh & restart. */
    private static void urlWatchdog(Process proc, int gen,
            BridgeAuditLogger audit) {
        long deadline = System.currentTimeMillis() + URL_TIMEOUT_MS;
        while (wantRunning && gen == generation && proc.isAlive()
                && url.isEmpty()) {
            // Install pertama (binary Tailscale ±38 MB) dan login
            // Tailscale sekali bisa lama: selama state itu, tenggat
            // URL belum berjalan.
            if ("menginstall tunnel".equals(state)
                    || "login Tailscale sekali".equals(state)) {
                deadline = System.currentTimeMillis() + URL_TIMEOUT_MS;
            }
            if (System.currentTimeMillis() > deadline) {
                lastError = "URL tunnel tidak muncul "
                        + (URL_TIMEOUT_MS / 1000)
                        + " detik, restart otomatis";
                if (audit != null) {
                    audit.log("tunnel ChatGPT " + lastError);
                }
                destroyQuietly(proc);
                return;
            }
            try { Thread.sleep(2_000); }
            catch (InterruptedException e) { return; }
        }
    }

    /**
     * Verifikasi awal lalu cek berkala. Hidup hanya sesudah discovery
     * publik menjawab benar; gagal awal / dua kali gagal berkala =
     * proses dibunuh supaya loop utama restart dengan URL baru.
     */
    private static void verifyLoop(Process proc, int gen,
            BridgeAuditLogger audit, String attemptProvider) {
        String target = url;
        String failure = "belum dicoba";
        int maxAttempts = "localhost.run".equals(attemptProvider)
                ? VERIFY_ATTEMPTS_LOCALHOST : VERIFY_ATTEMPTS_CLOUDFLARE;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (!stillCurrent(proc, gen)) return;
            failure = verifyDiscovery(target);
            if (failure != null && attempt == maxAttempts
                    && publicDnsResolves(target, attemptProvider)) {
                // Resolver HP gagal resolve nama tunnel padahal DNS
                // publik + tunnel terdaftar: ChatGPT di luar bisa
                // masuk, jangan bunuh proses dan ganti URL.
                failure = null;
                if (audit != null) {
                    audit.log("tunnel ChatGPT discovery lokal gagal "
                            + "DNS, DoH publik resolve + tunnel "
                            + "terdaftar, URL dipertahankan: " + target);
                }
            }
            if (failure == null) {
                verified = true;
                verifiedAt = System.currentTimeMillis();
                if ("tailscale-funnel".equals(attemptProvider)) {
                    funnelSetupPending = false;
                    loginUrl = "";
                    setupHint = "";
                }
                state = "hidup";
                lastError = "";
                if (audit != null) {
                    audit.log("tunnel ChatGPT hidup terverifikasi: "
                            + target + "/mcp-chatgpt");
                }
                recheckLoop(proc, gen, audit, target, attemptProvider);
                return;
            }
            state = "memverifikasi";
            lastError = "discovery belum menjawab (" + failure
                    + "), coba " + attempt + "/" + maxAttempts;
            if (attempt < maxAttempts) {
                try { Thread.sleep(VERIFY_RETRY_MS); }
                catch (InterruptedException e) { return; }
            }
        }
        if (!stillCurrent(proc, gen)) return;
        verified = false;
        state = "restart";
        lastError = "verifikasi discovery gagal: " + failure
                + ", restart otomatis";
        if (audit != null) audit.log("tunnel ChatGPT " + lastError);
        destroyQuietly(proc);
    }

    private static void recheckLoop(Process proc, int gen,
            BridgeAuditLogger audit, String target,
            String attemptProvider) {
        int failures = 0;
        while (stillCurrent(proc, gen)) {
            try { Thread.sleep("localhost.run".equals(attemptProvider)
                        ? RECHECK_LOCALHOST_MS : RECHECK_CLOUDFLARE_MS); }
            catch (InterruptedException e) { return; }
            if (!stillCurrent(proc, gen)) return;
            String failure = verifyDiscovery(target);
            if (failure != null
                    && publicDnsResolves(target, attemptProvider)) {
                failure = null;
            }
            if (failure == null) {
                failures = 0;
                verifiedAt = System.currentTimeMillis();
                if (state.equals("memverifikasi")) state = "hidup";
                lastError = "";
                continue;
            }
            failures++;
            lastError = "cek berkala discovery gagal (" + failure
                    + ") " + failures + "/2";
            if (audit != null) audit.log("tunnel ChatGPT " + lastError);
            if (failures >= 2) {
                verified = false;
                state = "restart";
                lastError = "discovery berhenti menjawab: " + failure
                        + ", restart otomatis";
                destroyQuietly(proc);
                return;
            }
        }
    }

    private static boolean stillCurrent(Process proc, int gen) {
        return wantRunning && gen == generation && process == proc
                && proc.isAlive();
    }

    /**
     * GET discovery lewat HTTPS publik. Null = benar-benar menjawab
     * 200 JSON dengan resource <url>/mcp-chatgpt; selain itu alasan
     * gagal singkat buat status jujur.
     */
    private static String verifyDiscovery(String base) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(base + DISCOVERY_PATH)
                    .openConnection();
            conn.setConnectTimeout(8_000);
            conn.setReadTimeout(8_000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent",
                    "MuseManager-TunnelCheck");
            int code = conn.getResponseCode();
            if (code != 200) return "HTTP " + code;
            StringBuilder body = new StringBuilder();
            try (InputStream in = conn.getInputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0 && body.length() < 16_384) {
                    body.append(new String(buf, 0, n,
                            StandardCharsets.UTF_8));
                }
            }
            JSONObject json = new JSONObject(body.toString());
            String resource = json.optString("resource", "");
            if (!(base + "/mcp-chatgpt").equals(resource)) {
                return "resource tidak cocok: " + resource;
            }
            JSONArray servers = json.optJSONArray("authorization_servers");
            if (servers == null || servers.length() == 0) {
                return "authorization_servers kosong";
            }
            return null;
        } catch (Exception e) {
            String msg = e.getMessage();
            return e.getClass().getSimpleName()
                    + (msg == null || msg.isEmpty() ? "" : ": " + msg);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * DNS publik lewat DoH (bukan resolver HP yang pernah gagal
     * resolve trycloudflare sampai URL berganti-ganti). Cloudflare
     * juga wajib metrics /ready 200 = koneksi tunnel terdaftar.
     */
    private static boolean publicDnsResolves(String base,
            String attemptProvider) {
        try {
            String host = new URL(base).getHost();
            if (host == null || host.isEmpty()) return false;
            boolean resolved = dohResolves(
                    "https://dns.google/resolve?name=" + host
                            + "&type=A")
                    || dohResolves("https://cloudflare-dns.com/"
                            + "dns-query?name=" + host + "&type=A");
            if (!resolved) return false;
            if (!"cloudflare".equals(attemptProvider)) return true;
            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://127.0.0.1:20241/ready").openConnection();
            conn.setConnectTimeout(3_000);
            conn.setReadTimeout(3_000);
            int code = conn.getResponseCode();
            conn.disconnect();
            return code == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean dohResolves(String dohUrl) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(dohUrl).openConnection();
            conn.setConnectTimeout(5_000);
            conn.setReadTimeout(5_000);
            conn.setRequestProperty("Accept", "application/dns-json");
            if (conn.getResponseCode() != 200) return false;
            StringBuilder body = new StringBuilder();
            try (InputStream in = conn.getInputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0
                        && body.length() < 16_384) {
                    body.append(new String(buf, 0, n,
                            StandardCharsets.UTF_8));
                }
            }
            JSONObject json = new JSONObject(body.toString());
            JSONArray answer = json.optJSONArray("Answer");
            return json.optInt("Status", -1) == 0
                    && answer != null && answer.length() > 0;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void remember(String line) {
        if (line == null) return;
        // Buang kode ANSI/QR localhost.run: sampah itu membengkakkan
        // status sampai belasan KB dan memperlambat tool ChatGPT
        // lewat tunnel gratis yang sudah diperlambat.
        String clean = line.replaceAll("\u001b\\[[0-9;]*m", "")
                .replaceAll("[^\\x20-\\x7e]", " ").trim();
        if (clean.isEmpty()) return;
        if (clean.length() > 160) clean = clean.substring(0, 160);
        synchronized (tail) {
            tail.addLast(clean);
            while (tail.size() > 12) tail.removeFirst();
        }
    }

    public static boolean isAlive() {
        Process p = process;
        return wantRunning && p != null && p.isAlive()
                && verified && !url.isEmpty();
    }

    /** URL MCP hanya sesudah terverifikasi menjawab, bukan janji. */
    public static String mcpUrl() {
        return isAlive() ? url + "/mcp-chatgpt" : "";
    }

    public static JSONObject statusJson() {
        JSONObject out = new JSONObject();
        try {
            JSONArray lines = new JSONArray();
            synchronized (tail) {
                for (String line : tail) lines.put(line);
            }
            out.put("state", state)
               .put("alive", isAlive())
               .put("wantRunning", wantRunning)
               .put("provider", provider)
               .put("stableUrl", "tailscale-funnel".equals(provider))
               .put("loginUrl", loginUrl)
               .put("setupHint", setupHint)
               .put("funnelSetupPending", funnelSetupPending)
               .put("url", url)
               .put("verified", verified)
               .put("verifiedAt", verifiedAt)
               .put("mcpUrl", mcpUrl())
               .put("restarts", restarts)
               .put("startedAt", startedAt)
               .put("lastError", lastError)
               .put("tail", lines);
        } catch (Exception ignored) {}
        return out;
    }

    public static String loginUrl() { return loginUrl; }

    public static String statusLine() {
        if (isAlive()) {
            return "Tunnel ChatGPT: ● hidup terverifikasi"
                    + ("tailscale-funnel".equals(provider)
                            ? " (URL stabil, tidak berputar)" : "")
                    + "\n" + mcpUrl();
        }
        if (wantRunning) {
            String s = "Tunnel ChatGPT: " + state + "…";
            if (!loginUrl.isEmpty()) {
                s += "\nLANGKAH SEKALI: tap Salin URL MCP (menyalin "
                        + "link login ini), buka di browser, login "
                        + "Tailscale, setujui node muse-manager. "
                        + "Sesudah itu tunggu status hidup URL stabil."
                        + "\n" + loginUrl;
            }
            if (!url.isEmpty()) s += "\n" + url + "/mcp-chatgpt";
            if (!setupHint.isEmpty()) s += "\n" + setupHint;
            if (!lastError.isEmpty()) s += "\n" + lastError;
            return s;
        }
        return "Tunnel ChatGPT: mati, tap Mulai Tunnel ChatGPT";
    }

    private static JSONObject fail(JSONObject out, Exception e) {
        try {
            out.put("ok", false).put("error",
                    e.getClass().getSimpleName() + ": " + e.getMessage());
        } catch (Exception ignored) {}
        return out;
    }
}
