package com.kerenpandi.musemanager;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Alokasi murni maks 4 layar kedua, satu layar per agent.
 *
 * Kelas ini sengaja tanpa dependensi Android/org.json supaya aturan
 * alokasinya bisa diuji unit di JVM biasa (lihat
 * tools/display-allocation-test). Kunci agent = identitas persisten
 * (id agent hasil pairing ed25519), bukan nama tampil yang bisa sama.
 *
 * Aturan:
 * - Agent yang sudah punya layar selalu dapat layar yang sama.
 * - Agent baru dapat slot bebas terendah (1..4).
 * - Layar penuh: agent kelima masuk antrean FIFO, TIDAK merebut layar
 *   agent lain. Begitu slot bebas, antrean terdepan langsung dipromosikan
 *   memegang slot itu (reservasi), jadi pendatang baru tidak menyalip.
 * - Reservasi/antrean yang diam terlalu lama kedaluwarsa supaya slot
 *   tidak terkunci agent mati; pelepasan idle display aktif diatur pool
 *   (yang tahu layar sedang dipakai operasi atau tidak).
 */
public final class DisplayAllocation {
    public static final int MAX_DISPLAYS = 4;
    /** Antrean tanpa heartbeat lebih lama dari ini dianggap mati. */
    public static final long QUEUE_TIMEOUT_MS = 5 * 60 * 1000L;

    public static final class Result {
        public final int slot;      // 1..4, atau -1 bila antre
        public final boolean queued;
        public final int position;  // posisi antre 1-based, 0 bila tidak antre
        public final int preferredSlot; // 0 = bebas, 1..4 pilihan eksplisit
        public final boolean conflict;  // pilihan eksplisit sedang dipakai agent lain
        public final int movedFrom;     // slot lama bila pindah ke pilihan, 0 bila tidak
        Result(int slot, boolean queued, int position) {
            this(slot, queued, position, 0, false, 0);
        }
        Result(int slot, boolean queued, int position, int preferredSlot,
                boolean conflict, int movedFrom) {
            this.slot = slot; this.queued = queued; this.position = position;
            this.preferredSlot = preferredSlot; this.conflict = conflict;
            this.movedFrom = movedFrom;
        }
    }

    private static final class Owner {
        String key;
        String label;
        long allocatedAtMs;
        long lastUsedMs;
    }

    private final Owner[] owners = new Owner[MAX_DISPLAYS];
    /** FIFO: kunci agent -> [label, heartbeat terakhir]. */
    private final LinkedHashMap<String, String> queueLabels =
            new LinkedHashMap<>();
    private final LinkedHashMap<String, Long> queueSeen =
            new LinkedHashMap<>();
    /** Pilihan slot eksplisit antrean: kunci agent -> slot 1..4 (0 bebas). */
    private final LinkedHashMap<String, Integer> queuePreferred =
            new LinkedHashMap<>();

    /** Minta layar buat agent. Slot -1 + queued=true bila penuh. */
    public synchronized Result acquire(String key, String label, long nowMs) {
        return acquire(key, label, nowMs, 0);
    }

    /**
     * Minta layar, opsional slot eksplisit 1..4 (0 = bebas terendah).
     * Pilihan eksplisit DIHORMATI: slot kosong langsung diberikan walau
     * bukan terendah; agent yang sudah punya layar lain pindah ke slot
     * pilihan yang kosong; slot pilihan dipakai agent lain = conflict
     * (tidak merebut, tidak diam-diam memberi layar lain). Agent baru
     * yang slot pilihannya terisi antre khusus slot itu.
     */
    public synchronized Result acquire(String key, String label, long nowMs,
            int preferredSlot) {
        int preferred = preferredSlot >= 1 && preferredSlot <= MAX_DISPLAYS
                ? preferredSlot : 0;
        reapQueue(nowMs);
        int existing = slotOf(key);
        if (existing > 0) {
            owners[existing - 1].label = label;
            owners[existing - 1].lastUsedMs = nowMs;
            if (preferred == 0 || preferred == existing) {
                return new Result(existing, false, 0, preferred, false, 0);
            }
            if (owners[preferred - 1] == null
                    && !waiterAheadFor(preferred, key)) {
                Owner moved = owners[existing - 1];
                owners[existing - 1] = null;
                owners[preferred - 1] = moved;
                queueLabels.remove(key); queueSeen.remove(key);
                queuePreferred.remove(key);
                promote(nowMs);
                return new Result(preferred, false, 0, preferred, false,
                        existing);
            }
            return new Result(existing, false, 0, preferred, true, 0);
        }
        if (preferred > 0) {
            if (owners[preferred - 1] == null
                    && !waiterAheadFor(preferred, key)) {
                owners[preferred - 1] = newOwner(key, label, nowMs);
                queueLabels.remove(key); queueSeen.remove(key);
                queuePreferred.remove(key);
                return new Result(preferred, false, 0, preferred, false, 0);
            }
            queueLabels.put(key, label);
            queueSeen.put(key, nowMs);
            queuePreferred.put(key, preferred);
            return new Result(-1, true, positionOf(key), preferred,
                    owners[preferred - 1] != null, 0);
        }
        for (int i = 0; i < MAX_DISPLAYS; i++) {
            if (owners[i] == null && !waiterAheadFor(i + 1, key)) {
                owners[i] = newOwner(key, label, nowMs);
                queueLabels.remove(key); queueSeen.remove(key);
                queuePreferred.remove(key);
                return new Result(i + 1, false, 0, 0, false, 0);
            }
        }
        queueLabels.put(key, label);
        queueSeen.put(key, nowMs);
        queuePreferred.put(key, 0);
        return new Result(-1, true, positionOf(key), 0, false, 0);
    }

    /** Ada antrean lebih depan yang menunggu slot ini (atau slot bebas)? */
    private boolean waiterAheadFor(int slot, String key) {
        for (String queuedKey : queueLabels.keySet()) {
            if (queuedKey.equals(key)) return false;
            Integer pref = queuePreferred.get(queuedKey);
            if (pref == null || pref == 0 || pref == slot) return true;
        }
        return false;
    }

    private Owner newOwner(String key, String label, long nowMs) {
        Owner o = new Owner();
        o.key = key; o.label = label;
        o.allocatedAtMs = nowMs; o.lastUsedMs = nowMs;
        return o;
    }

    /** Heartbeat pemakaian layar/antrean. */
    public synchronized void touch(String key, long nowMs) {
        int slot = slotOf(key);
        if (slot > 0) owners[slot - 1].lastUsedMs = nowMs;
        else if (queueSeen.containsKey(key)) queueSeen.put(key, nowMs);
    }

    public synchronized int slotOf(String key) {
        if (key == null) return -1;
        for (int i = 0; i < MAX_DISPLAYS; i++) {
            if (owners[i] != null && key.equals(owners[i].key)) return i + 1;
        }
        return -1;
    }

    public synchronized String ownerKey(int slot) {
        Owner o = owner(slot);
        return o == null ? null : o.key;
    }

    public synchronized String ownerLabel(int slot) {
        Owner o = owner(slot);
        return o == null ? "" : o.label;
    }

    public synchronized long lastUsedMs(int slot) {
        Owner o = owner(slot);
        return o == null ? 0 : o.lastUsedMs;
    }

    public synchronized long allocatedAtMs(int slot) {
        Owner o = owner(slot);
        return o == null ? 0 : o.allocatedAtMs;
    }

    private Owner owner(int slot) {
        return slot >= 1 && slot <= MAX_DISPLAYS ? owners[slot - 1] : null;
    }

    public synchronized int activeCount() {
        int n = 0;
        for (Owner o : owners) if (o != null) n++;
        return n;
    }

    public synchronized boolean isQueued(String key) {
        return key != null && queueLabels.containsKey(key);
    }

    public synchronized int positionOf(String key) {
        int pos = 1;
        for (String k : queueLabels.keySet()) {
            if (k.equals(key)) return pos;
            pos++;
        }
        return 0;
    }

    /** Daftar antrean [kunci,label,posisi] urut FIFO. */
    public synchronized List<String[]> queueSnapshot() {
        List<String[]> out = new ArrayList<>();
        int pos = 1;
        for (Map.Entry<String, String> e : queueLabels.entrySet()) {
            out.add(new String[]{e.getKey(), e.getValue(),
                    String.valueOf(pos++)});
        }
        return out;
    }

    /**
     * Lepas layar agent (STOP per layar/unlock/revoke/idle). Antrean
     * terdepan langsung dipromosikan ke slot yang bebas itu.
     * Return slot yang dilepas, atau -1 bila agent tidak punya layar
     * (antrean agent itu tetap dikeluarkan).
     */
    public synchronized int release(String key, long nowMs) {
        queueLabels.remove(key);
        queueSeen.remove(key);
        queuePreferred.remove(key);
        int slot = slotOf(key);
        if (slot < 0) return -1;
        owners[slot - 1] = null;
        promote(nowMs);
        return slot;
    }

    /** Lepas slot tertentu (STOP dari panel), promosikan antrean. */
    public synchronized String releaseSlot(int slot, long nowMs) {
        Owner o = owner(slot);
        if (o == null) return null;
        String key = o.key;
        owners[slot - 1] = null;
        promote(nowMs);
        return key;
    }

    /** Kosongkan semua alokasi + antrean (STOP bridge). */
    public synchronized void clear() {
        for (int i = 0; i < MAX_DISPLAYS; i++) owners[i] = null;
        queueLabels.clear();
        queueSeen.clear();
        queuePreferred.clear();
    }

    /** Buang antrean basi, lalu promosikan bila ada slot bebas. */
    public synchronized void reapQueue(long nowMs) {
        Iterator<Map.Entry<String, Long>> it =
                queueSeen.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Long> e = it.next();
            if (nowMs - e.getValue() > QUEUE_TIMEOUT_MS) {
                queueLabels.remove(e.getKey());
                queuePreferred.remove(e.getKey());
                it.remove();
            }
        }
        promote(nowMs);
    }

    private void promote(long nowMs) {
        for (int i = 0; i < MAX_DISPLAYS && !queueLabels.isEmpty(); i++) {
            if (owners[i] != null) continue;
            String chosen = null;
            for (String queuedKey : queueLabels.keySet()) {
                Integer pref = queuePreferred.get(queuedKey);
                if (pref == null || pref == 0 || pref == i + 1) {
                    chosen = queuedKey;
                    break;
                }
            }
            if (chosen == null) continue;
            String label = queueLabels.remove(chosen);
            Long seen = queueSeen.remove(chosen);
            queuePreferred.remove(chosen);
            owners[i] = newOwner(chosen, label, nowMs);
            owners[i].lastUsedMs = seen == null ? nowMs : seen;
        }
    }
}
