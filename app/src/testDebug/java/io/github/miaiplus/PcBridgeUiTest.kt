package io.github.miaiplus

import android.Manifest
import android.app.Application
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.view.InputDevice
import android.view.MotionEvent
import android.view.WindowManager
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowBuild
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h873dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PcBridgeEntryTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val standalone = BuildConfig.APPLICATION_ID.endsWith(".pc")

    @Test fun statusPageOpensThePrivateActivity() {
        compose.onNodeWithText("运行状态").performScrollTo().performClick()
        val entry = compose.onNodeWithText("电脑控屏").performScrollTo().assertIsDisplayed()
        compose.onRoot().preview("pc-entry")
        assertOpensBridge(entry)
    }

    @Test fun pluginPageAlsoOpensComputerControl() {
        compose.onNodeWithTag("tab-Plugins").performClick()
        val entry = compose.onNodeWithText("电脑控屏").assertIsDisplayed()
        compose.onRoot().preview("pc-plugin")
        assertOpensBridge(entry)
    }

    private fun assertOpensBridge(entry: SemanticsNodeInteraction) {
        entry.performClick()
        val target = shadowOf(compose.activity).nextStartedActivity.component
        assertEquals(BuildConfig.APPLICATION_ID, target?.packageName)
        assertEquals(PcBridgeActivity::class.java.name, target?.className)
        @Suppress("DEPRECATION")
        assertFalse(compose.activity.packageManager.getActivityInfo(requireNotNull(target), 0).exported)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h720dp-night-xxhdpi")
    fun homeShortcutReplacesTheInjectionReportOnlyOnStandaloneBuilds() {
        RuntimeEnvironment.setFontScale(1.5f)
        try {
            compose.activityRule.scenario.recreate()
            val activity = compose.activity
            assertEquals("MiAIPlus", activity.packageManager.getApplicationLabel(activity.applicationInfo).toString())
            compose.onAllNodesWithText("MiAIPlus", useUnmergedTree = true).onFirst().assertExists()
            val entry = compose.onNodeWithText("电脑控屏")
            val report = compose.onNodeWithText("暂无注入报告")
            compose.onRoot().preview("pc-home-dark-large")
            if (standalone) {
                report.assertDoesNotExist()
                compose.onNodeWithText("启用模块后重启小爱").assertDoesNotExist()
                assertOpensBridge(entry.assertIsDisplayed())
            } else {
                entry.assertDoesNotExist()
                report.assertIsDisplayed()
            }
        } finally {
            RuntimeEnvironment.setFontScale(1f)
        }
    }

    @Test fun standaloneHomeOmitsThePlannerAndRestartHint() {
        val entry = compose.onNodeWithText("电脑控屏")
        if (standalone) entry.assertIsDisplayed() else entry.assertDoesNotExist()
        compose.onRoot().preview("pc-home")
        compose.onNodeWithText("控屏").performScrollTo().performClick()
        val control = compose.onNodeWithText("启用控屏工具").assertIsDisplayed()
        val hint = compose.onNodeWithText("更改后重启小爱")
        if (standalone) hint.assertDoesNotExist() else hint.assertExists()
        compose.onRoot().preview("pc-control")
        val state = ViewModelProvider(compose.activity)[SettingsState::class.java]
        val wasEnabled = state.config.enabled
        try {
            if (!wasEnabled) control.performClick()
            compose.onNodeWithContentDescription("返回").performClick()
            if (standalone) compose.onNodeWithText("已开启").assertIsDisplayed()
            else compose.onNodeWithText("已开启 · ", substring = true).assertIsDisplayed()
            compose.onRoot().preview("pc-home-enabled")
        } finally {
            if (!wasEnabled) compose.runOnIdle { check(state.setOption("enabled", false)) }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h873dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PcBridgeUiTest {
    @get:Rule val compose = createAndroidComposeRule<PcBridgeActivity>()
    private val first = "0123456789abcdef".repeat(4)
    private val second = "fedcba9876543210".repeat(4)

    @After fun forgetTestComputers() {
        val app = RuntimeEnvironment.getApplication()
        PcPairing.pending.value?.let { PcPairing.respond(app, it, false) }
        PcPairing.revoke(app, first)
        PcPairing.revoke(app, second)
    }

    private fun request(fingerprint: String, code: String): FutureTask<String> {
        val app = compose.activity.application
        // Robolectric does not grant this normal manifest permission automatically.
        shadowOf(app).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
        val reply = FutureTask { PcPairing.authorize(app, fingerprint, code, true, { true }, {}) }
        Thread(reply, "pc-pair-ui-test").apply { isDaemon = true; start() }
        compose.waitUntil(5000) { PcPairing.pending.value?.fingerprint == fingerprint }
        compose.onNodeWithText(code).assertIsDisplayed()
        assertTrue(shadowOf(compose.activity.window).getFlag(WindowManager.LayoutParams.FLAG_SECURE))
        return reply
    }

    @Test fun legacyPairingPromptCanStillBeApprovedWithoutChangingDirectConnections() {
        assertFalse(PcBridgeService.status.value.enabled)
        assertFalse(shadowOf(compose.activity.window).getFlag(WindowManager.LayoutParams.FLAG_SECURE))
        for ((fingerprint, code) in listOf(first to "A1B2 C3D4 E5F6", second to "9ABC 1234 5678")) {
            val reply = request(fingerprint, code)
            compose.onRoot().preview("pc-pair")
            compose.onNodeWithText("一致，允许配对").performClick()
            compose.waitUntil(5000) { reply.isDone }
            assertEquals("", reply.get(1, TimeUnit.SECONDS))
            compose.onNodeWithText(code).assertDoesNotExist()
            assertFalse(shadowOf(compose.activity.window).getFlag(WindowManager.LayoutParams.FLAG_SECURE))
        }
        compose.activityRule.scenario.recreate()
        compose.onNodeWithText("已配对的电脑").assertDoesNotExist()
        assertFalse(PcBridgeService.status.value.enabled)
    }

    @Test fun coveredTouchesAndBackCannotApprovePairing() {
        val reply = request(first, "1234 ABCD 2345")
        val center = compose.onNodeWithText("一致，允许配对").fetchSemanticsNode().boundsInRoot.center
        compose.runOnIdle {
            val pointer = MotionEvent.PointerProperties().apply { toolType = MotionEvent.TOOL_TYPE_FINGER; id = 0 }
            val position = MotionEvent.PointerCoords().apply { x = center.x; y = center.y }
            for (flags in listOf(MotionEvent.FLAG_WINDOW_IS_OBSCURED, MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)) {
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(100, 101, action, 1, arrayOf(pointer), arrayOf(position),
                        0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, flags)
                    try { assertTrue(compose.activity.dispatchTouchEvent(event)) } finally { event.recycle() }
                }
            }
        }
        compose.runOnIdle { assertFalse(reply.isDone) }
        compose.onNodeWithContentDescription("返回").performClick()
        assertEquals("pairing_denied", reply.get(5, TimeUnit.SECONDS))
        assertFalse(PcPairing.paired.value.contains(first))
    }

    @Test fun defaultDisplaySurvivesRecreationAndIsIndependentOfXiaoAi() {
        val original = PcSession.defaultDisplay(compose.activity)
        val xiaoAi = io.github.miaiplus.Config(compose.activity).backgroundDisplay
        try {
            compose.onNodeWithText("默认执行屏幕").performClick()
            val next = if (original == "foreground") "后台虚拟屏" else "主屏"
            compose.onNodeWithText(next).performClick()
            compose.activityRule.scenario.recreate()
            compose.onNodeWithText(next).assertIsDisplayed()
            assertEquals(xiaoAi, io.github.miaiplus.Config(compose.activity).backgroundDisplay)
            compose.onRoot().preview("pc-default-screen")
        } finally {
            PcSession.setDefaultDisplay(compose.activity, original == "background")
        }
    }

    @Test fun openingAndCancellingDoesNotAuthorizeControl() {
        compose.onNodeWithText("允许电脑控屏").assertIsDisplayed()
        compose.onNodeWithText("手机 MCP 服务").assertIsDisplayed()
        compose.onRoot().preview("pc-light")
        compose.onNodeWithText("通知").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("允许电脑控屏").performScrollTo().performClick()
        compose.onNodeWithText("允许电脑控屏？").assertIsDisplayed()
        compose.onNodeWithText("8 小时", substring = true).assertIsDisplayed()
        compose.onNode(isRoot() and hasAnyDescendant(hasText("允许"))).preview("pc-grant")
        compose.onNodeWithText("取消").performClick()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithText("允许电脑控屏？").assertDoesNotExist()
        assertFalse(PcBridgeService.status.value.enabled)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h720dp-night-xxhdpi")
    fun phoneMcpShowsAndCopiesTheTokenOnlyWhileEnabled() {
        val app = compose.activity.application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        compose.onNodeWithText("复制客户端配置").assertDoesNotExist()
        val service = Robolectric.buildService(PhoneMcpService::class.java, Intent("enable")).create().startCommand(0, 1)
        try {
            compose.waitUntil(5000) { PhoneMcpService.status.value.enabled }
            val status = PhoneMcpService.status.value
            assertTrue(status.token.length >= 43)
            compose.onNodeWithText("Authorization: Bearer ${status.token}").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("复制客户端配置").performScrollTo().assertIsDisplayed().performClick()
            compose.onRoot().preview("pc-mcp-dark")
            val clip = requireNotNull(app.getSystemService(ClipboardManager::class.java).primaryClip)
            assertTrue(clip.description.extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
            val server = JSONObject(clip.getItemAt(0).text.toString()).getJSONObject("mcpServers").getJSONObject("miaiplus")
            assertEquals(status.endpoint, server.getString("url"))
            assertEquals("Bearer ${status.token}", server.getJSONObject("headers").getString("Authorization"))
        } finally { service.destroy() }
        compose.onNodeWithText("复制客户端配置").assertDoesNotExist()
        assertEquals("", PhoneMcpService.status.value.token)
    }

    @Test fun phoneMcpKeepsItsTokenUntilTheUserResetsIt() {
        shadowOf(compose.activity.application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        fun start() = Robolectric.buildService(PhoneMcpService::class.java, Intent("enable")).create().startCommand(0, 1)
        val first = start()
        val token = PhoneMcpService.status.value.token
        first.destroy()
        val service = start()
        try {
            assertEquals(token, PhoneMcpService.status.value.token)
            compose.onNodeWithText("重置令牌").performScrollTo().performClick()
            compose.onNodeWithText("重置").assertIsDisplayed().performClick()
            compose.waitForIdle()
            val command = shadowOf(compose.activity.application).nextStartedService
            assertEquals("reset", command.action)
            assertEquals(token, PhoneMcpService.status.value.token)
            service.withIntent(command).startCommand(0, 2)
            val status = PhoneMcpService.status.value
            assertTrue(status.enabled)
            assertTrue(status.token.length >= 43 && status.token != token)
        } finally { service.destroy() }
    }

    @Test fun phoneMcpStartsAtBootOnlyWhenChosen() {
        val app = compose.activity.application
        fun boot(action: String = Intent.ACTION_BOOT_COMPLETED): Intent? {
            PhoneMcpBootReceiver().onReceive(app, Intent(action))
            return shadowOf(app).nextStartedService
        }
        assertNull(boot())
        ShadowBuild.setManufacturer("Xiaomi")
        compose.onNodeWithText("自启动权限").assertDoesNotExist()
        compose.onNodeWithText("开机自动开启").performScrollTo().performClick()
        compose.onNodeWithText("自启动权限").performScrollTo().assertIsDisplayed()
        compose.onRoot().preview("pc-mcp-boot")
        compose.onNodeWithText("自启动权限").performClick()
        assertEquals("miui.intent.action.OP_AUTO_START", shadowOf(compose.activity).nextStartedActivity.action)
        assertNull(boot(Intent.ACTION_POWER_CONNECTED))
        val command = requireNotNull(boot())
        assertEquals("enable", command.action)
        assertEquals(PhoneMcpService::class.java.name, command.component?.className)
        compose.onNodeWithText("开机自动开启").performScrollTo().performClick()
        assertNull(boot())
    }

    @Test fun phoneMcpEntersTheForegroundBeforeReportingAFailedStart() {
        shadowOf(compose.activity.application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val service = Robolectric.buildService(PhoneMcpService::class.java, Intent("enable")).create().startCommand(0, 1)
        val shadow = shadowOf(service.get())
        assertTrue(shadow.lastForegroundNotificationId != 0)
        assertTrue(shadow.isForegroundStopped)
        assertTrue(shadow.isStoppedBySelf)
        service.destroy()
        assertFalse(PhoneMcpService.status.value.enabled)
        compose.onNodeWithText("请允许通知后再开启手机 MCP 服务").performScrollTo().assertIsDisplayed()
        Robolectric.buildService(PhoneMcpService::class.java, Intent("disable")).create().startCommand(0, 2).destroy()
        assertNull(PhoneMcpService.status.value.error)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h720dp-night-xxhdpi")
    fun narrowScreenAndLargeTextKeepTheSwitchAndPermissionsReachable() {
        val app = compose.activity.application
        val original = PcSession.defaultDisplay(app)
        RuntimeEnvironment.setFontScale(1.5f)
        try {
            PcSession.setDefaultDisplay(app, true)
            compose.activityRule.scenario.recreate()
            compose.onNodeWithText("允许电脑控屏").assertIsDisplayed()
            compose.onNodeWithText("后台虚拟屏").assertIsDisplayed()
            compose.onRoot().preview("pc-dark-large")
            compose.onNodeWithText("无障碍服务").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("通知").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("允许电脑控屏").performScrollTo().performClick()
            compose.onNodeWithText("允许").assertIsDisplayed()
            compose.onNode(isRoot() and hasAnyDescendant(hasText("允许"))).preview("pc-grant-dark-large")
            compose.onNodeWithText("取消").performClick()
            val reply = request(second, "B1C2 3D4E 5F60")
            compose.onRoot().preview("pc-pair-dark-large")
            compose.onNodeWithText("拒绝").performScrollTo().performClick()
            assertEquals("pairing_denied", reply.get(5, TimeUnit.SECONDS))
        } finally {
            PcSession.setDefaultDisplay(app, original == "background")
            RuntimeEnvironment.setFontScale(1f)
        }
    }
}

private fun SemanticsNodeInteraction.preview(name: String) {
    val directory = System.getenv("MIAIPLUS_DEBUG_PREVIEWS")?.let(::File) ?: return
    directory.mkdirs()
    val bitmap = captureToImage().asAndroidBitmap()
    File(directory, name + ".png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    bitmap.recycle()
}
