package io.github.miaiplus;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Locale;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONException;
import org.json.JSONObject;

/** One ADB connection. The two signed identities bind fresh ECDH keys to this app, SDK and operation. */
final class PcWire {
    private static final int MAX_HANDSHAKE = 4096;
    private static final int MAX_REQUEST = 64 * 1024;
    private static final int MAX_REPLY = 12 * 1024 * 1024;
    private static final int TAG_BYTES = 16;
    // DER SubjectPublicKeyInfo for id-ecPublicKey, prime256v1 and an uncompressed 65-byte point.
    private static final String P256_PREFIX = "3059301306072a8648ce3d020106082a8648ce3d03010703420004";
    private static final SecureRandom RANDOM = new SecureRandom();
    private final DataInputStream input;
    private final DataOutputStream output;
    private Traffic incoming, outgoing;

    interface Authorizer {
        /** Return an empty string to approve, or the protocol error to send to the PC. */
        String authorize(String fingerprint, String comparisonCode, boolean pair);
    }

    PcWire(InputStream input, OutputStream output) {
        this.input = new DataInputStream(new BufferedInputStream(input));
        this.output = new DataOutputStream(output);
    }

    /** Only a successful connection returns a fingerprint. Pairing never grants a command channel. */
    String authenticate(KeyPair identity, int sdk, Authorizer auth)
            throws IOException, JSONException, GeneralSecurityException {
        if (incoming != null) throw new IOException("Channel already established");
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair ephemeral = generator.generateKeyPair();
        byte[] nonce = new byte[32];
        RANDOM.nextBytes(nonce);
        String phoneNonce = hex(nonce);
        String phoneKey = publicHex(identity.getPublic());
        String phoneEphemeral = publicHex(ephemeral.getPublic());
        sendLine(new JSONObject().put("v", 2).put("sdk", sdk).put("nonce", phoneNonce)
            .put("key", phoneKey).put("ephemeral", phoneEphemeral));

        JSONObject peer = readLine();
        // A descriptor poll cannot see pipelined bytes already read into the Java buffer.
        if (input.available() != 0) throw new IOException("Unexpected data before authorization");
        if (peer.length() != 5 || !(peer.opt("pair") instanceof Boolean pair)
                || !(peer.opt("nonce") instanceof String pcNonce) || !pcNonce.matches("[0-9a-f]{64}"))
            throw new IOException("Invalid handshake");
        PublicKey pcKey = publicKey(peer.opt("key"));
        PublicKey pcEphemeral = publicKey(peer.opt("ephemeral"));
        String transcript = String.join(":", "miaiplus-v2", BuildConfig.APPLICATION_ID, Integer.toString(sdk),
            phoneNonce, pcNonce, phoneKey, publicHex(pcKey), phoneEphemeral, publicHex(pcEphemeral),
            pair ? "pair" : "connect");
        Signature verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(pcKey);
        verifier.update(("pc:" + transcript).getBytes(UTF_8));
        byte[] proof = decodeHex(peer.opt("proof"), 8, 72);
        if (proof[0] != 0x30 || proof[1] != proof.length - 2 || !verifier.verify(proof))
            throw new IOException("Authentication failed");

        KeyAgreement agreement = KeyAgreement.getInstance("ECDH");
        agreement.init(ephemeral.getPrivate());
        agreement.doPhase(pcEphemeral, true);
        String fingerprint = fingerprint(pcKey);
        String code = displayCode(hex(sha256(("code:" + transcript).getBytes(UTF_8))));
        String error = auth.authorize(fingerprint, code, pair);
        if (error == null) throw new IOException("Missing authorization");
        if (!error.isEmpty()) {
            sendLine(new JSONObject().put("error", error));
            return "";
        }

        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(identity.getPrivate());
        signer.update(("phone:" + transcript).getBytes(UTF_8));
        sendLine(new JSONObject().put("proof", hex(signer.sign())));
        if (pair) return "";

        // HKDF-SHA256 extract, then expand exactly one block per direction.
        byte[] secret = agreement.generateSecret();
        if (secret.length != 32) throw new GeneralSecurityException("Invalid ECDH secret length");
        Mac kdf = Mac.getInstance("HmacSHA256");
        kdf.init(new SecretKeySpec(sha256(transcript.getBytes(UTF_8)), "HmacSHA256"));
        byte[] prk = kdf.doFinal(secret);
        Arrays.fill(secret, (byte) 0);
        kdf.init(new SecretKeySpec(prk, "HmacSHA256"));
        Arrays.fill(prk, (byte) 0);
        incoming = new Traffic(kdf, "pc");
        outgoing = new Traffic(kdf, "phone");
        return fingerprint;
    }

    static String fingerprint(PublicKey key) throws GeneralSecurityException {
        return hex(sha256(key.getEncoded()));
    }

    static String displayCode(String digest) {
        return (digest.substring(0, 4) + " " + digest.substring(4, 8) + " " + digest.substring(8, 12))
            .toUpperCase(Locale.ROOT);
    }

    private static byte[] sha256(byte[] value) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-256").digest(value);
    }

    static String hex(byte[] value) {
        char[] alphabet = "0123456789abcdef".toCharArray();
        StringBuilder result = new StringBuilder(value.length * 2);
        for (byte b : value) result.append(alphabet[(b & 0xff) >>> 4]).append(alphabet[b & 15]);
        return result.toString();
    }

    private static byte[] decodeHex(Object field, int min, int max) throws IOException {
        if (!(field instanceof String text) || text.length() < 2 * min || text.length() > 2 * max
                || text.length() % 2 != 0 || !text.matches("[0-9a-f]+")) throw new IOException("Invalid hex");
        byte[] result = new byte[text.length() / 2];
        for (int i = 0; i < result.length; i++) {
            int high = Character.digit(text.charAt(2 * i), 16);
            int low = Character.digit(text.charAt(2 * i + 1), 16);
            result[i] = (byte) (high * 16 + low);
        }
        return result;
    }

    private static String publicHex(PublicKey key) throws GeneralSecurityException {
        String value = hex(key.getEncoded());
        if (value.length() != 182 || !value.startsWith(P256_PREFIX))
            throw new GeneralSecurityException("Expected a P-256 public key");
        return value;
    }

    private static PublicKey publicKey(Object field) throws GeneralSecurityException, IOException {
        byte[] encoded = decodeHex(field, 91, 91);
        if (!((String) field).startsWith(P256_PREFIX)) throw new IOException("Expected a P-256 public key");
        return KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(encoded));
    }

    private void sendLine(JSONObject object) throws IOException {
        byte[] bytes = object.toString().getBytes(UTF_8);
        if (bytes.length >= MAX_HANDSHAKE) throw new IOException("Handshake too large");
        output.write(bytes);
        output.writeByte('\n');
        output.flush();
    }

    private JSONObject readLine() throws IOException, JSONException {
        byte[] line = new byte[MAX_HANDSHAKE];
        for (int i = 0; i < line.length; i++) {
            int value = input.readUnsignedByte();
            if (value == '\n') return parse(Arrays.copyOf(line, i));
            line[i] = (byte) value;
        }
        throw new IOException("Handshake too large");
    }

    JSONObject read() throws IOException, JSONException {
        if (incoming == null) throw new IOException("Channel not established");
        int length = input.readInt();
        if (length <= TAG_BYTES || length > MAX_REQUEST + TAG_BYTES) throw new IOException("Invalid frame length");
        byte[] ciphertext = new byte[length];
        input.readFully(ciphertext);
        return parse(incoming.apply(Cipher.DECRYPT_MODE, ciphertext));
    }

    void write(JSONObject message) throws IOException {
        if (outgoing == null) throw new IOException("Channel not established");
        byte[] bytes = message.toString().getBytes(UTF_8);
        if (bytes.length > MAX_REPLY) throw new IOException("Reply too large");
        byte[] ciphertext = outgoing.apply(Cipher.ENCRYPT_MODE, bytes);
        output.writeInt(ciphertext.length);
        output.write(ciphertext);
        output.flush();
    }

    /** The reader and writer run on separate threads with independent keys and implicit nonces. */
    private static final class Traffic {
        private final SecretKeySpec key;
        private long counter;

        Traffic(Mac kdf, String direction) {
            kdf.update(direction.getBytes(UTF_8));
            kdf.update((byte) 1); // HKDF block index.
            byte[] bytes = kdf.doFinal();
            key = new SecretKeySpec(bytes, "AES");
            Arrays.fill(bytes, (byte) 0);
        }

        byte[] apply(int mode, byte[] bytes) throws IOException {
            if (counter == Long.MAX_VALUE) throw new IOException("Channel exhausted");
            byte[] nonce = ByteBuffer.allocate(12).putInt(0).putLong(counter++).array();
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(mode, key, new GCMParameterSpec(TAG_BYTES * 8, nonce));
                return cipher.doFinal(bytes);
            } catch (GeneralSecurityException failure) {
                throw new IOException("Invalid secure frame", failure);
            }
        }
    }

    private static JSONObject parse(byte[] bytes) throws IOException, JSONException {
        String text = UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        int depth = 0;
        boolean quoted = false;
        boolean escaped = false;
        // Limit nesting before handing untrusted input to Android's recursive JSON parser.
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < ' ' && (quoted || c != '\r' && c != '\t')) throw new IOException("Invalid control character");
            if (escaped) escaped = false;
            else if (quoted && c == '\\') escaped = true;
            else if (c == '"') quoted = !quoted;
            else if (!quoted) {
                if (c == '{' || c == '[') depth++;
                if (c == '}' || c == ']') depth--;
                if (depth < 0 || depth > 8 || c == '/' || c == '\'' || c == '#' || c == '=' || c == ';')
                    throw new IOException("Invalid request");
            }
        }
        if (quoted || depth != 0) throw new IOException("Incomplete request");
        return PluginToolSpec.parseObject(text);
    }
}
