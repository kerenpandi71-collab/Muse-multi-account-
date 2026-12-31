package com.kerenpandi.musemanager;

/**
 * Uji unit alokasi 4 layar (JVM biasa, tanpa Android):
 *   javac -d /tmp/alloc-test \
 *     android/app/src/main/java/com/kerenpandi/musemanager/DisplayAllocation.java \
 *     tools/display-allocation-test/com/kerenpandi/musemanager/DisplayAllocationTest.java
 *   java -cp /tmp/alloc-test com.kerenpandi.musemanager.DisplayAllocationTest
 */
public final class DisplayAllocationTest {
    private static int checks = 0;

    private static void eq(Object want, Object got, String what) {
        checks++;
        if (want == null ? got != null : !want.equals(got)) {
            throw new AssertionError(what + ": mau=" + want + " dapat=" + got);
        }
    }

    public static void main(String[] args) {
        DisplayAllocation a = new DisplayAllocation();
        long t = 1_000_000L;

        // Empat agent pertama dapat layar 1..4 berbeda.
        eq(1, a.acquire("agent:1", "Agent 1", t).slot, "agent1 slot");
        eq(2, a.acquire("agent:2", "Agent 2", t).slot, "agent2 slot");
        eq(3, a.acquire("agent:3", "Agent 3", t).slot, "agent3 slot");
        eq(4, a.acquire("agent:4", "Agent 4", t).slot, "agent4 slot");
        eq(4, a.activeCount(), "aktif 4");

        // Agent yang sama selalu layar yang sama, tidak makan slot baru.
        eq(2, a.acquire("agent:2", "Agent 2", t + 1000).slot, "agent2 lagi");
        eq(4, a.activeCount(), "aktif tetap 4");

        // Agent kelima + keenam antre FIFO, tidak merebut layar siapa pun.
        DisplayAllocation.Result r5 = a.acquire("agent:5", "Agent 5", t);
        eq(-1, r5.slot, "agent5 belum dapat layar");
        eq(true, r5.queued, "agent5 antre");
        eq(1, r5.position, "agent5 posisi 1");
        eq(2, a.acquire("agent:6", "Agent 6", t).position, "agent6 posisi 2");
        eq("agent:1", a.ownerKey(1), "layar1 tidak direbut");
        eq("agent:4", a.ownerKey(4), "layar4 tidak direbut");

        // Heartbeat antre memperbarui posisi tetap, tidak dobel antre.
        eq(1, a.acquire("agent:5", "Agent 5", t + 60_000).position,
                "agent5 heartbeat posisi tetap");

        // STOP layar 2: agent5 (terdepan) langsung dipromosikan ke slot 2,
        // agent6 naik posisi 1, layar lain tidak berubah.
        eq(2, a.release("agent:2", t + 61_000), "lepas agent2 slot2");
        eq("agent:5", a.ownerKey(2), "agent5 promosi slot2");
        eq(2, a.slotOf("agent:5"), "agent5 slotOf 2");
        eq(1, a.positionOf("agent:6"), "agent6 posisi 1 sesudah promosi");
        eq("agent:1", a.ownerKey(1), "layar1 tetap");
        eq("agent:3", a.ownerKey(3), "layar3 tetap");

        // Pendatang baru tidak menyalip antrean agent6 walau... slot penuh,
        // jadi ia antre di belakang agent6.
        eq(2, a.acquire("agent:7", "Agent 7", t + 62_000).position,
                "agent7 antre belakang agent6");

        // Lepas slot dari panel (STOP per layar): promosi berikutnya.
        eq("agent:3", a.releaseSlot(3, t + 63_000), "STOP panel slot3");
        eq("agent:6", a.ownerKey(3), "agent6 promosi slot3");
        eq(1, a.positionOf("agent:7"), "agent7 posisi 1");

        // Antrean basi (>5 menit tanpa heartbeat) dibuang.
        a.reapQueue(t + 63_000 + DisplayAllocation.QUEUE_TIMEOUT_MS + 1);
        eq(0, a.positionOf("agent:7"), "agent7 antre basi dibuang");
        eq(false, a.isQueued("agent:7"), "agent7 tidak antre lagi");

        // Slot bebas sesudah antrean bersih bisa diambil agent baru.
        eq(1, a.release("agent:1", t + 400_000), "lepas agent1");
        eq(1, a.acquire("agent:8", "Agent 8", t + 400_000).slot,
                "agent8 dapat slot1 bebas terendah");

        // clear: semua kosong (STOP bridge).
        a.clear();
        eq(0, a.activeCount(), "clear aktif 0");
        eq(1, a.acquire("agent:9", "Agent 9", t).slot, "sesudah clear slot1");

        // Pilihan slot eksplisit dihormati (bug layar 3-4).
        DisplayAllocation b = new DisplayAllocation();
        eq(4, b.acquire("agent:15", "Agent 15", t, 4).slot, "minta slot4 dapat 4");
        eq(3, b.acquire("agent:16", "Agent 16", t, 3).slot, "minta slot3 dapat 3");
        eq(1, b.acquire("agent:17", "Agent 17", t).slot, "bebas dapat terendah 1");
        DisplayAllocation.Result conf = b.acquire("agent:17", "Agent 17", t, 4);
        eq(true, conf.conflict, "slot4 terisi conflict");
        eq(1, conf.slot, "conflict tetap layar sendiri 1");
        eq("agent:15", b.ownerKey(4), "slot4 tidak direbut");
        DisplayAllocation.Result queuedPref = b.acquire("agent:18", "Agent 18", t, 4);
        eq(true, queuedPref.queued, "agent baru minta slot4 terisi antre");
        eq(4, queuedPref.preferredSlot, "antre khusus slot4");
        eq(2, b.acquire("agent:19", "Agent 19", t).slot,
                "agent bebas tidak terhalang antre slot4, dapat 2");
        b.release("agent:15", t + 1000);
        eq(4, b.slotOf("agent:18"), "antre slot4 promosi ke 4");
        DisplayAllocation.Result moved = b.acquire("agent:17", "Agent 17", t, 3);
        eq(true, moved.conflict, "pindah ke slot3 terisi conflict");
        b.release("agent:16", t + 2000);
        // slot3 bebas tapi antrean kosong: pindah berhasil.
        DisplayAllocation.Result moved2 = b.acquire("agent:17", "Agent 17", t, 3);
        eq(3, moved2.slot, "pindah ke slot3 kosong");
        eq(1, moved2.movedFrom, "movedFrom 1");

        System.out.println("DisplayAllocationTest OK (" + checks + " cek)");
    }
}
