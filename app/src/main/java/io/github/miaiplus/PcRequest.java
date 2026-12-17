package io.github.miaiplus;

import java.util.Set;
import org.json.JSONException;
import org.json.JSONObject;

/** Wire inputs can select an action, never a caller identity, internal route, or confirmation response. */
final class PcRequest {
    private static final Set<String> ACTION_FIELDS = Set.of("action", "target", "selector", "element", "start", "end",
        "app", "text", "duration_ms", "intent", "message", "risk_level", "requires_confirmation");
    private static final Set<String> ACTION_OPTIONS = Set.of("session", "observation_id", "mode", "wait_for", "coordinate_space");

    private PcRequest() { }

    static void validate(JSONObject request) {
        string(request, "id", 128, false);
        String op = string(request, "op", 16, false);
        Set<String> fields = switch (op) {
            case "status" -> Set.of();
            case "start" -> Set.of("goal", "mode", "display", "include_apps");
            case "observe" -> Set.of("session", "mode", "wait_for");
            case "action" -> ACTION_OPTIONS;
            case "finish" -> Set.of("session", "message");
            case "cancel" -> Set.of("session");
            default -> throw new IllegalArgumentException("未知控屏请求");
        };
        for (var keys = request.keys(); keys.hasNext();) {
            String key = keys.next();
            if (key.equals("id") || key.equals("op") || fields.contains(key)) continue;
            if (!op.equals("action") || !ACTION_FIELDS.contains(key)) throw new IllegalArgumentException("请求包含不支持的字段");
        }
        if (fields.contains("session")) string(request, "session", 128, false);
        if (request.has("message")) string(request, "message", 2000, true);
        if (op.equals("start")) {
            if (request.has("include_apps") && !(request.opt("include_apps") instanceof Boolean))
                throw new IllegalArgumentException("include_apps 必须为布尔值");
            if (string(request, "goal", 4000, false).startsWith("MIAIPLUS:"))
                throw new IllegalArgumentException("请提供纯文本任务");
            if (!Set.of("foreground", "background").contains(request.optString("display", "foreground")))
                throw new IllegalArgumentException("未知执行屏幕");
        }
        PhoneObservation.validate(request);
        if (op.equals("action")) validateAction(request);
    }

    private static void validateAction(JSONObject request) {
        integer(request, "observation_id", 1, Integer.MAX_VALUE);
        if (request.has("intent")) string(request, "intent", 160, true);
        if (request.has("requires_confirmation") && !(request.opt("requires_confirmation") instanceof Boolean))
            throw new IllegalArgumentException("requires_confirmation 必须为布尔值");
        if (!Set.of("normal", "sensitive", "critical").contains(request.optString("risk_level", "normal")))
            throw new IllegalArgumentException("未知风险级别");
        if (!Set.of("image_pixels", "screen_pixels", "normalized").contains(request.optString("coordinate_space", "image_pixels")))
            throw new IllegalArgumentException("未知坐标空间");
        String action = string(request, "action", 16, false);
        Set<String> parameters = switch (action) {
            case "tap", "double_tap", "long_press" -> {
                int count = (request.has("target") ? 1 : 0) + (request.has("selector") ? 1 : 0) + (request.has("element") ? 1 : 0);
                if (count != 1) throw new IllegalArgumentException("点击需要指定 target、selector 或 element 其中一项");
                if (request.has("target")) string(request, "target", 128, false);
                yield Set.of("target", "selector", "element");
            }
            case "swipe" -> {
                if (!request.has("start") || !request.has("end")) throw new IllegalArgumentException("滑动需要 start 和 end");
                yield Set.of("start", "end");
            }
            case "type" -> {
                string(request, "text", 8000, true);
                yield Set.of("text");
            }
            case "launch" -> {
                string(request, "app", 255, false);
                yield Set.of("app");
            }
            case "wait" -> {
                if (request.has("duration_ms")) integer(request, "duration_ms", 100, 3000);
                yield Set.of("duration_ms");
            }
            case "back", "home" -> Set.of();
            default -> throw new IllegalArgumentException("不支持的动作");
        };
        for (String key : Set.of("target", "selector", "element", "start", "end", "text", "app", "duration_ms"))
            if (request.has(key) && !parameters.contains(key)) throw new IllegalArgumentException("动作参数不匹配");
    }

    static JSONObject action(JSONObject request) throws JSONException {
        JSONObject action = new JSONObject();
        for (String key : ACTION_FIELDS) if (request.has(key)) action.put(key, request.get(key));
        return action;
    }

    private static String string(JSONObject request, String key, int max, boolean allowBlank) {
        if (!(request.opt(key) instanceof String text) || (!allowBlank && text.isBlank()) || text.length() > max)
            throw new IllegalArgumentException(key + " 缺失或格式不正确");
        return text;
    }

    private static void integer(JSONObject request, String key, int min, int max) {
        if (!(request.opt(key) instanceof Number number) || number.doubleValue() != number.intValue()
                || number.intValue() < min || number.intValue() > max)
            throw new IllegalArgumentException(key + " 超出有效范围");
    }
}
