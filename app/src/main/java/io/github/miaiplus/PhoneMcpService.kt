package io.github.miaiplus

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Bundle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.UUID

internal data class PhoneMcpStatus(
    val enabled: Boolean = false,
    val endpoint: String = "",
    val token: String = "",
    val task: String = "",
    val confirmationToken: String? = null,
    val confirmation: String? = null,
    val error: String? = null,
) {
    /** Ready to paste into clients that accept URL based MCP servers. */
    fun clientConfig(): String {
        val headers = JSONObject().put("Authorization", "Bearer $token")
        val server = JSONObject().put("type", "http").put("url", endpoint).put("headers", headers)
        return JSONObject().put("mcpServers", JSONObject().put("miaiplus", server)).toString(2).replace("\\/", "/")
    }
}

/** Clients are configured once, so the address and token stay the same until the user resets the token. */
internal class PhoneMcpAccess(context: Context) {
    private val preferences = context.getSharedPreferences("phone_mcp", Context.MODE_PRIVATE)

    fun token(): String = preferences.getString(TOKEN, null) ?: reset()

    fun reset(): String = PhoneMcpHttpServer.newToken().also { token ->
        check(preferences.edit().putString(TOKEN, token).commit()) { "token write failed" }
    }

    var startAtBoot: Boolean
        get() = preferences.getBoolean(START_AT_BOOT, false)
        set(value) = preferences.edit().putBoolean(START_AT_BOOT, value).apply()

    companion object {
        const val PORT = 28765
        private const val START_AT_BOOT = "start_at_boot"
        private const val TOKEN = "token"
    }
}

class PhoneMcpBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && PhoneMcpAccess(context).startAtBoot)
            PhoneMcpService.start(context)
    }
}

class PhoneMcpService : Service() {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val instance = UUID.randomUUID().toString()
    private var server: PhoneMcpHttpServer? = null
    private var monitor: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ENABLE -> if (server == null) startServer()
            DISABLE -> stopServer()
            RESET -> resetToken()
            ALLOW, DENY, CANCEL -> handleCommand(intent)
            else -> if (server == null) stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun startServer() {
        try {
            // Android kills the app if a service started with startForegroundService() stops before this call.
            startForeground(NOTIFICATION_ID, notification(this, PhoneMcpStatus()))
            if (!notificationsEnabled(this)) return stopServer("请允许通知后再开启手机 MCP 服务")
            val token = PhoneMcpAccess(this).token()
            val created = PhoneMcpHttpServer(applicationContext, token, PhoneMcpAccess.PORT) {
                current.value.enabled && server != null
            }
            server = created
            created.start()
            val next = PhoneMcpStatus(true, created.endpoint(), token)
            current.value = next
            startForeground(NOTIFICATION_ID, notification(this, next))
            monitor = scope.launch { monitor(created) }
        } catch (_: Exception) {
            stopServer("手机 MCP 服务启动失败，请检查局域网权限")
        }
    }

    private fun resetToken() {
        if (server == null) return stopSelf()
        try { PhoneMcpAccess(this).reset() }
        catch (_: IllegalStateException) { return stopServer("无法重置令牌，手机 MCP 服务已关闭") }
        closeServer()
        startServer()
    }

    private fun closeServer() {
        server?.close()
        server = null
        monitor?.cancel()
        monitor = null
    }

    private fun stopServer(error: String? = null) {
        closeServer()
        current.value = PhoneMcpStatus(error = error)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        server?.close()
        server = null
        scope.cancel()
        // Keep the reason for a failed start visible after the service is gone.
        current.value = PhoneMcpStatus(error = current.value.error)
        super.onDestroy()
    }

    private suspend fun monitor(active: PhoneMcpHttpServer) {
        while (currentCoroutineContext().isActive && server === active) {
            val task = active.taskId()
            val state = if (task.isEmpty()) null else contentResolver.call(BridgeProvider.URI, "screen_state", task, null)
            val next = current.value.copy(endpoint = active.endpoint(), task = task,
                confirmationToken = state?.getString("action_confirmation"),
                confirmation = state?.getString("confirmation_message"))
            if (next != current.value) {
                current.value = next
                startForeground(NOTIFICATION_ID, notification(this, next))
            }
            delay(if (task.isEmpty()) 1000 else 250)
        }
    }

    private fun handleCommand(intent: Intent) {
        val state = current.value
        if (!state.enabled || intent.getStringExtra("instance") != instance) return
        val task = intent.getStringExtra("task") ?: return
        if (task.isEmpty() || task != state.task || server?.taskId() != task) return
        if (intent.action == CANCEL) {
            server?.cancel(task)
            return
        }
        val token = state.confirmationToken ?: return
        if (token != intent.getStringExtra("token")) return
        val allow = intent.action == ALLOW
        if (allow && getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false) {
            // The monitor posts the request again with fresh one-shot buttons for use after unlock.
            current.value = state.copy(confirmationToken = null, confirmation = null)
            return
        }
        val answer = Bundle().apply { putString("token", token); putBoolean("allow", allow) }
        try { contentResolver.call(BridgeProvider.URI, "action_confirmation", task, answer) }
        catch (_: RuntimeException) { stopServer() }
    }

    internal fun notification(context: Context, state: PhoneMcpStatus): Notification {
        fun button(action: String, title: String): Notification.Action {
            // PendingIntent equality ignores extras, so each button needs its own identifier.
            val intent = Intent(context, PhoneMcpService::class.java).setAction(action)
                .putExtra("instance", instance).putExtra("task", state.task)
                .putExtra("token", state.confirmationToken).setIdentifier(UUID.randomUUID().toString())
            val pending = PendingIntent.getService(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
            return Notification.Action.Builder(null, title, pending).setAuthenticationRequired(action == ALLOW).build()
        }
        val notice = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(PendingIntent.getActivity(context, 0,
                Intent(context, PcBridgeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true).setLocalOnly(true).setVisibility(Notification.VISIBILITY_SECRET)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (state.confirmationToken != null && !state.confirmation.isNullOrBlank()) {
            notice.setContentTitle("手机 MCP 请求确认操作").setContentText(state.confirmation)
                .setStyle(Notification.BigTextStyle().bigText(state.confirmation))
            val allow = button(ALLOW, "允许本次")
            val deny = button(DENY, "拒绝并停止")
            notice.addAction(allow).addAction(deny).setContentIntent(
                PhoneConfirmActivity.pending(context, state.confirmationToken, allow.actionIntent, deny.actionIntent))
        } else {
            notice.setContentTitle("手机 MCP 服务").setOnlyAlertOnce(true)
                .setContentText(if (state.task.isNotEmpty()) "正在控屏" else state.endpoint.ifEmpty { "正在启动" })
            if (state.task.isNotEmpty()) notice.addAction(button(CANCEL, "停止任务"))
        }
        // Android 14+ permits dismissing some ongoing notifications. Dismissal turns the service off.
        val disable = button(DISABLE, "关闭服务")
        return notice.addAction(disable).setDeleteIntent(disable.actionIntent).build()
    }

    private fun notificationsEnabled(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
            (context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true)

    internal companion object {
        private const val CHANNEL = "phone_mcp"
        private const val NOTIFICATION_ID = 0x504d4350
        private const val ENABLE = "enable"
        private const val DISABLE = "disable"
        private const val RESET = "reset"
        private const val ALLOW = "allow"
        private const val DENY = "deny"
        private const val CANCEL = "cancel"
        private val current = MutableStateFlow(PhoneMcpStatus())
        val status = current.asStateFlow()

        fun start(context: Context): Boolean {
            try {
                val manager = context.getSystemService(NotificationManager::class.java)
                manager?.createNotificationChannel(NotificationChannel(CHANNEL, "手机 MCP 服务", NotificationManager.IMPORTANCE_DEFAULT))
                context.startForegroundService(Intent(context, PhoneMcpService::class.java).setAction(ENABLE))
                return true
            } catch (_: ForegroundServiceStartNotAllowedException) {
                current.value = PhoneMcpStatus(error = "请在手机上打开 MiAIPlus 后再开启服务")
                return false
            } catch (_: RuntimeException) {
                current.value = PhoneMcpStatus(error = "无法启动手机 MCP 服务")
                return false
            }
        }

        /** Disconnects every client and ends its task. */
        fun resetToken(context: Context) {
            context.startService(Intent(context, PhoneMcpService::class.java).setAction(RESET))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, PhoneMcpService::class.java).setAction(DISABLE))
        }
    }
}
