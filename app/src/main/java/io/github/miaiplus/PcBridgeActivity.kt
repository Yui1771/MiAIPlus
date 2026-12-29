package io.github.miaiplus

import android.Manifest
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateUtils
import android.view.Display
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
                PcBridgePage()
            }
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val obscured = MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED
        if (PcPairing.isPending() && event.flags and obscured != 0) {
            // Cancel any gesture that started before an overlay appeared, including a covered release.
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    private fun canPair(): Boolean = lifecycle.currentState == Lifecycle.State.RESUMED && hasWindowFocus() &&
        window.decorView.display?.displayId == Display.DEFAULT_DISPLAY &&
        getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false && !BridgeProvider.localBusy()

    @Composable
    private fun PcBridgePage() {
        val request = PcPairing.pending.collectAsStateWithLifecycle().value
        val scope = rememberCoroutineScope()
        var error by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) { withContext(Dispatchers.IO) { PcPairing.load(applicationContext) } }
        if (request == null) {
            BridgeScreen("电脑控屏", { finish() }) {
                BridgeSettings(this, error) { error = it }
            }
            return
        }

        // Keep the prompt in the protected Activity window, not a separate popup window.
        DisposableEffect(window) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            window.setHideOverlayWindows(true)
            onDispose {
                window.setHideOverlayWindows(false)
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
        fun deny() { PcPairing.respond(this, request, false) }
        BackHandler { deny() }
        key(request) {
            BridgeScreen("核对配对码", ::deny) {
                Group {
                    Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(request.code, fontFamily = FontFamily.Monospace, style = MiuixTheme.textStyles.title2)
                        FieldNote("电脑指纹 " + PcPairing.display(request.fingerprint))
                    }
                }
                Hint("请在 90 秒内核对电脑上的配对码。若代码不同或配对并非由你发起，请拒绝。")
                Column(Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    PrimaryButton("一致，允许配对", {
                        if (!canPair()) {
                            error = "请在手机主屏解锁并结束控屏任务后重新配对"
                            deny()
                        } else {
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) { PcPairing.respond(applicationContext, request, true) }
                                error = if (ok) null else "配对失败，请在电脑上重新发起"
                            }
                        }
                    }, Modifier.fillMaxWidth())
                    TextButton("拒绝", ::deny, Modifier.fillMaxWidth())
                }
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

private fun copyClientConfig(context: Context, status: PhoneMcpStatus) {
    val clip = ClipData.newPlainText("MiAIPlus MCP", status.clientConfig())
    clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
}

@Composable
private fun BridgeScreen(title: String, back: () -> Unit, content: @Composable () -> Unit) {
    val scrollBehavior = MiuixScrollBehavior()
    Scaffold(
        contentWindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout),
        topBar = {
            TopAppBar(title = title, scrollBehavior = scrollBehavior, navigationIcon = {
                IconButton(onClick = back, modifier = Modifier.size(48.dp)) {
                    Icon(rememberSymbolPainter(MiuixIcons.Symbol.Back), "返回", Modifier.size(24.dp))
                }
            })
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding), Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 680.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(top = 8.dp, bottom = 24.dp)) { content() }
        }
    }
}

@Composable
private fun BridgeSettings(context: PcBridgeActivity, error: String?, report: (String?) -> Unit) {
    val lifecycle = context.lifecycle
    val status by PcBridgeService.status.collectAsStateWithLifecycle()
    val mcp by PhoneMcpService.status.collectAsStateWithLifecycle()
    var background by remember { mutableStateOf(PcSession.defaultDisplay(context) == "background") }
    var confirm by remember { mutableStateOf(false) }
    var resetToken by remember { mutableStateOf(false) }
    var startAtBoot by remember { mutableStateOf(PhoneMcpAccess(context).startAtBoot) }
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
        else report("请允许通知，以便停止任务和确认操作")
    }
    val requestNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) enable() else report("请在通知设置中允许电脑控屏通知")
    }
    fun openSettings(intent: Intent) {
        report(null)
        try { context.startActivity(intent) }
        catch (_: RuntimeException) { report("无法打开系统设置") }
    }
    val requestMcpNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) PhoneMcpService.start(context) else report("请在通知设置中允许手机 MCP 服务")
    }
    (error ?: status.error ?: mcp.error)?.let { ErrorGroup(it) }
    Group {
        SwitchPreference(title = "允许电脑控屏", checked = status.enabled,
            summary = if (status.enabled) status.summary else "USB 或无线调试",
            onCheckedChange = { enabled ->
                report(null)
                if (enabled) confirm = true else PcBridgeService.disable(context, status)
            })
        if (status.task.isNotEmpty()) ActionRow(title = "停止任务", destructive = true,
            onClick = { PcBridgeService.cancel(context, status) })
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth < 230.dp * LocalDensity.current.fontScale
            OverlayDropdownPreference(title = if (compact) "默认屏幕" else "默认执行屏幕",
                items = listOf("主屏", "后台虚拟屏"), selectedIndex = if (background) 1 else 0,
                summary = "电脑可另选，后台需 Root",
                onSelectedIndexChange = {
                    PcSession.setDefaultDisplay(context, it == 1)
                    background = it == 1
                })
        }
        SwitchPreference(title = "手机 MCP 服务", checked = mcp.enabled,
            summary = if (mcp.enabled) "局域网服务已开启" else "在手机上运行 MCP，无需电脑端脚本",
            onCheckedChange = { enabled ->
                report(null)
                if (enabled) {
                    if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
                        PhoneMcpService.start(context)
                    else requestMcpNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else PhoneMcpService.stop(context)
            })
        SwitchPreference(title = "开机自动开启", checked = startAtBoot,
            summary = "重启手机后自动开启手机 MCP 服务",
            onCheckedChange = {
                PhoneMcpAccess(context).startAtBoot = it
                startAtBoot = it
            })
        if (startAtBoot && Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true))
            ArrowPreference(title = "自启动权限", summary = "需在系统设置中允许 MiAIPlus",
                onClick = { openSettings(Intent("miui.intent.action.OP_AUTO_START")) })
    }
    if (status.enabled) {
        val expiry = remember(status.until) {
            val time = System.currentTimeMillis() + status.until - SystemClock.elapsedRealtime()
            DateUtils.formatDateTime(context, time,
                DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_NO_YEAR)
        }
        Hint("授权至 $expiry，关闭即停止访问")
    }
    Section("电脑连接") {
        Hint("电脑通过 USB 或无线调试连接，并在 adb devices 中显示为 device。开启后即可直接使用，无需额外配对码。")
    }
    if (mcp.enabled) Section("手机 MCP 连接") {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("在 MCP 客户端中添加下面的 Streamable HTTP 地址和请求头。电脑和手机需处于同一局域网。", style = MiuixTheme.textStyles.body2)
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(mcp.endpoint, fontFamily = FontFamily.Monospace, style = MiuixTheme.textStyles.footnote1)
                    Text("Authorization: Bearer ${mcp.token}", fontFamily = FontFamily.Monospace,
                        style = MiuixTheme.textStyles.footnote1)
                }
            }
        }
        ActionRow(title = "复制客户端配置", onClick = { copyClientConfig(context, mcp) })
        ActionRow(title = "重置令牌", destructive = true, onClick = { resetToken = true })
    }
    if (mcp.enabled) Hint("持有令牌的设备可以读取屏幕和操作手机。连接未加密，请仅在可信网络中使用。令牌泄露时请重置。")
    Section("使用条件") {
        BasicComponent(title = "控屏工具", summary = tools)
        ArrowPreference(title = "无障碍服务", summary = if (accessible) "已连接" else "未连接，前往开启",
            onClick = { openSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
        ArrowPreference(title = "通知", summary = if (notifications) "已允许" else "用于停止任务和确认操作",
            onClick = { openSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)) })
    }
    ConfirmDialog(show = resetToken && mcp.enabled, title = "重置令牌？",
        summary = "已连接的客户端会断开，正在执行的任务会停止。之后需要在客户端中填写新令牌。",
        confirm = "重置", onDismiss = { resetToken = false }, onConfirm = {
            resetToken = false
            PhoneMcpService.resetToken(context)
        })
    ConfirmDialog(show = confirm, title = "允许电脑控屏？",
        summary = "已通过 ADB 授权的电脑可读取屏幕和操作手机。本次开机内最多授权 8 小时，关闭会停止访问。",
        confirm = "允许", onDismiss = { confirm = false }, onConfirm = {
            confirm = false
            if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
                enable()
            else requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        })
}
