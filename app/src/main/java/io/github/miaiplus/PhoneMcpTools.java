package io.github.miaiplus;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Tool contract of the on-device MCP endpoint. {@link PcRequest} enforces the same fields on every call. */
final class PhoneMcpTools {
    private static final String SESSION = """
        {"type":"string","minLength":1,"maxLength":128,"description":"phone_start 返回的 session"}""";
    private static final String MESSAGE = """
        {"type":"string","maxLength":2000}""";
    private static final String MODE = """
        {"type":"string","enum":["both","tree","image","auto"],"default":"both",
         "description":"both 返回节点和截图，tree 仅节点，image 仅截图。auto 精简节点，省略默认标志，缺少 target 或等待超时时附图。"}""";
    private static final String ATTRIBUTES = """
        "text":{"type":"string","minLength":1},"description":{"type":"string","minLength":1},
        "resource_id":{"type":"string","minLength":1}""";
    private static final String SELECTOR = """
        {"type":"object","additionalProperties":false,"minProperties":1,
         "description":"精确匹配同时满足所有属性的唯一可操作节点，有歧义时根据 candidates 选用 target。",
         "properties":{""" + ATTRIBUTES + "}}";
    private static final String WAIT = """
        {"type":"object","additionalProperties":false,"minProperties":1,
         "description":"至少指定一个包名或节点属性，所有条件同时匹配。超时返回最新观察和 wait_matched=false，请先核对动作效果。",
         "properties":{"package":{"type":"string","minLength":1},
         "timeout_ms":{"type":"integer","minimum":0,"maximum":10000,"default":3000},""" + ATTRIBUTES + "}}";
    private static final String POINT = """
        {"type":"array","items":{"type":"number","minimum":0},"minItems":2,"maxItems":2}""";

    private PhoneMcpTools() { }

    /** The PcSession operation behind a tool, or null for an unknown name. */
    static String operation(String tool) {
        return switch (tool) {
            case "phone_devices" -> "status";
            case "phone_start" -> "start";
            case "phone_observe" -> "observe";
            case "phone_action" -> "action";
            case "phone_finish" -> "finish";
            case "phone_cancel" -> "cancel";
            default -> null;
        };
    }

    static JSONArray list() throws JSONException {
        return new JSONArray()
            .put(tool("phone_devices", "查看此手机的状态和控屏能力。", "{}"))
            .put(tool("phone_start", "在此手机上建立单一控屏会话并观察初始画面。主屏用 foreground，隔离虚拟屏用 background。", """
                {"goal":{"type":"string","minLength":1,"maxLength":4000,"description":"纯文本任务目标"},
                 "display":{"type":"string","enum":["foreground","background"],
                  "description":"省略时使用手机的默认执行屏幕，可在 phone_devices 查看 default_display。"},
                 "include_apps":{"type":"boolean","default":false,
                  "description":"需要查询启动包名时设为 true，首次观察附带 available_apps。"},
                 "mode":""" + MODE + "}", "goal"))
            .put(tool("phone_observe", "读取新观察，可等待页面条件。新观察会使旧 observation_id 和 target 失效。",
                "{\"session\":" + SESSION + ",\"mode\":" + MODE + ",\"wait_for\":" + WAIT + "}", "session"))
            .put(tool("phone_action", "根据最新观察执行单个动作并返回新观察。可操作节点以 target 为准，即使 clickable=false。"
                + "点击优先用 target，或用 selector / element，三选一。swipe 需要 start 和 end，wait 可指定 duration_ms。"
                + "先点击聚焦再用 type 的 text 替换文字，launch 使用 app 包名。敏感提交标记 requires_confirmation，"
                + "在手机上确认。请根据最新观察核实结果，页面变化或报错时禁止自动重放。",
                "{\"session\":" + SESSION + """
                ,"observation_id":{"type":"integer","minimum":1,"maximum":2147483647},
                 "action":{"type":"string","enum":["tap","double_tap","long_press","swipe","type","launch","back","home","wait"]},
                 "target":{"type":"string","minLength":1,"maxLength":128},
                 "coordinate_space":{"type":"string","enum":["image_pixels","screen_pixels","normalized"],
                  "default":"image_pixels","description":"JPEG 像素、节点所在屏幕像素或 0 至 1000。"},
                 "app":{"type":"string","minLength":1,"maxLength":255},
                 "text":{"type":"string","maxLength":8000},
                 "duration_ms":{"type":"integer","minimum":100,"maximum":3000},
                 "intent":{"type":"string","maxLength":160,"description":"当前动作简短意图，省略隐私内容。"},
                 "requires_confirmation":{"type":"boolean"},
                 "risk_level":{"type":"string","enum":["normal","sensitive","critical"]},
                 "message":""" + MESSAGE + ",\"selector\":" + SELECTOR + ",\"element\":" + POINT + ",\"start\":" + POINT
                + ",\"end\":" + POINT + ",\"wait_for\":" + WAIT + ",\"mode\":" + MODE + "}",
                "session", "observation_id", "action"))
            .put(tool("phone_finish", "已核实任务完成，结束会话并释放显示资源。",
                "{\"session\":" + SESSION + ",\"message\":" + MESSAGE + "}", "session"))
            .put(tool("phone_cancel", "取消本会话及其待执行操作，已执行的动作无法撤销。",
                "{\"session\":" + SESSION + "}", "session"));
    }

    private static JSONObject tool(String name, String description, String properties, String... required)
            throws JSONException {
        JSONArray names = new JSONArray();
        for (String key : required) names.put(key);
        return new JSONObject().put("name", name).put("description", description)
            .put("inputSchema", new JSONObject().put("type", "object").put("properties", new JSONObject(properties))
                .put("required", names).put("additionalProperties", false));
    }
}
