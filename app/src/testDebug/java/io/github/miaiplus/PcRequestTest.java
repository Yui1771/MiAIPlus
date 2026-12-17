package io.github.miaiplus;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class PcRequestTest {
    @Test public void flatActionKeepsOnlyExecutionFieldsAndPreservesConfirmation() throws Exception {
        JSONObject request = new JSONObject("""
            {"id":"af6347ef-25db-4802-b769-c447c8291d35","op":"action","session":"test","observation_id":3,
             "action":"tap","selector":{"text":"插件"},"intent":"查看插件","requires_confirmation":true,
             "risk_level":"sensitive","message":"确认测试","mode":"auto","coordinate_space":"image_pixels",
             "wait_for":{"package":"io.github.miaiplus.pc","text":"MCP 插件","timeout_ms":3000}}
            """);
        PcRequest.validate(request);
        JSONObject action = PcRequest.action(request);
        assertEquals(6, action.length());
        assertEquals("tap", action.getString("action"));
        assertEquals("插件", action.getJSONObject("selector").getString("text"));
        assertTrue(action.getBoolean("requires_confirmation"));
        assertEquals("sensitive", action.getString("risk_level"));
        assertEquals("确认测试", action.getString("message"));
        assertEquals("查看插件", action.getString("intent"));
    }

    @Test public void clientsCannotOverrideRoutingIdentityOrPhoneSideApproval() throws Exception {
        for (String field : new String[]{"serial", "uid", "owner", "origin_tool", "background", "execution_mode",
            "display", "screen_task", "permission_review", "action_confirmation", "allow", "_metadata", "unknown"}) {
            reject(action("back").put(field, true));
        }
        reject(new JSONObject("{id:'a',op:'start',goal:'MIAIPLUS:{}'}"));
        reject(new JSONObject("{id:'a',op:'start',goal:'检查',display:'other'}"));
        reject(new JSONObject("{id:'a',op:'start',goal:'检查',include_apps:'true'}"));
        reject(new JSONObject("{id:'a',op:'observe',session:'s',action:'home'}"));
        reject(new JSONObject("{id:'a',op:'action_confirmation',session:'s',allow:true}"));
        reject(action("finish"));
    }

    @Test public void rejectsAmbiguousOrMismatchedParametersBeforePlanningAGesture() throws Exception {
        reject(action("tap"));
        reject(action("tap").put("target", "one").put("element", new JSONArray("[10,20]")));
        reject(action("double_tap").put("target", "one").put("selector", new JSONObject("{text:'搜索'}")));
        reject(action("swipe").put("start", new JSONArray("[0,0]")));
        reject(action("home").put("app", "app"));
        reject(action("launch").put("app", " "));
        reject(action("type").put("text", JSONObject.NULL));
        reject(action("back").put("requires_confirmation", "true"));
        reject(action("back").put("risk_level", "unknown"));
        reject(action("back").put("coordinate_space", "dp"));
    }

    @Test public void acceptsExactBoundsAndRejectsCoercionsAndOversizedInput() throws Exception {
        PcRequest.validate(new JSONObject().put("id", "a").put("op", "start").put("goal", "中".repeat(4000)));
        reject(new JSONObject().put("id", "a").put("op", "start").put("goal", "中".repeat(4001)));
        PcRequest.validate(action("type").put("text", ""));
        String text = "📱".repeat(4000);
        PcRequest.validate(action("type").put("text", text));
        reject(action("type").put("text", text + "a"));
        for (int millis : new int[]{100, 3000}) PcRequest.validate(action("wait").put("duration_ms", millis));
        for (Object value : new Object[]{99, 3001, 100.5, "500"}) reject(action("wait").put("duration_ms", value));
        for (Object value : new Object[]{0, -1, 1.5, 2147483648L, "1"}) reject(action("wait").put("observation_id", value));
    }

    private static JSONObject action(String name) throws Exception {
        return new JSONObject().put("id", "a").put("op", "action").put("session", "s")
            .put("observation_id", 1).put("action", name);
    }

    private static void reject(JSONObject request) {
        assertThrows(IllegalArgumentException.class, () -> PcRequest.validate(request));
    }
}
