package com.kerenpandi.musemanager;

import org.json.JSONObject;

/**
 * Router perintah bridge. Terminal shell hanya lewat POST /v1/terminal
 * terautentikasi, dengan pengaman perintah destruktif (konfirmasi eksplisit)
 * dan audit log. Endpoint lain tetap allowlist.
 */
public final class BridgeCommandRouter {
    public static final class Response {
        public final int code;
        public final JSONObject body;
        public final byte[] binary;
        public final String contentType;
        public final java.util.Map<String, String> headers =
                new java.util.HashMap<>();
        Response(int code, JSONObject body) { this(code, body, null, "application/json"); }
        Response(int code, JSONObject body, byte[] binary, String contentType) {
            this.code = code; this.body = body; this.binary = binary; this.contentType = contentType;
        }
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
        return route(method, path, bearer, body, null);
    }

    /**
     * meta: host/proto asal request (tunnel HTTPS atau Tailscale) buat
     * metadata OAuth. Endpoint OAuth publik hanya discovery/register/
     * authorize/token; semua tool tetap wajib token. Tidak ada server
     * tanpa autentikasi.
     */
    public Response route(String method, String path, String bearer,
                          JSONObject body, JSONObject meta) {
        try {
            Response oauth = routeOAuth(method, path, body, meta);
            if (oauth != null) return oauth;
            if ("POST".equals(method) && "/v1/pair".equals(path)) {
                String code = body == null ? null : body.optString("pairingCode", null);
                BridgeAuthentication.PairResult pair = auth.pairIdentityDetailed(code,
                        body == null ? null : body.optString("publicKey", null),
                        body == null ? null : body.optString("agentName", null));
                String token = pair.token;
                if (token == null) {
                    audit.log("pairing ditolak: " + pair.reason
                            + " (sisa percobaan " + pair.attemptsLeft + ")");
                    return new Response(401, new JSONObject()
                            .put("ok", false)
                            .put("error", "pairing ditolak: " + pair.reason)
                            .put("reason", pair.reason)
                            .put("attemptsLeft", pair.attemptsLeft)
                            .put("pairingRemainingMs", pair.remainingMs));
                }
                String agentName = auth.lastPairedAgentName();
                audit.log("pairing berhasil, token " + agentName + " diterbitkan");
                return new Response(200, new JSONObject().put("ok", true).put("token", token)
                        .put("agent", agentName)
                        .put("identity", "ed25519_persisten")
                        .put("note", "Identitas dikenal selamanya; sesi berikutnya "
                                + "challenge tanda tangan, tanpa kode pairing lagi. "
                                + "Virtual display sudah dihapus; pakai terminal "
                                + "daemon/Termux + workspace."));
            }
            if ("POST".equals(method) && "/v1/auth/challenge".equals(path)) {
                String challenge = auth.beginChallenge(
                        body == null ? null : body.optString("publicKey", null));
                if (challenge == null) {
                    audit.log("challenge identitas tidak dikenal ditolak");
                    return new Response(401, error(
                            "identitas belum dikenal; pairing kode perkenalan dulu"));
                }
                return new Response(200, new JSONObject().put("ok", true)
                        .put("challenge", challenge)
                        .put("messagePrefix", "muse-bridge-auth-v1:"));
            }
            if ("POST".equals(method) && "/v1/auth/verify".equals(path)) {
                String token = auth.verifyChallenge(
                        body == null ? null : body.optString("publicKey", null),
                        body == null ? null : body.optString("signature", null));
                if (token == null) {
                    audit.log("verifikasi tanda tangan identitas ditolak");
                    return new Response(401, error("tanda tangan tidak valid"));
                }
                String agentName = auth.lastPairedAgentName();
                audit.log("identitas " + agentName + " terverifikasi, token sesi diterbitkan");
                return new Response(200, new JSONObject().put("ok", true)
                        .put("token", token).put("agent", agentName));
            }
            BridgeAuthentication.VerifyResult verified =
                    auth.verifyAgentIdentityDetailed(bearer);
            BridgeAuthentication.Identity identity = verified.identity;
            if (identity == null || verified.rateLimited()) {
                audit.log("request ditolak alasan=" + verified.failureReason
                        + " " + method + " " + path);
                boolean limited = verified.rateLimited();
                Response denied = new Response(limited ? 429 : 401,
                        new JSONObject().put("ok", false)
                                .put("error", limited
                                        ? "rate limit, coba lagi sebentar"
                                        : "token tidak valid")
                                .put("reason", verified.failureReason));
                if (limited) {
                    denied.headers.put("Retry-After", "60");
                } else if ("/mcp-chatgpt".equals(path)) {
                    denied.headers.put("WWW-Authenticate",
                            "Bearer resource_metadata=\""
                            + issuer(meta)
                            + "/.well-known/oauth-protected-resource"
                            + "/mcp-chatgpt\"");
                }
                return denied;
            }
            return routeInternal(method, path, identity, body);
        } catch (Throwable e) { // error satu request tidak boleh membunuh bridge
            return new Response(500, error(String.valueOf(e.getMessage())));
        }
    }






    /**
     * Jalur terautentikasi yang sama untuk HTTP dan MCP: agent sudah
     * terverifikasi identitasnya, alokasi layar/audit/pengaman berlaku.
     */
    public Response routeInternal(String method, String path,
                                  BridgeAuthentication.Identity identity,
                                  JSONObject body) {
        return routeInternal(method, path, identity, body, false);
    }

    /**
     * viaMcpTool=true hanya dari BridgeMcp sesudah allowlist tool
     * diperiksa. Token ChatGPT di luar itu hanya boleh /mcp-chatgpt:
     * tidak bisa lompat ke /mcp penuh, terminal bebas, update, atau stop.
     */
    public Response routeInternal(String method, String path,
                                  BridgeAuthentication.Identity identity,
                                  JSONObject body, boolean viaMcpTool) {
        String agent = identity.name;
        if (identity.isChatGpt() && !viaMcpTool
                && !"POST /mcp-chatgpt".equals(method + " " + path)) {
            audit.log("[ChatGPT] " + method + " " + path
                    + " ditolak: token ChatGPT hanya /mcp-chatgpt");
            return new Response(403, error(
                    "token ChatGPT hanya boleh endpoint /mcp-chatgpt "
                    + "dengan tools terbatas"));
        }
        String tag = "[" + agent + "] ";
        try {
            switch (method + " " + path) {
                case "GET /v1/status":
                    return new Response(200, bridge.statusJson(identity));
                case "GET /v1/update/status":
                    return new Response(200, BridgeUpdateManager.pendingInfo(bridge.context()));
                case "GET /v1/ram":
                    audit.log(tag + "laporan RAM diminta");
                    return new Response(200, bridge.ramJson());
                case "GET /v1/apps":
                    audit.log(tag + "daftar aplikasi launcher diminta");
                    return new Response(200, bridge.appsJson());
                case "POST /v1/stop":
                    audit.log(tag + "STOP bridge diterima via bridge");
                    bridge.stopFromCommand();
                    return new Response(200, new JSONObject().put("ok", true).put("stopped", true));
                case "POST /v1/terminal": {
                    String command = body == null ? null : body.optString("command", null);
                    boolean confirmed = body != null && body.optBoolean("confirmDestructive");
                    int timeout = body == null ? 0 : body.optInt("timeoutSec", 0);
                    String shell = body == null ? "daemon"
                            : body.optString("shell", "daemon");
                    audit.log(tag + "terminal[" + shell + "] jalan");
                    JSONObject result = BridgeTerminal.run(
                            bridge.context(), audit, command, confirmed, timeout, shell);
                    int code = result.optBoolean("needsConfirmation") ? 403
                            : result.optBoolean("ok") ? 200 : 400;
                    return new Response(code, result);
                }
                case "POST /v1/force-stop": {
                    String pkg = body == null ? "" : body.optString("package", "");
                    String out = bridge.daemon().forceStopViaService(pkg);
                    if (out == null) {
                        return new Response(400, new JSONObject()
                                .put("ok", false)
                                .put("error", "daemon bawaan/daemon service belum "
                                        + "terikat; tap Mulai Kerja dulu"));
                    }
                    JSONObject result = new JSONObject(out);
                    audit.log(tag + "force-stop " + pkg + " ok="
                            + result.optBoolean("ok"));
                    return new Response(result.optBoolean("ok") ? 200 : 400,
                            result);
                }
                case "POST /v1/chatgpt-workspace/status":
                    return new Response(200, BridgeChatGptWorkspace
                            .status(bridge.context(), audit));
                case "POST /v1/chatgpt-workspace/list":
                    return new Response(200, BridgeChatGptWorkspace
                            .list(bridge.context(), body));
                case "POST /v1/chatgpt-workspace/read":
                    return new Response(200, BridgeChatGptWorkspace
                            .read(bridge.context(), body));
                case "POST /v1/chatgpt-workspace/write": {
                    JSONObject result = BridgeChatGptWorkspace.write(
                            bridge.context(), audit, body);
                    return new Response(result.optBoolean("ok") ? 200 : 400,
                            result);
                }
                case "POST /v1/chatgpt-workspace/mkdir": {
                    JSONObject result = BridgeChatGptWorkspace.mkdir(
                            bridge.context(), body);
                    return new Response(result.optBoolean("ok") ? 200 : 400,
                            result);
                }
                case "POST /v1/chatgpt-workspace/delete": {
                    JSONObject result = BridgeChatGptWorkspace
                            .deleteToTrash(bridge.context(), audit, body);
                    return new Response(result.optBoolean("ok") ? 200 : 400,
                            result);
                }
                case "POST /v1/chatgpt-workspace/run": {
                    JSONObject result = BridgeChatGptWorkspace.run(
                            bridge.context(), audit, body);
                    return new Response(result.optBoolean("ok") ? 200 : 400,
                            result);
                }
                case "POST /v1/chatgpt-workspace/run-async": {
                    JSONObject result = BridgeChatGptWorkspace.runAsync(
                            bridge.context(), audit, body);
                    return new Response(result.optBoolean("ok") ? 200 : 400,
                            result);
                }
                case "POST /v1/chatgpt-workspace/toolchain-install": {
                    JSONObject result = BridgeChatGptWorkspace
                            .toolchainInstall(bridge.context(), audit);
                    return new Response(result.optBoolean("ok") ? 200 : 400,
                            result);
                }
                case "POST /v1/chatgpt-workspace/job-status": {
                    JSONObject result = BridgeChatGptWorkspace
                            .jobStatus(bridge.context(), body);
                    return new Response(result.optBoolean("ok") ? 200 : 400,
                            result);
                }
                case "POST /v1/chatgpt-workspace/job-stop": {
                    JSONObject result = BridgeChatGptWorkspace
                            .jobStop(audit, body);
                    return new Response(result.optBoolean("ok") ? 200 : 400,
                            result);
                }
                case "POST /v1/chatgpt-workspace/install-apk": {
                    JSONObject result = BridgeChatGptWorkspace.installApk(
                            bridge.context(), audit, body);
                    return new Response(result.optBoolean("ok") ? 200 : 400,
                            result);
                }
                case "POST /v1/terminal/stop":
                    return new Response(200,
                            BridgeTerminal.stop(bridge.context(), audit));
                case "GET /v1/termux/status":
                    return new Response(200,
                            BridgeTermux.statusJson(bridge.context()));
                case "POST /v1/termux/run-async": {
                    JSONObject result = BridgeTermux.runAsyncJob(
                            bridge.context(), audit, body);
                    return new Response(result.optBoolean("ok") ? 200 : 400,
                            result);
                }
                case "POST /v1/termux/job-status": {
                    JSONObject result = BridgeTermux.jobStatus(body);
                    return new Response(result.optBoolean("ok") ? 200 : 400,
                            result);
                }
                case "POST /v1/termux/job-stop": {
                    JSONObject result = BridgeTermux.jobStop(audit, body);
                    return new Response(result.optBoolean("ok") ? 200 : 400,
                            result);
                }
                case "POST /v1/termux/install":
                    audit.log(tag + "termux install diminta via bridge");
                    return new Response(200,
                            BridgeTermux.installAsync(bridge.context(), audit));
                case "POST /mcp":
                case "POST /mcp-chatgpt": {
                    boolean chatgpt = "/mcp-chatgpt".equals(path);
                    String rpcMethod = body == null ? ""
                            : body.optString("method", "");
                    if ("tools/call".equals(rpcMethod)) {
                        JSONObject params = body.optJSONObject("params");
                        audit.log(tag + (chatgpt ? "MCP-ChatGPT" : "MCP")
                                + " tools/call "
                                + (params == null ? "?"
                                        : params.optString("name", "?")));
                    } else {
                        audit.log(tag + (chatgpt ? "MCP-ChatGPT " : "MCP ")
                                + rpcMethod);
                    }
                    return new Response(200, BridgeMcp.handle(
                            this, identity, body, chatgpt));
                }
                case "GET /v1/ssh/status":
                    return new Response(200,
                            BridgeSsh.statusJson(bridge.context()));
                case "POST /v1/ssh/start":
                    audit.log(tag + "SSH start diminta via bridge");
                    return new Response(200,
                            BridgeSsh.startAsync(bridge, audit));
                case "POST /v1/ssh/stop":
                    audit.log(tag + "SSH stop diminta via bridge");
                    return new Response(200, BridgeSsh.stop(bridge.context(), audit, true));
                case "POST /v1/ssh/authorized-key": {
                    String publicKey = body == null ? null
                            : body.optString("publicKey", null);
                    audit.log(tag + "SSH kunci publik ditambah via bridge");
                    return new Response(200, BridgeSsh.addAuthorizedKey(
                            bridge.context(), audit, publicKey));
                }
                default:
                    return new Response(404, error("endpoint tidak ada"));
            }
        } catch (Exception e) {
            return new Response(500, error(String.valueOf(e.getMessage())));
        }
    }


    // ---- OAuth 2.1 ChatGPT ----
    private static String issuer(JSONObject meta) {
        String proto = meta == null ? "https"
                : meta.optString("proto", "https");
        String host = meta == null ? "localhost"
                : meta.optString("host", "localhost");
        if (!"https".equals(proto) && !"http".equals(proto)) proto = "https";
        if (!host.matches("[A-Za-z0-9.\\-:\\[\\]]+")) host = "localhost";
        return proto + "://" + host;
    }

    private Response routeOAuth(String method, String path,
                                JSONObject body, JSONObject meta)
            throws Exception {
        String base = issuer(meta);
        if ("GET".equals(method)
                && ("/.well-known/oauth-protected-resource".equals(path)
                || "/.well-known/oauth-protected-resource/mcp-chatgpt"
                        .equals(path))) {
            return new Response(200, new JSONObject()
                    .put("resource", base + "/mcp-chatgpt")
                    .put("authorization_servers",
                            new org.json.JSONArray().put(base))
                    .put("scopes_supported", new org.json.JSONArray()
                            .put("muse.control").put("offline_access"))
                    .put("bearer_methods_supported",
                            new org.json.JSONArray().put("header")));
        }
        if ("GET".equals(method)
                && ("/.well-known/oauth-authorization-server".equals(path)
                || "/.well-known/oauth-authorization-server/mcp-chatgpt"
                        .equals(path)
                || "/.well-known/openid-configuration".equals(path)
                || "/.well-known/openid-configuration/mcp-chatgpt"
                        .equals(path))) {
            return new Response(200, new JSONObject()
                    .put("issuer", base)
                    .put("authorization_endpoint", base + "/oauth/authorize")
                    .put("token_endpoint", base + "/oauth/token")
                    .put("registration_endpoint", base + "/oauth/register")
                    .put("response_types_supported",
                            new org.json.JSONArray().put("code"))
                    .put("grant_types_supported", new org.json.JSONArray()
                            .put("authorization_code")
                            .put("refresh_token"))
                    .put("code_challenge_methods_supported",
                            new org.json.JSONArray().put("S256"))
                    .put("token_endpoint_auth_methods_supported",
                            new org.json.JSONArray().put("none"))
                    .put("client_id_metadata_document_supported", false)
                    .put("authorization_response_iss_parameter_supported",
                            true)
                    .put("scopes_supported", new org.json.JSONArray()
                            .put("muse.control").put("offline_access")));
        }
        if ("POST".equals(method) && "/oauth/register".equals(path)) {
            org.json.JSONArray uris = body == null ? null
                    : body.optJSONArray("redirect_uris");
            java.util.List<String> list = new java.util.ArrayList<>();
            if (uris != null) {
                for (int i = 0; i < uris.length(); i++) {
                    list.add(uris.optString(i));
                }
            }
            String clientId = auth.registerOAuthClient(list);
            if (clientId == null) {
                audit.log("OAuth register ditolak: redirect bukan ChatGPT");
                return new Response(400, new JSONObject()
                        .put("error", "invalid_redirect_uri")
                        .put("error_description",
                                "redirect_uri wajib https chatgpt.com/openai.com"));
            }
            audit.log("OAuth client ChatGPT terdaftar (DCR)");
            JSONObject out = new JSONObject()
                    .put("client_id", clientId)
                    .put("client_id_issued_at",
                            System.currentTimeMillis() / 1000)
                    .put("scope", "muse.control offline_access")
                    .put("redirect_uris", uris)
                    .put("grant_types", new org.json.JSONArray()
                            .put("authorization_code")
                            .put("refresh_token"))
                    .put("response_types",
                            new org.json.JSONArray().put("code"))
                    .put("token_endpoint_auth_method", "none");
            if (body.has("client_name")) {
                out.put("client_name", body.optString("client_name"));
            }
            return new Response(201, out);
        }
        if ("/oauth/authorize".equals(path)
                && ("GET".equals(method) || "POST".equals(method))) {
            return oauthAuthorize(method, body, base);
        }
        if ("POST".equals(method) && "/oauth/token".equals(path)) {
            return oauthToken(body);
        }
        return null;
    }

    private static String esc(String v) {
        return v == null ? "" : v.replace("&", "&amp;")
                .replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private Response html(int code, String page) {
        return new Response(code, new JSONObject(),
                page.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                "text/html; charset=utf-8");
    }

    private Response oauthAuthorize(String method, JSONObject q, String base)
            throws Exception {
        String clientId = q == null ? "" : q.optString("client_id", "");
        String redirect = q == null ? "" : q.optString("redirect_uri", "");
        String challenge = q == null ? ""
                : q.optString("code_challenge", "");
        String challengeMethod = q == null ? ""
                : q.optString("code_challenge_method", "");
        String state = q == null ? "" : q.optString("state", "");
        String scope = q == null ? "" : q.optString("scope", "");
        String responseType = q == null ? ""
                : q.optString("response_type", "code");
        boolean valid = "code".equals(responseType)
                && "S256".equals(challengeMethod)
                && challenge.length() >= 20
                && auth.oauthClientRedirectOk(clientId, redirect);
        if (!valid) {
            audit.log("OAuth authorize ditolak: parameter tidak valid");
            return html(400, "<!doctype html><meta name=viewport "
                    + "content='width=device-width,initial-scale=1'>"
                    + "<body style='font-family:sans-serif;background:#111;"
                    + "color:#fff;padding:24px'><h2>ChatGPT ditolak</h2>"
                    + "<p>Parameter OAuth tidak valid. Tambahkan ulang "
                    + "server MCP dari ChatGPT.</p></body>");
        }
        if ("POST".equals(method)) {
            String code = auth.createOAuthCode(
                    q.optString("pairingCode", ""), clientId, redirect,
                    challenge, scope);
            if (code == null) {
                audit.log("OAuth authorize: kode pairing salah/kedaluwarsa");
                return html(401, authorizePage(clientId, redirect,
                        challenge, state, scope,
                        "Kode pairing salah atau kedaluwarsa. Tap Kode "
                        + "Agent Baru di panel Muse Manager, coba lagi."));
            }
            audit.log("OAuth ChatGPT disetujui pengguna, code diterbitkan");
            String sep = redirect.contains("?") ? "&" : "?";
            String location = redirect + sep + "code="
                    + java.net.URLEncoder.encode(code, "UTF-8")
                    + (state.isEmpty() ? "" : "&state="
                            + java.net.URLEncoder.encode(state, "UTF-8"))
                    + "&iss=" + java.net.URLEncoder.encode(base, "UTF-8");
            Response r = html(302,
                    "<!doctype html><p>Kembali ke ChatGPT…</p>");
            r.headers.put("Location", location);
            return r;
        }
        return html(200, authorizePage(clientId, redirect, challenge,
                state, scope, ""));
    }

    private String authorizePage(String clientId, String redirect,
                                 String challenge, String state,
                                 String scope, String error) {
        StringBuilder h = new StringBuilder();
        h.append("<!doctype html><meta name=viewport ")
         .append("content='width=device-width,initial-scale=1'>")
         .append("<title>Hubungkan ChatGPT</title>")
         .append("<body style='font-family:sans-serif;background:#111;")
         .append("color:#fff;padding:24px;max-width:480px;margin:auto'>")
         .append("<h2>Hubungkan ChatGPT ke HP saya</h2>")
         .append("<p>ChatGPT akan dapat terminal Termux asli + ")
         .append("workspace bangun aplikasi + terminal daemon terbatas. ")
         .append("Tidak ada stop bridge/SSH/install.</p>");
        if (!error.isEmpty()) {
            h.append("<p style='color:#ff9c9c'>").append(esc(error))
             .append("</p>");
        }
        h.append("<p>Di Muse Manager tap <b>Kode Agent Baru</b>, lalu ")
         .append("masukkan kode pairing sekali pakai di sini (5 menit):</p>")
         .append("<form method=post action=/oauth/authorize>")
         .append(hidden("client_id", clientId))
         .append(hidden("redirect_uri", redirect))
         .append(hidden("code_challenge", challenge))
         .append(hidden("code_challenge_method", "S256"))
         .append(hidden("response_type", "code"))
         .append(hidden("state", state))
         .append(hidden("scope", scope))
         .append("<input name=pairingCode autocomplete=off ")
         .append("placeholder='Kode pairing' style='width:100%;")
         .append("padding:14px;font-size:18px;border-radius:12px;")
         .append("border:1px solid #555;background:#1f1f1f;color:#fff'>")
         .append("<button style='width:100%;padding:14px;margin-top:12px;")
         .append("font-size:17px;border:0;border-radius:12px;")
         .append("background:#238652;color:#fff'>Setujui ChatGPT</button>")
         .append("</form></body>");
        return h.toString();
    }

    private static String hidden(String name, String value) {
        return "<input type=hidden name=" + name + " value=\""
                + esc(value) + "\">";
    }

    private Response oauthToken(JSONObject q) throws Exception {
        String grant = q == null ? "" : q.optString("grant_type", "");
        BridgeAuthentication.OAuthTokens tokens = null;
        if ("authorization_code".equals(grant)) {
            tokens = auth.exchangeOAuthCode(q.optString("code", ""),
                    q.optString("client_id", ""),
                    q.optString("redirect_uri", ""),
                    q.optString("code_verifier", ""));
        } else if ("refresh_token".equals(grant)) {
            tokens = auth.refreshOAuthToken(
                    q.optString("refresh_token", ""));
        }
        if (tokens == null) {
            audit.log("OAuth token ditolak grant=" + grant);
            Response denied = new Response(400, new JSONObject()
                    .put("error", "invalid_grant"));
            denied.headers.put("Cache-Control", "no-store");
            denied.headers.put("Pragma", "no-cache");
            return denied;
        }
        audit.log("OAuth token ChatGPT diterbitkan grant=" + grant);
        Response ok = new Response(200, new JSONObject()
                .put("access_token", tokens.accessToken)
                .put("token_type", "Bearer")
                .put("expires_in",
                        BridgeAuthentication.OAUTH_ACCESS_TTL_MS / 1000)
                .put("refresh_token", tokens.refreshToken)
                .put("scope", "muse.control offline_access"));
        ok.headers.put("Cache-Control", "no-store");
        ok.headers.put("Pragma", "no-cache");
        return ok;
    }

    private JSONObject error(String message) {
        try { return new JSONObject().put("ok", false).put("error", message); }
        catch (Exception e) { return new JSONObject(); }
    }
}
