package com.kerenpandi.musemanager;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Base64;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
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
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.json.JSONObject;

/**
 * Bridge HTTPS lokal: TLS dengan sertifikat self-signed yang dibuat di perangkat,
 * fingerprint ditampilkan di dashboard untuk pinning oleh klien. Server hanya
 * hidup saat pengguna menekan Start; semua endpoint (selain pairing berkode
 * sekali pakai) wajib Bearer token. Tidak ada HTTP polos, tidak ada shell.
 */
public final class AndroidControlBridge {
    public static final int PORT = 8765;
    private static AndroidControlBridge instance;

    private final Context context;
    private final BridgeAuditLogger audit;
    private final BridgeAuthentication auth;
    private final SecondaryDisplayManager displays;
    private final SecondaryInputController input;
    private final BridgeCommandRouter router;
    private volatile boolean running;
    private volatile SSLServerSocket serverSocket;
    private volatile Thread serverThread;
    private volatile String fingerprint = "";
    private volatile String lastError = "";
    private volatile String pairingCode = "";

    private AndroidControlBridge(Context context) {
        this.context = context.getApplicationContext();
        this.audit = new BridgeAuditLogger(this.context);
        this.auth = new BridgeAuthentication(this.context);
        this.displays = new SecondaryDisplayManager(this.context, audit);
        this.input = new SecondaryInputController(this.context, displays, audit);
        this.router = new BridgeCommandRouter(this, auth, audit);
    }

    public static synchronized AndroidControlBridge get(Context context) {
        if (instance == null) instance = new AndroidControlBridge(context);
        return instance;
    }

    public SecondaryDisplayManager displays() { return displays; }
    public SecondaryInputController input() { return input; }
    public BridgeAuditLogger audit() { return audit; }
    public boolean isRunning() { return running; }
    public String pairingCode() { return pairingCode; }
    public String fingerprint() { return fingerprint; }

    public synchronized JSONObject start() { return start(true); }

    synchronized JSONObject start(boolean createDisplay) {
        JSONObject out = new JSONObject();
        try {
            if (running) return statusJson().put("alreadyRunning", true);
            SSLContext ssl = buildTlsContext();
            SSLServerSocket socket = (SSLServerSocket) ssl.getServerSocketFactory().createServerSocket();
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(PORT), 8);
            serverSocket = socket;
            running = true;
            auth.ensureLocalToken(); pairingCode = "";
            serverThread = new Thread(this::acceptLoop, "muse-bridge-tls");
            serverThread.setDaemon(true);
            serverThread.start();
            if (createDisplay) displays.start();
            audit.log("bridge HTTPS start port=" + PORT + " pairing=otomatis lokal"); showWorkNotification();
            return statusJson();
        } catch (Exception e) {
            running = false;
            lastError = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
            audit.log("bridge start gagal: " + lastError);
            try { out.put("ok", false).put("error", lastError); } catch (Exception ignored) {}
            return out;
        }
    }

    /** Satu tap pengguna: bridge hidup, pairing otomatis, layar kedua aktif, Muse dibuka di sana. */
    public synchronized JSONObject startWork() {
        // Jangan buat layar dulu: tunggu UserService Shizuku supaya layar
        // dibuat shell (publik), bukan jalur aplikasi biasa (privat).
        JSONObject out = start(false);
        if (!running) return out;
        ShizukuHelper shizuku = ShizukuHelper.get(context, audit);
        shizuku.initListeners();
        if (shizuku.granted() && !shizuku.userServiceBound()) {
            // Ikat UserService dulu, baru buat layar kedua lewat shell.
            shizuku.bindUserService(() -> {
                synchronized (AndroidControlBridge.this) {
                    if (displays.isActive() && !displays.viaShizuku()) displays.stop();
                    JSONObject display = displays.start();
                    if (display.optBoolean("active")) displays.launch(context.getPackageName());
                    showWorkNotification();
                }
            });
            // Jaga-jaga bind lambat/gagal: sesudah 4 detik tetap coba jalur biasa.
            new Thread(() -> {
                try { Thread.sleep(4000); } catch (Exception ignored) {}
                synchronized (AndroidControlBridge.this) {
                    if (running && !displays.isActive()) {
                        JSONObject display = displays.start();
                        if (display.optBoolean("active")) displays.launch(context.getPackageName());
                        showWorkNotification();
                    }
                }
            }, "muse-bridge-display-fallback").start();
        } else {
            JSONObject display = displays.start();
            if (display.optBoolean("active")) {
                displays.launch(context.getPackageName());
            }
            showWorkNotification();
        }
        return statusJson();
    }

    public ShizukuHelper shizuku() {
        return ShizukuHelper.get(context, audit);
    }

    public synchronized void stop() {
        running = false;
        hideWorkNotification();
        pairingCode = "";
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        serverSocket = null;
        displays.stop();
        audit.log("bridge STOP, display dibersihkan");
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
        auth.revoke();
        pairingCode = running ? auth.beginPairing() : "";
        audit.log("pairing dicabut dari dashboard");
    }

    public JSONObject statusJson() {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("bridgeRunning", running);
            out.put("transport", "https_self_signed_pinning");
            out.put("port", PORT);
            out.put("certSha256Fingerprint", fingerprint);
            out.put("paired", auth.isPaired());
            out.put("pairingActive", auth.pairingActive());
            out.put("device", Build.MANUFACTURER + " " + Build.MODEL);
            out.put("androidApi", Build.VERSION.SDK_INT);
            out.put("shizuku", displays.shizukuStatus());
            out.put("secondaryDisplay", displays.status());
            out.put("input", input.status());
            out.put("lastError", lastError);
            out.put("claudeRuntimeIntegration", "not_verified_no_custom_tool_connector");
        } catch (Exception ignored) {}
        return out;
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
                    .setContentText(displays.isActive()
                            ? "Layar kedua aktif. Layar utama bebas kamu pakai."
                            : "Bridge aktif. Layar kedua belum aktif.")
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
                Thread worker = new Thread(() -> handle(client), "muse-bridge-client");
                worker.setDaemon(true);
                worker.start();
            } catch (Exception e) {
                if (running) audit.log("accept gagal: " + e.getMessage());
            }
        }
    }

    private void handle(SSLSocket client) {
        try {
            client.setSoTimeout(10_000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
            String requestLine = reader.readLine();
            if (requestLine == null) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String path = parts[1].split("\\?")[0];
            String authorization = null;
            int contentLength = 0;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                String lower = line.toLowerCase(Locale.US);
                if (lower.startsWith("authorization:")) authorization = line.substring(14).trim();
                if (lower.startsWith("content-length:")) {
                    contentLength = Math.min(16_384, Integer.parseInt(line.substring(15).trim()));
                }
            }
            StringBuilder bodyText = new StringBuilder();
            for (int i = 0; i < contentLength; i++) {
                int c = reader.read();
                if (c < 0) break;
                bodyText.append((char) c);
            }
            JSONObject body = bodyText.length() == 0 ? new JSONObject() : new JSONObject(bodyText.toString());
            String bearer = authorization != null && authorization.startsWith("Bearer ")
                    ? authorization.substring(7) : null;
            BridgeCommandRouter.Response response = router.route(method, path, bearer, body);
            byte[] payload = response.body.toString().getBytes(StandardCharsets.UTF_8);
            OutputStream out = client.getOutputStream();
            String head = "HTTP/1.1 " + response.code + " OK\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + payload.length + "\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.UTF_8));
            out.write(payload);
            out.flush();
        } catch (Exception e) {
            audit.log("request gagal: " + e.getClass().getSimpleName());
        } finally {
            try { client.close(); } catch (Exception ignored) {}
        }
    }

    // ---- TLS self-signed dibuat di perangkat; private key tidak pernah keluar perangkat ----
    private SSLContext buildTlsContext() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048, new SecureRandom());
        KeyPair pair = gen.generateKeyPair();
        byte[] certDer = selfSignedCertificate(pair);
        X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new java.io.ByteArrayInputStream(certDer));
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(cert.getEncoded());
        StringBuilder fp = new StringBuilder();
        for (byte b : digest) fp.append(String.format(Locale.US, "%02X:", b));
        fingerprint = fp.substring(0, fp.length() - 1);
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry("bridge", pair.getPrivate(), "bridge".toCharArray(),
                new java.security.cert.Certificate[]{cert});
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "bridge".toCharArray());
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), null, new SecureRandom());
        return ssl;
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
