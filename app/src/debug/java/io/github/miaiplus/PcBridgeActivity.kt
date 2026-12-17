package io.github.miaiplus

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateUtils
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme

class PcBridgeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MiuixTheme(colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                PcBridgePage { finish() }
            }
        }
    }
}

private fun toolSummary(context: Context): String = try {
    val config = Config(Config.prefs(context))
    val plugins = PluginSettings.load(context)
    val foreground = plugins.find(PluginSettings.FOREGROUND_ID).enabled()
    val background = plugins.find(PluginSettings.BACKGROUND_ID).enabled()
    when {
        !config.enabled -> "请在首页的「控屏」中启用控屏工具"
        EtaAgent.controlsScreen(config) -> "请在控屏配置中将动作协议从 Eta 切换为 Phone Use"
        foreground && background -> "前台和后台控屏均已启用"
        foreground -> "仅启用前台控屏"
        background -> "仅启用后台控屏"
        else -> "请在插件页启用前台或后台控屏"
    }
} catch (_: RuntimeException) { "无法读取插件配置" }

@Composable
private fun PcBridgePage(back: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val status by PcBridgeService.status.collectAsStateWithLifecycle()
    var confirm by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notifications by remember { mutableStateOf(false) }
    var accessible by remember { mutableStateOf(false) }
    var tools by remember { mutableStateOf("正在读取…") }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            notifications = PcBridgeService.notificationsEnabled(context)
            accessible = ScreenService.isHealthy()
            tools = withContext(Dispatchers.IO) { toolSummary(context) }
        }
    }
    fun enable() {
        notifications = PcBridgeService.notificationsEnabled(context)
        if (notifications) PcBridgeService.start(context)
        else error = "请允许通知，以便停止任务和确认操作"
    }
    val requestNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) enable() else error = "请在通知设置中允许电脑控屏通知"
    }
    fun openSettings(intent: Intent) {
        error = null
        try { context.startActivity(intent) }
        catch (_: RuntimeException) { error = "无法打开系统设置" }
    }
    val scrollBehavior = MiuixScrollBehavior()
    Scaffold(
        contentWindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout),
        topBar = {
            TopAppBar(title = "电脑控屏", scrollBehavior = scrollBehavior, navigationIcon = {
                IconButton(onClick = back, modifier = Modifier.size(48.dp)) {
                    Icon(rememberSymbolPainter(MiuixIcons.Symbol.Back), "返回", Modifier.size(24.dp))
                }
            })
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding), Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 680.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(top = 8.dp, bottom = 24.dp)) {
                (error ?: status.error)?.let { ErrorGroup(it) }
                Group {
                    SwitchPreference(title = "允许电脑控屏", checked = status.enabled,
                        summary = if (status.enabled) status.summary else "USB 或无线调试",
                        onCheckedChange = { enabled ->
                            error = null
                            if (enabled) confirm = true else PcBridgeService.disable(context, status)
                        })
                    if (status.task.isNotEmpty()) ActionRow(title = "停止任务", destructive = true,
                        onClick = { PcBridgeService.cancel(context, status) })
                }
                if (status.enabled) {
                    val expiry = remember(status.until) {
                        val time = System.currentTimeMillis() + status.until - SystemClock.elapsedRealtime()
                        DateUtils.formatDateTime(context, time,
                            DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_NO_YEAR)
                    }
                    Hint("授权至 $expiry，关闭即撤销")
                }
                Section("使用条件") {
                    BasicComponent(title = "控屏工具", summary = tools)
                    ArrowPreference(title = "无障碍服务", summary = if (accessible) "已连接" else "未连接，前往开启",
                        onClick = { openSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
                    ArrowPreference(title = "通知", summary = if (notifications) "已允许" else "用于停止任务和确认操作",
                        onClick = { openSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)) })
                }
            }
        }
        ConfirmDialog(show = confirm, title = "允许电脑控屏？",
            summary = "已获 USB 或无线调试授权的电脑可读取屏幕和操作手机。授权在本次开机内有效 8 小时，覆盖安装后可恢复，关闭即撤销。",
            confirm = "允许", onDismiss = { confirm = false }, onConfirm = {
                confirm = false
                if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
                    enable()
                else requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            })
    }
}
