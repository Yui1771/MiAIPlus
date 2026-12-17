package io.github.miaiplus;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.HexFormat;
import java.util.Locale;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

public class PcWireTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final PcWire.Authorizer UNEXPECTED = (fingerprint, code, pair) -> {
        throw new AssertionError("An invalid proof must not reach the pairing UI");
    };

    @Test public void pairingVerifiesBothSignaturesAndTheComparisonCodeWithoutOpeningATrafficChannel() throws Exception {
        Peer peer = new Peer(true);
        assertEquals("", peer.authenticate(""));
        peer.verifyPhone();
        assertThrows(IOException.class, peer.wire::read);
        assertThrows(IOException.class, () -> peer.wire.write(new JSONObject()));
    }

    @Test public void deniedPairingAndUnpinnedConnectionsReceiveOnlyAnError() throws Exception {
        for (String error : new String[]{"pairing_required", "pairing_denied", "pairing_busy", "pairing_timeout", "device_locked"}) {
            Peer peer = new Peer(!error.equals("pairing_required"));
            assertEquals("", peer.authenticate(error));
            JSONObject response = peer.response();
            assertEquals(1, response.length());
            assertEquals(error, response.getString("error"));
            assertThrows(IOException.class, peer.wire::read);
        }
    }

    @Test public void newNoncesAndEphemeralKeysPreventReplayEvenWithTheSameSigningKey() throws Exception {
        Peer peer = new Peer(false);
        peer.connect();
        var output = new ByteArrayOutputStream();
        PcWire second = new PcWire(new ByteArrayInputStream(peer.reply), output);
        assertThrows(IOException.class, () -> second.authenticate(peer.phone, 35, UNEXPECTED));
        JSONObject challenge = new JSONObject(output.toString(UTF_8));
        assertNotEquals(peer.challenge.getString("nonce"), challenge.getString("nonce"));
        assertNotEquals(peer.challenge.getString("ephemeral"), challenge.getString("ephemeral"));
        assertEquals(peer.challenge.getString("key"), challenge.getString("key"));
        assertEquals(1, output.toString(UTF_8).lines().count());
    }

    @Test public void malformedKeysOrAChangedOperationCannotTriggerPairing() throws Exception {
        for (String key : new String[]{"pair", "nonce", "key", "ephemeral", "early_data"}) {
            Peer peer = new Peer(false);
            peer.change = key;
            assertThrows(key, IOException.class, () -> peer.wire.authenticate(peer.phone, 35, UNEXPECTED));
            assertEquals(0, peer.output.size());
        }
    }

    @Test public void oldProtocolMalformedOrOversizeHellosReceiveNoPhoneProof() throws Exception {
        KeyPair phone = keyPair();
        for (String line : new String[]{" ".repeat(4096), "{\"nonce\":\"old\",\"proof\":\"bad\"}\n", "{}"}) {
            var output = new ByteArrayOutputStream();
            var wire = new PcWire(new ByteArrayInputStream(line.getBytes(UTF_8)), output);
            assertThrows(IOException.class, () -> wire.authenticate(phone, 33, UNEXPECTED));
            assertEquals(1, output.toString(UTF_8).lines().count());
        }
    }

    @Test public void bothDirectionsUseIndependentCountersAndExactUtf8ByteLengths() throws Exception {
        Peer peer = new Peer(false);
        peer.connect();
        String goal = "搜索 \"x\" \\ / # [] {}";
        String first = new JSONObject().put("goal", goal).toString();
        String padding = " ".repeat(64 * 1024 - first.getBytes(UTF_8).length);
        byte[] request = peer.request(0, (padding + first).getBytes(UTF_8));
        byte[] second = peer.request(1, "{\"op\":\"status\"}".getBytes(UTF_8));
        peer.feed(ByteBuffer.allocate(request.length + second.length).put(request).put(second).array());
        assertEquals(goal, peer.wire.read().getString("goal"));
        assertEquals("status", peer.wire.read().getString("op"));
        assertThrows(EOFException.class, peer.wire::read);
        peer.wire.write(new JSONObject().put("image", "测试"));
        peer.wire.write(new JSONObject().put("ok", true));
        var replies = new DataInputStream(new ByteArrayInputStream(peer.output.toByteArray()));
        for (int i = 0; i < 2; i++) {
            byte[] ciphertext = replies.readNBytes(replies.readInt());
            byte[] plaintext = crypt(Cipher.DECRYPT_MODE, peer.phoneTraffic, i, ciphertext);
            String expected = i == 0 ? "{\"image\":\"测试\"}" : "{\"ok\":true}";
            assertEquals(expected, new String(plaintext, UTF_8));
        }
        assertEquals(-1, replies.read());
    }

    @Test public void tamperedRepeatedAndTruncatedFramesAreRejected() throws Exception {
        Peer peer = new Peer(false);
        peer.connect();
        byte[] valid = peer.request(0, "{}".getBytes(UTF_8));
        peer.feed(valid);
        peer.wire.read();
        peer.feed(valid);
        assertThrows(IOException.class, peer.wire::read);
        byte[] changed = peer.request(2, "{}".getBytes(UTF_8));
        changed[changed.length - 1] ^= 1;
        peer.feed(changed);
        assertThrows(IOException.class, peer.wire::read);
        for (int length : new int[]{-1, 0, 16, 64 * 1024 + 17}) {
            peer.feed(ByteBuffer.allocate(4).putInt(length).array());
            assertFalse(assertThrows(IOException.class, peer.wire::read) instanceof EOFException);
        }
        peer.feed(ByteBuffer.allocate(4).putInt(23).array());
        assertThrows(EOFException.class, peer.wire::read);
    }

    @Test public void malformedJsonInvalidUtf8AndExcessiveNestingFailBeforeDispatch() throws Exception {
        Peer peer = new Peer(false);
        peer.connect();
        int sequence = 0;
        for (String line : new String[]{"{\"goal\":\"ab", "{\"x\":1", "{#comment}", "{\"key\"=1}",
                "{\"key\":1;\"ok\":true}", "{\"key\":\"\t\"}", "{}\u0000{}", "{}\n",
                "{\"x\":" + "[".repeat(8) + "]".repeat(8) + "}"}) {
            peer.feed(peer.request(sequence++, line.getBytes(UTF_8)));
            assertThrows(line, IOException.class, peer.wire::read);
        }
        for (String line : new String[]{"{} {}", "{} garbage", "[]"}) {
            peer.feed(peer.request(sequence++, line.getBytes(UTF_8)));
            assertThrows(line, JSONException.class, peer.wire::read);
        }
        peer.feed(peer.request(sequence, new byte[]{'{', '"', 'x', '"', ':', '"', (byte) 0xc3, '"', '}'}));
        assertThrows(IOException.class, peer.wire::read);
    }

    @Test public void oversizeResponseNeverWritesAPartialFrame() throws Exception {
        Peer peer = new Peer(false);
        peer.connect();
        JSONObject reply = new JSONObject().put("image", "x".repeat(12 * 1024 * 1024));
        assertThrows(IOException.class, () -> peer.wire.write(reply));
        assertEquals(0, peer.output.size());
    }

    /** Independent PC endpoint. The first read sees the phone challenge and queues a signed reply. */
    private static final class Peer extends InputStream {
        final KeyPair phone = keyPair();
        final KeyPair pc = keyPair();
        final boolean pair;
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        final PcWire wire = new PcWire(this, output);
        ByteArrayInputStream pending;
        String transcript, fingerprint, code, change = "";
        JSONObject challenge;
        byte[] reply, pcTraffic, phoneTraffic;

        Peer(boolean pair) throws Exception { this.pair = pair; }

        void connect() throws Exception {
            String actual = authenticate("");
            assertEquals(fingerprint, actual);
            verifyPhone();
        }

        String authenticate(String error) throws Exception {
            return wire.authenticate(phone, 35, (id, comparison, pairing) -> {
                assertEquals(fingerprint, id);
                assertEquals(code, comparison);
                assertEquals(pair, pairing);
                return error;
            });
        }

        @Override public int read() {
            if (pending == null) {
                try { answer(); }
                catch (Exception failure) { throw new AssertionError(failure); }
            }
            return pending.read();
        }

        void feed(byte[] bytes) { pending = new ByteArrayInputStream(bytes); }

        JSONObject response() throws Exception {
            String text = output.toString(UTF_8);
            assertTrue(text.endsWith("\n"));
            output.reset();
            return new JSONObject(text);
        }

        private void answer() throws Exception {
            challenge = response();
            assertEquals(2, challenge.getInt("v"));
            assertEquals(35, challenge.getInt("sdk"));
            assertTrue(challenge.getString("nonce").matches("[0-9a-f]{64}"));
            assertEquals(HEX.formatHex(phone.getPublic().getEncoded()), challenge.getString("key"));
            KeyPair ephemeral = keyPair();
            String nonce = "ae".repeat(32);
            String key = HEX.formatHex(pc.getPublic().getEncoded());
            String point = HEX.formatHex(ephemeral.getPublic().getEncoded());
            String remote = challenge.getString("ephemeral");
            transcript = "miaiplus-v2:" + BuildConfig.APPLICATION_ID + ":35:" + challenge.getString("nonce") + ":"
                + nonce + ":" + challenge.getString("key") + ":" + key + ":" + remote + ":" + point + (pair ? ":pair" : ":connect");
            var hash = MessageDigest.getInstance("SHA-256");
            fingerprint = HEX.formatHex(hash.digest(pc.getPublic().getEncoded()));
            String digest = HEX.formatHex(hash.digest(("code:" + transcript).getBytes(UTF_8))).toUpperCase(Locale.ROOT);
            code = String.join(" ", digest.substring(0, 4), digest.substring(4, 8), digest.substring(8, 12));
            Signature signer = Signature.getInstance("SHA256withECDSA");
            signer.initSign(pc.getPrivate());
            signer.update(("pc:" + transcript).getBytes(UTF_8));
            JSONObject answer = new JSONObject().put("nonce", nonce).put("key", key).put("ephemeral", point)
                .put("pair", pair).put("proof", HEX.formatHex(signer.sign()));
            switch (change) {
                case "pair" -> answer.put("pair", !pair);
                case "nonce" -> answer.put("nonce", nonce.toUpperCase(Locale.ROOT));
                case "key" -> answer.put("key", key.substring(2));
                case "ephemeral" -> answer.put("ephemeral", "31" + point.substring(2));
            }
            reply = (answer + (change.equals("early_data") ? "\n{}\n" : "\n")).getBytes(UTF_8);
            feed(reply);
            var agreement = KeyAgreement.getInstance("ECDH");
            agreement.init(ephemeral.getPrivate());
            agreement.doPhase(KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(HEX.parseHex(remote))), true);
            byte[] prk = hmac(hash.digest(transcript.getBytes(UTF_8)), agreement.generateSecret());
            pcTraffic = hmac(prk, new byte[]{'p', 'c', 1});
            phoneTraffic = hmac(prk, new byte[]{'p', 'h', 'o', 'n', 'e', 1});
        }

        void verifyPhone() throws Exception {
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(phone.getPublic());
            verifier.update(("phone:" + transcript).getBytes(UTF_8));
            assertTrue(verifier.verify(HEX.parseHex(response().getString("proof"))));
        }

        byte[] request(int sequence, byte[] text) throws Exception {
            byte[] body = crypt(Cipher.ENCRYPT_MODE, pcTraffic, sequence, text);
            return ByteBuffer.allocate(4 + body.length).putInt(body.length).put(body).array();
        }
    }

    private static KeyPair keyPair() throws Exception {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    private static byte[] hmac(byte[] key, byte[] bytes) throws Exception {
        Mac hmac = Mac.getInstance("HmacSHA256");
        hmac.init(new SecretKeySpec(key, "HmacSHA256"));
        return hmac.doFinal(bytes);
    }

    private static byte[] crypt(int mode, byte[] key, int counter, byte[] bytes) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        byte[] nonce = ByteBuffer.allocate(12).putInt(8, counter).array();
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        return cipher.doFinal(bytes);
    }
}
