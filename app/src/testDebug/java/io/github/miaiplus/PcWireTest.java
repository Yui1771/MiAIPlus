package io.github.miaiplus;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONObject;
import org.junit.Test;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

public class PcWireTest {
    @Test public void bothPeersProveTheSameTwoNoncesAndEveryConnectionHasAFreshChallenge() throws Exception {
        byte[] key = PcWire.randomBytes();
        assertEquals(32, key.length);
        String clientNonce = "ae".repeat(32);
        var output = new ByteArrayOutputStream();
        // Respond only after seeing the wire challenge, using the Python client's exact UTF-8 transcript.
        var client = new InputStream() {
            String line;
            ByteArrayInputStream reply;

            @Override public int read() throws IOException {
                if (reply == null) {
                    try {
                        String nonce = new JSONObject(output.toString(UTF_8)).getString("nonce");
                        line = new JSONObject().put("nonce", clientNonce)
                            .put("proof", proof(key, "pc:" + nonce + ":" + clientNonce + ":33")) + "\n";
                        reply = bytes(line);
                    } catch (Exception failure) { throw new IOException(failure); }
                }
                return reply.read();
            }
        };
        new PcWire(client, output).authenticate(key, 33);
        String[] lines = output.toString(UTF_8).split("\n", -1);
        assertEquals(3, lines.length);
        assertEquals("", lines[2]);
        JSONObject challenge = new JSONObject(lines[0]);
        assertEquals(1, challenge.getInt("v"));
        assertEquals(33, challenge.getInt("sdk"));
        String nonce = challenge.getString("nonce");
        assertTrue(nonce.matches("[0-9a-f]{64}"));
        assertEquals(proof(key, "phone:" + nonce + ":" + clientNonce + ":33"), new JSONObject(lines[1]).getString("proof"));

        output.reset();
        assertThrows(IOException.class, () -> new PcWire(bytes(client.line), output).authenticate(key, 33));
        assertEquals(1, output.toString(UTF_8).lines().count());
        assertNotEquals(nonce, new JSONObject(output.toString(UTF_8)).getString("nonce"));
    }

    @Test public void handshakeRejectsOversizeOrMalformedRepliesBeforeSendingPhoneProof() {
        String tooLarge = " ".repeat(510) + "{}\n";
        for (String reply : new String[]{tooLarge, "{\"nonce\":\"invalid\",\"proof\":\"bad\"}\n"}) {
            var output = new ByteArrayOutputStream();
            var wire = new PcWire(bytes(reply), output);
            assertThrows(IOException.class, () -> wire.authenticate(PcWire.randomBytes(), 35));
            assertEquals(1, output.toString(UTF_8).lines().count());
        }
    }

    @Test public void utf8RequestsAreBoundedInBytesIncludingTheNewlineAndReadOneAtATime() throws Exception {
        String goal = "搜索 \"x\" \\ / # [] {}";
        String line = new JSONObject().put("goal", goal) + "\n";
        String padding = " ".repeat(64 * 1024 - line.getBytes(UTF_8).length);
        var wire = new PcWire(bytes(padding + line + "{\"op\":\"status\"}\n"), new ByteArrayOutputStream());
        assertEquals(goal, wire.read().getString("goal"));
        assertEquals("status", wire.read().getString("op"));
        assertThrows(EOFException.class, wire::read);
        assertThrows(IOException.class, () -> new PcWire(bytes(" " + padding + line), null).read());
    }

    @Test public void malformedFramesAndExcessiveNestingFailBeforeDispatch() {
        for (String line : new String[]{"{}", "{\"goal\":\"ab\n", "{\"x\":1\n", "{#comment}\n",
            "{\"key\"=1}\n", "{\"key\":1;\"ok\":true}\n", "{\"key\":\"\t\"}\n", "{}\u0000{}\n",
            "{\"x\":" + "[".repeat(8) + "]".repeat(8) + "}\n"}) {
            assertThrows(line, IOException.class, () -> new PcWire(bytes(line), null).read());
        }
        for (String line : new String[]{"{} {}\n", "{} garbage\n", "[]\n"})
            assertThrows(line, org.json.JSONException.class, () -> new PcWire(bytes(line), null).read());
        byte[] malformed = {'{', '"', 'x', '"', ':', '"', (byte) 0xc3, '"', '}', '\n'};
        assertThrows(IOException.class, () -> new PcWire(new ByteArrayInputStream(malformed), null).read());
    }

    @Test public void oversizeResponseNeverWritesAPartialFrame() throws Exception {
        var output = new ByteArrayOutputStream();
        var wire = new PcWire(bytes(""), output);
        JSONObject response = new JSONObject().put("image", "x".repeat(12 * 1024 * 1024));
        assertThrows(IOException.class, () -> wire.write(response));
        assertEquals(0, output.size());
    }

    private static ByteArrayInputStream bytes(String value) { return new ByteArrayInputStream(value.getBytes(UTF_8)); }

    private static String proof(byte[] key, String transcript) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(transcript.getBytes(UTF_8)));
    }
}
