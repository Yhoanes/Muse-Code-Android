package com.mc.ide.security;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Hardware-backed Android Keystore AES-256-GCM vault for Muse Code credentials
 * ({@code META_API_KEY} and local master secret).
 */
public final class SecretStore {

    private static final String TAG = "MC_SecretStore";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "mc_credential_master_v1";
    private static final String PREFS = "mc_secrets";
    private static final String PREF_MASTER_SECRET = "muse_credential_secret_gcm";
    private static final String PREF_MASTER_FALLBACK = "muse_credential_secret_fb";
    private static final String PREF_META_API_KEY = "meta_api_key_gcm";
    private static final String PREF_META_API_KEY_FB = "meta_api_key_fb";
    private static final int GCM_TAG_BITS = 128;

    private SecretStore() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static SecretKey getOrCreateKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(KEYSTORE);
        ks.load(null);
        KeyStore.Entry entry = ks.getEntry(KEY_ALIAS, null);
        if (entry instanceof KeyStore.SecretKeyEntry) {
            return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
        }
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        gen.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }

    private static String generateRandomHexSecret() {
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : raw) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }

    public static synchronized String getOrCreateCredentialSecret(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        String sealed = sp.getString(PREF_MASTER_SECRET, null);
        if (sealed != null && !sealed.isEmpty()) {
            String decrypted = decrypt(sealed);
            if (decrypted != null && decrypted.length() >= 32) {
                return decrypted;
            }
        }
        String fb = sp.getString(PREF_MASTER_FALLBACK, null);
        if (fb != null && fb.length() >= 32) {
            String enc = encrypt(fb);
            if (enc != null) {
                sp.edit().putString(PREF_MASTER_SECRET, enc).remove(PREF_MASTER_FALLBACK).commit();
            }
            return fb;
        }
        String fresh = generateRandomHexSecret();
        String enc = encrypt(fresh);
        if (enc != null) {
            sp.edit().putString(PREF_MASTER_SECRET, enc).remove(PREF_MASTER_FALLBACK).commit();
        } else {
            sp.edit().putString(PREF_MASTER_FALLBACK, fresh).commit();
        }
        return fresh;
    }

    public static synchronized boolean hasMetaApiKey(Context ctx) {
        String key = getMetaApiKey(ctx);
        return key != null && !key.trim().isEmpty();
    }

    public static synchronized String getMetaApiKey(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        String sealed = sp.getString(PREF_META_API_KEY, null);
        if (sealed != null && !sealed.isEmpty()) {
            String dec = decrypt(sealed);
            if (dec != null && !dec.isEmpty()) {
                return dec;
            }
        }
        return sp.getString(PREF_META_API_KEY_FB, null);
    }

    public static synchronized boolean setMetaApiKey(Context ctx, String apiKey) {
        SharedPreferences sp = prefs(ctx);
        if (apiKey == null || apiKey.trim().isEmpty()) {
            clearMetaApiKey(ctx);
            return true;
        }
        String clean = apiKey.trim();
        String enc = encrypt(clean);
        if (enc != null) {
            return sp.edit().putString(PREF_META_API_KEY, enc).remove(PREF_META_API_KEY_FB).commit();
        }
        Log.w(TAG, "Keystore unavailable; storing META_API_KEY in app-private prefs");
        return sp.edit().putString(PREF_META_API_KEY_FB, clean).remove(PREF_META_API_KEY).commit();
    }

    public static synchronized void clearMetaApiKey(Context ctx) {
        prefs(ctx).edit().remove(PREF_META_API_KEY).remove(PREF_META_API_KEY_FB).commit();
    }

    private static String encrypt(String plaintext) {
        try {
            SecretKey key = getOrCreateKey();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key);
            byte[] iv = cipher.getIV();
            byte[] ct = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return Base64.encodeToString(iv, Base64.NO_WRAP)
                    + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
        } catch (Throwable t) {
            Log.w(TAG, "Keystore encrypt failed: " + t.getMessage());
            return null;
        }
    }

    private static String decrypt(String blob) {
        try {
            int sep = blob.indexOf(':');
            if (sep <= 0) return null;
            byte[] iv = Base64.decode(blob.substring(0, sep), Base64.NO_WRAP);
            byte[] ct = Base64.decode(blob.substring(sep + 1), Base64.NO_WRAP);
            SecretKey key = getOrCreateKey();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            return new String(cipher.doFinal(ct), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            Log.w(TAG, "Keystore decrypt failed: " + t.getMessage());
            return null;
        }
    }
}
