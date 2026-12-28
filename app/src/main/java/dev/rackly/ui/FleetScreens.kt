package dev.rackly.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.rackly.App
import dev.rackly.data.Server
import dev.rackly.ssh.Connector
import dev.rackly.ssh.describeError
import dev.rackly.ssh.shQuote
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.InetSocketAddress
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToolScaffold(title: String, onBack: () -> Unit, actions: @Composable () -> Unit = {}, content: @Composable () -> Unit) {
    Scaffold(topBar = {
        TopAppBar(
            title = { Text(title) },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад") } },
            actions = { actions() },
        )
    }) { pad -> Column(Modifier.fillMaxSize().padding(pad)) { content() } }
}

// =====================================================================
// Обновления пакетов по всем серверам
// =====================================================================

private class UpdInfo(val total: Int, val security: Int, val reboot: Boolean, val pkgs: List<String>, val error: String? = null)

private val UPD_SCAN = """export LC_ALL=C
if ! command -v apt-get >/dev/null 2>&1; then echo "ERR=не apt (не Debian/Ubuntu)"; exit 0; fi
L=${'$'}(apt list --upgradable 2>/dev/null | tail -n +2)
echo "TOTAL=${'$'}(printf '%s' "${'$'}L" | grep -c . )"
echo "SEC=${'$'}(printf '%s' "${'$'}L" | grep -c -- '-security')"
[ -f /var/run/reboot-required ] && echo REBOOT=1 || echo REBOOT=0
printf '%s\n' "${'$'}L" | head -60 | cut -d/ -f1 | grep . | sed 's/^/PKG=/'"""

private fun parseUpd(out: String): UpdInfo {
    val kv = out.lines()
    kv.firstOrNull { it.startsWith("ERR=") }?.let { return UpdInfo(0, 0, false, emptyList(), it.removePrefix("ERR=")) }
    fun v(k: String) = kv.firstOrNull { it.startsWith("$k=") }?.substringAfter('=')?.trim()
    return UpdInfo(v("TOTAL")?.toIntOrNull() ?: 0, v("SEC")?.toIntOrNull() ?: 0, v("REBOOT") == "1", kv.filter { it.startsWith("PKG=") }.map { it.removePrefix("PKG=") })
}

private fun sudoFor(s: Server) = if (s.user == "root") "" else "sudo -n "

@Composable
fun UpdatesScreen(servers: List<Server>, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val list = servers.filter { !it.isDemo }
    val info = remember { mutableStateMapOf<String, UpdInfo>() }
    val running = remember { mutableStateMapOf<String, String>() } // id → что делается
    val logs = remember { mutableStateMapOf<String, String>() }
    var scanning by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<Pair<String, List<Server>>?>(null) }
    var openLog by remember { mutableStateOf<Server?>(null) }

    fun scan(refreshLists: Boolean) {
        scanning = true
        scope.launch {
            list.map { s ->
                async {
                    try {
                        val pre = if (refreshLists) "${sudoFor(s)}apt-get update -qq >/dev/null 2>&1; " else ""
                        info[s.id] = parseUpd(Connector.exec(ctx, s, pre + UPD_SCAN, if (refreshLists) 300 else 60).output)
                    } catch (e: Exception) {
                        info[s.id] = UpdInfo(0, 0, false, emptyList(), describeError(e))
                    }
                }
            }.awaitAll()
            scanning = false
        }
    }
    LaunchedEffect(Unit) { scan(false) }

    fun run(what: String, targets: List<Server>) {
        targets.forEach { s ->
            running[s.id] = what
            scope.launch {
                val cmd = if (what == "upgrade") "${sudoFor(s)}env DEBIAN_FRONTEND=noninteractive apt-get -y -q -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold upgrade 2>&1 | tail -40"
                else "${sudoFor(s)}systemctl reboot"
                logs[s.id] = try {
                    val r = Connector.exec(ctx, s, cmd, 1800)
                    (r.output + "\n" + r.error).trim().ifBlank { "Готово" }
                } catch (e: Exception) {
                    if (what == "reboot") "Перезагрузка отправлена" else "Ошибка: " + describeError(e)
                }
                running.remove(s.id)
                if (what == "upgrade") runCatching { info[s.id] = parseUpd(Connector.exec(ctx, s, UPD_SCAN, 60).output) }
                if (what == "reboot") Connector.close(s.id)
            }
        }
    }

    ToolScaffold("Обновления пакетов", onBack, actions = {
        TextButton(enabled = !scanning, onClick = { scan(true) }) { Text("apt update") }
    }) {
        if (scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val withUpd = list.filter { (info[it.id]?.total ?: 0) > 0 }
            val needReboot = list.filter { info[it.id]?.reboot == true }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = withUpd.isNotEmpty() && running.isEmpty(), onClick = { confirm = "upgrade" to withUpd }) { Text("Обновить все (${withUpd.size})") }
                OutlinedButton(enabled = needReboot.isNotEmpty() && running.isEmpty(), onClick = { confirm = "reboot" to needReboot }) { Text("Перезагрузить нуждающиеся (${needReboot.size})") }
            }
            Text("Списки пакетов берутся из кэша apt; «apt update» обновит их (нужен root или sudo без пароля).",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            list.forEach { s ->
                val i = info[s.id]
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(s.name, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                            running[s.id]?.let { Text(if (it == "upgrade") "обновляется…" else "перезагрузка…", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) }
                        }
                        when {
                            i == null -> Text("проверяю…", style = MaterialTheme.typography.bodySmall)
                            i.error != null -> Text(i.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            else -> {
                                Text(
                                    (if (i.total == 0) "Всё обновлено" else "Обновлений: ${i.total}" + if (i.security > 0) ", из них безопасности: ${i.security}" else "") +
                                        if (i.reboot) " · нужна перезагрузка" else "",
                                    color = if (i.security > 0 || i.reboot) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                )
                                if (i.pkgs.isNotEmpty()) Text(i.pkgs.take(12).joinToString(", ") + if (i.pkgs.size > 12) "…" else "",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (i.total > 0) TextButton(enabled = running[s.id] == null, onClick = { confirm = "upgrade" to listOf(s) }) { Text("Обновить") }
                                    if (i.reboot) TextButton(enabled = running[s.id] == null, onClick = { confirm = "reboot" to listOf(s) }) { Text("Перезагрузить") }
                                    if (logs[s.id] != null) TextButton(onClick = { openLog = s }) { Text("Вывод") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    confirm?.let { (what, targets) ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(if (what == "upgrade") "Обновить пакеты?" else "Перезагрузить?") },
            text = { Text(targets.joinToString(", ") { it.name } + if (what == "upgrade") "\n\napt-get upgrade, конфиги сохраняются как есть." else "\n\nСерверы будут недоступны пару минут.") },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    scope.launch { if (Auth.confirm(ctx, if (what == "upgrade") "Обновление пакетов" else "Перезагрузка")) run(what, targets) }
                }) { Text(if (what == "upgrade") "Обновить" else "Перезагрузить") }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Отмена") } },
        )
    }
    openLog?.let { s ->
        AlertDialog(onDismissRequest = { openLog = null }, title = { Text(s.name) }, text = {
            SelectionContainer { Text(logs[s.id].orEmpty(), fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) }
        }, confirmButton = { TextButton(onClick = { openLog = null }) { Text("Закрыть") } })
    }
}

// =====================================================================
// Логи: живой поток с одного или нескольких серверов
// =====================================================================

private data class LogLine(val server: String, val text: String)

/** Источники логов: (подпись, команда с {x} для параметра, нужен ли параметр). */
private val LogSources = listOf(
    Triple("Журнал", "journalctl -f -n 150 -o short-iso --no-pager", ""),
    Triple("Служба", "journalctl -f -n 150 -o short-iso --no-pager -u {x}", "имя службы, например nginx"),
    Triple("Ошибки", "journalctl -f -n 150 -o short-iso --no-pager -p warning", ""),
    Triple("Docker", "docker logs -f --tail 150 --timestamps {x} 2>&1", "контейнер"),
    Triple("Файл", "tail -n 150 -F {x}", "путь, например /var/log/nginx/error.log"),
)

private fun levelOf(t: String): Int {
    val l = t.lowercase()
    return when {
        Regex("\\b(error|err|fatal|panic|crit|critical|exception|failed|failure)\\b").containsMatchIn(l) -> 2
        Regex("\\b(warn|warning|deprecated|timeout|refused)\\b").containsMatchIn(l) -> 1
        else -> 0
    }
}

@Composable
fun LogsPane(servers: List<Server>, multi: Boolean) {
    val ctx = LocalContext.current
    val usable = servers.filter { !it.isDemo }
    val picked = remember { mutableStateListOf<String>().apply { usable.firstOrNull()?.let { add(it.id) } } }
    var source by remember { mutableStateOf(0) }
    var param by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("") }
    var level by remember { mutableStateOf(0) }
    var paused by remember { mutableStateOf(false) }
    var live by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val lines = remember { mutableStateListOf<LogLine>() }
    val marks = remember { mutableStateListOf<String>() }
    val channels = remember { mutableListOf<dev.rackly.ssh.StreamChannel>() }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    fun stop() {
        live = false
        synchronized(channels) { channels.forEach { ch -> thread(isDaemon = true) { runCatching { ch.close() } } }; channels.clear() }
    }
    DisposableEffect(Unit) { onDispose { stop() } }

    fun start() {
        stop()
        error = null
        lines.clear()
        val (_, tpl, need) = LogSources[source]
        if (need.isNotEmpty() && param.isBlank()) { error = "Укажите: $need"; return }
        val cmd = tpl.replace("{x}", shQuote(param.trim()))
        live = true
        usable.filter { it.id in picked }.forEach { s ->
            scope.launch {
                try {
                    val ch = Connector.stream(ctx, s, cmd)
                    synchronized(channels) { channels += ch }
                    withContext(Dispatchers.IO) {
                        ch.input.bufferedReader().forEachLine { l ->
                            scope.launch(Dispatchers.Main) {
                                if (!paused) {
                                    lines += LogLine(s.name, l)
                                    if (lines.size > 5000) lines.removeRange(0, lines.size - 5000)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (live) error = "${s.name}: " + describeError(e)
                }
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (multi) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                usable.forEach { s -> FilterChip(selected = s.id in picked, onClick = { if (s.id in picked) picked.remove(s.id) else picked.add(s.id) }, label = { Text(s.name) }) }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LogSources.forEachIndexed { i, (l, _, _) -> FilterChip(selected = source == i, onClick = { source = i }, label = { Text(l) }) }
            }
            if (LogSources[source].third.isNotEmpty()) OutlinedTextField(param, { param = it }, label = { Text(LogSources[source].third) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = { if (live) stop() else start() }) { Text(if (live) "Стоп" else "▶ Смотреть") }
                if (live) TextButton(onClick = { paused = !paused }) { Text(if (paused) "Продолжить" else "Пауза") }
                listOf(0 to "все", 1 to "⚠+", 2 to "ошибки").forEach { (v, l) -> FilterChip(selected = level == v, onClick = { level = v }, label = { Text(l) }) }
            }
            OutlinedTextField(filter, { filter = it }, label = { Text("Фильтр по тексту") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
        val shown = lines.filter { (filter.isBlank() || it.text.contains(filter, true)) && levelOf(it.text) >= level }
        LaunchedEffect(shown.size, paused) { if (!paused && shown.isNotEmpty()) listState.scrollToItem(shown.size - 1) }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp), state = listState) {
            items(shown) { l ->
                val lv = levelOf(l.text)
                val marked = l.text in marks
                Text(
                    (if (multi && picked.size > 1) "[${l.server}] " else "") + l.text,
                    fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                    color = when (lv) { 2 -> MaterialTheme.colorScheme.error; 1 -> Color(0xFFD08700); else -> MaterialTheme.colorScheme.onSurface },
                    modifier = Modifier.fillMaxWidth().clickable { if (marked) marks.remove(l.text) else marks.add(l.text) }
                        .then(if (marked) Modifier.padding(start = 6.dp) else Modifier).padding(vertical = 1.dp),
                )
            }
        }
        if (marks.isNotEmpty()) Text("Закладок: ${marks.size} (нажатие на строку — отметить)", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(8.dp))
    }
}

@Composable
fun FleetLogsScreen(servers: List<Server>, onBack: () -> Unit) = ToolScaffold("Логи по серверам", onBack) { LogsPane(servers, multi = true) }

// =====================================================================
// Сертификаты: домены (проверка с телефона), Let's Encrypt на серверах, TLS-секреты Kubernetes
// =====================================================================

data class CertInfo(val where: String, val name: String, val notAfter: Long?, val error: String? = null) {
    val daysLeft: Long? get() = notAfter?.let { (it - System.currentTimeMillis()) / 86_400_000 }
}

object Certs {
    fun domains(ctx: android.content.Context): List<String> =
        ctx.getSharedPreferences("certs", android.content.Context.MODE_PRIVATE).getString("domains", "").orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }

    fun setDomains(ctx: android.content.Context, list: List<String>) =
        ctx.getSharedPreferences("certs", android.content.Context.MODE_PRIVATE).edit().putString("domains", list.joinToString("\n")).apply()

    /** TLS-рукопожатие с телефона: дата окончания сертификата (без проверки доверия — нам нужна дата). */
    fun domain(hostPort: String): CertInfo {
        val host = hostPort.substringBefore(':')
        val port = hostPort.substringAfter(':', "443").toIntOrNull() ?: 443
        return try {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(c: Array<X509Certificate>, a: String) {}
                override fun checkServerTrusted(c: Array<X509Certificate>, a: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
            (ssl.socketFactory.createSocket() as SSLSocket).use { s ->
                s.connect(InetSocketAddress(host, port), 8000)
                s.soTimeout = 8000
                val params = s.sslParameters
                params.serverNames = listOf(javax.net.ssl.SNIHostName(host))
                s.sslParameters = params
                s.startHandshake()
                val cert = s.session.peerCertificates.firstOrNull() as X509Certificate
                CertInfo("домен", hostPort, cert.notAfter.time)
            }
        } catch (e: Exception) {
            CertInfo("домен", hostPort, null, describeError(e))
        }
    }

    private val LE = """for f in /etc/letsencrypt/live/*/cert.pem; do [ -f "${'$'}f" ] || continue; d=${'$'}(basename ${'$'}(dirname "${'$'}f")); e=${'$'}(openssl x509 -enddate -noout -in "${'$'}f" 2>/dev/null | cut -d= -f2); echo "${'$'}d|${'$'}e"; done"""

    suspend fun server(ctx: android.content.Context, s: Server): List<CertInfo> = try {
        val sudo = if (s.user == "root") "" else "sudo -n "
        val out = Connector.exec(ctx, s, sudo + "bash -c " + shQuote(LE), 30).output
        val fmt = SimpleDateFormat("MMM d HH:mm:ss yyyy zzz", Locale.US)
        out.lines().filter { it.contains('|') }.map { l ->
            val (d, e) = l.split('|', limit = 2)
            CertInfo(s.name, d, runCatching { fmt.parse(e.replace(Regex("\\s+"), " ").trim())!!.time }.getOrNull())
        }
    } catch (e: Exception) { listOf(CertInfo(s.name, "Let's Encrypt", null, describeError(e))) }

    suspend fun clusters(ctx: android.content.Context): List<CertInfo> {
        val app = ctx.applicationContext as App
        val out = mutableListOf<CertInfo>()
        for (c in app.clusters.all.value) {
            try {
                val via = c.viaServerId?.let { id -> app.store.servers.value.firstOrNull { it.id == id } }
                val client = dev.rackly.k8s.KubeClients.get(ctx, c, via)
                val items = client.get("/api/v1/secrets?fieldSelector=type%3Dkubernetes.io%2Ftls").optJSONArray("items") ?: JSONArray()
                val cf = java.security.cert.CertificateFactory.getInstance("X.509")
                for (i in 0 until items.length()) {
                    val o = items.getJSONObject(i)
                    val md = o.getJSONObject("metadata")
                    val crt = o.optJSONObject("data")?.optString("tls.crt").orEmpty()
                    if (crt.isEmpty()) continue
                    val pem = String(android.util.Base64.decode(crt, android.util.Base64.DEFAULT))
                    val x = runCatching { cf.generateCertificate(pem.byteInputStream()) as X509Certificate }.getOrNull()
                    out += CertInfo("☸ ${c.name}", "${md.optString("namespace")}/${md.optString("name")}" + (x?.subjectX500Principal?.name?.substringAfter("CN=")?.substringBefore(',')?.let { " ($it)" } ?: ""), x?.notAfter?.time)
                }
            } catch (e: Exception) { out += CertInfo("☸ ${c.name}", "TLS-секреты", null, describeError(e)) }
        }
        return out
    }

    /** Всё сразу (для экрана и для алертов). */
    suspend fun all(ctx: android.content.Context, servers: List<Server>): List<CertInfo> = kotlinx.coroutines.coroutineScope {
        val d = domains(ctx).map { async(Dispatchers.IO) { domain(it) } }
        val s = servers.filter { !it.isDemo }.map { async { server(ctx, it) } }
        val k = async { clusters(ctx) }
        d.awaitAll() + s.awaitAll().flatten() + k.await()
    }
}

@Composable
fun CertsScreen(servers: List<Server>, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var list by remember { mutableStateOf<List<CertInfo>?>(null) }
    var domains by remember { mutableStateOf(Certs.domains(ctx).joinToString("\n")) }
    var editing by remember { mutableStateOf(false) }
    fun load() { list = null; scope.launch { list = Certs.all(ctx, servers).sortedBy { it.daysLeft ?: Long.MAX_VALUE } } }
    LaunchedEffect(Unit) { load() }
    ToolScaffold("Сертификаты", onBack, actions = { TextButton(onClick = { editing = true }) { Text("Домены") }; TextButton(onClick = { load() }) { Text("Обновить") } }) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Домены проверяются с телефона, Let's Encrypt — в /etc/letsencrypt на серверах, в Kubernetes — секреты типа TLS. " +
                "Уведомление придёт за 14 дней, если включена фоновая проверка и алерты (Настройки → Алерты).",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            var watch by remember { mutableStateOf(ctx.getSharedPreferences("certs", android.content.Context.MODE_PRIVATE).getBoolean("alerts", false)) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.Switch(checked = watch, onCheckedChange = {
                    watch = it
                    ctx.getSharedPreferences("certs", android.content.Context.MODE_PRIVATE).edit().putBoolean("alerts", it).remove("checked").apply()
                    if (it) enableBackground(ctx)
                })
                Spacer(Modifier.width(8.dp))
                Text("Предупреждать за 14 дней (и о сертификатах серверов и кластеров)")
            }
            val l = list
            if (l == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (l.isEmpty()) Text("Ничего не найдено. Добавьте домены кнопкой «Домены».")
            l?.forEach { c ->
                val days = c.daysLeft
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(c.name)
                        Text(c.where + (c.error?.let { " · $it" } ?: ""), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(
                        when { days == null -> "—"; days < 0 -> "истёк"; else -> "$days дн." },
                        color = when { days == null -> MaterialTheme.colorScheme.outline; days < 7 -> MaterialTheme.colorScheme.error; days < 21 -> Color(0xFFD08700); else -> Good },
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
            }
        }
    }
    if (editing) AlertDialog(
        onDismissRequest = { editing = false },
        title = { Text("Домены") },
        text = { OutlinedTextField(domains, { domains = it }, label = { Text("По одному в строке, можно с портом") }, placeholder = { Text("example.com\ngrafana.example.com:8443") }, minLines = 4) },
        confirmButton = { TextButton(onClick = { Certs.setDomains(ctx, domains.lines()); editing = false; load() }) { Text("Сохранить") } },
        dismissButton = { TextButton(onClick = { editing = false }) { Text("Отмена") } },
    )
}
