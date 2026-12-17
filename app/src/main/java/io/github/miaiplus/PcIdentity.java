package io.github.miaiplus;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.spec.ECGenParameterSpec;

/** Persistent app-scoped signing key. Each connection generates its own separate ECDH key. */
final class PcIdentity {
    private static final String STORE = "AndroidKeyStore";
    private static final String ALIAS = "miaiplus.phone_use.identity.v2";

    private PcIdentity() { }

    static synchronized KeyPair load() throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance(STORE);
        store.load(null);
        KeyStore.Entry entry = store.getEntry(ALIAS, null);
        if (entry instanceof KeyStore.PrivateKeyEntry identity)
            return new KeyPair(identity.getCertificate().getPublicKey(), identity.getPrivateKey());
        if (entry != null) throw new GeneralSecurityException("Invalid phone identity");

        KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE);
        generator.initialize(signingSpec());
        return generator.generateKeyPair();
    }

    static KeyGenParameterSpec signingSpec() {
        return new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
            .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build();
    }
}
