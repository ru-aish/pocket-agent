package dev.pocket.agent;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Independent of the developer bridge and never included in connection details. */
final class McpTunnelCredential {
    private static final String ALIAS = "pocket-app-sharing-ngrok";
    private final android.content.SharedPreferences prefs;

    McpTunnelCredential(Context c) { prefs = c.getSharedPreferences(ALIAS, Context.MODE_PRIVATE); }
    private static synchronized SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(ALIAS)) {
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
            generator.generateKey();
        }
        return (SecretKey) store.getKey(ALIAS, null);
    }
    boolean hasToken() { return prefs.contains("auth"); }
    void save(String token) throws Exception {
        if (token.isEmpty() || token.length() > 256 || token.chars().anyMatch(Character::isWhitespace))
            throw new IllegalArgumentException("Enter a valid ngrok authtoken");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        String iv = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP);
        String ciphertext = Base64.encodeToString(cipher.doFinal(token.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
        if (!prefs.edit().putString("auth", iv + ":" + ciphertext).commit())
            throw new IllegalStateException("Could not save the token");
    }
    String read() throws Exception {
        String[] fields = prefs.getString("auth", "").split(":", 2);
        if (fields.length != 2) throw new IllegalStateException("ngrok authtoken required");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Base64.decode(fields[0], Base64.NO_WRAP)));
        return new String(cipher.doFinal(Base64.decode(fields[1], Base64.NO_WRAP)), StandardCharsets.UTF_8);
    }
    boolean forget() { return prefs.edit().remove("auth").commit(); }
}
