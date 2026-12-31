package com.kerenpandi.musemanager;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Mode cepat: rangkaian aksi satu perintah, jalan seluruhnya di HP.
 *
 * Dulu tiap langkah bolak-balik jaringan (tap -> tunggu -> baca layar ->
 * tap) plus outcome tidur 450ms + settle tree s/d 2 detik per aksi.
 * Batch menghilangkan keduanya: langkah dieksekusi berurutan di thread
 * bridge, sebelum tap/node/set-text elemen ditunggu pintar (poll 100ms,
 * lanjut begitu muncul, bukan tidur tetap), layar hanya dibaca saat
 * langkah membutuhkannya (wait_for/ui eksplisit), dan hasil per langkah
 * + total waktu dilaporkan sekali di akhir.
 *
 * Keamanan sama seperti endpoint tunggal: router memeriksa token +
 * alokasi layar agent ini sebelum masuk sini, semua aksi hanya layar
 * agent itu sendiri (input dipaksa displayId layarnya), audit per
 * agent. Batch agent berbeda jalan paralel di layar masing-masing.
 * Tidak ada shell/terminal di batch.
 */
public final class BridgeBatch {
    private BridgeBatch() {}

    public static JSONObject run(AndroidControlBridge bridge,
                                 BridgeAuditLogger audit, String agent,
                                 JSONObject body,
                                 BridgeDisplayPool.Session session) {
        JSONObject out = new JSONObject();
        long started = System.currentTimeMillis();
        JSONArray results = new JSONArray();
        try {
            JSONArray steps = body == null ? null : body.optJSONArray("steps");
            if (steps == null || steps.length() == 0) {
                return out.put("ok", false)
                        .put("error", "steps kosong: kirim array langkah");
            }
            if (steps.length() > 50) {
                return out.put("ok", false)
                        .put("error", "steps maks 50 per rangkaian");
            }
            boolean stopOnError = body == null
                    || !body.has("stopOnError") || body.optBoolean("stopOnError");
            long totalTimeoutMs = body == null ? 120000
                    : Math.max(1000, Math.min(300000,
                            body.optLong("timeoutMs", 120000)));
            Context ctx = bridge.context();
            audit.log("[" + agent + "] batch mode cepat " + steps.length()
                    + " langkah");
            BridgeAccessibilityService.setFastOutcome(true);
            boolean allOk = true;
            try {
                for (int i = 0; i < steps.length(); i++) {
                    JSONObject step = steps.optJSONObject(i);
                    long stepStart = System.currentTimeMillis();
                    JSONObject result;
                    String action = step == null ? ""
                            : step.optString("action",
                                    step.optString("type", ""));
                    try {
                        if (System.currentTimeMillis() - started
                                > totalTimeoutMs) {
                            result = new JSONObject().put("ok", false)
                                    .put("error", "timeout total rangkaian");
                        } else {
                            result = runStep(bridge, ctx, action, step, session);
                        }
                    } catch (Throwable e) {
                        result = new JSONObject().put("ok", false)
                                .put("error", String.valueOf(e.getMessage()));
                    }
                    JSONObject entry = new JSONObject()
                            .put("step", i)
                            .put("action", action)
                            .put("ok", result.optBoolean("ok"))
                            .put("elapsedMs",
                                    System.currentTimeMillis() - stepStart)
                            .put("result", result);
                    results.put(entry);
                    audit.log("[" + agent + "] batch langkah " + i + " "
                            + action + " -> " + result.optBoolean("ok")
                            + " (" + entry.optLong("elapsedMs") + "ms)");
                    if (!result.optBoolean("ok")) {
                        allOk = false;
                        if (stopOnError) break;
                    }
                }
            } finally {
                BridgeAccessibilityService.setFastOutcome(false);
            }
            out.put("ok", allOk)
                    .put("mode", "batch_cepat")
                    .put("stepsTotal", steps.length())
                    .put("stepsRun", results.length())
                    .put("totalElapsedMs",
                            System.currentTimeMillis() - started)
                    .put("displayId", session.displayId())
                    .put("slot", session.slot)
                    .put("results", results);
            if (!allOk) {
                JSONObject last = results.optJSONObject(results.length() - 1);
                out.put("error", "langkah " + (last == null ? -1
                        : last.optInt("step")) + " gagal: "
                        + (last == null ? "?"
                                : last.optJSONObject("result") == null ? "?"
                                        : last.optJSONObject("result")
                                                .optString("error", "?")));
            }
            audit.log("[" + agent + "] batch selesai ok=" + allOk + " "
                    + results.length() + "/" + steps.length() + " langkah, "
                    + out.optLong("totalElapsedMs") + "ms");
        } catch (Throwable e) {
            try {
                out.put("ok", false).put("error", String.valueOf(e.getMessage()))
                        .put("results", results)
                        .put("totalElapsedMs",
                                System.currentTimeMillis() - started);
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static long stepTimeoutMs(JSONObject step, long fallback) {
        if (step == null) return fallback;
        if (step.has("timeoutMs")) {
            return Math.max(100, Math.min(120000, step.optLong("timeoutMs")));
        }
        if (step.has("timeoutSec")) {
            return Math.max(1, Math.min(120, step.optInt("timeoutSec"))) * 1000L;
        }
        return fallback;
    }

    /** Tunggu pintar elemen selector muncul sebelum aksi (poll 100ms). */
    private static JSONObject waitSelector(Context ctx, int displayId,
                                           JSONObject step, long timeoutMs) {
        boolean hasSelector = step != null
                && (!step.optString("text", "").isEmpty()
                        || !step.optString("description",
                                step.optString("desc", "")).isEmpty()
                        || !step.optString("viewId", "").isEmpty()
                        || !step.optString("package", "").isEmpty());
        if (!hasSelector) return null;
        JSONObject selector = new JSONObject();
        try {
            selector.put("text", step.optString("text", ""));
            selector.put("description", step.optString("description",
                    step.optString("desc", "")));
            selector.put("viewId", step.optString("viewId", ""));
            selector.put("package", step.optString("package", ""));
            // Selector tunggu: exact bila langkah minta exact (default
            // tap_text batch exact), supaya "Anda" tidak menunggu "Beranda".
            selector.put("exact", !step.has("exact")
                    || step.optBoolean("exact"));
        } catch (Exception ignored) {}
        JSONObject waited = BridgeAccessibilityService.waitForMs(
                ctx, displayId, selector, timeoutMs);
        return waited.optBoolean("ok") ? null : waited;
    }

    private static JSONObject runStep(AndroidControlBridge bridge, Context ctx,
                                      String action, JSONObject step,
                                      BridgeDisplayPool.Session session)
            throws Exception {
        int did = session.displayId();
        if (step == null) {
            return new JSONObject().put("ok", false)
                    .put("error", "langkah bukan objek");
        }
        switch (action) {
            case "launch": {
                JSONObject result = session.manager.launch(
                        step.optString("package", ""));
                if (!result.optBoolean("ok", true)
                        && result.has("error")) return result;
                String waitText = step.optString("waitText",
                        step.optString("wait_text", ""));
                if (!waitText.isEmpty()) {
                    JSONObject selector = new JSONObject()
                            .put("text", waitText)
                            .put("exact", step.optBoolean("exact"));
                    JSONObject waited = BridgeAccessibilityService.waitForMs(
                            ctx, did, selector,
                            stepTimeoutMs(step, 15000));
                    result.put("waited", waited);
                    if (!waited.optBoolean("ok")) {
                        result.put("ok", false)
                                .put("error", "aplikasi dibuka tapi teks \""
                                        + waitText + "\" tidak muncul");
                    } else {
                        result.put("ok", true);
                    }
                } else if (!result.has("ok")) {
                    result.put("ok", true);
                }
                return result;
            }
            case "tap_text":
            case "tap-text":
            case "tapText": {
                JSONObject waited = waitSelector(ctx, did, step,
                        stepTimeoutMs(step, 10000));
                if (waited != null) return waited.put("outcome", "not_sent");
                boolean exact = !step.has("exact") || step.optBoolean("exact");
                return BridgeAccessibilityService.tapText(ctx, did,
                        step.optString("text", ""), exact,
                        step.optInt("index", 0), step.has("index"),
                        step.optString("node_id",
                                step.optString("nodeId", "")));
            }
            case "node": {
                JSONObject waited = waitSelector(ctx, did, step,
                        stepTimeoutMs(step, 10000));
                if (waited != null) return waited.put("outcome", "not_sent");
                return BridgeAccessibilityService.nodeAction(ctx, did, step,
                        step.optString("nodeAction",
                                step.optString("op", "click")));
            }
            case "set_text":
            case "set-text": {
                JSONObject waited = waitSelector(ctx, did, step,
                        stepTimeoutMs(step, 10000));
                if (waited != null) return waited;
                // Paste/set-text langsung, bukan mengetik per huruf.
                return BridgeAccessibilityService.setText(ctx, did, step,
                        step.optString("value", step.optString("textValue", "")));
            }
            case "scroll":
                return BridgeAccessibilityService.scroll(ctx, did,
                        step.optString("direction", "down"),
                        step.optString("until_text",
                                step.optString("untilText", "")),
                        step.optInt("maxScrolls", 10),
                        step.optBoolean("exact"));
            case "wait_for":
            case "wait-for":
            case "wait":
                return BridgeAccessibilityService.waitForMs(ctx, did, step,
                        stepTimeoutMs(step, 10000));
            case "nav": {
                String nav = step.optString("nav",
                        step.optString("target", ""));
                int keyCode = "back".equals(nav) ? 4
                        : "home".equals(nav) ? 3
                        : "recents".equals(nav) ? 187 : -1;
                if (keyCode < 0) {
                    return new JSONObject().put("ok", false)
                            .put("error", "nav: back/home/recents");
                }
                return bridge.input().input(new JSONObject()
                        .put("type", "key").put("displayId", did)
                        .put("keyCode", keyCode), did);
            }
            case "input": {
                // Salin langkah, paksa layar agent ini: tidak ada
                // fallback layar utama/agent lain walau langkah
                // menyebut display lain.
                JSONObject input = new JSONObject(step.toString());
                input.remove("action");
                input.put("displayId", did);
                if (!input.has("type")) {
                    input.put("type", step.optString("inputType", "tap"));
                }
                return bridge.input().input(input, did);
            }
            case "sleep": {
                long ms = Math.max(0, Math.min(10000,
                        step.optLong("ms", 0)));
                Thread.sleep(ms);
                return new JSONObject().put("ok", true).put("sleptMs", ms);
            }
            case "ui":
                // Baca layar sendiri hanya bila langkah eksplisit minta.
                return bridge.uiJson(session);
            case "status":
                return new JSONObject().put("ok", true)
                        .put("slot", session.slot)
                        .put("displayId", did)
                        .put("display", session.manager.status())
                        .put("displays", bridge.displays()
                                .displaysJson(session.key));
            default:
                return new JSONObject().put("ok", false)
                        .put("error", "action batch tidak dikenal: " + action
                                + " (launch/tap_text/node/set_text/scroll/"
                                + "wait_for/nav/input/sleep/ui/status)");
        }
    }
}
