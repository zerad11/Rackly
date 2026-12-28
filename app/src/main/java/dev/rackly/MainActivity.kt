package dev.rackly

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import dev.rackly.ui.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rackly.data.Server
import dev.rackly.ssh.Connector
import dev.rackly.ssh.Vpn
import dev.rackly.ui.AppTheme
import dev.rackly.ui.EditServerScreen
import dev.rackly.ui.LocalVpnPermission
import dev.rackly.ui.ServerListScreen
import dev.rackly.term.Terminals
import dev.rackly.ui.ServerScreen
import dev.rackly.ui.ShortcutsScreen
import dev.rackly.ui.VncMiniPlayer
import dev.rackly.ui.VncView
import dev.rackly.ui.enterVncPip
import dev.rackly.vnc.Vnc
import androidx.fragment.app.FragmentActivity
import dev.rackly.data.Settings as AppSettings
import dev.rackly.ui.Auth
import dev.rackly.monitor.AppState
import androidx.lifecycle.lifecycleScope
import dev.rackly.monitor.Monitor
import dev.rackly.monitor.Widget
import dev.rackly.ui.LockScreen
import dev.rackly.ui.SettingsScreen
import dev.rackly.ui.ClustersScreen
import dev.rackly.ui.ClusterScreen
import dev.rackly.ui.TAB_SCREEN
import kotlinx.coroutines.launch

private sealed interface Screen {
    data object Home : Screen
    data class Edit(val id: String?) : Screen
    data class Dash(val id: String, val tab: Int = 0) : Screen
    /** serverId != null — шорткаты запускаются на этом сервере. */
    data class Shortcuts(val serverId: String?) : Screen
    data object Settings : Screen
    data object Clusters : Screen
    data class Cluster(val id: String) : Screen
    data class Board(val id: String) : Screen
    data class Mcp(val serverId: String) : Screen
    data class Tool(val name: String) : Screen
    data class Pod(val clusterId: String, val namespace: String, val pod: String, val container: String? = null, val tab: Int = 1) : Screen
}

class MainActivity : FragmentActivity() {
    /** Экран заблокирован до подтверждения отпечатком/PIN. */
    private var locked by mutableStateOf(false)
    /** Сервер из ярлыка на иконке приложения. */
    private var openServer by mutableStateOf<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra("server")?.let { openServer = it }
    }

    /** Ярлыки на иконке: до 4 серверов (долгое нажатие на Rackly). */
    private fun updateShortcuts(servers: List<Server>) = runCatching {
        val list = servers.filter { !it.isDemo }.take(4).mapIndexed { i, s ->
            androidx.core.content.pm.ShortcutInfoCompat.Builder(this, "srv-${s.id}")
                .setShortLabel(s.name.take(24)).setLongLabel(s.name)
                .setIcon(androidx.core.graphics.drawable.IconCompat.createWithResource(this, R.mipmap.ic_launcher))
                .setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra("server", s.id).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
                .setRank(i).build()
        }
        androidx.core.content.pm.ShortcutManagerCompat.setDynamicShortcuts(this, list)
    }
    private var stoppedAt = 0L
    /** Приложение свёрнуто в окно «картинка в картинке» — показываем только VNC. */
    private var inPip by mutableStateOf(false)
    private var leftPip = false

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Свернули приложение во время VNC — картинка продолжает идти в маленьком окне
        if (Vnc.isConnected) enterVncPip(this)
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        if (!isInPictureInPictureMode) leftPip = true
    }

    override fun onResume() {
        super.onResume()
        leftPip = false
    }

    override fun onStart() {
        super.onStart()
        AppState.foreground = true
        dev.rackly.ssh.KeepConnectedService.onAppForeground(applicationContext)
        // Вернулись в приложение больше чем через минуту — снова спросить отпечаток
        if (AppSettings.lock.value && stoppedAt != 0L && System.currentTimeMillis() - stoppedAt >= AppSettings.lockAfter.value * 1000L) locked = true
        stoppedAt = 0L
    }

    override fun onStop() {
        super.onStop()
        AppState.foreground = false
        dev.rackly.ssh.KeepConnectedService.onAppBackground(applicationContext)
        Widget.update(applicationContext)
        if (!inPip) stoppedAt = System.currentTimeMillis()
        // Окно «картинка в картинке» закрыли крестиком — отключаем VNC
        if (leftPip) {
            leftPip = false
            Vnc.disconnect()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as App
        val store = app.store
        locked = AppSettings.lock.value && Auth.available(this)
        intent?.getStringExtra("server")?.let { openServer = it }
        lifecycleScope.launch { store.servers.collect { updateShortcuts(it) } }
        // Запрет скриншотов и превью в «недавних» — по настройке
        lifecycleScope.launch {
            AppSettings.secure.collect { on ->
                if (on) window.setFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE, android.view.WindowManager.LayoutParams.FLAG_SECURE)
                else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            }
        }

        setContent {
            AppTheme {
                val servers by store.servers.collectAsStateWithLifecycle()
                val vpnState by Vpn.state.collectAsStateWithLifecycle()
                val scope = rememberCoroutineScope()
                var stack by remember { mutableStateOf(listOf<Screen>(Screen.Home)) }
                val push: (Screen) -> Unit = { stack = stack + it }
                val pop: () -> Unit = { stack = stack.dropLast(1) }

                // Системный диалог «Разрешить VPN?» — нужен один раз для встроенного WireGuard
                var afterVpn by remember { mutableStateOf<(() -> Unit)?>(null) }
                val vpnLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
                    if (r.resultCode == Activity.RESULT_OK) afterVpn?.invoke()
                    afterVpn = null
                }
                val requestVpn: (Intent, () -> Unit) -> Unit = { intent, then ->
                    afterVpn = then
                    vpnLauncher.launch(intent)
                }

                // Открыть сервер из ярлыка
                LaunchedEffect(openServer, servers) {
                    val id = openServer ?: return@LaunchedEffect
                    if (servers.any { it.id == id }) { stack = listOf(Screen.Home, Screen.Dash(id)); openServer = null }
                }

                // Нижние вкладки главного экрана: Серверы, Kubernetes, Пульт
                var homeTab by rememberSaveable { mutableIntStateOf(0) }
                BackHandler(enabled = stack.size > 1) { pop() }
                BackHandler(enabled = stack.size == 1 && homeTab != 0) { homeTab = 0 }

                // Приложение падало в прошлый раз — покажем, что случилось, чтобы это можно было прислать
                var crash by remember { mutableStateOf(runCatching { app.crashFile.takeIf { it.exists() }?.readText() }.getOrNull()) }
                crash?.let { text ->
                    val clipboard = LocalClipboardManager.current
                    AlertDialog(
                        onDismissRequest = { crash = null; app.crashFile.delete() },
                        title = { Text("Rackly завершился с ошибкой") },
                        text = {
                            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                                Text("Скопируйте текст и пришлите его — так ошибку можно быстро исправить.")
                                Spacer(Modifier.height(8.dp))
                                Text(text, fontFamily = FontFamily.Monospace, fontSize = 10.sp)
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { clipboard.setText(AnnotatedString(text)); crash = null; app.crashFile.delete() }) { Text("Копировать") }
                        },
                        dismissButton = { TextButton(onClick = { crash = null; app.crashFile.delete() }) { Text("Закрыть") } },
                    )
                }

                if (!inPip && !locked) dev.rackly.ui.UpdateHost()

                if (inPip) {
                    VncView(Modifier.fillMaxSize(), interactive = false)
                } else if (locked) {
                    LockScreen(onUnlock = {
                        scope.launch {
                            if (!Auth.available(this@MainActivity) ||
                                Auth.authenticate(this@MainActivity, "Rackly", "Подтвердите, что это вы")
                            ) locked = false
                        }
                    })
                } else CompositionLocalProvider(LocalVpnPermission provides requestVpn) {
                  Box(Modifier.fillMaxSize()) {
                    val top = stack.last()
                    key(top) {
                        // Список серверов: на главном экране и слева на планшете
                        val listPane: @Composable ((Server) -> Unit) -> Unit = { open ->
                            ServerListScreen(
                                servers = servers,
                                onOpen = open,
                                onEdit = { push(Screen.Edit(it.id)) },
                                onAdd = { push(Screen.Edit(null)) },
                                onAddDemo = {
                                    val demo = Server.demo()
                                    store.upsert(demo)
                                    push(Screen.Dash(demo.id))
                                },
                                onShortcuts = { push(Screen.Shortcuts(null)) },
                                onSettings = { push(Screen.Settings) },
                                onClusters = { homeTab = 1 },
                                vpnActive = vpnState.any,
                                onVpnOff = { Vpn.down(applicationContext) },
                                onTool = { push(Screen.Tool(it)) },
                            )
                        }
                        val wide = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 840
                        when (top) {
                            Screen.Home -> dev.rackly.ui.HomeTabs(tab = homeTab, onTab = { homeTab = it }) { tab ->
                                when (tab) {
                                    0 -> listPane { push(Screen.Dash(it.id)) }
                                    1 -> ClustersScreen(
                                        store = app.clusters,
                                        servers = servers,
                                        onOpen = { push(Screen.Cluster(it.id)) },
                                        onBack = null,
                                    )
                                    else -> dev.rackly.ui.PultHome(app.pult, servers, onOpen = { push(Screen.Board(it.id)) })
                                }
                            }

                            is Screen.Board -> dev.rackly.ui.BoardScreen(app.pult, top.id, servers, onBack = pop)

                            is Screen.Edit -> {
                                val initial = top.id?.let { store.get(it) }
                                EditServerScreen(
                                    initial = initial,
                                    onSave = {
                                        Connector.close(it.id)
                                        Terminals.close(it.id)
                                        store.upsert(it)
                                        pop()
                                    },
                                    onDelete = if (initial == null) null else ({
                                        Connector.close(initial.id)
                                        Terminals.close(initial.id)
                                        if (Vnc.serverId.value == initial.id) Vnc.disconnect()
                                        Vpn.down(initial.id)
                                        store.delete(initial.id)
                                        Monitor.forget(applicationContext, initial.id)
                                        stack = listOf(Screen.Home)
                                    }),
                                    onBack = pop,
                                )
                            }

                            is Screen.Dash -> {
                                val server = servers.firstOrNull { it.id == top.id }
                                if (server == null) {
                                    LaunchedEffect(Unit) { pop() }
                                } else {
                                    if (wide) androidx.compose.foundation.layout.Row(Modifier.fillMaxSize()) {
                                        androidx.compose.foundation.layout.Box(Modifier.width(380.dp).fillMaxHeight()) {
                                            listPane { picked -> stack = stack.dropLastWhile { it is Screen.Dash } + Screen.Dash(picked.id) }
                                        }
                                        androidx.compose.material3.VerticalDivider()
                                        androidx.compose.foundation.layout.Box(Modifier.weight(1f).fillMaxHeight()) {
                                            androidx.compose.runtime.key(server.id) {
                                                ServerScreen(
                                                    server = server,
                                                    shortcuts = app.shortcuts,
                                                    scenarios = app.scenarios,
                                                    initialTab = top.tab,
                                                    onBack = pop,
                                                    onEdit = { push(Screen.Edit(server.id)) },
                                                    onShortcuts = { push(Screen.Shortcuts(server.id)) },
                                                    onClaude = { push(Screen.Mcp(server.id)) },
                                                )
                                            }
                                        }
                                    } else ServerScreen(
                                        server = server,
                                        shortcuts = app.shortcuts,
                                        scenarios = app.scenarios,
                                        initialTab = top.tab,
                                        onBack = pop,
                                        onEdit = { push(Screen.Edit(server.id)) },
                                        onShortcuts = { push(Screen.Shortcuts(server.id)) },
                                        onClaude = { push(Screen.Mcp(server.id)) },
                                    )
                                }
                            }

                            is Screen.Shortcuts -> ShortcutsScreen(
                                store = app.shortcuts,
                                servers = servers,
                                fixedServer = top.serverId?.let { id -> servers.firstOrNull { it.id == id } },
                                onBack = pop,
                            )

                            is Screen.Tool -> when (top.name) {
                                "cloud" -> dev.rackly.ui.CloudScreen(servers, onBack = pop)
                                "updates" -> dev.rackly.ui.UpdatesScreen(servers, onBack = pop)
                                "certs" -> dev.rackly.ui.CertsScreen(servers, onBack = pop)
                                else -> dev.rackly.ui.FleetLogsScreen(servers, onBack = pop)
                            }

                            is Screen.Mcp -> {
                                val server = servers.firstOrNull { it.id == top.serverId }
                                if (server == null) LaunchedEffect(Unit) { pop() }
                                else dev.rackly.ui.McpScreen(server, servers, onBack = pop)
                            }

                            Screen.Settings -> SettingsScreen(onBack = pop)

                            Screen.Clusters -> ClustersScreen(
                                store = app.clusters,
                                servers = servers,
                                onOpen = { push(Screen.Cluster(it.id)) },
                                onBack = pop,
                            )

                            is Screen.Cluster -> {
                                val c = app.clusters.get(top.id)
                                if (c == null) LaunchedEffect(Unit) { pop() }
                                else ClusterScreen(
                                    cluster = c,
                                    via = c.viaServerId?.let { id -> servers.firstOrNull { it.id == id } },
                                    onBack = pop,
                                    onOpenPod = { ns, pod, container, tab -> push(Screen.Pod(c.id, ns, pod, container, tab)) },
                                )
                            }

                            is Screen.Pod -> {
                                val c = app.clusters.get(top.clusterId)
                                if (c == null) LaunchedEffect(Unit) { pop() }
                                else androidx.compose.runtime.key(top) {
                                    dev.rackly.ui.PodScreen(
                                        cluster = c,
                                        via = c.viaServerId?.let { id -> servers.firstOrNull { it.id == id } },
                                        namespace = top.namespace,
                                        pod = top.pod,
                                        initialContainer = top.container,
                                        initialTab = top.tab,
                                        shortcuts = app.shortcuts,
                                        scenarios = app.scenarios,
                                        onBack = pop,
                                    )
                                }
                            }
                        }
                    }
                    // Мини-окно VNC поверх всех экранов (кроме самой вкладки VNC)
                    VncMiniPlayer(onOpen = { id ->
                        // VNC пода: id = "pod:кластер/namespace/под/контейнер"
                        if (id.startsWith("pod:")) {
                            val p = id.removePrefix("pod:").split('/')
                            if (p.size >= 3) push(Screen.Pod(p[0], p[1], p[2], p.getOrNull(3)?.ifEmpty { null }, dev.rackly.ui.POD_TAB_SCREEN))
                        } else push(Screen.Dash(id, tab = TAB_SCREEN))
                    })
                  }
                }
            }
        }
    }
}
