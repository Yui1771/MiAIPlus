package io.github.miaiplus

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler

class PcBridgeApplication : ModuleApplication() {
    override fun onCreate() {
        super.onCreate()
        PcBridgeUpdateReceiver.onProcessStarted(this)
    }
}

/** Some ROMs restart accessibility or the settings activity without delivering MY_PACKAGE_REPLACED. */
class PcBridgeUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) restore(context.applicationContext as Application)
    }

    // All three entry points run on the main thread. Only a new installation can arm this process.
    internal companion object : Application.ActivityLifecycleCallbacks {
        private var pendingUntil = 0L

        fun onProcessStarted(app: Application) {
            pendingUntil = PcBridgeGrant(app).claimUpdate()
            if (pendingUntil == 0L) return
            app.registerActivityLifecycleCallbacks(this)
            Handler(app.mainLooper).post { restore(app) }
        }

        private fun restore(app: Application, foreground: Boolean = false) {
            if (pendingUntil == 0L) return
            val grant = PcBridgeGrant(app)
            if (grant.expiry() == pendingUntil && !PcBridgeService.start(app, restore = true)) {
                // If a background start is restricted, retry from the update broadcast or first activity.
                if (!foreground && grant.expiry() == pendingUntil) return
                grant.revoke()
            }
            pendingUntil = 0L
            app.unregisterActivityLifecycleCallbacks(this)
        }

        override fun onActivityResumed(activity: Activity) = restore(activity.application, foreground = true)
        override fun onActivityCreated(activity: Activity, state: Bundle?) {}
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }
}
