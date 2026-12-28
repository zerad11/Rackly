package dev.rackly.ui

import kotlinx.coroutines.CancellationException
import android.net.Uri
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.core.content.FileProvider
import dev.rackly.ssh.Connector
import dev.rackly.ssh.shQuote
import kotlinx.coroutines.delay
import java.io.File
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.rackly.target.Target
import dev.rackly.files.FileSource
import dev.rackly.files.RemoteFile
import dev.rackly.files.RemoteFiles
import dev.rackly.files.childOf
import dev.rackly.files.parentOf
import dev.rackly.ssh.describeError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val EDIT_LIMIT = 1024 * 1024

private class OpenFile(val path: String, val text: String, val viaSudo: Boolean)

/** Вкладка «Файлы»: обзор сервера по SFTP, правка текстовых файлов, скачивание и загрузка. */
@Composable
fun FilesTab(target: Target) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var source by remember { mutableStateOf<FileSource?>(null) }
    var path by rememberSaveable(target.id) { mutableStateOf<String?>(null) }
    var items by remember { mutableStateOf<List<RemoteFile>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var showHidden by rememberSaveable { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf<OpenFile?>(null) }
    var menu by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<FileDialog?>(null) }
    var pendingDownload by remember { mutableStateOf<RemoteFile?>(null) }
    var editingPath by remember { mutableStateOf(false) }
    var finding by remember { mutableStateOf(false) }

    fun toast(s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()

    suspend fun src(): FileSource = source ?: target.files(ctx).also { source = it }

    fun op(done: String? = null, block: suspend (FileSource) -> Unit) {
        scope.launch {
            try {
                val s = src()
                block(s)
                done?.let { toast(it) }
                reload++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                source = null
                toast("Ошибка: " + describeError(e))
            }
        }
    }

    LaunchedEffect(target.id, path, reload) {
        loading = true
        error = null
        try {
            val s = src()
            val p = path ?: withContext(Dispatchers.IO) { s.home() }.also { path = it }
            items = withContext(Dispatchers.IO) { s.list(p) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            source = null
            error = describeError(e)
        }
        loading = false
    }

    val uploader = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val dir = path ?: return@rememberLauncherForActivityResult
        if (uri != null) op("Загружено") { s ->
            val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: "file"
            withContext(Dispatchers.IO) {
                ctx.contentResolver.openInputStream(uri)!!.use { input -> s.openWrite(childOf(dir, name)).use { input.copyTo(it) } }
            }
        }
    }
    val downloader = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri: Uri? ->
        val f = pendingDownload ?: return@rememberLauncherForActivityResult
        pendingDownload = null
        if (uri != null) op("Скачано: ${f.name}") { s ->
            withContext(Dispatchers.IO) {
                s.openRead(f.path).use { input -> ctx.contentResolver.openOutputStream(uri)!!.use { input.copyTo(it) } }
            }
        }
    }

    /** Отправить файл в другое приложение (Telegram, почта…): скачиваем во временную папку и отдаём через FileProvider. */
    fun share(f: RemoteFile) {
        toast("Готовлю «${f.name}»…")
        op(null) { s ->
            val dir = File(ctx.cacheDir, "share").apply { deleteRecursively(); mkdirs() }
            val out = File(dir, f.name)
            withContext(Dispatchers.IO) { s.openRead(f.path).use { i -> out.outputStream().use { i.copyTo(it) } } }
            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", out)
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.name.substringAfterLast('.', "").lowercase())
                ?: if (f.name.endsWith(".log") || f.name.endsWith(".conf") || f.name.endsWith(".yml") || f.name.endsWith(".yaml")) "text/plain" else "application/octet-stream"
            val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            ctx.startActivity(Intent.createChooser(send, f.name).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
    }

    fun open(f: RemoteFile) {
        if (f.isDir) {
            path = f.path
            return
        }
        if (f.size > EDIT_LIMIT) {
            pendingDownload = f
            downloader.launch(f.name)
            return
        }
        scope.launch {
            try {
                val s = src()
                var viaSudo = false
                val bytes = try {
                    withContext(Dispatchers.IO) { s.read(f.path, EDIT_LIMIT) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!target.supportsSudo) throw e
                    viaSudo = true
                    RemoteFiles.sudoRead(ctx, target, f.path) // нет прав — пробуем sudo -n
                }
                if (bytes.take(8000).any { it == 0.toByte() }) {
                    toast("Двоичный файл — сохраните его на телефон")
                    pendingDownload = f
                    downloader.launch(f.name)
                } else {
                    editing = OpenFile(f.path, String(bytes), viaSudo)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Не открыть: " + describeError(e))
            }
        }
    }

    BackHandler(enabled = editing == null && path != null && path != "/") { path = parentOf(path!!) }

    editing?.let { file ->
        FileEditor(
            sudo = target.supportsSudo,
            file = file,
            onClose = { editing = null },
            onSave = { text, sudo ->
                scope.launch {
                    try {
                        val s = src()
                        if (sudo) RemoteFiles.sudoWrite(ctx, target, s, file.path, text.toByteArray())
                        else withContext(Dispatchers.IO) { s.write(file.path, text.toByteArray()) }
                        toast("Сохранено")
                        editing = OpenFile(file.path, text, sudo)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        toast("Не сохранилось: " + describeError(e) + if (!sudo && target.supportsSudo) ". Попробуйте «Сохранить через sudo»" else "")
                    }
                }
            },
        )
        return
    }

    Column(Modifier.fillMaxSize()) {
        if (editingPath) PathInput(
            start = path ?: "/",
            showHidden = showHidden,
            list = { dir -> withContext(Dispatchers.IO) { src().list(dir) } },
            onDismiss = { editingPath = false },
            onGo = { p -> editingPath = false; path = p },
            onOpenFile = { f -> editingPath = false; path = parentOf(f.path); open(f) },
        ) else Row(Modifier.fillMaxWidth().padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                (path ?: "…") + "  ✎",
                fontFamily = Mono,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                modifier = Modifier.weight(1f).clickable { editingPath = true }.horizontalScroll(rememberScrollState()).padding(vertical = 12.dp),
            )
            IconButton(onClick = { reload++ }) { Icon(Icons.Filled.Refresh, contentDescription = "Обновить") }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Ещё") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Перейти по пути…") }, onClick = { menu = false; editingPath = true })
                    DropdownMenuItem(text = { Text("Найти файл…") }, onClick = { menu = false; finding = true })
                    DropdownMenuItem(text = { Text("Загрузить файл сюда") }, onClick = { menu = false; uploader.launch(arrayOf("*/*")) })
                    DropdownMenuItem(text = { Text("Новая папка") }, onClick = { menu = false; dialog = FileDialog.NewFolder })
                    DropdownMenuItem(text = { Text("Новый файл") }, onClick = { menu = false; dialog = FileDialog.NewFile })
                    DropdownMenuItem(text = { Text(if (showHidden) "Скрыть скрытые" else "Показать скрытые") }, onClick = { menu = false; showHidden = !showHidden })
                    DropdownMenuItem(text = { Text("Домашняя папка") }, onClick = { menu = false; path = null })
                    DropdownMenuItem(text = { Text("Корень /") }, onClick = { menu = false; path = "/" })
                }
            }
        }
        HorizontalDivider()
        when {
            loading && items.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            error != null -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(error ?: "", color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { reload++ }) { Text("Повторить") }
                if (path != null && path != "/") TextButton(onClick = { path = parentOf(path!!) }) { Text("Наверх") }
            }
            else -> LazyColumn(Modifier.fillMaxSize()) {
                if (path != null && path != "/") item {
                    FileRow(RemoteFile("..", parentOf(path!!), true, 0, 0), onClick = { path = parentOf(path!!) }, menuItems = emptyList())
                }
                val shown = if (showHidden) items else items.filter { !it.name.startsWith(".") }
                items(shown, key = { it.path }) { f ->
                    FileRow(
                        f,
                        onClick = { open(f) },
                        menuItems = buildList {
                            if (!f.isDir) add("Поделиться…" to { share(f) })
                            if (!f.isDir) add("Скачать на телефон" to { pendingDownload = f; downloader.launch(f.name) })
                            add("Переименовать" to { dialog = FileDialog.Rename(f) })
                            add("Удалить" to { dialog = FileDialog.Delete(f) })
                        },
                    )
                }
                if (shown.isEmpty()) item {
                    Text("Папка пуста", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp))
                }
            }
        }
    }

    if (finding) FindDialog(
        target = target,
        startDir = path ?: "/",
        onDismiss = { finding = false },
        onPick = { p, isDir ->
            finding = false
            if (isDir) path = p else {
                path = parentOf(p)
                open(RemoteFile(p.substringAfterLast('/'), p, false, 0, 0))
            }
        },
    )

    val dir = path
    when (val d = dialog) {
        null -> {}
        FileDialog.NewFolder, FileDialog.NewFile -> NameDialog(
            title = if (d == FileDialog.NewFolder) "Новая папка" else "Новый файл",
            initial = "",
            onDismiss = { dialog = null },
        ) { name ->
            dialog = null
            if (dir != null) op() { s ->
                withContext(Dispatchers.IO) {
                    if (d == FileDialog.NewFolder) s.mkdir(childOf(dir, name)) else s.write(childOf(dir, name), ByteArray(0))
                }
            }
        }
        is FileDialog.Rename -> NameDialog("Переименовать", d.file.name, onDismiss = { dialog = null }) { name ->
            dialog = null
            op() { s -> withContext(Dispatchers.IO) { s.rename(d.file.path, childOf(parentOf(d.file.path), name)) } }
        }
        is FileDialog.Delete -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Удалить «${d.file.name}»?") },
            text = { Text(if (d.file.isDir) "Папка будет удалена вместе со всем содержимым. Это не отменить." else "Файл будет удалён с сервера. Это не отменить.") },
            confirmButton = {
                TextButton(onClick = {
                    dialog = null
                    op("Удалено") { s -> withContext(Dispatchers.IO) { s.delete(d.file) } }
                }) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Отмена") } },
        )
    }
}

private sealed interface FileDialog {
    data object NewFolder : FileDialog
    data object NewFile : FileDialog
    data class Rename(val file: RemoteFile) : FileDialog
    data class Delete(val file: RemoteFile) : FileDialog
}

private val dateFmt = SimpleDateFormat("d MMM HH:mm", Locale("ru"))

@Composable
private fun FileRow(f: RemoteFile, onClick: () -> Unit, menuItems: List<Pair<String, () -> Unit>>) {
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(if (f.isDir) "📁" else "📄", fontSize = 20.sp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(f.name + if (f.isLink) " →" else "", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
            if (f.name != "..") Text(
                (if (f.isDir) "папка" else fmtBytes(f.size)) + if (f.mtime > 0) " · " + dateFmt.format(Date(f.mtime * 1000)) else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (menuItems.isNotEmpty()) Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Действия") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                menuItems.forEach { (label, action) ->
                    DropdownMenuItem(text = { Text(label) }, onClick = { menu = false; action() })
                }
            }
        } else Spacer(Modifier.size(48.dp))
    }
}

@Composable
private fun NameDialog(title: String, initial: String, onDismiss: () -> Unit, onOk: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    val valid = name.isNotBlank() && !name.contains('/')
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                name, { name = it },
                singleLine = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
            )
        },
        confirmButton = { TextButton(enabled = valid, onClick = { onOk(name.trim()) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

@Composable
private fun FileEditor(sudo: Boolean, file: OpenFile, onClose: () -> Unit, onSave: (String, Boolean) -> Unit) {
    var text by remember(file) { mutableStateOf(file.text) }
    var menu by remember { mutableStateOf(false) }
    var confirmClose by remember { mutableStateOf(false) }
    val changed = text != file.text
    BackHandler { if (changed) confirmClose = true else onClose() }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { if (changed) confirmClose = true else onClose() }) { Icon(Icons.Filled.Close, contentDescription = "Закрыть") }
            Column(Modifier.weight(1f)) {
                Text(file.path.substringAfterLast('/') + if (changed) " •" else "", style = MaterialTheme.typography.titleSmall, maxLines = 1)
                Text(file.path + if (file.viaSudo) " (sudo)" else "", style = MaterialTheme.typography.bodySmall, fontFamily = Mono, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            TextButton(enabled = changed, onClick = { onSave(text, file.viaSudo) }) { Text("Сохранить") }
            if (sudo) Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Ещё") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Сохранить через sudo") }, onClick = { menu = false; onSave(text, true) })
                }
            }
        }
        HorizontalDivider()
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest, modifier = Modifier.weight(1f).fillMaxWidth()) {
            BasicTextField(
                value = text,
                onValueChange = { text = it },
                textStyle = TextStyle(fontFamily = Mono, fontSize = 13.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurface),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .horizontalScroll(rememberScrollState())
                    .padding(12.dp),
            )
        }
    }

    if (confirmClose) AlertDialog(
        onDismissRequest = { confirmClose = false },
        title = { Text("Закрыть без сохранения?") },
        confirmButton = { TextButton(onClick = { confirmClose = false; onClose() }) { Text("Не сохранять") } },
        dismissButton = { TextButton(onClick = { confirmClose = false; onSave(text, file.viaSudo) }) { Text("Сохранить") } },
    )
}


/** Ввод пути с подсказками, как в адресной строке проводника. */
@Composable
private fun PathInput(
    start: String,
    showHidden: Boolean,
    list: suspend (String) -> List<RemoteFile>,
    onDismiss: () -> Unit,
    onGo: (String) -> Unit,
    onOpenFile: (RemoteFile) -> Unit,
) {
    val initial = if (start.endsWith("/")) start else "$start/"
    var input by remember { mutableStateOf(TextFieldValue(initial, TextRange(initial.length))) }
    val focus = remember { FocusRequester() }
    val text = input.text
    val dir = if (text.endsWith("/")) text.trimEnd('/').ifEmpty { "/" } else parentOf(text)
    val prefix = if (text.endsWith("/")) "" else text.substringAfterLast('/')
    var entries by remember { mutableStateOf<List<RemoteFile>>(emptyList()) }
    var dirError by remember { mutableStateOf(false) }

    LaunchedEffect(dir) {
        delay(120)
        try {
            entries = list(dir)
            dirError = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            entries = emptyList()
            dirError = true
        }
    }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    val suggestions = entries.filter {
        it.name.startsWith(prefix, ignoreCase = true) && (showHidden || prefix.startsWith(".") || !it.name.startsWith("."))
    }.take(40)

    fun go() {
        val t = text.trim()
        val exact = suggestions.firstOrNull { it.name == prefix && prefix.isNotEmpty() }
        when {
            exact != null && !exact.isDir -> onOpenFile(exact)
            t.isEmpty() -> onDismiss()
            else -> onGo(t.trimEnd('/').ifEmpty { "/" })
        }
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        OutlinedTextField(
            value = input,
            onValueChange = { input = it },
            singleLine = true,
            textStyle = TextStyle(fontFamily = Mono, fontSize = 14.sp),
            label = { Text("Путь") },
            isError = dirError,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Go,
            ),
            keyboardActions = KeyboardActions(onGo = { go() }),
            trailingIcon = { IconButton(onClick = onDismiss) { Icon(Icons.Filled.Close, contentDescription = "Отмена") } },
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
        )
        if (dirError) Text("Папка $dir не открывается", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        LazyColumn(Modifier.heightIn(max = 280.dp)) {
            items(suggestions, key = { it.path }) { f ->
                Row(
                    Modifier.fillMaxWidth().clickable {
                        val p = childOf(dir, f.name)
                        if (f.isDir) input = TextFieldValue("$p/", TextRange(p.length + 1)) else onOpenFile(f)
                    }.padding(vertical = 8.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(if (f.isDir) "📁" else "📄")
                    Spacer(Modifier.width(8.dp))
                    Text(f.name + if (f.isDir) "/" else "", fontFamily = Mono, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        HorizontalDivider()
    }
}

/** Поиск файлов на сервере по имени (find). */
@Composable
private fun FindDialog(target: Target, startDir: String, onDismiss: () -> Unit, onPick: (String, Boolean) -> Unit) {
    val ctx = LocalContext.current
    var query by remember { mutableStateOf("") }
    var where by remember { mutableStateOf(startDir) }
    var results by remember { mutableStateOf<List<Pair<String, Boolean>>?>(null) }
    var running by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }

    LaunchedEffect(attempt) {
        if (attempt == 0) return@LaunchedEffect
        running = true
        error = null
        try {
            // Без -printf: в контейнерах (busybox) его нет
            val cmd = "find ${shQuote(where)} -xdev -iname ${shQuote("*$query*")} 2>/dev/null | head -300 | " +
                "while IFS= read -r p; do if [ -d \"\$p\" ]; then echo \"d \$p\"; else echo \"f \$p\"; fi; done"
            val r = target.exec(ctx, cmd, 60)
            results = r.output.lineSequence().filter { it.length > 2 }.map { it.substring(2) to it.startsWith("d") }.toList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = describeError(e)
        }
        running = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Найти файл") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    query, { query = it },
                    label = { Text("Часть имени") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { if (query.isNotBlank()) attempt++ }),
                )
                OutlinedTextField(
                    where, { where = it },
                    label = { Text("Где искать") },
                    singleLine = true,
                    textStyle = TextStyle(fontFamily = Mono),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
                )
                if (running) CircularProgressIndicator(Modifier.size(24.dp))
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                results?.let { res ->
                    Text(if (res.isEmpty()) "Ничего не найдено" else "Найдено: ${res.size}" + if (res.size >= 300) " (показаны первые 300)" else "", style = MaterialTheme.typography.bodySmall)
                    LazyColumn(Modifier.heightIn(max = 320.dp)) {
                        items(res) { (p, isDir) ->
                            Text(
                                (if (isDir) "📁 " else "📄 ") + p,
                                fontFamily = Mono,
                                fontSize = 12.sp,
                                modifier = Modifier.fillMaxWidth().clickable { onPick(p, isDir) }.padding(vertical = 8.dp),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = query.isNotBlank() && !running, onClick = { attempt++ }) { Text("Найти") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } },
    )
}
