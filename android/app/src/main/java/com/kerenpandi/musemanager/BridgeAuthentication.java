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

    /** Hasil verifikasi + alasan penolakan (tanpa token) buat audit/429. */
    public static final class VerifyResult {
        public final Identity identity;
        public final String failureReason;
        VerifyResult(Identity identity, String failureReason) {
            this.identity = identity; this.failureReason = failureReason;
        }
        public boolean rateLimited() {
            return "rate_limit".equals(failureReason);
        }
    }

    /** Identitas pemilik token, atau null. Rate limit per agent. */
    public synchronized Identity verifyAgentIdentity(String bearerToken) {
        VerifyResult result = verifyAgentIdentityDetailed(bearerToken);
        return result.rateLimited() ? null : result.identity;
    }

    /**
     * Verifikasi token dengan alasan spesifik. ChatGPT memakai set
     * multi-token (maks 16 access token hidup bersamaan) supaya sesi
     * paralel/connector lain tidak saling membunuh token saat refresh
     * — akar lingkaran reconnect v7.7. Token lama satu slot tetap
     * diterima dan dimigrasikan ke set saat pertama dipakai.
     */
    public synchronized VerifyResult verifyAgentIdentityDetailed(
            String bearerToken) {
        if (bearerToken == null || bearerToken.trim().isEmpty()) {
            return new VerifyResult(null, "token_kosong");
        }
        try {
            String suppliedHash = sha256(bearerToken.trim());
            long now = System.currentTimeMillis();
            boolean expiredMatch = false;
            for (int id : agentIds()) {
                String kind = prefs.getString(
                        "agent_" + id + "_kind", "agent");
                boolean matched = false;
                String seedHash = null;
                long seedExp = 0;
                if ("chatgpt".equals(kind)) {
                    JSONArray set = loadTokenSet(id, "oauth_access_set_enc");
                    for (int i = 0; i < set.length(); i++) {
                        JSONObject entry = set.optJSONObject(i);
                        if (entry == null) continue;
                        if (hashEquals(entry.optString("h", ""),
                                suppliedHash)) {
                            if (entry.optLong("exp", 0) > now) {
                                matched = true;
                            } else {
                                expiredMatch = true;
                            }
                            break;
                        }
                    }
                    if (!matched && set.length() == 0) {
                        // Migrasi token satu slot versi lama.
                        String stored = prefs.getString(
                                "agent_" + id + "_hash_enc", null);
                        if (stored != null && hashEquals(decrypt(stored),
                                suppliedHash)) {
                            long exp = prefs.getLong("agent_" + id
                                    + "_oauth_access_exp", 0);
                            if (exp == 0 || exp > now) {
                                matched = true;
                                seedHash = suppliedHash;
                                seedExp = exp == 0
                                        ? now + OAUTH_ACCESS_TTL_MS : exp;
                            } else {
                                expiredMatch = true;
                            }
                        }
                    }
                } else {
                    String stored = prefs.getString(
                            "agent_" + id + "_hash_enc", null);
                    if (stored != null && hashEquals(decrypt(stored),
                            suppliedHash)) {
                        matched = true;
                    }
                }
                if (!matched) continue;
                Identity identity = new Identity(id, prefs.getString(
                        "agent_" + id + "_name", "Agent " + id), kind);
                if (!rateLimitOk(id)) {
                    return new VerifyResult(identity, "rate_limit");
                }
                if (seedHash != null) {
                    try {
                        JSONArray seeded = addToken(new JSONArray(),
                                seedHash, seedExp, now);
                        prefs.edit().putString("agent_" + id
                                + "_oauth_access_set_enc",
                                encrypt(seeded.toString())).commit();
                    } catch (Exception ignored) {}
                }
                touchLastSeen(id);
                return new VerifyResult(identity, "");
            }
            return new VerifyResult(null, expiredMatch
                    ? "token_kedaluwarsa" : "token_tidak_dikenal");
        } catch (Exception e) {
            return new VerifyResult(null, "error_internal");
        }
    }

    private static boolean hashEquals(String expected, String supplied) {
        return expected != null && MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8));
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
                .remove("agent_" + id + "_kind")
                .remove("agent_" + id + "_oauth_refresh_enc")
                .remove("agent_" + id + "_oauth_access_exp")
                .remove("agent_" + id + "_oauth_access_set_enc")
                .remove("agent_" + id + "_oauth_refresh_set_enc")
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
                    .remove("agent_" + id + "_oauth_access_exp")
                    .remove("agent_" + id + "_oauth_access_set_enc")
                    .remove("agent_" + id + "_oauth_refresh_set_enc");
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
    public static final long OAUTH_ACCESS_TTL_MS = 24 * 3600_000L;
    public static final long OAUTH_REFRESH_TTL_MS =
            30L * 24 * 3600_000L;
    private static final int OAUTH_MAX_TOKENS = 16;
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
                    System.currentTimeMillis() + 300_000L, null, null});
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

    /** Set hash token terenkripsi: [{h: hash, exp: epochMs}, ...]. */
    private JSONArray loadTokenSet(int id, String suffix) {
        try {
            String stored = prefs.getString(
                    "agent_" + id + "_" + suffix, null);
            if (stored == null) return new JSONArray();
            return new JSONArray(decrypt(stored));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    /** Tambah hash ke set: buang kedaluwarsa/duplikat, maks 16 terbaru. */
    private JSONArray addToken(JSONArray set, String hash, long exp,
            long now) throws Exception {
        JSONArray out = new JSONArray();
        for (int i = 0; i < set.length(); i++) {
            JSONObject entry = set.optJSONObject(i);
            if (entry == null) continue;
            if (entry.optLong("exp", 0) <= now) continue;
            if (hashEquals(entry.optString("h", ""), hash)) continue;
            out.put(entry);
        }
        out.put(new JSONObject().put("h", hash).put("exp", exp));
        while (out.length() > OAUTH_MAX_TOKENS) out.remove(0);
        return out;
    }

    private boolean tokenSetValid(JSONArray set, String hash, long now) {
        for (int i = 0; i < set.length(); i++) {
            JSONObject entry = set.optJSONObject(i);
            if (entry != null && hashEquals(entry.optString("h", ""), hash)) {
                return entry.optLong("exp", 0) > now;
            }
        }
        return false;
    }

    private synchronized OAuthTokens issueOAuthTokens() {
        return issueOAuthTokens(null);
    }

    /**
     * Terbitkan pasangan token baru TANPA membunuh token lama: access
     * dan refresh masuk set multi-token (maks 16, kedaluwarsa sendiri).
     * Slot lama satu token tetap diperbarui ke token terbaru supaya
     * downgrade/migrasi tetap jalan. Pencabutan panel membunuh semua.
     */
    private synchronized OAuthTokens issueOAuthTokens(
            String preserveRefreshHash) {
        int id = findChatGptAgentId();
        boolean isNew = id < 0;
        if (isNew) {
            id = Math.max(1, prefs.getInt("agent_next_id", 1));
            while (prefs.contains("agent_" + id + "_hash_enc")
                    || prefs.contains("agent_" + id + "_pubkey")) id++;
        }
        String access = randomToken(random, 32);
        String refresh = randomToken(random, 32);
        try {
            long now = System.currentTimeMillis();
            JSONArray accessSet = addToken(
                    loadTokenSet(id, "oauth_access_set_enc"),
                    sha256(access), now + OAUTH_ACCESS_TTL_MS, now);
            JSONArray refreshSet = loadTokenSet(
                    id, "oauth_refresh_set_enc");
            if (preserveRefreshHash != null) {
                refreshSet = addToken(refreshSet, preserveRefreshHash,
                        now + OAUTH_REFRESH_TTL_MS, now);
            }
            refreshSet = addToken(refreshSet, sha256(refresh),
                    now + OAUTH_REFRESH_TTL_MS, now);
            SharedPreferences.Editor editor = prefs.edit()
                    .putString("agent_" + id + "_kind", "chatgpt")
                    .putString("agent_" + id + "_name", "ChatGPT")
                    .putString("agent_" + id + "_hash_enc",
                            encrypt(sha256(access)))
                    .putString("agent_" + id + "_oauth_refresh_enc",
                            encrypt(sha256(refresh)))
                    .putLong("agent_" + id + "_oauth_access_exp",
                            now + OAUTH_ACCESS_TTL_MS)
                    .putString("agent_" + id + "_oauth_access_set_enc",
                            encrypt(accessSet.toString()))
                    .putString("agent_" + id + "_oauth_refresh_set_enc",
                            encrypt(refreshSet.toString()))
                    .putLong("agent_" + id + "_last_seen", now)
                    .putInt("agent_next_id", Math.max(
                            prefs.getInt("agent_next_id", 1), id + 1));
            if (isNew) editor.putLong("agent_" + id + "_paired_at", now);
            if (!editor.commit()) return null;
        } catch (Exception e) {
            return null;
        }
        lastPairedAgentName = "ChatGPT";
        return new OAuthTokens(access, refresh);
    }

    /**
     * Tukar authorization code + PKCE verifier menjadi token ChatGPT.
     * Retry exchange yang sama (client+redirect+verifier sama) selama
     * 5 menit mengembalikan pasangan token yang sama, jadi respons
     * token yang hilang di jaringan tidak memaksa reconnect/pairing
     * ulang. Verifier salah tidak membakar code.
     */
    public synchronized OAuthTokens exchangeOAuthCode(String code,
            String clientId, String redirectUri, String codeVerifier) {
        if (code == null || codeVerifier == null) return null;
        Object[] pending;
        String codeHash;
        try {
            codeHash = sha256(code.trim());
            pending = oauthCodes.get(codeHash);
        } catch (Exception e) {
            return null;
        }
        if (pending == null) return null;
        if (System.currentTimeMillis() > (Long) pending[4]) {
            oauthCodes.remove(codeHash);
            return null;
        }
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
        if (pending.length > 6 && pending[5] != null
                && pending[6] != null) {
            return new OAuthTokens((String) pending[5],
                    (String) pending[6]);
        }
        OAuthTokens tokens = issueOAuthTokens();
        if (tokens != null) {
            Object[] done = new Object[7];
            System.arraycopy(pending, 0, done, 0,
                    Math.min(pending.length, 5));
            done[5] = tokens.accessToken;
            done[6] = tokens.refreshToken;
            oauthCodes.put(codeHash, done);
        }
        return tokens;
    }

    /**
     * Refresh token ChatGPT: terbitkan pasangan baru tanpa membunuh
     * refresh/access lama (set multi-token maks 16, refresh 30 hari),
     * jadi request paralel ChatGPT tidak kena 401 palsu. Refresh
     * satu slot versi lama tetap diterima dan dimigrasikan ke set.
     */
    public synchronized OAuthTokens refreshOAuthToken(String refreshToken) {
        if (refreshToken == null || refreshToken.trim().isEmpty()) return null;
        int id = findChatGptAgentId();
        if (id < 0) return null;
        try {
            String supplied = sha256(refreshToken.trim());
            long now = System.currentTimeMillis();
            JSONArray set = loadTokenSet(id, "oauth_refresh_set_enc");
            if (tokenSetValid(set, supplied, now)) {
                return issueOAuthTokens(supplied);
            }
            if (set.length() == 0) {
                String stored = prefs.getString(
                        "agent_" + id + "_oauth_refresh_enc", null);
                if (stored != null && hashEquals(decrypt(stored),
                        supplied)) {
                    return issueOAuthTokens(supplied);
                }
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    /** Maks 600 request terotentikasi per menit per agent (429 bila lewat). */
    private boolean rateLimitOk(int agentId) {
        long now = System.currentTimeMillis();
        long[] window = rateWindows.get(agentId);
        if (window == null || now - window[0] > 60_000L) {
            rateWindows.put(agentId, new long[]{now, 1});
            return true;
        }
        return ++window[1] <= 600;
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
