package com.kerenpandi.musemanager;

import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * MCP (Model Context Protocol) server di bridge yang sama: endpoint
 * POST /mcp, JSON-RPC 2.0 streamable HTTP, wajib Bearer token agent
 * pairing (diperiksa router sebelum sampai sini).
 *
 * Tools memetakan ke endpoint bridge yang sudah ada lewat
 * BridgeCommandRouter.routeInternal, jadi alokasi layar per agent
 * (maks 4, kelima antre), audit per agent, dan pengaman perintah
 * destruktif tetap berlaku persis.
 * Token tidak pernah ikut di konfig/instruksi yang disalin panel.
 */
public final class BridgeMcp {
    public static final String PROTOCOL_VERSION = "2025-03-26";
    public static final String SERVER_NAME = "muse-manager-ruang-kerja";
    public static final String SERVER_VERSION = "1.7";
    /** Tools jalur ChatGPT: tanpa stop bridge/ssh/install. Terminal
     *  shell daemon bawaan UID 2000 (destruktif ditolak) + force_stop. */
    private static final java.util.Set<String> CHATGPT_TOOLS =
            new java.util.HashSet<>(java.util.Arrays.asList(
                    "status", "apps", "ram", "lock", "unlock", "launch",
                    "look", "look_grid", "tree", "ui", "windows",
                    "accessibility", "tap_text", "input", "node",
                    "set_text", "scroll", "wait_for", "nav", "ocr",
                    "terminal", "force_stop", "termux_status", "display_start",
                    "display_stop", "batch",
                    "workspace_status", "workspace_list", "workspace_read",
                    "workspace_write", "workspace_mkdir",
                    "workspace_delete", "workspace_run",
                    "workspace_run_async", "workspace_toolchain_install",
                    "workspace_job_status", "workspace_job_stop",
                    "workspace_install_apk"));

    private BridgeMcp() {}

    /** Tangani satu request JSON-RPC. Balasan selalu JSON-RPC. */
    public static JSONObject handle(BridgeCommandRouter router,
                                    BridgeAuthentication.Identity identity,
                                    JSONObject request) {
        return handle(router, identity, request, false);
    }

    /** chatgpt=true: endpoint /mcp-chatgpt, tools dibatasi allowlist. */
    public static JSONObject handle(BridgeCommandRouter router,
                                    BridgeAuthentication.Identity identity,
                                    JSONObject request, boolean chatgpt) {
        JSONObject out = new JSONObject();
        Object id = request == null ? null : request.opt("id");
        try {
            out.put("jsonrpc", "2.0");
            if (id != null) out.put("id", id);
            String method = request == null ? "" : request.optString("method", "");
            JSONObject params = request == null ? null
                    : request.optJSONObject("params");
            switch (method) {
                case "initialize": {
                    String clientVersion = params == null ? PROTOCOL_VERSION
                            : params.optString("protocolVersion", PROTOCOL_VERSION);
                    JSONObject result = new JSONObject()
                            .put("protocolVersion", clientVersion)
                            .put("capabilities", new JSONObject()
                                    .put("tools", new JSONObject()
                                            .put("listChanged", false)))
                            .put("serverInfo", new JSONObject()
                                    .put("name", chatgpt
                                            ? "muse-manager-chatgpt"
                                            : SERVER_NAME)
                                    .put("version", SERVER_VERSION))
                            .put("instructions",
                                    (chatgpt
                                    ? "Kamu ChatGPT terhubung ke Ruang Kerja "
                                    + "Muse Manager di HP pengguna lewat OAuth. "
                                    + "Layar kedua terisolasi, layar utama "
                                    + "tidak boleh diganggu. Tools dibatasi: "
                                    + "tidak ada stop bridge/SSH/install "
                                    + "bebas. Terminal daemon UID 2000 atau "
                                    + "Termux, perintah destruktif ditolak. "
                                    + "Buat memodifikasi dan membangun "
                                    + "aplikasi pakai workspace_* tools: "
                                    + "workspace khusus ChatGPT terisolasi, "
                                    + "HOME guest adalah workspace, /sdcard "
                                    + "tidak di-bind, file hanya path relatif "
                                    + "di workspace. workspace_status dulu; "
                                    + "bila toolchain belum siap panggil "
                                    + "workspace_toolchain_install sekali dan "
                                    + "pantau workspace_job_status. Tulis "
                                    + "source dengan workspace_write, build "
                                    + "panjang dengan workspace_run_async, "
                                    + "install APK hasil build dengan "
                                    + "workspace_install_apk ke user 0, lalu "
                                    + "uji di layar kedua. Jangan sentuh "
                                    + "data profil, layar utama, pairing, "
                                    + "atau Muse Manager sendiri. Lihat "
                                    + "look/tree dulu, jangan tap buta, "
                                    + "teks dirangkai lalu set_text sekali. "
                                    + "Buat melihat UI: lock dulu, lalu "
                                    + "look. Bila tool internal error "
                                    + "berulang, URL tunnel mungkin "
                                    + "berputar: minta pengguna Salin URL "
                                    + "MCP terbaru dari panel Terminal dan "
                                    + "ganti URL plugin, jangan mengarang "
                                    + "hasil pengamatan."
                                    : "Ruang Kerja Muse Manager: layar kedua "
                                    + "terisolasi di HP pengguna, layar utama "
                                    + "tidak boleh diganggu. Kamu punya "
                                    + "layar sendiri (maks 4 agent, kelima "
                                    + "antre). Lock opsional, perintah layar langsung membuat layarmu sendiri, "
                                    + "lihat look/tree dulu, jangan tap "
                                    + "koordinat buta. Perintah terminal "
                                    + "destruktif butuh konfirmasi pengguna."));
                    return out.put("result", result);
                }
                case "notifications/initialized":
                case "notifications/cancelled":
                    return out.put("result", new JSONObject());
                case "ping":
                    return out.put("result", new JSONObject());
                case "tools/list":
                    return out.put("result", new JSONObject()
                            .put("tools", toolsList(chatgpt)));
                case "tools/call": {
                    String name = params == null ? ""
                            : params.optString("name", "");
                    JSONObject args = params == null ? null
                            : params.optJSONObject("arguments");
                    if (args == null) args = new JSONObject();
                    if (chatgpt && !CHATGPT_TOOLS.contains(name)) {
                        return out.put("result", toolError(
                                "tool tidak diizinkan untuk ChatGPT: " + name
                                + " (jalur ChatGPT dibatasi, tanpa "
                                + "stop/SSH/install)"));
                    }
                    return out.put("result",
                            callTool(router, identity, name, args, chatgpt));
                }
                default:
                    return out.put("error", new JSONObject()
                            .put("code", -32601)
                            .put("message", "method tidak dikenal: " + method));
            }
        } catch (Exception e) {
            try {
                out.remove("result");
                out.put("error", new JSONObject()
                        .put("code", -32603)
                        .put("message", String.valueOf(e.getMessage())));
            } catch (Exception ignored) {}
            return out;
        }
    }

    private static JSONObject callTool(BridgeCommandRouter router,
                                       BridgeAuthentication.Identity identity,
                                       String name, JSONObject args,
                                       boolean chatgpt) throws Exception {
        String method;
        String path;
        JSONObject body = new JSONObject();
        switch (name) {
            case "status": method = "GET"; path = "/v1/status"; break;
            case "apps": method = "GET"; path = "/v1/apps"; break;
            case "ram": method = "GET"; path = "/v1/ram"; break;
            case "tree": method = "GET"; path = "/v1/tree"; break;
            case "ui": method = "GET"; path = "/v1/ui"; break;
            case "windows": method = "GET"; path = "/v1/windows"; break;
            case "accessibility": method = "GET"; path = "/v1/accessibility"; break;
            case "look": method = "GET"; path = "/v1/screen.jpg"; break;
            case "look_full": method = "GET"; path = "/v1/screen-full.jpg"; break;
            case "look_grid": method = "GET"; path = "/v1/screen-grid.jpg"; break;
            case "ocr": method = "GET"; path = "/v1/ocr"; break;
            case "lock":
                method = "POST"; path = "/v1/lock";
                if (args.has("slot")) body.put("slot", args.optInt("slot", 0));
                break;
            case "unlock": method = "POST"; path = "/v1/unlock"; break;
            case "launch":
                method = "POST"; path = "/v1/launch";
                body.put("package", args.optString("package", ""));
                if (args.has("slot")) body.put("slot", args.optInt("slot", 0));
                break;
            case "tap_text":
                method = "POST"; path = "/v1/tap-text";
                body.put("text", args.optString("text", ""));
                body.put("exact", args.optBoolean("exact"));
                if (args.has("index")) body.put("index", args.optInt("index", 0));
                if (args.has("node_id")) body.put("node_id", args.optString("node_id", ""));
                break;
            case "input":
                method = "POST"; path = "/v1/input";
                body = new JSONObject(args.toString());
                break;
            case "node":
                method = "POST"; path = "/v1/node";
                body = new JSONObject(args.toString());
                break;
            case "set_text":
                method = "POST"; path = "/v1/set-text";
                body = new JSONObject(args.toString());
                break;
            case "scroll":
                method = "POST"; path = "/v1/scroll";
                body.put("direction", args.optString("direction", "down"));
                if (args.has("until_text")) {
                    body.put("until_text", args.optString("until_text", ""));
                }
                if (args.has("maxScrolls")) {
                    body.put("maxScrolls", args.optInt("maxScrolls", 10));
                }
                body.put("exact", args.optBoolean("exact"));
                break;
            case "wait_for":
                method = "POST"; path = "/v1/wait-for";
                body = new JSONObject(args.toString());
                break;
            case "nav":
                method = "POST"; path = "/v1/nav";
                body.put("action", args.optString("action", ""));
                break;
            case "terminal":
                method = "POST"; path = "/v1/terminal";
                body.put("command", args.optString("command", ""));
                // ChatGPT: shell daemon bawaan UID 2000 atau Termux,
                // destruktif selalu ditolak tanpa konfirmasi.
                String shell = args.optString("shell", "daemon");
                body.put("shell", "termux".equals(shell) ? "termux" : "daemon");
                body.put("confirmDestructive",
                        !chatgpt && args.optBoolean("confirmDestructive"));
                body.put("timeoutSec", args.optInt("timeoutSec", 0));
                break;
            case "force_stop":
                method = "POST"; path = "/v1/force-stop";
                body.put("package", args.optString("package", ""));
                break;
            case "termux_status": method = "GET"; path = "/v1/termux/status"; break;
            case "termux_install":
                method = "POST"; path = "/v1/termux/install"; break;
            case "ssh_status": method = "GET"; path = "/v1/ssh/status"; break;
            case "ssh_start": method = "POST"; path = "/v1/ssh/start"; break;
            case "ssh_stop": method = "POST"; path = "/v1/ssh/stop"; break;
            case "display_start":
                method = "POST"; path = "/v1/display/start"; break;
            case "display_stop":
                method = "POST"; path = "/v1/display/stop"; break;
            case "workspace_status":
                method = "POST"; path = "/v1/chatgpt-workspace/status"; break;
            case "workspace_list":
                method = "POST"; path = "/v1/chatgpt-workspace/list";
                body = new JSONObject(args.toString()); break;
            case "workspace_read":
                method = "POST"; path = "/v1/chatgpt-workspace/read";
                body = new JSONObject(args.toString()); break;
            case "workspace_write":
                method = "POST"; path = "/v1/chatgpt-workspace/write";
                body = new JSONObject(args.toString()); break;
            case "workspace_mkdir":
                method = "POST"; path = "/v1/chatgpt-workspace/mkdir";
                body = new JSONObject(args.toString()); break;
            case "workspace_delete":
                method = "POST"; path = "/v1/chatgpt-workspace/delete";
                body = new JSONObject(args.toString()); break;
            case "workspace_run":
                method = "POST"; path = "/v1/chatgpt-workspace/run";
                body = new JSONObject(args.toString()); break;
            case "workspace_run_async":
                method = "POST"; path = "/v1/chatgpt-workspace/run-async";
                body = new JSONObject(args.toString()); break;
            case "workspace_toolchain_install":
                method = "POST";
                path = "/v1/chatgpt-workspace/toolchain-install"; break;
            case "workspace_job_status":
                method = "POST"; path = "/v1/chatgpt-workspace/job-status";
                body = new JSONObject(args.toString()); break;
            case "workspace_job_stop":
                method = "POST"; path = "/v1/chatgpt-workspace/job-stop";
                body = new JSONObject(args.toString()); break;
            case "workspace_install_apk":
                method = "POST"; path = "/v1/chatgpt-workspace/install-apk";
                body = new JSONObject(args.toString()); break;
            case "batch":
                method = "POST"; path = "/v1/batch";
                body = new JSONObject(args.toString());
                break;
            case "stop": method = "POST"; path = "/v1/stop"; break;
            default:
                return toolError("tool tidak dikenal: " + name);
        }
        BridgeCommandRouter.Response response =
                router.routeInternal(method, path, identity, body, true);
        // Status ringkas buat ChatGPT: status penuh belasan KB
        // (tail tunnel, diag IME, fingerprint) lewat tunnel gratis
        // yang diperlambat bikin tool timeout/internal error.
        if (chatgpt && "status".equals(name) && response.binary == null
                && response.body != null) {
            slimChatGptStatus(response.body);
        }
        JSONArray content = new JSONArray();
        if (response.binary != null) {
            content.put(new JSONObject()
                    .put("type", "image")
                    .put("data", Base64.encodeToString(
                            response.binary, Base64.NO_WRAP))
                    .put("mimeType", response.contentType));
        } else {
            content.put(new JSONObject()
                    .put("type", "text")
                    .put("text", response.body.toString()));
        }
        JSONObject result = new JSONObject().put("content", content);
        // ok=false di body juga error tool, walau HTTP 200, supaya
        // ChatGPT tidak membaca kegagalan sebagai hasil sukses.
        if (response.code >= 400 || (response.body != null
                && response.body.has("ok")
                && !response.body.optBoolean("ok", true))) {
            result.put("isError", true);
        }
        return result;
    }

    private static void slimChatGptStatus(JSONObject body) {
        // Whitelist ringkas: status penuh belasan KB lewat tunnel
        // gratis bikin ChatGPT timeout/internal error sesudah
        // beberapa tool. Yang dipertahankan hanya yang dibutuhkan
        // ChatGPT buat lanjut: layar sendiri, 4 slot, daemon ADB,
        // tunnel, aksesibilitas.
        try {
            JSONObject slim = new JSONObject();
            String[] keep = {"ok", "bridgeRunning", "mySlot",
                    "myDisplayId", "activeDisplays", "maxDisplays",
                    "queued", "queuePosition", "displays",
                    "accessibility", "lastError"};
            for (String k : keep) {
                if (body.has(k)) slim.put(k, body.opt(k));
            }
            JSONObject daemon = body.optJSONObject("daemon");
            if (daemon != null) {
                boolean bound = daemon.optBoolean("bound",
                        daemon.optBoolean("daemonBound"));
                slim.put("daemon", new JSONObject()
                        .put("granted", bound)
                        .put("bound", bound)
                        .put("daemonBound", bound)
                        .put("userServiceBound", bound)
                        .put("uid", daemon.optInt("uid", bound ? 2000 : -1))
                        .put("pid", daemon.optInt("pid", -1))
                        .put("adbPaired", daemon.optBoolean("adbPaired"))
                        .put("state", daemon.optString("state", "")));
            }
            JSONObject chatgpt = body.optJSONObject("chatgpt");
            if (chatgpt != null) {
                JSONObject tunnel = chatgpt.optJSONObject("tunnel");
                JSONObject t = new JSONObject();
                if (tunnel != null) {
                    t.put("state", tunnel.optString("state", ""))
                     .put("alive", tunnel.optBoolean("alive"))
                     .put("provider", tunnel.optString("provider", ""))
                     .put("mcpUrl", tunnel.optString("mcpUrl", ""))
                     .put("restarts", tunnel.optInt("restarts", 0));
                }
                slim.put("chatgpt", new JSONObject().put("tunnel", t));
            }
            java.util.Iterator<String> keys = body.keys();
            java.util.List<String> drop = new java.util.ArrayList<>();
            while (keys.hasNext()) drop.add(keys.next());
            for (String k : drop) body.remove(k);
            java.util.Iterator<String> slimKeys = slim.keys();
            while (slimKeys.hasNext()) {
                String k = slimKeys.next();
                body.put(k, slim.opt(k));
            }
        } catch (Exception ignored) {}
    }

    private static JSONObject toolError(String message) throws Exception {
        return new JSONObject()
                .put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text").put("text", message)))
                .put("isError", true);
    }

    private static JSONObject schema(String... props) throws Exception {
        JSONObject properties = new JSONObject();
        JSONArray required = new JSONArray();
        for (String prop : props) {
            boolean req = prop.endsWith("!");
            String name = req ? prop.substring(0, prop.length() - 1) : prop;
            String type = "string";
            if (name.equals("exact") || name.equals("confirmDestructive")
                    || name.equals("stopOnError") || name.equals("append")) {
                type = "boolean";
            } else if (name.equals("steps")) {
                type = "array";
            } else if (name.equals("index") || name.equals("timeoutSec")
                    || name.equals("x") || name.equals("y")
                    || name.equals("x1") || name.equals("y1")
                    || name.equals("x2") || name.equals("y2")
                    || name.equals("displayId") || name.equals("keyCode")) {
                type = "integer";
            }
            properties.put(name, new JSONObject().put("type", type));
            if (req) required.put(name);
        }
        JSONObject out = new JSONObject()
                .put("type", "object")
                .put("properties", properties);
        if (required.length() > 0) out.put("required", required);
        return out;
    }

    private static final java.util.Set<String> READ_ONLY_TOOLS =
            new java.util.HashSet<>(java.util.Arrays.asList(
                    "status", "apps", "ram", "look", "look_full",
                    "look_grid", "tree", "ui", "windows", "accessibility",
                    "ocr", "termux_status", "ssh_status",
                    "workspace_status", "workspace_list", "workspace_read",
                    "workspace_job_status"));

    private static JSONObject tool(String name, String description,
                                   JSONObject inputSchema) throws Exception {
        boolean readOnly = READ_ONLY_TOOLS.contains(name);
        return new JSONObject()
                .put("name", name)
                .put("description", description)
                .put("inputSchema", inputSchema)
                .put("annotations", new JSONObject()
                        .put("readOnlyHint", readOnly)
                        .put("destructiveHint", !readOnly)
                        .put("openWorldHint", false));
    }

    public static JSONArray toolsList() throws Exception {
        return toolsList(false);
    }

    public static JSONArray toolsList(boolean chatgpt) throws Exception {
        JSONArray all = new JSONArray();
        JSONArray tools = all;
        tools.put(tool("status",
                "Status bridge, 4 layar agent (displays[]), layar kamu (mySlot/displayId), antrean, aksesibilitas, SSH.",
                schema()));
        tools.put(tool("apps", "Daftar aplikasi launcher (nama + package).",
                schema()));
        tools.put(tool("ram", "RAM total/tersedia/ZRAM + proses teratas.",
                schema()));
        tools.put(tool("lock",
                "Klaim layar kamu sendiri (maks 4 agent bersamaan; "
                + "agent kelima antre FIFO, ulangi sampai locked=true). "
                + "Balasan berisi slot + displayId layar kamu. "
                + "Opsional slot 1-4: pilihan eksplisit dihormati, "
                + "terisi agent lain = antre/conflict, tidak direbut.",
                schema("slot")));
        tools.put(tool("unlock", "Lepas layar kamu buat agent antre (layar lain tetap jalan).", schema()));
        tools.put(tool("launch",
                "Buka aplikasi di layar kamu sendiri saja. "
                + "Opsional slot 1-4 pilihan layar eksplisit.",
                schema("package!", "slot")));
        tools.put(tool("look",
                "Tangkapan gambar layar kamu (540x960) buat dilihat.",
                schema()));
        tools.put(tool("look_full",
                "Tangkapan gambar layar kamu resolusi penuh 720x1440.",
                schema()));
        tools.put(tool("look_grid",
                "Screenshot layar kamu + grid koordinat tiap 120px "
                + "(header X-Screenshot-Id).",
                schema()));
        tools.put(tool("tree",
                "Node tree settled layar kamu: node_id per generation, "
                + "teks/bounds/clickable. Node_id basi = stale_node.",
                schema()));
        tools.put(tool("ui", "Teks/tombol layar kamu + posisi.", schema()));
        tools.put(tool("windows", "Jendela layar kamu + status 4 layar.",
                schema()));
        tools.put(tool("accessibility",
                "Status izin aksesibilitas Muse Manager.", schema()));
        tools.put(tool("tap_text",
                "Tap tombol layar kamu: exact dulu, whole-word, substring; "
                + "ambigu dilaporkan sebagai candidates (kirim index/node_id). "
                + "Hasil memuat outcome sent/not_sent/unknown.",
                schema("text", "exact", "index", "node_id")));
        tools.put(tool("input",
                "Input layar kamu: type tap/doubleTap/longPress/swipe/scroll/key/text "
                + "(displayId layar kamu dari status; display lain ditolak).",
                schema("type!", "displayId", "x", "y", "x1", "y1", "x2", "y2",
                        "keyCode", "text")));
        tools.put(tool("node",
                "Aksi node aksesibilitas: click/longClick/focus/"
                + "scrollForward/scrollBackward by text/description/viewId.",
                schema("action", "text", "description", "viewId")));
        tools.put(tool("set_text",
                "Isi kolom teks layar kamu by text/description/viewId.",
                schema("value!", "text", "description", "viewId")));
        tools.put(tool("scroll",
                "Scroll layar kamu down/up, opsional until_text + maxScrolls.",
                schema("direction", "until_text", "maxScrolls", "exact")));
        tools.put(tool("wait_for",
                "Tunggu elemen muncul/hilang (text_gone) di layar kamu; "
                + "selector text/description/viewId/package + exact.",
                schema("text", "description", "viewId", "package", "exact",
                        "text_gone", "timeoutSec")));
        tools.put(tool("nav",
                "Navigasi layar kamu: back/home/recents.",
                schema("action!")));
        tools.put(tool("ocr",
                "OCR layar kamu via tesseract Termux bila terinstall.",
                schema()));
        tools.put(tool("terminal",
                "Terminal shell daemon (uid 2000) atau termux (bash+pkg). "
                + "Perintah destruktif ditolak tanpa confirmDestructive "
                + "sesudah konfirmasi eksplisit pengguna.",
                schema("command!", "shell", "confirmDestructive", "timeoutSec")));
        tools.put(tool("force_stop",
                "Force-stop aplikasi sebagai shell UID 2000 (daemon "
                + "bawaan Muse Manager). Paket sistem kritis ditolak.",
                schema("package!")));
        tools.put(tool("termux_status", "Status mode Termux.", schema()));
        tools.put(tool("termux_install",
                "Aktifkan Termux (unduh bootstrap resmi terverifikasi).",
                schema()));
        tools.put(tool("ssh_status",
                "Status SSH Termux (port 8022 Tailscale, kunci saja).",
                schema()));
        tools.put(tool("ssh_start",
                "Nyalakan SSH Termux (install openssh bila perlu).",
                schema()));
        tools.put(tool("ssh_stop", "Matikan SSH Termux.", schema()));
        tools.put(tool("display_start", "Buat layar kamu (dibuat malas, maks 4).",
                schema()));
        tools.put(tool("display_stop", "Tutup layar kamu saja; layar lain + bridge tetap jalan.",
                schema()));
        tools.put(tool("batch",
                "Mode cepat: rangkaian aksi satu perintah jalan di HP "
                + "di layar kamu. steps: [{action:launch,package,waitText},"
                + "{action:tap_text,text,exact,index},"
                + "{action:node,nodeAction:click,text},"
                + "{action:set_text,value,text},"
                + "{action:scroll,direction,until_text},"
                + "{action:wait_for,text,timeoutMs},"
                + "{action:nav,nav:back},{action:input,type:tap,x,y}]. "
                + "Tunggu pintar elemen muncul, hasil per langkah + "
                + "totalElapsedMs. stopOnError default true.",
                schema("steps!", "stopOnError")));
        tools.put(tool("workspace_status",
                "Status workspace bangun aplikasi khusus ChatGPT: "
                + "isolasi, toolchain Java/aapt2/apksigner/d8, job aktif.",
                schema()));
        tools.put(tool("workspace_list",
                "Daftar file/folder di workspace ChatGPT (path relatif).",
                schema("path")));
        tools.put(tool("workspace_read",
                "Baca file teks di workspace ChatGPT (path relatif, maks 256 KB).",
                schema("path!")));
        tools.put(tool("workspace_write",
                "Tulis/append file teks di workspace ChatGPT. Folder induk "
                + "dibuat otomatis; path absolut/.. ditolak.",
                schema("path!", "content!", "append")));
        tools.put(tool("workspace_mkdir",
                "Buat folder di workspace ChatGPT (path relatif).",
                schema("path!")));
        tools.put(tool("workspace_delete",
                "Pindahkan file/folder workspace ChatGPT ke .trash "
                + "(bukan hapus permanen).",
                schema("path!")));
        tools.put(tool("workspace_run",
                "Jalankan perintah build/test singkat di workspace ChatGPT "
                + "(Termux terintegrasi, HOME=workspace, tanpa /sdcard). "
                + "Maks 180 detik; perintah keluar workspace ditolak.",
                schema("command!", "timeoutSec")));
        tools.put(tool("workspace_run_async",
                "Jalankan build/perintah panjang sebagai job latar di "
                + "workspace ChatGPT (maks 1800 detik). Pantau dengan "
                + "workspace_job_status.",
                schema("command!", "label", "timeoutSec")));
        tools.put(tool("workspace_toolchain_install",
                "Install toolchain Android sekali di Termux terintegrasi "
                + "(OpenJDK 17, aapt2, apksigner, d8, android-tools, git) "
                + "sebagai job latar. Makan ruang; pantau job status.",
                schema()));
        tools.put(tool("workspace_job_status",
                "Status + ekor log job workspace ChatGPT.",
                schema("job_id")));
        tools.put(tool("workspace_job_stop",
                "Stop job workspace ChatGPT yang sedang jalan.",
                schema("job_id")));
        tools.put(tool("workspace_install_apk",
                "Install APK dari workspace ChatGPT ke Android user 0 "
                + "lewat daemon ADB. Muse Manager/paket sistem kritis "
                + "ditolak; sesudah install uji dengan launch di layar kedua.",
                schema("path!")));
        tools.put(tool("stop",
                "STOP bridge + semua layar + SSH. Darurat.",
                schema()));
        if (!chatgpt) return all;
        JSONArray filtered = new JSONArray();
        for (int i = 0; i < all.length(); i++) {
            JSONObject t = all.optJSONObject(i);
            if (t != null && CHATGPT_TOOLS.contains(t.optString("name"))) {
                if ("terminal".equals(t.optString("name"))) {
                    t.put("description",
                            "Terminal Muse Manager: shell=daemon = "
                            + "daemon bawaan UID 2000 (am/pm/dumpsys "
                            + "jalan, force-stop bisa), shell=termux = "
                            + "bash+pkg Termux terintegrasi. Perintah "
                            + "destruktif ditolak. Buat bangun aplikasi "
                            + "pakai workspace_* tools yang terisolasi.");
                }
                filtered.put(t);
            }
        }
        return filtered;
    }
}
