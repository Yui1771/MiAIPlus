package io.github.miaiplus

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h873dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PcBridgeEntryTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val standalone = BuildConfig.APPLICATION_ID.endsWith(".pc")

    @Test fun statusPageOpensThePrivateDebugActivity() {
        compose.onNodeWithText("运行状态").performScrollTo().performClick()
        val entry = compose.onNodeWithText("电脑控屏").performScrollTo().assertIsDisplayed()
        compose.onRoot().preview("pc-entry")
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

    @Test fun openingAndCancellingDoesNotAuthorizeControl() {
        compose.onNodeWithText("允许电脑控屏").assertIsDisplayed()
        compose.onNodeWithText("通知").assertIsDisplayed()
        compose.onRoot().preview("pc-light")
        compose.onNodeWithText("允许电脑控屏").performClick()
        compose.onNodeWithText("允许电脑控屏？").assertIsDisplayed()
        compose.onNodeWithText("8 小时", substring = true).assertIsDisplayed()
        compose.onNode(isRoot() and hasAnyDescendant(hasText("允许"))).preview("pc-grant")
        compose.onNodeWithText("取消").performClick()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithText("允许电脑控屏？").assertDoesNotExist()
        assertFalse(PcBridgeService.status.value.enabled)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h720dp-night-xxhdpi")
    fun narrowScreenAndLargeTextKeepTheSwitchAndPermissionsReachable() {
        RuntimeEnvironment.setFontScale(1.5f)
        try {
            compose.activityRule.scenario.recreate()
            compose.onNodeWithText("允许电脑控屏").assertIsDisplayed()
            compose.onRoot().preview("pc-dark-large")
            compose.onNodeWithText("无障碍服务").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("通知").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("允许电脑控屏").performScrollTo().performClick()
            compose.onNodeWithText("允许").assertIsDisplayed()
            compose.onNode(isRoot() and hasAnyDescendant(hasText("允许"))).preview("pc-grant-dark-large")
            compose.onNodeWithText("取消").performClick()
        } finally {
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
