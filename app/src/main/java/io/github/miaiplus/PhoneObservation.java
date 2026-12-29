package io.github.miaiplus;

import android.os.SystemClock;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** One PC-visible observation. Actions still pass through NodeTargets, PageGuard and the permission policy. */
final class PhoneObservation {
    private static final Set<String> FIELDS = Set.of("text", "description", "resource_id");
    private static final Set<String> MODES = Set.of("both", "tree", "image", "auto");
    private static final String[] AUTO_VALUES = {"target", "resource_id", "text", "description", "checked"};
    private static final String[] AUTO_FLAGS = {"clickable", "editable", "focused"};
    private static final Pattern METADATA = Pattern.compile(
        "(?: window=-?\\d+)?(?: id=(\\S+))? enabled=(true|false)( clickable)?( editable)?( focused)?(?: target=(\\S+))?");

    private static final long SETTLE_MS = 1000;

    private final ScreenService.Frame frame;
    private final NodeTargets targets;
    private final JSONArray nodes = new JSONArray();
    private boolean hasTargets;
    private boolean offscreen;
    private Boolean waitMatched;

    static final class SelectionException extends Exception {
        final String code;
        final JSONArray candidates;

        SelectionException(String code, String message, JSONArray candidates) {
            super(message);
            this.code = code;
            this.candidates = candidates;
        }
    }

    static PhoneObservation capture(ScreenService.Frame frame) throws JSONException {
        return new PhoneObservation(frame);
    }

    private PhoneObservation(ScreenService.Frame frame) throws JSONException {
        this.frame = frame;
        targets = NodeTargets.captureForPc(frame);
        String[] lines = targets.tree().split("\n");
        for (int row = 0; row < lines.length; row++) {
            JSONObject node = parseNode(lines[row]);
            if (node == null) continue;
            if (frame.nodes().size() == lines.length && frame.nodes().get(row).checked() != null)
                node.put("checked", frame.nodes().get(row).checked());
            nodes.put(node);
            if (node.has("target")) hasTargets = true;
        }
    }

    ScreenService.Frame frame() { return frame; }
    NodeTargets targets() { return targets; }

    /** Validate query options before dispatching an action, including a wait attached to a mutating step. */
    static void validate(JSONObject request) {
        if (request.has("mode") && !MODES.contains(request.optString("mode")))
            throw new IllegalArgumentException("mode 必须为 both、tree、image 或 auto");
        if (request.has("selector")) validateFields(request.optJSONObject("selector"), false);
        if (request.has("wait_for")) validateFields(request.optJSONObject("wait_for"), true);
    }

    private static void validateFields(JSONObject query, boolean waiting) {
        if (query == null) throw new IllegalArgumentException("selector 和 wait_for 必须是对象");
        boolean hasFilter = false;
        for (var keys = query.keys(); keys.hasNext();) {
            String key = keys.next();
            Object value = query.opt(key);
            if (waiting && key.equals("timeout_ms")) {
                if (!(value instanceof Number number) || number.doubleValue() != number.intValue()
                    || number.intValue() < 0 || number.intValue() > 10_000)
                    throw new IllegalArgumentException("timeout_ms 必须为 0–10000 的整数");
                continue;
            }
            if (!FIELDS.contains(key) && !(waiting && key.equals("package")))
                throw new IllegalArgumentException("不支持的 selector 或 wait_for 属性");
            if (!(value instanceof String text) || text.isBlank())
                throw new IllegalArgumentException("选择条件必须是非空字符串");
            hasFilter = true;
        }
        if (!hasFilter) throw new IllegalArgumentException("请指定至少一个选择条件");
    }

    JSONObject resolve(JSONObject action) throws JSONException, SelectionException {
        JSONObject resolved = new JSONObject(action.toString());
        if (!action.has("selector")) return resolved;
        if (!Set.of("tap", "double_tap", "long_press").contains(action.optString("action"))
            || action.has("target") || action.has("element") || action.has("start") || action.has("end"))
            throw new SelectionException("invalid_selector", "selector 仅用于点击或长按，不能与 target 或坐标混用", new JSONArray());
        JSONArray matches = candidates(action.optJSONObject("selector"));
        if (matches.length() == 0) throw new SelectionException("selector_not_found", "没有匹配的可操作控件", matches);
        if (matches.length() > 1) throw new SelectionException("selector_ambiguous", "匹配多个控件，请根据最新观察选择 target", matches);
        resolved.remove("selector");
        return resolved.put("target", matches.getJSONObject(0).getString("target"));
    }

    JSONArray candidates(JSONObject selector) throws JSONException {
        validateFields(selector, false);
        JSONArray matches = new JSONArray();
        for (int i = 0; i < nodes.length(); i++) {
            JSONObject node = nodes.getJSONObject(i);
            if (node.has("target") && matchesNode(selector, node)) matches.put(node);
        }
        return matches;
    }

    private static boolean matchesNode(JSONObject query, JSONObject node) {
        for (String key : FIELDS)
            if (query.has(key) && !query.opt(key).equals(node.opt(key))) return false;
        return true;
    }

    private boolean matchesWait(JSONObject query) throws JSONException {
        if (query.has("package") && !ModelObservation.foregroundPackage(frame).equals(query.opt("package"))) return false;
        if (FIELDS.stream().noneMatch(query::has)) return true;
        // Static headings can signal page readiness even though they have no clickable target.
        for (int i = 0; i < nodes.length(); i++)
            if (matchesNode(query, nodes.getJSONObject(i))) return true;
        return false;
    }

    static PhoneObservation await(boolean background, JSONObject waitFor, RunState run, NativeSession.Capture reader)
            throws Exception {
        if (waitFor != null) validateFields(waitFor, true);
        int timeout = waitFor == null ? 0 : waitFor.optInt("timeout_ms", 3000);
        long deadline = SystemClock.elapsedRealtime() + timeout;
        long settleBy = -1;
        ScreenService.Frame previous = null;
        PhoneObservation moving = null;
        while (true) {
            run.check();
            ScreenService.Frame next;
            try {
                next = reader.read();
            } catch (ScreenService.WindowUnavailable missing) {
                if (!background && moving != null) {
                    if (pauseForNextFrame(run, settleBy)) continue;
                    return moving;
                }
                // The action already ran. Retry only the foreground read, including the first one.
                if (background || waitFor == null || !pauseForNextFrame(run, deadline)) throw missing;
                continue;
            }
            run.check();
            if (next.isBackground() != background || previous != null && (next.displayId() != previous.displayId()
                    || !Objects.equals(next.generation(), previous.generation())))
                throw new IllegalStateException("等待期间执行屏幕已更换");
            PhoneObservation current = capture(next);
            if (waitFor != null) current.waitMatched =
                (timeout == 0 || SystemClock.elapsedRealtime() <= deadline) && current.matchesWait(waitFor);
            if (Boolean.FALSE.equals(current.waitMatched)) {
                moving = null;
                if (!pauseForNextFrame(run, deadline)) return current;
            } else {
                // A page sliding in reports its old off-screen bounds for a moment, which leaves few or no nodes.
                boolean unchanged = moving != null && current.hasTargets && next.tree().equals(moving.frame.tree());
                if (!current.offscreen || unchanged || waitFor != null && timeout == 0) return current;
                if (settleBy < 0) {
                    settleBy = SystemClock.elapsedRealtime() + SETTLE_MS;
                    if (waitFor != null) settleBy = Math.min(settleBy, deadline);
                }
                if (!pauseForNextFrame(run, settleBy)) return current;
                moving = current;
            }
            previous = next;
        }
    }

    private static boolean pauseForNextFrame(RunState run, long deadline) throws InterruptedException {
        run.check();
        long remaining = deadline - SystemClock.elapsedRealtime();
        if (remaining <= 0) return false;
        run.pause(Math.min(150, remaining));
        run.check();
        return SystemClock.elapsedRealtime() < deadline;
    }

    boolean includeImage(String mode) {
        if ("auto".equals(mode)) return !hasTargets || Boolean.FALSE.equals(waitMatched);
        return !"tree".equals(mode);
    }

    JSONObject result(String mode) throws JSONException {
        JSONObject result = new JSONObject()
            .put("display", frame.isBackground() ? "background" : "foreground")
            .put("display_id", frame.displayId())
            .put("package", ModelObservation.foregroundPackage(frame))
            .put("screen", new JSONObject().put("width", frame.width()).put("height", frame.height()))
            .put("image_size", new JSONObject().put("width", frame.imageWidth()).put("height", frame.imageHeight()));
        if (!"image".equals(mode)) result.put("nodes", "auto".equals(mode) ? compactNodes() : nodes);
        if (waitMatched != null) result.put("wait_matched", waitMatched);
        return result;
    }

    /** Only compact the wire response. Selection and page checks retain the full observation. */
    private JSONArray compactNodes() throws JSONException {
        JSONArray result = new JSONArray();
        for (int i = 0; i < nodes.length(); i++) {
            JSONObject node = nodes.getJSONObject(i);
            JSONObject item = new JSONObject();
            for (String key : AUTO_VALUES) {
                Object value = node.opt(key);
                if (value instanceof String text && text.isBlank()) continue;
                if (value != null) item.put(key, value);
            }
            for (String flag : AUTO_FLAGS) if (node.getBoolean(flag)) item.put(flag, true);
            if (item.length() == 0) continue;
            if (!node.getBoolean("enabled")) item.put("enabled", false);
            item.put("class", node.getString("class")).put("bounds", node.getJSONArray("bounds"));
            result.put(item);
        }
        return result;
    }

    private JSONObject parseNode(String line) throws JSONException {
        var row = NodeTargets.NODE.matcher(line);
        if (!row.matches()) return null;
        String suffix = row.group(6);
        int content = NodeTargets.contentStart(suffix);
        // Only ScreenService's ordered metadata has authority. Password rows and malformed rows are omitted.
        var meta = METADATA.matcher(content < 0 ? suffix : suffix.substring(0, content));
        if (!meta.matches()) return null;
        int left, top, right, bottom;
        try {
            left = Integer.parseInt(row.group(2));
            top = Integer.parseInt(row.group(3));
            right = Integer.parseInt(row.group(4));
            bottom = Integer.parseInt(row.group(5));
        } catch (NumberFormatException malformed) { return null; }
        if (right > left && bottom > top
            && (left >= frame.width() || right <= 0 || top >= frame.height() || bottom <= 0)) offscreen = true;
        if (Math.min(right, frame.width()) <= Math.max(0, left)
            || Math.min(bottom, frame.height()) <= Math.max(0, top)) return null;
        JSONObject node = new JSONObject().put("class", decode(row.group(1)))
            .put("bounds", new JSONArray().put(left).put(top).put(right).put(bottom))
            .put("enabled", Boolean.parseBoolean(meta.group(2))).put("clickable", meta.group(3) != null)
            .put("editable", meta.group(4) != null).put("focused", meta.group(5) != null);
        if (meta.group(1) != null) node.put("resource_id", decode(meta.group(1)));
        if (meta.group(6) != null && targets.contains(meta.group(6))) node.put("target", meta.group(6));
        int text = suffix.indexOf(" text="), description = suffix.indexOf(" description=");
        if (text >= 0) node.put("text", decode(suffix.substring(text + 6, description > text ? description : suffix.length())));
        if (description >= 0) node.put("description", decode(suffix.substring(description + 13)));
        return node;
    }

    /** Invert ScreenService.treeText in a single pass so an escaped backslash stays literal. */
    private static String decode(String value) {
        if (value.indexOf('\\') < 0) return value;
        StringBuilder decoded = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\\' || i + 1 == value.length()) { decoded.append(c); continue; }
            switch (value.charAt(++i)) {
                case 's' -> decoded.append(' ');
                case 'n' -> decoded.append('\n');
                case 'r' -> decoded.append('\r');
                case '\\' -> decoded.append('\\');
                default -> decoded.append('\\').append(value.charAt(i));
            }
        }
        return decoded.toString();
    }
}
