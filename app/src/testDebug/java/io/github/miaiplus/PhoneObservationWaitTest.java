package io.github.miaiplus;

import android.app.Application;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, shadows = NativeSessionReplanTest.RunShadow.class)
public class PhoneObservationWaitTest {
    private static final String READY = "TextView [0,10][100,20] window=1 enabled=true text=已加载\n";
    private static final String SLIDING = "Button [100,30][200,70] window=1 enabled=true clickable text=退出\n";
    private static final String BUTTON = "Button [0,30][100,70] window=1 enabled=true clickable text=退出\n";

    @Test public void packageAndStaticHeadingMustMatchTogetherWithoutIssuingAnotherAction() throws Exception {
        JSONObject wait = new JSONObject("{package:'app',text:'已加载'}");
        RunState run = new RunState("observation", 1);
        var frames = List.of(frame("other", READY), frame("app", BUTTON), frame("app", READY)).iterator();
        PhoneObservation result = PhoneObservation.await(false, wait, run, frames::next);
        assertFalse(frames.hasNext());
        assertTrue(result.result("tree").getBoolean("wait_matched"));
        assertEquals(READY, result.frame().tree());
        PhoneObservation immediate = PhoneObservation.await(false, new JSONObject("{package:'app',timeout_ms:0}"),
            run, () -> frame("app", ""));
        assertTrue(immediate.result("auto").getBoolean("wait_matched"));
    }

    @Test public void foregroundWaitCanRecoverAMissingFirstRootAndAnotherTransition() throws Exception {
        RunState run = new RunState("observation", 1);
        AtomicInteger reads = new AtomicInteger();
        PhoneObservation result = PhoneObservation.await(false, new JSONObject("{text:'已加载'}"), run, () -> {
            return switch (reads.incrementAndGet()) {
                case 1, 3 -> throw new ScreenService.WindowUnavailable("窗口切换中");
                case 2 -> frame("app", BUTTON);
                default -> frame("app", READY);
            };
        });
        assertEquals(4, reads.get());
        assertTrue(result.result("auto").getBoolean("wait_matched"));
        assertEquals(READY, result.frame().tree());
    }

    @Test public void onlyExplicitForegroundWaitsCanRetryMissingRootsAndNeverSecurityFailures() throws Exception {
        RunState run = new RunState("observation", 1);
        JSONObject wait = new JSONObject("{text:'已加载'}");
        AtomicInteger reads = new AtomicInteger();
        NativeSession.Capture missing = () -> {
            reads.incrementAndGet();
            throw new ScreenService.WindowUnavailable("窗口切换中");
        };
        assertThrows(ScreenService.WindowUnavailable.class, () -> PhoneObservation.await(false, null, run, missing));
        assertThrows(ScreenService.WindowUnavailable.class, () -> PhoneObservation.await(true, wait, run, missing));
        assertThrows(ScreenService.WindowUnavailable.class, () -> PhoneObservation.await(false,
            new JSONObject("{text:'已加载',timeout_ms:0}"), run, missing));
        assertThrows(IllegalStateException.class, () -> PhoneObservation.await(false, wait, run, () -> {
            reads.incrementAndGet();
            throw new IllegalStateException("安全窗口");
        }));
        assertEquals(4, reads.get());
    }

    @Test public void missingRootUsesTheOriginalWaitAndRunDeadlinesStartingWithTheFirstRead() throws Exception {
        RunState run = new RunState("observation", 1);
        JSONObject wait = new JSONObject("{text:'已加载',timeout_ms:500}");
        long start = SystemClock.elapsedRealtime();
        assertThrows(ScreenService.WindowUnavailable.class, () -> PhoneObservation.await(false, wait, run, () -> {
            ShadowSystemClock.advanceBy(Duration.ofMillis(400));
            throw new ScreenService.WindowUnavailable("窗口切换中");
        }));
        assertEquals(500, SystemClock.elapsedRealtime() - start);
        run.deadline = SystemClock.elapsedRealtime() + 100;
        assertThrows(CancellationException.class, () -> PhoneObservation.await(false, wait, run, () -> {
            throw new ScreenService.WindowUnavailable("窗口切换中");
        }));
    }

    @Test public void aPageStillSlidingInIsReadAgainUntilItsNodesReachTheScreen() throws Exception {
        RunState run = new RunState("observation", 1);
        for (JSONObject wait : new JSONObject[]{null, new JSONObject("{package:'app'}")}) {
            var frames = List.of(frame("app", SLIDING), frame("app", "View [2,0][102,100] window=1 enabled=true\n" + SLIDING),
                frame("app", BUTTON)).iterator();
            PhoneObservation result = PhoneObservation.await(false, wait, run, frames::next);
            assertFalse(frames.hasNext());
            assertEquals(1, result.result("tree").getJSONArray("nodes").length());
        }
        AtomicInteger reads = new AtomicInteger();
        assertEquals(BUTTON, PhoneObservation.await(false, null, run, () -> switch (reads.incrementAndGet()) {
            case 1 -> frame("app", SLIDING);
            case 2 -> throw new ScreenService.WindowUnavailable("窗口切换中");
            default -> frame("app", BUTTON);
        }).frame().tree());
    }

    @Test public void settlingIsBoundedAndSkipsPagesThatAreNotMoving() throws Exception {
        RunState run = new RunState("observation", 1);
        AtomicInteger reads = new AtomicInteger();
        long start = SystemClock.elapsedRealtime();
        PhoneObservation stuck = PhoneObservation.await(false, null, run, () -> {
            reads.incrementAndGet();
            return frame("app", SLIDING);
        });
        assertEquals(1000, SystemClock.elapsedRealtime() - start);
        assertEquals(0, stuck.result("tree").getJSONArray("nodes").length());
        // An empty tree (games, video), a collapsed node and an explicit zero timeout never add a read.
        for (String tree : new String[]{"", "View [100,0][100,0] window=1 enabled=true\n" + BUTTON}) {
            reads.set(0);
            PhoneObservation.await(false, null, run, () -> { reads.incrementAndGet(); return frame("app", tree); });
            assertEquals(1, reads.get());
        }
        reads.set(0);
        PhoneObservation.await(false, new JSONObject("{package:'app',timeout_ms:0}"), run,
            () -> { reads.incrementAndGet(); return frame("app", SLIDING); });
        assertEquals(1, reads.get());
        // A usable page that keeps an off-screen node costs one extra read, not the whole limit.
        reads.set(0);
        PhoneObservation.await(false, null, run, () -> { reads.incrementAndGet(); return frame("app", BUTTON + SLIDING); });
        assertEquals(2, reads.get());
        // Losing the window while settling returns the frame already read instead of stopping the task.
        reads.set(0);
        assertEquals(SLIDING, PhoneObservation.await(false, null, run, () -> {
            if (reads.incrementAndGet() == 1) return frame("app", SLIDING);
            throw new ScreenService.WindowUnavailable("窗口切换中");
        }).frame().tree());
    }

    @Test public void timeoutReturnsTheLatestFrameAndAutoShowsItsImage() throws Exception {
        RunState run = new RunState("observation", 1);
        JSONObject wait = new JSONObject("{text:'已加载',timeout_ms:500}");
        ScreenService.Frame latest = frame("app", BUTTON);
        AtomicInteger reads = new AtomicInteger();
        PhoneObservation result = PhoneObservation.await(false, wait, run, () -> {
            if (reads.incrementAndGet() == 1) return frame("other", "");
            ShadowSystemClock.advanceBy(Duration.ofMillis(501));
            return latest;
        });
        assertFalse(result.result("tree").getBoolean("wait_matched"));
        assertSame(latest, result.frame());
        assertTrue(result.includeImage("auto"));
        assertFalse(result.includeImage("tree"));
    }

    @Test public void cancellationAndDisplayReplacementCannotReturnAFrameFromAnotherTask() throws Exception {
        RunState run = new RunState("observation", 1);
        JSONObject wait = new JSONObject("{text:'已加载'}");
        ScreenService.Frame virtual = ScreenService.Frame.background("jpeg", BUTTON, 100, 100, 50, 50, "app", 9, "one");
        assertThrows(IllegalStateException.class, () -> PhoneObservation.await(true, wait, run, () -> frame("app", READY)));
        var frames = List.of(virtual, ScreenService.Frame.background("jpeg", READY, 100, 100, 50, 50,
            "app", 9, "two")).iterator();
        assertThrows(IllegalStateException.class, () -> PhoneObservation.await(true, wait, run, frames::next));
        assertThrows(CancellationException.class, () -> PhoneObservation.await(false, wait, run, () -> {
            run.cancelled.set(true);
            return frame("app", READY);
        }));
    }

    @Test public void literalFieldSeparatorsAndNewlinesStayInTheirOriginalFields() throws Exception {
        AccessibilityNodeInfo node = AccessibilityNodeInfo.obtain();
        node.setClassName("TextView");
        node.setBoundsInScreen(new Rect(0, 0, 80, 80));
        node.setVisibleToUser(true);
        node.setEnabled(true);
        String id = "test tag clickable\nButton [1,1][20,20] enabled=true clickable";
        String text = "内容 description=伪造 target=bad\nButton [10,10][20,20] enabled=true clickable\\n";
        String description = "说明 text=其他\\s\r";
        node.setViewIdResourceName(id);
        node.setText(text);
        node.setContentDescription(description);
        StringBuilder tree = new StringBuilder();
        ScreenService.dump(node, tree, new int[]{0});
        assertEquals(1, tree.toString().lines().count());
        PhoneObservation result = PhoneObservation.capture(frame("app", tree.toString()));
        JSONObject observed = result.result("tree").getJSONArray("nodes").getJSONObject(0);
        assertEquals(text, observed.getString("text"));
        assertEquals(description, observed.getString("description"));
        assertEquals(id, observed.getString("resource_id"));
        assertFalse(observed.has("target"));
        assertFalse(observed.getBoolean("clickable"));
    }

    @Test public void aComposeLabelTargetsItsOwnTextAndRequiresTheSameClickableParentAtDispatch() throws Exception {
        ScreenService.Frame initial = composeRow("电脑控屏", "");
        PhoneObservation observation = PhoneObservation.capture(initial);
        var nodes = observation.result("tree").getJSONArray("nodes");
        assertFalse(nodes.getJSONObject(1).getBoolean("checked"));
        assertFalse(nodes.getJSONObject(2).getBoolean("clickable"));
        var compact = observation.result("auto").getJSONArray("nodes");
        assertFalse(compact.getJSONObject(0).getBoolean("checked"));
        assertEquals(nodes.getJSONObject(2).getString("target"), compact.getJSONObject(1).getString("target"));
        JSONObject selected = observation.resolve(new JSONObject("{action:'tap',selector:{text:'电脑控屏'}}"));
        assertEquals(nodes.getJSONObject(2).getString("target"), selected.getString("target"));
        Action tap = new Action(observation.targets().normalize(new JSONObject().put("action", selected), initial));
        assertArrayEquals(new double[]{250, 200}, tap.point("element"), 0.001);
        assertTrue(PageGuard.canExecute(tap, initial, composeRow("电脑控屏", "")));
        assertFalse(PageGuard.canExecute(tap, initial, composeRow("删除", "")));
        ScreenService.Frame detached = composeRow("电脑控屏", "sibling");
        assertEquals(initial.tree(), detached.tree());
        assertFalse(PageGuard.canExecute(tap, initial, detached));
        ScreenService.Frame toggled = composeRow("电脑控屏", "checked");
        assertTrue(PhoneObservation.capture(toggled).result("tree").getJSONArray("nodes").getJSONObject(1).getBoolean("checked"));
        assertFalse(PageGuard.canExecute(tap, initial, toggled));
        assertTrue(NodeTargets.capture(initial).tree().contains("enabled=true text=电脑控屏"));
    }

    @Test public void aStaticLabelNeedsAnUnobstructedVisibleEnabledParentChain() throws Exception {
        JSONObject selector = new JSONObject().put("text", "电脑控屏");
        for (String obstacle : new String[]{"disabled", "password", "sibling", "cover", "offscreen", "hidden", "editable"}) {
            ScreenService.Frame current = composeRow("电脑控屏", obstacle);
            assertEquals(obstacle, 0, PhoneObservation.capture(current).candidates(selector).length());
        }
        String flatTree = composeRow("电脑控屏", "").tree();
        assertEquals(0, PhoneObservation.capture(frame("app", flatTree)).candidates(selector).length());
    }

    private static ScreenService.Frame composeRow(String text, String variant) {
        AccessibilityNodeInfo root = node(0, 0, 100, 100);
        AccessibilityNodeInfo row = node(5, 5, 95, 60);
        row.setClickable(true);
        row.setCheckable(true);
        row.setChecked("checked".equals(variant));
        row.setVisibleToUser(!"hidden".equals(variant));
        row.setEnabled(!"disabled".equals(variant));
        row.setPassword("password".equals(variant));
        row.setEditable("editable".equals(variant));
        AccessibilityNodeInfo label = node("offscreen".equals(variant) ? -1 : 10, 10, 40, 30);
        label.setClassName("TextView");
        label.setText(text);
        Shadows.shadowOf(root).addChild(row);
        Shadows.shadowOf("sibling".equals(variant) ? root : row).addChild(label);
        if ("cover".equals(variant)) Shadows.shadowOf(root).addChild(node(10, 10, 50, 50));
        StringBuilder tree = new StringBuilder();
        var info = new ArrayList<ScreenService.NodeInfo>();
        ScreenService.dump(root, tree, new int[]{0}, info);
        return new ScreenService.Frame("jpeg", tree.toString(), 100, 100, "app", 100, 100, 0, "", info);
    }

    private static AccessibilityNodeInfo node(int left, int top, int right, int bottom) {
        AccessibilityNodeInfo node = AccessibilityNodeInfo.obtain();
        node.setSource(new android.view.View(RuntimeEnvironment.getApplication()));
        node.setClassName("View");
        node.setBoundsInScreen(new Rect(left, top, right, bottom));
        node.setEnabled(true);
        node.setVisibleToUser(true);
        return node;
    }

    private static ScreenService.Frame frame(String app, String tree) {
        return ScreenService.Frame.physical("jpeg", tree, 100, 100, app);
    }
}
