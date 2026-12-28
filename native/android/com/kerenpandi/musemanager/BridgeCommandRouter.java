package com.kerenpandi.musemanager;

import org.json.JSONObject;

/** Router perintah allowlist. Tidak ada shell bebas / eksekusi arbitrer. */
public final class BridgeCommandRouter {
    public static final class Response {
        public final int code;
        public final JSONObject body;
        Response(int code, JSONObject body) { this.code = code; this.body = body; }
    }

    private final AndroidControlBridge bridge;
    private final BridgeAuthentication auth;
    private final BridgeAuditLogger audit;

    public BridgeCommandRouter(AndroidControlBridge bridge, BridgeAuthentication auth, BridgeAuditLogger audit) {
        this.bridge = bridge;
        this.auth = auth;
        this.audit = audit;
    }

    public Response route(String method, String path, String bearer, JSONObject body) {
        try {
            if ("POST".equals(method) && "/v1/pair".equals(path)) {
                String code = body == null ? null : body.optString("pairingCode", null);
                String token = auth.pair(code);
                if (token == null) {
                    audit.log("pairing ditolak");
                    return new Response(401, error("pairing gagal atau kedaluwarsa"));
                }
                audit.log("pairing berhasil, token diterbitkan");
                return new Response(200, new JSONObject().put("ok", true).put("token", token)
                        .put("note", "Simpan token ini; tidak akan ditampilkan lagi."));
            }
            if (!auth.verify(bearer)) {
                audit.log("request tanpa token valid ditolak " + method + " " + path);
                return new Response(401, error("token tidak valid"));
            }
            switch (method + " " + path) {
                case "GET /v1/status":
                    return new Response(200, bridge.statusJson());
                case "POST /v1/stop":
                    audit.log("STOP diterima via bridge");
                    bridge.stopFromCommand();
                    return new Response(200, new JSONObject().put("ok", true).put("stopped", true));
                case "POST /v1/display/start":
                    return new Response(200, bridge.displays().start());
                case "POST /v1/display/stop":
                    bridge.displays().stop();
                    return new Response(200, bridge.displays().status());
                case "POST /v1/launch": {
                    String pkg = body == null ? null : body.optString("package", null);
                    return new Response(200, bridge.displays().launch(pkg));
                }
                case "POST /v1/input":
                    return new Response(200, bridge.input().input(body));
                default:
                    return new Response(404, error("endpoint tidak ada"));
            }
        } catch (Exception e) {
            return new Response(500, error(String.valueOf(e.getMessage())));
        }
    }

    private JSONObject error(String message) {
        try { return new JSONObject().put("ok", false).put("error", message); }
        catch (Exception e) { return new JSONObject(); }
    }
}
