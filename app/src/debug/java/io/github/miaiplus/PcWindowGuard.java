package io.github.miaiplus;

import android.accessibilityservice.AccessibilityService;
import android.os.Build;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.LinkedHashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** A successful display screenshot does not imply that the focused window may be shared. */
final class PcWindowGuard {
    private static final Pattern CODE_FIELD = Pattern.compile(
        "(?i)(?:captcha|verification[_ -]?code|one[_ -]?time[_ -]?(?:code|password)|验证码|校验码|\\botp\\b)");

    private PcWindowGuard() { }

    static boolean blankDisplay(ScreenService.Frame frame) {
        return frame.isBackground() && frame.foreground().isBlank() && frame.tree().isBlank();
    }

    static void check(ScreenService.Frame frame, RunState run) throws Exception {
        run.check();
        if (blankDisplay(frame)) return; // Only launch and wait are possible, and no image leaves the device.
        for (String line : frame.tree().split("\n")) {
            int content = NodeTargets.contentStart(line);
            String metadata = content < 0 ? line : line.substring(0, content);
            if (metadata.endsWith(" [password redacted]")
                || (metadata + " ").contains(" editable ") && CODE_FIELD.matcher(line).find())
                throw new IllegalStateException("密码或验证码页面，请在手机上手动处理");
        }
        // Android 13 has no per-window API. The paired ADB client checks WindowManager flags there.
        if (Build.VERSION.SDK_INT < 34) return;
        ScreenService service = ScreenService.instance;
        if (service == null) throw new IllegalStateException("无障碍服务已断开");
        var windows = service.getWindowsOnAllDisplays().get(frame.displayId());
        if (windows == null || windows.isEmpty()) throw new ScreenService.WindowUnavailable("无法核对当前窗口");
        int root = frame.nodes().isEmpty() ? -1 : frame.nodes().get(0).window();
        var visible = new LinkedHashSet<Integer>();
        for (AccessibilityWindowInfo window : windows) {
            int type = window.getType();
            boolean focused = window.isFocused() && type != AccessibilityWindowInfo.TYPE_INPUT_METHOD
                && type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY;
            if (focused && root >= 0 && window.getId() != root)
                throw new ScreenService.WindowUnavailable("观察期间窗口已更换");
            if (focused || type == AccessibilityWindowInfo.TYPE_APPLICATION || window.getId() == root)
                visible.add(window.getId());
        }
        if (visible.isEmpty() || root >= 0 && !visible.contains(root))
            throw new ScreenService.WindowUnavailable("当前窗口已失效");
        for (int window : visible) {
            run.check();
            int result = probe(service, window);
            if (result == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                run.pause(ScreenService.CAPTURE_INTERVAL_MS);
                run.check();
                result = probe(service, window);
            }
            if (result == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW)
                throw new IllegalStateException("当前为安全窗口，请在手机上手动处理");
            if (result == AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW)
                throw new ScreenService.WindowUnavailable("当前窗口已失效");
            if (result != 0) throw new IllegalStateException("无法核对窗口保护状态，错误码 " + result);
        }
        run.check();
    }

    /** The target ViewRoot checks FLAG_SECURE before capture. Never keep or send the probe's pixels. */
    @android.annotation.TargetApi(34)
    private static int probe(ScreenService service, int window) throws Exception {
        CompletableFuture<Integer> outcome = new CompletableFuture<>();
        service.takeScreenshotOfWindow(window, Runnable::run, new AccessibilityService.TakeScreenshotCallback() {
            @Override public void onSuccess(AccessibilityService.ScreenshotResult result) {
                result.getHardwareBuffer().close();
                outcome.complete(0);
            }
            @Override public void onFailure(int reason) { outcome.complete(reason); }
        });
        return outcome.get(5, TimeUnit.SECONDS);
    }
}
