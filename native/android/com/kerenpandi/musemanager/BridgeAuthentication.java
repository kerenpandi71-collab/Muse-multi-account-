package com.kerenpandi.musemanager;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Pairing eksplisit: dashboard menampilkan kode pairing sekali pakai berumur pendek.
 * Token yang diterbitkan hanya disimpan sebagai hash SHA-256 terenkripsi AES-GCM
 * dengan kunci Android Keystore; token mentah tidak pernah disimpan/dilog.
 */
public final class BridgeAuthentication {
    private static final String PREFS = "muse_bridge_auth";
    private static final String KEY_ALIAS = "muse_bridge_token_key";
    private static final long PAIRING_TTL_MS = 5 * 60 * 1000L;
    private static final int MAX_PAIR_ATTEMPTS = 5;
    private final SharedPreferences prefs;
    private final SecureRandom random = new SecureRandom();
    private String pairingCode;
    private long pairingExpiresAt;
    private int pairingAttempts;
    private long windowStart;
    private int windowCount;

    public BridgeAuthentication(Context context) {
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public synchronized String beginPairing() {
        byte[] raw = new byte[10];
        random.nextBytes(raw);
        pairingCode = Base64.encodeToString(raw, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        pairingExpiresAt = System.currentTimeMillis() + PAIRING_TTL_MS;
        pairingAttempts = 0;
        return pairingCode;
    }

    public synchronized boolean pairingActive() {
        return pairingCode != null && System.currentTimeMillis() < pairingExpiresAt;
    }

    /** Tukar kode pairing dengan token baru. Mengembalikan token mentah sekali saja, atau null. */
    public synchronized String pair(String suppliedCode) {
        if (!pairingActive() || suppliedCode == null) return null;
        if (++pairingAttempts > MAX_PAIR_ATTEMPTS) { pairingCode = null; return null; }
        boolean ok = MessageDigest.isEqual(
                pairingCode.getBytes(StandardCharsets.UTF_8),
                suppliedCode.trim().getBytes(StandardCharsets.UTF_8));
        if (!ok) return null;
        pairingCode = null;
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String token = Base64.encodeToString(raw, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        try {
            String encryptedHash = encrypt(sha256(token));
            prefs.edit().putString("token_hash_enc", encryptedHash)
                    .putLong("paired_at", System.currentTimeMillis()).apply();
            return token;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Pairing otomatis untuk klien lokal di perangkat yang sama: pengguna tidak
     * menyalin kode apa pun. Token mentah hanya disimpan terenkripsi Keystore
     * (untuk klien lokal), hash-nya untuk verifikasi. Tetap bisa dicabut.
     */
    public synchronized boolean ensureLocalToken() {
        if (isPaired() && prefs.getString("token_enc", null) != null) return true;
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String token = Base64.encodeToString(raw, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        try {
            prefs.edit().putString("token_hash_enc", encrypt(sha256(token)))
                    .putString("token_enc", encrypt(token))
                    .putLong("paired_at", System.currentTimeMillis()).apply();
            pairingCode = null;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized boolean isPaired() {
        return prefs.getString("token_hash_enc", null) != null;
    }

    public synchronized boolean verify(String bearerToken) {
        if (bearerToken == null || bearerToken.isEmpty() || !rateLimitOk()) return false;
        String stored = prefs.getString("token_hash_enc", null);
        if (stored == null) return false;
        try {
            String expectedHash = decrypt(stored);
            return MessageDigest.isEqual(
                    expectedHash.getBytes(StandardCharsets.UTF_8),
                    sha256(bearerToken.trim()).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized void revoke() {
        pairingCode = null;
        prefs.edit().remove("token_hash_enc").remove("token_enc").remove("paired_at").apply();
    }

    /** Maks 60 request terotentikasi per menit. */
    private boolean rateLimitOk() {
        long now = System.currentTimeMillis();
        if (now - windowStart > 60_000L) { windowStart = now; windowCount = 0; }
        return ++windowCount <= 60;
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
