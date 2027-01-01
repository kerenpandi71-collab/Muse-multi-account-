package com.kerenpandi.musemanager;

import android.content.Context;
import android.graphics.Bitmap;
import java.util.concurrent.locks.ReentrantLock;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Pool maks EMPAT layar kedua, satu layar per agent.
 *
 * - Layar dibuat malas: hanya saat agent pertama butuh (lock/launch/
 *   input/tree/look/ui/windows/batch/display-start). Mulai Kerja tidak
 *   membuat layar apa pun, hemat RAM.
 * - Agent kelima antre FIFO (DisplayAllocation), tidak merebut layar
 *   agent lain; begitu ada slot bebas ia dipromosikan.
 * - Antrean serial PER LAYAR: operasi agent berbeda jalan paralel di
 *   thread masing-masing; operasi agent yang sama diserialkan kunci
 *   slotnya (ReentrantLock, batch yang memanggil ui/status internal
 *   tidak deadlock).
 * - Layar dilepas saat agent idle lama, STOP per layar, unlock,
 *   display-stop, atau identitas dicabut. STOP bridge melepas semua.
 * - Baca/input hanya layar sendiri: pemanggil router selalu membawa
 *   Session agent itu; tidak ada jalur ke layar agent lain.
 */
public final class BridgeDisplayPool {
    public static final int MAX_DISPLAYS = DisplayAllocation.MAX_DISPLAYS;
    /** Diam lebih lama dari ini = layar dilepas buat agent antre. */
    public static final long IDLE_TIMEOUT_MS = 10 * 60 * 1000L;
    /** Reservasi tanpa display aktif lepas cepat: agent mati tidak
     *  mengunci slot dan membuat agent lain antre padahal layar kosong. */
    public static final long RESERVATION_IDLE_MS = 90 * 1000L;

    /** Sesi layar satu agent hasil alokasi. */
    public static final class Session {
        public final String key;
        public final String label;
        public final int slot;          // 1..4, -1 bila antre
        public final boolean queued;
        public final int position;      // posisi antre, 0 bila tidak antre
        public final SecondaryDisplayManager manager; // null bila antre
        public final int preferredSlot;
        public final boolean slotConflict;

        Session(String key, String label, int slot, boolean queued,
                int position, SecondaryDisplayManager manager) {
            this(key, label, slot, queued, position, manager, 0, false);
        }
        Session(String key, String label, int slot, boolean queued,
                int position, SecondaryDisplayManager manager,
                int preferredSlot, boolean slotConflict) {
            this.key = key; this.label = label; this.slot = slot;
            this.queued = queued; this.position = position;
            this.manager = manager;
            this.preferredSlot = preferredSlot;
            this.slotConflict = slotConflict;
        }

        public int displayId() {
            return manager == null ? -1 : manager.displayId();
        }
    }

    private final Context context;
    private final BridgeAuditLogger audit;
    private final DisplayAllocation allocation = new DisplayAllocation();
    private final SecondaryDisplayManager[] managers =
            new SecondaryDisplayManager[MAX_DISPLAYS];
    private final ReentrantLock[] slotLocks = new ReentrantLock[MAX_DISPLAYS];

    public BridgeDisplayPool(Context context, BridgeAuditLogger audit) {
        this.context = context.getApplicationContext();
        this.audit = audit;
        for (int i = 0; i < MAX_DISPLAYS; i++) slotLocks[i] = new ReentrantLock();
    }

    public ReentrantLock slotLock(int slot) {
        return slotLocks[Math.max(1, Math.min(MAX_DISPLAYS, slot)) - 1];
    }

    private synchronized SecondaryDisplayManager managerForSlot(int slot) {
        if (managers[slot - 1] == null) {
            managers[slot - 1] =
                    new SecondaryDisplayManager(context, audit, slot);
        }
        return managers[slot - 1];
    }

    /**
     * Ambil/buat layar agent ini. createDisplay=true membuat VirtualDisplay
     * sekarang bila belum aktif (720x1440, IME hide di daemon service).
     * Agent kelima: Session queued, manager null.
     */
    public Session ensure(String key, String label, boolean createDisplay) {
        return ensure(key, label, createDisplay, 0);
    }

    /** ensure + pilihan slot eksplisit 1..4 (0 bebas), dihormati. */
    public Session ensure(String key, String label, boolean createDisplay,
            int preferredSlot) {
        reapIdle();
        DisplayAllocation.Result r = allocation.acquire(key, label,
                System.currentTimeMillis(), preferredSlot);
        if (r.queued) {
            audit.log("[" + label + "] antre layar"
                    + (r.preferredSlot > 0 ? " " + r.preferredSlot : "")
                    + " posisi " + r.position
                    + " (tidak merebut layar agent lain)");
            return new Session(key, label, -1, true, r.position, null,
                    r.preferredSlot, r.conflict);
        }
        if (r.movedFrom > 0) {
            SecondaryDisplayManager old = managers[r.movedFrom - 1];
            if (old != null) { old.stop(); old.setOwner("", ""); }
            BridgeFloatingPreview.hideSlot(r.movedFrom);
            audit.log("[" + label + "] pindah Layar " + r.movedFrom
                    + " -> Layar " + r.slot + " (pilihan eksplisit)");
        }
        if (r.conflict) {
            audit.log("[" + label + "] minta Layar " + r.preferredSlot
                    + " tapi dipakai agent lain; tetap Layar " + r.slot);
            SecondaryDisplayManager manager = managerForSlot(r.slot);
            manager.setOwner(key, label);
            return new Session(key, label, r.slot, false, 0, manager,
                    r.preferredSlot, true);
        }
        SecondaryDisplayManager manager = managerForSlot(r.slot);
        manager.setOwner(key, label);
        if (createDisplay && !manager.isActive()) {
            ReentrantLock lock = slotLock(r.slot);
            lock.lock();
            try {
                // Cek ulang di dalam kunci: request paralel agent sama
                // tidak membuat display dua kali.
                if (!manager.isActive()) {
                    JSONObject started = manager.start();
                    audit.log("[" + label + "] layar " + r.slot + " dibuat id="
                            + manager.displayId() + " aktif="
                            + started.optBoolean("active")
                            + " mode=" + started.optString("displayMode", "?"));
                    maybeLaunchHome(manager);
                }
            } finally {
                lock.unlock();
            }
        }
        allocation.touch(key, System.currentTimeMillis());
        return new Session(key, label, r.slot, false, 0, manager,
                r.preferredSlot, false);
    }

    /**
     * Layar baru kosong tidak punya frame buat look/preview. Layar
     * pertama yang aktif membuka aplikasi sendiri sebagai isi awal
     * (perilaku lama); layar berikutnya TIDAK membuka WebView profil
     * lagi (hemat RAM + tidak mengganggu sesi profil), agent langsung
     * launch aplikasi tujuannya.
     */
    private void maybeLaunchHome(SecondaryDisplayManager manager) {
        if (!manager.isActive()) return;
        if (!manager.launchedPackage().isEmpty()) return;
        synchronized (this) {
            for (SecondaryDisplayManager m : managers) {
                if (m != null && m != manager && m.isActive()
                        && context.getPackageName().equals(m.launchedPackage())) {
                    return;
                }
            }
        }
        manager.launch(context.getPackageName());
    }

    /** Sesi agent tanpa alokasi/buat layar (status). Null bila belum punya. */
    public Session peek(String key, String label) {
        int slot = allocation.slotOf(key);
        if (slot > 0) {
            SecondaryDisplayManager manager = managerForSlot(slot);
            manager.setOwner(key, label);
            return new Session(key, label, slot, false, 0, manager);
        }
        int pos = allocation.positionOf(key);
        if (pos > 0) return new Session(key, label, -1, true, pos, null);
        return null;
    }

    public void touch(String key) {
        allocation.touch(key, System.currentTimeMillis());
    }

    /**
     * Lepas layar idle lama. Slot yang sedang menjalankan operasi
     * (kunci terpegang) tidak dilepas di tengah jalan.
     */
    public void reapIdle() {
        long now = System.currentTimeMillis();
        allocation.reapQueue(now);
        for (int slot = 1; slot <= MAX_DISPLAYS; slot++) {
            String key = allocation.ownerKey(slot);
            if (key == null) continue;
            SecondaryDisplayManager mgr = managers[slot - 1];
            long limit = (mgr != null && mgr.isActive())
                    ? IDLE_TIMEOUT_MS : RESERVATION_IDLE_MS;
            if (now - allocation.lastUsedMs(slot) <= limit) continue;
            ReentrantLock lock = slotLock(slot);
            if (!lock.tryLock()) continue;
            try {
                // Cek ulang: agent bisa baru aktif sesudah tryLock.
                if (System.currentTimeMillis() - allocation.lastUsedMs(slot)
                        <= limit) continue;
                String label = allocation.ownerLabel(slot);
                SecondaryDisplayManager manager = managers[slot - 1];
                allocation.release(key, System.currentTimeMillis());
                if (manager != null) {
                    manager.stop();
                    manager.setOwner("", "");
                }
                audit.log("layar " + slot + " (" + label
                        + ") dilepas: idle >" + (IDLE_TIMEOUT_MS / 60000)
                        + " menit");
            } finally {
                lock.unlock();
            }
        }
    }

    /** STOP satu layar dari panel/agent: layar lain + bridge tetap jalan. */
    public JSONObject stopSlot(int slot, String reason) {
        JSONObject out = new JSONObject();
        if (slot < 1 || slot > MAX_DISPLAYS) {
            try {
                out.put("ok", false).put("error", "slot layar 1-4");
            } catch (Exception ignored) {}
            return out;
        }
        ReentrantLock lock = slotLock(slot);
        lock.lock();
        try {
            String label = allocation.ownerLabel(slot);
            SecondaryDisplayManager manager = managers[slot - 1];
            boolean wasActive = manager != null && manager.isActive();
            allocation.releaseSlot(slot, System.currentTimeMillis());
            if (manager != null) {
                manager.stop();
                manager.setOwner("", "");
            }
            BridgeFloatingPreview.hideSlot(slot);
            audit.log("layar " + slot + (label.isEmpty() ? "" : " (" + label + ")")
                    + " STOP" + (reason == null || reason.isEmpty()
                            ? "" : ": " + reason)
                    + "; layar lain + bridge tetap jalan");
            out.put("ok", true).put("slot", slot).put("number", slot)
                    .put("label", "Layar " + slot)
                    .put("stopped", true).put("wasActive", wasActive)
                    .put("agent", label)
                    .put("displays", displaysJson(null))
                    .put("note", "Hanya layar " + slot
                            + " berhenti; layar agent lain dan bridge tetap jalan.");
        } catch (Exception ignored) {
        } finally {
            lock.unlock();
        }
        return out;
    }

    /** Lepas layar agent (unlock/display-stop/revoke). */
    public JSONObject stopAgent(String key, String label, String reason) {
        int slot = allocation.slotOf(key);
        if (slot < 0) {
            allocation.release(key, System.currentTimeMillis());
            JSONObject out = new JSONObject();
            try {
                out.put("ok", true).put("released", false)
                        .put("note", "agent ini belum punya layar");
            } catch (Exception ignored) {}
            return out;
        }
        return stopSlot(slot, reason);
    }

    /** STOP bridge / bebaskan semua: semua layar dilepas, antrean kosong. */
    public void stopAll(String reason) {
        for (int slot = 1; slot <= MAX_DISPLAYS; slot++) {
            ReentrantLock lock = slotLock(slot);
            lock.lock();
            try {
                SecondaryDisplayManager manager = managers[slot - 1];
                if (manager != null) {
                    manager.stop();
                    manager.setOwner("", "");
                }
            } finally {
                lock.unlock();
            }
        }
        allocation.clear();
        BridgeFloatingPreview.hideAll();
        // Guard sisa overlay global sesudah layar terakhir lepas.
        try {
            DaemonHelper.get(context, audit).releaseDisplayViaService(0);
        } catch (Throwable ignored) {}
        audit.log("semua layar dilepas" + (reason == null ? "" : ": " + reason));
    }

    /**
     * daemon service baru terikat: upgrade layar privat fallback yang sudah
     * teralokasi ke layar daemon ADB trusted, slot + pemilik tetap sama.
     * Layar yang belum teralokasi tidak dibuat (malas).
     */
    public void upgradeOnBound() {
        for (int slot = 1; slot <= MAX_DISPLAYS; slot++) {
            String key = allocation.ownerKey(slot);
            if (key == null) continue;
            SecondaryDisplayManager manager = managers[slot - 1];
            if (manager == null) continue;
            if (manager.isActive() && manager.viaDaemon()) continue;
            ReentrantLock lock = slotLock(slot);
            if (!lock.tryLock()) continue;
            try {
                String label = allocation.ownerLabel(slot);
                String pkg = manager.launchedPackage();
                if (manager.isActive()) manager.stop();
                manager.setOwner(key, label);
                JSONObject started = manager.start();
                audit.log("layar " + slot + " (" + label
                        + ") upgrade daemon ADB aktif="
                        + started.optBoolean("active") + " id="
                        + manager.displayId());
                if (manager.isActive() && !pkg.isEmpty()) manager.launch(pkg);
                else maybeLaunchHome(manager);
            } finally {
                lock.unlock();
            }
        }
    }

    // ---- Kompatibilitas panel/status lama: layar utama = aktif terendah ----

    public SecondaryDisplayManager primaryManager() {
        SecondaryDisplayManager firstAllocated = null;
        for (int slot = 1; slot <= MAX_DISPLAYS; slot++) {
            SecondaryDisplayManager m = managers[slot - 1];
            if (m == null) continue;
            if (m.isActive()) return m;
            if (firstAllocated == null
                    && allocation.ownerKey(slot) != null) firstAllocated = m;
        }
        return firstAllocated;
    }

    public boolean isActive() {
        SecondaryDisplayManager m = primaryManager();
        return m != null && m.isActive();
    }

    public boolean anyActive() { return isActive(); }

    public int activeCount() {
        int n = 0;
        for (SecondaryDisplayManager m : managers) {
            if (m != null && m.isActive()) n++;
        }
        return n;
    }

    public int displayId() {
        SecondaryDisplayManager m = primaryManager();
        return m == null ? -1 : m.displayId();
    }

    public String launchedPackage() {
        SecondaryDisplayManager m = primaryManager();
        return m == null ? "" : m.launchedPackage();
    }

    public Bitmap previewSnapshot() {
        SecondaryDisplayManager m = primaryManager();
        return m == null ? null : m.previewSnapshot();
    }

    public SecondaryDisplayManager managerForSlotPanel(int slot) {
        return slot >= 1 && slot <= MAX_DISPLAYS ? managers[slot - 1] : null;
    }

    public String ownerLabel(int slot) { return allocation.ownerLabel(slot); }

    /** displayId ini layar kedua aktif milik pool? (gate aksesibilitas) */
    public boolean isPoolDisplay(int displayId) {
        return managerForDisplayId(displayId) != null;
    }

    public SecondaryDisplayManager managerForDisplayId(int displayId) {
        if (displayId <= 0) return null;
        for (SecondaryDisplayManager m : managers) {
            if (m != null && m.isActive() && m.displayId() == displayId) {
                return m;
            }
        }
        return null;
    }

    public String launchedPackageFor(int displayId) {
        SecondaryDisplayManager m = managerForDisplayId(displayId);
        return m == null ? "" : m.launchedPackage();
    }

    public void markLaunchVerified(int displayId, String packageName) {
        SecondaryDisplayManager m = managerForDisplayId(displayId);
        if (m != null) m.markLaunchVerified(packageName);
    }

    public void clearLaunchedPackage(int displayId, String packageName) {
        SecondaryDisplayManager m = managerForDisplayId(displayId);
        if (m != null) m.clearLaunchedPackage(packageName);
    }

    public JSONObject daemonStatus() {
        return managerForSlot(1).daemonStatus();
    }

    /** Status empat layar buat panel + API. callerKey boleh null (panel). */
    public JSONArray displaysJson(String callerKey) {
        JSONArray arr = new JSONArray();
        long now = System.currentTimeMillis();
        for (int slot = 1; slot <= MAX_DISPLAYS; slot++) {
            JSONObject item = new JSONObject();
            try {
                SecondaryDisplayManager m = managers[slot - 1];
                String ownerKey = allocation.ownerKey(slot);
                String owner = allocation.ownerLabel(slot);
                boolean active = m != null && m.isActive();
                item.put("slot", slot);
                item.put("number", slot);
                item.put("label", "Layar " + slot);
                item.put("agent", owner);
                item.put("owner", owner);
                item.put("displayId", m == null ? -1 : m.displayId());
                item.put("active", active);
                item.put("state", active ? "aktif"
                        : ownerKey != null ? "dipesan" : "kosong");
                item.put("stateLabel", active ? "aktif"
                        : ownerKey != null ? "dipesan" : "kosong");
                item.put("app", m == null ? "" : m.launchedPackage());
                item.put("launchedPackage",
                        m == null ? "" : m.launchedPackage());
                item.put("viaDaemon", m != null && m.viaDaemon());
                item.put("displayMode", m == null ? "none"
                        : m.status().optString("displayMode", "none"));
                item.put("width", SecondaryDisplayManager.WIDTH);
                item.put("height", SecondaryDisplayManager.HEIGHT);
                item.put("mine", callerKey != null
                        && callerKey.equals(ownerKey));
                long last = allocation.lastUsedMs(slot);
                item.put("idleSec", ownerKey == null || last == 0 ? -1
                        : Math.max(0, (now - last) / 1000));
                item.put("previewFloating",
                        BridgeFloatingPreview.isShowing(slot));
            } catch (Exception ignored) {}
            arr.put(item);
        }
        return arr;
    }

    public JSONArray queueJson() {
        JSONArray arr = new JSONArray();
        for (String[] row : allocation.queueSnapshot()) {
            try {
                arr.put(new JSONObject()
                        .put("agent", row[1])
                        .put("position", Integer.parseInt(row[2])));
            } catch (Exception ignored) {}
        }
        return arr;
    }

    /** Ringkasan status pool + posisi agent pemanggil. */
    public JSONObject poolStatusJson(String callerKey, String callerLabel) {
        JSONObject out = new JSONObject();
        try {
            out.put("maxDisplays", MAX_DISPLAYS);
            out.put("activeDisplays", activeCount());
            out.put("allocatedDisplays", allocation.activeCount());
            out.put("displays", displaysJson(callerKey));
            out.put("queue", queueJson());
            out.put("idleTimeoutSec", IDLE_TIMEOUT_MS / 1000);
            Session mine = callerKey == null ? null
                    : peek(callerKey, callerLabel);
            out.put("mySlot", mine == null ? -1 : mine.slot);
            out.put("myDisplayId", mine == null ? -1 : mine.displayId());
            out.put("displayId", mine == null ? -1 : mine.displayId());
            out.put("queued", mine != null && mine.queued);
            out.put("queuePosition", mine == null ? 0 : mine.position);
        } catch (Exception ignored) {}
        return out;
    }

    /** Bentuk screenLock lama buat klien lama, isi per-layar. */
    public JSONObject screenLockJson(String callerKey) {
        JSONObject out = new JSONObject();
        try {
            SecondaryDisplayManager primary = primaryManager();
            out.put("mode", "per_display");
            out.put("maxDisplays", MAX_DISPLAYS);
            out.put("activeDisplays", activeCount());
            out.put("holder", primary == null
                    || primary.ownerLabel().isEmpty()
                    ? JSONObject.NULL : primary.ownerLabel());
            out.put("queue", queueJson());
            out.put("displays", displaysJson(callerKey));
            out.put("idleTimeoutSec", IDLE_TIMEOUT_MS / 1000);
            out.put("note", "Tiap agent layar sendiri (maks 4); "
                    + "agent kelima antre FIFO.");
        } catch (Exception ignored) {}
        return out;
    }

    /** Status layar agent pemanggil (kompat secondaryDisplay lama). */
    public JSONObject callerStatusJson(String callerKey, String callerLabel) {
        Session mine = callerKey == null ? null : peek(callerKey, callerLabel);
        if (mine != null && mine.manager != null) {
            JSONObject status = mine.manager.status();
            try {
                status.put("mine", true);
                status.put("queued", false);
            } catch (Exception ignored) {}
            return status;
        }
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("active", false);
            out.put("slot", -1);
            out.put("displayId", -1);
            out.put("width", SecondaryDisplayManager.WIDTH);
            out.put("height", SecondaryDisplayManager.HEIGHT);
            out.put("agent", callerLabel == null ? "" : callerLabel);
            out.put("queued", mine != null && mine.queued);
            out.put("queuePosition", mine == null ? 0 : mine.position);
            out.put("stateLabel", mine != null && mine.queued
                    ? "antre" : "kosong");
            out.put("note", mine != null && mine.queued
                    ? "4 layar penuh; kamu antre posisi " + mine.position
                    : "Layar dibuat saat perintah layar pertama (lock/launch/look/tree).");
        } catch (Exception ignored) {}
        return out;
    }

    /** Status layar utama buat panel (belum ada agent = kosong jujur). */
    public JSONObject status() {
        SecondaryDisplayManager primary = primaryManager();
        if (primary != null) return primary.status();
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("active", false);
            out.put("slot", -1);
            out.put("displayId", -1);
            out.put("width", SecondaryDisplayManager.WIDTH);
            out.put("height", SecondaryDisplayManager.HEIGHT);
            out.put("stateLabel", "kosong");
            out.put("displayMode", "none");
            out.put("viaDaemon", false);
            out.put("lastError", "");
            out.put("note", "Belum ada layar; dibuat malas saat agent butuh.");
        } catch (Exception ignored) {}
        return out;
    }

    /** Ringkasan satu blok buat panel empat layar. */
    public String summary() {
        StringBuilder sb = new StringBuilder();
        JSONArray displays = displaysJson(null);
        for (int i = 0; i < displays.length(); i++) {
            JSONObject d = displays.optJSONObject(i);
            if (d == null) continue;
            if (i > 0) sb.append('\n');
            sb.append("Layar ").append(d.optInt("slot")).append(": ");
            String state = d.optString("stateLabel", "kosong");
            if ("kosong".equals(state)) {
                sb.append("kosong");
            } else {
                sb.append(d.optString("agent", "-"))
                        .append(" · ").append(state);
                String app = d.optString("app", "");
                if (!app.isEmpty()) sb.append(" · ").append(app);
                if (d.optBoolean("active")) {
                    sb.append(" · ID ").append(d.optInt("displayId"));
                }
            }
        }
        JSONArray queue = queueJson();
        if (queue.length() > 0) {
            sb.append("\nAntre: ");
            for (int i = 0; i < queue.length(); i++) {
                JSONObject q = queue.optJSONObject(i);
                if (i > 0) sb.append(", ");
                sb.append(q == null ? "?" : q.optString("agent", "?"));
            }
        }
        return sb.toString();
    }
}
