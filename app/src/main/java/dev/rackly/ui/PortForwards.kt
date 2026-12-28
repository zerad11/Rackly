package dev.rackly.ui

import android.content.Context
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import dev.rackly.ui.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rackly.data.Server
import dev.rackly.ssh.Connector
import dev.rackly.ssh.describeError
import dev.rackly.target.ServerTarget
import dev.rackly.web.Forwards
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Сохранённый проброс: 127.0.0.1:local на телефоне → host:port со стороны сервера. */
data class PortFwd(val id: String = UUID.randomUUID().toString(), val name: String, val local: Int, val host: String, val port: Int) {
    fun toJson() = JSONObject().put("id", id).put("name", name).put("local", local).put("host", host).put("port", port)

    companion object {
        fun fromJson(o: JSONObject) = PortFwd(o.optString("id"), o.optString("name"), o.optInt("local"), o.optString("host", "127.0.0.1"), o.optInt("port"))

        private fun prefs(ctx: Context) = ctx.getSharedPreferences("port_forwards", Context.MODE_PRIVATE)
        fun list(ctx: Context, serverId: String): List<PortFwd> =
            runCatching { JSONArray(prefs(ctx).getString(serverId, "[]")) }.getOrNull()?.let { a -> List(a.length()) { fromJson(a.getJSONObject(it)) } }.orEmpty()
        fun save(ctx: Context, serverId: String, l: List<PortFwd>) = prefs(ctx).edit().putString(serverId, JSONArray(l.map { it.toJson() }).toString()).apply()
    }
}

private val Presets = listOf(
    Triple("PostgreSQL", 5432, 5432), Triple("MySQL", 3306, 3306), Triple("Redis", 6379, 6379),
    Triple("Grafana", 3000, 3000), Triple("Prometheus", 9090, 9090), Triple("HTTP", 8080, 8080),
)

/** Вкладка «Порты» в «Сервисах»: список пробросов с переключателями. */
@Composable
fun PortForwardsPane(server: Server) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var list by remember(server.id) { mutableStateOf(PortFwd.list(ctx, server.id)) }
    val active by Forwards.fixedActive.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<PortFwd?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val target = remember(server) { ServerTarget(server) }

    fun toggle(f: PortFwd, on: Boolean) {
        error = null
        if (!on) { Forwards.stopFixed(f.local); return }
        scope.launch {
            try {
                Connector.exec(ctx, server, "true", 20) // поднять SSH и VPN заранее — понятные ошибки
                withContext(Dispatchers.IO) { Forwards.startFixed(ctx, target, f.host, f.port, f.local) }
            } catch (e: Exception) {
                error = "${f.name}: " + describeError(e)
            }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "Порт сервера становится доступен на телефоне как 127.0.0.1:порт — им могут пользоваться другие приложения (клиент БД, браузер, Redis-клиент). " +
                "Работает через SSH (и VPN сервера), пока Rackly запущен.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        list.forEach { f ->
            val on = f.local in active
            ElevatedCard(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(f.name, style = MaterialTheme.typography.titleSmall)
                        Text("127.0.0.1:${f.local} → ${f.host}:${f.port}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        Row {
                            TextButton(onClick = { clipboard.setText(AnnotatedString("127.0.0.1:${f.local}")) }) { Text("Копировать адрес") }
                            TextButton(onClick = { editing = f }) { Text("Изменить") }
                        }
                    }
                    Switch(checked = on, onCheckedChange = { toggle(f, it) })
                }
            }
        }
        OutlinedButton(onClick = { editing = PortFwd(id = "", name = "", local = 0, host = "127.0.0.1", port = 0) }) { Text("+ Проброс порта") }
    }

    editing?.let { e ->
        var name by remember(e) { mutableStateOf(e.name) }
        var local by remember(e) { mutableStateOf(if (e.local > 0) e.local.toString() else "") }
        var host by remember(e) { mutableStateOf(e.host) }
        var port by remember(e) { mutableStateOf(if (e.port > 0) e.port.toString() else "") }
        val ok = name.isNotBlank() && local.toIntOrNull() in 1024..65535 && port.toIntOrNull() in 1..65535 && host.isNotBlank()
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(if (e.id.isEmpty()) "Новый проброс" else "Проброс") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (e.id.isEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Presets.forEach { (n, l, p) ->
                            androidx.compose.material3.AssistChip(onClick = { name = n; local = l.toString(); port = p.toString() }, label = { Text(n) })
                        }
                    }
                    OutlinedTextField(name, { name = it }, label = { Text("Название") }, singleLine = true)
                    OutlinedTextField(host, { host = it.trim() }, label = { Text("Адрес со стороны сервера") }, supportingText = { Text("127.0.0.1 — сам сервер; можно адрес в его сети") }, singleLine = true)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Порт на сервере") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
                        OutlinedTextField(local, { local = it.filter(Char::isDigit).take(5) }, label = { Text("Порт на телефоне") }, singleLine = true,
                            supportingText = { Text("1024–65535") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = ok, onClick = {
                    val nf = PortFwd(e.id.ifEmpty { UUID.randomUUID().toString() }, name.trim(), local.toInt(), host, port.toInt())
                    if (e.local in active && e.local != nf.local) Forwards.stopFixed(e.local)
                    list = if (list.any { it.id == nf.id }) list.map { if (it.id == nf.id) nf else it } else list + nf
                    PortFwd.save(ctx, server.id, list)
                    editing = null
                }) { Text("Сохранить") }
            },
            dismissButton = {
                Row {
                    if (e.id.isNotEmpty()) TextButton(onClick = {
                        Forwards.stopFixed(e.local)
                        list = list.filterNot { it.id == e.id }
                        PortFwd.save(ctx, server.id, list)
                        editing = null
                    }) { Text("Удалить") }
                    TextButton(onClick = { editing = null }) { Text("Отмена") }
                }
            },
        )
    }
}

