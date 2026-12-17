package io.github.miaiplus

import android.app.Activity
import android.app.Application
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = PcBridgeServiceTest.TestApplication::class)
class PcBridgeServiceTest {
    class TestApplication : Application() {
        var restrictBackground = false

        override fun startForegroundService(service: Intent): ComponentName? {
            if (restrictBackground) throw ForegroundServiceStartNotAllowedException("App is in background")
            return super.startForegroundService(service)
        }
    }

    private val context get() = RuntimeEnvironment.getApplication() as TestApplication
    private val installation get() = shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName)

    @Before fun reset() {
        installation.lastUpdateTime = 1000L
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
        PcBridgeGrant(context).revoke()
    }

    @After fun clear() { PcBridgeGrant(context).revoke() }

    @Test fun packageUpdateOnlyRestoresAnUnexpiredExplicitGrantWithinThisBoot() {
        val receiver = PcBridgeUpdateReceiver()
        val update = Intent(Intent.ACTION_MY_PACKAGE_REPLACED)
        PcBridgeUpdateReceiver.onProcessStarted(context)
        receiver.onReceive(context, update)
        assertNull(shadowOf(context).nextStartedService)

        val expires = PcBridgeGrant(context).enable()
        PcBridgeUpdateReceiver.onProcessStarted(context)
        receiver.onReceive(context, update)
        assertNull(shadowOf(context).nextStartedService)
        ShadowSystemClock.advanceBy(Duration.ofHours(7))
        installation.lastUpdateTime++
        PcBridgeUpdateReceiver.onProcessStarted(context)
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNull(shadowOf(context).nextStartedService)
        receiver.onReceive(context, update)
        assertEquals(PcBridgeService::class.java.name, shadowOf(context).nextStartedService.component?.className)
        assertEquals(expires, PcBridgeGrant(context).expiry())
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(shadowOf(context).nextStartedService)

        ShadowSystemClock.advanceBy(Duration.ofHours(1))
        installation.lastUpdateTime++
        PcBridgeUpdateReceiver.onProcessStarted(context)
        receiver.onReceive(context, update)
        assertNull(shadowOf(context).nextStartedService)
        val grant = PcBridgeGrant(context)
        grant.enable()
        installation.lastUpdateTime++
        PcBridgeUpdateReceiver.onProcessStarted(context)
        grant.revoke()
        receiver.onReceive(context, update)
        assertNull(shadowOf(context).nextStartedService)
        grant.enable()
        installation.lastUpdateTime++
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 8)
        PcBridgeUpdateReceiver.onProcessStarted(context)
        receiver.onReceive(context, update)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(shadowOf(context).nextStartedService)
    }

    @Test fun processRestartAfterUpdateRestoresOnceEvenWithoutBroadcast() {
        val expires = PcBridgeGrant(context).enable()
        installation.lastUpdateTime++
        PcBridgeUpdateReceiver.onProcessStarted(context)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("restore", shadowOf(context).nextStartedService.action)
        PcBridgeUpdateReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        PcBridgeUpdateReceiver.onProcessStarted(context)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(expires, PcBridgeGrant(context).expiry())
        assertNull(shadowOf(context).nextStartedService)
    }

    @Test fun backgroundRestrictionDefersRestorationToFirstActivityOnly() {
        val expires = PcBridgeGrant(context).enable()
        installation.lastUpdateTime++
        context.restrictBackground = true
        PcBridgeUpdateReceiver.onProcessStarted(context)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(shadowOf(context).nextStartedService)
        context.restrictBackground = false
        Robolectric.buildActivity(Activity::class.java).setup().use {
            assertEquals("restore", shadowOf(context).nextStartedService.action)
            assertEquals(expires, PcBridgeGrant(context).expiry())
            it.pause().resume()
        }
        assertNull(shadowOf(context).nextStartedService)
    }

    @Test fun confirmationActionsArePrivateOneShotAndBoundToTheExactRequest() {
        val status = PcBridgeStatus(instance = "open", task = "task", token = "first", confirmation = "确认发送？")
        val notice = PcBridgeService.notification(context, status)
        val later = PcBridgeService.notification(context, status.copy(token = "second"))
        assertEquals(Notification.VISIBILITY_SECRET, notice.visibility)
        val allow = notice.actions.first { it.title == "允许本次" }
        assertTrue(allow.isAuthenticationRequired)
        assertNotEquals(allow.actionIntent, later.actions.first().actionIntent)
        assertNotEquals(allow.actionIntent, notice.actions.first { it.title == "拒绝并停止" }.actionIntent)
        val approval = requireNotNull(allow.actionIntent)
        assertTrue(approval.isImmutable)
        approval.send()
        val sent = shadowOf(context).nextStartedService
        assertEquals(PcBridgeService::class.java.name, sent.component?.className)
        assertEquals("open", sent.getStringExtra("instance"))
        assertEquals("task", sent.getStringExtra("task"))
        assertEquals("first", sent.getStringExtra("token"))
        assertThrows(PendingIntent.CanceledException::class.java) { approval.send() }
    }

    @Test fun progressAndIdleNotificationsPermitStoppingButCannotAnswerAChallenge() {
        val running = PcBridgeStatus(instance = "open", task = "task", progress = "点击搜索")
        val notice = PcBridgeService.notification(context, running)
        assertEquals("点击搜索", notice.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertEquals(listOf("停止任务", "关闭控屏"), notice.actions.map { it.title })
        val idle = PcBridgeService.notification(context, PcBridgeStatus(instance = "open"))
        assertEquals(listOf("关闭控屏"), idle.actions.map { it.title })
        assertEquals(idle.actions.single().actionIntent, idle.deleteIntent)
    }
}
