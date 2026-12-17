package io.github.miaiplus;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONException;
import org.json.JSONObject;

/** Newline-framed, bounded UTF-8 messages on one ADB stream. Both peers prove the current grant. */
final class PcWire {
    private static final int MAX_REQUEST = 64 * 1024;
    private static final int MAX_REPLY = 12 * 1024 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final InputStream input;
    private final OutputStream output;

    PcWire(InputStream input, OutputStream output) {
        this.input = new BufferedInputStream(input);
        this.output = output;
    }

    static byte[] randomBytes() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    static String hex(byte[] value) {
        char[] alphabet = "0123456789abcdef".toCharArray();
        StringBuilder result = new StringBuilder(value.length * 2);
        for (byte b : value) result.append(alphabet[(b & 0xff) >>> 4]).append(alphabet[b & 15]);
        return result.toString();
    }

    void authenticate(byte[] key, int sdk) throws IOException, JSONException, GeneralSecurityException {
        String nonce = hex(randomBytes());
        write(new JSONObject().put("v", 1).put("nonce", nonce).put("sdk", sdk));
        JSONObject client = read(512);
        String other = client.getString("nonce");
        String proof = client.getString("proof");
        if (!other.matches("[0-9a-f]{64}") || !proof.matches("[0-9a-f]{64}")) throw new IOException("Invalid proof");
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        String challenge = ":" + nonce + ":" + other + ":" + sdk;
        String expected = hex(mac.doFinal(("pc" + challenge).getBytes(StandardCharsets.UTF_8)));
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), proof.getBytes(StandardCharsets.US_ASCII)))
            throw new IOException("Authentication failed");
        write(new JSONObject().put("proof", hex(mac.doFinal(("phone" + challenge).getBytes(StandardCharsets.UTF_8)))));
    }

    JSONObject read() throws IOException, JSONException { return read(MAX_REQUEST); }

    private JSONObject read(int limit) throws IOException, JSONException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int depth = 0;
        boolean quoted = false;
        boolean escaped = false;
        while (line.size() < limit) {
            int b = input.read();
            if (b < 0) throw new EOFException();
            if (b == '\n') {
                if (quoted || depth != 0) throw new IOException("Incomplete request");
                String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(line.toByteArray())).toString();
                return PluginToolSpec.parseObject(text);
            }
            // Limit nesting before handing untrusted input to Android's recursive JSON parser.
            if (b < ' ' && (quoted || b != '\r' && b != '\t')) throw new IOException("Invalid control character");
            if (escaped) escaped = false;
            else if (quoted && b == '\\') escaped = true;
            else if (b == '"') quoted = !quoted;
            else if (!quoted) {
                if (b == '{' || b == '[') depth++;
                if (b == '}' || b == ']') depth--;
                if (depth < 0 || depth > 8 || b == '/' || b == '\'' || b == '#' || b == '=' || b == ';')
                    throw new IOException("Invalid request");
            }
            line.write(b);
        }
        throw new IOException("Request too large");
    }

    void write(JSONObject message) throws IOException {
        byte[] bytes = message.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length >= MAX_REPLY) throw new IOException("Reply too large");
        output.write(bytes);
        output.write('\n');
        output.flush();
    }
}
