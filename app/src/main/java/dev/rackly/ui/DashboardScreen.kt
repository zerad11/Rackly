package dev.rackly.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import dev.rackly.ui.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.rackly.R
import dev.rackly.data.Server
import dev.rackly.data.ShortcutStore
import dev.rackly.ssh.Disk
import dev.rackly.ssh.NetIface
import dev.rackly.ssh.Proc
import dev.rackly.ssh.Stats
import dev.rackly.ssh.WgState
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val QUICK = listOf(
    "uptime",
    "free -h",
    "df -h",
    "systemctl --failed",
    "sudo -n wg show",
    "journalctl -p err -n 30 --no-pager",
    "apt list --upgradable 2>/dev/null",
    "docker ps",
    "ss -tulpn",
)

/** Номер вкладки «Экран» (VNC и веб-панели). */
const val TAB_SCREEN = 5

/**
 * Экран сервера: вкладки «Монитор», «Терминал», «VNC».
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ServerScreen(
    server: Server,
    shortcuts: ShortcutStore,
    scenarios: ShortcutStore,
    initialTab: Int,
    onBack: () -> Unit,
    onEdit: () -> Unit,
    onShortcuts: () -> Unit,
    onClaude: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val script = remember { ctx.resources.openRawResource(R.raw.stats).bufferedReader().use { it.readText() } }
    val c = remember(server) { DashboardController(ctx.applicationContext, server, script) }
    val target = remember(server) { dev.rackly.target.ServerTarget(server) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var tab by rememberSaveable(server.id) { mutableIntStateOf(initialTab) }

    // Статистику опрашиваем, только пока открыт «Монитор» и приложение на экране
    LaunchedEffect(c, c.generation, tab) {
        if (tab == 0) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { c.pollLoop() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(server.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            (c.stats?.os?.takeIf { it.isNotEmpty() } ?: server.address) +
                                if (server.usesVpn) " · ${server.vpnLabel}" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад") }
                },
                actions = {
                    val cloudVm = remember(server) { (ctx.applicationContext as dev.rackly.App).cloud.linkFor(server.id, server.host, server.name) }
                    var vmOpen by remember { mutableStateOf(false) }
                    if (cloudVm != null) IconButton(onClick = { vmOpen = true }) { Text("☁", style = MaterialTheme.typography.titleLarge) }
                    if (vmOpen && cloudVm != null) VmSheet(cloudVm, listOf(server), onDismiss = { vmOpen = false })
                    if (!server.isDemo) IconButton(onClick = onClaude) { Text("✦", style = MaterialTheme.typography.titleLarge) }
                    IconButton(onClick = onShortcuts) { Icon(Icons.Filled.Star, contentDescription = "Шорткаты") }
                    IconButton(onClick = onEdit) { Icon(Icons.Filled.Edit, contentDescription = "Изменить") }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                listOf("Монитор", "Терминал", "Сценарии", "Файлы", "Сервисы", "Экран").forEachIndexed { i, label ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = {
                            Text(
                                when (i) { 0 -> "◔"; 1 -> ">_"; 2 -> "▶"; 3 -> "▤"; 4 -> "⚙"; else -> "▣" },
                                fontFamily = Mono,
                                fontWeight = FontWeight.Bold,
                            )
                        },
                        label = { Text(label, maxLines = 1, fontSize = 10.sp) },
                        alwaysShowLabel = true,
                    )
                }
            }
        },
    ) { pad ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(pad)
                .consumeWindowInsets(pad)
                .imePadding()
        ) {
            when (tab) {
                0 -> MonitorTab(c, server)
                1 -> TerminalTab(target, shortcuts)
                2 -> ScenariosTab(target, scenarios)
                3 -> FilesTab(target)
                4 -> ServicesTab(server)
                else -> ScreenTab(target)
            }
        }
    }
}

@Composable
private fun MonitorTab(c: DashboardController, server: Server) {
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        c.error?.let { err -> item { ErrorCard(err, c) } }
        val st = c.stats
        if (st == null) {
            if (c.connecting) item {
                Row(Modifier.fillMaxWidth().padding(24.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(12.dp))
                    Text("Подключение к ${server.address}…")
                }
            }
        } else {
            item { CpuCard(st, c.cpuHist) }
            item { MemoryCard(st) }
            if (st.disks.isNotEmpty()) item { DisksCard(st.disks) }
            if (!server.isDemo) item { HistoryCard(server) }
            item { NetCard(st.net, c.rxHist, c.txHist) }
            item { WireGuardCard(st.wg, st.serverTime) }
            if (st.procs.isNotEmpty()) item { ProcsCard(st.procs) }
            item { SystemCard(st) }
        }
        item { CommandCard(c) }
    }
}

@Composable
private fun ErrorCard(message: String, c: DashboardController) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(message, color = MaterialTheme.colorScheme.onErrorContainer)
            val fp = c.hostKeyChanged
            val vpnIntent = c.vpnIntent
            if (vpnIntent != null) {
                val requestVpn = LocalVpnPermission.current
                Button(onClick = { requestVpn(vpnIntent) { c.retry() } }) { Text("Разрешить VPN") }
            } else if (fp != null) {
                Text(
                    "Новый отпечаток: $fp\nСверьте на сервере: ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = Mono,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Button(onClick = c::trustNewKey) { Text("Доверять новому ключу") }
            } else if (c.paused) {
                Button(onClick = c::retry) { Text("Повторить") }
            } else {
                Text("Переподключаюсь…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }
    }
}

@Composable
private fun CpuCard(st: Stats, hist: List<Float>) {
    SectionCard(
        "Процессор",
        trailing = { Text("${st.cpu.roundToInt()}%", style = MaterialTheme.typography.headlineSmall, color = levelColor(st.cpu.toFloat() / 100f)) },
    ) {
        Sparkline(listOf(hist to MaterialTheme.colorScheme.primary), maxValue = 100f)
        Text(
            "Нагрузка: ${st.load.joinToString(" · ") { fmtNum(it) }}" + if (st.cores > 0) "   ядер: ${st.cores}" else "",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MemoryCard(st: Stats) {
    SectionCard("Память") {
        val used = (st.memTotal - st.memAvailable).coerceAtLeast(0L)
        UsageBar("ОЗУ", if (st.memTotal > 0) used.toFloat() / st.memTotal else 0f, "${fmtBytes(used)} / ${fmtBytes(st.memTotal)}")
        if (st.swapTotal > 0) {
            val swapUsed = (st.swapTotal - st.swapFree).coerceAtLeast(0L)
            UsageBar("Swap", swapUsed.toFloat() / st.swapTotal, "${fmtBytes(swapUsed)} / ${fmtBytes(st.swapTotal)}")
        }
    }
}

@Composable
private fun DisksCard(disks: List<Disk>) {
    SectionCard("Диски") {
        disks.forEach { d ->
            UsageBar(d.mount, d.fraction, "${fmtBytes(d.used)} / ${fmtBytes(d.total)}")
        }
    }
}

@Composable
private fun NetCard(net: List<NetIface>, rx: List<Float>, tx: List<Float>) {
    val rxColor = MaterialTheme.colorScheme.primary
    val txColor = MaterialTheme.colorScheme.tertiary
    SectionCard("Сеть") {
        Row {
            Text("↓ ${fmtRate(net.sumOf { it.rxRate })}", color = rxColor, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Text("↑ ${fmtRate(net.sumOf { it.txRate })}", color = txColor, style = MaterialTheme.typography.titleSmall)
        }
        Sparkline(listOf(rx to rxColor, tx to txColor))
        net.take(6).forEach { n ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(n.name, fontFamily = Mono, style = MaterialTheme.typography.bodySmall, maxLines = 1, modifier = Modifier.weight(1f))
                Text(
                    "↓${fmtRate(n.rxRate)} ↑${fmtRate(n.txRate)}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(
                "всего: ↓${fmtBytes(n.rxTotal)} ↑${fmtBytes(n.txTotal)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun WireGuardCard(wg: WgState, now: Long) {
    SectionCard("WireGuard") {
        when (wg) {
            WgState.NotInstalled -> Hint("wg не установлен на сервере.")
            WgState.NoAccess -> Hint(
                "Нет прав на `wg show`. Подключайтесь под root или добавьте в sudoers:\n" +
                    "ВАШ_ЮЗЕР ALL=(root) NOPASSWD: /usr/bin/wg show *"
            )
            is WgState.Ok -> {
                if (wg.ifaces.isEmpty()) Hint("Нет поднятых интерфейсов.")
                wg.ifaces.forEachIndexed { idx, iface ->
                    if (idx > 0) HorizontalDivider()
                    Text("${iface.name} · порт ${iface.listenPort} · пиров: ${iface.peers.size}", style = MaterialTheme.typography.titleSmall)
                    iface.peers.forEach { p ->
                        val age = if (p.handshake > 0) now - p.handshake else Long.MAX_VALUE
                        // WireGuard обновляет рукопожатие раз в ~2 мин, пока есть трафик
                        val online = age < 180
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    Modifier.size(8.dp).background(
                                        if (online) Good else MaterialTheme.colorScheme.outline,
                                        CircleShape,
                                    )
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(shortKey(p.publicKey), fontFamily = Mono, style = MaterialTheme.typography.bodyMedium)
                            }
                            Text(
                                "${p.allowedIps} · ${p.endpoint}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                (if (p.handshake > 0) "рукопожатие ${fmtAgo(age.coerceAtLeast(0L))}" else "ни разу не подключался") +
                                    " · ↓${fmtBytes(p.rx)} ↑${fmtBytes(p.tx)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun shortKey(k: String) = if (k.length > 16) k.take(8) + "…" + k.takeLast(6) else k

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun ProcsCard(procs: List<Proc>) {
    SectionCard("Процессы") {
        Row {
            Text("имя", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
            Text("CPU %", style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(56.dp))
            Text("RAM %", style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(56.dp))
        }
        procs.forEach { p ->
            Row {
                Text(p.name, fontFamily = Mono, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(fmtPct(p.cpu), fontFamily = Mono, style = MaterialTheme.typography.bodySmall, modifier = Modifier.width(56.dp))
                Text(fmtPct(p.mem), fontFamily = Mono, style = MaterialTheme.typography.bodySmall, modifier = Modifier.width(56.dp))
            }
        }
    }
}

private fun fmtPct(v: Double) = if (v >= 10) v.roundToInt().toString() else "%.1f".format(java.util.Locale.US, v)

@Composable
private fun SystemCard(st: Stats) {
    SectionCard("Система") {
        InfoRow("Хост", st.hostname)
        InfoRow("ОС", st.os)
        InfoRow("Ядро", st.kernel)
        InfoRow("Аптайм", fmtDuration(st.uptimeSec))
    }
}

@Composable
private fun CommandCard(c: DashboardController) {
    var cmd by rememberSaveable { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val runIt = { scope.launch { c.run(cmd.trim()) }; Unit }

    SectionCard("Команда") {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(QUICK) { q ->
                AssistChip(onClick = { cmd = q }, label = { Text(q, fontFamily = Mono, maxLines = 1) })
            }
        }
        OutlinedTextField(
            value = cmd,
            onValueChange = { cmd = it },
            singleLine = true,
            placeholder = { Text("systemctl restart nginx", fontFamily = Mono) },
            textStyle = TextStyle(fontFamily = Mono, fontSize = 14.sp),
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Ascii,
                imeAction = ImeAction.Go,
            ),
            keyboardActions = KeyboardActions(onGo = { runIt() }),
            trailingIcon = {
                if (c.cmdRunning) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                else IconButton(onClick = runIt, enabled = cmd.isNotBlank()) { Icon(Icons.Filled.PlayArrow, contentDescription = "Выполнить") }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Hint("Таймаут 2 мин. sudo работает только без пароля (sudo -n). Свои кнопки — в шорткатах ★.")
        c.cmdOutput?.let { out ->
            Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
                Box(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    SelectionContainer {
                        Text(
                            out,
                            fontFamily = Mono,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(10.dp),
                        )
                    }
                }
            }
        }
    }
}


/** История за 7 дней: CPU, память и диск + прогноз заполнения диска. */
@Composable
private fun HistoryCard(server: Server) {
    val ctx = LocalContext.current
    val points = remember(server.id) { dev.rackly.monitor.MetricsHistory.read(ctx, server.id) }
    var range by remember { mutableStateOf(24) }
    SectionCard("История") {
        if (points.size < 3) {
            Text("Копится: точка раз в 5 минут, пока открыт экран или работает фоновая проверка. Здесь появятся графики за сутки и неделю.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@SectionCard
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(6 to "6 ч", 24 to "сутки", 168 to "неделя").forEach { (h, l) ->
                androidx.compose.material3.FilterChip(selected = range == h, onClick = { range = h }, label = { Text(l) })
            }
        }
        val now = System.currentTimeMillis()
        val p = points.filter { now - it.t < range * 3600_000L }
        if (p.size < 2) { Text("Мало данных за этот период", style = MaterialTheme.typography.bodySmall); return@SectionCard }
        listOf(
            Triple("CPU", p.map { it.cpu }, MaterialTheme.colorScheme.primary),
            Triple("Память", p.map { it.mem }, MaterialTheme.colorScheme.tertiary),
            Triple("Диск", p.map { it.disk }, MaterialTheme.colorScheme.error),
        ).forEach { (name, vals, color) ->
            Text("$name: сейчас ${vals.last().toInt()}%, макс ${vals.max().toInt()}%, в среднем ${vals.average().toInt()}%", style = MaterialTheme.typography.labelMedium)
            Sparkline(listOf(vals to color), maxValue = 100f)
        }
        dev.rackly.monitor.MetricsHistory.daysToFull(points)?.let { d ->
            Text(if (d < 1) "⚠ Диск заполнится меньше чем за сутки" else "Диск заполнится примерно через ${d.toInt()} дн. при нынешнем росте",
                color = if (d < 7) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
