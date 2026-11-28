package com.lsmesh.rawwub;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class SavedRoster {
    private static final String ALIAS = "lsmesh-uwb-roster";
    private static final String ALGORITHM = "AES/GCM/NoPadding";

    record Profile(int local, String roster, boolean staticSts) {
        byte[] binding() {
            return (local + ":" + roster + ":" + staticSts).getBytes(StandardCharsets.UTF_8);
        }
    }

    private final SharedPreferences preferences;

    SavedRoster(Context context) {
        preferences = context.getSharedPreferences("saved_uwb_roster", Context.MODE_PRIVATE);
    }

    Profile profile() {
        if (!preferences.contains("encrypted_key")) {
            return null;
        }
        return new Profile(preferences.getInt("local", 0),
                preferences.getString("roster", ""), preferences.getBoolean("static_sts", false));
    }

    void save(Profile profile, byte[] teamKey) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(ALGORITHM);
        cipher.init(Cipher.ENCRYPT_MODE, deviceKey(true));
        cipher.updateAAD(profile.binding());
        byte[] encrypted = cipher.doFinal(teamKey);
        if (!preferences.edit()
                .putInt("local", profile.local())
                .putString("roster", profile.roster())
                .putBoolean("static_sts", profile.staticSts())
                .putString("iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                .putString("encrypted_key", Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .commit()) {
            throw new GeneralSecurityException("Could not save roster");
        }
    }

    byte[] load(Profile profile) throws GeneralSecurityException {
        if (!profile.equals(profile())) {
            throw new GeneralSecurityException("The roster or ranging profile changed");
        }
        Cipher cipher = Cipher.getInstance(ALGORITHM);
        byte[] iv = Base64.decode(preferences.getString("iv", ""), Base64.NO_WRAP);
        cipher.init(Cipher.DECRYPT_MODE, deviceKey(false), new GCMParameterSpec(128, iv));
        cipher.updateAAD(profile.binding());
        return cipher.doFinal(Base64.decode(preferences.getString("encrypted_key", ""), Base64.NO_WRAP));
    }

    void clear() throws GeneralSecurityException {
        if (!preferences.edit().clear().commit()) {
            throw new GeneralSecurityException("Could not clear roster");
        }
        keyStore().deleteEntry(ALIAS);
    }

    private static KeyStore keyStore() throws GeneralSecurityException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        try {
            store.load(null);
        } catch (java.io.IOException error) {
            throw new GeneralSecurityException("Could not load Android Keystore", error);
        }
        return store;
    }

    private static SecretKey deviceKey(boolean create) throws GeneralSecurityException {
        KeyStore store = keyStore();
        if (store.getKey(ALIAS, null) instanceof SecretKey key) {
            return key;
        }
        if (!create) {
            throw new GeneralSecurityException("Saved roster key is unavailable");
        }
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUnlockedDeviceRequired(true)
                .build());
        return generator.generateKey();
    }
}
