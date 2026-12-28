package dev.rackly.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.rackly.App
import dev.rackly.k8s.KubeClient
import dev.rackly.ssh.Connector
import dev.rackly.ssh.describeError
import dev.rackly.ssh.shQuote
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.util.zip.GZIPInputStream

// =====================================================================
// Helm: релизы из секретов helm.sh/release.v1, откат — через helm на сервере
// =====================================================================

private data class HelmRev(val name: String, val ns: String, val rev: Int, val status: String, val chart: String, val appVersion: String, val updated: String)

private fun decodeRelease(b64: String): JSONObject? = runCatching {
    // data.release в секрете: base64 (Kubernetes) → base64 (Helm) → gzip → JSON
    val once = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
    val twice = android.util.Base64.decode(once, android.util.Base64.DEFAULT)
    JSONObject(GZIPInputStream(twice.inputStream()).use { it.readBytes() }.toString(Charsets.UTF_8))
}.getOrNull()

@Composable
fun HelmDialog(client: KubeClient, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val servers = (ctx.applicationContext as App).store.servers.value.filter { !it.isDemo }
    var revs by remember { mutableStateOf<List<HelmRev>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var open by remember { mutableStateOf<Pair<String, String>?>(null) }
    var rollback by remember { mutableStateOf<HelmRev?>(null) }
    var out by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        try {
            val items = client.get("/api/v1/secrets?labelSelector=owner%3Dhelm").optJSONArray("items") ?: JSONArray()
            revs = (0 until items.length()).mapNotNull { i ->
                val o = items.getJSONObject(i)
                val md = o.getJSONObject("metadata")
                val l = md.optJSONObject("labels") ?: return@mapNotNull null
                val r = o.optJSONObject("data")?.optString("release")?.let { decodeRelease(it) }
                val meta = r?.optJSONObject("chart")?.optJSONObject("metadata")
                HelmRev(l.optString("name"), md.optString("namespace"), l.optString("version").toIntOrNull() ?: 0, l.optString("status"),
                    meta?.let { "${it.optString("name")}-${it.optString("version")}" }.orEmpty(), meta?.optString("appVersion").orEmpty(),
                    r?.optJSONObject("info")?.optString("last_deployed")?.take(16)?.replace('T', ' ').orEmpty())
            }.sortedWith(compareBy({ it.ns }, { it.name }, { -it.rev }))
        } catch (e: Exception) { error = describeError(e) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(open?.let { "${it.second}/${it.first}" } ?: "Helm-релизы") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                val list = revs
                if (list == null && error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (list != null && list.isEmpty()) Text("Helm-релизов не найдено")
                if (open == null) list?.groupBy { it.ns to it.name }?.forEach { (k, rs) ->
                    val last = rs.first()
                    Column(Modifier.fillMaxWidth().clickable { open = k.second to k.first }.padding(vertical = 6.dp)) {
                        Text("${k.second}  ·  ${last.chart}")
                        Text("${k.first} · ревизия ${last.rev} · ${last.status} · ${last.updated}", style = MaterialTheme.typography.labelSmall,
                            color = if (last.status == "deployed") Good else MaterialTheme.colorScheme.error)
                    }
                } else list?.filter { it.name == open!!.first && it.ns == open!!.second }?.forEach { r ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text("Ревизия ${r.rev} · ${r.status}")
                            Text("${r.chart} ${r.appVersion} · ${r.updated}", style = MaterialTheme.typography.labelSmall)
                        }
                        if (r.status != "deployed") TextButton(onClick = { rollback = r }) { Text("Откатить") }
                    }
                }
                out?.let { SelectionContainer { Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp) } }
            }
        },
        confirmButton = { TextButton(onClick = { if (open != null) open = null else onDismiss() }) { Text(if (open != null) "Назад" else "Закрыть") } },
    )
    rollback?.let { r ->
        AlertDialog(
            onDismissRequest = { rollback = null },
            title = { Text("Откатить ${r.name} к ревизии ${r.rev}?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Откат делает сам helm — на сервере, где он установлен и настроен на этот кластер. Выберите сервер:", style = MaterialTheme.typography.bodySmall)
                    servers.forEach { s ->
                        Text(s.name, modifier = Modifier.fillMaxWidth().clickable {
                            rollback = null
                            out = "Выполняю на ${s.name}…"
                            scope.launch {
                                out = runCatching {
                                    val x = Connector.exec(ctx, s, "helm rollback ${shQuote(r.name)} ${r.rev} -n ${shQuote(r.ns)} 2>&1", 300)
                                    "$ helm rollback ${r.name} ${r.rev} -n ${r.ns}\n" + x.output.trim()
                                }.getOrElse { "Ошибка: " + describeError(it) }
                            }
                        }.padding(vertical = 8.dp))
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { rollback = null }) { Text("Отмена") } },
        )
    }
}

// =====================================================================
// Применить YAML: server-side apply с предварительным dry-run и показом изменений
// =====================================================================

private val SKIP_KEYS = setOf("managedFields", "resourceVersion", "uid", "creationTimestamp", "generation", "selfLink", "status")

private fun clean(v: Any?): Any? = when (v) {
    is JSONObject -> JSONObject().also { o -> v.keys().asSequence().filter { it !in SKIP_KEYS }.sorted().forEach { k -> o.put(k, clean(v.get(k))) } }
    is JSONArray -> JSONArray().also { a -> for (i in 0 until v.length()) a.put(clean(v.get(i))) }
    else -> v
}

private fun toJson(v: Any?): Any? = when (v) {
    is Map<*, *> -> JSONObject().also { o -> v.forEach { (k, x) -> o.put(k.toString(), toJson(x)) } }
    is List<*> -> JSONArray().also { a -> v.forEach { a.put(toJson(it)) } }
    null -> JSONObject.NULL
    else -> v
}

/** Построчный diff (LCS) двух текстов: строки с + и -. */
private fun diff(a: List<String>, b: List<String>): List<String> {
    val n = a.size; val m = b.size
    if (n * m > 4_000_000) return listOf("(слишком большой объект для сравнения)")
    val dp = Array(n + 1) { IntArray(m + 1) }
    for (i in n - 1 downTo 0) for (j in m - 1 downTo 0) dp[i][j] = if (a[i] == b[j]) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
    val out = mutableListOf<String>()
    var i = 0; var j = 0
    while (i < n && j < m) when {
        a[i] == b[j] -> { i++; j++ }
        dp[i + 1][j] >= dp[i][j + 1] -> out += "- " + a[i++]
        else -> out += "+ " + b[j++]
    }
    while (i < n) out += "- " + a[i++]
    while (j < m) out += "+ " + b[j++]
    return out
}

private suspend fun resourcePath(c: KubeClient, obj: JSONObject, defaultNs: String): String {
    val api = obj.optString("apiVersion")
    val kind = obj.optString("kind")
    val md = obj.optJSONObject("metadata") ?: throw Exception("$kind без metadata")
    val name = md.optString("name").ifEmpty { throw Exception("$kind без metadata.name") }
    val base = if (api.contains('/')) "/apis/$api" else "/api/$api"
    val res = c.get(base).optJSONArray("resources") ?: JSONArray()
    val r = (0 until res.length()).map { res.getJSONObject(it) }.firstOrNull { it.optString("kind") == kind && !it.optString("name").contains('/') }
        ?: throw Exception("Кластер не знает $kind в $api")
    val ns = md.optString("namespace").ifEmpty { defaultNs }
    if (r.optBoolean("namespaced") && md.optString("namespace").isEmpty()) md.put("namespace", ns)
    return base + (if (r.optBoolean("namespaced")) "/namespaces/$ns" else "") + "/" + r.optString("name") + "/" + name
}

@Composable
fun ApplyYamlDialog(client: KubeClient, defaultNs: String, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var yaml by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<List<Triple<String, String, JSONObject>>?>(null) } // заголовок, diff, объект
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun parse(): List<JSONObject> = Load(LoadSettings.builder().build()).loadAllFromString(yaml).mapNotNull { toJson(it) as? JSONObject }.filter { it.has("kind") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Применить YAML") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (preview == null) {
                    Text("Как kubectl apply: можно несколько документов через ---. Сначала Rackly покажет, что изменится (dry-run на сервере), потом применит.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(yaml, { yaml = it }, textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        placeholder = { Text("apiVersion: apps/v1\nkind: Deployment\n…") }, modifier = Modifier.fillMaxWidth().heightIn(min = 200.dp))
                } else preview!!.forEach { (title, d, _) ->
                    Text(title, style = MaterialTheme.typography.titleSmall)
                    SelectionContainer {
                        Column {
                            d.lines().take(400).forEach { l ->
                                Text(l, fontFamily = FontFamily.Monospace, fontSize = 10.sp,
                                    color = when { l.startsWith("+") -> Good; l.startsWith("-") -> MaterialTheme.colorScheme.error; else -> MaterialTheme.colorScheme.onSurfaceVariant })
                            }
                        }
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                msg?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (it.startsWith("✓")) Good else MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && yaml.isNotBlank(), onClick = {
                busy = true
                msg = null
                scope.launch {
                    try {
                        if (preview == null) {
                            preview = parse().map { obj ->
                                val path = resourcePath(client, obj, defaultNs)
                                val current = runCatching { client.get(path) }.getOrNull()
                                val dry = JSONObject(client.patch("$path?dryRun=All&fieldManager=rackly&force=true", obj.toString(), "application/apply-patch+yaml"))
                                val before = current?.let { (clean(it) as JSONObject).toString(2).lines() }.orEmpty()
                                val after = (clean(dry) as JSONObject).toString(2).lines()
                                val d = if (current == null) "+ (новый объект)\n" + after.joinToString("\n") { "+ $it" }
                                    else diff(before, after).joinToString("\n").ifBlank { "Без изменений" }
                                Triple("${obj.optString("kind")} ${obj.optJSONObject("metadata")?.optString("name")}", d, obj)
                            }
                            if (preview!!.isEmpty()) { preview = null; msg = "В тексте нет объектов Kubernetes" }
                        } else {
                            preview!!.forEach { (_, _, obj) ->
                                val path = resourcePath(client, obj, defaultNs)
                                client.patch("$path?fieldManager=rackly&force=true", obj.toString(), "application/apply-patch+yaml")
                            }
                            msg = "✓ Применено: ${preview!!.size}"
                            preview = null
                            yaml = ""
                        }
                    } catch (e: Exception) { msg = describeError(e) }
                    busy = false
                }
            }) { Text(if (preview == null) "Показать изменения" else "Применить") }
        },
        dismissButton = { TextButton(onClick = { if (preview != null) preview = null else onDismiss() }) { Text(if (preview != null) "Назад" else "Закрыть") } },
    )
}
