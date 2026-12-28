package dev.rackly.ui

import kotlinx.coroutines.CancellationException
import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.net.http.SslError
import android.webkit.SslErrorHandler
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rackly.target.ServerTarget
import dev.rackly.target.Target
import dev.rackly.ssh.Connector
import dev.rackly.ssh.VpnPermissionNeeded
import dev.rackly.ssh.chain
import dev.rackly.ssh.describeError
import dev.rackly.web.Forwards
import dev.rackly.web.WebPanel
import dev.rackly.web.WebPanels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Вкладка «Экран»: VNC и веб-панели сервера. */
@Composable
fun ScreenTab(target: Target) {
    var sub by rememberSaveable(target.id) { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = sub) {
            Tab(selected = sub == 0, onClick = { sub = 0 }, text = { Text("Рабочий стол (VNC)") })
            Tab(selected = sub == 1, onClick = { sub = 1 }, text = { Text("Веб-панели") })
        }
        Box(Modifier.weight(1f)) {
            if (sub == 0) VncTab(target) else WebPanelsPane(target)
        }
    }
}

private val PRESETS = listOf(
    WebPanel(name = "Grafana", port = 3000),
    WebPanel(name = "Portainer", port = 9443, https = true),
    WebPanel(name = "Proxmox", port = 8006, https = true),
    WebPanel(name = "Cockpit", port = 9090, https = true),
    WebPanel(name = "Netdata", port = 19999),
    WebPanel(name = "Uptime Kuma", port = 3001),
    WebPanel(name = "Prometheus", port = 9090),
)

@Composable
private fun WebPanelsPane(target: Target) {
    val all by WebPanels.all.collectAsStateWithLifecycle()
    val panels = all[target.id].orEmpty()
    var opened by remember { mutableStateOf<WebPanel?>(null) }
    var editing by remember { mutableStateOf<WebPanel?>(null) }

    opened?.let { p ->
        WebPanelView(target, p, onClose = { opened = null })
        return
    }

    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.weight(1f),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Text(
                    "Панели, которые слушают только внутри сервера (localhost), открываются здесь через тот же SSH-туннель — наружу ничего открывать не нужно.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(panels, key = { it.id }) { p ->
                var menu by remember { mutableStateOf(false) }
                ElevatedCard(onClick = { opened = p }, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(start = 16.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(p.name, style = MaterialTheme.typography.titleSmall)
                            Text(
                                (if (p.https) "https" else "http") + "://${p.host}:${p.port}${p.path}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = Mono,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Box {
                            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Действия") }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(text = { Text("Изменить") }, onClick = { menu = false; editing = p })
                                DropdownMenuItem(text = { Text("Удалить") }, onClick = { menu = false; WebPanels.delete(target.id, p.id) })
                            }
                        }
                    }
                }
            }
            if (panels.isEmpty()) item {
                Text("Пока пусто. Добавьте панель — например, Grafana на порту 3000.", modifier = Modifier.padding(vertical = 8.dp))
            }
        }
        Button(onClick = { editing = WebPanel(name = "", port = 0) }, modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Icon(Icons.Filled.Add, contentDescription = null)
            Text(" Добавить панель")
        }
    }

    editing?.let { p ->
        PanelEditor(p, onDismiss = { editing = null }) {
            WebPanels.upsert(target.id, it)
            editing = null
        }
    }
}

@Composable
private fun PanelEditor(initial: WebPanel, onDismiss: () -> Unit, onSave: (WebPanel) -> Unit) {
    var name by remember { mutableStateOf(initial.name) }
    var host by remember { mutableStateOf(initial.host) }
    var port by remember { mutableStateOf(if (initial.port > 0) initial.port.toString() else "") }
    var path by remember { mutableStateOf(initial.path) }
    var https by remember { mutableStateOf(initial.https) }
    val portNum = port.toIntOrNull()
    val valid = name.isNotBlank() && host.isNotBlank() && portNum != null && portNum in 1..65535

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial.name.isEmpty()) "Новая веб-панель" else "Веб-панель") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (initial.name.isEmpty()) LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(PRESETS) { pr ->
                        AssistChip(onClick = {
                            name = pr.name; port = pr.port.toString(); https = pr.https; path = pr.path
                        }, label = { Text(pr.name) })
                    }
                }
                OutlinedTextField(name, { name = it }, label = { Text("Название") }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        host, { host = it }, label = { Text("Адрес на сервере") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Порт") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(0.6f),
                    )
                }
                OutlinedTextField(
                    path, { path = it }, label = { Text("Путь") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = https, onCheckedChange = { https = it })
                    Text("HTTPS (самоподписанный сертификат — нормально)")
                }
                Text(
                    "«127.0.0.1» — сам сервер. Можно указать и другой хост в его сети, например 192.168.1.10.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = {
                onSave(initial.copy(name = name.trim(), host = host.trim(), port = portNum ?: 80, path = path.trim().let { if (it.startsWith("/")) it else "/$it" }, https = https))
            }) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebPanelView(target: Target, panel: WebPanel, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val requestVpn = LocalVpnPermission.current
    var url by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var vpnIntent by remember { mutableStateOf<Intent?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var webView by remember { mutableStateOf<WebView?>(null) }
    var title by remember { mutableStateOf(panel.name) }
    var progress by remember { mutableIntStateOf(0) }
    var downloaded by remember { mutableStateOf<dev.rackly.web.WebDownload?>(null) }
    fun toast(s: String) = android.widget.Toast.makeText(ctx, L.t(s), android.widget.Toast.LENGTH_LONG).show()

    LaunchedEffect(attempt) {
        error = null
        vpnIntent = null
        if (target.isDemo) {
            url = "demo"
            return@LaunchedEffect
        }
        try {
            if (target is ServerTarget) target.exec(ctx, "true", 15) // поднять VPN и SSH заранее, чтобы ошибки были понятными
            val lp = withContext(Dispatchers.IO) { Forwards.localPort(ctx, target, panel.host, panel.port) }
            url = (if (panel.https) "https" else "http") + "://127.0.0.1:$lp${panel.path}"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = describeError(e)
            vpnIntent = e.chain().filterIsInstance<VpnPermissionNeeded>().firstOrNull()?.intent
        }
    }

    BackHandler {
        val wv = webView
        if (wv != null && wv.canGoBack()) wv.goBack() else onClose()
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, contentDescription = "Закрыть") }
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            IconButton(onClick = { webView?.let { if (it.canGoBack()) it.goBack() } }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
            }
            IconButton(onClick = { webView?.reload() }) { Icon(Icons.Filled.Refresh, contentDescription = "Обновить") }
        }
        if (progress in 1..99) LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())

        val u = url
        when {
            error != null -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(error ?: "", color = MaterialTheme.colorScheme.error)
                val intent = vpnIntent
                if (intent != null) Button(onClick = { requestVpn(intent) { attempt++ } }) { Text("Разрешить VPN") }
                else OutlinedButton(onClick = { attempt++ }) { Text("Повторить") }
            }
            u == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else -> AndroidView(
                factory = { c ->
                    WebView(c).apply {
                        // Размер «по родителю»: с WRAP_CONTENT страница считает свою высоту по содержимому (0 px)
                        layoutParams = android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        settings.builtInZoomControls = true
                        settings.displayZoomControls = false
                        WebView.setWebContentsDebuggingEnabled(true)
                        // Скачивание файлов (CSV из Grafana и т. п.): blob:-ссылки и обычные загрузки
                        dev.rackly.web.WebDownloads.attach(
                            this,
                            onDone = { downloaded = it },
                            onError = { toast("Не удалось скачать: $it") },
                            onStart = { toast("Скачиваю…") },
                        )
                        webViewClient = object : WebViewClient() {
                            @SuppressLint("WebViewClientOnReceivedSslError")
                            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                                // Сертификат проверять бессмысленно: соединение и так идёт через SSH-туннель к своему серверу
                                if (Uri.parse(error.url).host == "127.0.0.1") handler.proceed() else handler.cancel()
                            }

                            override fun onPageFinished(view: WebView, url: String?) {
                                view.title?.takeIf { it.isNotBlank() && !it.startsWith("127.0.0.1") }?.let { title = it }
                                view.evaluateJavascript(dev.rackly.web.WebDownloads.INTERCEPT_JS, null)
                            }
                        }
                        webChromeClient = object : android.webkit.WebChromeClient() {
                            override fun onProgressChanged(view: WebView, newProgress: Int) {
                                progress = newProgress
                            }
                        }
                        if (u == "demo") loadDataWithBaseURL(null, DEMO_HTML.replace("{{name}}", panel.name), "text/html", "utf-8", null)
                        else loadUrl(u)
                        webView = this
                    }
                },
                onRelease = { it.destroy() },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }

    downloaded?.let { d ->
        val dl = dev.rackly.web.WebDownloads
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { downloaded = null },
            title = { Text("Файл скачан") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(d.file.name, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        android.text.format.Formatter.formatShortFileSize(ctx, d.file.length()) + " · " + d.mime,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(onClick = {
                        runCatching { ctx.startActivity(dl.openIntent(ctx, d)) }.onFailure { toast("Нечем открыть такой файл") }
                    }, modifier = Modifier.fillMaxWidth()) { Text("Открыть") }
                    OutlinedButton(onClick = { ctx.startActivity(dl.shareIntent(ctx, d)) }, modifier = Modifier.fillMaxWidth()) { Text("Поделиться") }
                    if (dl.canSaveToDownloads) OutlinedButton(onClick = {
                        runCatching { dl.saveToDownloads(ctx, d) }
                            .onSuccess { toast("Сохранено в «Загрузки»: $it"); downloaded = null }
                            .onFailure { toast("Не сохранилось: ${it.message}") }
                    }, modifier = Modifier.fillMaxWidth()) { Text("Сохранить в «Загрузки»") }
                }
            },
            confirmButton = { androidx.compose.material3.TextButton(onClick = { downloaded = null }) { Text("Закрыть") } },
        )
    }
}

private const val DEMO_HTML = """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
<style>body{font-family:sans-serif;background:#111827;color:#e5e7eb;margin:0;padding:20px}
.card{background:#1f2937;border-radius:14px;padding:16px;margin:12px 0}.big{font-size:32px;color:#7fd1ae}</style></head>
<body><h2>{{name}} — демо</h2><p>На настоящем сервере здесь откроется сама панель через SSH-туннель.</p>
<div class="card">Запросов в секунду<div class="big">1 284</div></div>
<div class="card">Ошибок 5xx за час<div class="big">3</div></div>
<div class="card">p95 ответа<div class="big">142 мс</div></div>
<button style="font-size:16px;padding:12px 18px;border-radius:10px;border:0;background:#7fd1ae" onclick="(function(){
var b=new Blob(['time,rps,errors\n10:00,1284,3\n10:05,1302,1\n10:10,1199,0\n'],{type:'text/csv;charset=utf-8'});
var a=document.createElement('a');a.download='demo-panel-data.csv';a.href=window.URL.createObjectURL(b);
setTimeout(function(){a.dispatchEvent(new MouseEvent('click'))},0)})()">Скачать CSV</button></body></html>"""
