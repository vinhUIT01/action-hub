package app.actionhub;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * App-token storage encrypted with an AndroidKeyStore AES-256-GCM key
 * (no androidx / EncryptedSharedPreferences available in this toolchain).
 * Only ciphertext + IV land in SharedPreferences; the key never leaves
 * the Keystore. Limitation: on a rooted/unlocked device an attacker with
 * the app's UID can still ask the Keystore to decrypt — this protects
 * against prefs-file extraction, not against a compromised device.
 */
public final class TokenStore {
    private static final String FILE = "actionhub_token";
    private static final String K_CT = "ct";
    private static final String K_IV = "iv";
    private static final String ALIAS = "actionhub_token_key";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    private final SharedPreferences sp;

    public TokenStore(Context ctx) {
        sp = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public boolean hasToken() {
        return sp.contains(K_CT) && sp.contains(K_IV);
    }

    /** Returns the token, or null when unset / undecryptable (re-enter needed). */
    public String get() {
        String ct = sp.getString(K_CT, null);
        String iv = sp.getString(K_IV, null);
        if (ct == null || iv == null) return null;
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key(),
                    new GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)));
            byte[] plain = cipher.doFinal(Base64.decode(ct, Base64.NO_WRAP));
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    public void put(String token) throws Exception {
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, key());
        byte[] ct = cipher.doFinal(token.getBytes(StandardCharsets.UTF_8));
        sp.edit()
                .putString(K_CT, Base64.encodeToString(ct, Base64.NO_WRAP))
                .putString(K_IV, Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                .apply();
    }

    public void clear() {
        sp.edit().clear().apply();
    }

    private SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) {
            return (SecretKey) ks.getKey(ALIAS, null);
        }
        KeyGenerator gen = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                // Explicit: key must be usable while the device is locked
                // (service reconnects after reboot/Doze without unlock).
                // setUserAuthenticationRequired defaults to false; stating it
                // guards against a future edit silently breaking reconnect.
                .setUserAuthenticationRequired(false)
                .build());
        return gen.generateKey();
    }
}
