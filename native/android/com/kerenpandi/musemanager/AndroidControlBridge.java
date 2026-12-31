package com.kerenpandi.musemanager;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.util.Base64;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Bridge HTTPS lokal: TLS dengan sertifikat self-signed yang dibuat di perangkat,
 * fingerprint ditampilkan di dashboard untuk pinning oleh klien. Server hanya
 * hidup saat pengguna menekan Start; semua endpoint (selain pairing berkode
 * sekali pakai) wajib Bearer token. Tidak ada HTTP polos, tidak ada shell.
 */
public final class AndroidControlBridge {
    public static final int PORT = 8765;
    /**
     * Port khusus tunnel ChatGPT, HANYA 127.0.0.1 (tidak terlihat LAN/
     * Tailscale): tunnel HTTPS publik (ssh localhost.run dari
     * aplikasi, atau Secure MCP Tunnel) di HP yang sama
     * meneruskan HTTPS publik ke sini. Isinya hanya OAuth + MCP
     * ChatGPT, semua tool wajib token OAuth. Bukan server bebas.
     */
    public static final int CHATGPT_TUNNEL_PORT = 8766;
    private static AndroidControlBridge instance;

    private final Context context;
    private final BridgeAuditLogger audit;
    private final BridgeAuthentication auth;
    private final BridgeDisplayPool displays;
    private final SecondaryInputController input;
    private final BridgeCommandRouter router;
    private volatile boolean running;
    private volatile SSLServerSocket serverSocket;
    private volatile java.net.ServerSocket chatgptSocket;
    private volatile Thread serverThread;
    private volatile String fingerprint = "";
    private volatile String tlsSource = "";
    private volatile String tlsError = "";
    private volatile String lastError = "";
    private volatile String pairingCode = "";

    private AndroidControlBridge(Context context) {
        this.context = context.getApplicationContext();
        this.audit = new BridgeAuditLogger(this.context);
        this.auth = new BridgeAuthentication(this.context);
        this.displays = new BridgeDisplayPool(this.context, audit);
        this.input = new SecondaryInputController(this.context, displays, audit);
        this.router = new BridgeCommandRouter(this, auth, audit);
    }

    public static synchronized AndroidControlBridge get(Context context) {
        if (instance == null) instance = new AndroidControlBridge(context);
        return instance;
    }

    public Context context() { return context; }
    public BridgeDisplayPool displays() { return displays; }
    public SecondaryInputController input() { return input; }
    public BridgeAuditLogger audit() { return audit; }
    public boolean isRunning() { return running; }
    public String pairingCode() { return pairingCode; }
    public long pairingRemainingMs() { return auth.pairingRemainingMs(); }
    public String lastPairFailReason() { return auth.lastPairFailReason(); }
    public int pairingAttemptsLeft() { return auth.pairingAttemptsLeft(); }
    public String fingerprint() { return fingerprint; }
    public String tlsSource() { return tlsSource; }
    public String tlsError() { return tlsError; }
    public String lastError() { return lastError; }

    // ---- Autostart sesudah restart ----
    private static final String AUTOSTART_PREFS = "muse_bridge_autostart";
    private volatile String bootNote = "";

    /** Dicatat tiap bridge hidup: sesudah restart hidup lagi sendiri. */
    public void rememberWasActive(boolean active) {
        try {
            // commit sinkron: flag autostart tidak boleh hilang saat
            // proses mati/restart (apply bisa belum ter-flush).
            context.getSharedPreferences(AUTOSTART_PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean("was_active", active).commit();
        } catch (Exception ignored) {}
    }

    public static boolean wasActiveBeforeRestart(Context context) {
        try {
            return context.getSharedPreferences(AUTOSTART_PREFS, Context.MODE_PRIVATE)
                    .getBoolean("was_active", false);
        } catch (Exception e) { return false; }
    }

    public void setBootNote(String note) { bootNote = note == null ? "" : note; }
    public String bootNote() { return bootNote; }

    public synchronized JSONObject start() { return start(true); }

    synchronized JSONObject start(boolean createDisplay) {
        JSONObject out = new JSONObject();
        try {
            if (running) return statusJson().put("alreadyRunning", true);
            // Soket sisa start gagal sebelumnya jangan mengunci port.
            try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
            serverSocket = null;
            SSLContext ssl = buildTlsContext();
            SSLServerSocket socket = (SSLServerSocket) ssl.getServerSocketFactory().createServerSocket();
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(PORT), 8);
            serverSocket = socket;
            running = true;
            auth.ensureLocalToken(); pairingCode = auth.beginPairing();
            serverThread = new Thread(this::acceptLoop, "muse-bridge-tls");
            serverThread.setDaemon(true);
            serverThread.start();
            startChatGptTunnelListener();
            // Layar dibuat malas per agent (maks 4), bukan saat start.
            rememberWasActive(true);
            lastError = "";
            audit.log("bridge HTTPS start port=" + PORT + " tls=" + tlsSource
                    + " agent=" + auth.agentCount()
                    + " pairing=kode tampil di panel"); showWorkNotification();
            // SSH yang sebelumnya aktif hidup lagi sendiri; STOP SSH
            // eksplisit pengguna tetap dihormati (flag was_active mati).
            BridgeSsh.autostartIfWasActive(this, audit);
            // Tunnel ChatGPT yang sebelumnya nyala hidup lagi sendiri
            // sesudah update/restart; URL Funnel tetap sama.
            BridgeChatGptTunnel.autostartIfWasActive(context, audit);
            startWorkService();
            return statusJson();
        } catch (Throwable e) {
            running = false;
            lastError = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
            audit.log("bridge start gagal: " + lastError);
            try { out.put("ok", false).put("error", lastError); } catch (Exception ignored) {}
            return out;
        }
    }

    /**
     * Upgrade layar ke jalur Shizuku begitu UserService terikat/terikat
     * ulang. Satu Runnable yang sama didaftarkan sekali (dedupe di
     * ShizukuHelper), jadi rebind sesudah update/restart otomatis
     * meng-upgrade layar privat fallback tanpa Mulai Kerja ulang.
     */
    private final Runnable upgradeDisplayOnBound = this::upgradeDisplayOnBound;

    private void upgradeDisplayOnBound() {
        try {
            if (!running) return;
            // Upgrade hanya layar yang sudah teralokasi ke agent;
            // layar kosong tidak dibuat (malas, hemat RAM).
            displays.upgradeOnBound();
            showWorkNotification();
        } catch (Throwable e) {
            lastError = "upgrade layar gagal: " + e.getClass().getSimpleName()
                    + ": " + String.valueOf(e.getMessage());
            audit.log(lastError);
        }
    }

    /** Satu tap: bridge hidup, kode pairing tampil sekali, layar kedua aktif. Tanpa aplikasi tambahan. */
    public synchronized JSONObject startWork() {
        JSONObject out = start(false);
        if (!running) return out;
        ShizukuHelper shizuku = ShizukuHelper.get(context, audit);
        shizuku.initListeners();
        // Bind/retry UserService; callback upgrade meng-upgrade layar
        // teralokasi begitu terikat. Layar sendiri dibuat malas saat
        // agent pertama butuh (maks 4, satu per agent).
        shizuku.bindUserService(upgradeDisplayOnBound);
        showWorkNotification();
        return statusJson();
    }

    public ShizukuHelper shizuku() {
        return ShizukuHelper.get(context, audit);
    }

    public synchronized void stop() {
        running = false;
        // STOP dari pengguna/agent = jangan hidup sendiri sesudah restart.
        rememberWasActive(false);
        try {
            context.stopService(new Intent(context, BridgeWorkService.class));
        } catch (Exception ignored) {}
        hideWorkNotification();
        pairingCode = "";
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        serverSocket = null;
        try { if (chatgptSocket != null) chatgptSocket.close(); } catch (Exception ignored) {}
        chatgptSocket = null;
        BridgeSsh.stop(context, audit, false);
        displays.stopAll("STOP bridge");
        audit.log("bridge STOP, semua layar dibersihkan");
    }

    void stopFromCommand() {
        new Thread(this::stop, "muse-bridge-stop").start();
    }

    public synchronized String newPairingCode() {
        pairingCode = auth.beginPairing();
        audit.log("kode pairing baru dibuat dari dashboard");
        return pairingCode;
    }

    public synchronized void revokePairing() {
        displays.stopAll("semua pairing dicabut");
        auth.revoke();
        pairingCode = running ? auth.beginPairing() : "";
        audit.log("semua agent dicabut dari dashboard");
    }

    public org.json.JSONArray agentsJson() { return auth.agentsJson(); }
    public int agentCount() { return auth.agentCount(); }
    public int maxAgents() { return BridgeAuthentication.MAX_AGENTS; }

    public synchronized void revokeAgent(int id) {
        String name = auth.revokeAgent(id);
        if (name != null) {
            // Layar agent yang dicabut dilepas; layar agent lain utuh.
            // Di thread sendiri: menunggu operasi layar itu selesai
            // tidak boleh membekukan panel.
            String key = "agent:" + id;
            new Thread(() -> displays.stopAgent(key, name,
                    "identitas dicabut"), "muse-revoke-display").start();
            audit.log(name + " dicabut dari dashboard, layarnya dilepas");
        }
    }

    /** Bebaskan semua layar dari panel; bridge tetap jalan. */
    public void forceReleaseScreenLock() {
        new Thread(() -> displays.stopAll("dibebaskan pengguna dari panel"),
                "muse-release-displays").start();
        audit.log("semua layar dibebaskan pengguna dari panel");
    }

    /** STOP satu layar dari panel; layar lain + bridge tetap jalan. */
    public void stopDisplaySlot(int slot) {
        new Thread(() -> displays.stopSlot(slot, "STOP dari panel"),
                "muse-stop-display-" + slot).start();
    }

    /** Alamat IPv4 perangkat (Tailscale/Wi-Fi) buat instruksi agent lain. */
    public java.util.List<String> hostAddresses() {
        java.util.List<String> out = new ArrayList<>();
        try {
            java.util.Enumeration<java.net.NetworkInterface> ifaces =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                java.net.NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress addr = addrs.nextElement();
                    if (addr instanceof java.net.Inet4Address && !addr.isLoopbackAddress()) {
                        out.add(addr.getHostAddress());
                    }
                }
            }
        } catch (Exception ignored) {}
        // Tailscale (100.x) paling depan: itu jalur agent dari luar rumah.
        Collections.sort(out, (a, b) -> Boolean.compare(
                !a.startsWith("100."), !b.startsWith("100.")));
        return out;
    }

    public JSONObject statusJson() {
        return statusJson(null);
    }

    public JSONObject statusJson(BridgeAuthentication.Identity caller) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("bridgeRunning", running);
            out.put("transport", "https_self_signed_pinning");
            out.put("port", PORT);
            out.put("certSha256Fingerprint", fingerprint);
            out.put("fingerprint", fingerprint);
            out.put("tlsSource", tlsSource);
            out.put("tlsError", tlsError);
            out.put("identityPersistent", true);
            out.put("persistentIdentityCount", auth.persistentIdentityCount());
            out.put("paired", auth.isPaired());
            out.put("agents", auth.agentsJson());
            out.put("agentCount", auth.agentCount());
            out.put("maxAgents", BridgeAuthentication.MAX_AGENTS)
                    .put("agentLimit", "tanpa_batas")
                    .put("authMode", "ed25519_persisten_challenge");
            String callerKey = caller == null ? null : caller.key;
            String callerName = caller == null ? "" : caller.name;
            out.put("screenLock", displays.screenLockJson(callerKey));
            JSONObject pool = displays.poolStatusJson(callerKey, callerName);
            out.put("displays", pool.optJSONArray("displays"));
            out.put("maxDisplays", pool.optInt("maxDisplays"));
            out.put("activeDisplays", pool.optInt("activeDisplays"));
            out.put("displayQueue", pool.optJSONArray("queue"));
            out.put("mySlot", pool.optInt("mySlot"));
            out.put("myDisplayId", pool.optInt("myDisplayId"));
            out.put("displayId", pool.optInt("displayId"));
            out.put("queued", pool.optBoolean("queued"));
            out.put("queuePosition", pool.optInt("queuePosition"));
            out.put("autostartAfterRestart", wasActiveBeforeRestart(context));
            out.put("bootNote", bootNote);
            out.put("pairingActive", auth.pairingActive());
            out.put("pairingRemainingMs", auth.pairingRemainingMs());
            out.put("pairingAttemptsLeft", auth.pairingAttemptsLeft());
            out.put("lastPairFailReason", auth.lastPairFailReason());
            out.put("device", Build.MANUFACTURER + " " + Build.MODEL);
            out.put("androidApi", Build.VERSION.SDK_INT);
            out.put("shizuku", displays.shizukuStatus());
            // Kompat klien lama: secondaryDisplay = layar agent pemanggil
            // sendiri (panel tanpa agent = layar utama aktif).
            out.put("secondaryDisplay", caller == null
                    ? displays.status()
                    : displays.callerStatusJson(callerKey, callerName));
            out.put("input", input.status());
            out.put("accessibility", BridgeAccessibilityService.statusJson(context));
            out.put("mcp", new JSONObject()
                    .put("endpoint", "/mcp")
                    .put("transport", "streamable_http_json_rpc")
                    .put("protocolVersion", BridgeMcp.PROTOCOL_VERSION)
                    .put("auth", "Bearer token sesi identitas ed25519"));
            out.put("chatgpt", new JSONObject()
                    .put("endpoint", "/mcp-chatgpt")
                    .put("auth", "oauth2_pkce_kode_pairing")
                    .put("tools", "terbatas_tanpa_stop_ssh_install")
                    .put("tunnelLocal", "http://127.0.0.1:"
                            + CHATGPT_TUNNEL_PORT + "/mcp-chatgpt")
                    .put("tunnelBind", "127.0.0.1_saja")
                    .put("tunnel", BridgeChatGptTunnel.statusJson()));
            out.put("ssh", BridgeSsh.statusJson(context));
            out.put("update", BridgeUpdateManager.pendingInfo(context));
            out.put("lastError", lastError);
            out.put("claudeRuntimeIntegration", "not_verified_no_custom_tool_connector");
        } catch (Exception ignored) {}
        return out;
    }

    /** Daftar aplikasi launcher terinstall: nama tampil + package, urut nama. */
    public JSONObject appsJson() {
        // Jalur utama: UserService shell (visibilitas paket penuh).
        try {
            String shell = ShizukuHelper.get(context, audit).appsViaService();
            if (shell != null && !shell.isEmpty()) {
                JSONObject parsed = new JSONObject(shell);
                if (parsed.optBoolean("ok")) return parsed;
            }
        } catch (Exception ignored) {}
        JSONObject out = new JSONObject();
        try {
            PackageManager pm = context.getPackageManager();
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
            out.put("ok", true);
            out.put("source", "app_query_visibility_limited");
            out.put("count", arr.length());
            out.put("apps", arr);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", "daftar aplikasi gagal: " + e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    /**
     * Teks/tombol layar kedua. Jalur utama aksesibilitas resmi (node persis,
     * hanya jendela display kedua); fallback uiautomator Shizuku terverifikasi.
     */
    public JSONObject uiJson(BridgeDisplayPool.Session session) {
        JSONObject out = new JSONObject();
        try {
            SecondaryDisplayManager manager = session == null
                    ? null : session.manager;
            if (manager == null || !manager.isActive()) {
                out.put("ok", false).put("error", "layar agent ini belum aktif");
                return out;
            }
            if (BridgeAccessibilityService.connected()) {
                JSONObject a11y = BridgeAccessibilityService.uiJson(
                        context, manager.displayId());
                if (a11y.optBoolean("ok")) return a11y;
                audit.log("ui aksesibilitas belum terbukti, fallback uiautomator: "
                        + a11y.optString("error", "?"));
            }
            String shell = ShizukuHelper.get(context, audit).uiViaService(
                    manager.launchedPackage(),
                    SecondaryDisplayManager.WIDTH,
                    SecondaryDisplayManager.HEIGHT, session.slot);
            if (shell != null && !shell.isEmpty()) {
                JSONObject parsed = new JSONObject(shell);
                parsed.put("displayId", manager.displayId());
                parsed.put("slot", session.slot);
                return parsed;
            }
            out.put("ok", false);
            out.put("displayId", manager.displayId());
            out.put("slot", session.slot);
            out.put("error", "teks UI tidak tersedia: UserService Shizuku belum terikat; "
                    + "pakai GET /v1/screen.jpg buat melihat layar kamu");
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) {}
        }
        return out;
    }

    /**
     * OCR hemat: tesseract dari Termux (unduh-saat-diminta), tanpa
     * membengkakkan APK. Screenshot layar kedua ditulis ke home Termux,
     * dibaca tesseract, file dihapus sesudahnya.
     */
    public JSONObject ocrJson(BridgeDisplayPool.Session session) {
        JSONObject out = new JSONObject();
        try {
            SecondaryDisplayManager manager = session == null
                    ? null : session.manager;
            if (manager == null || !manager.isActive()) {
                return out.put("ok", false).put("error", "layar agent ini belum aktif");
            }
            if (!BridgeTermux.isInstalled(context)) {
                return out.put("ok", false).put("error",
                        "OCR butuh Termux aktif + paket tesseract. Aktifkan Termux "
                        + "di panel, lalu di terminal: pkg install tesseract");
            }
            byte[] shot = manager.screenBytes(true, true);
            if (shot == null) {
                return out.put("ok", false).put("error", "belum ada frame layar kedua");
            }
            // File OCR per slot: agent paralel tidak saling menimpa.
            java.io.File img = new java.io.File(BridgeTermux.homeDir(context),
                    ".muse-ocr-" + session.slot + ".png");
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(img)) {
                fos.write(shot);
            }
            // Sekali pasang otomatis: mirror lama (ustc) mati/lambat,
            // ganti resmi packages.termux.dev, pkg install tesseract.
            // Panggilan OCR pertama bisa beberapa menit, sesudahnya cepat.
            JSONObject result = BridgeTermux.runGuest(context, audit,
                    "if ! command -v tesseract >/dev/null 2>&1; then "
                            + "grep -q ustc $PREFIX/etc/apt/sources.list 2>/dev/null && "
                            + "echo 'deb https://packages.termux.dev/apt/termux-main stable main' "
                            + "> $PREFIX/etc/apt/sources.list; "
                            + "pkg update -y >/dev/null 2>&1; "
                            + "pkg install -y tesseract >/dev/null 2>&1; fi; "
                            + "command -v tesseract >/dev/null 2>&1 || { echo __NO_TESSERACT__; exit 0; }; "
                            + "OMP_THREAD_LIMIT=1 KMP_AFFINITY=disabled tesseract ~/.muse-ocr-" + session.slot
                            + ".png stdout 2>/dev/null; rm -f ~/.muse-ocr-"
                            + session.slot + ".png",
                    300);
            String text = result.optString("output", "");
            if (text.contains("__NO_TESSERACT__")) {
                return out.put("ok", false).put("error",
                        "tesseract gagal dipasang otomatis (jaringan/mirror "
                        + "Termux); coba lagi, atau di terminal Termux: "
                        + "pkg install tesseract");
            }
            out.put("ok", result.optBoolean("ok"));
            out.put("source", "tesseract_termux");
            out.put("displayId", manager.displayId());
            out.put("slot", session.slot);
            out.put("text", text.trim());
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) {}
        }
        return out;
    }

    /** Laporan RAM; utama via Shizuku shell, fallback /proc/meminfo. */
    public JSONObject ramJson() {
        JSONObject out = new JSONObject();
        try {
            String shell = ShizukuHelper.get(context, audit).ramViaService();
            if (shell != null && !shell.isEmpty()) return new JSONObject(shell);
            long total = 0, avail = 0, free = 0, swapTotal = 0, swapFree = 0;
            String text = new String(java.nio.file.Files.readAllBytes(
                    java.nio.file.Paths.get("/proc/meminfo")),
                    java.nio.charset.StandardCharsets.UTF_8);
            for (String line : text.split("\n")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length < 2) continue;
                long v;
                try { v = Long.parseLong(parts[1]); } catch (Exception e) { continue; }
                if (line.startsWith("MemTotal:")) total = v;
                else if (line.startsWith("MemAvailable:")) avail = v;
                else if (line.startsWith("MemFree:")) free = v;
                else if (line.startsWith("SwapTotal:")) swapTotal = v;
                else if (line.startsWith("SwapFree:")) swapFree = v;
            }
            int pct = total > 0 ? (int) (avail * 100 / total) : 0;
            out.put("ok", true).put("source", "proc_meminfo_fallback")
               .put("totalKb", total).put("availableKb", avail).put("freeKb", free)
               .put("swapTotalKb", swapTotal).put("swapFreeKb", swapFree)
               .put("swapUsedKb", Math.max(0, swapTotal - swapFree))
               .put("availablePercent", pct)
               .put("kandas", pct < 15 || avail < 512 * 1024)
               .put("note", "daftar proses teratas butuh UserService Shizuku terikat");
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) {}
        }
        return out;
    }

    /** Foreground service penjaga proses; dipanggil sesudah bridge jalan. */
    private void startWorkService() {
        try {
            Intent service = new Intent(context, BridgeWorkService.class);
            service.putExtra("already_running", true);
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(service);
            else context.startService(service);
        } catch (Throwable e) {
            audit.log("foreground service gagal start: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private static final String CHANNEL = "muse_bridge_work";
    private static final int NOTIF_ID = 8765;

    private void showWorkNotification() {
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(
                        CHANNEL, "Muse layar kedua", NotificationManager.IMPORTANCE_LOW));
            }
            Intent stopIntent = new Intent(context, MuseWebActivity.class);
            stopIntent.putExtra("bridge_stop", true);
            stopIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent stopPi = PendingIntent.getActivity(context, 1, stopIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Intent openIntent = new Intent(context, MuseWebActivity.class);
            openIntent.putExtra("bridge_open", true);
            openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent openPi = PendingIntent.getActivity(context, 2, openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(context, CHANNEL)
                    : new Notification.Builder(context);
            Notification notification = builder
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("Muse sedang kerja")
                    .setContentText(!bootNote.isEmpty() ? bootNote
                            : displays.activeCount() > 0
                            ? displays.activeCount() + " layar agent aktif. "
                                    + "Layar utama bebas kamu pakai."
                            : "Bridge aktif. Layar agent dibuat saat dibutuhkan.")
                    .setOngoing(true)
                    .setContentIntent(openPi)
                    .addAction(android.R.drawable.ic_menu_close_clear_cancel, "STOP", stopPi)
                    .build();
            nm.notify(NOTIF_ID, notification);
        } catch (Exception ignored) {}
    }

    private void hideWorkNotification() {
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Exception ignored) {}
    }

    private void acceptLoop() {
        while (running) {
            try {
                SSLSocket client = (SSLSocket) serverSocket.accept();
                Thread worker = new Thread(() -> handle(client, false),
                        "muse-bridge-client");
                worker.setDaemon(true);
                worker.start();
            } catch (Exception e) {
                if (running) audit.log("accept gagal: " + e.getMessage());
            }
        }
    }

    /** Listener tunnel ChatGPT: loopback saja, gagal = bridge tetap jalan. */
    private void startChatGptTunnelListener() {
        try {
            try { if (chatgptSocket != null) chatgptSocket.close(); }
            catch (Exception ignored) {}
            java.net.ServerSocket socket = new java.net.ServerSocket();
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(
                    java.net.InetAddress.getByName("127.0.0.1"),
                    CHATGPT_TUNNEL_PORT), 8);
            chatgptSocket = socket;
            Thread t = new Thread(() -> {
                while (running && chatgptSocket == socket) {
                    try {
                        java.net.Socket client = socket.accept();
                        Thread worker = new Thread(
                                () -> handle(client, true),
                                "muse-chatgpt-tunnel");
                        worker.setDaemon(true);
                        worker.start();
                    } catch (Exception e) {
                        if (running && chatgptSocket == socket) {
                            audit.log("accept tunnel ChatGPT gagal: "
                                    + e.getMessage());
                        }
                    }
                }
            }, "muse-chatgpt-listener");
            t.setDaemon(true);
            t.start();
            audit.log("tunnel ChatGPT lokal 127.0.0.1:"
                    + CHATGPT_TUNNEL_PORT + " (OAuth wajib)");
        } catch (Exception e) {
            audit.log("tunnel ChatGPT lokal gagal start: " + e.getMessage()
                    + " (bridge utama tetap jalan)");
        }
    }

    private void handle(java.net.Socket client, boolean tunnelLocal) {
        try {
            client.setSoTimeout(10_000);
            BufferedInputStream in = new BufferedInputStream(client.getInputStream());
            String headerText = readHeaders(in);
            if (headerText == null) return;
            String[] lines = headerText.split("\r\n");
            if (lines.length == 0) return;
            String[] parts = lines[0].split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String rawTarget = parts[1];
            String path = rawTarget.split("\\?")[0];
            String query = rawTarget.contains("?")
                    ? rawTarget.substring(rawTarget.indexOf('?') + 1) : "";
            String authorization = null;
            String updateSha256 = null;
            String hostHeader = null;
            String forwardedHost = null;
            String forwardedProto = null;
            String contentType = "";
            long contentLength = 0;
            for (int i = 1; i < lines.length; i++) {
                String line = lines[i];
                String lower = line.toLowerCase(Locale.US);
                if (lower.startsWith("authorization:")) authorization = line.substring(14).trim();
                if (lower.startsWith("x-update-sha256:")) updateSha256 = line.substring(16).trim();
                if (lower.startsWith("host:")) hostHeader = line.substring(5).trim();
                if (lower.startsWith("x-forwarded-host:")) forwardedHost = line.substring(17).trim();
                if (lower.startsWith("x-forwarded-proto:")) forwardedProto = line.substring(18).trim();
                if (lower.startsWith("content-type:")) contentType = line.substring(13).trim().toLowerCase(Locale.US);
                if (lower.startsWith("content-length:")) {
                    contentLength = Long.parseLong(line.substring(15).trim());
                }
            }
            // Tunnel lokal hanya melayani OAuth + MCP ChatGPT.
            boolean tunnelPath = path.startsWith("/.well-known/")
                    || path.startsWith("/oauth/")
                    || "/mcp-chatgpt".equals(path);
            if (tunnelLocal && !tunnelPath) {
                byte[] payload = errorJson("endpoint tidak ada")
                        .toString().getBytes(StandardCharsets.UTF_8);
                OutputStream out404 = client.getOutputStream();
                out404.write(("HTTP/1.1 404 Not Found\r\n"
                        + "Content-Type: application/json\r\n"
                        + "Content-Length: " + payload.length
                        + "\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                out404.write(payload);
                out404.flush();
                return;
            }
            String bearer = authorization != null && authorization.startsWith("Bearer ")
                    ? authorization.substring(7) : null;
            BridgeCommandRouter.Response response;
            if ("POST".equals(method) && "/v1/update".equals(path)) {
                // Upload APK update mentah, wajib token agent penuh;
                // token ChatGPT (tools terbatas) tidak boleh update.
                BridgeAuthentication.Identity updateIdentity =
                        auth.verifyAgentIdentity(bearer);
                String updateAgent = updateIdentity == null
                        || updateIdentity.isChatGpt()
                        ? null : updateIdentity.name;
                if (updateAgent == null) {
                    audit.log("upload update tanpa token valid ditolak");
                    response = new BridgeCommandRouter.Response(401, errorJson("token tidak valid"));
                } else {
                    client.setSoTimeout(180_000);
                    audit.log("[" + updateAgent + "] upload update diterima");
                    JSONObject result = BridgeUpdateManager.receive(
                            context, in, contentLength, updateSha256, audit);
                    response = new BridgeCommandRouter.Response(
                            result.optBoolean("ok") ? 200 : 400, result);
                }
            } else {
                if ("/v1/terminal".equals(path) || "/mcp".equals(path)
                        || "/mcp-chatgpt".equals(path)) {
                    client.setSoTimeout(180_000);
                }
                int limit = path.startsWith("/mcp") ? 262_144 : 16_384;
                int bodyLength = (int) Math.max(0,
                        Math.min(limit, contentLength));
                byte[] bodyBytes = new byte[bodyLength];
                int offset = 0;
                while (offset < bodyLength) {
                    int read = in.read(bodyBytes, offset, bodyLength - offset);
                    if (read < 0) break;
                    offset += read;
                }
                String bodyText = new String(bodyBytes, 0, offset, StandardCharsets.UTF_8);
                JSONObject body = new JSONObject();
                // Query (OAuth authorize) lalu body form/JSON menimpa.
                parseFormInto(body, query);
                if (!bodyText.isEmpty()) {
                    if (contentType.contains(
                            "application/x-www-form-urlencoded")) {
                        parseFormInto(body, bodyText);
                    } else {
                        JSONObject json = new JSONObject(bodyText);
                        java.util.Iterator<String> keys = json.keys();
                        while (keys.hasNext()) {
                            String k = keys.next();
                            body.put(k, json.opt(k));
                        }
                    }
                }
                JSONObject meta = new JSONObject();
                String effectiveHost = forwardedHost != null
                        && !forwardedHost.isEmpty()
                        ? forwardedHost.split(",")[0].trim() : hostHeader;
                meta.put("host", effectiveHost == null
                        ? "localhost" : effectiveHost);
                // Listener tunnel hanya terjangkau lewat HTTPS publik
                // tunnel (atau loopback HP ini): issuer OAuth wajib
                // https walau tunnel tidak kirim X-Forwarded-Proto.
                meta.put("proto", forwardedProto != null
                        && !forwardedProto.isEmpty()
                        ? forwardedProto.split(",")[0].trim()
                        : "https");
                response = router.route(method, path, bearer, body, meta);
            }
            byte[] payload = response.binary != null ? response.binary
                    : response.body.toString().getBytes(StandardCharsets.UTF_8);
            OutputStream out = client.getOutputStream();
            StringBuilder headBuilder = new StringBuilder();
            headBuilder.append("HTTP/1.1 ").append(response.code)
                    .append(' ').append(reasonText(response.code))
                    .append("\r\nContent-Type: ").append(response.contentType)
                    .append("\r\nContent-Length: ").append(payload.length)
                    .append("\r\n");
            for (java.util.Map.Entry<String, String> header
                    : response.headers.entrySet()) {
                headBuilder.append(header.getKey()).append(": ")
                        .append(header.getValue()).append("\r\n");
            }
            headBuilder.append("Connection: close\r\n\r\n");
            String head = headBuilder.toString();
            out.write(head.getBytes(StandardCharsets.UTF_8));
            out.write(payload);
            out.flush();
        } catch (Exception e) {
            audit.log("request gagal: " + e.getClass().getSimpleName());
        } finally {
            try { client.close(); } catch (Exception ignored) {}
        }
    }

    private static String reasonText(int code) {
        switch (code) {
            case 200: return "OK";
            case 201: return "Created";
            case 302: return "Found";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 409: return "Conflict";
            default: return "Status";
        }
    }

    /** Parse query/form a=b&c=d ke JSON (nilai string). */
    private static void parseFormInto(JSONObject into, String encoded) {
        if (encoded == null || encoded.isEmpty()) return;
        for (String pair : encoded.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            try {
                String k = java.net.URLDecoder.decode(
                        eq < 0 ? pair : pair.substring(0, eq), "UTF-8");
                String v = eq < 0 ? "" : java.net.URLDecoder.decode(
                        pair.substring(eq + 1), "UTF-8");
                into.put(k, v);
            } catch (Exception ignored) {}
        }
    }

    /** Baca header HTTP mentah sampai CRLFCRLF tanpa menelan byte body biner. */
    private static String readHeaders(BufferedInputStream in) throws Exception {
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        int matched = 0;
        int b;
        while ((b = in.read()) >= 0) {
            header.write(b);
            if (header.size() > 16_384) return null;
            if ((matched == 0 || matched == 2) && b == '\r') matched++;
            else if ((matched == 1 || matched == 3) && b == '\n') {
                matched++;
                if (matched == 4) break;
            } else {
                matched = b == '\r' ? 1 : 0;
            }
        }
        if (header.size() == 0) return null;
        return new String(header.toByteArray(), StandardCharsets.UTF_8);
    }

    private static JSONObject errorJson(String message) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            out.put("error", message);
        } catch (Exception ignored) {}
        return out;
    }

    // ---- TLS self-signed persisten di Android Keystore ----
    // Kunci+sertifikat dibuat sekali, dipakai selamanya lintas update/
    // restart, jadi fingerprint pinning klien tidak berubah lagi.
    private static final String TLS_PREFS = "muse_bridge_tls";
    private static final String TLS_ALIAS = "muse_bridge_tls_v2";
    private static final String TLS_FALLBACK_FILE = "muse_bridge_tls_fallback.p12";
    // Kata sandi PKCS12 fallback: perlindungan nyata adalah file privat
    // sandbox aplikasi mode 0600 (hanya uid aplikasi). Kata sandi tetap
    // disengaja supaya file SELALU bisa dibuka lagi lintas restart/update;
    // kata sandi acak yang hilang = sertifikat baru = fingerprint berubah
    // = agent lama minta pairing lagi (bug yang diperbaiki di sini).
    private static final char[] TLS_FALLBACK_PASSWORD =
            "muse-bridge-tls-fallback-v1".toCharArray();

    /**
     * TLS persisten, fingerprint TIDAK BOLEH berubah lintas restart/update.
     *
     * Akar bug lama: kegagalan Keystore/handshake sesaat apa pun jatuh ke
     * sertifikat ephemeral BARU tiap start, fingerprint berganti, klien
     * pinning menolak, terlihat seperti pairing ulang.
     *
     * Sekarang: (1) Keystore dicoba ulang beberapa kali; (2) fallback
     * adalah keypair+sertifikat yang dibuat SEKALI lalu disimpan di file
     * privat aplikasi dan dipakai ulang selamanya, tidak pernah dibuat
     * ulang menimpa file yang ada; (3) sumber yang terakhir berhasil
     * dicatat commit() dan didahulukan start berikutnya, jadi fingerprint
     * tidak bolak-balik antara Keystore dan file. Alias lama tidak dihapus.
     */
    private SSLContext buildTlsContext() throws Exception {
        // v3.9: SATU sumber deterministik, tidak pernah berganti sumber.
        // Berganti sumber = fingerprint berganti = agent minta pairing lagi.
        // Urutan keputusan sekali seumur aplikasi:
        // 1) last_source tercatat -> sumber itu saja, gagal = fail-closed.
        // 2) belum tercatat tapi alias Keystore sudah ada -> Keystore saja
        //    (mempertahankan fingerprint yang sedang dipin klien).
        // 3) belum ada apa-apa -> file persisten dibuat sekali.
        String recorded = tlsPrefs().getString("last_source", "");
        boolean useFile;
        if ("file-fallback".equals(recorded)) useFile = true;
        else if ("keystore".equals(recorded)) useFile = false;
        else if (fallbackFile().isFile()) useFile = true;
        else {
            boolean aliasExists = false;
            try {
                KeyStore probe = KeyStore.getInstance("AndroidKeyStore");
                probe.load(null);
                aliasExists = probe.containsAlias(TLS_ALIAS);
            } catch (Exception ignored) {}
            useFile = !aliasExists;
        }
        Exception failure = null;
        // Sumber tercatat dicoba dulu. Bila sumber itu rusak permanen
        // (mis. pin fingerprint dari sertifikat ephemeral lama), bridge
        // TIDAK boleh brick selamanya: coba sumber persisten lain,
        // catat keras di log, fingerprint baru stabil sesudahnya.
        // Autentikasi agent tetap identitas ed25519, bukan pin TLS.
        for (int pass = 0; pass < 2; pass++) {
            boolean file = pass == 0 ? useFile : !useFile;
            for (int attempt = 1; attempt <= 3; attempt++) {
                try {
                    SSLContext ssl = file ? buildFileTlsContext()
                            : buildKeystoreTlsContext();
                    String source = file ? "file-fallback" : "keystore";
                    String pinned = tlsPrefs().getString("pinned_fingerprint", "");
                    if (!pinned.isEmpty() && !pinned.equals(fingerprint)) {
                        audit.log("TLS fingerprint berubah dari pin lama, "
                                + "pin diperbarui ke sertifikat persisten "
                                + source + " (agent tetap login ed25519, "
                                + "tanpa pairing ulang)");
                        tlsError = "fingerprint diperbarui, lihat log";
                    } else {
                        tlsError = "";
                    }
                    if (pass == 1) {
                        audit.log("TLS sumber tercatat gagal, pindah ke "
                                + source + " persisten supaya bridge tidak brick");
                    }
                    return rememberTlsSource(ssl, source);
                } catch (Exception e) {
                    failure = e;
                    tlsError = describe(e);
                    audit.log("TLS " + (file ? "file" : "Keystore")
                            + " percobaan " + attempt + "/3 gagal: " + tlsError);
                    if (attempt < 3) {
                        try { Thread.sleep(attempt * 500L); }
                        catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            }
        }
        throw new Exception("TLS persisten gagal dua sumber: "
                + describe(failure));
    }

    private android.content.SharedPreferences tlsPrefs() {
        return context.getSharedPreferences(TLS_PREFS, Context.MODE_PRIVATE);
    }

    private SSLContext rememberTlsSource(SSLContext ssl, String source) {
        tlsSource = source;
        try {
            tlsPrefs().edit()
                    .putString("last_source", source)
                    .putString("last_fingerprint", fingerprint)
                    .putString("pinned_fingerprint", fingerprint)
                    .commit();
        } catch (Exception ignored) {}
        return ssl;
    }

    private static String describe(Exception e) {
        return e == null ? "-"
                : e.getClass().getSimpleName() + ": "
                        + String.valueOf(e.getMessage());
    }

    private String fingerprintOf(java.security.cert.Certificate cert)
            throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(cert.getEncoded());
        StringBuilder fp = new StringBuilder();
        for (byte b : digest) fp.append(String.format(Locale.US, "%02X:", b));
        return fp.substring(0, fp.length() - 1);
    }

    private SSLContext buildKeystoreTlsContext() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        // Alias v1 lama TIDAK dihapus: bisa saja masih jadi fingerprint
        // yang dipin klien lama; menghapusnya tidak memperbaiki apa pun.
        if (!ks.containsAlias(TLS_ALIAS)) {
            android.security.keystore.KeyGenParameterSpec spec =
                    new android.security.keystore.KeyGenParameterSpec.Builder(
                            TLS_ALIAS,
                            android.security.keystore.KeyProperties.PURPOSE_SIGN
                                    | android.security.keystore.KeyProperties.PURPOSE_VERIFY
                                    | android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                            .setKeySize(2048)
                            .setDigests(android.security.keystore.KeyProperties.DIGEST_SHA256,
                                    android.security.keystore.KeyProperties.DIGEST_SHA384,
                                    android.security.keystore.KeyProperties.DIGEST_SHA512)
                            .setSignaturePaddings(
                                    android.security.keystore.KeyProperties.SIGNATURE_PADDING_RSA_PKCS1,
                                    android.security.keystore.KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                            .setEncryptionPaddings(
                                    android.security.keystore.KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)
                            .setCertificateSubject(new javax.security.auth.x500.X500Principal(
                                    "CN=Muse Bridge"))
                            .setCertificateSerialNumber(BigInteger.valueOf(1))
                            .setCertificateNotBefore(new Date(
                                    System.currentTimeMillis() - 86_400_000L))
                            .setCertificateNotAfter(new Date(
                                    System.currentTimeMillis()
                                            + 20L * 365 * 86_400_000L))
                            .build();
            KeyPairGenerator gen = KeyPairGenerator.getInstance(
                    android.security.keystore.KeyProperties.KEY_ALGORITHM_RSA,
                    "AndroidKeyStore");
            gen.initialize(spec);
            gen.generateKeyPair();
        }
        java.security.cert.Certificate cert = ks.getCertificate(TLS_ALIAS);
        if (cert == null) throw new Exception("sertifikat Keystore kosong");
        String fp = fingerprintOf(cert);
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(
                KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, null);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), null, new SecureRandom());
        selfTestHandshake(ssl);
        fingerprint = fp;
        audit.log("TLS Keystore persisten siap, handshake uji lolos");
        return ssl;
    }

    private static void syncDir(java.io.File dir) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(dir)) {
            in.getFD().sync();
        } catch (Exception ignored) {}
    }

    private java.io.File fallbackFile() {
        return new java.io.File(context.getFilesDir(), TLS_FALLBACK_FILE);
    }

    /**
     * Fallback persisten: muat PKCS12 yang sudah ada; buat hanya bila file
     * belum ada sama sekali. File ada tapi rusak/handshake gagal = lempar
     * error jujur, TIDAK menimpa dengan sertifikat baru.
     */
    private SSLContext buildFileTlsContext() throws Exception {
        java.io.File file = fallbackFile();
        java.io.File bakFile = new java.io.File(context.getFilesDir(),
                TLS_FALLBACK_FILE + ".bak");
        if (!file.isFile() && bakFile.isFile()) {
            java.nio.file.Files.copy(bakFile.toPath(), file.toPath());
            syncDir(context.getFilesDir());
            audit.log("TLS file-fallback dipulihkan dari cadangan");
        }
        KeyStore ks = KeyStore.getInstance("PKCS12");
        if (file.isFile()) {
            try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
                ks.load(in, TLS_FALLBACK_PASSWORD);
            }
        } else {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048, new SecureRandom());
            KeyPair pair = gen.generateKeyPair();
            byte[] certDer = selfSignedCertificate(pair);
            X509Certificate cert = (X509Certificate) CertificateFactory
                    .getInstance("X.509").generateCertificate(
                            new java.io.ByteArrayInputStream(certDer));
            ks.load(null, null);
            ks.setKeyEntry("bridge", pair.getPrivate(), TLS_FALLBACK_PASSWORD,
                    new java.security.cert.Certificate[]{cert});
            // Tulis atomik tmp+fsync+rename: crash di tengah tulis tidak
            // meninggalkan file setengah jadi yang memaksa sertifikat baru.
            java.io.File tmp = new java.io.File(
                    context.getFilesDir(), TLS_FALLBACK_FILE + ".tmp");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                ks.store(out, TLS_FALLBACK_PASSWORD);
                out.flush();
                out.getFD().sync();
            }
            tmp.setReadable(false, false); tmp.setReadable(true, true);
            tmp.setWritable(false, false); tmp.setWritable(true, true);
            if (!tmp.renameTo(file)) {
                throw new Exception("gagal menyimpan sertifikat fallback");
            }
            syncDir(context.getFilesDir());
            // Salinan cadangan identik: file utama rusak -> pulihkan dari
            // cadangan, bukan membuat sertifikat baru.
            try {
                java.io.File bak = new java.io.File(context.getFilesDir(),
                        TLS_FALLBACK_FILE + ".bak");
                java.nio.file.Files.copy(file.toPath(), bak.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                bak.setReadable(false, false); bak.setReadable(true, true);
                bak.setWritable(false, false); bak.setWritable(true, true);
                syncDir(context.getFilesDir());
            } catch (Exception ignored) {}
            audit.log("TLS file-fallback dibuat sekali, dipakai selamanya");
        }
        file.setReadable(false, false); file.setReadable(true, true);
        file.setWritable(false, false); file.setWritable(true, true);
        java.security.cert.Certificate cert = ks.getCertificate("bridge");
        if (cert == null) throw new Exception("sertifikat fallback kosong");
        String fp = fingerprintOf(cert);
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(
                KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, TLS_FALLBACK_PASSWORD);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), null, new SecureRandom());
        selfTestHandshake(ssl);
        fingerprint = fp;
        return ssl;
    }

    /** Uji handshake TLS loopback; gagal = lempar supaya fallback jalan, bukan EOF ke klien. */
    private void selfTestHandshake(SSLContext ssl) throws Exception {
        SSLServerSocket probe = (SSLServerSocket) ssl.getServerSocketFactory()
                .createServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress());
        probe.setSoTimeout(5000);
        final Exception[] serverError = new Exception[1];
        Thread server = new Thread(() -> {
            try (SSLSocket s = (SSLSocket) probe.accept()) {
                s.setSoTimeout(5000);
                s.startHandshake();
            } catch (Exception e) { serverError[0] = e; }
        }, "muse-tls-probe");
        server.setDaemon(true);
        server.start();
        try {
            SSLContext clientCtx = SSLContext.getInstance("TLS");
            clientCtx.init(null, new javax.net.ssl.TrustManager[]{
                    new javax.net.ssl.X509TrustManager() {
                        public void checkClientTrusted(X509Certificate[] c, String a) {}
                        public void checkServerTrusted(X509Certificate[] c, String a) {}
                        public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                    }}, new SecureRandom());
            try (SSLSocket client = (SSLSocket) clientCtx.getSocketFactory()
                    .createSocket(java.net.InetAddress.getLoopbackAddress(), probe.getLocalPort())) {
                client.setSoTimeout(5000);
                client.startHandshake();
            }
        } finally {
            try { probe.close(); } catch (Exception ignored) {}
            server.join(6000);
        }
        if (serverError[0] != null) throw serverError[0];
    }

    private byte[] selfSignedCertificate(KeyPair pair) throws Exception {
        byte[] algId = seq(oid(new int[]{1, 2, 840, 113549, 1, 1, 11}), nul());
        byte[] name = seq(set(seq(oid(new int[]{2, 5, 4, 3}), utf8("Muse Bridge"))));
        SimpleDateFormat fmt = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        long now = System.currentTimeMillis();
        byte[] validity = seq(utc(fmt.format(new Date(now - 86_400_000L))),
                utc(fmt.format(new Date(now + 10L * 365 * 86_400_000L))));
        byte[] serial = integer(new BigInteger(64, new SecureRandom()));
        byte[] version = explicit(0, integer(BigInteger.valueOf(2)));
        byte[] tbs = seq(version, serial, algId, name, validity, name, pair.getPublic().getEncoded());
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(pair.getPrivate());
        signer.update(tbs);
        byte[] signature = signer.sign();
        byte[] sigBits = new byte[signature.length + 1];
        System.arraycopy(signature, 0, sigBits, 1, signature.length);
        return seq(tbs, algId, tlv(0x03, sigBits));
    }

    private static byte[] tlv(int tag, byte[] content) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int len = content.length;
        if (len < 128) {
            out.write(len);
        } else {
            byte[] lenBytes = BigInteger.valueOf(len).toByteArray();
            int start = lenBytes[0] == 0 ? 1 : 0;
            out.write(0x80 | (lenBytes.length - start));
            out.write(lenBytes, start, lenBytes.length - start);
        }
        out.write(content);
        return out.toByteArray();
    }

    private static byte[] join(byte[]... parts) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part);
        return out.toByteArray();
    }

    private static byte[] seq(byte[]... parts) throws Exception { return tlv(0x30, join(parts)); }
    private static byte[] set(byte[]... parts) throws Exception { return tlv(0x31, join(parts)); }
    private static byte[] explicit(int tag, byte[] content) throws Exception { return tlv(0xA0 + tag, content); }
    private static byte[] nul() throws Exception { return tlv(0x05, new byte[0]); }
    private static byte[] utf8(String value) throws Exception { return tlv(0x0C, value.getBytes(StandardCharsets.UTF_8)); }
    private static byte[] utc(String value) throws Exception { return tlv(0x17, value.getBytes(StandardCharsets.US_ASCII)); }
    private static byte[] integer(BigInteger value) throws Exception { return tlv(0x02, value.toByteArray()); }

    private static byte[] oid(int[] arcs) throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(arcs[0] * 40 + arcs[1]);
        for (int i = 2; i < arcs.length; i++) {
            int value = arcs[i];
            if (value == 0) { body.write(0); continue; }
            byte[] stack = new byte[5];
            int pos = stack.length;
            while (value > 0) { stack[--pos] = (byte) (value & 0x7F); value >>= 7; }
            for (int j = pos; j < stack.length - 1; j++) stack[j] |= (byte) 0x80;
            body.write(stack, pos, stack.length - pos);
        }
        return tlv(0x06, body.toByteArray());
    }
}
