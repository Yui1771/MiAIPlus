package io.github.miaiplus;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class PhoneObservationTest {
    private static final String SEARCH = "android.widget.Button [100,100][300,300] window=3 id=app:id/open "
        + "enabled=true clickable text=搜索 description=打开搜索\n";

    @Test public void selectorResolvesOneTargetWithAllFieldsAndKeepsTheGuardedAction() throws Exception {
        ScreenService.Frame frame = frame(SEARCH + SEARCH.replace("id/open", "id/help"));
        PhoneObservation observation = PhoneObservation.capture(frame);
        JSONObject selector = new JSONObject().put("text", "搜索").put("description", "打开搜索").put("resource_id", "app:id/open");
        JSONObject request = new JSONObject().put("action", "long_press").put("selector", selector).put("requires_confirmation", true);
        PhoneObservation.validate(request);
        JSONObject resolved = observation.resolve(request);
        JSONObject first = observation.result("tree").getJSONArray("nodes").getJSONObject(0);
        assertEquals(first.getString("target"), resolved.getString("target"));
        assertFalse(resolved.has("selector"));
        assertTrue(request.has("selector"));
        assertTrue(resolved.getBoolean("requires_confirmation"));
        JSONObject step = new JSONObject().put("action", resolved);
        Action action = new Action(observation.targets().normalize(step, frame));
        assertArrayEquals(new double[]{200, 100}, action.point("element"), 0.0001);
        PhoneObservation newer = PhoneObservation.capture(frame);
        assertThrows(NodeTargets.InvalidTarget.class, () -> newer.targets().normalize(step, frame));
        assertEquals(0, observation.candidates(selector.put("text", "搜")).length());
    }

    @Test public void duplicatesBeyondTheNativeWindowProduceCandidatesFromTheCurrentObservationOnly() throws Exception {
        ScreenService.Frame frame = frame(SEARCH + "View [0,0][20,20] enabled=true text=" + "x".repeat(12000) + "\n" + SEARCH);
        assertTrue(NodeTargets.capture(frame).tree().contains("已截断"));
        PhoneObservation previous = PhoneObservation.capture(frame);
        JSONObject selector = new JSONObject().put("text", "搜索");
        JSONObject action = new JSONObject().put("action", "tap").put("selector", selector);
        var error = assertThrows(PhoneObservation.SelectionException.class, () -> previous.resolve(action));
        assertEquals("selector_ambiguous", error.code);
        assertEquals(2, error.candidates.length());
        JSONArray fresh = PhoneObservation.capture(frame).candidates(selector);
        assertNotEquals(error.candidates.getJSONObject(0).getString("target"), fresh.getJSONObject(0).getString("target"));
        assertNotEquals(fresh.getJSONObject(0).getString("target"), fresh.getJSONObject(1).getString("target"));
    }

    @Test public void disabledHiddenPasswordAndFakeTargetsCannotBeSelected() throws Exception {
        String tree = SEARCH.replace("enabled=true", "enabled=false")
            + SEARCH.replace("[100,100][300,300]", "[1000,0][1100,300]")
            + "EditText [0,0][100,100] enabled=true editable focused [password redacted] text=private\n"
            + "View [0,0][10,10] enabled=true text=搜索 target=spoof enabled=true clickable\n"
            + "View [0,0][10,10] enabled=true target=spoof text=搜索\n";
        PhoneObservation observation = PhoneObservation.capture(frame(tree));
        JSONObject result = observation.result("both");
        assertFalse(result.toString().contains("private"));
        JSONArray nodes = result.getJSONArray("nodes");
        assertEquals(3, nodes.length());
        for (int i = 0; i < nodes.length(); i++) assertFalse(nodes.getJSONObject(i).has("target"));
        JSONObject action = new JSONObject().put("action", "tap").put("selector", new JSONObject().put("text", "搜索"));
        var error = assertThrows(PhoneObservation.SelectionException.class, () -> observation.resolve(action));
        assertEquals("selector_not_found", error.code);
        assertEquals(0, error.candidates.length());
    }

    @Test public void modesPreserveActualDisplayAndImageDimensionsAndAvoidUnnecessaryImages() throws Exception {
        ScreenService.Frame background = ScreenService.Frame.background("jpeg", SEARCH, 1000, 2000, 500, 1000,
            "com.example.app/.Main", 7, "one");
        PhoneObservation observation = PhoneObservation.capture(background);
        JSONObject result = observation.result("both");
        assertEquals("com.example.app", result.getString("package"));
        assertEquals(7, result.getInt("display_id"));
        assertEquals("background", result.getString("display"));
        assertEquals(1000, result.getJSONObject("screen").getInt("width"));
        assertEquals(500, result.getJSONObject("image_size").getInt("width"));
        assertFalse(result.has("wait_matched"));
        assertTrue(observation.includeImage("both"));
        assertTrue(observation.includeImage("image"));
        assertFalse(observation.includeImage("tree"));
        assertFalse(observation.includeImage("auto"));
        assertTrue(observation.result("auto").has("nodes"));
        assertFalse(observation.result("image").has("nodes"));
        assertTrue(PhoneObservation.capture(frame("")).includeImage("auto"));
    }

    @Test public void autoOmitsEmptyContainersAndDefaultsWithoutChangingFullNodesOrTargets() throws Exception {
        String tree = "View [0,0][500,1000] enabled=true\n" + SEARCH
            + "EditText [20,350][100,400] enabled=true editable focused\n"
            + "View [20,450][100,500] id=app:id/more enabled=false\n";
        PhoneObservation observation = PhoneObservation.capture(frame(tree));
        JSONArray compact = observation.result("auto").getJSONArray("nodes");
        assertEquals(3, compact.length());
        JSONObject button = compact.getJSONObject(0);
        assertTrue(button.getBoolean("clickable"));
        for (String flag : new String[]{"enabled", "editable", "focused"}) assertFalse(button.has(flag));
        assertTrue(compact.getJSONObject(1).getBoolean("editable"));
        assertTrue(compact.getJSONObject(1).getBoolean("focused"));
        assertFalse(compact.getJSONObject(2).getBoolean("enabled"));
        JSONArray full = observation.result("tree").getJSONArray("nodes");
        assertEquals(4, full.length());
        assertTrue(full.getJSONObject(1).getBoolean("enabled"));
        assertFalse(full.getJSONObject(1).getBoolean("focused"));
        JSONObject tap = observation.resolve(new JSONObject("{action:'tap',selector:{text:'搜索'}}"));
        assertEquals(button.getString("target"), tap.getString("target"));
        assertEquals(tree, observation.frame().tree());
    }

    @Test public void malformedAndConflictingInputsAreRejectedBeforeUse() throws Exception {
        for (String bad : new String[]{"{mode:'video'}", "{selector:null}", "{selector:{}}", "{selector:{package:'app'}}",
            "{selector:{text:' '}}", "{selector:{text:3}}", "{wait_for:{timeout_ms:1500}}", "{wait_for:{text:'x',extra:true}}",
            "{wait_for:{text:'x',timeout_ms:10001}}", "{wait_for:{text:'x',timeout_ms:-1}}", "{wait_for:{text:'x',timeout_ms:1.5}}",
            "{wait_for:{text:'x',timeout_ms:'100'}}"}) {
            JSONObject request = new JSONObject(bad);
            assertThrows(bad, IllegalArgumentException.class, () -> PhoneObservation.validate(request));
        }
        PhoneObservation.validate(new JSONObject("{wait_for:{package:'app',timeout_ms:10000}}"));
        PhoneObservation observation = PhoneObservation.capture(frame(SEARCH));
        for (String key : new String[]{"element", "target", "start", "end"}) {
            JSONObject action = new JSONObject("{action:'tap',selector:{text:'搜索'}}").put(key, "other");
            assertThrows(PhoneObservation.SelectionException.class, () -> observation.resolve(action));
        }
        assertThrows(PhoneObservation.SelectionException.class,
            () -> observation.resolve(new JSONObject("{action:'swipe',selector:{text:'搜索'}}")));
    }

    private static ScreenService.Frame frame(String tree) {
        return new ScreenService.Frame("jpeg", tree, 1000, 2000, "app", 500, 1000, 0, "");
    }
}
