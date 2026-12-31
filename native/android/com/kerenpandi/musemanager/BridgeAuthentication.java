package com.kerenpandi.musemanager;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Identitas agent persisten: tiap agent punya pasangan kunci ed25519.
 * Kode pairing hanya perkenalan pertama (HP menyimpan kunci publik+nama);
 * sesudah itu agent tanda tangan challenge tiap sesi dan dikenali
 * selamanya lintas update/restart tanpa kode baru, tanpa batas slot.
 * Token sesi hanya disimpan sebagai hash SHA-256 terenkripsi AES-GCM
 * kunci Android Keystore. Agent token lama tetap hidup (migrasi) dan
 * bisa dicabut satu-satu dari panel.
 */
public final class BridgeAuthentication {
    public static final int MAX_AGENTS = 0; // 0 = tanpa batas slot
    private static final String PREFS = "muse_bridge_auth";
    private static final String KEY_ALIAS = "muse_bridge_token_key";
    private static final long PAIRING_TTL_MS = 5 * 60 * 1000L;
    private static final int MAX_PAIR_ATTEMPTS = 5;
    private final SharedPreferences prefs;
    private final SecureRandom random = new SecureRandom();
    private String pairingCode;
    private long pairingExpiresElapsed;
    private int pairingAttempts;
    private String lastPairFailReason = "";
    private long lastPairFailAtElapsed;

    /** Hasil pairing + alasan spesifik (tanpa membocorkan kode). */
    public static final class PairResult {
        public final String token;
        public final String reason;
        public final int attemptsLeft;
        public final long remainingMs;
        PairResult(String token, String reason, int attemptsLeft, long remainingMs) {
            this.token = token; this.reason = reason;
            this.attemptsLeft = attemptsLeft; this.remainingMs = remainingMs;
        }
    }
    private String lastPairedAgentName = "";
    private final Map<Integer, long[]> rateWindows = new HashMap<>();
    private final Map<Integer, Long> lastSeenWritten = new HashMap<>();
    private final Map<String, Object[]> challenges = new HashMap<>();
    private final Map<String, Integer> challengeAttempts = new HashMap<>();

    public BridgeAuthentication(Context context) {
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        migrateLegacyToken();
    }

    /** Token tunggal versi lama -> Agent 1, hash sama, pairing lama tetap hidup. */
    private synchronized void migrateLegacyToken() {
        String legacy = prefs.getString("token_hash_enc", null);
        if (legacy == null || !agentIds().isEmpty()) return;
        long pairedAt = prefs.getLong("paired_at", System.currentTimeMillis());
        prefs.edit()
                .putString("agent_1_hash_enc", legacy)
                .putString("agent_1_name", "Agent 1")
                .putLong("agent_1_paired_at", pairedAt)
                .putLong("agent_1_last_seen", pairedAt)
                .putInt("agent_next_id", 2)
                .remove("token_hash_enc")
                .remove("paired_at")
                // commit sinkron: migrasi tidak boleh hilang saat proses mati.
                .commit();
    }

    private List<Integer> agentIds() {
        List<Integer> ids = new ArrayList<>();
        for (String key : prefs.getAll().keySet()) {
            String suffix = key.endsWith("_hash_enc") ? "_hash_enc"
                    : key.endsWith("_pubkey") ? "_pubkey" : null;
            if (key.startsWith("agent_") && suffix != null) {
                try {
                    int id = Integer.parseInt(
                            key.substring(6, key.length() - suffix.length()));
                    if (!ids.contains(id)) ids.add(id);
                } catch (Exception ignored) {}
            }
        }
        java.util.Collections.sort(ids);
        return ids;
    }

    public synchronized int agentCount() { return agentIds().size(); }

    /** Agent beridentitas ed25519 persisten (challenge tanpa kode pairing). */
    public synchronized int persistentIdentityCount() {
        int count = 0;
        for (int id : agentIds()) {
            if (decodePublicKey(prefs.getString(
                    "agent_" + id + "_pubkey", null)) != null) count++;
        }
        return count;
    }

    public synchronized String beginPairing() {
        byte[] raw = new byte[10];
        random.nextBytes(raw);
        pairingCode = Base64.encodeToString(raw, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        // Jam monotonik: perubahan jam dinding HP tidak membunuh kode.
        pairingExpiresElapsed = SystemClock.elapsedRealtime() + PAIRING_TTL_MS;
        pairingAttempts = 0;
        lastPairFailReason = "";
        return pairingCode;
    }

    public synchronized boolean pairingActive() {
        return pairingCode != null
                && SystemClock.elapsedRealtime() < pairingExpiresElapsed;
    }

    public synchronized String lastPairFailReason() { return lastPairFailReason; }
    public synchronized int pairingAttemptsLeft() {
        return Math.max(0, MAX_PAIR_ATTEMPTS - pairingAttempts);
    }

    /** Sisa umur kode pairing dalam milidetik; 0 bila tidak ada/kedaluwarsa. */
    public synchronized long pairingRemainingMs() {
        if (pairingCode == null) return 0;
        return Math.max(0, pairingExpiresElapsed - SystemClock.elapsedRealtime());
    }

    public synchronized String lastPairedAgentName() { return lastPairedAgentName; }

    /** Tukar kode pairing (perkenalan pertama) dengan token sesi. */
    public synchronized String pair(String suppliedCode) {
        return pairIdentity(suppliedCode, null, null);
    }

    /**
     * Perkenalan pertama identitas ed25519: kode sekali pakai + kunci publik.
     * Kunci yang sama pairing lagi = agent yang sama (tidak makan slot baru).
     * Tanpa kunci publik = jalur token lama, tetap tanpa batas.
     */
    public synchronized String pairIdentity(String suppliedCode,
            String publicKeyB64, String requestedName) {
        return pairIdentityDetailed(suppliedCode, publicKeyB64, requestedName).token;
    }

    public synchronized PairResult pairIdentityDetailed(String suppliedCode,
            String publicKeyB64, String requestedName) {
        if (pairingCode == null) return fail("tidak_ada_kode_aktif");
        if (!pairingActive()) { pairingCode = null; return fail("kode_kedaluwarsa"); }
        if (suppliedCode == null || suppliedCode.trim().isEmpty()) {
            return fail("kode_kosong");
        }
        boolean ok = MessageDigest.isEqual(
                pairingCode.getBytes(StandardCharsets.UTF_8),
                suppliedCode.trim().getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            // Hanya tebakan kode yang membakar attempt; kunci publik rusak
            // tidak boleh membunuh kode yang benar.
            if (++pairingAttempts >= MAX_PAIR_ATTEMPTS) {
                pairingCode = null;
                return fail("percobaan_habis_kode_dimatikan");
            }
            return fail("kode_tidak_cocok");
        }
        byte[] pub = decodePublicKey(publicKeyB64);
        if (publicKeyB64 != null && !publicKeyB64.trim().isEmpty() && pub == null) {
            return fail("kunci_publik_tidak_valid");
        }
        pairingCode = null;
        int id = pub != null ? findByPublicKey(pub) : -1;
        boolean isNew = id < 0;
        if (isNew) {
            id = Math.max(1, prefs.getInt("agent_next_id", 1));
            while (prefs.contains("agent_" + id + "_hash_enc")
                    || prefs.contains("agent_" + id + "_pubkey")) id++;
        }
        String existing = prefs.getString("agent_" + id + "_name", null);
        String name = existing != null ? existing
                : sanitizeName(requestedName, id);
        String token = issueSession(id, name, pub, isNew);
        if (token == null) return fail("gagal_menerbitkan_token");
        lastPairFailReason = "";
        return new PairResult(token, "ok", pairingAttemptsLeft(), 0);
    }

    private PairResult fail(String reason) {
        lastPairFailReason = reason;
        lastPairFailAtElapsed = SystemClock.elapsedRealtime();
        return new PairResult(null, reason, pairingAttemptsLeft(),
                pairingRemainingMs());
    }

    private String sanitizeName(String requested, int id) {
        if (requested != null) {
            String clean = requested.trim().replaceAll("[\\r\\n]", " ");
            if (!clean.isEmpty() && clean.length() <= 40) return clean;
        }
        return "Agent " + id;
    }

    private String issueSession(int id, String name, byte[] pub, boolean isNew) {
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String token = Base64.encodeToString(raw,
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        try {
            long now = System.currentTimeMillis();
            SharedPreferences.Editor editor = prefs.edit()
                    .putString("agent_" + id + "_hash_enc", encrypt(sha256(token)))
                    .putString("agent_" + id + "_name", name)
                    .putLong("agent_" + id + "_last_seen", now)
                    .putInt("agent_next_id", Math.max(
                            prefs.getInt("agent_next_id", 1), id + 1));
            if (isNew) editor.putLong("agent_" + id + "_paired_at", now);
            if (pub != null) {
                editor.putString("agent_" + id + "_pubkey",
                        Base64.encodeToString(pub, Base64.NO_WRAP));
            }
            // commit() sinkron, BUKAN apply(): identitas ed25519 + hash
            // token harus sudah di disk sebelum token diberikan ke agent.
            // apply() bisa hilang bila proses mati/restart sesudah pairing,
            // dan agent lama lalu diminta kode pairing lagi.
            if (!editor.commit()) return null;
            lastPairedAgentName = name;
            return token;
        } catch (Exception e) {
            return null;
        }
    }

    private int findByPublicKey(byte[] pub) {
        String encoded = Base64.encodeToString(pub, Base64.NO_WRAP);
        for (int id : agentIds()) {
            if (encoded.equals(prefs.getString("agent_" + id + "_pubkey", null))) {
                return id;
            }
        }
        return -1;
    }

    /**
     * Decode base64 dua alfabet. Akar bug v1.8/v1.9: klien mengirim
     * base64 standar (bisa mengandung '+'/'/') sedangkan server decode
     * URL_SAFE yang menolak dua karakter itu, jadi kode benar pun
     * ditolak sebagai kunci tidak valid. Normalisasi ke standar dulu.
     */
    static byte[] decodeBase64Flexible(String b64) {
        if (b64 == null) return null;
        String clean = b64.trim().replace('-', '+').replace('_', '/')
                .replaceAll("\\s", "");
        int rem = clean.length() % 4;
        if (rem == 1) return null;
        if (rem > 0) clean += "====".substring(rem);
        try {
            return Base64.decode(clean, Base64.NO_WRAP);
        } catch (Exception e) {
            return null;
        }
    }

    /** Kunci publik ed25519 mentah 32 byte (base64 standar/url-safe). */
    private static byte[] decodePublicKey(String b64) {
        if (b64 == null || b64.trim().isEmpty()) return null;
        byte[] raw = decodeBase64Flexible(b64);
        return raw != null && raw.length == 32 ? raw : null;
    }

    public static String identityFingerprint(byte[] pub) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(pub);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format(java.util.Locale.US, "%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Challenge sesi untuk identitas yang sudah dikenal. Null bila kunci
     * belum pernah pairing (wajib kode perkenalan dulu).
     */
    public synchronized String beginChallenge(String publicKeyB64) {
        byte[] pub = decodePublicKey(publicKeyB64);
        if (pub == null || findByPublicKey(pub) < 0) return null;
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String challenge = Base64.encodeToString(raw,
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        challenges.put(Base64.encodeToString(pub, Base64.NO_WRAP),
                new Object[]{challenge, System.currentTimeMillis() + 120_000L});
        return challenge;
    }

    /** Verifikasi tanda tangan ed25519 atas challenge, terbitkan token sesi. */
    public synchronized String verifyChallenge(String publicKeyB64,
            String signatureB64) {
        byte[] pub = decodePublicKey(publicKeyB64);
        if (pub == null || signatureB64 == null) return null;
        String key = Base64.encodeToString(pub, Base64.NO_WRAP);
        int id = findByPublicKey(pub);
        if (id < 0) return null;
        Object[] pending = challenges.remove(key);
        if (pending == null
                || System.currentTimeMillis() > (Long) pending[1]) return null;
        int attempts = challengeAttempts.containsKey(key)
                ? challengeAttempts.get(key) : 0;
        if (attempts >= 10) return null;
        try {
            byte[] signature = decodeBase64Flexible(signatureB64);
            if (signature == null || signature.length != 64) {
                challengeAttempts.put(key, attempts + 1);
                return null;
            }
            byte[] prefix = "muse-bridge-auth-v1:".getBytes(StandardCharsets.UTF_8);
            byte[] challengeBytes = ((String) pending[0])
                    .getBytes(StandardCharsets.UTF_8);
            byte[] message = new byte[prefix.length + challengeBytes.length];
            System.arraycopy(prefix, 0, message, 0, prefix.length);
            System.arraycopy(challengeBytes, 0, message, prefix.length,
                    challengeBytes.length);
            // SubjectPublicKeyInfo ed25519: prefix DER tetap + kunci mentah.
            byte[] derPrefix = new byte[]{
                    0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65,
                    0x70, 0x03, 0x21, 0x00};
            byte[] spki = new byte[derPrefix.length + pub.length];
            System.arraycopy(derPrefix, 0, spki, 0, derPrefix.length);
            System.arraycopy(pub, 0, spki, derPrefix.length, pub.length);
            java.security.PublicKey publicKey = java.security.KeyFactory
                    .getInstance("Ed25519").generatePublic(
                            new java.security.spec.X509EncodedKeySpec(spki));
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(publicKey);
            verifier.update(message);
            if (!verifier.verify(signature)) {
                challengeAttempts.put(key, attempts + 1);
                return null;
            }
            challengeAttempts.remove(key);
            String name = prefs.getString("agent_" + id + "_name", "Agent " + id);
            return issueSession(id, name, pub, false);
        } catch (Exception e) {
            challengeAttempts.put(key, attempts + 1);
            return null;
        }
    }

    /**
     * Pairing otomatis lokal bila belum ada agent sama sekali; tidak pernah
     * menimpa token agent yang sudah terhubung.
     */
    public synchronized boolean ensureLocalToken() {
        if (isPaired()) return true;
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String token = Base64.encodeToString(raw, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        try {
            long now = System.currentTimeMillis();
            prefs.edit()
                    .putString("agent_1_hash_enc", encrypt(sha256(token)))
                    .putString("agent_1_name", "Agent 1")
                    .putLong("agent_1_paired_at", now)
                    .putLong("agent_1_last_seen", now)
                    .putInt("agent_next_id", 2)
                    .putString("token_enc", encrypt(token))
                    .commit();
            pairingCode = null;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized boolean isPaired() { return agentCount() > 0; }

    public synchronized boolean verify(String bearerToken) {
        return verifyAgent(bearerToken) != null;
    }

    /** Identitas agent terverifikasi: id persisten + nama tampil. */
    public static final class Identity {
        public final int id;
        public final String name;
        /** Kunci alokasi layar: unik per identitas, bukan nama. */
        public final String key;
        /** "agent" (ed25519/token) atau "chatgpt" (OAuth, tools terbatas). */
        public final String kind;
        Identity(int id, String name) { this(id, name, "agent"); }
        Identity(int id, String name, String kind) {
            this.id = id; this.name = name; this.key = "agent:" + id;
            this.kind = kind == null ? "agent" : kind;
        }
        public boolean isChatGpt() { return "chatgpt".equals(kind); }
    }

    /** Identitas pemilik token, atau null. Rate limit per agent. */
    public synchronized Identity verifyAgentIdentity(String bearerToken) {
        if (bearerToken == null || bearerToken.isEmpty()) return null;
        try {
            String suppliedHash = sha256(bearerToken.trim());
            for (int id : agentIds()) {
                String stored = prefs.getString("agent_" + id + "_hash_enc", null);
                if (stored == null) continue;
                String expectedHash = decrypt(stored);
                if (MessageDigest.isEqual(
                        expectedHash.getBytes(StandardCharsets.UTF_8),
                        suppliedHash.getBytes(StandardCharsets.UTF_8))) {
                    String kind = prefs.getString(
                            "agent_" + id + "_kind", "agent");
                    if ("chatgpt".equals(kind)) {
                        long exp = prefs.getLong(
                                "agent_" + id + "_oauth_access_exp", 0);
                        if (exp > 0 && System.currentTimeMillis() > exp) {
                            return null;
                        }
                    }
                    if (!rateLimitOk(id)) return null;
                    touchLastSeen(id);
                    return new Identity(id, prefs.getString(
                            "agent_" + id + "_name", "Agent " + id), kind);
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void touchLastSeen(int id) {
        long now = System.currentTimeMillis();
        Long written = lastSeenWritten.get(id);
        if (written != null && now - written < 60_000L) return;
        lastSeenWritten.put(id, now);
        prefs.edit().putLong("agent_" + id + "_last_seen", now).apply();
    }

    /** Nama agent pemilik token, atau null. */
    public synchronized String verifyAgent(String bearerToken) {
        Identity identity = verifyAgentIdentity(bearerToken);
        return identity == null ? null : identity.name;
    }

    /** Daftar agent terhubung tanpa rahasia apa pun. */
    public synchronized JSONArray agentsJson() {
        JSONArray arr = new JSONArray();
        for (int id : agentIds()) {
            try {
                String pubB64 = prefs.getString("agent_" + id + "_pubkey", null);
                byte[] pub = decodePublicKey(pubB64);
                arr.put(new JSONObject()
                        .put("id", id)
                        .put("name", prefs.getString("agent_" + id + "_name", "Agent " + id))
                        .put("kind", prefs.getString(
                                "agent_" + id + "_kind", "agent"))
                        .put("identity", "chatgpt".equals(prefs.getString(
                                "agent_" + id + "_kind", "agent"))
                                ? "oauth_chatgpt"
                                : pub != null ? "ed25519" : "token_lama")
                        .put("fingerprint", pub != null
                                ? identityFingerprint(pub) : "")
                        .put("pairedAt", prefs.getLong("agent_" + id + "_paired_at", 0))
                        .put("lastSeen", prefs.getLong("agent_" + id + "_last_seen", 0)));
            } catch (Exception ignored) {}
        }
        return arr;
    }

    /** Cabut satu agent saja; agent lain tetap terhubung. */
    public synchronized String revokeAgent(int id) {
        String name = prefs.getString("agent_" + id + "_name", null);
        if (name == null) return null;
        prefs.edit()
                .remove("agent_" + id + "_hash_enc")
                .remove("agent_" + id + "_pubkey")
                .remove("agent_" + id + "_name")
                .remove("agent_" + id + "_paired_at")
                .remove("agent_" + id + "_last_seen")
                .commit();
        rateWindows.remove(id);
        lastSeenWritten.remove(id);
        return name;
    }

    /** Cabut semua agent. */
    public synchronized void revoke() {
        pairingCode = null;
        SharedPreferences.Editor editor = prefs.edit();
        for (int id : agentIds()) {
            editor.remove("agent_" + id + "_hash_enc")
                    .remove("agent_" + id + "_pubkey")
                    .remove("agent_" + id + "_name")
                    .remove("agent_" + id + "_paired_at")
                    .remove("agent_" + id + "_last_seen")
                    .remove("agent_" + id + "_kind")
                    .remove("agent_" + id + "_oauth_refresh_enc")
                    .remove("agent_" + id + "_oauth_access_exp");
        }
        editor.remove("token_hash_enc").remove("token_enc").remove("paired_at").commit();
        rateWindows.clear();
        lastSeenWritten.clear();
    }


    // ---- OAuth 2.1 ChatGPT (PKCE S256) ----
    // ChatGPT tidak bisa mengirim API key/header khusus: jalurnya OAuth.
    // Kode pairing sekali pakai panel = persetujuan pengguna di halaman
    // /oauth/authorize. Token ChatGPT persisten sebagai agent kind
    // "chatgpt" terpisah, bisa dicabut dari panel seperti agent lain,
    // dan hanya boleh endpoint /mcp-chatgpt dengan tools terbatas.
    public static final long OAUTH_ACCESS_TTL_MS = 3600_000L;
    private final Map<String, Object[]> oauthCodes = new HashMap<>();
    private final Map<String, java.util.List<String>> oauthClients =
            new HashMap<>();

    public static final class OAuthTokens {
        public final String accessToken;
        public final String refreshToken;
        OAuthTokens(String a, String r) { accessToken = a; refreshToken = r; }
    }

    private static String randomToken(SecureRandom random, int bytes) {
        byte[] raw = new byte[bytes];
        random.nextBytes(raw);
        return Base64.encodeToString(raw,
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    /** Redirect URI OAuth hanya host resmi ChatGPT/OpenAI (https). */
    public static boolean validOAuthRedirect(String uri) {
        if (uri == null) return false;
        try {
            java.net.URI u = new java.net.URI(uri.trim());
            if (!"https".equalsIgnoreCase(u.getScheme())) return false;
            String host = u.getHost();
            if (host == null) return false;
            host = host.toLowerCase(java.util.Locale.US);
            return host.equals("chatgpt.com")
                    || host.endsWith(".chatgpt.com")
                    || host.equals("openai.com")
                    || host.endsWith(".openai.com");
        } catch (Exception e) {
            return false;
        }
    }

    /** Dynamic Client Registration: simpan redirect URI klien ChatGPT. */
    public synchronized String registerOAuthClient(
            java.util.List<String> redirectUris) {
        if (redirectUris == null || redirectUris.isEmpty()) return null;
        for (String uri : redirectUris) {
            if (!validOAuthRedirect(uri)) return null;
        }
        String clientId = "muse-" + randomToken(random, 18);
        oauthClients.put(clientId, new ArrayList<>(redirectUris));
        try {
            JSONArray arr = new JSONArray();
            for (String uri : redirectUris) arr.put(uri);
            prefs.edit().putString("oauth_client_" + sha256(clientId),
                    arr.toString()).commit();
        } catch (Exception ignored) {}
        return clientId;
    }

    /** Klien dikenal (DCR) atau client_id dokumen metadata https (CIMD). */
    public synchronized boolean oauthClientRedirectOk(String clientId,
            String redirectUri) {
        if (clientId == null || !validOAuthRedirect(redirectUri)) return false;
        java.util.List<String> known = oauthClients.get(clientId);
        if (known == null) {
            try {
                String saved = prefs.getString(
                        "oauth_client_" + sha256(clientId), null);
                if (saved != null) {
                    JSONArray arr = new JSONArray(saved);
                    known = new ArrayList<>();
                    for (int i = 0; i < arr.length(); i++) {
                        known.add(arr.optString(i));
                    }
                    oauthClients.put(clientId, known);
                }
            } catch (Exception ignored) {}
        }
        if (known != null) return known.contains(redirectUri);
        // CIMD: client_id adalah URL metadata https milik ChatGPT.
        return clientId.startsWith("https://chatgpt.com/")
                || clientId.startsWith("https://openai.com/");
    }

    /**
     * Tukar kode pairing panel (sekali pakai, maks 5 tebakan) menjadi
     * authorization code OAuth 5 menit terikat PKCE + redirect + klien.
     */
    public synchronized String createOAuthCode(String pairingCodeSupplied,
            String clientId, String redirectUri, String codeChallenge,
            String scope) {
        if (!oauthClientRedirectOk(clientId, redirectUri)) return null;
        if (codeChallenge == null || codeChallenge.length() < 20) return null;
        if (!consumePairingCode(pairingCodeSupplied)) return null;
        String code = randomToken(random, 32);
        try {
            oauthCodes.put(sha256(code), new Object[]{clientId, redirectUri,
                    codeChallenge, scope == null ? "" : scope,
                    System.currentTimeMillis() + 300_000L});
        } catch (Exception e) {
            return null;
        }
        return code;
    }

    /** Konsumsi kode pairing panel; tebakan salah membakar attempt. */
    public synchronized boolean consumePairingCode(String supplied) {
        if (pairingCode == null || !pairingActive()) {
            pairingCode = null;
            return false;
        }
        if (supplied == null || supplied.trim().isEmpty()) return false;
        boolean ok = MessageDigest.isEqual(
                pairingCode.getBytes(StandardCharsets.UTF_8),
                supplied.trim().getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            if (++pairingAttempts >= MAX_PAIR_ATTEMPTS) pairingCode = null;
            return false;
        }
        pairingCode = null;
        return true;
    }

    private int findChatGptAgentId() {
        for (int id : agentIds()) {
            if ("chatgpt".equals(prefs.getString(
                    "agent_" + id + "_kind", ""))) return id;
        }
        return -1;
    }

    private synchronized OAuthTokens issueOAuthTokens() {
        int id = findChatGptAgentId();
        boolean isNew = id < 0;
        if (isNew) {
            id = Math.max(1, prefs.getInt("agent_next_id", 1));
            while (prefs.contains("agent_" + id + "_hash_enc")
                    || prefs.contains("agent_" + id + "_pubkey")) id++;
            prefs.edit().putString("agent_" + id + "_kind", "chatgpt")
                    .commit();
        }
        String access = issueSession(id, "ChatGPT", null, isNew);
        if (access == null) return null;
        String refresh = randomToken(random, 32);
        try {
            prefs.edit()
                    .putString("agent_" + id + "_kind", "chatgpt")
                    .putString("agent_" + id + "_oauth_refresh_enc",
                            encrypt(sha256(refresh)))
                    .putLong("agent_" + id + "_oauth_access_exp",
                            System.currentTimeMillis() + OAUTH_ACCESS_TTL_MS)
                    .commit();
        } catch (Exception e) {
            return null;
        }
        lastPairedAgentName = "ChatGPT";
        return new OAuthTokens(access, refresh);
    }

    /** Tukar authorization code + PKCE verifier menjadi token ChatGPT. */
    public synchronized OAuthTokens exchangeOAuthCode(String code,
            String clientId, String redirectUri, String codeVerifier) {
        if (code == null || codeVerifier == null) return null;
        Object[] pending;
        try {
            pending = oauthCodes.remove(sha256(code.trim()));
        } catch (Exception e) {
            return null;
        }
        if (pending == null) return null;
        if (System.currentTimeMillis() > (Long) pending[4]) return null;
        if (!String.valueOf(pending[0]).equals(clientId)) return null;
        if (!String.valueOf(pending[1]).equals(redirectUri)) return null;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                    codeVerifier.trim().getBytes(StandardCharsets.UTF_8));
            String challenge = Base64.encodeToString(digest,
                    Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            if (!MessageDigest.isEqual(
                    challenge.getBytes(StandardCharsets.UTF_8),
                    String.valueOf(pending[2])
                            .getBytes(StandardCharsets.UTF_8))) {
                return null;
            }
        } catch (Exception e) {
            return null;
        }
        return issueOAuthTokens();
    }

    /** Refresh token ChatGPT: rotasi access + refresh, tanpa pairing ulang. */
    public synchronized OAuthTokens refreshOAuthToken(String refreshToken) {
        if (refreshToken == null || refreshToken.trim().isEmpty()) return null;
        int id = findChatGptAgentId();
        if (id < 0) return null;
        try {
            String stored = prefs.getString(
                    "agent_" + id + "_oauth_refresh_enc", null);
            if (stored == null) return null;
            String expected = decrypt(stored);
            String supplied = sha256(refreshToken.trim());
            if (!MessageDigest.isEqual(
                    expected.getBytes(StandardCharsets.UTF_8),
                    supplied.getBytes(StandardCharsets.UTF_8))) {
                return null;
            }
        } catch (Exception e) {
            return null;
        }
        return issueOAuthTokens();
    }

    /** Maks 60 request terotentikasi per menit per agent. */
    private boolean rateLimitOk(int agentId) {
        long now = System.currentTimeMillis();
        long[] window = rateWindows.get(agentId);
        if (window == null || now - window[0] > 60_000L) {
            rateWindows.put(agentId, new long[]{now, 1});
            return true;
        }
        return ++window[1] <= 60;
    }

    private static String sha256(String value) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(digest, Base64.NO_WRAP);
    }

    private SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) return (SecretKey) ks.getKey(KEY_ALIAS, null);
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return gen.generateKey();
    }

    private String encrypt(String plain) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        byte[] iv = cipher.getIV();
        byte[] body = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        byte[] joined = new byte[iv.length + body.length];
        System.arraycopy(iv, 0, joined, 0, iv.length);
        System.arraycopy(body, 0, joined, iv.length, body.length);
        return Base64.encodeToString(joined, Base64.NO_WRAP);
    }

    private String decrypt(String encoded) throws Exception {
        byte[] joined = Base64.decode(encoded, Base64.NO_WRAP);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, joined, 0, 12));
        return new String(cipher.doFinal(joined, 12, joined.length - 12), StandardCharsets.UTF_8);
    }
}
