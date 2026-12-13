package com.termux.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Map;
import java.util.TreeMap;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The passwords, tokens and other private values the user saved for the agent. The agent uses
 * them by name ({@code {{secret:NAME}}}) and is never shown a value.
 *
 * <p>Values are kept in the app's private storage, encrypted with a key in the Android Keystore,
 * which cannot be copied off the device. Before Android 6 there is no such key: the key is then
 * kept next to the values, which only protects them as far as the app's private storage does.
 */
public final class AgentSecrets {

    private static final String PREFS = "agent_secrets";
    private static final String KEY_ALIAS = "agent_secrets";
    private static final String FALLBACK_KEY = "\u0000key";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    private AgentSecrets() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Every saved secret's name with its note, sorted by name. */
    public static Map<String, String> list(Context context) {
        Map<String, String> names = new TreeMap<>();
        for (Map.Entry<String, ?> entry : prefs(context).getAll().entrySet()) {
            if (entry.getKey().equals(FALLBACK_KEY) || !(entry.getValue() instanceof String)) {
                continue;
            }
            try {
                names.put(entry.getKey(), new JSONObject((String) entry.getValue()).optString("note", ""));
            } catch (org.json.JSONException e) {
                // Not one of ours.
            }
        }
        return names;
    }

    /** The value, or null if there is none with that name or it can no longer be read. */
    public static String get(Context context, String name) {
        String stored = name == null ? null : prefs(context).getString(name, null);
        if (stored == null) {
            return null;
        }
        try {
            JSONObject json = new JSONObject(stored);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key(context),
                    new GCMParameterSpec(128, Base64.decode(json.getString("iv"), Base64.NO_WRAP)));
            return new String(cipher.doFinal(Base64.decode(json.getString("value"), Base64.NO_WRAP)), StandardCharsets.UTF_8);
        } catch (Exception e) {
            // The key is gone (a restored backup, for one): the value has to be entered again.
            android.util.Log.w("AgentSecrets", "could not read " + name + ": " + e);
            return null;
        }
    }

    /** The login name (user name, e-mail) saved with a secret, or null. It is not kept private. */
    public static String login(Context context, String name) {
        String stored = name == null ? null : prefs(context).getString(name, null);
        if (stored == null) {
            return null;
        }
        try {
            String login = new JSONObject(stored).optString("login", "");
            return login.isEmpty() ? null : login;
        } catch (org.json.JSONException e) {
            return null;
        }
    }

    /**
     * Saves a value under a name (see {@link com.termux.agent.core.tool.Secrets#normalize}), with
     * what it is for and, for an account, its login name. Only the value is encrypted.
     */
    public static void put(Context context, String name, String value, String note, String login) throws Exception {
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, key(context));
        JSONObject json = new JSONObject();
        json.put("iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP));
        json.put("value", Base64.encodeToString(cipher.doFinal(value.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP));
        json.put("note", note == null ? "" : note.trim());
        json.put("login", login == null ? "" : login.trim());
        prefs(context).edit().putString(name, json.toString()).apply();
    }

    /** Changes what a secret is for and its login name; the value stays as it is. */
    public static void putDetails(Context context, String name, String note, String login) {
        String stored = prefs(context).getString(name, null);
        if (stored == null) {
            return;
        }
        try {
            JSONObject json = new JSONObject(stored);
            json.put("note", note == null ? "" : note.trim());
            json.put("login", login == null ? "" : login.trim());
            prefs(context).edit().putString(name, json.toString()).apply();
        } catch (org.json.JSONException e) {
            // Not one of ours.
        }
    }

    public static void delete(Context context, String name) {
        prefs(context).edit().remove(name).apply();
    }

    private static synchronized SecretKey key(Context context) throws Exception {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            KeyStore store = KeyStore.getInstance("AndroidKeyStore");
            store.load(null);
            KeyStore.Entry entry = store.getEntry(KEY_ALIAS, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            }
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());
            return generator.generateKey();
        }
        SharedPreferences prefs = prefs(context);
        String saved = prefs.getString(FALLBACK_KEY, null);
        if (saved == null) {
            byte[] fresh = new byte[32];
            new SecureRandom().nextBytes(fresh);
            saved = Base64.encodeToString(fresh, Base64.NO_WRAP);
            prefs.edit().putString(FALLBACK_KEY, saved).commit();
        }
        return new SecretKeySpec(Base64.decode(saved, Base64.NO_WRAP), "AES");
    }
}
