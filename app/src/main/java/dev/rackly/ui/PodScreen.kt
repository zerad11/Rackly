package dev.rackly.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import dev.rackly.ui.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.rackly.data.Server
import dev.rackly.data.ShortcutStore
import dev.rackly.k8s.Cluster
import dev.rackly.k8s.KubeClient
import dev.rackly.k8s.KubeClients
import dev.rackly.k8s.PodTarget
import dev.rackly.k8s.kubeAge
import dev.rackly.ssh.VpnPermissionNeeded
import dev.rackly.ssh.chain
import dev.rackly.ssh.describeError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

const val POD_TAB_SCREEN = 5

/**
 * Под как «маленький сервер»: обзор, терминал (kubectl exec), логи, сценарии, файлы и экран (VNC/веб через port-forward).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PodScreen(
    cluster: Cluster,
    via: Server?,
    namespace: String,
    pod: String,
    initialContainer: String?,
    initialTab: Int,
    shortcuts: ShortcutStore,
    scenarios: ShortcutStore,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val requestVpn = LocalVpnPermission.current
    var client by remember { mutableStateOf<KubeClient?>(null) }
    var podJson by remember { mutableStateOf<JSONObject?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var vpnIntent by remember { mutableStateOf<android.content.Intent?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var tab by rememberSaveable { mutableIntStateOf(initialTab) }
    var container by rememberSaveable { mutableStateOf(initialContainer) }
    var containerMenu by remember { mutableStateOf(false) }
    val base = "/api/v1/namespaces/${URLEncoder.encode(namespace, "UTF-8")}/pods/${URLEncoder.encode(pod, "UTF-8")}"

    LaunchedEffect(attempt) {
        error = null
        vpnIntent = null
        try {
            if (via != null) dev.rackly.ssh.Connector.exec(ctx, via, "true", 20)
            val c = KubeClients.get(ctx, cluster, via)
            val p = c.get(base)
            client = c
            podJson = p
            if (container == null) container = defaultContainer(p)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = describeError(e)
            vpnIntent = e.chain().filterIsInstance<VpnPermissionNeeded>().firstOrNull()?.intent
        }
    }

    val containers = remember(podJson) { podJson?.let { containersOf(it) }.orEmpty() }
    val target = remember(cluster, via, container) { PodTarget(cluster, via, namespace, pod, container) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(pod, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 17.sp)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "☸ $namespace" + (podJson?.let { " · " + podState(it).first } ?: ""),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад") } },
                actions = {
                    if (containers.size > 1) Box {
                        TextButton(onClick = { containerMenu = true }) { Text((container ?: "контейнер") + " ▾", maxLines = 1) }
                        DropdownMenu(expanded = containerMenu, onDismissRequest = { containerMenu = false }) {
                            containers.forEach { cn ->
                                DropdownMenuItem(text = { Text(cn) }, onClick = { containerMenu = false; container = cn })
                            }
                        }
                    }
                    IconButton(onClick = { attempt++ }) { Icon(Icons.Filled.Refresh, contentDescription = "Обновить") }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                listOf("Обзор", "Терминал", "Логи", "Сценарии", "Файлы", "Экран").forEachIndexed { i, label ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = {
                            Text(
                                when (i) { 0 -> "ⓘ"; 1 -> ">_"; 2 -> "≡"; 3 -> "▶"; 4 -> "▤"; else -> "▣" },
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
        Box(Modifier.fillMaxSize().padding(pad).consumeWindowInsets(pad).imePadding()) {
            val c = client
            when {
                error != null -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(error ?: "", color = MaterialTheme.colorScheme.error)
                    val intent = vpnIntent
                    if (intent != null) OutlinedButton(onClick = { requestVpn(intent) { attempt++ } }) { Text("Разрешить VPN") }
                    else OutlinedButton(onClick = { attempt++ }) { Text("Повторить") }
                }
                c == null || podJson == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                else -> when (tab) {
                    0 -> PodOverview(podJson!!, c, base, onDeleted = {
                        Toast.makeText(ctx, L.t("Под $pod удалён"), Toast.LENGTH_LONG).show()
                        onBack()
                    }, onReload = { attempt++ })
                    1 -> TerminalTab(target, shortcuts)
                    2 -> PodLogs(c, base, container, restarted = podJson?.let { restartsOf(it, container) > 0 } == true)
                    3 -> ScenariosTab(target, scenarios)
                    4 -> FilesTab(target)
                    else -> ScreenTab(target)
                }
            }
        }
    }
}

private fun containersOf(p: JSONObject): List<String> =
    p.optJSONObject("spec")?.optJSONArray("containers")?.let { a -> List(a.length()) { a.getJSONObject(it).getString("name") } }.orEmpty()

private fun defaultContainer(p: JSONObject): String? =
    p.optJSONObject("metadata")?.optJSONObject("annotations")?.optString("kubectl.kubernetes.io/default-container")?.takeIf { it.isNotEmpty() }
        ?: containersOf(p).firstOrNull()

private fun restartsOf(p: JSONObject, container: String?): Int {
    val cs = p.optJSONObject("status")?.optJSONArray("containerStatuses") ?: return 0
    return (0 until cs.length()).map { cs.getJSONObject(it) }.filter { container == null || it.optString("name") == container }.sumOf { it.optInt("restartCount") }
}

/** Состояние пода как в kubectl get pods: текст и цвет. */
internal fun podState(o: JSONObject): Pair<String, String> {
    val status = o.optJSONObject("status") ?: JSONObject()
    val phase = status.optString("phase")
    val cs = status.optJSONArray("containerStatuses") ?: JSONArray()
    var ready = 0
    var reason = ""
    for (j in 0 until cs.length()) {
        val s = cs.getJSONObject(j)
        if (s.optBoolean("ready")) ready++
        s.optJSONObject("state")?.optJSONObject("waiting")?.optString("reason")?.takeIf { it.isNotEmpty() }?.let { reason = it }
        s.optJSONObject("state")?.optJSONObject("terminated")?.optString("reason")?.takeIf { it.isNotEmpty() && reason.isEmpty() }?.let { reason = it }
    }
    if (o.optJSONObject("metadata")?.has("deletionTimestamp") == true) return "Terminating" to "warn"
    val text = reason.ifEmpty { phase }
    val health = when {
        reason.isNotEmpty() && reason != "Completed" || phase == "Failed" -> "bad"
        phase == "Succeeded" -> "off"
        phase == "Running" && ready == cs.length() -> "ok"
        else -> "warn"
    }
    return text to health
}

@Composable
private fun PodOverview(p: JSONObject, client: KubeClient, base: String, onDeleted: () -> Unit, onReload: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf<Pair<String, suspend () -> Unit>?>(null) }
    var events by remember { mutableStateOf<List<JSONObject>?>(null) }
    var json by remember { mutableStateOf(false) }
    val meta = p.optJSONObject("metadata") ?: JSONObject()
    val spec = p.optJSONObject("spec") ?: JSONObject()
    val status = p.optJSONObject("status") ?: JSONObject()
    val (state, health) = podState(p)

    LaunchedEffect(p) {
        events = runCatching {
            val ns = meta.optString("namespace")
            val arr = client.get(
                "/api/v1/namespaces/${URLEncoder.encode(ns, "UTF-8")}/events?fieldSelector=" +
                    URLEncoder.encode("involvedObject.name=${meta.optString("name")}", "UTF-8")
            ).optJSONArray("items") ?: JSONArray()
            (0 until arr.length()).map { arr.getJSONObject(it) }.sortedByDescending { it.optString("lastTimestamp") }
        }.getOrDefault(emptyList())
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ElevatedCard {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).background(healthColor(health), CircleShape))
                    Spacer(Modifier.width(8.dp))
                    Text(state, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.weight(1f))
                    Text(kubeAge(meta.optString("creationTimestamp")), style = MaterialTheme.typography.bodySmall)
                }
                InfoLine("Нода", spec.optString("nodeName").ifEmpty { "—" })
                InfoLine("IP пода", status.optString("podIP").ifEmpty { "—" })
                InfoLine("QoS", status.optString("qosClass").ifEmpty { "—" })
                meta.optJSONArray("ownerReferences")?.optJSONObject(0)?.let { InfoLine("Владелец", "${it.optString("kind")}/${it.optString("name")}") }
                meta.optJSONObject("labels")?.let { l ->
                    InfoLine("Метки", l.keys().asSequence().joinToString(", ") { "$it=${l.optString(it)}" })
                }
            }
        }

        val cs = status.optJSONArray("containerStatuses") ?: JSONArray()
        val specContainers = spec.optJSONArray("containers") ?: JSONArray()
        for (i in 0 until specContainers.length()) {
            val sc = specContainers.getJSONObject(i)
            val name = sc.optString("name")
            val st = (0 until cs.length()).map { cs.getJSONObject(it) }.firstOrNull { it.optString("name") == name }
            val stateObj = st?.optJSONObject("state")
            val stateText = when {
                stateObj?.has("running") == true -> "работает с " + kubeAge(stateObj.optJSONObject("running")?.optString("startedAt")) + " назад"
                stateObj?.has("waiting") == true -> "ждёт: " + stateObj.optJSONObject("waiting")?.optString("reason")
                stateObj?.has("terminated") == true -> "завершён: " + stateObj.optJSONObject("terminated")?.let { "${it.optString("reason")} (код ${it.optInt("exitCode")})" }
                else -> "нет данных"
            }
            val last = st?.optJSONObject("lastState")?.optJSONObject("terminated")
            val res = sc.optJSONObject("resources")
            ElevatedCard {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).background(if (st?.optBoolean("ready") == true) Good else MaterialTheme.colorScheme.error, CircleShape))
                        Spacer(Modifier.width(8.dp))
                        Text("Контейнер $name", style = MaterialTheme.typography.titleSmall)
                    }
                    InfoLine("Образ", sc.optString("image"))
                    InfoLine("Состояние", stateText)
                    InfoLine("Рестарты", (st?.optInt("restartCount") ?: 0).toString())
                    if (last != null) InfoLine("Прошлый запуск", "${last.optString("reason")} (код ${last.optInt("exitCode")}), ${kubeAge(last.optString("finishedAt"))} назад")
                    res?.optJSONObject("requests")?.let { r -> InfoLine("Запросы", r.keys().asSequence().joinToString(", ") { "$it ${r.optString(it)}" }) }
                    res?.optJSONObject("limits")?.let { r -> InfoLine("Лимиты", r.keys().asSequence().joinToString(", ") { "$it ${r.optString(it)}" }) }
                    sc.optJSONArray("ports")?.let { ps ->
                        if (ps.length() > 0) InfoLine("Порты", (0 until ps.length()).joinToString(", ") { ps.getJSONObject(it).let { pp -> "${pp.optInt("containerPort")}/${pp.optString("protocol", "TCP")}" + pp.optString("name").let { n -> if (n.isNotEmpty()) " ($n)" else "" } } })
                    }
                }
            }
        }

        ElevatedCard {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("События", style = MaterialTheme.typography.titleSmall)
                val ev = events
                when {
                    ev == null -> CircularProgressIndicator(Modifier.size(20.dp))
                    ev.isEmpty() -> Text("Нет событий", style = MaterialTheme.typography.bodySmall)
                    else -> ev.take(15).forEach {
                        Text(
                            "${if (it.optString("type") == "Warning") "⚠ " else ""}${it.optString("reason")} · ${kubeAge(it.optString("lastTimestamp").ifEmpty { it.optJSONObject("metadata")?.optString("creationTimestamp") })} назад" +
                                (if (it.optInt("count") > 1) " ×${it.optInt("count")}" else "") + "\n" + it.optString("message"),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (it.optString("type") == "Warning") Warn else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }

        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                confirm = "Перезапустить (удалить) под?" to suspend { client.delete(base); onDeleted() }
            }) { Text("Перезапустить") }
            OutlinedButton(onClick = {
                confirm = "Удалить под сразу, без ожидания?" to suspend { client.delete("$base?gracePeriodSeconds=0"); onDeleted() }
            }) { Text("Удалить сразу") }
            OutlinedButton(onClick = { json = true }) { Text("JSON") }
        }
    }

    confirm?.let { (title, action) ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(title) },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    scope.launch {
                        try {
                            if (Auth.confirm(ctx, title)) action()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Toast.makeText(ctx, L.t("Ошибка: " + describeError(e)), Toast.LENGTH_LONG).show()
                        }
                    }
                }) { Text("Да") }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Отмена") } },
        )
    }
    if (json) AlertDialog(
        onDismissRequest = { json = false },
        title = { Text(meta.optString("name"), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Box(Modifier.verticalScroll(rememberScrollState())) {
                SelectionContainer {
                    Text(p.toString(2), fontFamily = Mono, fontSize = 10.sp, lineHeight = 13.sp, modifier = Modifier.horizontalScroll(rememberScrollState()))
                }
            }
        },
        confirmButton = { TextButton(onClick = { json = false }) { Text("Закрыть") } },
    )
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(110.dp))
        Text(value, style = MaterialTheme.typography.bodySmall, fontFamily = Mono, modifier = Modifier.weight(1f))
    }
}

@Composable
internal fun healthColor(h: String): Color = when (h) {
    "ok" -> Good
    "warn" -> Warn
    "bad" -> MaterialTheme.colorScheme.error
    else -> Color.Gray
}

/** Логи контейнера в реальном времени (kubectl logs -f) с поиском и паузой. */
@Composable
private fun PodLogs(client: KubeClient, base: String, container: String?, restarted: Boolean) {
    val lines = remember { mutableStateListOf<String>() }
    var previous by rememberSaveable { mutableStateOf(false) }
    var timestamps by rememberSaveable { mutableStateOf(false) }
    var follow by rememberSaveable { mutableStateOf(true) }
    var filter by rememberSaveable { mutableStateOf("") }
    var status by remember { mutableStateOf("Загрузка…") }
    var attempt by remember { mutableIntStateOf(0) }
    var menu by remember { mutableStateOf(false) }
    val list = rememberLazyListState()
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current

    DisposableEffect(container, previous, timestamps, attempt) {
        lines.clear()
        status = "Загрузка…"
        var call: okhttp3.Call? = null
        val path = "$base/log?tailLines=1000" +
            (if (previous) "&previous=true" else "&follow=true") +
            (if (timestamps) "&timestamps=true" else "") +
            (container?.let { "&container=" + URLEncoder.encode(it, "UTF-8") } ?: "")
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val pending = ArrayList<String>()
        val flush = Runnable {
            val batch = synchronized(pending) { ArrayList(pending).also { pending.clear() } }
            if (batch.isNotEmpty()) {
                lines.addAll(batch)
                if (lines.size > 5000) lines.removeRange(0, lines.size - 5000)
            }
        }
        val worker = Thread {
            try {
                client.streamLines(path, onCall = { call = it }) { line ->
                    val first = synchronized(pending) { pending.add(line); pending.size == 1 }
                    if (first) main.postDelayed(flush, 150)
                }
                main.post { status = if (previous) "Логи прошлого запуска" else "Поток логов закрыт" }
            } catch (e: Exception) {
                if (call?.isCanceled() != true) main.post { status = "Ошибка: " + describeError(e) }
            }
        }.apply { isDaemon = true; start() }
        status = if (previous) "Логи прошлого запуска" else "● в реальном времени"
        onDispose {
            call?.cancel()
            worker.interrupt()
        }
    }

    val shown = if (filter.isBlank()) lines.toList() else lines.filter { it.contains(filter, ignoreCase = true) }
    LaunchedEffect(shown.size, follow) {
        if (follow && shown.isNotEmpty()) list.scrollToItem(shown.size - 1)
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                filter, { filter = it },
                placeholder = { Text("Фильтр") },
                singleLine = true,
                modifier = Modifier.weight(1f).padding(vertical = 4.dp),
                textStyle = MaterialTheme.typography.bodySmall,
            )
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Ещё") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(if (timestamps) "✓ Время строк" else "Время строк") }, onClick = { menu = false; timestamps = !timestamps })
                    DropdownMenuItem(text = { Text("Копировать показанное") }, onClick = {
                        menu = false
                        clipboard.setText(androidx.compose.ui.text.AnnotatedString(shown.takeLast(2000).joinToString("\n")))
                    })
                    DropdownMenuItem(text = { Text("Перезагрузить") }, onClick = { menu = false; attempt++ })
                }
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = follow, onClick = { follow = !follow }, label = { Text("Следить") })
            FilterChip(selected = previous, onClick = { previous = !previous }, label = { Text(if (restarted) "Прошлый запуск ⟲" else "Прошлый запуск") })
        }
        Text(
            status + " · строк ${shown.size}" + if (filter.isNotBlank()) " из ${lines.size}" else "",
            style = MaterialTheme.typography.bodySmall,
            color = if (status.startsWith("Ошибка")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
        )
        HorizontalDivider()
        SelectionContainer(Modifier.weight(1f).fillMaxWidth().background(Color(0xFF0D1117))) {
            LazyColumn(state = list, modifier = Modifier.fillMaxSize().padding(horizontal = 6.dp)) {
                items(shown) { line ->
                    Text(
                        line,
                        fontFamily = Mono,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        color = when {
                            line.contains("ERROR", true) || line.contains("FATAL", true) || line.contains("panic", true) -> Color(0xFFFF7B72)
                            line.contains("WARN", true) -> Color(0xFFE3B341)
                            else -> Color(0xFFE6EDF3)
                        },
                    )
                }
            }
        }
    }
}
