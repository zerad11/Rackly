package dev.rackly.ui

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import dev.rackly.ui.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.rackly.data.Server
import dev.rackly.k8s.Cluster
import dev.rackly.k8s.KubeClient
import dev.rackly.k8s.KubeClients
import dev.rackly.k8s.kubeAge
import dev.rackly.ssh.VpnPermissionNeeded
import dev.rackly.ssh.chain
import dev.rackly.ssh.describeError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** Строка списка: объект кластера с действиями и полями для сортировки. */
private data class KItem(
    val key: String,
    val title: String,
    val subtitle: String,
    val health: String,
    val actions: List<KAction>,
    val ns: String = "",
    val created: Long = 0,
    val restarts: Int = 0,
    /** CPU в милликорах и память в байтах (из metrics-server), если известны. */
    val cpu: Long? = null,
    val mem: Long? = null,
    /** Касание по строке (под — открыть его экран). */
    val open: (() -> Unit)? = null,
)

private data class KAction(val label: String, val confirm: Boolean = false, val run: suspend (KubeClient) -> String?)

/** Что показать в нижней панели: заголовок + загрузчик текста. */
private class Viewer(val title: String, val load: suspend (KubeClient) -> String)

/** Правка объекта целиком (PUT). */
private class Editing(val title: String, val path: String, val json: String)

private enum class KTab(val label: String, val nsScoped: Boolean = true) {
    PODS("Поды"), DEPLOYS("Деплойменты"), STS("StatefulSets"), DS("DaemonSets"), JOBS("Jobs"), CRON("CronJobs"),
    SVC("Сервисы"), ING("Ingress"), CM("ConfigMaps"), SECRETS("Секреты"), PVC("PVC"), NODES("Ноды", false), EVENTS("События"),
}

private enum class Sort(val label: String) {
    STATUS("Состояние (проблемные сверху)"), NEW("Сначала новые"), OLD("Сначала старые"), NAME("По имени"),
    NAMESPACE("По namespace"), RESTARTS("По рестартам"), CPU("По CPU"), MEM("По памяти"),
}

private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

/** Колбэки, которые нужны загрузчикам списков. */
private class Ui(
    val view: (Viewer) -> Unit,
    val edit: (Editing) -> Unit,
    val scale: (String, Int) -> Unit,
    val select: (KTab, String?, String?) -> Unit,
    val openPod: (String, String, String?, Int) -> Unit,
    val secret: (String, JSONObject) -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ClusterScreen(
    cluster: Cluster,
    via: Server?,
    onBack: () -> Unit,
    onOpenPod: (namespace: String, pod: String, container: String?, tab: Int) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val requestVpn = LocalVpnPermission.current
    var client by remember(cluster) { mutableStateOf<KubeClient?>(null) }
    var extraMenu by remember { mutableStateOf(false) }
    var showHelm by remember { mutableStateOf(false) }
    var showApply by remember { mutableStateOf(false) }
    var connectError by remember { mutableStateOf<String?>(null) }
    var vpnIntent by remember { mutableStateOf<Intent?>(null) }
    var connectAttempt by remember { mutableIntStateOf(0) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var ns by rememberSaveable { mutableStateOf<String?>(null) }
    var namespaces by remember { mutableStateOf<List<String>>(emptyList()) }
    var rows by remember { mutableStateOf<List<KItem>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var nsMenu by remember { mutableStateOf(false) }
    var sortMenu by remember { mutableStateOf(false) }
    var sort by rememberSaveable { mutableStateOf(Sort.STATUS) }
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    var problemsOnly by rememberSaveable { mutableStateOf(false) }
    var auto by rememberSaveable { mutableStateOf(false) }
    // Подборка из другого списка: «Поды деплоймента», «Поды на ноде»
    var labelSel by rememberSaveable { mutableStateOf<String?>(null) }
    var fieldSel by rememberSaveable { mutableStateOf<String?>(null) }
    var hasMetrics by remember { mutableStateOf(false) }
    var viewer by remember { mutableStateOf<Viewer?>(null) }
    var editing by remember { mutableStateOf<Editing?>(null) }
    var pending by remember { mutableStateOf<Pair<KItem, KAction>?>(null) }
    var scaling by remember { mutableStateOf<Pair<String, Int>?>(null) }

    fun toast(s: String) = Toast.makeText(ctx, s, Toast.LENGTH_LONG).show()

    val ui = Ui(
        view = { viewer = it },
        edit = { editing = it },
        scale = { path, cur -> scaling = path to cur },
        select = { t, label, field ->
            tab = t.ordinal
            labelSel = label
            fieldSel = field
            query = ""
        },
        openPod = onOpenPod,
        secret = { title, data ->
            scope.launch {
                if (!Auth.confirm(ctx, "Показать секрет $title")) return@launch
                viewer = Viewer("Секрет $title") { _ ->
                    data.keys().asSequence().joinToString("\n\n") { k ->
                        val v = runCatching { String(android.util.Base64.decode(data.optString(k), android.util.Base64.DEFAULT)) }.getOrDefault("(не base64)")
                        "$k:\n$v"
                    }.ifEmpty { "(пусто)" }
                }
            }
        },
    )

    LaunchedEffect(cluster, connectAttempt) {
        connectError = null
        vpnIntent = null
        try {
            if (via != null) dev.rackly.ssh.Connector.exec(ctx, via, "true", 20) // поднять VPN/SSH заранее — понятные ошибки
            if (connectAttempt > 0) KubeClients.forget(cluster.id)
            val c = KubeClients.get(ctx, cluster, via)
            namespaces = runCatching {
                val arr = c.get("/api/v1/namespaces").optJSONArray("items") ?: JSONArray()
                List(arr.length()) { arr.getJSONObject(it).getJSONObject("metadata").getString("name") }.sorted()
            }.getOrDefault(emptyList())
            if (ns == null && c.defaultNamespace != null && c.defaultNamespace in namespaces) ns = c.defaultNamespace
            client = c
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            connectError = describeError(e)
            vpnIntent = e.chain().filterIsInstance<VpnPermissionNeeded>().firstOrNull()?.intent
        }
    }

    LaunchedEffect(client, tab, ns, reload, labelSel, fieldSel) {
        val c = client ?: return@LaunchedEffect
        loading = true
        error = null
        try {
            val t = KTab.entries[tab]
            val nsq = if (t.nsScoped) ns else null
            rows = when (t) {
                KTab.PODS -> pods(c, nsq, labelSel, fieldSel, ui).also { r -> hasMetrics = r.any { it.cpu != null } }
                KTab.DEPLOYS -> workloads(c, nsq, "deployments", "Deployment", ui)
                KTab.STS -> workloads(c, nsq, "statefulsets", "StatefulSet", ui)
                KTab.DS -> workloads(c, nsq, "daemonsets", "DaemonSet", ui)
                KTab.JOBS -> jobs(c, nsq, ui)
                KTab.CRON -> cronJobs(c, nsq, ui)
                KTab.SVC -> services(c, nsq, ui)
                KTab.ING -> ingresses(c, nsq, ui)
                KTab.CM -> configMaps(c, nsq, ui)
                KTab.SECRETS -> secrets(c, nsq, ui)
                KTab.PVC -> pvcs(c, nsq, ui)
                KTab.NODES -> nodes(c, ui).also { r -> hasMetrics = r.any { it.cpu != null } }
                KTab.EVENTS -> events(c, nsq)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = describeError(e)
        }
        loading = false
    }

    // Автообновление каждые 5 секунд
    LaunchedEffect(auto, client) {
        while (auto && client != null) {
            delay(5000)
            reload++
        }
    }

    fun act(item: KItem, a: KAction) {
        val c = client ?: return
        scope.launch {
            try {
                if (a.confirm && !Auth.confirm(ctx, "${a.label}: ${item.title}")) return@launch
                a.run(c)?.let { toast(it) }
                reload++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Ошибка: " + describeError(e))
            }
        }
    }

    val current = KTab.entries[tab]
    val shown = remember(rows, query, problemsOnly, sort) {
        rows.asSequence()
            .filter { !problemsOnly || it.health == "bad" || it.health == "warn" }
            .filter { query.isBlank() || it.title.contains(query, true) || it.subtitle.contains(query, true) }
            .toList()
            .let { list ->
                if (current == KTab.EVENTS && sort == Sort.STATUS) list // события и так по времени
                else list.sortedWith(
                    when (sort) {
                        Sort.STATUS -> compareBy<KItem>({ rank(it.health) }, { it.ns }, { it.title })
                        Sort.NEW -> compareByDescending<KItem> { it.created }.thenBy { it.title }
                        Sort.OLD -> compareBy<KItem> { it.created }.thenBy { it.title }
                        Sort.NAME -> compareBy<KItem> { it.title.lowercase() }
                        Sort.NAMESPACE -> compareBy<KItem>({ it.ns }, { it.title })
                        Sort.RESTARTS -> compareByDescending<KItem> { it.restarts }.thenBy { it.title }
                        Sort.CPU -> compareByDescending<KItem> { it.cpu ?: -1 }.thenBy { it.title }
                        Sort.MEM -> compareByDescending<KItem> { it.mem ?: -1 }.thenBy { it.title }
                    }
                )
            }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    if (searching) {
                        OutlinedTextField(
                            query, { query = it },
                            placeholder = { Text("Поиск: имя, статус, нода…") },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else Column {
                        Text("☸ " + cluster.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            (via?.let { "через ${it.name}" } ?: "напрямую") + if (auto) " · автообновление" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад") } },
                actions = {
                    IconButton(onClick = { if (searching) query = ""; searching = !searching }) {
                        Icon(if (searching) Icons.Filled.Close else Icons.Filled.Search, contentDescription = "Поиск")
                    }
                    IconButton(onClick = { if (client == null) connectAttempt++ else reload++ }) { Icon(Icons.Filled.Refresh, contentDescription = "Обновить") }
                    Box {
                        IconButton(onClick = { extraMenu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Ещё") }
                        DropdownMenu(expanded = extraMenu, onDismissRequest = { extraMenu = false }) {
                            DropdownMenuItem(text = { Text("Helm-релизы") }, enabled = client != null, onClick = { extraMenu = false; showHelm = true })
                            DropdownMenuItem(text = { Text("Применить YAML") }, enabled = client != null, onClick = { extraMenu = false; showApply = true })
                        }
                    }
                },
            )
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).imePadding()) {
            ScrollableTabRow(selectedTabIndex = tab, edgePadding = 8.dp) {
                KTab.entries.forEachIndexed { i, t ->
                    Tab(selected = tab == i, onClick = { tab = i; labelSel = null; fieldSel = null }, text = { Text(t.label) })
                }
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (current.nsScoped) Box {
                    FilterChip(selected = ns != null, onClick = { nsMenu = true }, label = { Text("ns: " + (ns ?: "все") + " ▾") })
                    DropdownMenu(expanded = nsMenu, onDismissRequest = { nsMenu = false }) {
                        DropdownMenuItem(text = { Text("все") }, onClick = { nsMenu = false; ns = null })
                        namespaces.forEach { n -> DropdownMenuItem(text = { Text(n) }, onClick = { nsMenu = false; ns = n }) }
                    }
                }
                Box {
                    FilterChip(selected = sort != Sort.STATUS, onClick = { sortMenu = true }, label = { Text("⇅ " + sort.label.substringBefore(" (")) })
                    DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                        Sort.entries.filter { (it != Sort.CPU && it != Sort.MEM) || hasMetrics }
                            .filter { it != Sort.RESTARTS || current == KTab.PODS }
                            .forEach { s ->
                                DropdownMenuItem(text = { Text((if (s == sort) "✓ " else "") + s.label) }, onClick = { sortMenu = false; sort = s })
                            }
                    }
                }
                FilterChip(selected = problemsOnly, onClick = { problemsOnly = !problemsOnly }, label = { Text("Только проблемные") })
                FilterChip(selected = auto, onClick = { auto = !auto }, label = { Text("Авто 5 с") })
            }
            if (labelSel != null || fieldSel != null) Row(Modifier.padding(horizontal = 8.dp)) {
                InputChip(
                    selected = true,
                    onClick = { labelSel = null; fieldSel = null },
                    label = { Text(listOfNotNull(labelSel, fieldSel).joinToString(", ")) },
                    trailingIcon = { Icon(Icons.Filled.Close, contentDescription = "Сбросить", modifier = Modifier.size(16.dp)) },
                )
            }
            if (loading && rows.isNotEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth()) else HorizontalDivider()
            when {
                connectError != null -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(connectError ?: "", color = MaterialTheme.colorScheme.error)
                    val intent = vpnIntent
                    if (intent != null) Button(onClick = { requestVpn(intent) { connectAttempt++ } }) { Text("Разрешить VPN") }
                    else OutlinedButton(onClick = { connectAttempt++ }) { Text("Повторить") }
                }
                client == null || (loading && rows.isEmpty()) -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                error != null -> Column(Modifier.padding(16.dp)) {
                    Text(error ?: "", color = MaterialTheme.colorScheme.error)
                    OutlinedButton(onClick = { reload++ }) { Text("Повторить") }
                }
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    item {
                        val bad = rows.count { it.health == "bad" }
                        val warn = rows.count { it.health == "warn" }
                        Text(
                            "Показано ${shown.size} из ${rows.size}" +
                                (if (bad > 0) " · ошибок $bad" else "") + (if (warn > 0) " · внимание $warn" else "") +
                                if (current == KTab.PODS && !hasMetrics) " · метрик нет (metrics-server)" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                    }
                    items(shown, key = { it.key }) { row ->
                        KRow(row, onAction = { a -> if (a.confirm) pending = row to a else act(row, a) })
                        HorizontalDivider()
                    }
                    if (shown.isEmpty()) item {
                        Text(
                            if (rows.isEmpty()) "Пусто" else "Ничего не найдено",
                            modifier = Modifier.padding(16.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }

    viewer?.let { v -> client?.let { c -> KubeViewerSheet(v, c) { viewer = null } } }
    editing?.let { e ->
        client?.let { c ->
            KubeEditor(e, onDismiss = { editing = null }) { text ->
                scope.launch {
                    try {
                        JSONObject(text) // проверить, что это JSON
                        c.put(e.path, text)
                        toast("Сохранено")
                        editing = null
                        reload++
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        toast("Не сохранилось: " + (if (ex is org.json.JSONException) "это не JSON: ${ex.message}" else describeError(ex)))
                    }
                }
            }
        }
    }
    pending?.let { (item, a) ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("${a.label}: ${item.title}?") },
            confirmButton = { TextButton(onClick = { pending = null; act(item, a) }) { Text(a.label) } },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Отмена") } },
        )
    }
    if (showHelm) client?.let { HelmDialog(it, onDismiss = { showHelm = false }) }
    if (showApply) client?.let { ApplyYamlDialog(it, ns ?: "default", onDismiss = { showApply = false; reload++ }) }
    scaling?.let { (path, current) ->
        var value by remember(path) { mutableStateOf(current.toString()) }
        AlertDialog(
            onDismissRequest = { scaling = null },
            title = { Text("Масштаб: ${path.substringAfterLast('/')}") },
            text = {
                Column {
                    val top = maxOf(10, current * 2)
                    androidx.compose.material3.Slider(
                        value = (value.toIntOrNull() ?: 0).coerceIn(0, top).toFloat(),
                        onValueChange = { value = it.toInt().toString() },
                        valueRange = 0f..top.toFloat(), steps = (top - 1).coerceAtLeast(0),
                    )
                    OutlinedTextField(
                        value, { value = it.filter(Char::isDigit).take(3) },
                        label = { Text("Реплик") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = value.isNotEmpty(), onClick = {
                    val n = value.toInt()
                    scaling = null
                    val c = client
                    if (c != null) scope.launch {
                        try {
                            c.patch("$path/scale", """{"spec":{"replicas":$n}}""")
                            toast("${path.substringAfterLast('/')}: реплик $n")
                            reload++
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            toast("Ошибка: " + describeError(e))
                        }
                    }
                }) { Text("Применить") }
            },
            dismissButton = { TextButton(onClick = { scaling = null }) { Text("Отмена") } },
        )
    }
}

private fun rank(h: String) = when (h) { "bad" -> 0; "warn" -> 1; "ok" -> 2; else -> 3 }

@Composable
private fun KRow(item: KItem, onAction: (KAction) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { item.open?.invoke() ?: run { if (item.actions.isNotEmpty()) menu = true } }
            .padding(start = 16.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(10.dp).background(healthColor(item.health), CircleShape))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(item.title, fontFamily = Mono, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(item.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
        if (item.actions.isNotEmpty()) Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Действия") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                item.actions.forEach { a -> DropdownMenuItem(text = { Text(a.label) }, onClick = { menu = false; onAction(a) }) }
            }
        } else Spacer(Modifier.width(16.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun KubeViewerSheet(v: Viewer, client: KubeClient, onDismiss: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    var text by remember(v) { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(v, attempt) {
        text = null
        text = try {
            v.load(client)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "Ошибка: " + describeError(e)
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 16.dp).navigationBarsPadding().padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(v.title, style = MaterialTheme.typography.titleMedium)
            val t = text
            if (t == null) CircularProgressIndicator(Modifier.size(24.dp)) else {
                Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
                    Box(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
                        SelectionContainer {
                            Text(t.ifEmpty { "(пусто)" }, fontFamily = Mono, fontSize = 11.sp, lineHeight = 15.sp, modifier = Modifier.horizontalScroll(rememberScrollState()).padding(10.dp))
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { attempt++ }) { Text("Обновить") }
                    OutlinedButton(onClick = { clipboard.setText(AnnotatedString(t)) }) { Text("Копировать") }
                }
            }
        }
    }
}

@Composable
private fun KubeEditor(e: Editing, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember(e) { mutableStateOf(e.json) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(e.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Правка объекта целиком (как kubectl edit). Поле resourceVersion не трогайте.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    text, { text = it },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono, fontSize = 11.sp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 460.dp),
                )
            }
        },
        confirmButton = { TextButton(enabled = text != e.json, onClick = { onSave(text) }) { Text("Сохранить") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

// ---------- величины ----------

/** CPU из Kubernetes («250m», «1», «12345n») → милликоры. */
internal fun cpuMilli(q: String?): Long? {
    if (q.isNullOrBlank()) return null
    return runCatching {
        when {
            q.endsWith("n") -> q.dropLast(1).toLong() / 1_000_000
            q.endsWith("u") -> q.dropLast(1).toLong() / 1_000
            q.endsWith("m") -> q.dropLast(1).toLong()
            else -> (q.toDouble() * 1000).toLong()
        }
    }.getOrNull()
}

/** Память («64Mi», «1Gi», «500M», «12345») → байты. */
internal fun memBytes(q: String?): Long? {
    if (q.isNullOrBlank()) return null
    val units = listOf("Ki" to 1024L, "Mi" to 1024L * 1024, "Gi" to 1024L * 1024 * 1024, "Ti" to 1024L * 1024 * 1024 * 1024,
        "k" to 1000L, "K" to 1000L, "M" to 1000_000L, "G" to 1000_000_000L, "T" to 1000_000_000_000L)
    return runCatching {
        units.firstOrNull { q.endsWith(it.first) }?.let { (u, m) -> (q.dropLast(u.length).toDouble() * m).toLong() } ?: q.toDouble().toLong()
    }.getOrNull()
}

internal fun fmtCpu(m: Long) = if (m >= 1000) "%.1f".format(m / 1000.0) + " CPU" else "${m}m"
internal fun fmtMem(b: Long) = when {
    b >= 1L shl 30 -> "%.1fGi".format(b / (1L shl 30).toDouble())
    b >= 1L shl 20 -> "${b shr 20}Mi"
    else -> "${b shr 10}Ki"
}

private fun created(meta: JSONObject?): Long =
    runCatching { java.time.Instant.parse(meta?.optString("creationTimestamp")).toEpochMilli() }.getOrDefault(0L)

// ---------- загрузка списков ----------

private fun nsPath(ns: String?, resource: String, api: String = "/api/v1") =
    if (ns == null) "$api/$resource" else "$api/namespaces/${enc(ns)}/$resource"

private fun itemsOf(o: JSONObject): List<JSONObject> = (o.optJSONArray("items") ?: JSONArray()).let { a -> List(a.length()) { a.getJSONObject(it) } }

/** Объект без служебного managedFields — для просмотра и правки. */
private fun clean(o: JSONObject): JSONObject = JSONObject(o.toString()).also { it.optJSONObject("metadata")?.remove("managedFields") }

private fun commonActions(c: String, path: String, title: String, ui: Ui, editable: Boolean = true, deletable: Boolean = true): List<KAction> = listOfNotNull(
    KAction("Подробно (JSON)") { ui.view(Viewer(title) { cl -> clean(cl.get(path)).toString(2) }); null },
    if (editable) KAction("Изменить (JSON)") { cl -> ui.edit(Editing("$c $title", path, clean(cl.get(path)).toString(2))); null } else null,
    if (deletable) KAction("Удалить", confirm = true) { cl -> cl.delete(path); "$title удалён" } else null,
)

private suspend fun podMetrics(c: KubeClient, ns: String?): Map<String, Pair<Long, Long>> = runCatching {
    itemsOf(c.get(nsPath(ns, "pods", "/apis/metrics.k8s.io/v1beta1"))).associate { m ->
        val meta = m.getJSONObject("metadata")
        var cpu = 0L
        var mem = 0L
        val cs = m.optJSONArray("containers") ?: JSONArray()
        for (i in 0 until cs.length()) {
            val u = cs.getJSONObject(i).optJSONObject("usage")
            cpu += cpuMilli(u?.optString("cpu")) ?: 0
            mem += memBytes(u?.optString("memory")) ?: 0
        }
        "${meta.optString("namespace")}/${meta.optString("name")}" to (cpu to mem)
    }
}.getOrDefault(emptyMap())

private suspend fun pods(c: KubeClient, ns: String?, labelSel: String?, fieldSel: String?, ui: Ui): List<KItem> {
    val q = listOfNotNull(labelSel?.let { "labelSelector=" + enc(it) }, fieldSel?.let { "fieldSelector=" + enc(it) }).joinToString("&")
    val list = itemsOf(c.get(nsPath(ns, "pods") + if (q.isNotEmpty()) "?$q" else ""))
    val metrics = podMetrics(c, ns)
    return list.map { o ->
        val meta = o.getJSONObject("metadata")
        val pns = meta.getString("namespace")
        val name = meta.getString("name")
        val status = o.optJSONObject("status") ?: JSONObject()
        val cs = status.optJSONArray("containerStatuses") ?: JSONArray()
        var ready = 0
        var restarts = 0
        for (j in 0 until cs.length()) {
            val s = cs.getJSONObject(j)
            if (s.optBoolean("ready")) ready++
            restarts += s.optInt("restartCount")
        }
        val (state, health) = podState(o)
        val containers = o.optJSONObject("spec")?.optJSONArray("containers")?.let { a -> List(a.length()) { a.getJSONObject(it).getString("name") } }.orEmpty()
        val base = "/api/v1/namespaces/${enc(pns)}/pods/${enc(name)}"
        val m = metrics["$pns/$name"]
        val node = o.optJSONObject("spec")?.optString("nodeName").orEmpty()
        val exec = if (containers.size <= 1) listOf(KAction("Терминал (exec)") { ui.openPod(pns, name, null, 1); null })
        else containers.map { cn -> KAction("Терминал: $cn") { ui.openPod(pns, name, cn, 1); null } }
        KItem(
            key = "$pns/$name",
            title = name,
            subtitle = "$pns · $state · готово $ready/${cs.length()}" +
                (if (restarts > 0) " · рестартов $restarts" else "") + " · ${kubeAge(meta.optString("creationTimestamp"))}" +
                (m?.let { " · CPU ${fmtCpu(it.first)} · RAM ${fmtMem(it.second)}" } ?: "") +
                (if (node.isNotEmpty()) " · $node" else ""),
            health = health,
            ns = pns,
            created = created(meta),
            restarts = restarts,
            cpu = m?.first,
            mem = m?.second,
            open = { ui.openPod(pns, name, null, 0) },
            actions = exec + listOf(
                KAction("Логи") { ui.openPod(pns, name, null, 2); null },
                KAction("Файлы") { ui.openPod(pns, name, null, 4); null },
                KAction("Экран (VNC / веб)") { ui.openPod(pns, name, null, POD_TAB_SCREEN); null },
                KAction("Логи прошлого запуска (быстро)") { ui.view(Viewer("Логи $name (previous)") { it.text("$base/log?tailLines=300&previous=true") }); null },
                KAction("Перезапустить (удалить под)", confirm = true) { it.delete(base); "Под $name удалён — контроллер создаст новый" },
                KAction("Удалить сразу (без ожидания)", confirm = true) { it.delete("$base?gracePeriodSeconds=0"); "Под $name удалён" },
                KAction("Подробно (JSON)") { ui.view(Viewer(name) { cl -> clean(cl.get(base)).toString(2) }); null },
            ),
        )
    }
}

private suspend fun workloads(c: KubeClient, ns: String?, resource: String, kind: String, ui: Ui): List<KItem> =
    itemsOf(c.get(nsPath(ns, resource, "/apis/apps/v1"))).map { o ->
        val meta = o.getJSONObject("metadata")
        val wns = meta.getString("namespace")
        val name = meta.getString("name")
        val spec = o.optJSONObject("spec") ?: JSONObject()
        val st = o.optJSONObject("status") ?: JSONObject()
        val ds = kind == "DaemonSet"
        val want = if (ds) st.optInt("desiredNumberScheduled") else spec.optInt("replicas", 1)
        val ready = if (ds) st.optInt("numberReady") else st.optInt("readyReplicas")
        val paused = spec.optBoolean("paused")
        val base = "/apis/apps/v1/namespaces/${enc(wns)}/$resource/${enc(name)}"
        val selector = spec.optJSONObject("selector")?.optJSONObject("matchLabels")?.let { l ->
            l.keys().asSequence().joinToString(",") { "$it=${l.optString(it)}" }
        }
        val images = spec.optJSONObject("template")?.optJSONObject("spec")?.optJSONArray("containers")?.let { a ->
            (0 until a.length()).joinToString(", ") { a.getJSONObject(it).optString("image").substringAfterLast('/') }
        }.orEmpty()
        KItem(
            key = "$wns/$name",
            title = name,
            subtitle = "$wns · готово $ready/$want" + (if (paused) " · ⏸ на паузе" else "") +
                " · ${kubeAge(meta.optString("creationTimestamp"))}" + (if (images.isNotEmpty()) " · $images" else ""),
            health = when {
                want == 0 -> "off"
                ready >= want -> "ok"
                ready == 0 -> "bad"
                else -> "warn"
            },
            ns = wns,
            created = created(meta),
            open = selector?.let { s -> { ui.select(KTab.PODS, s, null) } },
            actions = listOfNotNull(
                selector?.let { s -> KAction("Поды") { ui.select(KTab.PODS, s, null); null } },
                KAction("Перезапустить (rollout restart)", confirm = true) {
                    it.patch(
                        base,
                        """{"spec":{"template":{"metadata":{"annotations":{"kubectl.kubernetes.io/restartedAt":"${java.time.Instant.now()}"}}}}}""",
                        "application/strategic-merge-patch+json",
                    )
                    "$name перезапускается"
                },
                if (!ds) KAction("Масштаб…") { ui.scale(base, want); null } else null,
                if (!ds) KAction("Остановить (0 реплик)", confirm = true) { it.patch("$base/scale", """{"spec":{"replicas":0}}"""); "$name остановлен" } else null,
                if (kind == "Deployment") KAction(if (paused) "Снять с паузы" else "Пауза выкатки") {
                    it.patch(base, """{"spec":{"paused":${!paused}}}"""); if (paused) "$name снят с паузы" else "$name на паузе"
                } else null,
            ) + commonActions(kind, base, name, ui),
        )
    }

private suspend fun jobs(c: KubeClient, ns: String?, ui: Ui): List<KItem> = itemsOf(c.get(nsPath(ns, "jobs", "/apis/batch/v1"))).map { o ->
    val meta = o.getJSONObject("metadata")
    val jns = meta.getString("namespace")
    val name = meta.getString("name")
    val st = o.optJSONObject("status") ?: JSONObject()
    val want = o.optJSONObject("spec")?.optInt("completions", 1) ?: 1
    val ok = st.optInt("succeeded")
    val failed = st.optInt("failed")
    val active = st.optInt("active")
    val base = "/apis/batch/v1/namespaces/${enc(jns)}/jobs/${enc(name)}"
    KItem(
        key = "$jns/$name",
        title = name,
        subtitle = "$jns · выполнено $ok/$want" + (if (active > 0) " · идёт $active" else "") + (if (failed > 0) " · ошибок $failed" else "") +
            " · ${kubeAge(meta.optString("creationTimestamp"))}",
        health = when {
            failed > 0 && ok < want -> "bad"
            active > 0 -> "warn"
            ok >= want -> "ok"
            else -> "off"
        },
        ns = jns,
        created = created(meta),
        open = { ui.select(KTab.PODS, "job-name=$name", null) },
        actions = listOf(
            KAction("Поды") { ui.select(KTab.PODS, "job-name=$name", null); null },
            KAction("Подробно (JSON)") { ui.view(Viewer(name) { cl -> clean(cl.get(base)).toString(2) }); null },
            KAction("Удалить вместе с подами", confirm = true) { it.delete("$base?propagationPolicy=Background"); "$name удалён" },
        ),
    )
}

private suspend fun cronJobs(c: KubeClient, ns: String?, ui: Ui): List<KItem> = itemsOf(c.get(nsPath(ns, "cronjobs", "/apis/batch/v1"))).map { o ->
    val meta = o.getJSONObject("metadata")
    val cns = meta.getString("namespace")
    val name = meta.getString("name")
    val spec = o.optJSONObject("spec") ?: JSONObject()
    val suspended = spec.optBoolean("suspend")
    val last = o.optJSONObject("status")?.optString("lastScheduleTime")
    val base = "/apis/batch/v1/namespaces/${enc(cns)}/cronjobs/${enc(name)}"
    KItem(
        key = "$cns/$name",
        title = name,
        subtitle = "$cns · «${spec.optString("schedule")}»" + (if (suspended) " · ⏸ приостановлен" else "") +
            (if (!last.isNullOrEmpty()) " · последний запуск ${kubeAge(last)} назад" else "") + " · ${kubeAge(meta.optString("creationTimestamp"))}",
        health = if (suspended) "off" else "ok",
        ns = cns,
        created = created(meta),
        actions = listOf(
            KAction("Запустить сейчас", confirm = true) { cl ->
                val jobSpec = spec.optJSONObject("jobTemplate")?.optJSONObject("spec") ?: JSONObject()
                val jobName = (name.take(40) + "-manual-" + System.currentTimeMillis() / 1000).take(63)
                val job = JSONObject()
                    .put("apiVersion", "batch/v1").put("kind", "Job")
                    .put("metadata", JSONObject().put("name", jobName).put("namespace", cns)
                        .put("annotations", JSONObject().put("cronjob.kubernetes.io/instantiate", "manual")))
                    .put("spec", jobSpec)
                cl.post("/apis/batch/v1/namespaces/${enc(cns)}/jobs", job.toString())
                "Создан Job $jobName"
            },
            KAction(if (suspended) "Возобновить расписание" else "Приостановить расписание") {
                it.patch(base, """{"spec":{"suspend":${!suspended}}}"""); if (suspended) "$name возобновлён" else "$name приостановлен"
            },
            KAction("Jobs этого расписания") { ui.select(KTab.JOBS, null, null); null },
        ) + commonActions("CronJob", base, name, ui),
    )
}

private suspend fun services(c: KubeClient, ns: String?, ui: Ui): List<KItem> = itemsOf(c.get(nsPath(ns, "services"))).map { o ->
    val meta = o.getJSONObject("metadata")
    val sns = meta.getString("namespace")
    val name = meta.getString("name")
    val spec = o.optJSONObject("spec") ?: JSONObject()
    val ports = spec.optJSONArray("ports")?.let { a ->
        (0 until a.length()).joinToString(", ") { a.getJSONObject(it).let { p ->
            "${p.optInt("port")}" + (if (p.has("nodePort")) ":${p.optInt("nodePort")}" else "") + "/${p.optString("protocol", "TCP")}"
        } }
    }.orEmpty()
    val lb = o.optJSONObject("status")?.optJSONObject("loadBalancer")?.optJSONArray("ingress")?.optJSONObject(0)?.let { it.optString("ip").ifEmpty { it.optString("hostname") } }
    val selector = spec.optJSONObject("selector")?.let { l -> l.keys().asSequence().joinToString(",") { "$it=${l.optString(it)}" } }?.takeIf { it.isNotEmpty() }
    val base = "/api/v1/namespaces/${enc(sns)}/services/${enc(name)}"
    KItem(
        key = "$sns/$name",
        title = name,
        subtitle = "$sns · ${spec.optString("type")} · ${spec.optString("clusterIP")}" + (if (!lb.isNullOrEmpty()) " · внешний $lb" else "") +
            (if (ports.isNotEmpty()) " · $ports" else "") + " · ${kubeAge(meta.optString("creationTimestamp"))}",
        health = if (spec.optString("type") == "LoadBalancer" && lb.isNullOrEmpty()) "warn" else "ok",
        ns = sns,
        created = created(meta),
        open = selector?.let { s -> { ui.select(KTab.PODS, s, null) } },
        actions = listOfNotNull(selector?.let { s -> KAction("Поды за сервисом") { ui.select(KTab.PODS, s, null); null } }) +
            commonActions("Service", base, name, ui),
    )
}

private suspend fun ingresses(c: KubeClient, ns: String?, ui: Ui): List<KItem> = itemsOf(c.get(nsPath(ns, "ingresses", "/apis/networking.k8s.io/v1"))).map { o ->
    val meta = o.getJSONObject("metadata")
    val ins = meta.getString("namespace")
    val name = meta.getString("name")
    val hosts = o.optJSONObject("spec")?.optJSONArray("rules")?.let { a -> (0 until a.length()).mapNotNull { a.getJSONObject(it).optString("host").takeIf { h -> h.isNotEmpty() } } }.orEmpty()
    val base = "/apis/networking.k8s.io/v1/namespaces/${enc(ins)}/ingresses/${enc(name)}"
    KItem(
        key = "$ins/$name",
        title = name,
        subtitle = "$ins · ${hosts.joinToString(", ").ifEmpty { "*" }} · ${kubeAge(meta.optString("creationTimestamp"))}",
        health = "ok",
        ns = ins,
        created = created(meta),
        actions = commonActions("Ingress", base, name, ui),
    )
}

private suspend fun configMaps(c: KubeClient, ns: String?, ui: Ui): List<KItem> = itemsOf(c.get(nsPath(ns, "configmaps"))).map { o ->
    val meta = o.getJSONObject("metadata")
    val cns = meta.getString("namespace")
    val name = meta.getString("name")
    val data = o.optJSONObject("data") ?: JSONObject()
    val base = "/api/v1/namespaces/${enc(cns)}/configmaps/${enc(name)}"
    KItem(
        key = "$cns/$name",
        title = name,
        subtitle = "$cns · ключей ${data.length()}: ${data.keys().asSequence().take(5).joinToString(", ")} · ${kubeAge(meta.optString("creationTimestamp"))}",
        health = "ok",
        ns = cns,
        created = created(meta),
        open = { ui.view(Viewer("ConfigMap $name") { _ -> data.keys().asSequence().joinToString("\n\n") { k -> "── $k ──\n${data.optString(k)}" }.ifEmpty { "(пусто)" } }) },
        actions = listOf(
            KAction("Содержимое") { ui.view(Viewer("ConfigMap $name") { _ -> data.keys().asSequence().joinToString("\n\n") { k -> "── $k ──\n${data.optString(k)}" }.ifEmpty { "(пусто)" } }); null },
        ) + commonActions("ConfigMap", base, name, ui),
    )
}

private suspend fun secrets(c: KubeClient, ns: String?, ui: Ui): List<KItem> = itemsOf(c.get(nsPath(ns, "secrets"))).map { o ->
    val meta = o.getJSONObject("metadata")
    val sns = meta.getString("namespace")
    val name = meta.getString("name")
    val data = o.optJSONObject("data") ?: JSONObject()
    val base = "/api/v1/namespaces/${enc(sns)}/secrets/${enc(name)}"
    KItem(
        key = "$sns/$name",
        title = name,
        subtitle = "$sns · ${o.optString("type")} · ключей ${data.length()}: ${data.keys().asSequence().take(5).joinToString(", ")} · ${kubeAge(meta.optString("creationTimestamp"))}",
        health = "ok",
        ns = sns,
        created = created(meta),
        open = { ui.secret(name, data) },
        actions = listOf(KAction("Показать значения") { ui.secret(name, data); null }) +
            commonActions("Secret", base, name, ui, editable = false),
    )
}

private suspend fun pvcs(c: KubeClient, ns: String?, ui: Ui): List<KItem> = itemsOf(c.get(nsPath(ns, "persistentvolumeclaims"))).map { o ->
    val meta = o.getJSONObject("metadata")
    val pns = meta.getString("namespace")
    val name = meta.getString("name")
    val spec = o.optJSONObject("spec") ?: JSONObject()
    val st = o.optJSONObject("status") ?: JSONObject()
    val phase = st.optString("phase")
    val size = st.optJSONObject("capacity")?.optString("storage") ?: spec.optJSONObject("resources")?.optJSONObject("requests")?.optString("storage")
    val base = "/api/v1/namespaces/${enc(pns)}/persistentvolumeclaims/${enc(name)}"
    KItem(
        key = "$pns/$name",
        title = name,
        subtitle = "$pns · $phase · ${size ?: "?"} · ${spec.optString("storageClassName").ifEmpty { "без класса" }} · ${kubeAge(meta.optString("creationTimestamp"))}",
        health = when (phase) { "Bound" -> "ok"; "Pending" -> "warn"; else -> "bad" },
        ns = pns,
        created = created(meta),
        actions = commonActions("PVC", base, name, ui, editable = false),
    )
}

private suspend fun nodes(c: KubeClient, ui: Ui): List<KItem> {
    val metrics = runCatching {
        itemsOf(c.get("/apis/metrics.k8s.io/v1beta1/nodes")).associate { m ->
            m.getJSONObject("metadata").optString("name") to
                ((cpuMilli(m.optJSONObject("usage")?.optString("cpu")) ?: 0L) to (memBytes(m.optJSONObject("usage")?.optString("memory")) ?: 0L))
        }
    }.getOrDefault(emptyMap())
    return itemsOf(c.get("/api/v1/nodes")).map { o ->
        val meta = o.getJSONObject("metadata")
        val name = meta.getString("name")
        val st = o.optJSONObject("status") ?: JSONObject()
        val conds = (st.optJSONArray("conditions") ?: JSONArray()).let { a -> List(a.length()) { a.getJSONObject(it) } }
        val ready = conds.firstOrNull { it.optString("type") == "Ready" }?.optString("status") == "True"
        val pressure = conds.filter { it.optString("type").endsWith("Pressure") && it.optString("status") == "True" }.map { it.optString("type") }
        val roles = meta.optJSONObject("labels")?.keys()?.asSequence()
            ?.filter { it.startsWith("node-role.kubernetes.io/") }?.map { it.substringAfter('/') }?.toList().orEmpty()
        val alloc = st.optJSONObject("allocatable") ?: st.optJSONObject("capacity") ?: JSONObject()
        val cordoned = o.optJSONObject("spec")?.optBoolean("unschedulable") == true
        val m = metrics[name]
        val usage = m?.let { (cpu, mem) ->
            val cpuPct = cpuMilli(alloc.optString("cpu"))?.takeIf { it > 0 }?.let { cpu * 100 / it }
            val memPct = memBytes(alloc.optString("memory"))?.takeIf { it > 0 }?.let { mem * 100 / it }
            " · CPU ${fmtCpu(cpu)}${cpuPct?.let { " ($it%)" } ?: ""} · RAM ${fmtMem(mem)}${memPct?.let { " ($it%)" } ?: ""}"
        } ?: (" · CPU ${alloc.optString("cpu")} · RAM ${alloc.optString("memory")}")
        val base = "/api/v1/nodes/${enc(name)}"
        KItem(
            key = name,
            title = name,
            subtitle = (if (ready) "Ready" else "NotReady") + (if (cordoned) " · ⛔ cordon" else "") +
                (if (roles.isNotEmpty()) " · ${roles.joinToString(",")}" else "") +
                " · ${st.optJSONObject("nodeInfo")?.optString("kubeletVersion")}" + usage +
                (if (pressure.isNotEmpty()) " · ⚠ ${pressure.joinToString()}" else "") + " · ${kubeAge(meta.optString("creationTimestamp"))}",
            health = if (!ready) "bad" else if (pressure.isNotEmpty() || cordoned) "warn" else "ok",
            created = created(meta),
            cpu = m?.first,
            mem = m?.second,
            open = { ui.select(KTab.PODS, null, "spec.nodeName=$name") },
            actions = listOf(
                KAction("Поды на ноде") { ui.select(KTab.PODS, null, "spec.nodeName=$name"); null },
                KAction(if (cordoned) "Разрешить размещение (uncordon)" else "Запретить размещение (cordon)", confirm = !cordoned) {
                    it.patch(base, """{"spec":{"unschedulable":${!cordoned}}}"""); if (cordoned) "$name: размещение разрешено" else "$name: новые поды сюда не попадут"
                },
                KAction("Подробно (JSON)") { ui.view(Viewer(name) { cl -> clean(cl.get(base)).toString(2) }); null },
            ),
        )
    }
}

private suspend fun events(c: KubeClient, ns: String?): List<KItem> {
    val list = itemsOf(c.get(nsPath(ns, "events") + "?limit=500"))
    fun time(o: JSONObject) = o.optString("lastTimestamp").ifEmpty { o.optString("eventTime") }.ifEmpty { o.optJSONObject("metadata")?.optString("creationTimestamp").orEmpty() }
    return list.sortedByDescending { time(it) }.mapIndexed { i, o ->
        val obj = o.optJSONObject("involvedObject") ?: JSONObject()
        val warn = o.optString("type") == "Warning"
        KItem(
            key = "e$i" + o.optJSONObject("metadata")?.optString("uid"),
            title = "${o.optString("reason")} · ${obj.optString("kind")}/${obj.optString("name")}",
            subtitle = "${obj.optString("namespace")} · ${kubeAge(time(o))} назад" +
                (if (o.optInt("count") > 1) " · ×${o.optInt("count")}" else "") + "\n" + o.optString("message"),
            health = if (warn) "warn" else "ok",
            ns = obj.optString("namespace"),
            created = runCatching { java.time.Instant.parse(time(o)).toEpochMilli() }.getOrDefault(0L),
            actions = emptyList(),
        )
    }
}
