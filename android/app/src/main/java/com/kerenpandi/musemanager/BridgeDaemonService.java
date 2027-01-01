package com.kerenpandi.musemanager;

import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.input.InputManager;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.Display;
import android.graphics.Rect;
import android.content.ComponentName;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * daemon service daemon ADB: berjalan sebagai shell (uid 2000) / root sesuai cara
 * daemon ADB dimulai. Membuat layar kedua dan menyuntik input HANYA ke display
 * kedua yang dibuat di sini. Protokol Binder manual sederhana (tanpa AIDL).
 */
public final class BridgeDaemonService extends Binder {
    public static final int TX_CREATE_DISPLAY = 1;
    public static final int TX_RELEASE_DISPLAY = 2;
    public static final int TX_INJECT_MOTION = 3;
    public static final int TX_INJECT_KEY = 4;
    public static final int TX_STATUS = 5;
    public static final int TX_LAUNCH = 6;
    public static final int TX_APPS = 7;
    public static final int TX_UI = 8;
    public static final int TX_RAM = 9;
    public static final int TX_TERMINAL = 10;
    public static final int TX_TERMINAL_STOP = 11;
    public static final int TX_FORCE_STOP = 12;
    // Flag tersembunyi DisplayManager (tidak ada di SDK publik):
    // SUPPORTS_TOUCH=1<<6, SHOULD_SHOW_SYSTEM_DECORATIONS=1<<9, TRUSTED=1<<10.
    private static final int FLAG_SUPPORTS_TOUCH = 1 << 6;
    private static final int FLAG_ROTATES_WITH_CONTENT = 1 << 7;
    private static final int FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
    private static final int FLAG_SYSTEM_DECORATIONS = 1 << 9;
    private static final int FLAG_TRUSTED = 1 << 10;
    private static final int FLAG_TOUCH_FEEDBACK_DISABLED = 1 << 13;
    private static final int FLAG_OWN_FOCUS = 1 << 14;
    private volatile int lastFlags;
    private static final int TX_DESTROY = 16777115;

    private final Context context;

    /** Keadaan satu layar (slot 1..4) di proses shell ini. */
    private static final class SlotDisplay {
        VirtualDisplay virtualDisplay;
        int binderDisplayId = -1;
        int width = 720;
        int height = 1440;
        IBinder callback;
        String mode = "none";
        int displayId() {
            if (binderDisplayId > 0) return binderDisplayId;
            return virtualDisplay != null && virtualDisplay.getDisplay() != null
                    ? virtualDisplay.getDisplay().getDisplayId() : -1;
        }
    }

    private final java.util.Map<Integer, SlotDisplay> slotDisplays =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Object[] slotLocks = {new Object(), new Object(),
            new Object(), new Object()};
    private Object slotLock(int slot) {
        return slotLocks[Math.max(1, Math.min(4, slot)) - 1];
    }

    private SlotDisplay slotState(int slot) {
        SlotDisplay state = slotDisplays.get(slot);
        if (state == null) {
            state = new SlotDisplay();
            slotDisplays.put(slot, state);
        }
        return state;
    }
    // Jalur utama: VirtualDisplay binder daemon_public_trusted — tidak
    // terlihat di layar utama, Surface ImageReader host jadi mata,
    // jendela aksesibilitas display kedua terbaca. Overlay display
    // sistem (setting global overlay_display_devices) HANYA cadangan
    // opt-in eksplisit: jendela overlay-nya tampil di layar utama
    // (kotak Overlay #1 menutupi chat pengguna), jadi tidak pernah
    // dipakai otomatis. Isolasi layar utama mutlak.
    private int overlayDisplayId = -1;
    private int overlaySlot = -1;
    private String overlayOriginal;
    private VirtualDisplay mirrorDisplay;
    private IBinder mirrorToken;
    private volatile String displayMode = "none";
    public String displayMode() { return displayMode; }
    private String lastDiag = "";

    // Kebijakan IME display kedua: HIDE (2). Tanpa ini fokus kolom
    // teks di virtual display mencuri IME dari layar utama, keyboard
    // pengguna muncul-hilang (flicker) saat agent kerja. Policy hide
    // membuat IME tidak pernah tampil untuk display ini; teks agent
    // masuk lewat ACTION_SET_TEXT paste, bukan keyboard. IME utama
    // (Gboard) tidak diubah sama sekali.
    private String applyImeHidePolicy(int displayId) {
        if (displayId <= 0) return "imePolicy=skip-id";
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) sm.getMethod("getService", String.class)
                    .invoke(null, "window");
            if (binder == null) return "imePolicy=gagal-binder-null";
            Class<?> stub = Class.forName("android.view.IWindowManager$Stub");
            Object wm = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
            java.lang.reflect.Method m = wm.getClass().getMethod(
                    "setDisplayImePolicy", int.class, int.class);
            // Terapkan + baca balik: v3.3 mengklaim hide-ok tanpa bukti
            // policy benar-benar diterima ROM, flicker tetap terjadi.
            int readback = -1;
            for (int attempt = 0; attempt < 3 && readback != 2; attempt++) {
                m.invoke(wm, displayId, 2); // DISPLAY_IME_POLICY_HIDE
                try {
                    Object v = wm.getClass().getMethod(
                            "getDisplayImePolicy", int.class)
                            .invoke(wm, displayId);
                    readback = v instanceof Number
                            ? ((Number) v).intValue() : -1;
                } catch (Throwable ignored) { readback = -2; }
                if (readback != 2) {
                    try { Thread.sleep(120); } catch (Exception ignored) {}
                }
            }
            return readback == 2 ? "imePolicy=hide-terverifikasi"
                    : "imePolicy=hide-belum-terverifikasi-readback=" + readback;
        } catch (Throwable e) {
            Throwable cause = e instanceof java.lang.reflect.InvocationTargetException
                    && ((java.lang.reflect.InvocationTargetException) e).getCause() != null
                    ? ((java.lang.reflect.InvocationTargetException) e).getCause() : e;
            return "imePolicy=gagal-" + cause.getClass().getSimpleName()
                    + ":" + String.valueOf(cause.getMessage());
        }
    }

    private int slotOfDisplay(int displayId) {
        for (int slot = 1; slot <= 4; slot++) {
            if (currentDisplayId(slot) == displayId) return slot;
        }
        return 1;
    }

    private int currentDisplayId(int slot) {
        if (overlaySlot == slot && overlayDisplayId > 0) {
            return overlayDisplayId;
        }
        SlotDisplay state = slotDisplays.get(slot);
        return state == null ? -1 : state.displayId();
    }

    /** Layar aktif pertama (status/RAM lama). */
    private int currentDisplayId() {
        for (int slot = 1; slot <= 4; slot++) {
            int id = currentDisplayId(slot);
            if (id > 0) return id;
        }
        return -1;
    }

    /** displayId ini salah satu layar kita? Input selain itu ditolak. */
    private boolean isOurDisplay(int displayId) {
        if (displayId <= 0) return false;
        for (int slot = 1; slot <= 4; slot++) {
            if (currentDisplayId(slot) == displayId) return true;
        }
        return false;
    }

    public BridgeDaemonService(Context context) {
        this.context = context;
    }

    public BridgeDaemonService() {
        this.context = null;
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
            throws RemoteException {
        // Hanya aplikasi Muse Manager sendiri yang boleh memakai
        // binder ini (daemon bawaan maupun daemon service daemon ADB).
        int caller = Binder.getCallingUid();
        if (caller != appUid() && caller != 2000 && caller != 0) {
            return false;
        }
        try {
            switch (code) {
                case TX_CREATE_DISPLAY: {
                    Surface surface = data.readParcelable(Surface.class.getClassLoader());
                    int width = data.readInt();
                    int height = data.readInt();
                    int dpi = data.readInt();
                    // Opt-in overlay hanya bila pemanggil eksplisit minta;
                    // host sekarang selalu kirim 0 (isolasi layar utama).
                    boolean allowOverlay = data.dataAvail() > 0 && data.readInt() == 1;
                    int slot = data.dataAvail() > 0 ? data.readInt() : 1;
                    String error = createDisplay(surface, width, height, dpi,
                            allowOverlay, slot);
                    reply.writeInt(currentDisplayId(slot));
                    reply.writeString(error);
                    reply.writeString(lastDiag);
                    SlotDisplay state = slotDisplays.get(slot);
                    reply.writeString(state == null ? displayMode : state.mode);
                    return true;
                }
                case TX_RELEASE_DISPLAY: {
                    int slot = data.dataAvail() > 0 ? data.readInt() : 0;
                    if (slot >= 1 && slot <= 4) releaseDisplay(slot);
                    else releaseAllDisplays();
                    reply.writeInt(1);
                    return true;
                }
                case TX_INJECT_MOTION: {
                    int displayId = data.readInt();
                    int action = data.readInt();
                    float x = data.readFloat();
                    float y = data.readFloat();
                    reply.writeInt(injectMotion(displayId, action, x, y) ? 1 : 0);
                    return true;
                }
                case TX_INJECT_KEY: {
                    int displayId = data.readInt();
                    int keyCode = data.readInt();
                    int action = data.readInt();
                    reply.writeInt(injectKey(displayId, keyCode, action) ? 1 : 0);
                    return true;
                }
                case TX_LAUNCH: {
                    String pkg = data.readString();
                    int slot = data.dataAvail() > 0 ? data.readInt() : 1;
                    String error = launch(pkg, slot);
                    reply.writeInt(error.isEmpty() ? 1 : 0);
                    reply.writeString(error);
                    return true;
                }
                case TX_APPS: {
                    // Shell uid 2000 melihat semua paket; proses aplikasi
                    // terpotong visibilitas paket Android 11+ tanpa <queries>.
                    reply.writeString(launcherAppsJson());
                    return true;
                }
                case TX_RAM: {
                    reply.writeString(ramJson());
                    return true;
                }
                case TX_UI: {
                    String expected = data.dataAvail() > 0 ? data.readString() : "";
                    int width = data.dataAvail() > 0 ? data.readInt() : 720;
                    int height = data.dataAvail() > 0 ? data.readInt() : 1440;
                    int slot = data.dataAvail() > 0 ? data.readInt() : 1;
                    reply.writeString(uiDumpJson(expected, width, height, slot));
                    return true;
                }
                case TX_TERMINAL: {
                    String command = data.readString();
                    boolean confirmed = data.readInt() == 1;
                    int timeoutSec = data.readInt();
                    reply.writeString(terminalJson(command, confirmed, timeoutSec));
                    return true;
                }
                case TX_TERMINAL_STOP: {
                    reply.writeInt(stopTerminal() ? 1 : 0);
                    return true;
                }
                case TX_FORCE_STOP: {
                    String pkg = data.readString();
                    reply.writeString(forceStopJson(pkg));
                    return true;
                }
                case TX_STATUS: {
                    reply.writeInt(android.os.Process.myUid());
                    reply.writeInt(currentDisplayId());
                    reply.writeString(lastDiag);
                    return true;
                }
                case TX_DESTROY: {
                    releaseAllDisplays();
                    new Thread(() -> {
                        try { Thread.sleep(200); } catch (Exception ignored) {}
                        System.exit(0);
                    }).start();
                    return true;
                }
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        } catch (Throwable e) {
            // Error (OOM/NoClassDefFound/dll) juga ditangkap: daemon service
            // tidak boleh crash dan memicu dialog "terus berhenti".
            lastDiag = "transact " + code + " gagal: "
                    + e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
            try {
                if (reply != null) {
                    reply.writeInt(-1);
                    reply.writeString(lastDiag);
                }
            } catch (Throwable ignored) {}
            return true;
        }
    }

    /**
     * Konteks yang paketnya cocok dengan uid proses ini. daemon service jalan
     * sebagai shell (uid 2000) tetapi context bawaannya berpaket aplikasi
     * Muse Manager, sehingga DisplayManager menolak createVirtualDisplay:
     * "SecurityException: packageName must match the calling uid".
     * createPackageContext("com.android.shell") memberi konteks berpaket
     * shell, jadi opPackageName yang dikirim DisplayManager cocok uid 2000.
     * Untuk root (uid 0) konteks aplikasi tetap dipakai.
     */
    /** Daftar aplikasi launcher (nama + package) sebagai JSON string. */
    private String launcherAppsJson() {
        try {
            Context ctx = shellContext();
            if (ctx == null) ctx = context;
            if (ctx == null) return "{\"ok\":false,\"error\":\"context daemon service kosong\"}";
            PackageManager pm = ctx.getPackageManager();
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
            return new JSONObject().put("ok", true).put("source", "daemon_shell")
                    .put("count", arr.length()).put("apps", arr).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"daftar aplikasi shell gagal: "
                    + String.valueOf(e.getMessage()).replace("\"", "'") + "\"}";
        }
    }

    /**
     * Mata teks layar kedua, FAIL-CLOSED soal privasi: terbukti di ROM ini
     * `uiautomator dump --display <id>` bisa diabaikan dan mengembalikan
     * hierarki LAYAR UTAMA. Dump hanya diterima bila terbukti milik layar
     * kedua: bounds root tidak melampaui ukuran display kedua (720x1440, layar utama
     * 720x1650) DAN ada node ber-package aplikasi yang diluncurkan ke
     * display ini. Tidak terbukti = error jujur TANPA teks node apa pun;
     * andalkan GET /v1/screen.jpg. Diag hanya bounds root + jumlah package,
     * tidak pernah isi teks layar mana pun.
     */
    private String uiDumpJson(String expectedPackage, int width, int height,
                              int slot) {
        try {
            int displayId = currentDisplayId(slot);
            if (displayId <= 0) return "{\"ok\":false,\"error\":\"layar " + slot + " daemon ADB belum aktif\"}";
            String[][] cmds = {
                {"uiautomator", "dump", "--display", String.valueOf(displayId), "/dev/stdout"},
                {"uiautomator", "dump", "--display-id", String.valueOf(displayId), "/dev/stdout"},
                {"uiautomator", "dump", "--displayId", String.valueOf(displayId), "/dev/stdout"},
            };
            String lastDiag = "";
            for (String[] cmd : cmds) {
                String xml = "";
                try {
                    Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                    String out = new String(readAll(proc.getInputStream()),
                            java.nio.charset.StandardCharsets.UTF_8);
                    int exit = proc.waitFor();
                    int start = out.indexOf("<?xml");
                    if (start < 0) start = out.indexOf("<hierarchy");
                    if (exit == 0 && start >= 0) xml = out.substring(start);
                    else lastDiag = cmd[2] + " exit=" + exit;
                } catch (Exception e) {
                    lastDiag = cmd[2] + " " + e.getClass().getSimpleName();
                }
                if (xml.isEmpty()) continue;
                String verdict = verifySecondDisplayDump(xml, expectedPackage, width, height);
                if (!verdict.isEmpty()) { lastDiag = cmd[2] + " ditolak: " + verdict; continue; }
                return nodesJson(xml, displayId);
            }
            return new JSONObject().put("ok", false)
                    .put("displayId", displayId)
                    .put("error", "teks UI layar kedua tidak bisa diverifikasi di ROM ini "
                            + "(dump uiautomator tidak terbukti milik display kedua, "
                            + "jadi tidak dikembalikan demi privasi layar utama); "
                            + "pakai GET /v1/screen.jpg")
                    .put("diag", lastDiag)
                    .toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"ui dump gagal: "
                    + String.valueOf(e.getMessage()).replace("\"", "'") + "\"}";
        }
    }

    /** Kosong = terbukti layar kedua. Selain itu alasan penolakan tanpa teks. */
    private String verifySecondDisplayDump(String xml, String expectedPackage,
                                           int width, int height) {
        java.util.regex.Matcher root = java.util.regex.Pattern
                .compile("<node\\b([^>]*)>").matcher(xml);
        if (!root.find()) return "hierarki kosong";
        // Root boleh jendela freeform di dalam display kedua, tetapi tidak
        // boleh melampaui ukuran display kedua. Layar utama 720x1650 selalu
        // melampaui tinggi 1440, jadi dump layar utama tertolak di sini.
        String rootBounds = attr(root.group(1), "bounds");
        int[] rb = parseBounds(rootBounds);
        if (rb == null || rb[2] > width || rb[3] > height || rb[0] < 0 || rb[1] < 0) {
            return "bounds root " + rootBounds + " melampaui display kedua "
                    + width + "x" + height;
        }
        java.util.regex.Matcher allBounds = java.util.regex.Pattern
                .compile("bounds=\"\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]\"").matcher(xml);
        while (allBounds.find()) {
            if (Integer.parseInt(allBounds.group(3)) > width
                    || Integer.parseInt(allBounds.group(4)) > height) {
                return "ada node melampaui display kedua " + width + "x" + height;
            }
        }
        if (expectedPackage == null || expectedPackage.isEmpty()) {
            return "belum ada aplikasi diluncurkan ke layar kedua";
        }
        java.util.regex.Matcher pkgs = java.util.regex.Pattern
                .compile("package=\"([^\"]*)\"").matcher(xml);
        int total = 0;
        boolean found = false;
        while (pkgs.find()) {
            total++;
            if (expectedPackage.equals(pkgs.group(1))) found = true;
        }
        if (!found) return "package layar kedua tidak ada di dump (" + total + " node)";
        return "";
    }

    private static int[] parseBounds(String bounds) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]").matcher(bounds);
        if (!m.matches()) return null;
        return new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                Integer.parseInt(m.group(3)), Integer.parseInt(m.group(4))};
    }

    private String nodesJson(String xml, int displayId) throws Exception {
        JSONArray nodes = new JSONArray();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("<node\\b([^>]*)>").matcher(xml);
        while (m.find() && nodes.length() < 200) {
            String attrs = m.group(1);
            if (attrs.contains("password=\"true\"")) continue;
            String text = attr(attrs, "text");
            String desc = attr(attrs, "content-desc");
            if (text.isEmpty() && desc.isEmpty()) continue;
            if (text.length() > 120) text = text.substring(0, 120);
            if (desc.length() > 120) desc = desc.substring(0, 120);
            nodes.put(new JSONObject()
                    .put("text", text)
                    .put("desc", desc)
                    .put("class", attr(attrs, "class"))
                    .put("bounds", attr(attrs, "bounds"))
                    .put("clickable", attrs.contains("clickable=\"true\"")));
        }
        return new JSONObject().put("ok", true)
                .put("source", "uiautomator_shell_verified")
                .put("displayId", displayId)
                .put("count", nodes.length())
                .put("nodes", nodes).toString();
    }


    /**
     * Laporan RAM dari shell: /proc/meminfo + dumpsys meminfo (proses
     * teratas PSS). Hanya membaca; tidak membunuh proses apa pun.
     */
    private String ramJson() {
        try {
            JSONObject out = new JSONObject().put("ok", true).put("source", "daemon_shell");
            java.util.Map<String, Long> mem = new java.util.HashMap<>();
            for (String line : readFile("/proc/meminfo").split("\n")) {
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("^(\\w+):\\s+(\\d+) kB").matcher(line.trim());
                if (m.find()) mem.put(m.group(1), Long.parseLong(m.group(2)));
            }
            long total = mem.containsKey("MemTotal") ? mem.get("MemTotal") : 0;
            long avail = mem.containsKey("MemAvailable") ? mem.get("MemAvailable") : 0;
            long free = mem.containsKey("MemFree") ? mem.get("MemFree") : 0;
            long swapTotal = mem.containsKey("SwapTotal") ? mem.get("SwapTotal") : 0;
            long swapFree = mem.containsKey("SwapFree") ? mem.get("SwapFree") : 0;
            out.put("totalKb", total).put("availableKb", avail).put("freeKb", free)
               .put("cachedKb", mem.containsKey("Cached") ? mem.get("Cached") : 0)
               .put("swapTotalKb", swapTotal).put("swapFreeKb", swapFree)
               .put("swapUsedKb", Math.max(0, swapTotal - swapFree));
            int availPct = total > 0 ? (int) (avail * 100 / total) : 0;
            out.put("availablePercent", availPct);
            boolean kandas = availPct < 15 || avail < 512 * 1024;
            out.put("kandas", kandas);
            out.put("warning", kandas
                    ? "RAM kandas: sisa tersedia " + (avail / 1024) + " MB (" + availPct
                            + "%); tutup aplikasi berat dari daftar proses teratas"
                    : "");
            String dump = "";
            try {
                Process proc = new ProcessBuilder("dumpsys", "meminfo")
                        .redirectErrorStream(true).start();
                dump = new String(readAll(proc.getInputStream()),
                        java.nio.charset.StandardCharsets.UTF_8);
                proc.waitFor();
            } catch (Exception ignored) {}
            // Baris ringkasan ZRAM / total dari dumpsys bila ada.
            for (String key : new String[]{"ZRAM", "Total RAM", "Free RAM", "Used RAM", "Lost RAM"}) {
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("(?m)^\\s*" + key + ":.*$").matcher(dump);
                if (m.find()) out.put(key.replace(" ", "").toLowerCase(), m.group().trim());
            }
            JSONArray top = new JSONArray();
            JSONObject watched = new JSONObject();
            boolean inPss = false;
            for (String line : dump.split("\n")) {
                if (line.contains("Total PSS by process")) { inPss = true; continue; }
                if (inPss && line.contains("Total PSS by OOM")) break;
                if (!inPss) continue;
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("^\\s*([\\d,]+)K:\\s+(\\S+)(?:\\s+\\(pid\\s+(\\d+))?").matcher(line);
                if (!m.find()) continue;
                long pss = Long.parseLong(m.group(1).replace(",", ""));
                String name = m.group(2);
                JSONObject row = new JSONObject().put("process", name).put("pssKb", pss);
                if (m.group(3) != null) row.put("pid", Integer.parseInt(m.group(3)));
                if (top.length() < 15) top.put(row);
                if (name.startsWith("com.kerenpandi.musemanager")
                        || name.startsWith("com.google.android.youtube")) {
                    watched.put(name, pss);
                }
            }
            out.put("topProcesses", top);
            out.put("watchedPssKb", watched);
            out.put("displayId", currentDisplayId());
            return out.toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"ram gagal: "
                    + String.valueOf(e.getMessage()).replace("\"", "'") + "\"}";
        }
    }

    private static String readFile(String path) {
        try {
            return new String(java.nio.file.Files.readAllBytes(
                    java.nio.file.Paths.get(path)), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) { return ""; }
    }

    private static String attr(String attrs, String name) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile(name + "=\"([^\"]*)\"").matcher(attrs);
        if (!m.find()) return "";
        return m.group(1).replace("&amp;", "&").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'");
    }

    private Context shellContext() {
        if (context == null) return null;
        if (android.os.Process.myUid() == 2000) {
            try {
                return context.createPackageContext(
                        "com.android.shell", Context.CONTEXT_IGNORE_SECURITY);
            } catch (Exception ignored) {
                // Jatuh ke konteks aplikasi; error aslinya akan dilaporkan.
            }
        }
        return context;
    }

    /** DisplayManager dengan wrapper berpaket com.android.shell (cadangan). */
    private DisplayManager reflectedShellDisplayManager() {
        if (context == null || android.os.Process.myUid() != 2000) return null;
        try {
            Context wrapper = new android.content.ContextWrapper(context) {
                @Override public String getPackageName() { return "com.android.shell"; }
                @Override public String getOpPackageName() { return "com.android.shell"; }
            };
            java.lang.reflect.Constructor<DisplayManager> ctor =
                    DisplayManager.class.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            return ctor.newInstance(wrapper);
        } catch (Exception e) {
            return null;
        }
    }

    private IBinder displayService() throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        Object binder = sm.getMethod("getService", String.class).invoke(null, "display");
        if (binder == null) throw new IllegalStateException("ServiceManager display null");
        return (IBinder) binder;
    }

    private int transactionCode(String field) throws Exception {
        Class<?> stub = Class.forName("android.hardware.display.IDisplayManager$Stub");
        java.lang.reflect.Field f = stub.getDeclaredField(field);
        f.setAccessible(true);
        return f.getInt(null);
    }

    private IBinder newDisplayCallback() {
        Binder callback = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                // onDisplayPaused/Resumed/Stopped: terima semua, tidak ada aksi.
                return true;
            }
        };
        callback.attachInterface(null, "android.hardware.display.IVirtualDisplayCallback");
        return callback;
    }


    // ---- Overlay display sistem (adaptasi PrivilegedService Virtual Display) ----
    private String shellCmd(String... cmd) {
        try {
            Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String out = new String(readAll(proc.getInputStream()),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
            return proc.waitFor() == 0 ? out : "error";
        } catch (Exception e) { return "error"; }
    }
    private String getGlobal(String name) {
        String out = shellCmd("settings", "get", "global", name);
        return out.isEmpty() ? "null" : out;
    }
    private boolean putGlobal(String name, String value) {
        if ("null".equals(value)) return !"error".equals(shellCmd("settings", "delete", "global", name));
        return !"error".equals(shellCmd("settings", "put", "global", name, value));
    }
    private DisplayManager anyDisplayManager() {
        try {
            java.lang.reflect.Constructor<DisplayManager> ctor =
                    DisplayManager.class.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            return ctor.newInstance(context);
        } catch (Exception e) {
            return (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        }
    }
    private boolean isOverlayDisplay(Display d) {
        try {
            Object t = Display.class.getMethod("getType").invoke(d);
            if (t instanceof Integer && (Integer) t == 4) return true;
        } catch (Exception ignored) {}
        return d.getName() != null && d.getName().startsWith("Overlay");
    }
    private String createOverlayDisplay(Surface surface, int width, int height, int dpi,
                                        StringBuilder diag, int slot) {
        try {
            DisplayManager dm = anyDisplayManager();
            java.util.Set<Integer> before = new HashSet<>();
            for (Display d : dm.getDisplays()) before.add(d.getDisplayId());
            String current = getGlobal("overlay_display_devices");
            overlayOriginal = ("error".equals(current) || current.contains("own_content_only")
                    || current.contains("should_show_system_decorations")) ? "null" : current;
            String[] specs = {
                width + "x" + height + "/" + dpi + ",own_content_only,should_show_system_decorations",
                width + "x" + height + "/" + dpi + ",own_content_only",
                width + "x" + height + "/" + dpi,
            };
            Display found = null; String used = "";
            for (String spec : specs) {
                if (!putGlobal("overlay_display_devices", spec)) {
                    restoreOverlaySetting();
                    return "settings put global overlay_display_devices ditolak";
                }
                long deadline = SystemClock.uptimeMillis() + 4000;
                while (SystemClock.uptimeMillis() < deadline && found == null) {
                    for (Display d : dm.getDisplays()) {
                        if (!before.contains(d.getDisplayId()) && isOverlayDisplay(d)) { found = d; break; }
                    }
                    if (found == null) SystemClock.sleep(120);
                }
                if (found != null) { used = spec; break; }
                putGlobal("overlay_display_devices", "null");
                SystemClock.sleep(400);
            }
            if (found == null) {
                restoreOverlaySetting();
                return "overlay display tidak muncul (ROM menolak overlay_display_devices)";
            }
            overlayDisplayId = found.getDisplayId();
            overlaySlot = slot;
            String mirror;
            try {
                mirror = startMirror(surface, overlayDisplayId, width, height);
            } catch (Throwable e) {
                Throwable c = e instanceof java.lang.reflect.InvocationTargetException
                        && ((java.lang.reflect.InvocationTargetException) e).getCause() != null
                        ? ((java.lang.reflect.InvocationTargetException) e).getCause() : e;
                releaseOverlay();
                return "mirror overlay gagal: " + c.getClass().getSimpleName() + ": " + c.getMessage();
            }
            displayMode = used.contains("should_show_system_decorations")
                    ? "daemon_overlay_display_decorated" : "daemon_overlay_display";
            slotState(slot).mode = displayMode;
            diag.append(" jalur=overlay-display id=").append(overlayDisplayId)
                .append(" spek=").append(used).append(" ").append(mirror)
                .append(" flags=").append(found.getFlags());
            return "";
        } catch (Throwable e) {
            releaseOverlay();
            return e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
        }
    }
    private String startMirror(Surface surface, int displayId, int width, int height) throws Exception {
        Throwable first = null;
        String[] order = android.os.Build.VERSION.SDK_INT >= 34
                ? new String[]{"dm", "sc"} : new String[]{"sc", "dm"};
        for (String way : order) {
            try {
                if ("dm".equals(way)) {
                    Method m = DisplayManager.class.getDeclaredMethod("createVirtualDisplay",
                            String.class, int.class, int.class, int.class, Surface.class);
                    m.setAccessible(true);
                    Object vd = m.invoke(null, "Muse Mirror", width, height, displayId, surface);
                    if (vd == null) throw new IllegalStateException("mirror VD null");
                    mirrorDisplay = (VirtualDisplay) vd;
                    return "mirror-displaymanager";
                }
                mirrorToken = surfaceControlMirror(surface, displayId, width, height);
                return "mirror-surfacecontrol";
            } catch (Throwable e) { if (first == null) first = e; }
        }
        if (first instanceof Exception) throw (Exception) first;
        throw new IllegalStateException(String.valueOf(first));
    }
    private IBinder surfaceControlMirror(Surface surface, int displayId, int w, int h) throws Exception {
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        IBinder token = (IBinder) sc.getMethod("createDisplay", String.class, boolean.class)
                .invoke(null, "Muse Mirror", false);
        int layerStack = displayId;
        try {
            Class<?> global = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object inst = global.getMethod("getInstance").invoke(null);
            Object info = global.getMethod("getDisplayInfo", int.class).invoke(inst, displayId);
            layerStack = info.getClass().getField("layerStack").getInt(info);
        } catch (Exception ignored) {}
        sc.getMethod("openTransaction").invoke(null);
        try {
            sc.getMethod("setDisplaySurface", IBinder.class, Surface.class).invoke(null, token, surface);
            sc.getMethod("setDisplayProjection", IBinder.class, int.class, Rect.class, Rect.class)
                    .invoke(null, token, 0, new Rect(0, 0, w, h), new Rect(0, 0, w, h));
            sc.getMethod("setDisplayLayerStack", IBinder.class, int.class).invoke(null, token, layerStack);
        } finally {
            sc.getMethod("closeTransaction").invoke(null);
        }
        return token;
    }
    /** Spek sisa kita: ukuran layar kedua + own_content_only (marker
     *  sesi Muse Manager; jangan jalan barengan aplikasi Virtual
     *  Display yang memakai setting sama). Ukuran lama 720x1280
     *  ikut dibersihkan. */
    private boolean isStaleOurOverlaySpec(String value) {
        return value != null
                && (value.contains("720x1440") || value.contains("720x1280"))
                && value.contains("own_content_only");
    }

    /** Guard kotak overlay nyangkut: proses sebelumnya bisa mati
     *  (crash/update/force-stop) saat overlay aktif sehingga setting
     *  tetap berisi spek kita dan kotak Overlay #1 tampil di layar
     *  utama. Bersihkan SEBELUM display baru dibuat, tunggu sebentar
     *  sampai display overlay-nya benar-benar hilang. */
    private void cleanupStaleOverlay(StringBuilder diag) {
        try {
            if (overlayDisplayId > 0) return; // overlay kita yang aktif
            String current = getGlobal("overlay_display_devices");
            if (!isStaleOurOverlaySpec(current)) return;
            diag.append(" sisa-overlay-dibersihkan=").append(current);
            putGlobal("overlay_display_devices", "null");
            overlayOriginal = null;
            long deadline = SystemClock.uptimeMillis() + 2500;
            while (SystemClock.uptimeMillis() < deadline) {
                boolean anyOverlay = false;
                try {
                    for (Display d : anyDisplayManager().getDisplays()) {
                        if (d.getDisplayId() > 0 && isOverlayDisplay(d)) {
                            anyOverlay = true; break;
                        }
                    }
                } catch (Throwable ignored) { break; }
                if (!anyOverlay) break;
                SystemClock.sleep(150);
            }
            diag.append(" sisa-overlay-hilang");
        } catch (Throwable e) {
            diag.append(" sisa-overlay-gagal=")
                .append(e.getClass().getSimpleName()).append(": ")
                .append(String.valueOf(e.getMessage()));
        }
    }

    private void restoreOverlaySetting() {
        putGlobal("overlay_display_devices", overlayOriginal == null ? "null" : overlayOriginal);
        overlayOriginal = null;
    }
    private void releaseOverlay() {
        try { if (mirrorDisplay != null) mirrorDisplay.release(); } catch (Throwable ignored) {}
        mirrorDisplay = null;
        if (mirrorToken != null) {
            try {
                Class.forName("android.view.SurfaceControl")
                        .getMethod("destroyDisplay", IBinder.class).invoke(null, mirrorToken);
            } catch (Throwable ignored) {}
            mirrorToken = null;
        }
        if (overlayDisplayId > 0 || overlayOriginal != null) {
            restoreOverlaySetting();
        } else {
            // STOP sesudah proses restart: tidak ada original di memori,
            // tetapi setting bisa masih berisi spek sisa kita.
            try {
                if (isStaleOurOverlaySpec(getGlobal("overlay_display_devices"))) {
                    putGlobal("overlay_display_devices", "null");
                    lastDiag = "sisa overlay dibersihkan saat STOP";
                }
            } catch (Throwable ignored) {}
        }
        overlayDisplayId = -1;
        overlaySlot = -1;
    }

    /**
     * Jalur utama: binder IDisplayManager langsung dari proses shell.
     * packageName ditulis EKSPLISIT "com.android.shell" (cocok uid 2000),
     * tidak bergantung opPackage konteks aplikasi / createPackageContext
     * yang terbukti tetap ditolak "packageName must match the calling uid".
     * Argumen diisi mengikuti signature IDisplayManager.createVirtualDisplay
     * yang benar-benar ada di ROM (refleksi), jadi tahan beda versi Android.
     */
    private String createDisplayViaBinder(Surface surface, int width, int height, int dpi,
                                          int[][] flagSets, StringBuilder diag,
                                          int slot) {
        String opPackage = android.os.Process.myUid() == 2000
                ? "com.android.shell"
                : (context != null ? context.getPackageName() : "com.android.shell");
        String last = "";
        try {
            IBinder service = displayService();
            int tx = transactionCode("TRANSACTION_createVirtualDisplay");
            Class<?> iface = Class.forName("android.hardware.display.IDisplayManager");
            Method method = null;
            for (Method m : iface.getMethods()) {
                if (m.getName().equals("createVirtualDisplay")
                        && (method == null || m.getParameterTypes().length
                                > method.getParameterTypes().length)) method = m;
            }
            if (method == null) return "IDisplayManager.createVirtualDisplay tidak ditemukan";
            diag.append(" jalur=idisplaymanager-binder opPackage=").append(opPackage)
                    .append(" tx=").append(tx).append(" sig=").append(method.toString());
            for (int[] set : flagSets) {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    IBinder callback = newDisplayCallback();
                    slotState(slot).callback = callback;
                    data.writeInterfaceToken("android.hardware.display.IDisplayManager");
                    // Android 14/15 AIDL: createVirtualDisplay(
                    // VirtualDisplayConfig, IVirtualDisplayCallback,
                    // IMediaProjection, String packageName).
                    // Parcelable AIDL ditulis writeTypedObject (marker
                    // 1 + isi parcelable), BUKAN writeParcelable yang
                    // menulis nama kelas duluan. writeParcelable membuat
                    // server membaca nama kelas sebagai type code ->
                    // BadParcelableException unknown type, display selalu
                    // jatuh ke fallback tidak trusted dan imePolicy
                    // ditolak. Itu akar v5.0.
                    Object config = null;
                    for (Class<?> type : method.getParameterTypes()) {
                        String tn = type.getName();
                        if (tn.contains("VirtualDisplayConfig")) {
                            if (config == null) {
                                Class<?> builderCls = Class.forName(
                                        "android.hardware.display.VirtualDisplayConfig$Builder");
                                Object builder = builderCls.getConstructor(
                                        String.class, int.class, int.class, int.class)
                                        .newInstance("Muse Layar " + slot,
                                                width, height, dpi);
                                builderCls.getMethod("setFlags", int.class)
                                        .invoke(builder, set[0]);
                                builderCls.getMethod("setSurface", Surface.class)
                                        .invoke(builder, surface);
                                // Panel HP maks 60Hz: minta refresh
                                // rate itu eksplisit (API 34+), abaikan
                                // bila ROM tidak mendukung metodenya.
                                try {
                                    builderCls.getMethod(
                                            "setRequestedRefreshRate",
                                            float.class).invoke(builder, 60f);
                                } catch (Throwable ignored) {}
                                config = builderCls.getMethod("build")
                                        .invoke(builder);
                            }
                            data.writeTypedObject((android.os.Parcelable) config, 0);
                        } else if (tn.contains("IVirtualDisplayCallback")) {
                            data.writeStrongBinder(callback);
                        } else if (tn.contains("IMediaProjection")) {
                            data.writeStrongBinder(null);
                        } else if (type == Surface.class) {
                            data.writeTypedObject(surface, 0);
                        } else if (type == String.class) {
                            data.writeString(opPackage);
                        } else if (type == int.class) {
                            data.writeInt(0);
                        } else if (type == boolean.class) {
                            data.writeInt(0);
                        } else if (type == long.class) {
                            data.writeLong(0);
                        } else if (IBinder.class.isAssignableFrom(type)) {
                            data.writeStrongBinder(null);
                        } else {
                            data.writeString(null);
                        }
                    }
                    service.transact(tx, data, reply, 0);
                    reply.readException();
                    int id = reply.readInt();
                    diag.append(" flags=").append(set[0]).append(" id=").append(id);
                    if (id > 0) {
                        try {
                            Display created = anyDisplayManager().getDisplay(id);
                            diag.append(" displayFlags=")
                                .append(created != null ? created.getFlags() : -1);
                        } catch (Throwable ignored) {}
                    }
                    if (id > 0) {
                        slotState(slot).binderDisplayId = id;
                        lastFlags = set[0];
                        slotState(slot).mode = (set[0] & FLAG_TRUSTED) != 0
                                ? "daemon_public_trusted"
                                : "daemon_public_untrusted";
                        displayMode = slotState(slot).mode;
                        return "";
                    }
                    last = "IDisplayManager createVirtualDisplay id=" + id;
                } catch (Throwable e) {
                    last = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
                    diag.append(" flags=").append(set[0]).append(" error=").append(last);
                } finally {
                    data.recycle();
                    reply.recycle();
                }
            }
        } catch (Throwable e) {
            last = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
            diag.append(" binder-error=").append(last);
        }
        return last;
    }

    private String createDisplay(Surface surface, int width, int height, int dpi,
                                 boolean allowOverlay, int slot) {
        synchronized (slotLock(slot)) {
            return createDisplayLocked(surface, width, height, dpi,
                    allowOverlay, slot);
        }
    }

    private String createDisplayLocked(Surface surface, int width, int height,
                                       int dpi, boolean allowOverlay,
                                       int slot) {
        StringBuilder diag = new StringBuilder("uid=")
                .append(android.os.Process.myUid())
                .append(" ctxPackage=")
                .append(context != null ? context.getPackageName() : "null");
        try {
            // Guard dulu: kotak overlay sisa sesi sebelumnya dibersihkan
            // sebelum display apa pun dibuat (isolasi layar utama).
            // Overlay kita yang sedang aktif tidak disentuh di sini;
            // releaseDisplay sesudahnya yang memulihkan setting.
            cleanupStaleOverlay(diag);
            // Hanya slot ini yang dibuat ulang; layar agent lain utuh.
            releaseDisplayLocked(slot);
            slotState(slot).width = width;
            slotState(slot).height = height;
            diag.append(" slot=").append(slot);
            if (context == null) { lastDiag = diag.toString(); return "context daemon service kosong"; }
            // Flag ladder ala codex-go (tulis ulang bersih): basis
            // PUBLIC|OWN_CONTENT_ONLY|SUPPORTS_TOUCH|ROTATES|
            // DESTROY_CONTENT_ON_REMOVAL (konten tidak pindah ke
            // layar utama saat display dilepas), turun tier tiap
            // ditolak ROM. ROM ini terbukti menolak TRUSTED untuk
            // shell, jadi tier untrusted + OWN_FOCUS tetap dicoba
            // dan hasilnya tercatat di diag. Tier terakhir jalur
            // lama yang sudah terbukti di HP ini.
            int base = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    | FLAG_SUPPORTS_TOUCH | FLAG_ROTATES_WITH_CONTENT
                    | FLAG_DESTROY_CONTENT_ON_REMOVAL;
            int[][] flagSets = {
                {base | FLAG_TRUSTED | FLAG_OWN_FOCUS
                        | FLAG_TOUCH_FEEDBACK_DISABLED
                        | FLAG_SYSTEM_DECORATIONS},
                {base | FLAG_TRUSTED | FLAG_TOUCH_FEEDBACK_DISABLED},
                {base | FLAG_OWN_FOCUS | FLAG_TOUCH_FEEDBACK_DISABLED},
                {base | FLAG_TOUCH_FEEDBACK_DISABLED},
                {DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                        | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                        | FLAG_SUPPORTS_TOUCH},
            };
            // 1) Jalur utama: VirtualDisplay binder IDisplayManager,
            // packageName shell eksplisit. Tidak terlihat di layar
            // utama; Surface ImageReader host jadi mata; jendela
            // aksesibilitas display ini terbaca (tree YouTube terbukti).
            String binderError;
            try {
                binderError = createDisplayViaBinder(surface, width, height, dpi, flagSets, diag, slot);
            } catch (Throwable e) {
                binderError = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
                diag.append(" binder-throwable=").append(binderError);
            }
            if (slotState(slot).binderDisplayId > 0) {
                displayMode = slotState(slot).mode;
                diag.append(" ").append(applyImeHidePolicy(
                        slotState(slot).binderDisplayId));
                diag.append(" overlayWindowOnMainPossible=false");
                lastDiag = diag.toString();
                return "";
            }
            // 2) Cadangan DisplayManager konteks shell / wrapper shell.
            String last = binderError;
            try {
                Context ctx = shellContext();
                diag.append(" jalur=displaymanager ctxPackage=").append(ctx.getPackageName())
                        .append(" opPackage=").append(ctx.getOpPackageName());
                DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
                DisplayManager[] managers = {dm, reflectedShellDisplayManager()};
                for (DisplayManager manager : managers) {
                    if (manager == null) continue;
                    for (int[] set : flagSets) {
                        try {
                            VirtualDisplay vd = manager.createVirtualDisplay(
                                    "Muse Layar " + slot, width, height, dpi, surface, set[0]);
                            slotState(slot).virtualDisplay = vd;
                            if (vd != null) {
                                displayMode = (set[0] & FLAG_TRUSTED) != 0
                                        ? "daemon_public_trusted"
                                        : "daemon_public_untrusted";
                                slotState(slot).mode = displayMode;
                                lastFlags = set[0];
                                diag.append(" ").append(applyImeHidePolicy(
                                        vd.getDisplay() != null
                                                ? vd.getDisplay().getDisplayId() : -1));
                                diag.append(" overlayWindowOnMainPossible=false");
                                lastDiag = diag.toString();
                                return "";
                            }
                        } catch (Throwable e) {
                            last = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
                            diag.append(" dm-error=").append(last);
                            slotState(slot).virtualDisplay = null;
                        }
                    }
                }
            } catch (Throwable e) {
                last = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
                diag.append(" dm-throwable=").append(last);
            }
            // 3) Overlay display sistem HANYA opt-in eksplisit: jendela
            // overlay-nya tampil di layar utama, jadi tidak pernah
            // jadi fallback otomatis. Tanpa opt-in, gagal jujur.
            if (allowOverlay && currentDisplayId() > 0) {
                // Overlay sistem cuma satu setting global: tidak bisa
                // per-layar dan menutupi layar utama. Tolak bila layar
                // lain aktif, jangan ganggu mereka.
                diag.append(" overlay-ditolak=layar-lain-aktif");
                lastDiag = diag.toString();
                return last.isEmpty() ? "overlay tidak tersedia multi-layar" : last;
            }
            if (!allowOverlay) {
                diag.append(" overlay-dilewati=tanpa-opt-in overlayWindowOnMainPossible=false");
                lastDiag = diag.toString();
                return last.isEmpty() ? "createVirtualDisplay null" : last;
            }
            String overlayError;
            try {
                overlayError = createOverlayDisplay(surface, width, height, dpi, diag, slot);
            } catch (Throwable e) {
                overlayError = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
                try { releaseOverlay(); } catch (Throwable ignored) {}
            }
            if (overlaySlot == slot && overlayDisplayId > 0) {
                diag.append(" ").append(applyImeHidePolicy(overlayDisplayId));
                diag.append(" overlayWindowOnMainPossible=true");
                lastDiag = diag.toString();
                return "";
            }
            diag.append(" overlay-gagal=").append(overlayError);
            lastDiag = diag.toString();
            return overlayError.isEmpty() ? last : overlayError;
        } catch (Throwable e) {
            // Create tidak boleh crash proses daemon service.
            String err = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
            diag.append(" create-throwable=").append(err);
            lastDiag = diag.toString();
            try { releaseDisplayLocked(slot); } catch (Throwable ignored) {}
            return err;
        }
    }

    /** Launch aplikasi ke layar kedua dari proses shell (uid 2000) sendiri,
     *  bukan dari aplikasi Muse Manager, supaya tidak kena Permission Denial
     *  pemilik display. Hanya ke display yang dibuat service ini. */
    private String launch(String packageName, int slot) {
        // Tegaskan lagi policy tiap launch: display bisa dibuat ulang
        // / policy direset ROM di tengah sesi.
        applyImeHidePolicy(currentDisplayId(slot));
        final int displayId = currentDisplayId(slot);
        try {
            if (context == null) return "context daemon service kosong";
            if (displayId <= 0) {
                return "layar " + slot + " daemon ADB belum aktif";
            }
            if (packageName == null || !packageName.matches("[A-Za-z0-9_.]+")) {
                return "nama paket tidak valid";
            }
            // Launch juga wajib dari konteks berpaket shell: startActivity
            // dari konteks berpaket aplikasi di uid 2000 kena penolakan
            // packageName/uid yang sama seperti createVirtualDisplay.
            Intent intent = context.getPackageManager().getLaunchIntentForPackage(packageName);
            if (intent == null || intent.getComponent() == null) {
                return "aplikasi tidak punya launcher activity: " + packageName;
            }
            String component = intent.getComponent().flattenToShortString();
            // Jalur utama pola Virtual Display (terbukti di Redmi 12C):
            // startActivity dari proses shell, ActivityOptions windowing
            // mode 1 refleksi tanpa launch bounds, intent eksplisit
            // MAIN/LAUNCHER NEW_TASK|RESET_TASK_IF_NEEDED.
            try {
                Intent vdIntent = new Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_LAUNCHER)
                        .setComponent(intent.getComponent())
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                ActivityOptions vdOptions = ActivityOptions.makeBasic()
                        .setLaunchDisplayId(displayId);
                fullscreenOptions(vdOptions);
                Context launchCtx = shellContext();
                if (launchCtx == null) launchCtx = context;
                launchCtx.startActivity(vdIntent, vdOptions.toBundle());
                lastDiag = "launch jalur=vd-startactivity uid="
                        + android.os.Process.myUid() + " display=" + displayId
                        + " slot=" + slot + " mode=" + slotState(slot).mode;
                maximizeLater(packageName, displayId);
                return "";
            } catch (Throwable e) {
                Throwable c = e instanceof java.lang.reflect.InvocationTargetException
                        && ((java.lang.reflect.InvocationTargetException) e).getCause() != null
                        ? ((java.lang.reflect.InvocationTargetException) e).getCause() : e;
                lastDiag = "launch vd gagal: " + c.getClass().getSimpleName()
                        + ": " + String.valueOf(c.getMessage());
            }
            // Jalur utama: cmd activity dari shell uid 2000. Argumen
            // --windowing-mode tidak dikenal semua ROM; bila varian itu
            // gagal, ulangi TANPA argumen itu (jalur yang terbukti jalan)
            // lalu maximize task. Jangan jatuh ke ctx.startActivity:
            // konteks aplikasi di uid 2000 kena Permission Denial
            // "package=com.kerenpandi.musemanager does not belong to uid=2000".
            String[][] variants = {
                {"cmd", "activity", "start-activity",
                 "--display", String.valueOf(displayId),
                 "--windowing-mode", "1", "-n", component},
                {"cmd", "activity", "start-activity",
                 "--display", String.valueOf(displayId),
                 "-n", component},
                {"cmd", "activity", "start-activity",
                 "--user", "0",
                 "--display", String.valueOf(displayId),
                 "-a", "android.intent.action.MAIN",
                 "-c", "android.intent.category.LAUNCHER",
                 "-n", component},
            };
            StringBuilder diag = new StringBuilder();
            for (int v = 0; v < variants.length; v++) {
                try {
                    Process proc = new ProcessBuilder(variants[v])
                            .redirectErrorStream(true).start();
                    String out = new String(readAll(proc.getInputStream()),
                            java.nio.charset.StandardCharsets.UTF_8).trim();
                    int exit = proc.waitFor();
                    diag.append("v").append(v).append(" exit=").append(exit);
                    if (!out.isEmpty()) diag.append(" out=").append(out.replace('\n', ' '));
                    diag.append("; ");
                    boolean bad = exit != 0 || out.contains("Error")
                            || out.contains("Exception") || out.contains("Permission Denial")
                            || out.contains("Unknown option") || out.contains("Bad argument");
                    if (!bad) {
                        lastDiag = "launch jalur=cmd-activity v" + v + " uid="
                                + android.os.Process.myUid()
                                + " display=" + displayId + " " + diag;
                        maximizeLater(packageName, displayId);
                        return "";
                    }
                } catch (Throwable e) {
                    diag.append("v").append(v).append(" ")
                        .append(e.getClass().getSimpleName()).append(": ")
                        .append(String.valueOf(e.getMessage())).append("; ");
                }
            }
            // Cadangan: binder IActivityTaskManager.startActivity dengan
            // callingPackage EKSPLISIT com.android.shell (cocok uid 2000).
            String binderError = launchViaBinder(intent, displayId);
            if (binderError.isEmpty()) {
                lastDiag = "launch jalur=binder-atm shell display="
                        + displayId + " cmd: " + diag;
                maximizeLater(packageName, displayId);
                return "";
            }
            lastDiag = "launch gagal semua jalur display=" + displayId
                    + " cmd: " + diag + " binder: " + binderError;
            return "launch gagal: " + binderError;
        } catch (Throwable e) {
            return e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
        }
    }

    /** startActivity lewat IActivityTaskManager, callingPackage shell. */
    private String launchViaBinder(Intent intent, int displayId) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                    | Intent.FLAG_ACTIVITY_NEW_DOCUMENT);
            ActivityOptions options = ActivityOptions.makeBasic();
            options.setLaunchDisplayId(displayId);
            fullscreenOptions(options);
            Class<?> atmCls = Class.forName("android.app.ActivityTaskManager");
            Object atm = atmCls.getMethod("getService").invoke(null);
            // Signature Android 12+: startActivity(IApplicationThread caller,
            // String callingPackage, String callingFeatureId, Intent intent,
            // String resolvedType, IBinder resultTo, String resultWho,
            // int requestCode, int flags, ProfilerInfo profilerInfo,
            // Bundle options) -> int
            for (java.lang.reflect.Method m : atm.getClass().getMethods()) {
                if (!m.getName().equals("startActivity")) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length < 10) continue;
                Object[] args = new Object[pt.length];
                for (int i = 0; i < pt.length; i++) {
                    if (pt[i] == String.class && args[1] == null && i > 0) {
                        // callingPackage = parameter String pertama
                        boolean firstString = true;
                        for (int j = 0; j < i; j++) if (pt[j] == String.class) firstString = false;
                        args[i] = firstString ? "com.android.shell" : null;
                    } else if (pt[i].isAssignableFrom(Intent.class)) {
                        args[i] = intent;
                    } else if (pt[i] == android.os.Bundle.class) {
                        args[i] = options.toBundle();
                    } else if (pt[i] == int.class) {
                        args[i] = 0;
                    } else if (pt[i] == boolean.class) {
                        args[i] = false;
                    } else {
                        args[i] = null;
                    }
                }
                Object r = m.invoke(atm, args);
                int code = r instanceof Integer ? (Integer) r : 0;
                // START_SUCCESS=0, START_DELIVERED_TO_TOP=2, dsb >=0 sukses;
                // START_ABORTED=1? kode negatif = gagal.
                if (code >= 0) return "";
                return "startActivity binder kode=" + code;
            }
            return "method startActivity binder tidak ditemukan";
        } catch (Throwable e) {
            Throwable c = e instanceof java.lang.reflect.InvocationTargetException
                    && ((java.lang.reflect.InvocationTargetException) e).getCause() != null
                    ? ((java.lang.reflect.InvocationTargetException) e).getCause() : e;
            return c.getClass().getSimpleName() + ": " + String.valueOf(c.getMessage());
        }
    }

    /** Layar penuh pola Virtual Display: windowing mode fullscreen (1)
     *  via refleksi setAccessible, TANPA launch bounds (bounds memicu
     *  freeform di ROM ini). */
    static void fullscreenOptions(ActivityOptions options) {
        try {
            Method m = ActivityOptions.class.getMethod("setLaunchWindowingMode", int.class);
            m.setAccessible(true);
            m.invoke(options, 1); // WINDOWING_MODE_FULLSCREEN
        } catch (Exception ignored) {}
    }

    /** Sesudah launch, paksa task di layar kedua jadi fullscreen + resize
     *  penuh lewat IActivityTaskManager (shell uid 2000). Diulang beberapa
     *  kali karena task bisa lahir sesudah intent terkirim. */
    private void maximizeLater(final String packageName, final int displayId) {
        new Thread(() -> {
            for (int i = 0; i < 10; i++) {
                try { Thread.sleep(i == 0 ? 400 : 700); } catch (Throwable ignored) {}
                try { if (maximizeTask(packageName, displayId)) return; }
                catch (Throwable ignored) { /* maximize tidak boleh crash bridge */ }
            }
        }, "muse-maximize").start();
    }

    /** Task di display kedua: getTasks bentuk hasil beda antar ROM
     *  (List langsung atau ParceledListSlice.getList) — pola
     *  tasksOnDisplay Virtual Display, dicari per nama. */
    private java.util.List<?> tasksOnSecondDisplay(Object atm, int displayId)
            throws Exception {
        Method method = null;
        for (Method m : atm.getClass().getMethods()) {
            if (m.getName().equals("getTasks")
                    && (method == null || m.getParameterTypes().length
                            < method.getParameterTypes().length)) method = m;
        }
        if (method == null) return java.util.Collections.emptyList();
        method.setAccessible(true);
        Object[] args = new Object[method.getParameterTypes().length];
        for (int i = 0; i < args.length; i++) {
            Class<?> t = method.getParameterTypes()[i];
            args[i] = t == int.class ? (i == 0 ? 100 : displayId)
                    : t == boolean.class ? false : null;
        }
        Object result = method.invoke(atm, args);
        if (result instanceof java.util.List) return (java.util.List<?>) result;
        if (result != null) {
            Object list = result.getClass().getMethod("getList").invoke(result);
            if (list instanceof java.util.List) return (java.util.List<?>) list;
        }
        return java.util.Collections.emptyList();
    }

    /** Bounds nyata per taskId dari root task infos (pola Virtual Display). */
    private java.util.Map<Integer, Rect> taskPlaces(Object atm, int displayId) {
        java.util.Map<Integer, Rect> places = new java.util.HashMap<>();
        try {
            Method method = null;
            for (Method m : atm.getClass().getMethods()) {
                if (m.getName().equals("getAllRootTaskInfosOnDisplay")
                        || m.getName().equals("getAllStackInfosOnDisplay")) { method = m; break; }
            }
            if (method == null) return places;
            method.setAccessible(true);
            Object rootsObj = method.invoke(atm, displayId);
            if (!(rootsObj instanceof java.util.List)) return places;
            for (Object root : (java.util.List<?>) rootsObj) {
                if (root == null) continue;
                java.lang.reflect.Field idsF = null, boundsF = null;
                for (java.lang.reflect.Field f : root.getClass().getFields()) {
                    if (f.getName().equals("childTaskIds") || f.getName().equals("taskIds")) idsF = f;
                    if (f.getName().equals("childTaskBounds") || f.getName().equals("taskBounds")) boundsF = f;
                }
                if (idsF == null || boundsF == null) continue;
                int[] ids = (int[]) idsF.get(root);
                Object[] bounds = (Object[]) boundsF.get(root);
                if (ids == null || bounds == null) continue;
                for (int i = 0; i < ids.length && i < bounds.length; i++) {
                    if (bounds[i] instanceof Rect) places.put(ids[i], new Rect((Rect) bounds[i]));
                }
            }
        } catch (Throwable ignored) {}
        return places;
    }

    private static String taskPackage(Object t) {
        for (String field : new String[]{"topActivity", "baseActivity", "origActivity"}) {
            try {
                Object c = t.getClass().getField(field).get(t);
                if (c instanceof ComponentName) return ((ComponentName) c).getPackageName();
            } catch (Exception ignored) {}
        }
        return "";
    }

    /** Maximize ditulis ulang: setTaskWindowingMode(1) + resizeTask penuh,
     *  lalu VERIFIKASI bounds nyata penuh dari root task infos.
     *  Return true hanya bila bounds terbukti penuh. */
    private boolean maximizeTask(String packageName, int targetDisplayId) {
        try {
            Class<?> atmCls = Class.forName("android.app.ActivityTaskManager");
            Object atm = atmCls.getMethod("getService").invoke(null);
            for (Object t : tasksOnSecondDisplay(atm, targetDisplayId)) {
                if (t == null) continue;
                int displayId;
                try { displayId = t.getClass().getField("displayId").getInt(t); }
                catch (Exception e) { continue; }
                if (displayId != targetDisplayId) continue;
                if (!packageName.equals(taskPackage(t))) continue;
                int taskId = t.getClass().getField("taskId").getInt(t);
                SlotDisplay geom = slotDisplays.get(slotOfDisplay(targetDisplayId));
                int gw = geom == null ? 720 : geom.width;
                int gh = geom == null ? 1440 : geom.height;
                Rect full = new Rect(0, 0, gw, gh);
                Rect before = taskPlaces(atm, targetDisplayId).get(taskId);
                boolean resizeable = true;
                try {
                    resizeable = t.getClass().getField("isResizeable").getBoolean(t);
                } catch (Exception ignored) {
                    try {
                        resizeable = t.getClass().getField("resizeMode").getInt(t) != 0;
                    } catch (Exception ignored2) {}
                }
                // Aplikasi landscape non-resizable (mis. Unity) jangan
                // dipaksa resize portrait berulang saat startup: surface
                // churn bisa mengganggu render. Task yang sudah berada
                // di display ini dibiarkan pada bounds alaminya.
                if (!resizeable && before != null && !before.isEmpty()) {
                    lastDiag = "nonResizable dibiarkan task=" + taskId
                            + " pkg=" + packageName + " bounds=" + before
                            + " display=" + displayId;
                    return true;
                }
                if (before != null && before.width() == gh
                        && before.height() == gw) {
                    lastDiag = "landscape terverifikasi task=" + taskId
                            + " pkg=" + packageName + " bounds=" + before
                            + " display=" + displayId;
                    return true;
                }
                if (full.equals(before)) {
                    lastDiag = "fullscreen terverifikasi task=" + taskId + " pkg=" + packageName
                            + " bounds=" + before + " display=" + displayId;
                    return true;
                }
                for (Method m : atm.getClass().getMethods()) {
                    if (!m.getName().equals("setTaskWindowingMode")) continue;
                    try {
                        m.setAccessible(true);
                        if (m.getParameterTypes().length == 3) m.invoke(atm, taskId, 1, true);
                        else if (m.getParameterTypes().length == 2) m.invoke(atm, taskId, 1);
                    } catch (Exception ignored) {}
                    break;
                }
                try {
                    Method resize = atm.getClass().getMethod("resizeTask",
                            int.class, Rect.class, int.class);
                    resize.setAccessible(true);
                    resize.invoke(atm, taskId, full, 1);
                } catch (Exception ignored) {}
                Rect after = taskPlaces(atm, targetDisplayId).get(taskId);
                boolean verified = full.equals(after);
                lastDiag = (verified ? "fullscreen terverifikasi" : "maximize belum penuh")
                        + " task=" + taskId + " pkg=" + packageName
                        + " bounds=" + after + " display=" + displayId;
                return verified;
            }
            lastDiag = "maximize: task " + packageName + " belum ada di display "
                    + targetDisplayId;
        } catch (Throwable e) {
            Throwable c = e instanceof java.lang.reflect.InvocationTargetException
                    && ((java.lang.reflect.InvocationTargetException) e).getCause() != null
                    ? ((java.lang.reflect.InvocationTargetException) e).getCause() : e;
            lastDiag = "maximize gagal: " + c.getClass().getSimpleName()
                    + ": " + String.valueOf(c.getMessage());
        }
        return false;
    }

    private static byte[] readAll(java.io.InputStream in) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    /**
     * Tutup task di display ini sebelum display dilepas, supaya task
     * tidak pindah/nyangkut ke layar utama pengguna. Hanya task yang
     * displayId-nya persis display ini; task layar lain/utama utuh.
     */
    private void closeTasksOnDisplay(int displayId) {
        if (displayId <= 0) return;
        try {
            Class<?> atmCls = Class.forName("android.app.ActivityTaskManager");
            Object atm = atmCls.getMethod("getService").invoke(null);
            for (Object t : tasksOnSecondDisplay(atm, displayId)) {
                if (t == null) continue;
                int taskDisplay;
                int taskId;
                try {
                    taskDisplay = t.getClass().getField("displayId").getInt(t);
                    taskId = t.getClass().getField("taskId").getInt(t);
                } catch (Exception e) { continue; }
                if (taskDisplay != displayId) continue;
                boolean removed = false;
                for (Method m : atm.getClass().getMethods()) {
                    if (!m.getName().equals("removeTask")) continue;
                    try {
                        m.setAccessible(true);
                        if (m.getParameterTypes().length == 1) {
                            m.invoke(atm, taskId);
                            removed = true;
                        } else if (m.getParameterTypes().length == 2) {
                            m.invoke(atm, taskId, true);
                            removed = true;
                        }
                    } catch (Throwable ignored) {}
                    if (removed) break;
                }
                if (!removed) {
                    try {
                        Process proc = new ProcessBuilder("cmd", "activity",
                                "task", "remove", String.valueOf(taskId))
                                .redirectErrorStream(true).start();
                        readAll(proc.getInputStream());
                        proc.waitFor();
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {
            // Gagal menutup task tidak boleh menggagalkan release display.
        }
    }

    /** Lepas satu layar saja; layar agent lain tidak disentuh. */
    private void releaseDisplay(int slot) {
        synchronized (slotLock(slot)) {
            releaseDisplayLocked(slot);
        }
    }

    private void releaseDisplayLocked(int slot) {
        SlotDisplay state = slotDisplays.get(slot);
        int displayId = currentDisplayId(slot);
        closeTasksOnDisplay(displayId);
        if (overlaySlot == slot) releaseOverlay();
        if (state == null) return;
        state.mode = "none";
        if (state.binderDisplayId > 0 && state.callback != null) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken("android.hardware.display.IDisplayManager");
                data.writeStrongBinder(state.callback);
                displayService().transact(
                        transactionCode("TRANSACTION_releaseVirtualDisplay"), data, reply, 0);
                reply.readException();
            } catch (Throwable ignored) {
            } finally {
                data.recycle();
                reply.recycle();
            }
        }
        state.binderDisplayId = -1;
        state.callback = null;
        try {
            if (state.virtualDisplay != null) state.virtualDisplay.release();
        } catch (Throwable ignored) {}
        state.virtualDisplay = null;
        slotDisplays.remove(slot);
    }

    /** Lepas semua layar + guard sisa overlay (STOP bridge). */
    private void releaseAllDisplays() {
        for (int slot = 1; slot <= 4; slot++) releaseDisplay(slot);
        // Sisa overlay sesi lama (proses restart) dibersihkan di sini.
        releaseOverlay();
        displayMode = "none";
    }

    // ---- Terminal shell (uid proses ini, biasanya 2000) ----
    private volatile Process terminalProcess;

    private volatile int cachedAppUid = -1;

    private int appUid() {
        if (cachedAppUid > 0) return cachedAppUid;
        try {
            Context ctx = context != null ? context : shellContext();
            if (ctx != null) {
                cachedAppUid = ctx.getPackageManager().getPackageUid(
                        "com.kerenpandi.musemanager", 0);
            }
        } catch (Exception ignored) {}
        return cachedAppUid;
    }

    /**
     * Force-stop aplikasi sebagai shell UID 2000 (daemon bawaan /
     * daemon ADB). Paket sistem kritis dan Muse Manager sendiri ditolak;
     * hasil diverifikasi pidof sesudahnya.
     */
    private String forceStopJson(String pkg) {
        try {
            if (pkg == null || !pkg.matches("[A-Za-z0-9_.]+")) {
                return new JSONObject().put("ok", false)
                        .put("error", "nama paket tidak valid").toString();
            }
            java.util.Set<String> blocked = new java.util.HashSet<>(
                    java.util.Arrays.asList("android",
                            "com.android.systemui",
                            "com.kerenpandi.musemanager",
                            "com.android.settings",
                            "moe.daemon.privileged.api"));
            if (blocked.contains(pkg)) {
                return new JSONObject().put("ok", false)
                        .put("error", "paket kritis tidak boleh di-force-stop: "
                                + pkg).toString();
            }
            String before = shellCmd("pidof", pkg);
            String out = shellCmd("am", "force-stop", pkg);
            Thread.sleep(400);
            String after = shellCmd("pidof", pkg);
            boolean stopped = "error".equals(after) || after.isEmpty();
            return new JSONObject().put("ok", stopped)
                    .put("package", pkg)
                    .put("uid", android.os.Process.myUid())
                    .put("pidBefore", "error".equals(before) ? "" : before)
                    .put("pidAfter", stopped ? "" : after)
                    .put("error", stopped ? ""
                            : "force-stop terkirim tapi proses masih hidup: "
                                    + after)
                    .toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"force-stop gagal: "
                    + String.valueOf(e.getMessage()).replace("\"", "'")
                    + "\"}";
        }
    }

    private String terminalJson(String command, boolean confirmed, int timeoutSec) {
        long started = SystemClock.elapsedRealtime();
        try {
            String cmd = command == null ? "" : command.trim();
            if (cmd.isEmpty()) {
                return new JSONObject().put("ok", false)
                        .put("error", "perintah kosong").toString();
            }
            // Periksa ulang di shell: jangan percaya pemanggil saja.
            String reason = BridgeTerminal.destructiveReason(cmd);
            if (reason != null && !confirmed) {
                return new JSONObject().put("ok", false)
                        .put("needsConfirmation", true).put("reason", reason)
                        .put("error", "perintah destruktif (" + reason
                                + ") butuh konfirmasi eksplisit pengguna")
                        .toString();
            }
            synchronized (this) {
                if (terminalProcess != null && terminalProcess.isAlive()) {
                    return new JSONObject().put("ok", false)
                            .put("error", "terminal sedang menjalankan perintah lain; "
                                    + "tap STOP proses dulu")
                            .toString();
                }
            }
            int timeout = BridgeTerminal.clampTimeout(timeoutSec);
            Process proc = new ProcessBuilder("/system/bin/sh", "-c", cmd)
                    .redirectErrorStream(true)
                    .directory(new java.io.File("/sdcard"))
                    .start();
            terminalProcess = proc;
            final java.io.ByteArrayOutputStream captured =
                    new java.io.ByteArrayOutputStream();
            final boolean[] truncated = {false};
            Thread reader = new Thread(() -> {
                try {
                    byte[] buf = new byte[4096];
                    int n;
                    java.io.InputStream in = proc.getInputStream();
                    while ((n = in.read(buf)) > 0) {
                        synchronized (captured) {
                            int room = BridgeTerminal.MAX_OUTPUT_BYTES - captured.size();
                            if (room > 0) captured.write(buf, 0, Math.min(n, room));
                            if (n > room) truncated[0] = true;
                        }
                    }
                } catch (Exception ignored) {}
            }, "muse-terminal-reader");
            reader.setDaemon(true);
            reader.start();
            boolean finished = proc.waitFor(timeout, java.util.concurrent.TimeUnit.SECONDS);
            boolean timedOut = !finished;
            if (timedOut) {
                proc.destroyForcibly();
                proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
            }
            reader.join(1500);
            int exit = -1;
            try { exit = proc.exitValue(); } catch (Exception ignored) {}
            String output;
            synchronized (captured) {
                output = new String(captured.toByteArray(),
                        java.nio.charset.StandardCharsets.UTF_8);
            }
            if (truncated[0]) {
                output += "\n…[output dipotong di "
                        + (BridgeTerminal.MAX_OUTPUT_BYTES / 1024) + " KB]";
            }
            return new JSONObject()
                    .put("ok", true)
                    .put("uid", android.os.Process.myUid())
                    .put("exitCode", exit)
                    .put("timedOut", timedOut)
                    .put("truncated", truncated[0])
                    .put("durationMs", SystemClock.elapsedRealtime() - started)
                    .put("output", output)
                    .toString();
        } catch (Exception e) {
            try {
                return new JSONObject().put("ok", false)
                        .put("error", e.getClass().getSimpleName() + ": " + e.getMessage())
                        .put("durationMs", SystemClock.elapsedRealtime() - started)
                        .toString();
            } catch (Exception ignored) {
                return "{\"ok\":false,\"error\":\"terminal gagal\"}";
            }
        } finally {
            terminalProcess = null;
        }
    }

    private boolean stopTerminal() {
        Process proc = terminalProcess;
        if (proc == null || !proc.isAlive()) return false;
        proc.destroyForcibly();
        return true;
    }

    private boolean injectMotion(int displayId, int action, float x, float y) {
        // Fail-closed: hanya display layar kita, tidak pernah layar utama
        // atau layar aplikasi lain.
        if (!isOurDisplay(displayId)) return false;
        long now = SystemClock.uptimeMillis();
        MotionEvent event = MotionEvent.obtain(now, now, action, x, y, 0);
        try {
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            if (!setDisplayId(event, displayId)) return false;
            return inject(event);
        } finally {
            event.recycle();
        }
    }

    private boolean injectKey(int displayId, int keyCode, int action) {
        if (!isOurDisplay(displayId)) return false;
        long now = SystemClock.uptimeMillis();
        KeyEvent event = new KeyEvent(now, now, action, keyCode, 0);
        if (!setDisplayId(event, displayId)) return false;
        return inject(event);
    }

    private boolean setDisplayId(Object event, int displayId) {
        try {
            Method method = event.getClass().getMethod("setDisplayId", int.class);
            method.invoke(event, displayId);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private volatile Object inputBinderService;
    private volatile Method inputBinderMethod;

    /** Input binder IInputManager langsung (jalur Virtual Display/Dextop),
     *  cadangan InputManager konteks. Hanya display kedua eksplisit:
     *  pemanggil sudah setDisplayId dan menolak displayId<=0. */
    private boolean inject(Object event) {
        try {
            if (inputBinderService == null) {
                Class<?> sm = Class.forName("android.os.ServiceManager");
                IBinder binder = (IBinder) sm.getMethod("getService", String.class)
                        .invoke(null, "input");
                if (binder != null) {
                    Class<?> stub = Class.forName("android.hardware.input.IInputManager$Stub");
                    Object service = stub.getMethod("asInterface", IBinder.class)
                            .invoke(null, binder);
                    Class<?> iface = Class.forName("android.hardware.input.IInputManager");
                    Method m = iface.getMethod("injectInputEvent",
                            android.view.InputEvent.class, int.class);
                    m.setAccessible(true);
                    inputBinderService = service;
                    inputBinderMethod = m;
                }
            }
            if (inputBinderService != null && inputBinderMethod != null) {
                Object r = inputBinderMethod.invoke(inputBinderService, event, 0);
                if (Boolean.TRUE.equals(r)) return true;
            }
        } catch (Exception ignored) {
            inputBinderService = null;
            inputBinderMethod = null;
        }
        try {
            if (context == null) return false;
            InputManager manager = (InputManager) context.getSystemService(Context.INPUT_SERVICE);
            Method method = manager.getClass().getMethod("injectInputEvent",
                    android.view.InputEvent.class, int.class);
            method.setAccessible(true);
            Object result = method.invoke(manager, event, 0);
            return Boolean.TRUE.equals(result);
        } catch (Exception e) {
            return false;
        }
    }
}
