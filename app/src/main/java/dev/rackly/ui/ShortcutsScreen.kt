package dev.rackly.ui

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import dev.rackly.ui.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rackly.data.Server
import dev.rackly.data.ShareCodec
import dev.rackly.data.Shortcut
import dev.rackly.data.ShortcutStore
import dev.rackly.data.findNode
import dev.rackly.ssh.Connector
import dev.rackly.ssh.VpnPermissionNeeded
import dev.rackly.ssh.describeError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch

private data class RunState(
    val title: String,
    val servers: List<Server>,
    val command: String,
    val running: Boolean = true,
    val output: String? = null,
    val vpnIntent: Intent? = null,
)

/**
 * Дерево шорткатов. fixedServer != null — экран открыт с дашборда, всё запускается на этом сервере.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShortcutsScreen(store: ShortcutStore, servers: List<Server>, fixedServer: Server?, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val requestVpn = LocalVpnPermission.current
    val clipboard = LocalClipboardManager.current
    val root by store.root.collectAsStateWithLifecycle()

    var path by remember { mutableStateOf(listOf<String>()) }
    val folders = path.mapNotNull { root.findNode(it) }.let { f -> if (f.size == path.size) f else emptyList() }
    val folder = folders.lastOrNull()
    val visible = folder?.children ?: root

    var editing by remember { mutableStateOf<Shortcut?>(null) }
    var editingNew by remember { mutableStateOf(false) }
    var addMenu by remember { mutableStateOf(false) }
    var topMenu by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Shortcut?>(null) }
    var sharing by remember { mutableStateOf<List<Shortcut>?>(null) }
    var pickServerFor by remember { mutableStateOf<Shortcut?>(null) }
    var preparing by remember { mutableStateOf<Pair<Shortcut, List<Server>>?>(null) }
    var runState by remember { mutableStateOf<RunState?>(null) }

    BackHandler(enabled = path.isNotEmpty()) { path = path.dropLast(1) }

    fun toast(msg: String) = Toast.makeText(ctx, L.t(msg), Toast.LENGTH_SHORT).show()

    fun execute(title: String, targets: List<Server>, command: String) {
        val state = RunState(title, targets, command)
        runState = state
        scope.launch {
            // На нескольких серверах — параллельно, вывод по каждому отдельным блоком
            val results = targets.map { s ->
                async {
                    s to try {
                        Result.success(Connector.runUser(ctx, s, command, 300))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                }
            }.awaitAll()
            val vpn = results.firstNotNullOfOrNull { (_, r) -> (r.exceptionOrNull() as? VpnPermissionNeeded)?.intent }
            val text = results.joinToString("\n\n") { (s, r) ->
                val body = r.fold({ it }, { "Ошибка: " + describeError(it) })
                if (targets.size == 1) body else "═══ ${s.name} ${if (r.isSuccess) "✓" else "✗"} ═══\n$body"
            }
            if (runState === state) runState = state.copy(running = false, output = text, vpnIntent = vpn)
        }
    }

    fun start(node: Shortcut, targets: List<Server>) {
        val cmd = node.command ?: return
        if (node.variables.isNotEmpty() || node.confirm) preparing = node to targets
        else execute(node.name, targets, cmd)
    }

    fun onTap(node: Shortcut) {
        val bound = node.serverId?.let { id -> servers.firstOrNull { it.id == id } }
        val target = fixedServer ?: bound ?: servers.singleOrNull()
        when {
            target != null -> start(node, listOf(target))
            servers.isEmpty() -> toast("Сначала добавьте сервер")
            else -> pickServerFor = node
        }
    }

    fun importText(text: String) {
        runCatching { ShareCodec.decode(text) }
            .onSuccess { nodes ->
                store.add(folder?.id, nodes)
                toast("Импортировано команд: ${nodes.sumOf { it.countCommands() }}")
            }
            .onFailure { toast(it.message ?: "Не удалось прочитать код") }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(folder?.name ?: "Шорткаты", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            when {
                                folders.size > 1 -> folders.dropLast(1).joinToString(" / ") { it.name }
                                fixedServer != null -> "запуск на ${fixedServer.name}"
                                else -> "свои команды для серверов"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = { if (path.isNotEmpty()) path = path.dropLast(1) else onBack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { topMenu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Ещё") }
                        DropdownMenu(expanded = topMenu, onDismissRequest = { topMenu = false }) {
                            DropdownMenuItem(text = { Text("Импорт: сканировать QR") }, onClick = {
                                topMenu = false
                                scanQr(ctx, onResult = { importText(it) }, onError = { toast(it) })
                            })
                            DropdownMenuItem(text = { Text("Импорт: из буфера обмена") }, onClick = {
                                topMenu = false
                                clipboard.getText()?.text?.let { importText(it) } ?: toast("Буфер обмена пуст")
                            })
                            DropdownMenuItem(
                                text = { Text(if (folder != null) "Поделиться этой папкой" else "Поделиться всеми") },
                                onClick = {
                                    topMenu = false
                                    sharing = if (folder != null) listOf(folder) else root
                                },
                            )
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            Box {
                ExtendedFloatingActionButton(
                    onClick = { addMenu = true },
                    icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                    text = { Text("Добавить") },
                )
                DropdownMenu(expanded = addMenu, onDismissRequest = { addMenu = false }) {
                    DropdownMenuItem(text = { Text("Команду") }, onClick = {
                        addMenu = false
                        editingNew = true
                        editing = Shortcut(name = "", command = "", serverId = null)
                    })
                    DropdownMenuItem(text = { Text("Группу (папку)") }, onClick = {
                        addMenu = false
                        editingNew = true
                        editing = Shortcut(name = "")
                    })
                }
            }
        },
    ) { pad ->
        if (visible.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(pad).padding(32.dp), contentAlignment = Alignment.Center) {
                Text(
                    "Пусто. Добавьте команду или группу — группы работают как папки и могут быть вложенными.\n\n" +
                        "В командах можно писать переменные: kubectl logs {{pod}} — значение спросится перед запуском.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(
                    start = 16.dp, end = 16.dp,
                    top = pad.calculateTopPadding() + 8.dp,
                    bottom = pad.calculateBottomPadding() + 88.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(visible, key = { it.id }) { node ->
                    ShortcutRow(
                        node = node,
                        serverName = node.serverId?.let { id -> servers.firstOrNull { it.id == id }?.name },
                        onClick = { if (node.isGroup) path = path + node.id else onTap(node) },
                        onEdit = { editingNew = false; editing = node },
                        onShare = { sharing = listOf(node) },
                        onDelete = { deleting = node },
                    )
                }
            }
        }
    }

    editing?.let { node ->
        ShortcutEditor(
            node = node,
            isNew = editingNew,
            servers = servers,
            showServer = fixedServer == null,
            onDismiss = { editing = null },
            onDone = { result ->
                if (editingNew) store.add(folder?.id, listOf(result)) else store.update(result)
                editing = null
            },
        )
    }

    deleting?.let { node ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Удалить «${node.name}»?") },
            text = { if (node.isGroup) Text("Вместе с группой удалятся все вложенные шорткаты (${node.countCommands()} команд).") },
            confirmButton = { TextButton(onClick = { store.delete(node.id); deleting = null }) { Text("Удалить") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Отмена") } },
        )
    }

    sharing?.let { nodes ->
        ShareDialog(
            nodes = nodes,
            onCopy = { code -> clipboard.setText(AnnotatedString(code)); toast("Код скопирован") },
            onSendText = { code -> shareText(ctx, "Шорткаты Rackly", code) },
            onDismiss = { sharing = null },
        )
    }

    pickServerFor?.let { node ->
        var chosen by remember(node.id) { mutableStateOf(setOf<String>()) }
        AlertDialog(
            onDismissRequest = { pickServerFor = null },
            title = { Text("На каких серверах выполнить?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable {
                            chosen = if (chosen.size == servers.size) emptySet() else servers.map { it.id }.toSet()
                        },
                    ) {
                        Checkbox(checked = chosen.size == servers.size, onCheckedChange = null)
                        Text("Все серверы", style = MaterialTheme.typography.titleSmall)
                    }
                    servers.forEach { s ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().clickable {
                                chosen = if (s.id in chosen) chosen - s.id else chosen + s.id
                            },
                        ) {
                            Checkbox(checked = s.id in chosen, onCheckedChange = null)
                            Column {
                                Text(s.name)
                                Text(s.address, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = chosen.isNotEmpty(), onClick = {
                    pickServerFor = null
                    start(node, servers.filter { it.id in chosen })
                }) { Text(if (chosen.size > 1) "Выполнить на ${chosen.size}" else "Выполнить") }
            },
            dismissButton = { TextButton(onClick = { pickServerFor = null }) { Text("Отмена") } },
        )
    }

    preparing?.let { (node, targets) ->
        PrepareDialog(
            node = node,
            title = "${node.name} → " + if (targets.size == 1) targets[0].name else "${targets.size} серверов",
            onDismiss = { preparing = null },
            onRun = { cmd ->
                preparing = null
                scope.launch { if (!node.confirm || Auth.confirm(ctx, node.name)) execute(node.name, targets, cmd) }
            },
        )
    }

    runState?.let { r ->
        ModalBottomSheet(onDismissRequest = { runState = null }) {
            Column(
                Modifier.padding(horizontal = 16.dp).navigationBarsPadding().padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(r.title, style = MaterialTheme.typography.titleMedium)
                Text("на " + r.servers.joinToString(", ") { it.name }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    "$ ${r.command}",
                    fontFamily = Mono,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                )
                if (r.running) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text("Выполняется…")
                    }
                }
                r.output?.let { out ->
                    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
                        Box(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                            SelectionContainer {
                                Text(
                                    out,
                                    fontFamily = Mono,
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp,
                                    modifier = Modifier.horizontalScroll(rememberScrollState()).padding(10.dp),
                                )
                            }
                        }
                    }
                }
                val intent = r.vpnIntent
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (intent != null) {
                        Button(onClick = { requestVpn(intent) { execute(r.title, r.servers, r.command) } }) { Text("Разрешить VPN") }
                    } else if (!r.running) {
                        OutlinedButton(onClick = { execute(r.title, r.servers, r.command) }) { Text("Повторить") }
                        r.output?.let { out ->
                            OutlinedButton(onClick = { clipboard.setText(AnnotatedString(out)); toast("Скопировано") }) { Text("Копировать") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ShortcutRow(
    node: Shortcut,
    serverName: String?,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    ElevatedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 12.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(36.dp)
                    .background(
                        if (node.isGroup) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.primaryContainer,
                        MaterialTheme.shapes.small,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (node.isGroup) Icons.AutoMirrored.Filled.KeyboardArrowRight else Icons.Filled.PlayArrow,
                    contentDescription = null,
                    tint = if (node.isGroup) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(node.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (node.isGroup) "группа · команд: ${node.countCommands()}"
                    else (if (serverName != null) "→ $serverName · " else "") + (node.command ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = if (node.isGroup) null else Mono,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Действия") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Изменить") }, onClick = { menu = false; onEdit() })
                    DropdownMenuItem(text = { Text("Поделиться (QR)") }, onClick = { menu = false; onShare() })
                    DropdownMenuItem(text = { Text("Удалить") }, onClick = { menu = false; onDelete() })
                }
            }
        }
    }
}

@Composable
private fun ShortcutEditor(
    node: Shortcut,
    isNew: Boolean,
    servers: List<Server>,
    showServer: Boolean,
    onDismiss: () -> Unit,
    onDone: (Shortcut) -> Unit,
) {
    var name by remember(node.id) { mutableStateOf(node.name) }
    var command by remember(node.id) { mutableStateOf(node.command ?: "") }
    var serverId by remember(node.id) { mutableStateOf(node.serverId) }
    var confirm by remember(node.id) { mutableStateOf(node.confirm) }
    val valid = name.isNotBlank() && (node.isGroup || command.isNotBlank())

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                when {
                    node.isGroup && isNew -> "Новая группа"
                    node.isGroup -> "Группа"
                    isNew -> "Новая команда"
                    else -> "Команда"
                }
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Название") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (!node.isGroup) {
                    OutlinedTextField(
                        command, { command = it },
                        label = { Text("Команда или скрипт") },
                        placeholder = { Text("kubectl logs -n {{namespace}} {{pod}}") },
                        supportingText = { Text("Можно несколько строк. {{имя}} — спросить значение при запуске.") },
                        minLines = 3,
                        maxLines = 10,
                        textStyle = TextStyle(fontFamily = Mono, fontSize = 13.sp),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Ascii,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { confirm = !confirm }) {
                        Checkbox(checked = confirm, onCheckedChange = { confirm = it })
                        Text("Спрашивать подтверждение")
                    }
                    if (showServer && servers.isNotEmpty()) {
                        Text("Сервер", style = MaterialTheme.typography.labelLarge)
                        ServerOption("Выбирать при запуске", serverId == null) { serverId = null }
                        servers.forEach { s -> ServerOption(s.name, serverId == s.id) { serverId = s.id } }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = {
                onDone(
                    node.copy(
                        name = name.trim(),
                        command = if (node.isGroup) null else command.trimEnd(),
                        serverId = if (node.isGroup) null else serverId,
                        confirm = !node.isGroup && confirm,
                    )
                )
            }) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

@Composable
private fun ServerOption(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable(onClick = onSelect)) {
        RadioButton(selected = selected, onClick = onSelect)
        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun PrepareDialog(node: Shortcut, title: String, onDismiss: () -> Unit, onRun: (String) -> Unit) {
    val values = remember(node.id) { mutableStateMapOf<String, String>() }
    val vars = node.variables
    val cmd = Shortcut.substitute(node.command ?: "", values)
    val ready = vars.all { !values[it].isNullOrBlank() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                vars.forEach { v ->
                    OutlinedTextField(
                        value = values[v] ?: "",
                        onValueChange = { values[v] = it },
                        label = { Text(v) },
                        singleLine = true,
                        textStyle = TextStyle(fontFamily = Mono),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Ascii,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (node.confirm) {
                    Text("Команда помечена как требующая подтверждения — проверьте перед запуском:", color = MaterialTheme.colorScheme.error)
                }
                Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.small) {
                    Text(cmd, fontFamily = Mono, fontSize = 12.sp, modifier = Modifier.padding(10.dp))
                }
            }
        },
        confirmButton = { TextButton(enabled = ready, onClick = { onRun(cmd) }) { Text("Выполнить") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

@Composable
internal fun ShareDialog(
    nodes: List<Shortcut>,
    onCopy: (String) -> Unit,
    onSendText: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val code = remember(nodes) { ShareCodec.encode(nodes) }
    val qr = remember(code) { if (code.length <= ShareCodec.QR_LIMIT) qrBitmap(code) else null }
    val count = nodes.sumOf { it.countCommands() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (nodes.size == 1) "Поделиться «${nodes[0].name}»" else "Поделиться шорткатами") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (qr != null) {
                    Image(
                        bitmap = qr,
                        contentDescription = "QR-код",
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(1f)
                            .background(Color.White),
                    )
                    Text("Отсканируйте в Rackly: Шорткаты → ⋮ → Импорт: сканировать QR.", style = MaterialTheme.typography.bodySmall)
                } else {
                    Text("Команд слишком много для одного QR ($count) — отправьте текстом, а на другом телефоне используйте «Импорт из буфера обмена».")
                }
                Text(
                    "Передаются только названия и команды. Ключи, серверы и WireGuard-конфиги не передаются.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSendText(code) }) { Text("Отправить текстом") } },
        dismissButton = { TextButton(onClick = { onCopy(code) }) { Text("Копировать") } },
    )
}
