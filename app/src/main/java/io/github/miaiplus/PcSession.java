package io.github.miaiplus;

import android.app.KeyguardManager;
import android.content.Context;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import org.json.JSONException;
import org.json.JSONObject;

/** One authenticated connection owns one task. Its reader can cancel even during a confirmation. */
final class PcSession implements NativeSession.Controller, AutoCloseable {
    private final Context context;
    private final BooleanSupplier authorized;
    private volatile String task = "";
    private volatile boolean closed;
    private String tool;
    private String session;
    private boolean includeApps;
    private int observationId;
    private PhoneObservation observation;
    private JSONObject waitFor;
    private NativeSession.Step step;

    PcSession(Context context, BooleanSupplier authorized) {
        this.context = context;
        this.authorized = authorized;
    }

    static String defaultDisplay(Context context) {
        return Config.prefs(context).getBoolean("pc_background_display", false) ? "background" : "foreground";
    }

    static void setDefaultDisplay(Context context, boolean background) {
        Config.prefs(context).edit().putBoolean("pc_background_display", background).apply();
    }

    @Override public void attach(String id) {
        task = id;
        checkConnected();
    }

    String taskId() { return !closed && !task.isEmpty() && BridgeProvider.ownsLocalTask(this, task) ? task : ""; }

    @Override public void close() {
        closed = true;
        BridgeProvider.cancelLocal(this, task);
    }

    @Override public void checkConnected() {
        if (closed || !authorized.getAsBoolean()) throw new CancellationException("电脑控屏授权已结束");
        if (!task.isEmpty() && context.getSystemService(KeyguardManager.class).isKeyguardLocked())
            throw new IllegalStateException("请先解锁手机");
    }

    @Override public void checkAction() {
        // A phone-side permission prompt can stay open while the user disables the tool.
        var prefs = Config.prefs(context);
        Config config = new Config(prefs);
        String plugin = PhoneUseRouting.background(tool) ? PluginSettings.BACKGROUND_ID : PluginSettings.FOREGROUND_ID;
        if (!config.enabled || EtaAgent.controlsScreen(config) || !PluginSettings.load(prefs).find(plugin).enabled())
            throw new IllegalStateException("对应 Phone Use 工具已停用");
        checkConnected();
    }

    @Override public boolean includeApps() { return includeApps; }

    @Override public void checkFrame(ScreenService.Frame frame, RunState run) throws Exception {
        if (frame.isBackground() != PhoneUseRouting.background(tool)) throw new IllegalStateException("执行屏幕已更换");
        PcWindowGuard.check(frame, run);
    }

    @Override public boolean hasWaitCondition() { return waitFor != null; }

    @Override public NativeSession.View observe(NativeSession.Step outcome, RunState run, NativeSession.Capture capture)
            throws Exception {
        checkConnected();
        PhoneObservation next = PhoneObservation.await(PhoneUseRouting.background(tool), waitFor, run, capture);
        checkConnected();
        observation = next;
        step = outcome;
        return new NativeSession.View(next.frame(), next.targets());
    }

    JSONObject request(JSONObject request) throws JSONException {
        String id = request.optString("id");
        try {
            PcRequest.validate(request);
        } catch (IllegalArgumentException invalid) {
            return failure(id, "invalid_request", invalid.getMessage());
        }
        try {
            checkConnected();
            String op = request.getString("op");
            if (op.equals("status")) return success(id, status());
            if (op.equals("start")) {
                if (session != null) return failure(id, "busy", "此连接已有控屏会话");
                includeApps = request.optBoolean("include_apps");
                tool = request.optString("display", defaultDisplay(context)).equals("background")
                    ? PhoneUseRouting.BACKGROUND_TOOL : PhoneUseRouting.FOREGROUND_TOOL;
            } else if (session == null || !session.equals(request.getString("session")) || taskId().isEmpty()) {
                return failure(id, "session_lost", "请使用建立此会话的连接");
            }
            if (op.equals("cancel")) {
                close();
                return success(id, new JSONObject().put("status", "cancelled"));
            }
            if (op.equals("action") && request.getInt("observation_id") != observationId)
                return failure(id, "stale_observation", "请根据同一会话的最新观察重新规划");
            if (op.equals("action") && PcWindowGuard.blankDisplay(observation.frame())
                    && !java.util.Set.of("launch", "wait").contains(request.getString("action")))
                return failure(id, "invalid_request", "虚拟屏尚无应用，请先使用 launch 打开目标应用");
            return perform(request, op, id);
        } catch (BridgeProvider.Busy busy) {
            return failure(id, "busy", busy.getMessage());
        } catch (Exception failure) {
            close();
            String message = failure instanceof IllegalStateException || failure instanceof CancellationException
                ? failure.getMessage() : "控屏任务中断，请检查手机端状态";
            return failure(id, "stopped", message);
        }
    }

    private JSONObject perform(JSONObject request, String op, String id) throws Exception {
        waitFor = request.optJSONObject("wait_for");
        String query;
        String selectionError = null;
        if (op.equals("start")) {
            query = PhoneUseRouting.encode(tool, request);
        } else {
            JSONObject next = new JSONObject().put("session", session).put("origin_tool", tool);
            if (op.equals("finish")) {
                next.put("action", new JSONObject().put("action", "finish").put("message", request.optString("message")));
            } else if (op.equals("action")) {
                try {
                    next.put("action", observation.resolve(PcRequest.action(request)));
                    next.put("coordinate_space", request.optString("coordinate_space", "image_pixels"));
                } catch (PhoneObservation.SelectionException rejected) {
                    // Refresh without submitting a gesture. Candidates must belong to the returned frame.
                    selectionError = rejected.code;
                    waitFor = null;
                }
            }
            query = "MIAIPLUS:" + next;
        }
        step = null;
        BridgeProvider.runLocal(context, query, this);
        checkConnected();
        if (op.equals("finish")) {
            close();
            return success(id, new JSONObject().put("status", "finished"));
        }
        if (step == null) throw new IllegalStateException("本次控屏已结束");
        session = step.session();
        String mode = request.optString("mode", "both");
        JSONObject result = observation.result(mode).put("session", session).put("observation_id", ++observationId)
            .put("steps", step.steps()).put("max_steps", step.maxSteps()).put("status", step.status());
        if (!step.apps().isEmpty()) result.put("available_apps", step.apps());
        if (!step.detail().isEmpty()) result.put("detail", step.detail());
        if (selectionError != null) {
            result.put("status", selectionError).put("candidates", observation.candidates(request.getJSONObject("selector")));
        }
        JSONObject reply = success(id, result);
        if (PcWindowGuard.blankDisplay(observation.frame())) result.put("launch_only", true);
        else if (observation.includeImage(mode)) reply.put("image", observation.frame().image());
        return reply;
    }

    private JSONObject status() throws JSONException {
        Config config = new Config(Config.prefs(context));
        PluginSettings.Snapshot settings = PluginSettings.load(context);
        return new JSONObject().put("version", 2).put("enabled", config.enabled && !EtaAgent.controlsScreen(config))
            .put("accessibility", ScreenService.isHealthy()).put("max_steps", config.maxSteps)
            .put("default_display", defaultDisplay(context))
            .put("foreground", settings.find(PluginSettings.FOREGROUND_ID).enabled())
            .put("background", settings.find(PluginSettings.BACKGROUND_ID).enabled())
            .put("busy", BridgeProvider.localBusy() || PcPairing.isPending());
    }

    private static JSONObject success(String id, JSONObject result) throws JSONException {
        return new JSONObject().put("id", id).put("ok", true).put("result", result);
    }

    private static JSONObject failure(String id, String error, String message) throws JSONException {
        return new JSONObject().put("id", id).put("ok", false).put("error", error)
            .put("message", message == null ? "任务已停止" : message);
    }
}
