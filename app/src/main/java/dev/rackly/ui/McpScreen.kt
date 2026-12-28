package dev.rackly.ui

import android.util.Base64
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import dev.rackly.ui.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.rackly.data.Server
import dev.rackly.ssh.describeError
import dev.rackly.ssh.shQuote
import dev.rackly.target.ServerTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Что сейчас стоит на сервере. */
private data class McpInfo(
    val installed: Boolean,
    val version: String = "",
    val active: Boolean = false,
    val config: JSONObject? = null,
    val pubKey: String = "",
    val status: String = "",
) {
    val url: String get() = config?.optString("public_url")?.let { "$it/mcp" } ?: ""
}

private const val MCP_ARCHIVE = "https://github.com/zerad11/Rackly/releases/download/mcp-latest/rackly-mcp.tar.gz"
private const val CONF = "/etc/rackly-mcp/config.json"
private val CODE_RE = Regex("[A-Z2-9]{4}-[A-Z2-9]{4}")

/** Строка с sudo, если вошли не под root. */
private fun sudo(server: Server) = if (server.user == "root") "" else "sudo -n "

private val PROBE = """S=""; [ "${'$'}(id -u)" = 0 ] || S="sudo -n"
if ! command -v rackly-mcp >/dev/null 2>&1; then echo "@@NONE"; exit 0; fi
echo "@@VERSION"; rackly-mcp version 2>/dev/null | awk '{print ${'$'}2}'
echo "@@ACTIVE"; systemctl is-active rackly-mcp 2>/dev/null
echo "@@CONFIG"; ${'$'}S cat /etc/rackly-mcp/config.json 2>/dev/null
echo "@@PUB"; ${'$'}S cat /etc/rackly-mcp/id_ed25519.pub 2>/dev/null
echo "@@STATUS"; ${'$'}S rackly-mcp status 2>&1
true"""

private fun parseProbe(out: String): McpInfo {
    if (out.contains("@@NONE")) return McpInfo(installed = false)
    val parts = mutableMapOf<String, String>()
    var key = ""
    val sb = StringBuilder()
    for (line in out.lines()) {
        if (line.startsWith("@@")) {
            if (key.isNotEmpty()) parts[key] = sb.toString().trim()
            key = line.removePrefix("@@").trim()
            sb.clear()
        } else sb.appendLine(line)
    }
    if (key.isNotEmpty()) parts[key] = sb.toString().trim()
    return McpInfo(
        installed = true,
        version = parts["VERSION"].orEmpty(),
        active = parts["ACTIVE"] == "active",
        config = runCatching { JSONObject(parts["CONFIG"].orEmpty()) }.getOrNull(),
        pubKey = parts["PUB"].orEmpty().lineSequence().firstOrNull { it.startsWith("ssh-") }.orEmpty(),
        status = parts["STATUS"].orEmpty(),
    )
}

/** Строка выбора сервера для Claude. */
private data class Pick(val on: Boolean, val full: Boolean, val host: String)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun McpScreen(server: Server, servers: List<Server>, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val target = remember(server) { ServerTarget(server) }
    var info by remember { mutableStateOf<McpInfo?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var output by remember { mutableStateOf("") }
    var code by remember { mutableStateOf<String?>(null) }
    var domain by remember { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }
    var confirmRevoke by remember { mutableStateOf(false) }
    val picks = remember { mutableStateMapOf<String, Pick>() }

    LaunchedEffect(reload) {
        error = null
        try {
            val r = target.exec(ctx, PROBE, 30)
            val i = parseProbe(r.output)
            info = i
            // Отметки серверов из текущего конфига
            val conf = i.config?.optJSONArray("servers")
            picks.clear()
            for (s in servers.filter { !it.isDemo }) {
                val existing = (0 until (conf?.length() ?: 0)).map { conf!!.getJSONObject(it) }.firstOrNull { it.optString("name") == s.name }
                val host = existing?.optString("ssh")?.substringAfter('@')?.takeIf { it.isNotEmpty() } ?: s.host
                picks[s.id] = Pick(on = existing != null, full = existing?.optString("mode") == "full", host = host)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = describeError(e)
        }
    }

    /** Скрипт с живым выводом (установка). */
    fun stream(title: String, script: String, then: () -> Unit = {}) {
        busy = title
        output = ""
        scope.launch {
            try {
                val ch = target.runScript(ctx, script, sudo = server.user != "root")
                withContext(Dispatchers.IO) {
                    val reader = ch.input.reader(Charsets.UTF_8)
                    val buf = CharArray(2048)
                    while (true) {
                        val n = reader.read(buf)
                        if (n < 0) break
                        val chunk = String(buf, 0, n).replace(Regex("\u001B\\[[0-9;]*[A-Za-z]"), "").replace('\r', '\n')
                        withContext(Dispatchers.Main) { output = (output + chunk).takeLast(60_000) }
                    }
                    val rc = ch.exit()
                    withContext(Dispatchers.Main) { output += "\n[код выхода ${rc ?: "?"}]" }
                    ch.close()
                }
                CODE_RE.findAll(output).lastOrNull()?.let { code = it.value }
                then()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                output += "\nОшибка: " + describeError(e)
            } finally {
                busy = null
                reload++
            }
        }
    }

    fun quick(title: String, cmd: String, onOut: (String) -> Unit) {
        busy = title
        scope.launch {
            try {
                val r = target.exec(ctx, cmd, 60)
                onOut((r.output + if (r.error.isNotBlank()) "\n" + r.error else "").trim())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onOut("Ошибка: " + describeError(e))
            } finally {
                busy = null
            }
        }
    }

    fun newCode() = quick("Код", "${sudo(server)}rackly-mcp pair") { out ->
        code = CODE_RE.find(out)?.value
        if (code == null) output = out
    }

    fun saveServers() {
        val i = info ?: return
        val conf = JSONObject((i.config ?: JSONObject()).toString())
        val old = conf.optJSONArray("servers") ?: JSONArray()
        val rackNames = servers.map { it.name }.toSet()
        val arr = JSONArray()
        // Записи, которых нет в Rackly (добавлены руками), сохраняем как есть
        for (k in 0 until old.length()) {
            val o = old.getJSONObject(k)
            if (o.optString("name") !in rackNames) arr.put(o)
        }
        for (s in servers.filter { !it.isDemo }) {
            val p = picks[s.id] ?: continue
            if (!p.on) continue
            val o = JSONObject().put("name", s.name).put("mode", if (p.full) "full" else "readonly")
            if (s.id == server.id) o.put("local", true).put("description", "сервер, где установлен rackly-mcp")
            else {
                o.put("ssh", "${s.user}@${p.host.trim()}").put("key", "/etc/rackly-mcp/id_ed25519")
                if (s.port != 22) o.put("port", s.port)
            }
            arr.put(o)
        }
        conf.put("servers", arr)
        val b64 = Base64.encodeToString(conf.toString(2).toByteArray(), Base64.NO_WRAP)
        val S = sudo(server)
        val cmd = "set -e; echo $b64 | base64 -d | ${S}tee $CONF.new >/dev/null; ${S}rackly-mcp status -config $CONF.new >/dev/null; " +
            "${S}chmod 600 $CONF.new; ${S}mv $CONF.new $CONF; ${S}systemctl restart rackly-mcp; sleep 1; ${S}rackly-mcp check 2>&1 || true"
        quick("Сохраняю", cmd) { out -> output = "Сохранено, служба перезапущена.\n\n$out"; reload++ }
    }

    fun pushKeys() {
        val pub = info?.pubKey ?: return
        val targets = servers.filter { !it.isDemo && it.id != server.id && picks[it.id]?.on == true }
        if (targets.isEmpty()) { output = "Отметьте другие серверы — на эту машину ключ не нужен."; return }
        busy = "Ключи"
        scope.launch {
            val q = shQuote(pub)
            val sb = StringBuilder()
            for (s in targets) {
                val res = runCatching {
                    ServerTarget(s).exec(ctx, "mkdir -p ~/.ssh && chmod 700 ~/.ssh && touch ~/.ssh/authorized_keys && " +
                        "(grep -qxF $q ~/.ssh/authorized_keys || echo $q >> ~/.ssh/authorized_keys) && chmod 600 ~/.ssh/authorized_keys && echo ok", 30)
                }
                sb.appendLine(res.fold({ r -> "${s.name}: " + if (r.output.contains("ok")) "✓ ключ добавлен (${s.user})" else r.error.ifBlank { r.output } }, { e -> "${s.name}: ✗ " + describeError(e) }))
            }
            output = sb.toString()
            busy = null
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Column { Text("Claude (MCP)"); Text(server.name, style = MaterialTheme.typography.bodySmall) } },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад") } },
                actions = { TextButton(onClick = { reload++ }, enabled = busy == null) { Text("Обновить") } },
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            busy?.let { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            val i = info
            if (i == null && error == null) Text("Смотрю, что стоит на сервере…")

            if (i != null && !i.installed) {
                ElevatedCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Коннектор Claude", style = MaterialTheme.typography.titleMedium)
                        Text("rackly-mcp позволяет писать в обычном чате Claude «проверь состояние серверов» — Claude сам выполнит команды на ваших серверах. " +
                            "Работает по подписке Claude. Нужны открытые порты 80 и 443 (для HTTPS).", style = MaterialTheme.typography.bodyMedium)
                        OutlinedTextField(domain, { domain = it.trim() }, label = { Text("Домен (необязательно)") },
                            placeholder = { Text("mcp.example.com — иначе адрес по IP через sslip.io") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Button(enabled = busy == null, onClick = {
                            val d = if (domain.isNotBlank()) " --domain " + shQuote(domain) else ""
                            stream("Установка", "set -e\ncd /tmp && rm -rf rackly-mcp rackly-mcp.tar.gz\n" +
                                "echo 'Скачиваю rackly-mcp…'\ncurl -fsSL -o rackly-mcp.tar.gz $MCP_ARCHIVE\n" +
                                "tar xzf rackly-mcp.tar.gz\n./rackly-mcp/install.sh$d\n")
                        }) { Text("Установить на ${server.name}") }
                    }
                }
            }

            if (i != null && i.installed) {
                ElevatedCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("rackly-mcp ${i.version} · " + if (i.active) "работает" else "остановлен", style = MaterialTheme.typography.titleMedium,
                            color = if (i.active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                        if (i.status.isNotBlank()) Text(i.status, style = MaterialTheme.typography.bodySmall)
                        if (i.url.isNotEmpty()) {
                            Text("Адрес коннектора:", style = MaterialTheme.typography.labelLarge)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                SelectionContainer(Modifier.weight(1f)) { Text(i.url, fontFamily = FontFamily.Monospace, fontSize = 13.sp) }
                                TextButton(onClick = { clipboard.setText(AnnotatedString(i.url)) }) { Text("Копировать") }
                            }
                        }
                        Text("В Claude: Настройки → Коннекторы → + → этот адрес. На странице Rackly MCP введите код подключения.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        code?.let { c ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(c, style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
                                TextButton(onClick = { clipboard.setText(AnnotatedString(c)) }) { Text("Копировать") }
                            }
                            Text("Код действует 10 минут и только один раз.", style = MaterialTheme.typography.bodySmall)
                        }
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(enabled = busy == null, onClick = { newCode() }) { Text("Код для Claude") }
                            OutlinedButton(enabled = busy == null, onClick = {
                                quick("Журнал", "${sudo(server)}rackly-mcp audit -n 60") { output = it.ifBlank { "Журнал пуст: Claude ещё ничего не выполнял." } }
                            }) { Text("Журнал команд") }
                            OutlinedButton(enabled = busy == null, onClick = { stream("Обновление", "set -e\ncd /tmp && rm -rf rackly-mcp rackly-mcp.tar.gz\ncurl -fsSL -o rackly-mcp.tar.gz $MCP_ARCHIVE\ntar xzf rackly-mcp.tar.gz\n./rackly-mcp/install.sh\n") }) { Text("Обновить") }
                            OutlinedButton(enabled = busy == null, onClick = { confirmRevoke = true }) { Text("Отключить Claude") }
                        }
                    }
                }

                ElevatedCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Серверы для Claude", style = MaterialTheme.typography.titleMedium)
                        Text("«Чтение» — только диагностика. «Изменения» — Claude может выполнять любые команды (в Claude держите их на подтверждении). " +
                            "Адрес — как этот сервер видит остальные (например, IP внутри WireGuard).",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        for (s in servers.filter { !it.isDemo }) {
                            val p = picks[s.id] ?: continue
                            Column {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(checked = p.on, onCheckedChange = { picks[s.id] = p.copy(on = it) })
                                    Text(s.name + if (s.id == server.id) "  (эта машина)" else "", Modifier.weight(1f))
                                }
                                if (p.on) {
                                    Row(Modifier.padding(start = 48.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        FilterChip(selected = !p.full, onClick = { picks[s.id] = p.copy(full = false) }, label = { Text("Чтение") })
                                        FilterChip(selected = p.full, onClick = { picks[s.id] = p.copy(full = true) }, label = { Text("Изменения") })
                                    }
                                    if (s.id != server.id) OutlinedTextField(
                                        p.host, { picks[s.id] = p.copy(host = it) }, label = { Text("Адрес с ${server.name}") }, singleLine = true,
                                        modifier = Modifier.padding(start = 48.dp).fillMaxWidth(),
                                    )
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(enabled = busy == null, onClick = { saveServers() }) { Text("Сохранить") }
                            OutlinedButton(enabled = busy == null && i.pubKey.isNotEmpty(), onClick = { pushKeys() }) { Text("Прописать ключ") }
                        }
                        Text("«Прописать ключ» добавит ключ rackly-mcp на отмеченные серверы через ваши подключения Rackly. Затем нажмите «Сохранить» — " +
                            "приложение проверит доступ к каждому серверу.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            if (output.isNotBlank()) {
                ElevatedCard {
                    SelectionContainer {
                        Text(output, Modifier.padding(12.dp).heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                            fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    }
                }
            }
        }
    }

    if (confirmRevoke) AlertDialog(
        onDismissRequest = { confirmRevoke = false },
        title = { Text("Отключить Claude?") },
        text = { Text("Все подключения Claude к этому серверу будут сброшены. Чтобы подключиться снова, понадобится новый код.") },
        confirmButton = {
            TextButton(onClick = {
                confirmRevoke = false
                quick("Отключение", "${sudo(server)}rackly-mcp revoke") { output = it; reload++ }
            }) { Text("Отключить") }
        },
        dismissButton = { TextButton(onClick = { confirmRevoke = false }) { Text("Отмена") } },
    )
}
