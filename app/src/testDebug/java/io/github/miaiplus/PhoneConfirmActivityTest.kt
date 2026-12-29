package io.github.miaiplus

import android.Manifest
import android.app.Application
import android.app.Notification
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w320dp-h720dp-night-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneConfirmActivityTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val request = PhoneMcpStatus(enabled = true, task = "task", confirmationToken = "first", confirmation = "确认发送？")

    @Suppress("UNCHECKED_CAST")
    private fun publish(status: PhoneMcpStatus) {
        val field = PhoneMcpService::class.java.getDeclaredField("current").apply { isAccessible = true }
        (field.get(null) as MutableStateFlow<PhoneMcpStatus>).value = status
    }

    private fun notice(): Notification =
        Robolectric.buildService(PhoneMcpService::class.java).create().get().notification(app, request)

    @Before fun grantInstallPermission() = shadowOf(app).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)

    @After fun reset() = publish(PhoneMcpStatus())

    @Test fun confirmationNotificationNeedsAnUnlockedPhoneAndOpensThePrompt() {
        val notice = notice()
        assertEquals(Notification.VISIBILITY_SECRET, notice.visibility)
        assertTrue(notice.actions.first { it.title == "允许本次" }.isAuthenticationRequired)
        val prompt = shadowOf(notice.contentIntent).savedIntent
        assertEquals(PhoneConfirmActivity::class.java.name, prompt.component?.className)
        assertEquals("disable", shadowOf(notice.deleteIntent).savedIntent.action)
    }

    private fun answer(button: String): String? {
        publish(request)
        ActivityScenario.launch<PhoneConfirmActivity>(shadowOf(notice().contentIntent).savedIntent).use { scenario ->
            compose.onNodeWithText("确认发送？").assertIsDisplayed()
            compose.onNodeWithText(button).assertIsDisplayed().performClick()
            compose.waitForIdle()
            scenario.onActivity { assertTrue(it.isFinishing) }
            // The page underneath must be back before the action runs.
            assertNull(shadowOf(app).peekNextStartedService())
        }
        return shadowOf(app).nextStartedService?.also {
            assertEquals("task", it.getStringExtra("task"))
            assertEquals("first", it.getStringExtra("token"))
        }?.action
    }

    @Test fun approvalIsSentOnlyAfterThePromptIsGone() = assertEquals("allow", answer("允许本次"))

    @Test fun denialStopsTheTask() = assertEquals("deny", answer("拒绝并停止"))

    @Test fun dismissingAnswersNothing() = assertNull(answer("取消"))

    @Test fun largeTextKeepsEveryAnswerReachable() {
        RuntimeEnvironment.setFontScale(1.5f)
        try { assertEquals("allow", answer("允许本次")) } finally { RuntimeEnvironment.setFontScale(1f) }
    }

    @Test fun anExpiredRequestClosesThePrompt() {
        publish(request)
        ActivityScenario.launch<PhoneConfirmActivity>(shadowOf(notice().contentIntent).savedIntent).use { scenario ->
            compose.onNodeWithText("确认发送？").assertIsDisplayed()
            publish(request.copy(confirmationToken = "second"))
            compose.waitForIdle()
            assertTrue(scenario.state == Lifecycle.State.DESTROYED || run {
                var finishing = false
                scenario.onActivity { finishing = it.isFinishing }
                finishing
            })
        }
        assertNull(shadowOf(app).nextStartedService)
    }
}
