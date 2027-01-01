package com.kerenpandi.musemanager;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.provider.Settings;
import android.util.SparseArray;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.Set;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Aksesibilitas resmi buat kontrol akurat layar kedua Muse.
 *
 * Privasi (fail-closed):
 * - Service hanya membaca jendela yang displayId-nya SAMA dengan layar
 *   agent pemanggil (satu dari maks 4 layar pool). Layar utama (0) dan
 *   layar agent lain tidak pernah dibaca/diklik dari jalur ini.
 * - Baca/klik hanya bila bridge sedang aktif (pengguna tap Mulai Kerja)
 *   dan pemanggil endpoint sudah pairing. STOP bridge = kontrol mati,
 *   walau izin aksesibilitas sistem masih menyala.
 * - Node password dilewati total (teksnya tidak pernah keluar).
 * - Event aksesibilitas tidak disimpan/dilog isinya.
 */
public final class BridgeAccessibilityService extends AccessibilityService {
    private static volatile BridgeAccessibilityService instance;
    private static volatile long connectedAtMs;
    // Cache event terakhir (tanpa isi teks): bukti display mana yang
    // benar-benar mengirim event ke service ini.
    private static volatile int lastEventDisplayId = -1;
    private static volatile int lastEventWindowId = -1;
    private static volatile int lastEventType = 0;
    private static volatile long lastEventAtMs = 0;
    private static volatile String lastEventPackage = "";
    private static final Map<Integer, String> lastEventPackageByDisplay =
            new java.util.concurrent.ConcurrentHashMap<>();
    // Adaptasi DroidPod: generasi snapshot + node_id. Setiap tree/ui
    // menaikkan generasi; node_id lama = stale_node, tidak ditebak ulang.
    private static volatile int generation = 0;
    // Snapshot per display: tree agent A tidak membatalkan node_id agent B.
    private static final Map<Integer, int[]> snapshotByDisplay =
            new HashMap<>(); // displayId -> [generation, counter]
    private static final Map<String, String> snapshotSignatures = new HashMap<>();

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info != null) {
                info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                        | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                        | AccessibilityEvent.TYPE_WINDOWS_CHANGED
                        | AccessibilityEvent.TYPE_VIEW_FOCUSED
                        | AccessibilityEvent.TYPE_VIEW_CLICKED
                        | AccessibilityEvent.TYPE_VIEW_SCROLLED;
                info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
                info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                        | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                        | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
                info.packageNames = null; // semua paket, gate display yang menyaring
                info.notificationTimeout = 50;
                setServiceInfo(info);
            }
        } catch (Exception ignored) {}
        instance = this;
        connectedAtMs = System.currentTimeMillis();
        try {
            AndroidControlBridge.get(this).audit()
                    .log("aksesibilitas terhubung (kontrol layar kedua siap)");
        } catch (Exception ignored) {}
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Hanya metadata display/paket yang dicache (tanpa teks node).
        // Ini bukti jendela display mana yang terlihat service; node
        // dibaca hanya saat agent paired meminta /v1/ui atau /v1/tap-text.
        try {
            if (event == null) return;
            if (Build.VERSION.SDK_INT >= 30) {
                lastEventDisplayId = event.getDisplayId();
            }
            lastEventWindowId = event.getWindowId();
            lastEventType = event.getEventType();
            lastEventAtMs = System.currentTimeMillis();
            CharSequence pkg = event.getPackageName();
            lastEventPackage = pkg == null ? "" : pkg.toString();
            if (lastEventDisplayId > 0) {
                lastEventPackageByDisplay.put(lastEventDisplayId,
                        lastEventPackage);
            }
            // Anti flicker kuat: fokus editable di layar kedua mencuri
            // served-view IME dari layar utama walau imePolicy=hide,
            // keyboard pengguna muncul-hilang. Bersihkan fokus itu
            // seketika; teks agent masuk via ACTION_SET_TEXT tanpa
            // fokus, keyboard tidak pernah dibutuhkan layar kedua.
            if (lastEventDisplayId > 0
                    && event.getEventType()
                            == AccessibilityEvent.TYPE_VIEW_FOCUSED) {
                AccessibilityNodeInfo src = event.getSource();
                if (src != null) {
                    try {
                        if (src.isEditable() && src.isFocused()) {
                            src.performAction(
                                    AccessibilityNodeInfo.ACTION_CLEAR_FOCUS);
                        }
                    } finally { src.recycle(); }
                }
            }
        } catch (Exception ignored) {}
    }

    /**
     * Semua jendela dari SEMUA display. getWindows() saja hanya mengembalikan
     * jendela display utama (default), sehingga jendela virtual display
     * tidak pernah terlihat — akar tree 0 node. API 30+ menyediakan
     * getWindowsOnAllDisplays() yang memang buat kasus multi-display ini.
     */
    private List<AccessibilityWindowInfo> allWindows() {
        List<AccessibilityWindowInfo> out = new ArrayList<>();
        Set<Integer> seenIds = new HashSet<>();
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                SparseArray<List<AccessibilityWindowInfo>> byDisplay =
                        getWindowsOnAllDisplays();
                if (byDisplay != null) {
                    for (int i = 0; i < byDisplay.size(); i++) {
                        List<AccessibilityWindowInfo> list = byDisplay.valueAt(i);
                        if (list == null) continue;
                        for (AccessibilityWindowInfo w : list) {
                            if (w != null && seenIds.add(w.getId())) out.add(w);
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        try {
            List<AccessibilityWindowInfo> main = getWindows();
            if (main != null) {
                for (AccessibilityWindowInfo w : main) {
                    if (w != null && seenIds.add(w.getId())) out.add(w);
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    @Override
    public void onInterrupt() {}

    @Override
    public boolean onUnbind(Intent intent) {
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    /** Mode cepat (batch): outcome tanpa tidur/settle per aksi.
     *  Verifikasi cukup langkah wait_for berikutnya / akhir rangkaian.
     *  ThreadLocal agar request lain tidak ikut berubah. */
    private static final ThreadLocal<Boolean> FAST_OUTCOME =
            new ThreadLocal<>();
    public static void setFastOutcome(boolean fast) {
        if (fast) FAST_OUTCOME.set(Boolean.TRUE);
        else FAST_OUTCOME.remove();
    }
    static boolean fastOutcome() {
        return Boolean.TRUE.equals(FAST_OUTCOME.get());
    }

    public static boolean connected() { return instance != null; }

    public static int generation() { return generation; }

    public static synchronized int generation(int displayId) {
        int[] state = snapshotByDisplay.get(displayId);
        return state == null ? 0 : state[0];
    }

    /** Izin sistem menyala? (dicek dari Settings, bukan klaim aplikasi) */
    public static boolean systemEnabled(Context ctx) {
        try {
            String enabled = Settings.Secure.getString(
                    ctx.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null || enabled.isEmpty()) return false;
            String flat = new ComponentName(ctx, BridgeAccessibilityService.class)
                    .flattenToString();
            String shortFlat = new ComponentName(ctx, BridgeAccessibilityService.class)
                    .flattenToShortString();
            for (String part : enabled.split(":")) {
                if (part.equalsIgnoreCase(flat) || part.equalsIgnoreCase(shortFlat)) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    public static JSONObject statusJson(Context ctx) {
        return statusJson(ctx, -1);
    }

    public static JSONObject statusJson(Context ctx, int callerDisplayId) {
        JSONObject out = new JSONObject();
        try {
            boolean sys = systemEnabled(ctx);
            boolean conn = connected();
            AndroidControlBridge bridge = AndroidControlBridge.get(ctx);
            out.put("systemEnabled", sys);
            out.put("connected", conn);
            out.put("ready", sys && conn && bridge.isRunning()
                    && bridge.displays().isActive());
            out.put("bridgeRunning", bridge.isRunning());
            out.put("displayId", callerDisplayId > 0 ? callerDisplayId
                    : bridge.displays().displayId());
            out.put("activeDisplays", bridge.displays().activeCount());
            out.put("connectedAtMs", connectedAtMs);
            out.put("lastEventDisplayId", lastEventDisplayId);
            out.put("lastEventPackage", lastEventPackage);
            out.put("lastEventAtMs", lastEventAtMs);
            out.put("scope", "layar agent sendiri saja; layar utama + layar agent lain tidak dibaca");
            out.put("note", !sys
                    ? "Belum aktif. Tap Aktifkan Aksesibilitas di panel, lalu "
                            + "nyalakan \"Muse Manager\" di Pengaturan Aksesibilitas."
                    : !conn
                    ? "Izin sistem menyala tapi service belum terhubung; "
                            + "matikan-nyalakan lagi di Pengaturan bila macet."
                    : !bridge.isRunning()
                    ? "Service terhubung, tapi kontrol mati karena bridge STOP. "
                            + "Tap Mulai Kerja buat mengaktifkan lagi."
                    : "Siap: baca tombol + tap berdasarkan teks di layar kedua.");
        } catch (Exception ignored) {}
        return out;
    }

    /** Gate privasi bersama: bridge aktif + display kedua cocok. */
    private static String gateError(Context ctx, int displayId) {
        AndroidControlBridge bridge = AndroidControlBridge.get(ctx);
        if (!bridge.isRunning()) {
            return "kontrol aksesibilitas mati: bridge belum Mulai Kerja / sudah STOP";
        }
        if (displayId <= 0 || !bridge.displays().isPoolDisplay(displayId)) {
            return "displayId bukan layar agent aktif; ditolak "
                    + "(layar utama/agent lain tidak disentuh)";
        }
        if (instance == null) {
            return "aksesibilitas belum aktif: nyalakan \"Muse Manager\" di "
                    + "Pengaturan > Aksesibilitas";
        }
        return null;
    }

    /** Semua root jendela layar kedua, terurut: aplikasi diluncurkan,
     *  non-SystemUI, terbesar, aktif/fokus. Caption freeform SystemUI
     *  tidak lagi menelan isi aplikasi. */
    private List<AccessibilityNodeInfo> secondaryRoots(int displayId) {
        List<AccessibilityNodeInfo> roots = new ArrayList<>();
        List<long[]> scores = new ArrayList<>();
        String launched = "";
        try {
            launched = AndroidControlBridge.get(this).displays()
                    .launchedPackageFor(displayId);
            if (launched == null) launched = "";
        } catch (Exception ignored) {}
        try {
            for (AccessibilityWindowInfo window : allWindows()) {
                int windowDisplay = -1;
                try {
                    if (Build.VERSION.SDK_INT >= 30) windowDisplay = window.getDisplayId();
                } catch (Exception ignored) {}
                if (windowDisplay != displayId) continue;
                AccessibilityNodeInfo root = window.getRoot();
                if (root == null || !boundsBelongToSecondary(root)) continue;
                String pkg = root.getPackageName() == null ? "" : root.getPackageName().toString();
                Rect r = new Rect(); root.getBoundsInScreen(r);
                long score = (long) r.width() * r.height() / 1000;
                if (!launched.isEmpty() && launched.equals(pkg)) score += 10000000L;
                if (!"com.android.systemui".equals(pkg)) score += 1000000L;
                if (window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) score += 500000L;
                if (window.isActive()) score += 100000L;
                if (window.isFocused()) score += 50000L;
                int pos = 0;
                while (pos < scores.size() && scores.get(pos)[0] >= score) pos++;
                roots.add(pos, root); scores.add(pos, new long[]{score});
            }
        } catch (Exception ignored) {}
        if (!roots.isEmpty()) return roots;
        try {
            if (displayId > 0 && launched.equals(
                    lastEventPackageByDisplay.getOrDefault(displayId, ""))) {
                AccessibilityNodeInfo root = getRootInActiveWindow();
                if (root != null && boundsBelongToSecondary(root)) {
                    CharSequence pkg = root.getPackageName();
                    if (pkg != null && !launched.isEmpty() && launched.equals(pkg.toString())) roots.add(root);
                }
            }
        } catch (Exception ignored) {}
        return roots;
    }

    private AccessibilityNodeInfo secondaryRoot(int displayId) {
        List<AccessibilityNodeInfo> roots = secondaryRoots(displayId);
        return roots.isEmpty() ? null : roots.get(0);
    }

    private boolean boundsBelongToSecondary(AccessibilityNodeInfo root) {
        Rect r = new Rect();
        root.getBoundsInScreen(r);
        // Layar kedua portrait 720x1440 atau landscape 1440x720.
        // Layar utama 720x1650 / 1650x720 tetap tertolak karena sisi
        // panjangnya melampaui tinggi layar kedua.
        return r.width() > 0 && r.width() <= SecondaryDisplayManager.HEIGHT + 2
                && r.height() > 0 && r.height() <= SecondaryDisplayManager.HEIGHT + 2
                && Math.min(r.width(), r.height())
                        <= SecondaryDisplayManager.WIDTH + 2;
    }

    private static synchronized int beginSnapshot(int displayId) {
        generation++;
        snapshotByDisplay.put(displayId, new int[]{generation, 0});
        String prefix = displayId + "|";
        snapshotSignatures.keySet().removeIf(k -> k.startsWith(prefix));
        return generation;
    }

    private static synchronized String assignNodeId(int displayId,
                                                    AccessibilityNodeInfo node) {
        int[] state = snapshotByDisplay.get(displayId);
        if (state == null) {
            state = new int[]{generation, 0};
            snapshotByDisplay.put(displayId, state);
        }
        String id = "g" + state[0] + "-n" + (++state[1]);
        snapshotSignatures.put(displayId + "|" + id, nodeSignature(node));
        return id;
    }

    private static String nodeSignature(AccessibilityNodeInfo node) {
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        return (node.getPackageName() == null ? "" : node.getPackageName())
                + "|" + (node.getClassName() == null ? "" : node.getClassName())
                + "|" + (node.getViewIdResourceName() == null ? ""
                        : node.getViewIdResourceName())
                + "|" + (node.isPassword() ? "" : clean(node.getText()))
                + "|" + (node.isPassword() ? "" : clean(node.getContentDescription()))
                + "|[" + r.left + "," + r.top + "][" + r.right + "," + r.bottom + "]";
    }

    private static String rootsSignature(List<AccessibilityNodeInfo> roots) {
        StringBuilder sb = new StringBuilder();
        for (AccessibilityNodeInfo root : roots) signatureInto(root, sb, 0);
        return Integer.toHexString(sb.toString().hashCode());
    }

    private static void signatureInto(AccessibilityNodeInfo node,
                                      StringBuilder sb, int depth) {
        if (node == null || depth > 40 || sb.length() > 200000) return;
        try {
            sb.append(nodeSignature(node)).append('\n');
            for (int i = 0; i < node.getChildCount(); i++) {
                signatureInto(node.getChild(i), sb, depth + 1);
            }
        } catch (Exception ignored) {}
    }

    private static final class Settled {
        List<AccessibilityNodeInfo> roots;
        boolean settled;
        String signature = "";
        long elapsedMs;
    }

    /** Tunggu tree stabil (signature sama dua sampel); beri waktu hingga ~5 detik untuk jendela yang baru diluncurkan. */
    private static Settled settleRoots(int displayId) {
        Settled out = new Settled();
        long start = System.currentTimeMillis();
        String prev = null;
        for (int i = 0; i < 20; i++) {
            out.roots = instance.secondaryRoots(displayId);
            out.signature = out.roots.isEmpty() ? "" : rootsSignature(out.roots);
            if (prev != null && prev.equals(out.signature)) {
                out.settled = true;
                break;
            }
            prev = out.signature;
            try { Thread.sleep(250); } catch (Exception ignored) {}
        }
        out.elapsedMs = System.currentTimeMillis() - start;
        return out;
    }

    /** Outcome ala DroidPod: sent=terkirim+efek terlihat,
     *  not_sent=tidak terkirim, unknown=terkirim tapi efek tak terbukti. */
    private static void finishOutcome(JSONObject out, int displayId,
                                      String beforeSignature, boolean actionOk) {
        try {
            if (!actionOk) {
                out.put("outcome", "not_sent");
                return;
            }
            if (out.optBoolean("effectVerified")) {
                out.put("outcome", "sent");
                return;
            }
            if (fastOutcome()) {
                // Batch: jangan tidur 450ms + settle s/d 2 dtk per aksi.
                // Tapi klik tanpa efek terbukti tidak diklaim sent.
                out.put("outcome", out.has("effectVerified")
                        ? "unknown" : "sent");
                out.put("fast", true);
                return;
            }
            try { Thread.sleep(450); } catch (Exception ignored) {}
            Settled after = settleRoots(displayId);
            out.put("settled", after.settled);
            out.put("signatureBefore", beforeSignature);
            out.put("signatureAfter", after.signature);
            out.put("outcome", !after.signature.equals(beforeSignature)
                    ? "sent" : "unknown");
        } catch (Exception ignored) {}
    }

    private static String currentSignature(int displayId) {
        try {
            List<AccessibilityNodeInfo> roots = instance.secondaryRoots(displayId);
            return roots.isEmpty() ? "" : rootsSignature(roots);
        } catch (Exception e) { return ""; }
    }


    /** Layar kedua aktif tapi belum ada aplikasi: kosong itu sah,
     *  bukan gagal verifikasi. Agent tinggal launch aplikasi dulu. */
    private static JSONObject emptyDisplayJson(JSONObject out, Context ctx,
                                               int displayId) throws Exception {
        String launched = "";
        try {
            launched = AndroidControlBridge.get(ctx).displays()
                    .launchedPackageFor(displayId);
            if (launched == null) launched = "";
        } catch (Exception ignored) {}
        if (!launched.isEmpty() && !launched.equals(ctx.getPackageName())) {
            return null; // aplikasi diluncurkan tapi jendela tak terbukti
        }
        return out.put("ok", true).put("source", "accessibility")
                .put("displayId", displayId).put("empty", true)
                .put("count", 0).put("nodes", new JSONArray())
                .put("windows", new JSONArray()).put("package", "")
                .put("note", "layar kamu aktif tapi belum ada aplikasi; "
                        + "launch aplikasi dulu (mis. com.android.settings "
                        + "atau com.google.android.youtube), lalu tree lagi");
    }

    public static JSONObject uiJson(Context ctx, int displayId) {
        JSONObject out = new JSONObject();
        try {
            String gate = gateError(ctx, displayId);
            if (gate != null) return out.put("ok", false).put("error", gate)
                    .put("source", "accessibility").put("displayId", displayId);
            Settled settled = settleRoots(displayId);
            List<AccessibilityNodeInfo> roots = settled.roots;
            if (roots.isEmpty()) {
                JSONObject empty = emptyDisplayJson(out, ctx, displayId);
                if (empty != null) return empty;
                return out.put("ok", false).put("source", "accessibility")
                        .put("displayId", displayId)
                        .put("error", "jendela layar kedua tidak terbukti dari "
                                + "aksesibilitas; tidak membaca layar lain");
            }
            AccessibilityNodeInfo root = roots.get(0);
            try {
                CharSequence observed = root.getPackageName();
                if (observed != null) {
                    AndroidControlBridge.get(ctx).displays()
                            .markLaunchVerified(displayId, observed.toString());
                }
            } catch (Exception ignored) {}
            JSONArray nodes = new JSONArray();
            JSONArray windows = new JSONArray();
            int gen = beginSnapshot(displayId);
            for (AccessibilityNodeInfo r : roots) {
                windows.put(r.getPackageName() == null ? "" : r.getPackageName().toString());
                collect(displayId, r, nodes, 0);
            }
            out.put("generation", gen);
            out.put("settled", settled.settled);
            out.put("signature", settled.signature);
            out.put("windows", windows);
            out.put("ok", true);
            out.put("source", "accessibility");
            out.put("displayId", displayId);
            out.put("package", root.getPackageName() == null
                    ? "" : root.getPackageName().toString());
            out.put("count", nodes.length());
            out.put("nodes", nodes);
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) {}
        }
        return out;
    }

    private static void collect(int displayId, AccessibilityNodeInfo node,
                                JSONArray out, int depth) {
        if (node == null || depth > 40 || out.length() >= 200) return;
        try {
            if (!node.isPassword()) {
                String text = clean(node.getText());
                String desc = clean(node.getContentDescription());
                if (!text.isEmpty() || !desc.isEmpty()) {
                    Rect r = new Rect();
                    node.getBoundsInScreen(r);
                    if (r.width() > 0 && r.height() > 0
                            && r.right <= SecondaryDisplayManager.HEIGHT + 2
                            && r.bottom <= SecondaryDisplayManager.HEIGHT + 2) {
                        JSONObject item = new JSONObject();
                        item.put("node_id", assignNodeId(displayId, node));
                        item.put("text", text);
                        item.put("desc", desc);
                        item.put("bounds", "[" + r.left + "," + r.top + "]["
                                + r.right + "," + r.bottom + "]");
                        item.put("x", r.centerX());
                        item.put("y", r.centerY());
                        item.put("package", node.getPackageName() == null
                                ? "" : node.getPackageName().toString());
                        item.put("clickable", node.isClickable()
                                || clickableAncestor(node) != null);
                        item.put("enabled", node.isEnabled());
                        CharSequence viewId = node.getViewIdResourceName();
                        if (viewId != null) item.put("viewId", viewId.toString());
                        out.put(item);
                    }
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                collect(displayId, node.getChild(i), out, depth + 1);
                if (out.length() >= 200) return;
            }
        } catch (Exception ignored) {}
    }

    private static String clean(CharSequence value) {
        if (value == null) return "";
        String text = value.toString().trim();
        return text.length() > 120 ? text.substring(0, 120) : text;
    }

    private static AccessibilityNodeInfo clickableAncestor(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo current = node;
        for (int i = 0; i < 8 && current != null; i++) {
            if (current.isClickable() && current.isEnabled()) return current;
            current = current.getParent();
        }
        return null;
    }

    /** Target klik sebenarnya: parent clickable terbesar yang wajar.
     *  Anak teks (mis. label "Anda"/"Akun" YouTube) kadang clickable
     *  sendiri tapi handler-nya di parent; ACTION_CLICK ke anak
     *  mengembalikan true tanpa membuka halaman. Naik maks 4 tingkat,
     *  pilih area terbesar, tapi jangan wadah raksasa >60% layar. */
    private static AccessibilityNodeInfo clickTarget(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo best = null;
        long bestArea = -1;
        AccessibilityNodeInfo current = node;
        long maxArea = (long) SecondaryDisplayManager.WIDTH
                * SecondaryDisplayManager.HEIGHT * 3 / 5;
        for (int i = 0; i < 5 && current != null; i++) {
            if (current.isClickable() && current.isEnabled()) {
                Rect r = new Rect();
                current.getBoundsInScreen(r);
                long area = (long) r.width() * r.height();
                if (area > 0 && area <= maxArea && area > bestArea) {
                    best = current;
                    bestArea = area;
                }
            }
            current = current.getParent();
        }
        return best;
    }

    /** Tunggu signature berubah maks timeoutMs, poll 100ms. */
    private static boolean waitSignatureChange(int displayId, String before,
                                               int timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try { Thread.sleep(100); } catch (Exception ignored) {}
            String now = currentSignature(displayId);
            if (!now.isEmpty() && !now.equals(before)) return true;
        }
        return false;
    }

    /**
     * Klik node dengan verifikasi efek + fallback otomatis.
     * Bukti v3.0: node "Akun" YouTube ACTION_CLICK ke ancestor clickable
     * TERBESAR mengembalikan true tapi daftar akun tidak terbuka —
     * handler ada di node/ancestor terdekat, wadah besar cuma menelan
     * klik. Urutan sekarang: node sendiri -> ancestor clickable terdekat
     * naik maks 4 tingkat (bounds beda), tiap percobaan diverifikasi
     * signature berubah maks 600ms; belum berubah -> gesture tap tengah
     * bounds node; masih belum -> gesture tengah ancestor terdekat.
     * ok=true bila ada aksi terkirim; outcome sent hanya bila efek
     * terbukti, selain itu unknown (tidak diklaim berhasil).
     */
    private static boolean clickWithFallback(int displayId,
                                             AccessibilityNodeInfo node,
                                             String before, JSONObject out)
            throws Exception {
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        List<AccessibilityNodeInfo> targets = new ArrayList<>();
        Set<String> seenBounds = new HashSet<>();
        AccessibilityNodeInfo current = node;
        for (int i = 0; i < 5 && current != null; i++) {
            if (current.isClickable() && current.isEnabled()) {
                Rect tr = new Rect();
                current.getBoundsInScreen(tr);
                String key = tr.left + "," + tr.top + "," + tr.right + "," + tr.bottom;
                long area = (long) tr.width() * tr.height();
                long maxArea = (long) SecondaryDisplayManager.WIDTH
                        * SecondaryDisplayManager.HEIGHT * 3 / 5;
                if (area > 0 && area <= maxArea && seenBounds.add(key)) {
                    targets.add(current);
                }
            }
            current = current.getParent();
        }
        JSONArray attempts = new JSONArray();
        boolean sent = false;
        for (int i = 0; i < targets.size(); i++) {
            AccessibilityNodeInfo target = targets.get(i);
            Rect tr = new Rect();
            target.getBoundsInScreen(tr);
            boolean ok = target.performAction(
                    AccessibilityNodeInfo.ACTION_CLICK);
            attempts.put("node_click_" + i + ":"
                    + (ok ? "sent" : "rejected") + "@[" + tr.left + ","
                    + tr.top + "][" + tr.right + "," + tr.bottom + "]");
            if (!ok) continue;
            sent = true;
            out.put("targetBounds", "[" + tr.left + "," + tr.top + "]["
                    + tr.right + "," + tr.bottom + "]");
            if (waitSignatureChange(displayId, before, 600)) {
                out.put("method", i == 0 ? "node_click" : "node_click_parent" + i);
                out.put("attempts", attempts);
                out.put("effectVerified", true);
                return true;
            }
        }
        // Gesture tengah bounds node (bukan koordinat buta: dari node).
        boolean gesture = instance.gesture(displayId, r.centerX(), r.centerY(),
                r.centerX(), r.centerY(), 80);
        attempts.put("gesture_node_center:" + (gesture ? "sent" : "rejected"));
        if (gesture) {
            sent = true;
            if (waitSignatureChange(displayId, before, 800)) {
                out.put("method", "gesture_fallback");
                out.put("attempts", attempts);
                out.put("effectVerified", true);
                return true;
            }
        }
        if (!targets.isEmpty()) {
            Rect tr = new Rect();
            targets.get(0).getBoundsInScreen(tr);
            if (tr.centerX() != r.centerX() || tr.centerY() != r.centerY()) {
                boolean g2 = instance.gesture(displayId, tr.centerX(),
                        tr.centerY(), tr.centerX(), tr.centerY(), 80);
                attempts.put("gesture_target_center:"
                        + (g2 ? "sent" : "rejected"));
                if (g2) {
                    sent = true;
                    if (waitSignatureChange(displayId, before, 800)) {
                        out.put("method", "gesture_fallback_target");
                        out.put("attempts", attempts);
                        out.put("effectVerified", true);
                        return true;
                    }
                }
            }
        }
        out.put("method", sent ? "sent_no_effect" : "gagal");
        out.put("attempts", attempts);
        out.put("effectVerified", false);
        return sent;
    }

    /**
     * Tap berdasarkan teks: klik node persis (paling akurat), fallback
     * gesture aksesibilitas di tengah bounds node. Tidak ada koordinat buta.
     */
    public static JSONObject tapText(Context ctx, int displayId, String query,
                                     boolean exact, int index) {
        return tapText(ctx, displayId, query, exact, index, false, "");
    }

    /**
     * Tap teks ala DroidPod: exact dulu, lalu whole-word, terakhir
     * substring ("Anda" tidak lagi match "Beranda"). Kandidat ambigu
     * di tier terbaik dilaporkan, tidak ditebak, kecuali index eksplisit.
     * node_id dari tree/ui terakhir juga diterima; basi = stale_node.
     */
    public static JSONObject tapText(Context ctx, int displayId, String query,
                                     boolean exact, int index,
                                     boolean indexGiven, String nodeId) {
        JSONObject out = new JSONObject();
        try {
            String gate = gateError(ctx, displayId);
            if (gate != null) return out.put("ok", false).put("error", gate)
                    .put("outcome", "not_sent")
                    .put("source", "accessibility").put("displayId", displayId);
            List<AccessibilityNodeInfo> roots = instance.secondaryRoots(displayId);
            if (roots.isEmpty()) {
                return out.put("ok", false).put("source", "accessibility")
                        .put("outcome", "not_sent")
                        .put("error", "jendela layar kedua tidak terbukti; tap dibatalkan");
            }
            String before = rootsSignature(roots);
            AccessibilityNodeInfo node;
            String matchKind;
            if (nodeId != null && !nodeId.trim().isEmpty()) {
                JSONObject resolved = resolveNodeId(displayId, roots, nodeId.trim());
                if (resolved.has("error")) {
                    return out.put("ok", false).put("source", "accessibility")
                            .put("displayId", displayId)
                            .put("outcome", "not_sent")
                            .put("stale_node", resolved.optBoolean("stale_node"))
                            .put("ambiguous", resolved.optBoolean("ambiguous"))
                            .put("candidates", resolved.optJSONArray("candidates"))
                            .put("error", resolved.optString("error"));
                }
                node = (AccessibilityNodeInfo) resolved.opt("node");
                matchKind = "node_id";
                out.put("node_id", nodeId.trim());
                out.put("matches", 1);
            } else {
                if (query == null || query.trim().isEmpty()) {
                    return out.put("ok", false).put("error", "teks kosong")
                            .put("outcome", "not_sent");
                }
                List<Match> matches = findTierMatches(roots, query.trim(), exact);
                if (matches.isEmpty()) {
                    return out.put("ok", false).put("source", "accessibility")
                            .put("displayId", displayId).put("outcome", "not_sent")
                            .put("error", "teks tidak ditemukan di layar kedua: " + query);
                }
                matchKind = matches.get(0).tier == 0 ? "exact"
                        : matches.get(0).tier == 1 ? "whole_word" : "substring";
                out.put("matches", matches.size());
                out.put("matchKind", matchKind);
                if (matches.size() > 1 && !indexGiven) {
                    return out.put("ok", false).put("source", "accessibility")
                            .put("displayId", displayId).put("outcome", "not_sent")
                            .put("ambiguous", true)
                            .put("candidates", candidatesJson(displayId, matches))
                            .put("error", "ambigu: " + matches.size()
                                    + " kandidat " + matchKind + " untuk \""
                                    + query + "\"; kirim index atau node_id");
                }
                int pick = Math.max(0, Math.min(index, matches.size() - 1));
                node = matches.get(pick).node;
                out.put("index", pick);
            }
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            out.put("displayId", displayId);
            out.put("source", "accessibility");
            out.put("matchedText", clean(node.getText()).isEmpty()
                    ? clean(node.getContentDescription()) : clean(node.getText()));
            out.put("bounds", "[" + r.left + "," + r.top + "]["
                    + r.right + "," + r.bottom + "]");
            boolean ok = clickWithFallback(displayId, node, before, out);
            out.put("ok", ok);
            if (!ok) out.put("error", "klik node dan gesture aksesibilitas gagal");
            finishOutcome(out, displayId, before, out.optBoolean("ok"));
            return out;
        } catch (Exception e) {
            try { out.put("ok", false).put("outcome", "unknown")
                    .put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) {}
            return out;
        }
    }

    private static final class Match {
        AccessibilityNodeInfo node;
        int tier;
    }

    private static int matchTier(String text, String desc, String query,
                                 boolean exactOnly) {
        String q = query.toLowerCase(Locale.ROOT);
        int best = -1;
        for (String value : new String[]{text, desc}) {
            if (value == null || value.isEmpty()) continue;
            String v = value.toLowerCase(Locale.ROOT);
            int tier;
            if (v.equals(q)) tier = 0;
            else if (Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(q)
                    + "(?![\\p{L}\\p{N}])", Pattern.UNICODE_CHARACTER_CLASS)
                    .matcher(v).find()) tier = 1;
            else if (v.contains(q)) tier = 2;
            else continue;
            if (exactOnly && tier != 0) continue;
            if (best < 0 || tier < best) best = tier;
        }
        return best;
    }

    private static List<Match> findTierMatches(List<AccessibilityNodeInfo> roots,
                                               String query, boolean exactOnly) {
        List<Match> all = new ArrayList<>();
        for (AccessibilityNodeInfo root : roots) {
            findTierInto(root, query, exactOnly, all, 0);
        }
        int best = Integer.MAX_VALUE;
        for (Match m : all) best = Math.min(best, m.tier);
        List<Match> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Match m : all) {
            if (m.tier != best) continue;
            AccessibilityNodeInfo target = clickableAncestor(m.node);
            Rect r = new Rect();
            (target == null ? m.node : target).getBoundsInScreen(r);
            String key = r.left + "," + r.top + "," + r.right + "," + r.bottom
                    + "|" + clean(m.node.getText()).toLowerCase(Locale.ROOT)
                    + "|" + clean(m.node.getContentDescription()).toLowerCase(Locale.ROOT);
            if (seen.add(key)) out.add(m);
        }
        return out;
    }

    private static void findTierInto(AccessibilityNodeInfo node, String query,
                                     boolean exactOnly, List<Match> out, int depth) {
        if (node == null || depth > 40 || out.size() >= 100) return;
        try {
            if (!node.isPassword() && node.isEnabled()) {
                String text = clean(node.getText());
                String desc = clean(node.getContentDescription());
                int tier = matchTier(text, desc, query, exactOnly);
                if (tier >= 0) {
                    Rect r = new Rect();
                    node.getBoundsInScreen(r);
                    if (r.width() > 0 && r.height() > 0
                            && r.right <= SecondaryDisplayManager.HEIGHT + 2
                            && r.bottom <= SecondaryDisplayManager.HEIGHT + 2) {
                        Match m = new Match();
                        m.node = node; m.tier = tier;
                        out.add(m);
                    }
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                findTierInto(node.getChild(i), query, exactOnly, out, depth + 1);
            }
        } catch (Exception ignored) {}
    }

    private static JSONArray candidatesJson(int displayId,
                                            List<Match> matches) throws Exception {
        JSONArray arr = new JSONArray();
        int gen = beginSnapshot(displayId);
        for (int i = 0; i < matches.size() && i < 10; i++) {
            AccessibilityNodeInfo node = matches.get(i).node;
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            JSONObject item = new JSONObject();
            item.put("index", i);
            item.put("node_id", assignNodeId(displayId, node));
            item.put("text", clean(node.getText()));
            item.put("desc", clean(node.getContentDescription()));
            item.put("bounds", "[" + r.left + "," + r.top + "]["
                    + r.right + "," + r.bottom + "]");
            item.put("package", node.getPackageName() == null
                    ? "" : node.getPackageName().toString());
            CharSequence viewId = node.getViewIdResourceName();
            if (viewId != null) item.put("viewId", viewId.toString());
            item.put("clickable", clickableAncestor(node) != null);
            arr.put(item);
        }
        return arr;
    }

    /** Resolusi node_id snapshot terakhir; generasi lama = stale_node. */
    private static JSONObject resolveNodeId(int displayId,
                                            List<AccessibilityNodeInfo> roots,
                                            String nodeId) throws Exception {
        JSONObject out = new JSONObject();
        java.util.regex.Matcher m = Pattern.compile("^g(\\d+)-n(\\d+)$")
                .matcher(nodeId);
        if (!m.matches()) {
            return out.put("error", "node_id tidak valid: " + nodeId)
                    .put("stale_node", true);
        }
        int gen = Integer.parseInt(m.group(1));
        String signature;
        int currentGen;
        synchronized (BridgeAccessibilityService.class) {
            signature = snapshotSignatures.get(displayId + "|" + nodeId);
            int[] state = snapshotByDisplay.get(displayId);
            currentGen = state == null ? 0 : state[0];
        }
        if (gen != currentGen || signature == null) {
            return out.put("stale_node", true)
                    .put("error", "stale_node: " + nodeId + " dari generasi " + gen
                            + ", generasi layar ini " + currentGen
                            + "; ambil tree/ui lagi");
        }
        List<AccessibilityNodeInfo> found = new ArrayList<>();
        for (AccessibilityNodeInfo root : roots) {
            findSignature(root, signature, found, 0);
        }
        if (found.isEmpty()) {
            return out.put("stale_node", true)
                    .put("error", "stale_node: elemen " + nodeId
                            + " sudah tidak ada di layar ini");
        }
        if (found.size() > 1) {
            List<Match> matches = new ArrayList<>();
            for (AccessibilityNodeInfo node : found) {
                Match match = new Match();
                match.node = node; match.tier = 0;
                matches.add(match);
            }
            return out.put("ambiguous", true)
                    .put("candidates", candidatesJson(displayId, matches))
                    .put("error", "ambigu: node_id cocok " + found.size() + " elemen");
        }
        out.put("node", found.get(0));
        return out;
    }

    private static void findSignature(AccessibilityNodeInfo node, String signature,
                                      List<AccessibilityNodeInfo> out, int depth) {
        if (node == null || depth > 40 || out.size() >= 10) return;
        try {
            if (signature.equals(nodeSignature(node))) out.add(node);
            for (int i = 0; i < node.getChildCount(); i++) {
                findSignature(node.getChild(i), signature, out, depth + 1);
            }
        } catch (Exception ignored) {}
    }

    private static void findMatches(AccessibilityNodeInfo node, String query,
                                    boolean exact, List<AccessibilityNodeInfo> out,
                                    int depth) {
        if (node == null || depth > 40 || out.size() >= 50) return;
        try {
            if (!node.isPassword() && node.isEnabled()) {
                int tier = matchTier(clean(node.getText()),
                        clean(node.getContentDescription()), query, exact);
                if (tier >= 0) {
                    Rect r = new Rect();
                    node.getBoundsInScreen(r);
                    if (r.width() > 0 && r.height() > 0
                            && r.right <= SecondaryDisplayManager.HEIGHT + 2
                            && r.bottom <= SecondaryDisplayManager.HEIGHT + 2) {
                        out.add(node);
                    }
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                findMatches(node.getChild(i), query, exact, out, depth + 1);
            }
        } catch (Exception ignored) {}
    }

    /** Node tree lengkap layar kedua ala Agent-VScreen (maks 500 node). */
    public static JSONObject treeJson(Context ctx, int displayId) {
        JSONObject out = new JSONObject();
        try {
            String gate = gateError(ctx, displayId);
            if (gate != null) return out.put("ok", false).put("error", gate)
                    .put("source", "accessibility").put("displayId", displayId);
            Settled settled = settleRoots(displayId);
            List<AccessibilityNodeInfo> roots = settled.roots;
            if (roots.isEmpty()) {
                JSONObject empty = emptyDisplayJson(out, ctx, displayId);
                if (empty != null) return empty;
                return out.put("ok", false).put("source", "accessibility")
                        .put("displayId", displayId)
                        .put("error", "jendela layar kedua tidak terbukti");
            }
            AccessibilityNodeInfo root = roots.get(0);
            JSONArray nodes = new JSONArray();
            JSONArray windows = new JSONArray();
            int gen = beginSnapshot(displayId);
            for (AccessibilityNodeInfo r : roots) {
                windows.put(r.getPackageName() == null ? "" : r.getPackageName().toString());
                collectFull(displayId, r, nodes, 0);
            }
            out.put("generation", gen);
            out.put("settled", settled.settled);
            out.put("signature", settled.signature);
            out.put("windows", windows);
            out.put("ok", true).put("source", "accessibility")
                    .put("displayId", displayId)
                    .put("package", root.getPackageName() == null
                            ? "" : root.getPackageName().toString())
                    .put("count", nodes.length()).put("nodes", nodes);
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) {}
        }
        return out;
    }

    private static void collectFull(int displayId, AccessibilityNodeInfo node,
                                    JSONArray out, int depth) {
        if (node == null || depth > 40 || out.length() >= 500) return;
        try {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (r.right <= SecondaryDisplayManager.HEIGHT + 2
                    && r.bottom <= SecondaryDisplayManager.HEIGHT + 2) {
                JSONObject item = new JSONObject();
                item.put("node_id", assignNodeId(displayId, node));
                item.put("depth", depth);
                item.put("class", node.getClassName() == null
                        ? "" : node.getClassName().toString());
                item.put("package", node.getPackageName() == null
                        ? "" : node.getPackageName().toString());
                if (!node.isPassword()) {
                    item.put("text", clean(node.getText()));
                    item.put("desc", clean(node.getContentDescription()));
                } else {
                    item.put("password", true);
                }
                CharSequence viewId = node.getViewIdResourceName();
                if (viewId != null) item.put("viewId", viewId.toString());
                item.put("bounds", "[" + r.left + "," + r.top + "]["
                        + r.right + "," + r.bottom + "]");
                item.put("x", r.centerX()).put("y", r.centerY());
                item.put("clickable", node.isClickable());
                item.put("longClickable", node.isLongClickable());
                item.put("scrollable", node.isScrollable());
                item.put("editable", node.isEditable());
                item.put("enabled", node.isEnabled());
                item.put("focused", node.isFocused());
                item.put("checked", node.isChecked());
                item.put("selected", node.isSelected());
                item.put("childCount", node.getChildCount());
                JSONArray actions = new JSONArray();
                for (AccessibilityNodeInfo.AccessibilityAction action
                        : node.getActionList()) {
                    if (action != null && action.getLabel() != null) {
                        actions.put(action.getLabel().toString());
                    }
                }
                item.put("actions", actions);
                out.put(item);
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                collectFull(displayId, node.getChild(i), out, depth + 1);
                if (out.length() >= 500) return;
            }
        } catch (Exception ignored) {}
    }

    /** Daftar jendela: detail hanya layar kedua, display lain cuma jumlah. */
    public static JSONObject windowsJson(Context ctx, int displayId) {
        JSONObject out = new JSONObject();
        try {
            String gate = gateError(ctx, displayId);
            if (gate != null) return out.put("ok", false).put("error", gate);
            JSONArray windows = new JSONArray();
            int otherDisplayWindows = 0;
            List<AccessibilityWindowInfo> all = instance.allWindows();
            if (all != null) {
                for (AccessibilityWindowInfo window : all) {
                    if (window == null) continue;
                    int wd = Build.VERSION.SDK_INT >= 30 ? window.getDisplayId() : -1;
                    if (wd != displayId) { otherDisplayWindows++; continue; }
                    JSONObject item = new JSONObject();
                    item.put("displayId", wd);
                    item.put("type", window.getType());
                    item.put("active", window.isActive());
                    item.put("focused", window.isFocused());
                    CharSequence title = window.getTitle();
                    item.put("title", clean(title));
                    Rect r = new Rect();
                    window.getBoundsInScreen(r);
                    item.put("bounds", "[" + r.left + "," + r.top + "]["
                            + r.right + "," + r.bottom + "]");
                    AccessibilityNodeInfo root = window.getRoot();
                    item.put("package", root == null || root.getPackageName() == null
                            ? "" : root.getPackageName().toString());
                    windows.put(item);
                }
            }
            // Hanya display agent ini yang dirinci; display lain
            // (utama/agent lain) hanya dihitung, tidak dibaca isinya.
            JSONArray displays = new JSONArray();
            int otherDisplays = 0;
            android.hardware.display.DisplayManager dm =
                    (android.hardware.display.DisplayManager)
                            ctx.getSystemService(Context.DISPLAY_SERVICE);
            if (dm != null) {
                for (android.view.Display display : dm.getDisplays()) {
                    if (display.getDisplayId() != displayId) {
                        otherDisplays++;
                        continue;
                    }
                    JSONObject item = new JSONObject();
                    item.put("displayId", display.getDisplayId());
                    item.put("name", display.getName());
                    item.put("state", display.getState());
                    item.put("secondary", true);
                    item.put("mine", true);
                    displays.put(item);
                }
            }
            JSONObject counts = new JSONObject();
            counts.put(String.valueOf(displayId), windows.length());
            counts.put("other", otherDisplayWindows);
            out.put("ok", true).put("displayId", displayId)
                    .put("otherDisplayCount", otherDisplays)
                    .put("windows", windows)
                    .put("otherDisplayWindowCount", otherDisplayWindows)
                    .put("windowCountsByDisplay", counts)
                    .put("lastEventDisplayId", lastEventDisplayId)
                    .put("lastEventPackage", lastEventPackage)
                    .put("lastEventWindowId", lastEventWindowId)
                    .put("lastEventType", lastEventType)
                    .put("lastEventAtMs", lastEventAtMs)
                    .put("displays", displays);
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) {}
        }
        return out;
    }

    private static AccessibilityNodeInfo findBySelectorRoots(
            List<AccessibilityNodeInfo> roots, JSONObject selector) {
        List<AccessibilityNodeInfo> matches = new ArrayList<>();
        for (AccessibilityNodeInfo root : roots) findSelectorMatches(root, selector, matches, 0);
        int index = selector == null ? 0 : selector.optInt("index", 0);
        if (matches.isEmpty()) return null;
        return matches.get(Math.max(0, Math.min(index, matches.size() - 1)));
    }

    private static AccessibilityNodeInfo findBySelector(
            AccessibilityNodeInfo root, JSONObject selector) {
        List<AccessibilityNodeInfo> matches = new ArrayList<>();
        findSelectorMatches(root, selector, matches, 0);
        int index = selector == null ? 0 : selector.optInt("index", 0);
        if (matches.isEmpty()) return null;
        return matches.get(Math.max(0, Math.min(index, matches.size() - 1)));
    }

    private static void findSelectorMatches(AccessibilityNodeInfo node,
            JSONObject selector, List<AccessibilityNodeInfo> out, int depth) {
        if (node == null || selector == null || depth > 40 || out.size() >= 50) return;
        try {
            String wantText = selector.optString("text", "");
            String wantDesc = selector.optString("desc", "");
            if (wantDesc.isEmpty()) wantDesc = selector.optString("description", "");
            String wantId = selector.optString("viewId", "");
            String wantPackage = selector.optString("package", "");
            boolean exact = selector.optBoolean("exact");
            if (!node.isPassword()) {
                boolean hit = true;
                boolean any = false;
                // text/description dicocokkan ke text DAN contentDescription:
                // banyak aplikasi (YouTube header akun "ichihara", tab
                // "Anda"/"Akun") menaruh label hanya di contentDescription,
                // ui/tap_text sudah membaca keduanya. Selector lama hanya
                // getText sehingga wait_for timeout padahal teks terlihat.
                if (!wantText.isEmpty()) {
                    any = true;
                    hit &= matchTier(clean(node.getText()),
                            clean(node.getContentDescription()),
                            wantText, exact) >= 0;
                }
                if (!wantDesc.isEmpty()) {
                    any = true;
                    hit &= matchTier(clean(node.getText()),
                            clean(node.getContentDescription()),
                            wantDesc, exact) >= 0;
                }
                if (!wantPackage.isEmpty()) {
                    any = true;
                    CharSequence pkg = node.getPackageName();
                    hit &= pkg != null && wantPackage.equals(pkg.toString());
                }
                if (!wantId.isEmpty()) {
                    any = true;
                    CharSequence viewId = node.getViewIdResourceName();
                    hit &= viewId != null && (viewId.toString().equals(wantId)
                            || viewId.toString().endsWith("/" + wantId));
                }
                if (any && hit) {
                    Rect r = new Rect();
                    node.getBoundsInScreen(r);
                    if (r.width() > 0 && r.height() > 0
                            && r.right <= SecondaryDisplayManager.HEIGHT + 2
                            && r.bottom <= SecondaryDisplayManager.HEIGHT + 2) {
                        out.add(node);
                    }
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                findSelectorMatches(node.getChild(i), selector, out, depth + 1);
            }
        } catch (Exception ignored) {}
    }

    /** Aksi node: click/longClick/focus/scrollForward/scrollBackward. */
    public static JSONObject nodeAction(Context ctx, int displayId,
                                        JSONObject selector, String action) {
        JSONObject out = new JSONObject();
        try {
            String gate = gateError(ctx, displayId);
            if (gate != null) return out.put("ok", false).put("error", gate);
            List<AccessibilityNodeInfo> roots = instance.secondaryRoots(displayId);
            if (roots.isEmpty()) return out.put("ok", false)
                    .put("error", "jendela layar kedua tidak terbukti");
            String before = rootsSignature(roots);
            String nodeId = selector == null ? ""
                    : selector.optString("node_id", selector.optString("nodeId", ""));
            AccessibilityNodeInfo node;
            if (!nodeId.isEmpty()) {
                JSONObject resolved = resolveNodeId(displayId, roots, nodeId);
                if (resolved.has("error")) {
                    return out.put("ok", false).put("outcome", "not_sent")
                            .put("stale_node", resolved.optBoolean("stale_node"))
                            .put("ambiguous", resolved.optBoolean("ambiguous"))
                            .put("candidates", resolved.optJSONArray("candidates"))
                            .put("error", resolved.optString("error"));
                }
                node = (AccessibilityNodeInfo) resolved.opt("node");
                out.put("node_id", nodeId);
            } else {
                node = findBySelectorRoots(roots, selector);
            }
            if (node == null) return out.put("ok", false).put("outcome", "not_sent")
                    .put("error", "elemen tidak ditemukan di layar kedua");
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            out.put("displayId", displayId).put("source", "accessibility")
                    .put("bounds", "[" + r.left + "," + r.top + "]["
                            + r.right + "," + r.bottom + "]")
                    .put("action", action);
            boolean ok;
            switch (action == null ? "click" : action) {
                case "longClick": {
                    AccessibilityNodeInfo target = node.isLongClickable()
                            ? node : clickableAncestor(node);
                    ok = target != null && target.performAction(
                            AccessibilityNodeInfo.ACTION_LONG_CLICK);
                    if (!ok) ok = instance.gesture(displayId, r.centerX(),
                            r.centerY(), r.centerX(), r.centerY(), 650);
                    break;
                }
                case "focus":
                    // Fokus editable layar kedua mencuri keyboard layar
                    // utama; tolak, set-text tidak butuh fokus.
                    ok = false;
                    out.put("error", "fokus layar kedua ditolak demi "
                            + "keyboard layar utama; pakai set-text");
                    break;
                case "scrollForward":
                    ok = node.performAction(
                            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
                    break;
                case "scrollBackward":
                    ok = node.performAction(
                            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
                    break;
                default: {
                    ok = clickWithFallback(displayId, node, before, out);
                }
            }
            out.put("ok", ok);
            finishOutcome(out, displayId, before, ok);
            return out;
        } catch (Exception e) {
            try { out.put("ok", false).put("outcome", "unknown")
                    .put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) {}
            return out;
        }
    }

    /** Ketik/set text ke elemen editable (selector) atau fokus saat ini. */
    public static JSONObject setText(Context ctx, int displayId,
                                     JSONObject selector, String value) {
        JSONObject out = new JSONObject();
        try {
            String gate = gateError(ctx, displayId);
            if (gate != null) return out.put("ok", false).put("error", gate);
            List<AccessibilityNodeInfo> roots = instance.secondaryRoots(displayId);
            if (roots.isEmpty()) return out.put("ok", false)
                    .put("error", "jendela layar kedua tidak terbukti");
            AccessibilityNodeInfo root = roots.get(0);
            AccessibilityNodeInfo node = selector == null
                    || (selector.optString("text", "").isEmpty()
                            && selector.optString("desc", "").isEmpty()
                            && selector.optString("viewId", "").isEmpty())
                    ? root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    : findBySelectorRoots(roots, selector);
            if (node == null) return out.put("ok", false)
                    .put("error", "kolom teks tidak ditemukan/belum fokus");
            if (node.isPassword()) return out.put("ok", false)
                    .put("error", "kolom password tidak diisi agent");
            // Paste tanpa mencuri keyboard: JANGAN ACTION_CLICK, klik
            // kolom teks memicu IME tampil dan mencuri keyboard layar
            // utama pengguna (flicker). Coba SET_TEXT langsung, lalu
            // ACTION_FOCUS + SET_TEXT. Display kedua juga dipasang
            // imePolicy=hide di daemon service.
            android.os.Bundle args = new android.os.Bundle();
            args.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    value == null ? "" : value);
            String before = currentSignature(displayId);
            // Tanpa ACTION_FOCUS sama sekali: fokus editable layar
            // kedua mencuri IME layar utama (flicker v3.5). SET_TEXT
            // bekerja tanpa fokus; gagal dilaporkan jujur.
            boolean ok = node.performAction(
                    AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            if (node.isFocused()) {
                node.performAction(
                        AccessibilityNodeInfo.ACTION_CLEAR_FOCUS);
            }
            out.put("ok", ok).put("displayId", displayId)
                    .put("source", "accessibility")
                    .put("length", value == null ? 0 : value.length());
            finishOutcome(out, displayId, before, ok);
            return out;
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) {}
            return out;
        }
    }

    /** Scroll layar kedua: node scrollable pertama, fallback gesture. */
    public static JSONObject scroll(Context ctx, int displayId, String direction) {
        return scroll(ctx, displayId, direction, "", 10, false);
    }

    /** Scroll berulang sampai teks ketemu (until_text) ala DroidPod. */
    public static JSONObject scroll(Context ctx, int displayId, String direction,
                                    String untilText, int maxScrolls,
                                    boolean exact) {
        JSONObject out = new JSONObject();
        try {
            String gate = gateError(ctx, displayId);
            if (gate != null) return out.put("ok", false).put("error", gate)
                    .put("outcome", "not_sent");
            String before = currentSignature(displayId);
            int limit = untilText == null || untilText.isEmpty() ? 1
                    : Math.max(1, Math.min(30, maxScrolls));
            boolean found = false;
            int scrolls = 0;
            String method = "";
            for (int i = 0; i <= limit; i++) {
                if (untilText != null && !untilText.isEmpty()) {
                    List<AccessibilityNodeInfo> roots =
                            instance.secondaryRoots(displayId);
                    if (!roots.isEmpty()
                            && !findTierMatches(roots, untilText, exact).isEmpty()) {
                        found = true;
                        break;
                    }
                    if (i == limit) break;
                }
                JSONObject once = scrollOnce(displayId, direction);
                method = once.optString("method", method);
                if (!once.optBoolean("ok")) {
                    out.put("ok", false).put("method", method)
                            .put("scrolls", scrolls).put("found", found);
                    finishOutcome(out, displayId, before, scrolls > 0);
                    return out;
                }
                scrolls++;
                try { Thread.sleep(fastOutcome() ? 220 : 500); }
                catch (Exception ignored) {}
                if (untilText == null || untilText.isEmpty()) break;
            }
            boolean ok = untilText == null || untilText.isEmpty() || found;
            out.put("ok", ok).put("method", method).put("displayId", displayId)
                    .put("scrolls", scrolls).put("found", found);
            if (!ok) out.put("error", "teks tidak ketemu sesudah " + scrolls
                    + " scroll: " + untilText);
            finishOutcome(out, displayId, before, scrolls > 0);
            return out;
        } catch (Exception e) {
            try { out.put("ok", false).put("outcome", "unknown")
                    .put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) {}
            return out;
        }
    }

    private static JSONObject scrollOnce(int displayId, String direction)
            throws Exception {
        JSONObject out = new JSONObject();
        List<AccessibilityNodeInfo> roots = instance.secondaryRoots(displayId);
        boolean forward = !"up".equals(direction) && !"backward".equals(direction);
        for (AccessibilityNodeInfo root : roots) {
            AccessibilityNodeInfo scrollable = findScrollable(root, 0);
            if (scrollable != null && scrollable.performAction(forward
                    ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
                return out.put("ok", true).put("method", "node_scroll");
            }
        }
        int cx = SecondaryDisplayManager.WIDTH / 2;
        boolean ok = forward
                ? instance.gesture(displayId, cx, 900, cx, 420, 320)
                : instance.gesture(displayId, cx, 420, cx, 900, 320);
        return out.put("ok", ok).put("method", "accessibility_gesture");
    }

    private static AccessibilityNodeInfo findScrollable(
            AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 40) return null;
        if (node.isScrollable() && node.isEnabled()) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = findScrollable(node.getChild(i), depth + 1);
            if (found != null) return found;
        }
        return null;
    }

    /** Tunggu elemen muncul, atau hilang (text_gone), di layar kedua.
     *  Selector: text/desc/description/viewId/package + exact. */
    public static JSONObject waitFor(Context ctx, int displayId,
                                     JSONObject selector, int timeoutSec) {
        return waitForMs(ctx, displayId, selector,
                Math.max(1, Math.min(60, timeoutSec)) * 1000L);
    }

    /** Tunggu pintar: poll 100ms, lanjut begitu elemen muncul/hilang. */
    public static JSONObject waitForMs(Context ctx, int displayId,
                                       JSONObject selector, long timeoutMs) {
        JSONObject out = new JSONObject();
        long started = System.currentTimeMillis();
        long deadline = started
                + Math.max(100, Math.min(120000, timeoutMs));
        boolean gone = selector != null && (selector.optBoolean("text_gone")
                || selector.optBoolean("gone"));
        try {
            while (System.currentTimeMillis() < deadline) {
                String gate = gateError(ctx, displayId);
                if (gate != null) return out.put("ok", false).put("error", gate);
                List<AccessibilityNodeInfo> roots = instance.secondaryRoots(displayId);
                AccessibilityNodeInfo foundNode = roots.isEmpty() ? null
                        : findBySelectorRoots(roots, selector);
                boolean present = foundNode != null;
                if (present && !gone) {
                    Rect fr = new Rect();
                    foundNode.getBoundsInScreen(fr);
                    out.put("matchedText", clean(foundNode.getText()).isEmpty()
                            ? clean(foundNode.getContentDescription())
                            : clean(foundNode.getText()))
                            .put("bounds", "[" + fr.left + "," + fr.top + "]["
                                    + fr.right + "," + fr.bottom + "]");
                }
                if (gone && !present) {
                    return out.put("ok", true).put("found", false).put("gone", true)
                            .put("displayId", displayId)
                            .put("waitedMs", System.currentTimeMillis() - started);
                }
                if (!gone && present) {
                    return out.put("ok", true).put("found", true).put("gone", false)
                            .put("displayId", displayId)
                            .put("waitedMs", System.currentTimeMillis() - started);
                }
                Thread.sleep(100);
            }
            return out.put("ok", false).put("found", !gone).put("gone", gone)
                    .put("waitedMs", System.currentTimeMillis() - started)
                    .put("error", gone
                            ? "elemen masih ada sampai timeout"
                            : "elemen tidak muncul sampai timeout");
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) {}
            return out;
        }
    }

    /** Gesture tap/swipe aksesibilitas khusus display kedua (API 30+). */
    public static boolean gestureTapSwipe(Context ctx, int displayId,
                                          float x1, float y1, float x2, float y2,
                                          long durationMs) {
        if (gateError(ctx, displayId) != null || instance == null) return false;
        return instance.gesture(displayId, x1, y1, x2, y2, durationMs);
    }

    /** Double-tap atomik satu gesture: dua stroke terjadwal 130ms apart.
     *  Dua panggilan tap terpisah lewat HTTP terlalu lambat (>300ms) sehingga
     *  emulator Windows/desktop hanya melihat dua klik tunggal (pilih ikon),
     *  bukan klik ganda (buka ikon). Satu dispatch = timing pasti. */
    public static boolean gestureDoubleTap(Context ctx, int displayId,
                                           float x, float y) {
        if (gateError(ctx, displayId) != null || instance == null) return false;
        return instance.doubleTap(displayId, x, y);
    }

    private boolean doubleTap(int displayId, float x, float y) {
        if (Build.VERSION.SDK_INT < 30) return false;
        try {
            GestureDescription.Builder builder = new GestureDescription.Builder();
            builder.setDisplayId(displayId);
            for (long startMs : new long[]{0L, 130L}) {
                Path path = new Path();
                path.moveTo(x, y);
                builder.addStroke(new GestureDescription.StrokeDescription(
                        path, startMs, 50L));
            }
            CountDownLatch latch = new CountDownLatch(1);
            boolean[] completed = {false};
            boolean dispatched = dispatchGesture(builder.build(),
                    new GestureResultCallback() {
                        @Override public void onCompleted(GestureDescription g) {
                            completed[0] = true;
                            latch.countDown();
                        }
                        @Override public void onCancelled(GestureDescription g) {
                            latch.countDown();
                        }
                    }, null);
            if (!dispatched) return false;
            latch.await(3, TimeUnit.SECONDS);
            return completed[0];
        } catch (Exception e) {
            return false;
        }
    }

    private boolean gesture(int displayId, float x1, float y1,
                            float x2, float y2, long durationMs) {
        if (Build.VERSION.SDK_INT < 30) return false;
        try {
            Path path = new Path();
            path.moveTo(x1, y1);
            if (x1 != x2 || y1 != y2) path.lineTo(x2, y2);
            GestureDescription.Builder builder = new GestureDescription.Builder();
            builder.setDisplayId(displayId);
            builder.addStroke(new GestureDescription.StrokeDescription(
                    path, 0, Math.max(40, durationMs)));
            CountDownLatch latch = new CountDownLatch(1);
            boolean[] completed = {false};
            boolean dispatched = dispatchGesture(builder.build(),
                    new GestureResultCallback() {
                        @Override public void onCompleted(GestureDescription g) {
                            completed[0] = true;
                            latch.countDown();
                        }
                        @Override public void onCancelled(GestureDescription g) {
                            latch.countDown();
                        }
                    }, null);
            if (!dispatched) return false;
            latch.await(3, TimeUnit.SECONDS);
            return completed[0];
        } catch (Exception e) {
            return false;
        }
    }
}
