package dev.pocket.agent;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Credentials encrypted with a non-exportable Android Keystore key. No cloud backup. */
final class DevSecrets {
    private static final Object KEY_LOCK = new Object();
    private final android.content.SharedPreferences prefs;
    DevSecrets(Context c) {prefs=c.getSharedPreferences("development-bridge-secrets",Context.MODE_PRIVATE);}
    private SecretKey key() throws Exception {
        synchronized (KEY_LOCK) { return loadKey(); }
    }
    private SecretKey loadKey() throws Exception {
        KeyStore store=KeyStore.getInstance("AndroidKeyStore");store.load(null);
        if(!store.containsAlias("pocket-agent-dev-bridge")) {
            KeyGenerator generator=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
            generator.init(new KeyGenParameterSpec.Builder("pocket-agent-dev-bridge",KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());generator.generateKey();
        }
        return (SecretKey)store.getKey("pocket-agent-dev-bridge",null);
    }
    synchronized String read(String name) throws Exception {
        String stored=prefs.getString(name,"");if(stored.isEmpty()) return "";
        String[] parts=stored.split(":",2);if(parts.length!=2) throw new IllegalStateException("Invalid credential storage");
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,key(),new GCMParameterSpec(128,Base64.decode(parts[0],Base64.NO_WRAP)));
        return new String(cipher.doFinal(Base64.decode(parts[1],Base64.NO_WRAP)),StandardCharsets.UTF_8);
    }
    synchronized void write(String name,String value) throws Exception {
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,key());
        String encrypted=Base64.encodeToString(cipher.getIV(),Base64.NO_WRAP)+":"+Base64.encodeToString(cipher.doFinal(value.getBytes(StandardCharsets.UTF_8)),Base64.NO_WRAP);
        if(!prefs.edit().putString(name,encrypted).commit()) throw new IllegalStateException("Credential storage failed");
    }
    synchronized String bearer() throws Exception {
        synchronized (KEY_LOCK) {
            String token=read("bearer");if(!token.isEmpty()) return token;
            byte[] entropy=new byte[32];new SecureRandom().nextBytes(entropy);
            token=Base64.encodeToString(entropy,Base64.URL_SAFE|Base64.NO_WRAP|Base64.NO_PADDING);write("bearer",token);return token;
        }
    }
    void rotateBearer() {
        synchronized (KEY_LOCK) {
            if (!prefs.edit().remove("bearer").commit()) throw new IllegalStateException("Bearer reset failed");
        }
    }
    String ngrok() throws Exception {return read("ngrok");}
    boolean hasNgrok() {return !prefs.getString("ngrok","").isEmpty();}
    synchronized void forgetNgrok() throws Exception {
        if(!prefs.edit().remove("ngrok").remove("domain").commit())
            throw new IllegalStateException("Credential removal failed");
    }
    String domain() {return prefs.getString("domain","");}
    // Only allow a DNS hostname or an exact HTTPS URL of that hostname. No
    // credentials, custom path, port, query, numeric IP, or wildcard.
    static String normalizeDomain(String input) throws Exception {
        String value=input.trim();
        if(value.isEmpty())return "";
        java.net.URI uri=new java.net.URI(value.contains("://")?value:"https://"+value);
        String host=uri.getHost();
        if(!"https".equalsIgnoreCase(uri.getScheme())||host==null||uri.getPort()!=-1||
            uri.getRawUserInfo()!=null||uri.getRawQuery()!=null||uri.getRawFragment()!=null||
            !(uri.getRawPath().isEmpty()||uri.getRawPath().equals("/"))||host.length()>253||
            !host.matches("(?i)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?"))
            throw new IllegalArgumentException("Enter an HTTPS DNS hostname only");
        return host.toLowerCase(java.util.Locale.ROOT);
    }
    void saveDomain(String domain) throws Exception {
        if(!prefs.edit().putString("domain",normalizeDomain(domain)).commit())throw new IllegalStateException("Domain storage failed");
    }
}
