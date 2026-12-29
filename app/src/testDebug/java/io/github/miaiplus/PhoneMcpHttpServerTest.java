package io.github.miaiplus;

import android.app.Application;
import android.content.Context;
import android.content.pm.ProviderInfo;
import io.github.miaiplus.NativeSessionReplanTest.ScreenShadow;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowContentResolver;
import static org.junit.Assert.*;

/** Real sockets, PcSession and provider queue. Every request uses a new TCP connection unless stated otherwise. */
@RunWith(RobolectricTestRunner.class)
@org.robolectric.annotation.Config(sdk = 35, application = Application.class,
    shadows = {ScreenShadow.class, PcSessionTest.Clock.class, PhoneMcpHttpServerTest.Windows.class})
public class PhoneMcpHttpServerTest {
    private static final String BUTTON = "Button [100,100][300,300] window=3 id=search enabled=true clickable text=搜索\n";
    private final ExecutorService client = Executors.newSingleThreadExecutor();
    private Context context;
    private PhoneMcpHttpServer server;
    private int requestId;

    record Reply(int code, String headers, String body) {
        JSONObject json() throws Exception { return new JSONObject(body); }
        String header(String name) {
            for (String line : headers.split("\r\n"))
                if (line.toLowerCase(Locale.ROOT).startsWith(name.toLowerCase(Locale.ROOT) + ":"))
                    return line.substring(name.length() + 1).trim();
            return null;
        }
    }

    private static final String TOKEN = PhoneMcpHttpServer.newToken();

    @Before public void setUp() throws Exception {
        context = RuntimeEnvironment.getApplication();
        Config.prefs(context).edit().clear().putBoolean("enabled", true).putString("planner", "native").commit();
        BridgeProvider provider = new BridgeProvider();
        ProviderInfo info = new ProviderInfo();
        info.authority = BridgeProvider.URI.getAuthority();
        provider.attachInfo(context, info);
        ShadowContentResolver.registerProviderInternal(info.authority, provider);
        ScreenService.instance = Robolectric.buildService(ScreenService.class).create().get();
        ScreenShadow.reset();
        ScreenShadow.current = new ScreenService.Frame("/9j/2Q==", BUTTON, 1000, 1000, "example.app", 500, 500, 0, "");
        PcSessionTest.Clock.prompt = new CountDownLatch(1);
        PcSessionTest.Clock.answer = new CountDownLatch(1);
        server = new PhoneMcpHttpServer(context, TOKEN, 0, () -> true);
        server.start();
    }

    @After public void tearDown() throws Exception {
        PcSessionTest.Clock.answer.countDown();
        server.close();
        client.shutdownNow();
        assertTrue(client.awaitTermination(5, TimeUnit.SECONDS));
        drainCleanup();
        ScreenService.instance = null;
        Config.prefs(context).edit().clear().commit();
    }

    @Test public void endpointPrefersWifiAndNeverUsesVpnOrCellular() {
        assertEquals(0, PhoneMcpHttpServer.networkRank("wlan0", false));
        assertEquals(1, PhoneMcpHttpServer.networkRank("eth0", false));
        assertEquals(PhoneMcpHttpServer.NOT_LOCAL, PhoneMcpHttpServer.networkRank("Meta", true));
        assertEquals(PhoneMcpHttpServer.NOT_LOCAL, PhoneMcpHttpServer.networkRank("tun0", false));
        assertEquals(PhoneMcpHttpServer.NOT_LOCAL, PhoneMcpHttpServer.networkRank("ccmni1", false));
        assertEquals(PhoneMcpHttpServer.NOT_LOCAL, PhoneMcpHttpServer.networkRank("rmnet_data0", false));
    }

    @Test public void requestsWithoutTheCurrentTokenOrFromAWebPageAreRejected() throws Exception {
        String body = rpc(1, "initialize", new JSONObject()).toString();
        Reply missing = send("POST", "/mcp", body);
        assertEquals(401, missing.code);
        assertEquals("Bearer", missing.header("WWW-Authenticate"));
        assertEquals(401, send("POST", "/mcp", body, "Authorization: Bearer " + TOKEN + "x").code);
        assertEquals(401, send("POST", "/mcp", body, "Authorization: " + TOKEN).code);
        assertEquals(403, send("POST", "/mcp", body, auth(), "Origin: http://192.168.1.20").code);
        assertEquals(404, send("POST", "/other", body, auth()).code);
        assertEquals(405, send("GET", "/mcp", "", auth()).code);
        assertEquals(200, send("POST", "/mcp", body, auth()).code);
        assertNotEquals(PhoneMcpHttpServer.newToken(), PhoneMcpHttpServer.newToken());
    }

    @Test public void reopeningKeepsThePortAndAnOccupiedPortStillStarts() throws Exception {
        int port = server.port();
        assertEquals(200, send("POST", "/mcp", rpc(1, "initialize", new JSONObject()).toString(), auth()).code);
        try (PhoneMcpHttpServer second = new PhoneMcpHttpServer(context, TOKEN, port, () -> true)) {
            second.start();
            assertNotEquals(port, second.port());
        }
        for (int i = 0; i < 20; i++) {
            server.close();
            server = new PhoneMcpHttpServer(context, TOKEN, port, () -> true);
            server.start();
            assertEquals(port, server.port());
        }
        assertEquals(200, send("POST", "/mcp", rpc(2, "initialize", new JSONObject()).toString(), auth()).code);
    }

    @Test public void protocolErrorsAreReportedWithoutStartingATask() throws Exception {
        Reply older = post(null, rpc(1, "initialize", new JSONObject().put("protocolVersion", "2025-06-18")));
        assertEquals("2025-06-18", older.json().getJSONObject("result").getString("protocolVersion"));
        Reply unknown = post(null, rpc(1, "initialize", new JSONObject().put("protocolVersion", "1999-01-01")));
        assertEquals("2025-11-25", unknown.json().getJSONObject("result").getString("protocolVersion"));
        String session = older.header("Mcp-Session-Id");
        assertEquals(400, post(null, rpc(2, "tools/list", null)).code);
        assertEquals(404, post("unknown", rpc(2, "tools/list", null)).code);
        assertEquals(400, send("POST", "/mcp", "[", auth(), "Mcp-Session-Id: " + session).code);
        assertEquals(400, send("POST", "/mcp", rpc(2, "ping", null).toString(), auth(), "Mcp-Session-Id: " + session,
            "MCP-Protocol-Version: 1999-01-01").code);
        assertEquals(411, send("POST", "/mcp", "", auth(), "Transfer-Encoding: chunked").code);
        assertEquals(0, post(session, rpc(2, "ping", null)).json().getJSONObject("result").length());
        assertEquals(-32601, post(session, rpc(3, "resources/list", null)).json().getJSONObject("error").getInt("code"));
        assertEquals(202, post(session, new JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized")).code);
        assertEquals("", server.taskId());
    }

    @Test public void aTaskSurvivesNewConnectionsAndBelongsToItsMcpSession() throws Exception {
        String owner = initialize(), other = initialize();
        JSONObject first = call(owner, "phone_start", start());
        assertEquals("initial", first.getString("status"));
        String task = server.taskId();
        assertFalse(task.isEmpty());
        assertEquals("observed", call(owner, "phone_observe", step(first)).getString("status"));
        assertEquals("session_lost", call(other, "phone_observe", step(first)).getString("error"));
        assertEquals("busy", call(other, "phone_start", start()).getString("error"));
        assertTrue(call(other, "phone_devices", new JSONObject()).getJSONArray("devices").getJSONObject(0)
            .getJSONObject("bridge").getBoolean("busy"));
        assertEquals(task, server.taskId());
        assertEquals("finished", call(owner, "phone_finish", step(first)).getString("status"));
        drainCleanup();

        // The same MCP session can run the next task, and ending it releases that task.
        JSONObject second = call(owner, "phone_start", start());
        assertEquals("initial", second.getString("status"));
        assertNotEquals(first.getString("session"), second.getString("session"));
        assertEquals(200, send("DELETE", "/mcp", "", auth(), "Mcp-Session-Id: " + owner).code);
        drainCleanup();
        assertFalse(NativeSession.hasActiveSession());
        assertEquals(404, post(owner, rpc(9, "tools/list", null)).code);
    }

    @Test public void anotherConnectionCanCancelAPendingConfirmation() throws Exception {
        String session = initialize();
        JSONObject first = call(session, "phone_start", start());
        Future<JSONObject> tap = client.submit(() -> call(session, "phone_action", sensitiveTap(first)));
        assertTrue(PcSessionTest.Clock.prompt.await(5, TimeUnit.SECONDS));
        assertEquals("busy", call(session, "phone_observe", step(first)).getString("error"));
        assertEquals("cancellation_requested", call(session, "phone_cancel", step(first)).getString("status"));
        assertCancelled(tap);
    }

    @Test public void aCancelledNotificationOnlyStopsTheMatchingRequest() throws Exception {
        String session = initialize();
        JSONObject first = call(session, "phone_start", start());
        JSONObject action = rpc(77, "tools/call", new JSONObject().put("name", "phone_action").put("arguments", sensitiveTap(first)));
        Future<JSONObject> tap = client.submit(() ->
            post(session, action).json().getJSONObject("result").getJSONObject("structuredContent"));
        assertTrue(PcSessionTest.Clock.prompt.await(5, TimeUnit.SECONDS));
        cancelNotification(session, 76);
        assertFalse(server.taskId().isEmpty());
        cancelNotification(session, 77);
        assertCancelled(tap);
    }

    @Test public void idleSessionsAreRetiredWhileTheRunningTaskIsKept() throws Exception {
        String owner = initialize();
        JSONObject first = call(owner, "phone_start", start());
        String idle = initialize();
        for (int i = 0; i < 7; i++) initialize();
        assertEquals(404, post(idle, rpc(1, "tools/list", null)).code);
        assertEquals("observed", call(owner, "phone_observe", step(first)).getString("status"));
    }

    @Test public void publishedSchemasMatchWhatThePhoneAccepts() throws Exception {
        JSONArray tools = post(initialize(), rpc(1, "tools/list", null)).json().getJSONObject("result").getJSONArray("tools");
        Set<String> names = new HashSet<>();
        for (int i = 0; i < tools.length(); i++) {
            JSONObject tool = tools.getJSONObject(i), schema = tool.getJSONObject("inputSchema");
            names.add(tool.getString("name"));
            assertFalse(schema.getBoolean("additionalProperties"));
            JSONObject properties = schema.getJSONObject("properties");
            JSONArray required = schema.getJSONArray("required");
            for (int k = 0; k < required.length(); k++) assertTrue(properties.has(required.getString(k)));
            if (!tool.getString("name").equals("phone_action")) continue;
            JSONArray actions = properties.getJSONObject("action").getJSONArray("enum");
            assertEquals(9, actions.length());
            for (int k = 0; k < actions.length(); k++) {
                String action = actions.getString(k);
                JSONObject request = new JSONObject().put("id", "1").put("op", "action").put("session", "s")
                    .put("observation_id", 1).put("action", action).put("mode", "auto").put("coordinate_space", "normalized")
                    .put("wait_for", new JSONObject().put("package", "a").put("timeout_ms", 0))
                    .put("intent", "").put("message", "").put("risk_level", "normal").put("requires_confirmation", false);
                switch (action) {
                    case "tap", "double_tap", "long_press" -> request.put("selector", new JSONObject().put("resource_id", "a"));
                    case "swipe" -> request.put("start", new JSONArray("[1,1]")).put("end", new JSONArray("[2,2]"));
                    case "type" -> request.put("text", "a");
                    case "launch" -> request.put("app", "a");
                    case "wait" -> request.put("duration_ms", 100);
                    default -> { }
                }
                PcRequest.validate(request);
                for (var keys = request.keys(); keys.hasNext();) {
                    String key = keys.next();
                    assertTrue(key, key.equals("id") || key.equals("op") || properties.has(key));
                }
            }
        }
        assertEquals(Set.of("phone_devices", "phone_start", "phone_observe", "phone_action", "phone_finish", "phone_cancel"), names);
    }

    @Test @org.robolectric.annotation.Config(sdk = 33)
    public void android13CannotStartWithoutTheAdbSecureWindowCheck() throws Exception {
        String session = initialize();
        assertEquals("unsupported", call(session, "phone_start", start()).getString("error"));
        assertEquals("", server.taskId());
    }

    @Test public void closingTheServerEndsTheTaskAndStopsListening() throws Exception {
        call(initialize(), "phone_start", start());
        int port = server.port();
        server.close();
        drainCleanup();
        assertFalse(NativeSession.hasActiveSession());
        // The kernel may still finish a handshake until the accept thread unwinds, but nothing is answered.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (connectsWithoutAnswer(port)) {
            assertTrue("port still open", System.nanoTime() < deadline);
            Thread.sleep(5);
        }
    }

    private boolean connectsWithoutAnswer(int port) {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(1000);
            try {
                socket.getOutputStream().write(("DELETE /mcp HTTP/1.1\r\n" + auth() + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                assertEquals(-1, socket.getInputStream().read());
            } catch (java.io.IOException reset) { }
            return true;
        } catch (java.io.IOException refused) { return false; }
    }

    private void assertCancelled(Future<JSONObject> tap) throws Exception {
        PcSessionTest.Clock.answer.countDown();
        assertEquals("stopped", tap.get(5, TimeUnit.SECONDS).getString("error"));
        drainCleanup();
        assertEquals(0, ScreenShadow.attempts);
        assertFalse(NativeSession.hasActiveSession());
    }

    private void cancelNotification(String session, int request) throws Exception {
        assertEquals(202, post(session, new JSONObject().put("jsonrpc", "2.0").put("method", "notifications/cancelled")
            .put("params", new JSONObject().put("requestId", request))).code);
    }

    private String initialize() throws Exception {
        String session = post(null, rpc(0, "initialize", new JSONObject().put("protocolVersion", "2025-11-25")))
            .header("Mcp-Session-Id");
        assertNotNull(session);
        return session;
    }

    private JSONObject call(String session, String tool, JSONObject arguments) throws Exception {
        JSONObject result = post(session, rpc(++requestId, "tools/call",
            new JSONObject().put("name", tool).put("arguments", arguments))).json().getJSONObject("result");
        JSONObject value = result.getJSONObject("structuredContent");
        assertEquals(value.has("error"), result.getBoolean("isError"));
        return value;
    }

    private String auth() { return "Authorization: Bearer " + TOKEN; }

    private Reply post(String session, JSONObject rpc) throws Exception {
        return session == null ? send("POST", "/mcp", rpc.toString(), auth())
            : send("POST", "/mcp", rpc.toString(), auth(), "Mcp-Session-Id: " + session);
    }

    /** HttpURLConnection silently drops Origin, so requests are written directly. */
    private Reply send(String method, String path, String body, String... headers) throws Exception {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        List<String> lines = new ArrayList<>(List.of(method + " " + path + " HTTP/1.1", "Host: phone", "Connection: close",
            "Content-Length: " + payload.length));
        lines.addAll(List.of(headers));
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write((String.join("\r\n", lines) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().write(payload);
            socket.getOutputStream().flush();
            String text = readAll(socket.getInputStream());
            int split = text.indexOf("\r\n\r\n");
            return new Reply(Integer.parseInt(text.split(" ", 3)[1]), text.substring(0, split), text.substring(split + 4));
        }
    }

    private static String readAll(InputStream input) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int count; (count = input.read(buffer)) >= 0;) bytes.write(buffer, 0, count);
        return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
    }

    private static JSONObject rpc(int id, String method, JSONObject params) throws Exception {
        JSONObject request = new JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method);
        return params == null ? request : request.put("params", params);
    }

    private static JSONObject start() throws Exception {
        return new JSONObject().put("goal", "验证搜索入口").put("display", "foreground").put("mode", "tree");
    }

    private static JSONObject step(JSONObject result) throws Exception {
        return new JSONObject().put("session", result.getString("session"));
    }

    private static JSONObject sensitiveTap(JSONObject result) throws Exception {
        return step(result).put("observation_id", result.getInt("observation_id")).put("action", "tap")
            .put("target", result.getJSONArray("nodes").getJSONObject(0).getString("target"))
            .put("requires_confirmation", true).put("message", "查看操作结果");
    }

    private static void drainCleanup() throws Exception {
        var field = NativeSession.class.getDeclaredField("CLEANUP");
        field.setAccessible(true);
        ((ExecutorService) field.get(null)).submit(() -> { }).get(5, TimeUnit.SECONDS);
    }

    /** Window protection has its own test. This one has no real windows to inspect. */
    @Implements(value = PcWindowGuard.class, isInAndroidSdk = false)
    public static class Windows {
        @Implementation protected static void check(ScreenService.Frame frame, RunState run) { }
    }
}
