package link.android;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import link.core.Lan;
import java.security.*;
import java.security.spec.ECGenParameterSpec;

final class ReceiverKey {
    private static final String ALIAS = "anytoss-receive";
    private final KeyStore store;

    ReceiverKey() throws Exception {
        store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
    }

    Lan.Identity create() throws Exception {
        if (store.containsAlias(ALIAS)) return Lan.identity(store, ALIAS, null);
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC", "AndroidKeyStore");
        generator.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384,
                        KeyProperties.DIGEST_SHA512)
                .build());
        generator.generateKeyPair();
        return Lan.identity(store, ALIAS, null);
    }

}
