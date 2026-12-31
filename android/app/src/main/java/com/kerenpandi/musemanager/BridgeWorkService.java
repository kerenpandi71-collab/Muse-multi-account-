package com.kerenpandi.musemanager;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;

/**
 * Foreground service penjaga Ruang Kerja: menghidupkan bridge + layar kedua
 * dan menjaga proses tetap hidup (termasuk sesudah restart lewat
 * BridgeBootReceiver). Token agent persisten di Keystore/prefs, jadi agent
 * yang sudah pairing cukup Tailscale nyala, tanpa kode baru.
 */
public final class BridgeWorkService extends Service {
    private static final String CHANNEL = "muse_bridge_work";
    private static final int NOTIF_ID = 8765;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        AndroidControlBridge bridge = AndroidControlBridge.get(this);
        boolean fromBoot = intent != null && intent.getBooleanExtra("from_boot", false);
        startForegroundCompat(bridge);
        if (bridge.isRunning()) {
            // Dipanggil panel sesudah bridge jalan: cukup jaga proses,
            // jangan startWork ulang / tunggu Shizuku lagi.
            return START_STICKY;
        }
        new Thread(() -> {
            // Shizuku sesudah restart sering belum jalan: coba beberapa kali
            // sebelum menyerah jujur. Bridge tetap hidup duluan supaya token
            // lama langsung bisa dipakai begitu Tailscale nyala.
            ShizukuHelper shizuku = ShizukuHelper.get(this, bridge.audit());
            shizuku.initListeners();
            // Daemon bawaan hidup sendiri sesudah restart lewat ADB
            // nirkabel (pairing sekali, auto-reconnect mDNS).
            MuseDaemon.get(this, bridge.audit()).ensureStarted();
            long[] waitsMs = fromBoot
                    ? new long[]{0, 15_000, 30_000, 60_000, 120_000}
                    : new long[]{0};
            for (long wait : waitsMs) {
                if (wait > 0) {
                    try { Thread.sleep(wait); } catch (Exception ignored) {}
                }
                if (shizuku.granted()) break;
            }
            boolean overlay = Build.VERSION.SDK_INT < 23
                    || Settings.canDrawOverlays(this);
            if (!shizuku.granted()) {
                bridge.setBootNote("Bridge hidup, daemon bawaan sedang "
                        + "dihidupkan lewat ADB nirkabel. Token agent lama "
                        + "tetap berlaku, tanpa kode baru.");
            } else if (!overlay) {
                bridge.setBootNote("Bridge hidup, izin tampil di atas aplikasi "
                        + "lain belum ada. Tap notifikasi ini buat mengizinkan. "
                        + "Token agent lama tetap berlaku.");
            } else {
                bridge.setBootNote("");
            }
            bridge.startWork();
            startForegroundCompat(bridge);
            bridge.audit().log("ruang kerja hidup via foreground service"
                    + (fromBoot ? " sesudah restart" : "")
                    + ", shizukuGranted=" + shizuku.granted()
                    + ", overlay=" + overlay);
        }, "muse-bridge-boot-start").start();
        return START_STICKY;
    }

    private void startForegroundCompat(AndroidControlBridge bridge) {
        try {
            NotificationManager nm = (NotificationManager)
                    getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(
                        CHANNEL, "Muse layar kedua", NotificationManager.IMPORTANCE_LOW));
            }
            Intent openIntent = new Intent(this, MuseWebActivity.class);
            openIntent.putExtra("bridge_open", true);
            openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent openPi = PendingIntent.getActivity(this, 2, openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, CHANNEL)
                    : new Notification.Builder(this);
            String note = bridge.bootNote();
            Notification notification = builder
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("Muse sedang kerja")
                    .setContentText(note.isEmpty()
                            ? "Ruang kerja aktif. Cukup Tailscale nyala, "
                                    + "tanpa kode pairing baru."
                            : note)
                    .setOngoing(true)
                    .setContentIntent(openPi)
                    .build();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ID, notification);
            }
        } catch (Exception e) {
            try { bridge.audit().log("foreground service gagal: " + e.getMessage()); }
            catch (Exception ignored) {}
        }
    }
}
