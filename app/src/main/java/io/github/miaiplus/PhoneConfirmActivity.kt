package io.github.miaiplus

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.UUID
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme

/**
 * Answers one pending action when the notification is tapped, because HyperOS hides notification buttons.
 * It only relays the notification's own one-shot commands; the service still checks the task and token.
 */
class PhoneConfirmActivity : ComponentActivity() {
    private var answer: PendingIntent? = null
    private var closing by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.setHideOverlayWindows(true)
        window.decorView.filterTouchesWhenObscured = true
        val token = intent.getStringExtra(TOKEN)
        setContent {
            val mcp by PhoneMcpService.status.collectAsStateWithLifecycle()
            val pc by PcBridgeService.status.collectAsStateWithLifecycle()
            val message = when (token) {
                null -> null
                mcp.confirmationToken -> mcp.confirmation
                pc.token -> pc.confirmation
                else -> null
            }
            LaunchedEffect(message) { if (message == null) finish() }
            MiuixTheme(colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Scaffold(containerColor = Color.Transparent) {
                    ConfirmDialog(show = message != null && !closing, title = "允许本次操作？", summary = message,
                        confirm = "允许本次", onDismiss = { close(null) }, onConfirm = { close(ALLOW) },
                        alternative = "拒绝并停止", onAlternative = { close(DENY) })
                }
            }
        }
    }

    private fun close(command: String?) {
        if (closing) return
        closing = true
        answer = command?.let { intent.getParcelableExtra(it, PendingIntent::class.java) }
        finish()
    }

    /** The action runs against the page underneath, so answer only after this window is gone. */
    override fun onStop() {
        super.onStop()
        if (!isFinishing) return
        try { answer?.send() } catch (_: PendingIntent.CanceledException) { }
        answer = null
    }

    internal companion object {
        private const val TOKEN = "token"
        private const val ALLOW = "allow"
        private const val DENY = "deny"

        fun pending(context: Context, token: String, allow: PendingIntent, deny: PendingIntent): PendingIntent =
            PendingIntent.getActivity(context, 0, Intent(context, PhoneConfirmActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).setIdentifier(UUID.randomUUID().toString())
                .putExtra(TOKEN, token).putExtra(ALLOW, allow).putExtra(DENY, deny), PendingIntent.FLAG_IMMUTABLE)
    }
}
