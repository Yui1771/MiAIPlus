package io.github.miaiplus;

import static android.accessibilityservice.AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT;
import static android.accessibilityservice.AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW;
import static android.accessibilityservice.AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW;
import static org.junit.Assert.*;

import android.accessibilityservice.AccessibilityService;
import android.app.Application;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowAccessibilityService;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class,
    shadows = {PcWindowGuardTest.WindowService.class, NativeSessionReplanTest.RunShadow.class})
public class PcWindowGuardTest {
    private WindowService windows;
    private RunState run;

    @Before public void setUp() {
        ScreenService.instance = Robolectric.buildService(ScreenService.class).create().get();
        windows = (WindowService) Shadows.shadowOf(ScreenService.instance);
        windows.setWindows(List.of(app(0, 10, true)));
        run = new RunState("probe", 1);
    }

    @After public void tearDown() { ScreenService.instance = null; }

    @Test public void everyApplicationOnTheRequestedDisplayIsCheckedWithoutBorrowingTheMainScreen() throws Exception {
        windows.setWindowsOnDisplay(7, List.of(app(7, 70, true), app(7, 71, false)));
        PcWindowGuard.check(frame(7, 70), run);
        assertThrows(ScreenService.WindowUnavailable.class, () -> PcWindowGuard.check(frame(8, 80), run));
        assertEquals(List.of(70, 71), windows.probes);
    }

    @Test public void changedFocusAndDisappearingWindowInvalidateTheObservation() {
        windows.setWindows(List.of(app(0, 10, false), app(0, 11, true)));
        assertThrows(ScreenService.WindowUnavailable.class, () -> PcWindowGuard.check(frame(0, 10), run));
        assertTrue(windows.probes.isEmpty());
        windows.setWindows(List.of(app(0, 11, true)));
        windows.results.add(ERROR_TAKE_SCREENSHOT_INVALID_WINDOW);
        assertThrows(ScreenService.WindowUnavailable.class, () -> PcWindowGuard.check(frame(0, 11), run));
        assertEquals(List.of(11), windows.probes);
    }

    @Test public void secureWindowInSplitScreenStopsTheWholeObservation() {
        windows.setWindows(List.of(app(0, 10, true), app(0, 11, false)));
        windows.results.addAll(List.of(0, ERROR_TAKE_SCREENSHOT_SECURE_WINDOW));
        var failure = assertThrows(IllegalStateException.class, () -> PcWindowGuard.check(frame(0, 10), run));
        assertFalse(failure instanceof ScreenService.WindowUnavailable);
        assertTrue(failure.getMessage().contains("安全窗口"));
        assertEquals(List.of(10, 11), windows.probes);
    }

    @Test public void passwordAndVerificationFieldsStopBeforeAnyProbe() {
        for (String field : List.of("enabled=true editable focused [password redacted]",
                "id=app:id/verification_code enabled=true editable",
                "id=app:id/verification_code enabled=true editable focused", "enabled=true editable text=验证码")) {
            String tree = "EditText [0,0][100,40] window=10 " + field + "\n";
            var frame = ScreenService.Frame.physical("jpeg", tree, 100, 100, "app");
            var failure = assertThrows(IllegalStateException.class, () -> PcWindowGuard.check(frame, run));
            assertFalse(failure instanceof ScreenService.WindowUnavailable);
        }
        assertTrue(windows.probes.isEmpty());
    }

    @Test public void staticArticleTextAndDescriptionsCannotSupplySensitiveFieldFlags() throws Exception {
        String tree = "TextView [0,0][100,30] window=10 enabled=true text=验证码输入框的 editable 属性\n"
            + "TextView [0,30][100,60] window=10 enabled=true text=示例标记 [password redacted]\n"
            + "TextView [0,60][100,90] window=10 enabled=true description=示例标记 [password redacted]\n";
        PcWindowGuard.check(ScreenService.Frame.physical("jpeg", tree, 100, 100, "app"), run);
        assertEquals(List.of(10), windows.probes);
    }

    @Test public void aRateLimitedProbeCanRecoverAfterOneCaptureInterval() throws Exception {
        windows.results.add(ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT);
        long start = SystemClock.elapsedRealtime();
        PcWindowGuard.check(frame(0, 10), run);
        assertEquals(ScreenService.CAPTURE_INTERVAL_MS, SystemClock.elapsedRealtime() - start);
        assertEquals(List.of(10, 10), windows.probes);
    }

    @Test public void persistentRateLimitingStopsAfterTheSecondProbe() {
        windows.results.add(ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT);
        windows.results.add(ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT);
        var failure = assertThrows(IllegalStateException.class, () -> PcWindowGuard.check(frame(0, 10), run));
        assertFalse(failure instanceof ScreenService.WindowUnavailable);
        assertEquals(List.of(10, 10), windows.probes);
    }

    @Test public void aCancelledRunDoesNotStartAProbe() {
        run.cancel();
        assertThrows(CancellationException.class, () -> PcWindowGuard.check(frame(0, 10), run));
        assertTrue(windows.probes.isEmpty());
    }

    @Test public void cancellationDuringRateLimitDelayPreventsASecondProbe() {
        windows.results.add(ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT);
        run.deadline = SystemClock.elapsedRealtime() + 100;
        assertThrows(CancellationException.class, () -> PcWindowGuard.check(frame(0, 10), run));
        assertEquals(List.of(10), windows.probes);
    }

    private static ScreenService.Frame frame(int display, int root) {
        String tree = "View [0,0][100,100] window=" + root + " enabled=true\n";
        return new ScreenService.Frame("jpeg", tree, 100, 100, "app", 100, 100, display,
            display == 0 ? "" : "one", List.of(new ScreenService.NodeInfo(-1, root, null)));
    }

    private static AccessibilityWindowInfo app(int display, int id, boolean focused) {
        var window = AccessibilityWindowInfo.obtain();
        var shadow = Shadows.shadowOf(window);
        shadow.setDisplayId(display);
        shadow.setId(id);
        shadow.setFocused(focused);
        shadow.setType(AccessibilityWindowInfo.TYPE_APPLICATION);
        return window;
    }

    @Implements(AccessibilityService.class)
    public static class WindowService extends ShadowAccessibilityService {
        final List<Integer> probes = new ArrayList<>();
        final ArrayDeque<Integer> results = new ArrayDeque<>();

        @Implementation(minSdk = 34)
        protected void takeScreenshotOfWindow(int window, Executor executor, AccessibilityService.TakeScreenshotCallback callback) {
            probes.add(window);
            int code = results.isEmpty() ? 0 : results.remove();
            if (code != 0) executor.execute(() -> callback.onFailure(code));
            else super.takeScreenshot(window, executor, callback); // Robolectric creates a synthetic 1×1 buffer.
        }
    }
}
