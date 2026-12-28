package dev.rackly.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import dev.rackly.ui.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rackly.data.ShareCodec
import dev.rackly.target.Target
import dev.rackly.data.Shortcut
import dev.rackly.data.ShortcutStore
import dev.rackly.data.findNode
import dev.rackly.scenario.ScenarioRun
import dev.rackly.scenario.ScenarioRuns
import kotlinx.coroutines.launch

/**
 * Вкладка «Сценарии»: большие скрипты с папками (как шорткаты), запуск на этом сервере с живым выводом.
 */
@Composable
fun ScenariosTab(target: Target, store: ShortcutStore) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val root by store.root.collectAsStateWithLifecycle()
    val runs by ScenarioRuns.runs.collectAsStateWithLifecycle()
    val run = runs[target.id]
    var showRun by remember { mutableStateOf(false) }
    var path by remember { mutableStateOf(listOf<String>()) }
    val folders = path.mapNotNull { root.findNode(it) }.let { f -> if (f.size == path.size) f else emptyList() }
    val folder = folders.lastOrNull()
    val visible = folder?.children ?: root
    var editing by remember { mutableStateOf<Shortcut?>(null) }
    var editingNew by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Shortcut?>(null) }
    var sharing by remember { mutableStateOf<List<Shortcut>?>(null) }
    var preparing by remember { mutableStateOf<Shortcut?>(null) }
    var menu by remember { mutableStateOf(false) }

    fun toast(s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()

    fun runScenario(node: Shortcut, script: String) {
        scope.launch {
            if (!node.confirm || Auth.confirm(ctx, node.name)) {
                ScenarioRuns.start(ctx, target, node, script)
                showRun = true
            }
        }
    }

    fun importText(text: String) {
        runCatching { ShareCodec.decode(text) }
            .onSuccess { store.add(folder?.id, it); toast("Импортировано сценариев: ${it.sumOf { n -> n.countCommands() }}") }
            .onFailure { toast(it.message ?: "Не удалось прочитать код") }
    }

    if (run != null && showRun) {
        RunView(run, onBack = { showRun = false }, onRerun = { runScenario(run.node, run.script) })
        return
    }
    editing?.let { node ->
        if (!node.isGroup) {
            ScenarioEditor(node, onDismiss = { editing = null }) { result ->
                if (editingNew) store.add(folder?.id, listOf(result)) else store.update(result)
                editing = null
            }
            return
        }
    }

    BackHandler(enabled = path.isNotEmpty()) { path = path.dropLast(1) }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (path.isNotEmpty()) IconButton(onClick = { path = path.dropLast(1) }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
            } else Spacer(Modifier.width(12.dp))
            Text(
                (listOf("Сценарии") + folders.map { it.name }).joinToString(" / "),
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Ещё") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Новый сценарий") }, onClick = {
                        menu = false; editingNew = true; editing = Shortcut(name = "", command = "#!/bin/bash\n\n")
                    })
                    DropdownMenuItem(text = { Text("Новая папка") }, onClick = { menu = false; editingNew = true; editing = Shortcut(name = "") })
                    DropdownMenuItem(text = { Text("Импорт: сканировать QR") }, onClick = {
                        menu = false; scanQr(ctx, onResult = { importText(it) }, onError = { toast(it) })
                    })
                    DropdownMenuItem(text = { Text("Импорт: из буфера обмена") }, onClick = {
                        menu = false; clipboard.getText()?.text?.let { importText(it) } ?: toast("Буфер обмена пуст")
                    })
                    DropdownMenuItem(
                        text = { Text(if (folder != null) "Поделиться этой папкой" else "Поделиться всеми") },
                        onClick = { menu = false; sharing = if (folder != null) listOf(folder) else root },
                    )
                }
            }
        }
        HorizontalDivider()
        LazyColumn(
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (run != null) item {
                val running by run.running.collectAsStateWithLifecycle()
                val code by run.exitCode.collectAsStateWithLifecycle()
                ElevatedCard(onClick = { showRun = true }, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (running) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else Text(if (code == 0) "✓" else "✗", color = if (code == 0) Good else MaterialTheme.colorScheme.error)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(run.title, style = MaterialTheme.typography.titleSmall)
                            Text(
                                if (running) "выполняется — нажмите, чтобы смотреть вывод" else "завершён, код ${code ?: "?"} — открыть вывод",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            items(visible, key = { it.id }) { node ->
                ShortcutRow(
                    node = node,
                    serverName = if (node.sudo) "sudo" else null,
                    onClick = {
                        when {
                            node.isGroup -> path = path + node.id
                            node.variables.isNotEmpty() || node.confirm -> preparing = node
                            else -> runScenario(node, node.command ?: "")
                        }
                    },
                    onEdit = { editingNew = false; editing = node },
                    onShare = { sharing = listOf(node) },
                    onDelete = { deleting = node },
                )
            }
            if (visible.isEmpty()) item {
                Text(
                    "Пусто. ⋮ → «Новый сценарий». Сценарий — это целый скрипт: диагностика, развёртывание, обслуживание. " +
                        "Переменные {{имя}} спросятся перед запуском.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    editing?.let { node ->
        if (node.isGroup) {
            var name by remember(node.id) { mutableStateOf(node.name) }
            AlertDialog(
                onDismissRequest = { editing = null },
                title = { Text(if (editingNew) "Новая папка" else "Папка") },
                text = { OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("Название") }) },
                confirmButton = {
                    TextButton(enabled = name.isNotBlank(), onClick = {
                        val r = node.copy(name = name.trim())
                        if (editingNew) store.add(folder?.id, listOf(r)) else store.update(r)
                        editing = null
                    }) { Text("Сохранить") }
                },
                dismissButton = { TextButton(onClick = { editing = null }) { Text("Отмена") } },
            )
        }
    }
    deleting?.let { node ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Удалить «${node.name}»?") },
            confirmButton = { TextButton(onClick = { store.delete(node.id); deleting = null }) { Text("Удалить") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Отмена") } },
        )
    }
    sharing?.let { nodes ->
        ShareDialog(
            nodes = nodes,
            onCopy = { clipboard.setText(AnnotatedString(it)); toast("Код скопирован") },
            onSendText = { shareText(ctx, "Сценарии Rackly", it) },
            onDismiss = { sharing = null },
        )
    }
    preparing?.let { node ->
        PrepareDialog(node, "${node.name} → ${target.name}", onDismiss = { preparing = null }) { script ->
            preparing = null
            runScenario(node, script)
        }
    }
}

/** Живой вывод сценария: автопрокрутка, ввод в скрипт, Ctrl-C, остановка. */
@Composable
private fun RunView(run: ScenarioRun, onBack: () -> Unit, onRerun: () -> Unit) {
    val output by run.output.collectAsStateWithLifecycle()
    val running by run.running.collectAsStateWithLifecycle()
    val code by run.exitCode.collectAsStateWithLifecycle()
    val error by run.error.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    val vScroll = rememberScrollState()
    var follow by remember { mutableStateOf(true) }
    var input by remember { mutableStateOf("") }
    BackHandler { onBack() }

    LaunchedEffect(output.length) { if (follow) vScroll.scrollTo(vScroll.maxValue) }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "К списку") }
            Column(Modifier.weight(1f)) {
                Text(run.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    when {
                        running -> "выполняется · ${(System.currentTimeMillis() - run.startedAt) / 1000} с"
                        error != null -> "ошибка"
                        else -> "завершён, код ${code ?: "?"}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = when {
                        running -> MaterialTheme.colorScheme.primary
                        code == 0 -> Good
                        else -> MaterialTheme.colorScheme.error
                    },
                )
            }
            if (running) TextButton(onClick = { run.stop() }) { Text("Стоп") }
            else TextButton(onClick = onRerun) { Text("Ещё раз") }
            TextButton(onClick = { clipboard.setText(AnnotatedString(output)) }) { Text("Копировать") }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 12.dp)) }
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest, modifier = Modifier.weight(1f).fillMaxWidth()) {
            Box(Modifier.verticalScroll(vScroll).horizontalScroll(rememberScrollState())) {
                SelectionContainer {
                    Text(
                        output.ifEmpty { if (running) "Запуск…" else "" },
                        fontFamily = Mono,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = follow, onCheckedChange = { follow = it })
            Text("за выводом", style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.weight(1f))
            if (running) OutlinedButton(onClick = { run.send("\u0003") }) { Text("Ctrl-C") }
        }
        if (running) Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                input, { input = it },
                placeholder = { Text("ответ скрипту (y, пароль…)") },
                singleLine = true,
                textStyle = TextStyle(fontFamily = Mono),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { run.send(input + "\n"); input = "" }),
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { run.send(input + "\n"); input = "" }) { Text("Отправить") }
        }
    }
}

/** Полноэкранный редактор сценария. */
@Composable
private fun ScenarioEditor(node: Shortcut, onDismiss: () -> Unit, onSave: (Shortcut) -> Unit) {
    var name by remember(node.id) { mutableStateOf(node.name) }
    var script by remember(node.id) { mutableStateOf(node.command ?: "") }
    var sudo by remember(node.id) { mutableStateOf(node.sudo) }
    var confirm by remember(node.id) { mutableStateOf(node.confirm) }
    BackHandler { onDismiss() }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onDismiss) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Отмена") }
            Text(if (node.name.isEmpty()) "Новый сценарий" else "Сценарий", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            TextButton(
                enabled = name.isNotBlank() && script.isNotBlank(),
                onClick = { onSave(node.copy(name = name.trim(), command = script.trimEnd() + "\n", sudo = sudo, confirm = confirm)) },
            ) { Text("Сохранить") }
        }
        OutlinedTextField(
            name, { name = it },
            label = { Text("Название") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        )
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { sudo = !sudo }) {
                Checkbox(checked = sudo, onCheckedChange = { sudo = it }); Text("через sudo")
            }
            Spacer(Modifier.width(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { confirm = !confirm }) {
                Checkbox(checked = confirm, onCheckedChange = { confirm = it }); Text("подтверждение")
            }
        }
        Text(
            "Bash по умолчанию (или своя строка #!). {{имя}} — спросить значение перед запуском.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest, modifier = Modifier.weight(1f).fillMaxWidth().padding(top = 6.dp)) {
            BasicTextField(
                value = script,
                onValueChange = { script = it },
                textStyle = TextStyle(fontFamily = Mono, fontSize = 13.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurface),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(12.dp),
            )
        }
    }
}
