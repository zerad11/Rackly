package dev.rackly.ui

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import dev.rackly.ui.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rackly.target.Target
import dev.rackly.data.Shortcut
import dev.rackly.data.ShortcutStore
import dev.rackly.data.findNode
import dev.rackly.term.TermStatus
import dev.rackly.term.Terminals
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private class TermBridge(
    private val onSend: (String) -> Unit,
    private val onResize: (Int, Int) -> Unit,
    private val onReady: (Int, Int) -> Unit,
    private val onTap: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun send(data: String) = onSend(data)

    @JavascriptInterface
    fun resize(cols: Int, rows: Int) {
        main.post { onResize(cols, rows) }
    }

    @JavascriptInterface
    fun ready(cols: Int, rows: Int) {
        main.post { onReady(cols, rows) }
    }

    @JavascriptInterface
    fun tap() {
        main.post { onTap() }
    }
}

private fun WebView.writeBytes(bytes: ByteArray) {
    var off = 0
    while (off < bytes.size) {
        val n = minOf(48 * 1024, bytes.size - off)
        val b64 = Base64.encodeToString(bytes, off, n, Base64.NO_WRAP)
        evaluateJavascript("termWrite('$b64')", null)
        off += n
    }
}

/** Символ с зажатым Ctrl → управляющий код (Ctrl+C = 0x03 и т. д.). */
private fun ctrlOf(c: Char): String = when (c) {
    in 'a'..'z' -> Char(c - 'a' + 1).toString()
    in 'A'..'Z' -> Char(c - 'A' + 1).toString()
    '@', ' ', '2' -> "\u0000"
    '[', '3' -> "\u001b"
    '\\', '4' -> "\u001c"
    ']', '5' -> "\u001d"
    '^', '6' -> "\u001e"
    '_', '-', '7' -> "\u001f"
    '?', '8' -> "\u007f"
    else -> c.toString()
}

/** Терминал с вкладками: несколько оболочек на один сервер. */
@Composable
fun TerminalTab(target: Target, shortcuts: ShortcutStore) {
    var tabs by remember(target.id) { mutableStateOf(Terminals.indices(target.id).ifEmpty { listOf(0) }) }
    var cur by remember(target.id) { mutableIntStateOf(tabs.first()) }
    androidx.compose.runtime.key(cur) {
        TerminalPane(
            target, cur, shortcuts,
            tabs = {
                if (tabs.size > 1) tabs.forEach { i ->
                    Text(
                        "${tabs.indexOf(i) + 1}",
                        modifier = Modifier.padding(horizontal = 2.dp)
                            .background(if (i == cur) MaterialTheme.colorScheme.primaryContainer else Color.Transparent, androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
                            .clickable { cur = i }.padding(horizontal = 9.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                Text("+", modifier = Modifier.clickable {
                    val n = (tabs.maxOrNull() ?: 0) + 1
                    tabs = tabs + n
                    cur = n
                }.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.titleMedium)
            },
            onCloseTab = {
                if (tabs.size > 1) {
                    Terminals.close(target, cur)
                    tabs = tabs - cur
                    cur = tabs.first()
                }
            },
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun TerminalPane(target: Target, index: Int, shortcuts: ShortcutStore, tabs: @Composable () -> Unit, onCloseTab: () -> Unit) {
    val ctx = LocalContext.current
    val session = remember(target, index) { Terminals.get(target, index) }
    val status by session.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val requestVpn = LocalVpnPermission.current
    val keyboard = LocalSoftwareKeyboardController.current
    val clipboard = LocalClipboardManager.current
    val input = remember { TermInputHandle() }
    var ctrl by remember { mutableStateOf(false) }
    var alt by remember { mutableStateOf(false) }
    var fontSize by rememberSaveable { mutableIntStateOf(13) }
    var webView by remember { mutableStateOf<WebView?>(null) }
    var picker by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(false) }
    var paths by remember { mutableStateOf<List<String>?>(null) }
    var pathWord by remember { mutableStateOf("") }

    /** Подсказка путей: абсолютные и ~ — списком с сервера, остальное — обычное дополнение оболочки (Tab Tab). */
    fun suggestPaths() {
        val line = session.currentLine()
        val word = line?.substringAfterLast(' ').orEmpty()
        if (line == null || !(word.startsWith("/") || word.startsWith("~"))) {
            session.send("\t\t")
            return
        }
        pathWord = word
        scope.launch {
            val expr = if (word.startsWith("~")) "\"\$HOME\"" + dev.rackly.ssh.shQuote(word.drop(1)) else dev.rackly.ssh.shQuote(word)
            val back = if (word.startsWith("~")) " | sed \"s|^\$HOME|~|\"" else ""
            val cmd = "w=$expr; compgen -f -- \"\$w\" 2>/dev/null | head -60 | while IFS= read -r p; do if [ -d \"\$p\" ]; then echo \"\$p/\"; else echo \"\$p\"; fi; done$back"
            paths = runCatching { target.exec(ctx, "bash -c " + dev.rackly.ssh.shQuote(cmd), 15).output.lines().filter { it.isNotBlank() } }.getOrDefault(emptyList())
        }
    }

    fun connect() {
        scope.launch { session.connect(ctx) }
    }

    fun typed(text: String) {
        if (text.isEmpty()) return
        var t = text
        if (ctrl) {
            t = ctrlOf(t[0]) + t.substring(1)
            ctrl = false
        }
        if (alt) {
            t = "\u001b" + t
            alt = false
        }
        session.send(t)
    }

    fun special(name: String) {
        webView?.evaluateJavascript("sendKey('$name',$ctrl,$alt)", null)
        ctrl = false
        alt = false
    }

    fun setFont(size: Int) {
        fontSize = size.coerceIn(8, 24)
        webView?.evaluateJavascript("setFont($fontSize)", null)
    }

    DisposableEffect(session) {
        onDispose { session.sink = null }
    }

    Column(Modifier.fillMaxSize()) {
        // Строка состояния и действия
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when (val st = status) {
                TermStatus.Connecting, TermStatus.Idle -> {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("Подключение…", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                }
                TermStatus.Connected -> Text(
                    "● ${target.label}",
                    style = MaterialTheme.typography.bodySmall,
                    color = Good,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                is TermStatus.Closed -> {
                    Text(st.message, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = { connect() }) { Text("Подключить") }
                }
                is TermStatus.Failed -> {
                    Text(
                        st.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    val intent = st.vpnIntent
                    if (intent != null) TextButton(onClick = { requestVpn(intent) { connect() } }) { Text("Разрешить VPN") }
                    else TextButton(onClick = { connect() }) { Text("Повторить") }
                }
            }
            tabs()
            TextButton(onClick = { suggestPaths() }, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp)) { Text("⇥", style = MaterialTheme.typography.titleMedium) }
            TextButton(onClick = { history = true }, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp)) { Text("⟲", style = MaterialTheme.typography.titleMedium) }
            IconButton(onClick = { picker = true }) { Icon(Icons.Filled.Star, contentDescription = "Шорткаты") }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Ещё") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Вставить из буфера") }, onClick = {
                        menu = false
                        clipboard.getText()?.text?.let { session.send(it) }
                    })
                    DropdownMenuItem(text = { Text("Шрифт крупнее") }, onClick = { menu = false; setFont(fontSize + 1) })
                    DropdownMenuItem(text = { Text("Шрифт мельче") }, onClick = { menu = false; setFont(fontSize - 1) })
                    DropdownMenuItem(text = { Text("Переподключить") }, onClick = {
                        menu = false
                        session.close()
                        connect()
                    })
                    DropdownMenuItem(text = { Text("Закрыть сессию") }, onClick = { menu = false; session.close(); onCloseTab() })
                }
            }
        }

        AndroidView(
            factory = { c ->
                // Отладка WebView по USB (нужна для автотеста на эмуляторе; без включённой отладки по USB недоступна)
                WebView.setWebContentsDebuggingEnabled(true)
                WebView(c).apply {
                    // Размер «по родителю»: с WRAP_CONTENT страница считает свою высоту по содержимому (0 px)
                    layoutParams = android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
                    val wv = this
                    setBackgroundColor(0xFF0D1117.toInt())
                    settings.javaScriptEnabled = true
                    isVerticalScrollBarEnabled = false
                    addJavascriptInterface(
                        TermBridge(
                            onSend = { session.send(it) },
                            onResize = { cols, rows -> session.resize(cols, rows) },
                            onReady = { cols, rows ->
                                session.resize(cols, rows)
                                wv.evaluateJavascript("termReset(); setFont($fontSize)", null)
                                val (history, upTo) = session.snapshot()
                                var shown = upTo
                                if (history.isNotEmpty()) wv.writeBytes(history)
                                session.sink = { chunk, end ->
                                    if (end > shown) {
                                        wv.writeBytes(chunk)
                                        shown = end
                                    }
                                }
                                if (session.status.value is TermStatus.Idle) connect()
                            },
                            onTap = {
                                input.show()
                            },
                        ),
                        "Android",
                    )
                    loadUrl("file:///android_asset/terminal/index.html")
                    webView = wv
                }
            },
            onRelease = { it.destroy() },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )

        ExtraKeys(
            ctrl = ctrl,
            alt = alt,
            onCtrl = { ctrl = !ctrl },
            onAlt = { alt = !alt },
            onText = { typed(it) },
            onSpecial = { special(it) },
        )
        KeyInput(
            handle = input,
            onText = { typed(it) },
            onBackspace = { session.send("\u007f") },
            onEnter = { session.send("\r") },
        )
    }

    if (history) HistorySheet(
        targetId = target.id,
        onDismiss = { history = false },
        onPick = { cmd, run ->
            history = false
            // Ctrl+U очищает набранное, затем вставляем команду
            session.send("\u0015" + cmd + if (run) "\r" else "")
        },
    )
    paths?.let { list ->
        PathsSheet(word = pathWord, items = list, onDismiss = { paths = null }) { p ->
            paths = null
            // Дописываем недостающую часть пути
            if (p.startsWith(pathWord)) session.send(p.removePrefix(pathWord))
        }
    }
    if (picker) {
        ShortcutPickerSheet(
            store = shortcuts,
            onDismiss = { picker = false },
            onPick = { cmd ->
                picker = false
                session.send(cmd.replace("\r\n", "\n").replace('\n', '\r') + "\r")
            },
        )
    }
}

/** Две строки клавиш как в Termux. Стрелки повторяются при удержании. */
@Composable
internal fun ExtraKeys(
    ctrl: Boolean,
    alt: Boolean,
    onCtrl: () -> Unit,
    onAlt: () -> Unit,
    onText: (String) -> Unit,
    onSpecial: (String) -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column {
            Row {
                Key("ESC") { onText("\u001b") }
                Key("/") { onText("/") }
                Key("-") { onText("-") }
                Key("HOME") { onSpecial("home") }
                Key("↑", repeat = true) { onSpecial("up") }
                Key("END") { onSpecial("end") }
                Key("PGUP") { onSpecial("pgup") }
            }
            Row {
                Key("TAB") { onText("\t") }
                Key("CTRL", active = ctrl) { onCtrl() }
                Key("ALT", active = alt) { onAlt() }
                Key("←", repeat = true) { onSpecial("left") }
                Key("↓", repeat = true) { onSpecial("down") }
                Key("→", repeat = true) { onSpecial("right") }
                Key("PGDN") { onSpecial("pgdn") }
            }
        }
    }
}

@Composable
private fun RowScope.Key(label: String, active: Boolean = false, repeat: Boolean = false, onPress: () -> Unit) {
    val scope = rememberCoroutineScope()
    Box(
        Modifier
            .weight(1f)
            .height(42.dp)
            .background(if (active) MaterialTheme.colorScheme.primary else Color.Transparent)
            .pointerInput(repeat) {
                detectTapGestures(onPress = {
                    onPress()
                    val job = if (repeat) scope.launch {
                        delay(400)
                        while (true) {
                            onPress()
                            delay(60)
                        }
                    } else null
                    tryAwaitRelease()
                    job?.cancel()
                })
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            fontSize = if (label.length > 2) 12.sp else 16.sp,
            fontWeight = FontWeight.Medium,
            color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
        )
    }
}

/**
 * Поле ввода, которое сразу отправляет каждый символ в терминал.
 * В поле всегда «буфер» из двух пробелов — так ловится Backspace, даже когда печатать нечего.
 * Тип «пароль» отключает подсказки и автозамену клавиатуры, которые ломают посимвольный ввод.
 */
/**
 * Выбор шорткута «как в проводнике»: папки → вложенные папки → команда.
 * Команда вставляется в терминал и выполняется.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShortcutPickerSheet(store: ShortcutStore, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val root by store.root.collectAsStateWithLifecycle()
    var path by remember { mutableStateOf(listOf<String>()) }
    val folders = path.mapNotNull { root.findNode(it) }.let { f -> if (f.size == path.size) f else emptyList() }
    val visible = folders.lastOrNull()?.children ?: root
    var preparing by remember { mutableStateOf<Shortcut?>(null) }
    val pickerCtx = LocalContext.current
    val pickerScope = rememberCoroutineScope()

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 16.dp).navigationBarsPadding().padding(bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.height(48.dp)) {
                if (path.isNotEmpty()) {
                    IconButton(onClick = { path = path.dropLast(1) }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
                    }
                }
                Text(
                    (listOf("★ Шорткаты") + folders.map { it.name }).joinToString(" / "),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (visible.isEmpty()) {
                Text(
                    "Пусто. Шорткаты создаются кнопкой ★ вверху экрана сервера.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
            }
            LazyColumn(Modifier.heightIn(max = 480.dp)) {
                items(visible, key = { it.id }) { node ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                when {
                                    node.isGroup -> path = path + node.id
                                    node.variables.isNotEmpty() || node.confirm -> preparing = node
                                    else -> onPick(node.command ?: "")
                                }
                            }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            if (node.isGroup) Icons.AutoMirrored.Filled.KeyboardArrowRight else Icons.Filled.PlayArrow,
                            contentDescription = null,
                            tint = if (node.isGroup) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(node.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                if (node.isGroup) "папка · команд: ${node.countCommands()}" else node.command ?: "",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = if (node.isGroup) null else Mono,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }

    preparing?.let { node ->
        PrepareDialog(
            node = node,
            title = node.name,
            onDismiss = { preparing = null },
            onRun = { cmd ->
                preparing = null
                pickerScope.launch { if (!node.confirm || Auth.confirm(pickerCtx, node.name)) onPick(cmd) }
            },
        )
    }
}

/** История команд с поиском: нажатие — вставить, ▶ — выполнить. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HistorySheet(targetId: String, onDismiss: () -> Unit, onPick: (String, Boolean) -> Unit) {
    val ctx = LocalContext.current
    var all by remember { mutableStateOf(dev.rackly.term.TermHistory.list(ctx, targetId).reversed()) }
    var q by remember { mutableStateOf("") }
    val shown = remember(all, q) { if (q.isBlank()) all else all.filter { it.contains(q.trim(), ignoreCase = true) } }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).navigationBarsPadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("История команд", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (all.isNotEmpty()) TextButton(onClick = { dev.rackly.term.TermHistory.clear(ctx, targetId); all = emptyList() }) { Text("Очистить") }
            }
            androidx.compose.material3.OutlinedTextField(
                q, { q = it }, label = { Text("Поиск") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(6.dp))
            if (shown.isEmpty()) Text(
                if (all.isEmpty()) "Здесь появятся команды, которые вы вводите в терминале." else "Ничего не найдено",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 16.dp),
            )
            LazyColumn(Modifier.heightIn(max = 460.dp)) {
                items(shown) { cmd ->
                    Row(Modifier.fillMaxWidth().clickable { onPick(cmd, false) }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(cmd, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, fontSize = 13.sp, maxLines = 3,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        IconButton(onClick = { onPick(cmd, true) }) { Icon(Icons.Filled.PlayArrow, contentDescription = "Выполнить") }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

/** Варианты пути с сервера. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PathsSheet(word: String, items: List<String>, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).navigationBarsPadding()) {
            Text(word, style = MaterialTheme.typography.titleMedium, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
            if (items.isEmpty()) Text("Нет совпадений", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 16.dp))
            LazyColumn(Modifier.heightIn(max = 460.dp)) {
                items(items) { p ->
                    Text(
                        p.substringAfterLast('/', p).ifEmpty { p.trimEnd('/').substringAfterLast('/') + "/" },
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        modifier = Modifier.fillMaxWidth().clickable { onPick(p) }.padding(vertical = 10.dp),
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}
