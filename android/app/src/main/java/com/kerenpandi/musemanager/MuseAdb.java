package com.kerenpandi.musemanager;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;
import io.github.muntashirakon.adb.AbsAdbConnectionManager;
import io.github.muntashirakon.adb.AdbStream;
import io.github.muntashirakon.adb.android.AdbMdns;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Date;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Klien ADB bawaan Muse Manager (Wireless Debugging, tanpa root,
 * tanpa aplikasi pihak ketiga): pairing SPAKE2+TLS sekali lewat kode
 * 6 digit, sesudah itu auto-reconnect lewat mDNS tiap daemon mati/
 * restart, lalu daemon MuseDaemonMain dihidupkan sebagai shell
 * UID 2000 persis cara daemon ADB. Protokol ADB dari libadb-android
 * 3.1.1 (Apache-2.0, di-vendor di io.github.muntashirakon.adb).
 *
 * Kunci RSA + sertifikat self-signed persisten di file privat
 * aplikasi; pairing ulang hanya bila pengguna mencabutnya di
 * Pengaturan > Debugging nirkabel.
 */
public final class MuseAdb extends AbsAdbConnectionManager {
    public static final String ACTION_PAIR_CODE =
            "com.kerenpandi.musemanager.ADB_PAIR_CODE";
    public static final String KEY_PAIR_CODE = "pair_code";
    private static final String CHANNEL_ID = "muse-adb-pairing";
    private static final int NOTIF_ID = 4201;
    private static final String KEY_FILE = "adb_key.pkcs8";
    private static final String CERT_FILE = "adb_cert.der";
    private static final String PAIRED_FILE = "adb_paired";
    private static final String ENDPOINT_FILE = "adb_connect_endpoint";
    private volatile String lastConnectError = "";

    private final Context context;
    private final BridgeAuditLogger audit;
    private PrivateKey privateKey;
    private Certificate certificate;
    private volatile int pairingPort = -1;
    private volatile String pairingHost = "127.0.0.1";
    private volatile String lastPairError = "";
    private AdbMdns pairingMdns;
    private WifiManager.MulticastLock multicastLock;

    // mDNS butuh MulticastLock di banyak ROM (tanpa ini paket multicast
    // dibuang WiFi, port pairing tidak pernah ketemu). daemon ADB memegang
    // lock yang sama selama discovery. Refcount manual: pairing +
    // auto-connect bisa tumpang tindih.
    private int multicastRefs;
    synchronized void acquireMulticast() {
        try {
            if (multicastLock == null) {
                WifiManager wifi = (WifiManager) context
                        .getSystemService(Context.WIFI_SERVICE);
                if (wifi == null) return;
                multicastLock = wifi.createMulticastLock("muse-adb-mdns");
                multicastLock.setReferenceCounted(false);
            }
            if (!multicastLock.isHeld()) multicastLock.acquire();
            multicastRefs++;
        } catch (Exception e) {
            audit.log("adb: multicast lock gagal: " + e.getMessage());
        }
    }
    synchronized void releaseMulticast() {
        try {
            if (--multicastRefs <= 0) {
                multicastRefs = 0;
                if (multicastLock != null && multicastLock.isHeld()) {
                    multicastLock.release();
                }
            }
        } catch (Exception ignored) {}
    }

    public MuseAdb(Context context, BridgeAuditLogger audit) {
        this.context = context.getApplicationContext();
        this.audit = audit;
        setApi(Build.VERSION.SDK_INT);
        setTimeout(15, TimeUnit.SECONDS);
        setThrowOnUnauthorised(true);
    }

    public boolean wasPaired() {
        return new File(context.getFilesDir(), PAIRED_FILE).exists();
    }

    private void markPaired() {
        try (FileOutputStream out = new FileOutputStream(
                new File(context.getFilesDir(), PAIRED_FILE))) {
            out.write('1');
        } catch (Exception ignored) {}
    }

    @Override
    protected PrivateKey getPrivateKey() { ensureKeyPair(); return privateKey; }

    @Override
    protected Certificate getCertificate() { ensureKeyPair(); return certificate; }

    @Override
    protected String getDeviceName() { return "Muse Manager"; }

    private synchronized void ensureKeyPair() {
        if (privateKey != null && certificate != null) return;
        File keyFile = new File(context.getFilesDir(), KEY_FILE);
        File certFile = new File(context.getFilesDir(), CERT_FILE);
        try {
            if (keyFile.exists() && certFile.exists()) {
                byte[] keyBytes = java.nio.file.Files.readAllBytes(keyFile.toPath());
                privateKey = KeyFactory.getInstance("RSA").generatePrivate(
                        new PKCS8EncodedKeySpec(keyBytes));
                try (InputStream in = new java.io.FileInputStream(certFile)) {
                    certificate = CertificateFactory.getInstance("X.509")
                            .generateCertificate(in);
                }
                return;
            }
        } catch (Exception e) {
            audit.log("adb: kunci lama rusak, buat baru: " + e.getMessage());
        }
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048);
            KeyPair pair = gen.generateKeyPair();
            privateKey = pair.getPrivate();
            byte[] certDer = selfSignedCert(pair);
            certificate = CertificateFactory.getInstance("X.509")
                    .generateCertificate(new java.io.ByteArrayInputStream(certDer));
            try (FileOutputStream out = new FileOutputStream(keyFile)) {
                out.write(privateKey.getEncoded());
            }
            try (FileOutputStream out = new FileOutputStream(certFile)) {
                out.write(certDer);
            }
            audit.log("adb: kunci pairing baru dibuat (persisten)");
        } catch (Exception e) {
            throw new IllegalStateException("buat kunci ADB gagal", e);
        }
    }

    /**
     * Sertifikat X.509 self-signed DER dibangun manual (tanpa
     * BouncyCastle): TBSCertificate v3, sha256WithRSAEncryption,
     * CN=Muse Manager, berlaku 10 tahun.
     */
    private static byte[] selfSignedCert(KeyPair pair) throws Exception {
        RSAPublicKey pub = (RSAPublicKey) pair.getPublic();
        byte[] algId = seq(oid(1, 2, 840, 113549, 1, 1, 11), nul());
        byte[] name = seq(set(seq(oid(2, 5, 4, 3),
                utf8("Muse Manager"))));
        long now = System.currentTimeMillis();
        byte[] validity = seq(utcTime(new Date(now - 86400000L)),
                utcTime(new Date(now + 10L * 365 * 86400000L)));
        byte[] spki = seq(seq(oid(1, 2, 840, 113549, 1, 1, 1), nul()),
                bitString(seq(integer(pub.getModulus()),
                        integer(pub.getPublicExponent()))));
        byte[] tbs = seq(
                explicit(0, integer(BigInteger.valueOf(2))),
                integer(BigInteger.valueOf(now)),
                algId, name, validity, name, spki);
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(pair.getPrivate());
        sig.update(tbs);
        return seq(tbs, algId, bitString(sig.sign()));
    }

    private static byte[] der(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int len = content.length;
        if (len < 128) {
            out.write(len);
        } else if (len < 256) {
            out.write(0x81); out.write(len);
        } else {
            out.write(0x82); out.write(len >> 8); out.write(len & 0xff);
        }
        out.write(content, 0, len);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p, 0, p.length);
        return out.toByteArray();
    }

    private static byte[] seq(byte[]... parts) { return der(0x30, concat(parts)); }
    private static byte[] set(byte[]... parts) { return der(0x31, concat(parts)); }
    private static byte[] nul() { return new byte[]{0x05, 0x00}; }
    private static byte[] utf8(String s) {
        return der(0x0c, s.getBytes(StandardCharsets.UTF_8));
    }
    private static byte[] integer(BigInteger v) { return der(0x02, v.toByteArray()); }
    private static byte[] bitString(byte[] content) {
        return der(0x03, concat(new byte[]{0}, content));
    }
    private static byte[] explicit(int n, byte[] content) {
        return der(0xa0 + n, content);
    }
    private static byte[] oid(int... arcs) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(arcs[0] * 40 + arcs[1]);
        for (int i = 2; i < arcs.length; i++) {
            int v = arcs[i];
            int[] stack = new int[5];
            int n = 0;
            stack[n++] = v & 0x7f;
            v >>= 7;
            while (v > 0) { stack[n++] = 0x80 | (v & 0x7f); v >>= 7; }
            for (int j = n - 1; j >= 0; j--) body.write(stack[j]);
        }
        return der(0x06, body.toByteArray());
    }
    private static byte[] utcTime(Date d) {
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat(
                "yyMMddHHmmss'Z'", java.util.Locale.US);
        fmt.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return der(0x17, fmt.format(d).getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * Hidupkan daemon lewat ADB: auto-connect mDNS (port connect
     * berputar, dicari sendiri), tulis token daemon, spawn
     * app_process sebagai shell. Mengembalikan null bila perintah
     * terkirim; selain itu sebab gagal yang jujur buat panel.
     */
    /**
     * Sambung ADB buat spawn daemon. mDNS port connect terbukti
     * timeout berulang sesudah daemon mati (uji restart v6.6),
     * padahal pairing tersimpan dan port connect tidak berputar
     * selama Debugging nirkabel tidak dimatikan. Jadi: coba
     * endpoint connect terakhir yang persisten dulu (host mDNS +
     * 127.0.0.1), baru discovery mDNS sendiri yang menangkap dan
     * menyimpan endpoint-nya, dua putaran.
     */
    private boolean connectDaemonAdb() throws Exception {
        if (isConnected()) return true;
        String cached = readEndpoint();
        if (cached != null) {
            String[] parts = cached.split(":");
            if (parts.length == 2) {
                int port = Integer.parseInt(parts[1]);
                for (String host : new String[]{parts[0], "127.0.0.1"}) {
                    try {
                        setHostAddress(host);
                        if (connect(port) || isConnected()) {
                            audit.log("adb: sambung langsung endpoint "
                                    + "tersimpan ok");
                            lastConnectError = "";
                            return true;
                        }
                    } catch (io.github.muntashirakon.adb
                            .AdbPairingRequiredException e) {
                        throw e;
                    } catch (Exception e) {
                        lastConnectError = e.getClass().getSimpleName()
                                + ": " + e.getMessage();
                    }
                }
            }
        }
        // ROM ini juga membuka ADB TCP klasik 5555 di localhost.
        // Pakai hanya bila shell-nya persis UID 2000; root/UID lain
        // ditolak dan diputus, lalu lanjut mDNS Wireless Debugging.
        try {
            setHostAddress("127.0.0.1");
            if (connect(5555) || isConnected()) {
                String id = shell("id; echo MUSE_DAEMON_ID", 5_000);
                if (id.contains("uid=2000")) {
                    saveEndpoint("127.0.0.1", 5555);
                    audit.log("adb: sambung TCP localhost 5555 UID 2000 ok");
                    lastConnectError = "";
                    return true;
                }
                lastConnectError = "ADB TCP 5555 bukan shell UID 2000, ditolak";
                try { disconnect(); } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            lastConnectError = "ADB TCP 5555: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage();
            try { disconnect(); } catch (Exception ignored) {}
        }
        for (int round = 0; round < 2 && !isConnected(); round++) {
            AtomicReference<String> hostRef = new AtomicReference<>();
            AtomicInteger portRef = new AtomicInteger(-1);
            CountDownLatch found = new CountDownLatch(1);
            acquireMulticast();
            AdbMdns mdns = new AdbMdns(context,
                    AdbMdns.SERVICE_TYPE_TLS_CONNECT, (host, port) -> {
                        if (host != null && port > 0) {
                            hostRef.set(host.getHostAddress());
                            portRef.set(port);
                            found.countDown();
                        }
                    });
            try {
                mdns.start();
                if (!found.await(25, TimeUnit.SECONDS)) {
                    lastConnectError = "mDNS port connect tidak ketemu";
                    continue;
                }
            } finally {
                try { mdns.stop(); } catch (Exception ignored) {}
                releaseMulticast();
            }
            saveEndpoint(hostRef.get(), portRef.get());
            try {
                setHostAddress(hostRef.get());
                if (connect(portRef.get()) || isConnected()) {
                    lastConnectError = "";
                    return true;
                }
            } catch (io.github.muntashirakon.adb
                    .AdbPairingRequiredException e) {
                throw e;
            } catch (Exception e) {
                lastConnectError = e.getClass().getSimpleName()
                        + ": " + e.getMessage();
            }
        }
        return isConnected();
    }

    private String readEndpoint() {
        try {
            String s = new String(java.nio.file.Files.readAllBytes(
                    new File(context.getFilesDir(), ENDPOINT_FILE)
                            .toPath()), StandardCharsets.UTF_8).trim();
            return s.isEmpty() ? null : s;
        } catch (Exception e) {
            return null;
        }
    }

    private void saveEndpoint(String host, int port) {
        try (FileOutputStream out = new FileOutputStream(
                new File(context.getFilesDir(), ENDPOINT_FILE))) {
            out.write((host + ":" + port)
                    .getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    public String lastConnectError() { return lastConnectError; }

    public String spawnDaemon(String apkPath, String token) {
        String error = spawnDaemonOnce(apkPath, token);
        if (error != null && !"PAIRING_REQUIRED".equals(error)) {
            // Koneksi ADB basi (adbd restart/port berubah) terlihat
            // terhubung tapi stream ditolak "actively rejected":
            // putus total dan sambung ulang sekali, jangan macet
            // di koneksi mati yang sama tiap retry.
            audit.log("adb: spawn gagal (" + error
                    + "), putus koneksi basi dan coba lagi");
            try { disconnect(); } catch (Exception ignored) {}
            error = spawnDaemonOnce(apkPath, token);
        }
        return error;
    }

    /** Diagnostik daemon dari shell ADB buat status panel/bridge. */
    public String daemonDiag() {
        try {
            if (!connectDaemonAdb()) return "adb tidak terhubung";
            String out = shell("echo pid=$(cat "
                    + "/data/local/tmp/muse-manager-daemon.pid 2>/dev/null); "
                    + "tail -15 /data/local/tmp/muse-daemon.log 2>/dev/null; "
                    + "echo MUSE_DAEMON_DIAG", 10_000);
            String diag = out.replace("MUSE_DAEMON_DIAG", "")
                    .trim().replace('\n', ' ');
            return diag.length() > 500
                    ? diag.substring(diag.length() - 500) : diag;
        } catch (Exception e) {
            try { disconnect(); } catch (Exception ignored) {}
            return e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    /** Bunuh daemon lama yang hidup tapi binder-nya tidak diterima. */
    public void killDaemon() {
        try {
            if (!connectDaemonAdb()) return;
            shell("kill $(cat /data/local/tmp/muse-manager-daemon.pid) "
                    + "2>/dev/null; echo MUSE_DAEMON_KILLED", 10_000);
        } catch (Exception e) {
            audit.log("adb: bunuh daemon lama gagal: " + e.getMessage());
            try { disconnect(); } catch (Exception ignored) {}
        }
    }

    private String spawnDaemonOnce(String apkPath, String token) {
        try {
            if (!connectDaemonAdb()) {
                return "ADB belum terhubung (Debugging nirkabel mati?)"
                        + (lastConnectError.isEmpty() ? ""
                        : " — " + lastConnectError);
            }
            String script = "printf %s '" + token
                    + "' > /data/local/tmp/muse-daemon.token; "
                    + "chmod 600 /data/local/tmp/muse-daemon.token; "
                    + "PIDF=/data/local/tmp/muse-manager-daemon.pid; "
                    + "VERF=/data/local/tmp/muse-manager-daemon.version; "
                    + "if [ -f \"$PIDF\" ] && kill -0 $(cat \"$PIDF\") 2>/dev/null; then "
                    + "if [ \"$(cat \"$VERF\" 2>/dev/null)\" = \""
                    + MuseDaemon.DAEMON_VERSION + "\" ]; then echo MUSE_DAEMON_ALIVE; exit 0; fi; "
                    + "kill $(cat \"$PIDF\") 2>/dev/null; sleep 1; fi; "
                    // Path APK Android 15 berbentuk ~~hash==/.. :
                    // tanpa kutip, tilde di assignment shell
                    // mengembang jadi home dan CLASSPATH salah,
                    // daemon tidak pernah hidup.
                    + "setsid sh -c 'CLASSPATH=\"" + apkPath
                    + "\" exec app_process /system/bin "
                    + "com.kerenpandi.musemanager.MuseDaemonMain' "
                    + "</dev/null >>/data/local/tmp/muse-daemon.log 2>&1 & "
                    + "sleep 3; "
                    + "if [ -f \"$PIDF\" ] && kill -0 $(cat \"$PIDF\") "
                    + "2>/dev/null; then echo MUSE_DAEMON_STARTED; "
                    + "else echo MUSE_DAEMON_FAILED; "
                    + "tail -20 /data/local/tmp/muse-daemon.log; fi";
            String out = shell(script, 20_000);
            audit.log("adb: spawn daemon -> " + out.trim());
            if (out.contains("MUSE_DAEMON_STARTED")
                    || out.contains("MUSE_DAEMON_ALIVE")) return null;
            String diag = out.trim().replace('\n', ' ');
            if (diag.length() > 400) {
                diag = diag.substring(diag.length() - 400);
            }
            return "daemon tidak hidup sesudah spawn: " + diag;
        } catch (io.github.muntashirakon.adb.AdbPairingRequiredException e) {
            return "PAIRING_REQUIRED";
        } catch (Exception e) {
            return e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    /** Jalankan shell UID 2000 lewat ADB, baca sampai selesai/timeout. */
    public String shell(String command, long timeoutMs) throws Exception {
        AdbStream stream = openStream("shell:" + command);
        try {
            InputStream in = stream.openInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                int avail = in.available();
                if (avail > 0) {
                    int n = in.read(chunk, 0, Math.min(chunk.length, avail));
                    if (n < 0) break;
                    buf.write(chunk, 0, n);
                    String soFar = buf.toString(StandardCharsets.UTF_8.name());
                    if (soFar.contains("MUSE_DAEMON_STARTED")
                            || soFar.contains("MUSE_DAEMON_ALIVE")
                            || soFar.contains("MUSE_DAEMON_DIAG")
                            || soFar.contains("MUSE_DAEMON_KILLED")
                            || soFar.contains("MUSE_DAEMON_ID")) break;
                } else if (stream.isClosed()) {
                    break;
                } else {
                    Thread.sleep(50);
                }
            }
            return buf.toString(StandardCharsets.UTF_8.name());
        } finally {
            try { stream.close(); } catch (Exception ignored) {}
        }
    }

    /**
     * Pairing sekali: cari port pairing lewat mDNS, tampilkan
     * notifikasi berkotak kode (pengguna sedang di layar Debugging
     * nirkabel, kode 6 digit diketik di notifikasi persis daemon ADB).
     */
    public synchronized void startPairingDiscovery() {
        if (pairingMdns != null) {
            // Spawn daemon retry memanggil ini berulang; me-reset port +
            // restart NSD di tengah dialog pairing membuang hasil
            // discovery yang sudah ketemu.
            showPairingNotification();
            return;
        }
        pairingPort = -1;
        acquireMulticast();
        pairingMdns = new AdbMdns(context, AdbMdns.SERVICE_TYPE_TLS_PAIRING,
                (host, port) -> {
                    if (host != null && port > 0) {
                        pairingHost = host.getHostAddress();
                        pairingPort = port;
                        audit.log("adb: port pairing ditemukan via mDNS");
                        showPairingNotification();
                    }
                });
        pairingMdns.start();
        showPairingNotification();
    }

    public synchronized void stopPairingDiscovery() {
        if (pairingMdns != null) {
            try { pairingMdns.stop(); } catch (Exception ignored) {}
            pairingMdns = null;
            releaseMulticast();
        }
    }

    public int pairingPort() { return pairingPort; }

    public String lastPairError() { return lastPairError; }

    /** Pair dengan kode; port dari mDNS bila port<=0. Null = sukses. */
    public String pairWithCode(int port, String code) {
        String error;
        try {
            int usePort = port > 0 ? port : pairingPort;
            if (usePort <= 0) {
                // Kode sudah diketik = dialog pairing sedang terbuka dan
                // service _adb-tls-pairing sedang diiklankan; tunggu
                // discovery ketemu port-nya, jangan langsung gagal
                // (error lama ditelan receiver, notifikasi muter terus).
                startPairingDiscovery();
                long deadline = System.currentTimeMillis() + 25_000;
                while (pairingPort <= 0
                        && System.currentTimeMillis() < deadline) {
                    Thread.sleep(250);
                }
                usePort = pairingPort;
            }
            if (usePort <= 0) {
                error = "port pairing tidak ketemu via mDNS — pastikan "
                        + "WiFi nyala dan dialog kode pairing masih "
                        + "terbuka, lalu ketik kode barunya";
            } else if (!pair(pairingHost, usePort, code.trim())) {
                error = "pairing ditolak, kode salah/kedaluwarsa — "
                        + "buka dialog kode baru lalu ketik lagi";
                pairingPort = -1;
            } else {
                markPaired();
                stopPairingDiscovery();
                cancelPairingNotification();
                lastPairError = "";
                audit.log("adb: pairing berhasil, kunci tersimpan persisten");
                return null;
            }
        } catch (Exception e) {
            error = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        lastPairError = error;
        audit.log("adb: pairing gagal: " + error);
        // Notifikasi WAJIB diperbarui: RemoteInput menunjukkan spinner
        // sampai notifikasi diganti/dibatalkan.
        showPairingNotification();
        return error;
    }

    private void showPairingNotification() {
        try {
            NotificationManager nm = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(
                        CHANNEL_ID, "Pairing ADB Muse Manager",
                        NotificationManager.IMPORTANCE_HIGH));
            }
            Intent intent = new Intent(context, BridgeBootReceiver.class);
            intent.setAction(ACTION_PAIR_CODE);
            PendingIntent pi = PendingIntent.getBroadcast(context, 0, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | PendingIntent.FLAG_MUTABLE);
            RemoteInput remoteInput = new RemoteInput.Builder(KEY_PAIR_CODE)
                    .setLabel("Kode pairing 6 digit").build();
            Notification.Action action = new Notification.Action.Builder(
                    android.R.drawable.ic_dialog_info, "Masukkan kode", pi)
                    .addRemoteInput(remoteInput).build();
            Notification notif = new Notification.Builder(context,
                    Build.VERSION.SDK_INT >= 26 ? CHANNEL_ID : null)
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle("Pairing ADB Muse Manager (sekali)")
                    .setContentText(!lastPairError.isEmpty()
                            ? "Gagal: " + lastPairError
                            : pairingPort > 0
                            ? "Ketik kode 6 digit dari Debugging nirkabel di sini"
                            : "Buka Debugging nirkabel > Pasangkan dengan kode, lalu ketik kodenya di sini")
                    .setOngoing(true)
                    .addAction(action)
                    .build();
            nm.notify(NOTIF_ID, notif);
        } catch (Exception e) {
            audit.log("adb: notifikasi pairing gagal: " + e.getMessage());
        }
    }

    public void cancelPairingNotification() {
        try {
            NotificationManager nm = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Exception ignored) {}
    }
}
