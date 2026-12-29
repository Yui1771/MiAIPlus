package io.github.miaiplus

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/** An update can resume this grant on the same boot, without extending it or restoring a task. */
internal class PcBridgeGrant(private val context: Context) {
    private val preferences = context.getSharedPreferences("pc_bridge", Context.MODE_PRIVATE)
    private val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    fun enable(): Long {
        val until = SystemClock.elapsedRealtime() + DURATION_MS
        preferences.edit().putLong("until", until).putInt("boot", boot).putLong("installed", installation())
            .putInt("protocol", 2).apply()
        return until
    }

    private fun installation(): Long = try {
        context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0)).lastUpdateTime
    } catch (_: PackageManager.NameNotFoundException) { 0L }

    // Consume this update before scheduling the service. A force-stop and relaunch of the same APK
    // must never grant a second attempt, even if the process died before the service could start.
    fun claimUpdate(): Long {
        val until = expiry()
        if (until == 0L) return 0
        val previous = preferences.all["installed"] as? Long ?: return 0
        val installed = installation()
        if (previous <= 0L || installed <= previous) return 0
        return if (preferences.edit().putLong("installed", installed).commit()) until else 0
    }

    fun expiry(): Long {
        val saved = preferences.all
        if (saved["protocol"] != 2) return 0
        val until = saved["until"] as? Long ?: return 0
        val remaining = until - SystemClock.elapsedRealtime()
        return if (boot >= 0 && saved["boot"] == boot && remaining in 1L..DURATION_MS) until else 0
    }

    fun revoke() = preferences.edit().clear().apply()

    companion object { const val DURATION_MS = 8 * 60 * 60 * 1000L }
}

internal data class PcBridgeStatus(
    val instance: String = "",
    val until: Long = 0,
    val connected: Boolean = false,
    val task: String = "",
    val progress: String = "",
    val token: String? = null,
    val confirmation: String? = null,
    val error: String? = null,
) {
    val enabled get() = instance.isNotEmpty()
    val summary get() = when {
        token != null -> "请在通知栏确认操作"
        task.isNotEmpty() -> progress.ifEmpty { "正在操作手机" }
        connected -> "电脑已连接"
        else -> "等待电脑连接"
    }
}

/** Only this non-exported service can issue the phone-side approval of a pending PC action. */
class PcBridgeService : Service() {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val instance = UUID.randomUUID().toString()
    private var server: PcBridgeServer? = null
    private val grant by lazy { PcBridgeGrant(this) }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ENABLE || intent?.action == RESTORE) {
            if (server == null) begin(intent.action == RESTORE)
        } else if (server == null) {
            stopSelf(startId)
        } else if (intent != null && intent.getStringExtra("instance") == instance) {
            handleCommand(intent)
        }
        return START_NOT_STICKY
    }

    private fun begin(restore: Boolean) {
        try {
            if (!notificationsEnabled(this)) return stop("请允许电脑控屏通知，再重新开启")
            val until = if (restore) grant.expiry() else grant.enable()
            if (until == 0L) return stop()
            val initial = PcBridgeStatus(instance, until)
            startForeground(NOTIFICATION_ID, notification(this, initial))
            current.value = initial
            val bridge = PcBridgeServer(applicationContext) {
                current.value.instance == instance && SystemClock.elapsedRealtime() < until
            }
            server = bridge
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { bridge.start() }
                    while (isActive) {
                        if (SystemClock.elapsedRealtime() >= until) return@launch stop()
                        if (!bridge.running()) return@launch stop("电脑控屏服务已中断，请重新开启")
                        val next = withContext(Dispatchers.IO) {
                            if (notificationsEnabled(this@PcBridgeService)) readStatus(bridge, initial) else null
                        } ?: return@launch stop("通知已停用，电脑控屏已关闭")
                        if (current.value != next) {
                            current.value = next
                            startForeground(NOTIFICATION_ID, notification(this@PcBridgeService, next))
                        }
                        delay(if (next.task.isEmpty()) 1000 else 250)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (isActive) stop("电脑控屏连接中断，请重新开启")
                } finally {
                    withContext(Dispatchers.IO + NonCancellable) { bridge.close() }
                }
            }
        } catch (_: RuntimeException) {
            stop("无法启动电脑控屏，请检查通知与后台权限")
        }
    }

    private fun readStatus(bridge: PcBridgeServer, initial: PcBridgeStatus): PcBridgeStatus {
        if (PcPairing.isPending()) return initial.copy(progress = "请在手机上核对配对码")
        val idle = initial.copy(connected = bridge.connected())
        val task = bridge.taskId().ifEmpty { return idle }
        val state = contentResolver.call(BridgeProvider.URI, "screen_state", task, null)
            ?: throw IllegalStateException("无法读取控屏任务")
        if (!state.getBoolean("active") || task != state.getString("screen_task")) return idle
        return idle.copy(task = task, progress = TaskProgress.compact(state.getString("progress")),
            token = state.getString("action_confirmation"), confirmation = state.getString("confirmation_message"))
    }

    private fun handleCommand(intent: Intent) {
        val status = current.value
        val bridge = server ?: return
        if (status.instance != instance) return
        if (intent.action == DISABLE || SystemClock.elapsedRealtime() >= status.until) return stop()
        val task = intent.getStringExtra("task") ?: return
        if (task.isEmpty() || task != status.task || task != bridge.taskId()) return
        if (intent.action == CANCEL) {
            bridge.cancel(task)
            return
        }
        if (intent.action != ALLOW && intent.action != DENY) return
        val token = status.token ?: return
        if (token != intent.getStringExtra("token")) return
        val allow = intent.action == ALLOW
        if (allow && getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false) {
            // A one-shot button consumed in a re-lock race must be offered again after unlock.
            current.value = status.copy(token = null, confirmation = null)
            return
        }
        val answer = Bundle().apply { putString("token", token); putBoolean("allow", allow) }
        try { contentResolver.call(BridgeProvider.URI, "action_confirmation", task, answer) }
        catch (_: RuntimeException) { stop("无法提交操作确认，电脑控屏已关闭") }
    }

    private fun stop(message: String? = null) {
        current.value = PcBridgeStatus(error = message)
        grant.revoke()
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (current.value.instance == instance) current.value = PcBridgeStatus()
        scope.cancel()
        super.onDestroy()
    }

    internal companion object {
        private const val CHANNEL = "pc_phone_use"
        private const val NOTIFICATION_ID = 0x50434252
        private const val ENABLE = "enable"
        private const val RESTORE = "restore"
        private const val DISABLE = "disable"
        private const val CANCEL = "cancel"
        private const val ALLOW = "allow"
        private const val DENY = "deny"
        private val current = MutableStateFlow(PcBridgeStatus())
        val status = current.asStateFlow()

        fun start(context: Context, restore: Boolean = false): Boolean {
            try {
                val action = if (restore) RESTORE else ENABLE
                context.startForegroundService(Intent(context, PcBridgeService::class.java).setAction(action))
                return true
            } catch (failure: RuntimeException) {
                if (!restore || failure !is ForegroundServiceStartNotAllowedException) PcBridgeGrant(context).revoke()
                current.value = PcBridgeStatus(error = "无法启动电脑控屏，请在手机上重新开启")
                return false
            }
        }

        fun disable(context: Context, status: PcBridgeStatus) {
            context.startService(command(context, status, DISABLE))
        }

        fun cancel(context: Context, status: PcBridgeStatus) {
            context.startService(command(context, status, CANCEL))
        }

        private fun command(context: Context, status: PcBridgeStatus, action: String) =
            Intent(context, PcBridgeService::class.java).setAction(action)
                .putExtra("instance", status.instance).putExtra("task", status.task).putExtra("token", status.token)

        fun notificationsEnabled(context: Context): Boolean {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return false
            if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED ||
                !manager.areNotificationsEnabled()) return false
            manager.getNotificationChannel(CHANNEL)?.let { return it.importance > NotificationManager.IMPORTANCE_NONE }
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "电脑控屏", NotificationManager.IMPORTANCE_DEFAULT))
            return (manager.getNotificationChannel(CHANNEL)?.importance ?: 0) > NotificationManager.IMPORTANCE_NONE
        }

        fun notification(context: Context, status: PcBridgeStatus): Notification {
            fun button(action: String, title: String): Notification.Action {
                // PendingIntent equality ignores extras. Never update a stale button to grant a newer request.
                val command = command(context, status, action).setIdentifier(UUID.randomUUID().toString())
                val pending = PendingIntent.getService(context, 0, command,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
                return Notification.Action.Builder(null, title, pending).setAuthenticationRequired(action == ALLOW).build()
            }
            val notice = Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentIntent(PendingIntent.getActivity(context, 0,
                    Intent(context, PcBridgeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
                    PendingIntent.FLAG_IMMUTABLE))
                .setOngoing(true).setLocalOnly(true).setVisibility(Notification.VISIBILITY_SECRET)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            if (status.token != null && !status.confirmation.isNullOrBlank()) {
                notice.setContentTitle("电脑请求确认操作").setContentText(status.confirmation)
                    .setStyle(Notification.BigTextStyle().bigText(status.confirmation))
                val allow = button(ALLOW, "允许本次")
                val deny = button(DENY, "拒绝并停止")
                notice.addAction(allow).addAction(deny).setContentIntent(
                    PhoneConfirmActivity.pending(context, status.token, allow.actionIntent, deny.actionIntent))
            } else {
                notice.setContentTitle("电脑控屏").setContentText(status.progress.ifEmpty { status.summary }).setOnlyAlertOnce(true)
                if (status.task.isNotEmpty()) notice.addAction(button(CANCEL, "停止任务"))
            }
            // Android 14+ permits dismissing some ongoing notifications. Dismissal revokes access.
            val disable = button(DISABLE, "关闭控屏")
            return notice.addAction(disable).setDeleteIntent(disable.actionIntent).build()
        }
    }
}
