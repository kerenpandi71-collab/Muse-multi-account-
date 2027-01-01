package com.kerenpandi.musemanager;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Looper;
import android.os.Process;
import android.system.Os;
import java.io.File;
import java.nio.charset.StandardCharsets;

/**
 * Proses daemon privileged bawaan Muse Manager. Dihidupkan aplikasi
 * lewat ADB Wireless Debugging sebagai app_process uid shell 2000
 * persis daemon ADB (tanpa root). Binder BridgeDaemonService diserahkan ke
 * aplikasi lewat broadcast eksplisit ber-token dan dikirim ulang
 * berkala supaya aplikasi restart/update langsung terhubung lagi.
 *
 * Protokol binder sama persis daemon service daemon ADB, jadi terminal daemon,
 * input, launch, terminal UID 2000, dan force-stop jalan tanpa
 * aplikasi daemon ADB sama sekali.
 */
public final class MuseDaemonMain {
    private static final String PKG = "com.kerenpandi.musemanager";
    private static final int SHELL_UID = 2000;
    private MuseDaemonMain() {}

    public static void main(String[] args) {
        try {
            run();
        } catch (Throwable e) {
            System.out.println("muse-daemon fatal: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            e.printStackTrace(System.out);
        }
    }

    private static void run() throws Exception {
        if (Process.myUid() != SHELL_UID) {
            System.out.println("muse-daemon menolak uid "
                    + Process.myUid() + ", wajib shell 2000 via ADB");
            return;
        }
        // Token diserahkan aplikasi lewat shell ADB ke file chmod 600;
        // dibaca sekali lalu dihapus.
        String token = readToken();
        try { Os.setsid(); } catch (Exception ignored) {}
        writePidFiles();
        System.out.println("muse-daemon hidup uid=" + Process.myUid()
                + " pid=" + Process.myPid()
                + " versi=" + MuseDaemon.DAEMON_VERSION);

        Looper.prepareMainLooper();
        Context systemContext = systemContext();
        Context appContext = systemContext.createPackageContext(PKG,
                Context.CONTEXT_INCLUDE_CODE
                        | Context.CONTEXT_IGNORE_SECURITY);
        BridgeDaemonService service = new BridgeDaemonService(appContext);

        // Kirim binder sekarang + berkala: aplikasi yang baru restart,
        // update, atau baru tap Mulai Kerja langsung menerima tanpa
        // daemon perlu dihidupkan ulang.
        Thread sender = new Thread(() -> {
            while (true) {
                try {
                    sendBinder(systemContext, service, token);
                } catch (Throwable e) {
                    System.out.println("muse-daemon kirim binder gagal: "
                            + e.getClass().getSimpleName() + ": "
                            + e.getMessage());
                }
                try { Thread.sleep(15_000); }
                catch (InterruptedException ignored) {}
            }
        }, "muse-daemon-binder-sender");
        sender.setDaemon(true);
        sender.start();
        Looper.loop();
    }

    private static String readToken() {
        File file = new File("/data/local/tmp/muse-daemon.token");
        try {
            String token = new String(java.nio.file.Files.readAllBytes(
                    file.toPath()), StandardCharsets.UTF_8).trim();
            //noinspection ResultOfMethodCallIgnored
            file.delete();
            return token;
        } catch (Exception ignored) {
            return "";
        }
    }

    private static void writePidFiles() {
        writeFile("/data/local/tmp/muse-manager-daemon.pid",
                String.valueOf(Process.myPid()));
        writeFile("/data/local/tmp/muse-manager-daemon.version",
                String.valueOf(MuseDaemon.DAEMON_VERSION));
    }

    private static void writeFile(String path, String value) {
        try {
            java.nio.file.Files.write(new File(path).toPath(),
                    value.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    private static Context systemContext() throws Exception {
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("systemMain").invoke(null);
        return (Context) activityThread.getMethod("getSystemContext")
                .invoke(thread);
    }

    private static void sendBinder(Context context,
                                   BridgeDaemonService service,
                                   String token) {
        Intent intent = new Intent(MuseDaemon.ACTION_BINDER);
        intent.setComponent(new ComponentName(PKG,
                PKG + ".BridgeBootReceiver"));
        intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
        Bundle extras = new Bundle();
        extras.putBinder("binder", service);
        extras.putString("token", token);
        extras.putInt("uid", Process.myUid());
        extras.putInt("version", MuseDaemon.DAEMON_VERSION);
        extras.putInt("pid", Process.myPid());
        intent.putExtras(extras);
        context.sendBroadcast(intent);
    }
}
