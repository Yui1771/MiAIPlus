package io.github.miaiplus;

import static org.junit.Assert.*;

import android.app.Application;
import android.security.keystore.KeyProperties;
import java.security.spec.ECGenParameterSpec;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class PcIdentityTest {
    @Test public void persistentIdentityIsRestrictedToP256SignaturesAndUsesAStableAlias() {
        var spec = PcIdentity.signingSpec();
        assertEquals("miaiplus.phone_use.identity.v2", spec.getKeystoreAlias());
        assertEquals(KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY, spec.getPurposes());
        assertEquals("secp256r1", ((ECGenParameterSpec) spec.getAlgorithmParameterSpec()).getName());
        assertArrayEquals(new String[]{KeyProperties.DIGEST_SHA256}, spec.getDigests());
    }
}
