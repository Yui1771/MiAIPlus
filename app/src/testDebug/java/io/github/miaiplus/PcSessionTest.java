package io.github.miaiplus;

import android.app.Application;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.os.Bundle;
import io.github.miaiplus.NativeSessionReplanTest.ScreenShadow;
import java.io.File;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowContentResolver;
import org.robolectric.shadows.ShadowSystemClock;
import static org.junit.Assert.*;

/** Real PcSession, provider queue, NativeSession and guards. Only the display backends and clock are simulated. */
@RunWith(RobolectricTestRunner.class)
@org.robolectric.annotation.Config(sdk = 33, application = Application.class,
    shadows = {ScreenShadow.class, PcSessionTest.Clock.class, PcSessionTest.Display.class})
public class PcSessionTest {
    private static final String BUTTON = "Button [100,100][300,300] window=3 id=search enabled=true clickable text=搜索\n";
    private static final String MOVED = BUTTON.replace("[100,100][300,300]", "[500,100][700,300]");
    private final ExecutorService client = Executors.newSingleThreadExecutor();
    private final AtomicBoolean authorized = new AtomicBoolean(true);
    private final BridgeProvider provider = new BridgeProvider();
    private Context context;
    private PcSession pc;
    private int requestId;

    @Before public void setUp() {
        context = RuntimeEnvironment.getApplication();
        Config.prefs(context).edit().clear().putBoolean("enabled", true).putString("planner", "native").commit();
        ProviderInfo info = new ProviderInfo();
        info.authority = BridgeProvider.URI.getAuthority();
        provider.attachInfo(context, info);
        ShadowContentResolver.registerProviderInternal(info.authority, provider);
        ScreenService.instance = Robolectric.buildService(ScreenService.class).create().get();
        ScreenShadow.reset();
        ScreenShadow.current = frame(BUTTON);
        Clock.prompt = new CountDownLatch(1);
        Clock.answer = new CountDownLatch(1);
        Display.blank = false;
        pc = new PcSession(context, authorized::get);
    }

    @After public void tearDown() throws Exception {
        Clock.answer.countDown();
        pc.close();
        client.shutdownNow();
        assertTrue(client.awaitTermination(5, TimeUnit.SECONDS));
        drainCleanup();
        ScreenService.instance = null;
        Config.prefs(context).edit().clear().commit();
    }

    @Test public void statusAndActionsUseOneProviderTaskWithoutHostOrExternalModel() throws Exception {
        Config.prefs(context).edit().putString("planner", "external").putBoolean("backgroundDisplay", true).commit();
        JSONObject status = send(new JSONObject().put("op", "status"));
        assertTrue(status.getBoolean("enabled"));
        assertTrue(status.getBoolean("accessibility"));
        assertFalse(status.getBoolean("busy"));
        JSONObject initial = send(start().put("include_apps", true));
        assertEquals("initial", initial.getString("status"));
        assertEquals(1, initial.getInt("observation_id"));
        assertEquals("foreground", initial.getString("display"));
        assertTrue(initial.getString("available_apps").contains("example.app"));
        String task = pc.taskId();
        assertFalse(task.isEmpty());
        assertTrue(send(new JSONObject().put("op", "status")).getBoolean("busy"));
        assertEquals(initial.getString("session"), provider.call("screen_state", task, null).getString("native_session"));

        JSONObject response = request(pc, step("observe", initial).put("mode", "image"));
        assertEquals(ScreenShadow.current.image(), response.getString("image"));
        JSONObject next = response.getJSONObject("result");
        assertEquals("observed", next.getString("status"));
        assertFalse(next.has("nodes"));
        assertEquals(0, next.getInt("steps"));
        JSONObject tapped = send(tap(next).put("selector", new JSONObject().put("resource_id", "search"))
            .put("wait_for", new JSONObject().put("package", "example.app").put("text", "搜索")));
        assertEquals("executed", tapped.getString("status"));
        assertTrue(tapped.getBoolean("wait_matched"));
        assertArrayEquals(new double[]{200, 200}, ScreenShadow.lastPoint, 0.001);
        assertEquals(1, tapped.getInt("steps"));
        assertEquals(task, pc.taskId());
        assertEquals("finished", send(step("finish", tapped)).getString("status"));
        assertTrue(provider.call("screen_state", task, null).getBoolean("completed"));
        assertEquals("", provider.call("screen_state", task, null).getString("result"));
        assertEquals(0, BridgeProvider.bridgeSnapshot().getInt("jobs"));
        assertFalse(NativeSession.hasActiveSession());
    }

    @Test public void ambiguousSelectorRefreshesCandidatesAndAChangedPageNeverExecutesTheOldTap() throws Exception {
        ScreenShadow.current = frame(BUTTON + MOVED);
        JSONObject first = send(start());
        assertFalse(first.has("available_apps"));
        JSONObject ambiguous = send(tap(first).put("selector", new JSONObject().put("text", "搜索")));
        assertEquals("selector_ambiguous", ambiguous.getString("status"));
        assertEquals(2, ambiguous.getJSONArray("candidates").length());
        assertEquals(target(ambiguous), ambiguous.getJSONArray("candidates").getJSONObject(0).getString("target"));
        assertNotEquals(target(first), target(ambiguous));
        assertEquals(0, ambiguous.getInt("steps"));
        assertEquals("stale_observation", request(pc, tap(first).put("target", target(first))).getString("error"));
        JSONObject invalid = send(tap(ambiguous).put("target", target(first)));
        assertEquals("validation_error", invalid.getString("status"));
        ScreenShadow.current = frame(MOVED);
        JSONObject skipped = send(tap(invalid).put("target", target(invalid)));
        assertEquals("skipped", skipped.getString("status"));
        assertEquals(0, ScreenShadow.attempts);
        assertEquals("executed", send(tap(skipped).put("target", target(skipped))).getString("status"));
        assertEquals(1, ScreenShadow.executions);
        assertArrayEquals(new double[]{600, 200}, ScreenShadow.lastPoint, 0.001);
    }

    @Test public void aDifferentConnectionAndOrdinaryBinderCallsCannotTakeOverOrCancelTheSession() throws Exception {
        JSONObject first = send(start());
        String task = pc.taskId();
        try (PcSession other = new PcSession(context, () -> true)) {
            assertEquals("session_lost", request(other, step("cancel", first)).getString("error"));
            assertFalse(BridgeProvider.cancelLocal(other, task));
            assertEquals("busy", request(other, start()).getString("error"));
        }
        Bundle request = new Bundle();
        request.putString("query", "MIAIPLUS:" + step("observe", first).put("origin_tool", PhoneUseRouting.FOREGROUND_TOOL));
        assertTrue(provider.call("start", null, request).containsKey("error"));
        assertFalse(provider.call("model_finished", task, null).getBoolean("accepted"));
        assertFalse(provider.call("model_exhausted", task, null).getBoolean("accepted"));
        assertFalse(BridgeProvider.cancelLocal(pc, "previous-task"));
        assertEquals("observed", send(step("observe", first)).getString("status"));
        assertEquals("cancelled", send(step("cancel", first)).getString("status"));
        drainCleanup();
        assertFalse(provider.call("screen_busy", null, null).getBoolean("screenBusy"));
    }

    @Test public void staleCancelCannotStopAReplacementSessionEvenFromTheSameUid() throws Exception {
        JSONObject old = send(start());
        BridgeProvider.cancelActive();
        drainCleanup();
        try (PcSession other = new PcSession(context, () -> true)) {
            JSONObject current = request(other, start()).getJSONObject("result");
            assertEquals("session_lost", request(pc, step("cancel", old)).getString("error"));
            pc.close();
            assertEquals("observed", request(other, step("observe", current)).getJSONObject("result").getString("status"));
        }
    }

    @Test public void lateSettingsStopDoesNotCancelTheNewPcTask() throws Exception {
        SettingsState settings = new SettingsState(RuntimeEnvironment.getApplication());
        JSONObject first = send(start());
        settings.stopTest("previous-settings-job");
        assertEquals("observed", send(step("observe", first)).getString("status"));
    }

    @Test public void invalidWaitDisabledPluginAndExpiredGrantNeverDispatchTheGesture() throws Exception {
        JSONObject first = send(start());
        JSONObject tap = tap(first).put("target", target(first));
        tap.put("wait_for", new JSONObject().put("timeout_ms", 1));
        assertEquals("invalid_request", request(pc, tap).getString("error"));
        tap.remove("wait_for");
        PluginSettings.setEnabled(context, PluginSettings.FOREGROUND_ID, false);
        assertFalse(request(pc, tap).getBoolean("ok"));
        drainCleanup();
        PluginSettings.setEnabled(context, PluginSettings.FOREGROUND_ID, true);
        pc = new PcSession(context, authorized::get);
        JSONObject next = send(start());
        authorized.set(false);
        assertFalse(request(pc, tap(next).put("target", target(next))).getBoolean("ok"));
        assertFalse(NativeSession.hasActiveSession());
        assertEquals(0, ScreenShadow.attempts);
    }

    @Test public void sensitiveGestureRequiresTheCurrentOnDeviceConfirmationEvenWithPermissiveHostSettings() throws Exception {
        Config.prefs(context).edit().putString(Config.PHONE_USE_PERMISSION_MODE_KEY, Config.PHONE_USE_PERMISSION_YOLO).commit();
        var response = requestSensitiveTap();
        approveCurrentAction();
        Clock.answer.countDown();
        assertEquals("executed", response.get(5, TimeUnit.SECONDS).getJSONObject("result").getString("status"));
        assertTrue(ScreenShadow.lastApproved);
        assertEquals(1, ScreenShadow.executions);
    }

    @Test public void expiredGrantAfterApprovalStillPreventsDispatch() throws Exception {
        var response = requestSensitiveTap();
        approveCurrentAction();
        authorized.set(false);
        Clock.answer.countDown();
        assertFalse(response.get(5, TimeUnit.SECONDS).getBoolean("ok"));
        assertEquals(0, ScreenShadow.attempts);
        assertFalse(NativeSession.hasActiveSession());
    }

    @Test public void disablingThePluginDuringApprovalPreventsDispatch() throws Exception {
        var response = requestSensitiveTap();
        approveCurrentAction();
        PluginSettings.setEnabled(context, PluginSettings.FOREGROUND_ID, false);
        Clock.answer.countDown();
        assertFalse(response.get(5, TimeUnit.SECONDS).getBoolean("ok"));
        assertEquals(0, ScreenShadow.attempts);
        assertFalse(NativeSession.hasActiveSession());
    }

    @Test public void displayPreferenceOnlyAppliesWhenStartingWithoutAnExplicitDisplay() throws Exception {
        assertEquals("foreground", PcSession.defaultDisplay(context));
        PcSession.setDefaultDisplay(context, true);
        assertEquals("background", send(new JSONObject().put("op", "status")).getString("default_display"));
        JSONObject first = send(start());
        assertEquals("foreground", first.getString("display"));
        send(step("finish", first));
        drainCleanup();
        pc = new PcSession(context, authorized::get);
        Display.open = true;
        JSONObject automatic = start();
        automatic.remove("display");
        JSONObject second = send(automatic);
        assertEquals("background", second.getString("display"));
        PcSession.setDefaultDisplay(context, false);
        assertEquals("background", send(step("observe", second)).getString("display"));
    }

    @Test public void lockingTheDeviceAfterStartingAVirtualSessionStopsFurtherObservation() throws Exception {
        Display.open = true;
        Display.closed = false;
        JSONObject first = send(start().put("display", "background"));
        var keyguard = org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.KeyguardManager.class));
        keyguard.setKeyguardLocked(true);
        try {
            JSONObject failure = request(pc, step("observe", first));
            assertFalse(failure.getBoolean("ok"));
            assertTrue(failure.getString("message").contains("解锁"));
            drainCleanup();
            assertTrue(Display.closed);
            assertFalse(NativeSession.hasActiveSession());
        } finally { keyguard.setKeyguardLocked(false); }
    }

    @Test public void closingTheChannelDuringConfirmationWithdrawsThePromptWithoutActing() throws Exception {
        var response = requestSensitiveTap();
        String task = pc.taskId();
        pc.close();
        Clock.answer.countDown();
        assertFalse(response.get(5, TimeUnit.SECONDS).getBoolean("ok"));
        drainCleanup();
        assertFalse(provider.call("screen_state", task, null).containsKey("action_confirmation"));
        assertFalse(NativeSession.hasActiveSession());
        assertEquals(0, ScreenShadow.attempts);
    }

    @Test public void aLostVirtualDisplayEndsItsTaskWithoutReadingThePhysicalScreen() throws Exception {
        ScreenShadow.captureFailure = new IllegalStateException("unexpected physical capture");
        Display.open = true;
        Display.closed = false;
        JSONObject first = send(start().put("display", "background"));
        assertEquals("background", first.getString("display"));
        assertEquals(9, first.getInt("display_id"));
        Display.open = false;
        JSONObject failed = request(pc, step("observe", first));
        assertFalse(failed.getBoolean("ok"));
        assertTrue(failed.getString("message").contains(BackgroundDisplay.ERROR_BACKEND_DIED));
        assertTrue(Display.closed);
        assertFalse(NativeSession.hasActiveSession());
    }

    @Test public void noPixelsOrTouchesAreExposedForAnEmptyVirtualDisplay() throws Exception {
        Display.blank = true;
        Display.open = true;
        JSONObject response = request(pc, start().put("display", "background").put("mode", "both"));
        assertFalse(response.has("image"));
        JSONObject first = response.getJSONObject("result");
        assertTrue(first.getBoolean("launch_only"));
        assertEquals(0, first.getJSONArray("nodes").length());
        assertEquals("invalid_request", request(pc, tap(first).put("element", new org.json.JSONArray("[10,10]")))
            .getString("error"));
        assertEquals(0, send(step("observe", first)).getInt("steps"));
        assertEquals(0, ScreenShadow.attempts);
    }

    @Test public void aNewPasswordWindowBlocksNavigationAndWithholdsTheEntireObservation() throws Exception {
        JSONObject first = send(start());
        ScreenShadow.current = frame("EditText [0,0][100,10] window=4 enabled=true editable focused [password redacted]\n");
        JSONObject response = request(pc, step("action", first).put("action", "back")
            .put("observation_id", first.getInt("observation_id")));
        assertFalse(response.getBoolean("ok"));
        assertFalse(response.has("result"));
        assertFalse(response.has("image"));
        assertEquals(0, ScreenShadow.attempts);
    }

    private Future<JSONObject> requestSensitiveTap() throws Exception {
        JSONObject first = send(start());
        JSONObject action = tap(first).put("id", "confirm").put("target", target(first)).put("requires_confirmation", true)
            .put("intent", "打开首页").put("message", "查看操作结果");
        var response = client.submit(() -> pc.request(action));
        assertTrue(Clock.prompt.await(5, TimeUnit.SECONDS));
        String prompt = provider.call("screen_state", pc.taskId(), null).getString("confirmation_message");
        assertTrue(prompt, prompt.contains("点击") && prompt.contains("搜索") && prompt.contains("example.app"));
        assertTrue(prompt, prompt.contains("查看操作结果") && !prompt.contains("打开首页"));
        assertEquals(0, ScreenShadow.attempts);
        return response;
    }

    private void approveCurrentAction() {
        String task = pc.taskId();
        String token = provider.call("screen_state", task, null).getString("action_confirmation");
        assertNotNull(token);
        Bundle grant = new Bundle();
        grant.putString("token", token);
        grant.putBoolean("allow", true);
        assertFalse(provider.call("action_confirmation", "expired-task", grant).getBoolean("accepted"));
        assertTrue(provider.call("action_confirmation", task, grant).getBoolean("accepted"));
    }

    private JSONObject request(PcSession channel, JSONObject input) throws Exception {
        String id = "request-" + ++requestId;
        input.put("id", id);
        JSONObject response = client.submit(() -> channel.request(input)).get(5, TimeUnit.SECONDS);
        assertEquals(id, response.getString("id"));
        return response;
    }

    private JSONObject send(JSONObject input) throws Exception {
        JSONObject response = request(pc, input);
        assertTrue(response.toString(), response.getBoolean("ok"));
        if ("tree".equals(input.optString("mode"))) assertFalse(response.has("image"));
        return response.getJSONObject("result");
    }

    private static JSONObject start() throws Exception {
        return new JSONObject().put("op", "start").put("goal", "验证搜索入口").put("display", "foreground").put("mode", "tree");
    }

    private static JSONObject step(String op, JSONObject result) throws Exception {
        return new JSONObject().put("op", op).put("session", result.getString("session"));
    }

    private static JSONObject tap(JSONObject result) throws Exception {
        return step("action", result).put("observation_id", result.getInt("observation_id")).put("action", "tap");
    }

    private static String target(JSONObject result) throws Exception {
        return result.getJSONArray("nodes").getJSONObject(0).getString("target");
    }

    private static ScreenService.Frame frame(String tree) {
        return new ScreenService.Frame("/9j/2Q==", tree, 1000, 1000, "example.app", 500, 500, 0, "");
    }

    private static void drainCleanup() throws Exception {
        var field = NativeSession.class.getDeclaredField("CLEANUP");
        field.setAccessible(true);
        ((ExecutorService) field.get(null)).submit(() -> { }).get(5, TimeUnit.SECONDS);
    }

    /** Pause the worker at the real confirmation loop so tests can inspect or cancel the request deterministically. */
    @Implements(value = RunState.class, isInAndroidSdk = false)
    public static class Clock {
        static CountDownLatch prompt, answer;
        @RealObject private RunState run;
        @Implementation protected void pause(long millis) throws InterruptedException {
            run.check();
            if (millis == 100) {
                prompt.countDown();
                if (!answer.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("missing test confirmation");
            }
            ShadowSystemClock.advanceBy(Duration.ofMillis(millis));
            run.check();
        }
    }

    @Implements(value = BackgroundDisplay.class, isInAndroidSdk = false)
    public static class Display {
        static boolean open, closed, blank;
        @Implementation protected void __constructor__(Process helper, File directory) { }
        @Implementation protected static BackgroundDisplay open(Context context, RunState run, Config config) throws Exception {
            var constructor = BackgroundDisplay.class.getDeclaredConstructor(Process.class, File.class);
            constructor.setAccessible(true);
            return constructor.newInstance(null, null);
        }
        @Implementation protected boolean isOpen() { return open; }
        @Implementation protected ScreenService.Frame observe(RunState run) {
            if (blank) return ScreenService.Frame.background("/9j/2Q==", "", 1000, 1000, 500, 500, "", 9, "one");
            return ScreenService.Frame.background("/9j/2Q==", BUTTON, 1000, 1000, 500, 500, "app/.Main", 9, "one");
        }
        @Implementation protected void close() { closed = true; }
    }
}
