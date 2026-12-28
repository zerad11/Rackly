package dev.rackly.ui

import kotlinx.coroutines.CancellationException
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import dev.rackly.ui.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.rackly.data.Server
import dev.rackly.ssh.Connector
import dev.rackly.ssh.describeError
import dev.rackly.ssh.shQuote
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Элемент списка сервисов: контейнер, юнит systemd или под. */
private data class Svc(
    val id: String,
    val title: String,
    val subtitle: String,
    /** ok / warn / bad / off — цвет точки. */
    val health: String,
    val actions: List<SvcAction>,
)

private data class SvcAction(val label: String, val command: String, val isLog: Boolean = false, val confirm: Boolean = false)

private object Cmd {
    const val DOCKER = "D=docker; [ \"\$(id -u)\" = 0 ] || docker ps -q >/dev/null 2>&1 || D='sudo -n docker'; "
    const val SUDO = "S=''; [ \"\$(id -u)\" = 0 ] || S='sudo -n'; "
    const val KUBE = "K=kubectl; command -v kubectl >/dev/null 2>&1 || K='k3s kubectl'; " +
        "\$K get ns >/dev/null 2>&1 || K=\"sudo -n \$K\"; "
}

private enum class Kind(val label: String) { DOCKER("Docker"), SYSTEMD("systemd"), K8S("Kubernetes") }

/** Вкладка «Сервисы»: Docker, systemd и Kubernetes списками с кнопками. */
@Composable
fun ServicesTab(server: Server) {
    var kind by rememberSaveable { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize()) {
        val extra = listOf("Compose", "Логи", "Порты", "Расписания", "Аудит", "Настройка")
        androidx.compose.material3.ScrollableTabRow(selectedTabIndex = kind, edgePadding = 8.dp) {
            Kind.entries.forEachIndexed { i, k ->
                Tab(selected = kind == i, onClick = { kind = i }, text = { Text(k.label) })
            }
            extra.forEachIndexed { j, l ->
                val i = Kind.entries.size + j
                Tab(selected = kind == i, onClick = { kind = i }, text = { Text(l) })
            }
        }
        when (val x = kind - Kind.entries.size) {
            0 -> ComposePane(server)
            1 -> LogsPane(listOf(server), multi = false)
            2 -> PortForwardsPane(server)
            3 -> CronPane(server)
            4 -> AuditPane(server)
            5 -> SetupPane(server)
            else -> if (x < 0) ServiceList(server, Kind.entries[kind]) else Unit
        }
    }
}

@Composable
private fun ServiceList(server: Server, kind: Kind) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var items by remember(kind) { mutableStateOf<List<Svc>>(emptyList()) }
    var loading by remember(kind) { mutableStateOf(true) }
    var error by remember(kind) { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var query by rememberSaveable(kind) { mutableStateOf("") }
    var all by rememberSaveable(kind) { mutableStateOf(false) }
    var log by remember { mutableStateOf<Pair<String, String>?>(null) }
    var pending by remember { mutableStateOf<Pair<Svc, SvcAction>?>(null) }

    LaunchedEffect(kind, reload) {
        loading = true
        error = null
        try {
            val cmd = when (kind) {
                Kind.DOCKER -> Cmd.DOCKER + "\$D ps -a --format '{{json .}}'"
                Kind.SYSTEMD -> "systemctl list-units --type=service --all --no-legend --no-pager --plain"
                Kind.K8S -> Cmd.KUBE + "\$K get pods -A -o json"
            }
            val r = Connector.exec(ctx, server, cmd, 40)
            if (r.exitCode != 0 && r.output.isBlank()) throw IllegalStateException(
                when (kind) {
                    Kind.DOCKER -> "Docker не найден или нет прав (нужен root, группа docker или sudo без пароля)."
                    Kind.SYSTEMD -> "systemd недоступен."
                    Kind.K8S -> "kubectl не найден или нет доступа к кластеру."
                } + if (r.error.isNotBlank()) "\n" + r.error.take(300) else ""
            )
            items = when (kind) {
                Kind.DOCKER -> parseDocker(r.output)
                Kind.SYSTEMD -> parseSystemd(r.output)
                Kind.K8S -> parseK8s(r.output)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = describeError(e)
        }
        loading = false
    }

    fun run(svc: Svc, a: SvcAction) {
        if (a.isLog) {
            log = "${a.label}: ${svc.title}" to a.command
            return
        }
        scope.launch {
            try {
                val out = Connector.runUser(ctx, server, a.command, 60)
                Toast.makeText(ctx, "${a.label}: ${svc.title}\n" + out.takeLast(200), Toast.LENGTH_LONG).show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(ctx, "Ошибка: " + describeError(e), Toast.LENGTH_LONG).show()
            }
            reload++
        }
    }

    val shown = items.filter { s ->
        (query.isBlank() || s.title.contains(query, ignoreCase = true) || s.subtitle.contains(query, ignoreCase = true)) &&
            (all || kind != Kind.SYSTEMD || s.health != "off")
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                query, { query = it },
                placeholder = { Text("Поиск") },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { reload++ }) { Icon(Icons.Filled.Refresh, contentDescription = "Обновить") }
        }
        if (kind == Kind.SYSTEMD) Row(Modifier.padding(horizontal = 12.dp)) {
            FilterChip(selected = all, onClick = { all = !all }, label = { Text("Показать остановленные") })
        }
        when {
            loading && items.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            error != null -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(error ?: "", color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { reload++ }) { Text("Повторить") }
            }
            else -> LazyColumn(Modifier.fillMaxSize()) {
                val counts = items.groupingBy { it.health }.eachCount()
                item {
                    Text(
                        "Всего ${items.size}" +
                            (counts["ok"]?.let { " · работают $it" } ?: "") +
                            (counts["bad"]?.let { " · с ошибкой $it" } ?: "") +
                            (counts["warn"]?.let { " · внимание $it" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
                items(shown.sortedBy { order(it.health) }, key = { it.id }) { s ->
                    SvcRow(s, onAction = { a -> if (a.confirm) pending = s to a else run(s, a) })
                    HorizontalDivider()
                }
                if (shown.isEmpty()) item {
                    Text("Ничего не найдено", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp))
                }
            }
        }
    }

    log?.let { (title, cmd) -> CommandOutputSheet(title, server, cmd) { log = null } }
    pending?.let { (s, a) ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("${a.label}: ${s.title}?") },
            text = { Text("Команда: " + a.command.substringAfterLast("; ").replace("\$D", "docker").replace("\$S ", "").replace("\$K", "kubectl"), fontFamily = Mono) },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    scope.launch { if (Auth.confirm(ctx, "${a.label}: ${s.title}")) run(s, a) }
                }) { Text(a.label) }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Отмена") } },
        )
    }
}

private fun order(h: String) = when (h) { "bad" -> 0; "warn" -> 1; "ok" -> 2; else -> 3 }

@Composable
private fun SvcRow(s: Svc, onAction: (SvcAction) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(10.dp).background(
                when (s.health) {
                    "ok" -> Good
                    "warn" -> Warn
                    "bad" -> MaterialTheme.colorScheme.error
                    else -> Color.Gray
                },
                CircleShape,
            )
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(s.title, style = MaterialTheme.typography.bodyLarge, fontFamily = Mono, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(s.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Действия") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                s.actions.forEach { a -> DropdownMenuItem(text = { Text(a.label) }, onClick = { menu = false; onAction(a) }) }
            }
        }
    }
}

private fun parseDocker(out: String): List<Svc> = out.lineSequence().filter { it.trim().startsWith("{") }.mapNotNull { line ->
    val o = runCatching { JSONObject(line) }.getOrNull() ?: return@mapNotNull null
    val name = o.optString("Names").ifEmpty { o.optString("ID") }
    val state = o.optString("State").lowercase()
    val status = o.optString("Status")
    val q = shQuote(name)
    val d = Cmd.DOCKER + "\$D "
    Svc(
        id = "d:" + o.optString("ID", name),
        title = name,
        subtitle = "${o.optString("Image")} · $status",
        health = when {
            state == "running" && status.contains("unhealthy") -> "warn"
            state == "running" -> "ok"
            state == "restarting" -> "warn"
            state == "exited" && !status.startsWith("Exited (0)") -> "bad"
            else -> "off"
        },
        actions = listOf(
            SvcAction("Логи", d + "logs --tail 200 $q 2>&1", isLog = true),
            SvcAction("Перезапустить", d + "restart $q", confirm = true),
            if (state == "running") SvcAction("Остановить", d + "stop $q", confirm = true) else SvcAction("Запустить", d + "start $q"),
            SvcAction("Подробно", d + "inspect $q", isLog = true),
        ),
    )
}.toList()

private fun parseSystemd(out: String): List<Svc> = out.lineSequence().mapNotNull { line ->
    val p = line.trim().split(Regex("\\s+"), limit = 5)
    if (p.size < 4 || !p[0].endsWith(".service")) return@mapNotNull null
    val (unit, load, active, sub) = p
    val q = shQuote(unit)
    val s = Cmd.SUDO + "\$S systemctl "
    Svc(
        id = "s:$unit",
        title = unit.removeSuffix(".service"),
        subtitle = "$active ($sub)" + (p.getOrNull(4)?.let { " · $it" } ?: "") + if (load != "loaded") " · $load" else "",
        health = when {
            active == "failed" -> "bad"
            active == "active" -> "ok"
            active == "activating" || active == "reloading" -> "warn"
            else -> "off"
        },
        actions = listOf(
            SvcAction("Логи", "journalctl -u $q -n 200 --no-pager 2>/dev/null || sudo -n journalctl -u $q -n 200 --no-pager", isLog = true),
            SvcAction("Перезапустить", s + "restart $q", confirm = true),
            if (active == "active") SvcAction("Остановить", s + "stop $q", confirm = true) else SvcAction("Запустить", s + "start $q"),
            SvcAction("Статус", "systemctl status $q --no-pager -l", isLog = true),
        ),
    )
}.toList()

private fun parseK8s(out: String): List<Svc> {
    val json = out.substring(out.indexOf('{').coerceAtLeast(0))
    val arr = JSONObject(json).optJSONArray("items") ?: return emptyList()
    return List(arr.length()) { i ->
        val o = arr.getJSONObject(i)
        val meta = o.getJSONObject("metadata")
        val ns = meta.optString("namespace")
        val name = meta.optString("name")
        val status = o.optJSONObject("status") ?: JSONObject()
        val phase = status.optString("phase")
        val cs = status.optJSONArray("containerStatuses")
        var ready = 0
        var restarts = 0
        var reason = ""
        val total = cs?.length() ?: 0
        for (j in 0 until total) {
            val c = cs!!.getJSONObject(j)
            if (c.optBoolean("ready")) ready++
            restarts += c.optInt("restartCount")
            c.optJSONObject("state")?.optJSONObject("waiting")?.optString("reason")?.takeIf { it.isNotEmpty() }?.let { reason = it }
        }
        val k = Cmd.KUBE + "\$K "
        val target = "-n ${shQuote(ns)} ${shQuote(name)}"
        Svc(
            id = "k:$ns/$name",
            title = name,
            subtitle = "$ns · ${reason.ifEmpty { phase }} · готово $ready/$total" + if (restarts > 0) " · рестартов $restarts" else "",
            health = when {
                reason.isNotEmpty() || phase == "Failed" -> "bad"
                phase == "Succeeded" -> "off"
                phase == "Running" && ready == total -> "ok"
                else -> "warn"
            },
            actions = listOf(
                SvcAction("Логи", k + "logs $target --tail=200 --all-containers 2>&1", isLog = true),
                SvcAction("Перезапустить (удалить под)", k + "delete pod $target", confirm = true),
                SvcAction("Describe", k + "describe pod $target", isLog = true),
            ),
        )
    }
}
