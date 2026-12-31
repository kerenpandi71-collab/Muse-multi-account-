package com.kerenpandi.musemanager;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.app.RemoteInput;
import android.os.Build;
import android.os.Bundle;

/**
 * Autostart sesudah restart (dan sesudah update aplikasi): bila Ruang Kerja
 * sebelumnya aktif dan pengguna tidak menekan STOP, bridge + layar kedua
 * hidup sendiri. Token agent persisten, jadi cukup Tailscale nyala —
 * tidak perlu kode pairing baru. Bila daemon ADB belum jalan sesudah restart,
 * service tetap menghidupkan bridge dan notifikasi/panel jujur soal
 * langkah satu tap Mulai Kerja.
 */
public final class BridgeBootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? "" : intent.getAction();
        if (MuseAdb.ACTION_PAIR_CODE.equals(action)) {
            // Kode pairing ADB dari notifikasi (pengguna di layar
            // Debugging nirkabel). Kode tidak dicatat di log/chat.
            Bundle results = RemoteInput.getResultsFromIntent(intent);
            CharSequence code = results == null ? null
                    : results.getCharSequence(MuseAdb.KEY_PAIR_CODE);
            if (code != null && code.length() >= 6) {
                AndroidControlBridge bridge = AndroidControlBridge.get(context);
                new Thread(() -> MuseDaemon.get(context, bridge.audit())
                        .pairWithCode(-1, code.toString().trim()),
                        "muse-adb-pair").start();
            }
            return;
        }
        if (MuseDaemon.ACTION_BINDER.equals(action)) {
            // Binder daemon bawaan Muse Manager (UID 2000).
            MuseDaemon.acceptBinder(context, intent);
            return;
        }
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        if (!AndroidControlBridge.wasActiveBeforeRestart(context)) return;
        try {
            Intent service = new Intent(context, BridgeWorkService.class);
            service.putExtra("from_boot",
                    Intent.ACTION_BOOT_COMPLETED.equals(action));
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(service);
            } else {
                context.startService(service);
            }
        } catch (Exception ignored) {
            // ROM menolak FGS dari boot: panel tetap jujur, pengguna tap
            // Mulai Kerja sekali. Jangan crash di receiver.
        }
    }
}
