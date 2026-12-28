package dev.rackly.pult

import android.content.Context
import android.util.Xml
import com.dashjoin.jsonata.Jsonata
import com.dashjoin.jsonata.json.Json
import dev.rackly.App
import dev.rackly.data.Block
import dev.rackly.data.DataSource
import dev.rackly.k8s.KubeClients
import dev.rackly.ssh.Connector
import dev.rackly.target.ServerTarget
import dev.rackly.web.Forwards
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.URLEncoder
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit
import kotlin.math.max

/** Колонка таблицы: имя и тип (string | number | time | bool). */
data class Col(val name: String, val type: String)

/** Данные из API, приведённые к таблице. Значения: String, Double, Long (время в мс), Boolean или null. */
class Frame(val cols: List<Col>, val rows: List<List<Any?>>) {
    fun index(name: String) = cols.indexOfFirst { it.name == name }.takeIf { it >= 0 }
        ?: cols.indexOfFirst { it.name.equals(name, true) }.takeIf { it >= 0 }
}

/** Ответ сервера до разбора — для «Проверить». */
class ApiResponse(val code: Int, val body: String, val note: String? = null)

/**
 * Блоки из любого HTTP API — как плагин Infinity в Grafana:
 * запрос (метод, заголовки, тело с переменными Grafana) → разбор (JSONata / CSV / XML / текст) → колонки.
 */
object ApiData {
    private val http by lazy { OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build() }

    // ---------- переменные Grafana ----------

    /** ${__from}, ${__to} (мс), ${__from:date:seconds}, ${__from:date:iso}, $__interval, ${__range_s} и т. п. */
    fun macros(text: String, range: String, encode: Boolean = false): String {
        val sec = PultData.rangeSec(range)
        val to = System.currentTimeMillis()
        val from = to - sec * 1000
        val step = max(sec / 120, 15)
        fun fmt(ms: Long, f: String?): String = when (f) {
            null, "", "ms" -> ms.toString()
            "seconds" -> (ms / 1000).toString()
            "iso" -> Instant.ofEpochMilli(ms).toString()
            else -> runCatching { java.text.SimpleDateFormat(f.replace("YYYY", "yyyy").replace("DD", "dd")).format(java.util.Date(ms)) }.getOrDefault(ms.toString())
        }
        fun v(s: String) = if (encode) URLEncoder.encode(s, "UTF-8") else s
        var t = Regex("""\$\{__(from|to)(?::date(?::([^}]+))?)?\}""").replace(text) { m ->
            val ms = if (m.groupValues[1] == "from") from else to
            val f = m.groupValues[2].ifEmpty { if (m.value.contains(":date")) "iso" else null }
            v(fmt(ms, f))
        }
        t = t.replace("\$__from", from.toString()).replace("\$__to", to.toString())
            .replace("\${__interval_ms}", (step * 1000).toString()).replace("\$__interval_ms", (step * 1000).toString())
            .replace("\${__interval}", "${step}s").replace("\$__interval", "${step}s")
            .replace("\${__range_ms}", (sec * 1000).toString()).replace("\${__range_s}", sec.toString())
            .replace("\$__range_s", sec.toString()).replace("\${__range}", "${sec}s").replace("\$__range", "${sec}s")
        return t
    }

    internal fun headerList(text: String): List<Pair<String, String>> = text.lines().mapNotNull { l ->
        val i = l.indexOf(':')
        if (i <= 0) null else l.substring(0, i).trim() to l.substring(i + 1).trim()
    }

    /** Адрес из Grafana (http://svc.ns.svc.cluster.local:8080/путь) → сервис в кластере. */
    fun parseServiceUrl(url: String): DataSource? {
        val m = Regex("""^(https?)://([a-z0-9-]+)\.([a-z0-9-]+)(?:\.svc(?:\.cluster\.local)?)?(?::(\d+))?(/.*)?$""", RegexOption.IGNORE_CASE)
            .find(url.trim()) ?: return null
        val host = url.substringAfter("://").substringBefore('/').substringBefore(':')
        if (!host.contains(".svc")) return null
        val https = m.groupValues[1].equals("https", true)
        return DataSource(
            kind = DataSource.KIND_HTTP, via = DataSource.VIA_K8S, service = m.groupValues[2], namespace = m.groupValues[3],
            port = m.groupValues[4].toIntOrNull() ?: if (https) 443 else 80, https = https, path = m.groupValues[5].trimEnd('/'),
        )
    }

    // ---------- запрос ----------

    suspend fun request(ctx: Context, src: DataSource, b: Block): ApiResponse {
        if (src.isDemo) return ApiResponse(200, DemoApi.response(b))
        val app = ctx.applicationContext as App
        val path = macros(b.path.ifBlank { "/" }, b.range, encode = true)
        val body = if (b.bodyType == "none") null else macros(b.body, b.range)
        val contentType = when (b.bodyType) {
            "json" -> "application/json"
            "form" -> "application/x-www-form-urlencoded"
            else -> "text/plain"
        }
        val headers = headerList(src.headers) + headerList(macros(b.reqHeaders, b.range))
        val full = path.startsWith("http://") || path.startsWith("https://")
        return when (src.via) {
            DataSource.VIA_K8S -> {
                if (full) throw SourceException("Для сервиса в кластере укажите путь (/api/stats), а не полный адрес")
                val cluster = app.clusters.get(src.clusterId ?: "") ?: throw SourceException("Кластер источника «${src.name}» удалён")
                val via = cluster.viaServerId?.let { id -> app.store.servers.value.firstOrNull { it.id == id } }
                val client = KubeClients.get(ctx, cluster, via)
                val scheme = if (src.https) "https" else "http"
                val ns = URLEncoder.encode(src.namespace, "UTF-8")
                val svc = URLEncoder.encode(src.service, "UTF-8")
                suspend fun send(port: Int) = client.call(b.method, "/api/v1/namespaces/$ns/services/$scheme:$svc:$port/proxy" + src.path.trimEnd('/') + path, body, contentType, headers)
                val (code, text) = send(src.port)
                if (code == 503 && text.contains("no endpoints available")) {
                    // Частая ошибка: указан NodePort (30000–32767) или порт контейнера вместо порта сервиса.
                    val spec = runCatching { client.get("/api/v1/namespaces/$ns/services/$svc") }.getOrNull()
                    val ports = spec?.optJSONObject("spec")?.optJSONArray("ports")
                    val list = (0 until (ports?.length() ?: 0)).map { ports!!.getJSONObject(it) }
                    val match = list.firstOrNull { it.optInt("nodePort") == src.port || it.optInt("targetPort", -1) == src.port }
                    if (match != null && match.optInt("port") != src.port) {
                        val (c2, t2) = send(match.optInt("port"))
                        return ApiResponse(c2, t2, "Порт ${src.port} — это ${if (match.optInt("nodePort") == src.port) "NodePort" else "порт контейнера"}, использован порт сервиса ${match.optInt("port")}. Лучше поменяйте порт в источнике.")
                    }
                    val ready = runCatching {
                        val subsets = client.get("/api/v1/namespaces/$ns/endpoints/$svc").optJSONArray("subsets")
                        (0 until (subsets?.length() ?: 0)).sumOf { subsets!!.getJSONObject(it).optJSONArray("addresses")?.length() ?: 0 }
                    }.getOrNull()
                    val portsText = list.joinToString { p ->
                        "${p.optInt("port")}" + (p.optString("name").takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: "") +
                            " → ${p.opt("targetPort") ?: "?"}" + (if (p.optInt("nodePort") > 0) ", NodePort ${p.optInt("nodePort")}" else "")
                    }
                    throw SourceException(
                        when {
                            spec == null -> "Сервис «${src.service}» в namespace «${src.namespace}» не найден."
                            list.none { it.optInt("port") == src.port } -> "У сервиса «${src.service}» нет порта ${src.port}. Его порты: $portsText. Укажите в источнике порт сервиса (первое число)."
                            ready == 0 -> "У сервиса «${src.service}» нет готовых подов (Endpoints пуст): поды не запущены, не Ready или selector сервиса не совпадает с метками подов."
                            else -> "Kubernetes не нашёл, куда отправить запрос: ${text.take(200)}"
                        }
                    )
                }
                ApiResponse(code, text)
            }
            DataSource.VIA_SERVER -> {
                val server = app.store.servers.value.firstOrNull { it.id == src.serverId } ?: throw SourceException("Сервер источника «${src.name}» удалён")
                Connector.exec(ctx, server, "true", 20)
                val lp = withContext(Dispatchers.IO) { Forwards.localPort(ctx, ServerTarget(server), src.host, src.port) }
                okRequest(if (full) path else "http://127.0.0.1:$lp${src.path.trimEnd('/')}$path", b.method, body, contentType, headers)
            }
            else -> okRequest(if (full) path else src.baseUrl.trimEnd('/') + src.path.trimEnd('/') + path, b.method, body, contentType, headers)
        }
    }

    private suspend fun okRequest(url: String, method: String, body: String?, ct: String, headers: List<Pair<String, String>>): ApiResponse =
        withContext(Dispatchers.IO) {
            val rb = if (method == "GET" || method == "HEAD") null else (body ?: "").toRequestBody(ct.toMediaType())
            val req = Request.Builder().url(url).method(method, rb).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
            http.newCall(req).execute().use { r -> ApiResponse(r.code, r.body?.string().orEmpty()) }
        }

    /** Запрос + разбор. */
    suspend fun frame(ctx: Context, src: DataSource, b: Block): Frame {
        val r = request(ctx, src, b)
        if (r.code >= 400) throw SourceException("API ответил ${r.code}: ${r.body.take(300)}")
        return withContext(Dispatchers.Default) { parse(r.body, b) }
    }

    // ---------- разбор ----------

    fun parse(text: String, b: Block): Frame {
        val raw: Frame = when (b.parser) {
            "csv" -> csv(text)
            "xml" -> xml(text, b.root)
            "text" -> PultData.parseTable(text).let { (h, rows) -> Frame(h.map { Col(it, "string") }, rows) }
            else -> json(text, b)
        }
        return applyColumns(raw, b.columns)
    }

    private fun json(text: String, b: Block): Frame {
        val data = runCatching { Json.parseJson(text) }.getOrElse { throw SourceException("Ответ не JSON: ${text.take(200)}") }
        val v: Any? = if (b.root.isBlank()) data else runCatching { Jsonata.jsonata(b.root.trim()).evaluate(data) }
            .getOrElse { throw SourceException("JSONata: ${it.message}") }
        if (b.columnar && v is Map<*, *>) {
            val keys = v.keys.map { it.toString() }
            val lists = keys.map { v[it] as? List<*> ?: listOf(v[it]) }
            val n = lists.maxOfOrNull { it.size } ?: 0
            return fromMaps((0 until n).map { i -> keys.indices.associate { k -> keys[k] to lists[k].getOrNull(i) } })
        }
        val rows: List<Any?> = when {
            v == null -> emptyList()
            v is List<*> -> v
            v is Map<*, *> && !b.rootIsObject && v.isNotEmpty() && v.values.all { it is Map<*, *> } ->
                // {"bot": {...}, "web": {...}} → строки с колонкой key
                v.entries.map { (k, m) -> linkedMapOf<String, Any?>("key" to k.toString()).apply { (m as Map<*, *>).forEach { (kk, vv) -> put(kk.toString(), vv) } } }
            else -> listOf(v)
        }
        if (rows.all { it !is Map<*, *> }) {
            return if (rows.all { it is List<*> }) {
                val w = rows.maxOfOrNull { (it as List<*>).size } ?: 0
                Frame((1..w).map { Col("c$it", "string") }, rows.map { r -> (0 until w).map { (r as List<*>).getOrNull(it) } }).inferTypes()
            } else Frame(listOf(Col("value", "string")), rows.map { listOf(it) }).inferTypes()
        }
        @Suppress("UNCHECKED_CAST")
        return fromMaps(rows.filterIsInstance<Map<*, *>>().map { it as Map<String, Any?> })
    }

    private fun fromMaps(rows: List<Map<String, Any?>>): Frame {
        val keys = LinkedHashSet<String>()
        rows.forEach { keys.addAll(it.keys) }
        val cols = keys.toList()
        return Frame(cols.map { Col(it, "string") }, rows.map { r -> cols.map { k -> r[k] } }).inferTypes()
    }

    private fun Frame.inferTypes(): Frame {
        val types = cols.indices.map { i ->
            val vals = rows.mapNotNull { it.getOrNull(i) }
            when {
                vals.isEmpty() -> "string"
                vals.all { it is Number } -> "number"
                vals.all { it is Boolean } -> "bool"
                vals.all { it is String && isTime(it) } -> "time"
                vals.all { it is String && it.toDoubleOrNull() != null } -> "number"
                else -> "string"
            }
        }
        return Frame(cols.mapIndexed { i, c -> c.copy(type = types[i]) }, rows.map { r -> r.mapIndexed { i, x -> convert(x, types[i]) } })
    }

    private fun isTime(s: String) = s.length >= 10 && s[4] == '-' && runCatching { parseTime(s) }.getOrNull() != null

    private fun parseTime(s: String): Long = runCatching { Instant.parse(s).toEpochMilli() }
        .recoverCatching { OffsetDateTime.parse(s).toInstant().toEpochMilli() }
        .recoverCatching { java.time.LocalDateTime.parse(s.replace(' ', 'T')).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() }
        .recoverCatching { java.time.LocalDate.parse(s.take(10)).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() }
        .getOrThrow()

    /** Значение под тип колонки. Время: ISO-строка, секунды или миллисекунды. */
    private fun convert(x: Any?, type: String): Any? = when {
        x == null -> null
        type == "number" -> when (x) {
            is Number -> x.toDouble()
            is Boolean -> if (x) 1.0 else 0.0
            else -> x.toString().replace(',', '.').trim().removeSuffix("%").toDoubleOrNull()
        }
        type == "time" -> when (x) {
            is Number -> x.toLong().let { if (it < 100_000_000_000L) it * 1000 else it }
            else -> x.toString().let { s -> s.toLongOrNull()?.let { if (it < 100_000_000_000L) it * 1000 else it } ?: runCatching { parseTime(s) }.getOrNull() }
        }
        type == "bool" -> when (x) {
            is Boolean -> x
            is Number -> x.toDouble() != 0.0
            else -> x.toString().lowercase() in setOf("true", "1", "yes", "да", "ok")
        }
        x is Map<*, *> || x is List<*> -> runCatching { org.json.JSONObject.wrap(x)?.toString() }.getOrNull() ?: x.toString()
        else -> x.toString()
    }

    /** Колонки как в Infinity: селектор (поле или путь a.b.c) → подпись → тип. Пусто — все поля как есть. */
    private fun applyColumns(f: Frame, specs: List<String>): Frame {
        val cols = specs.mapNotNull { line ->
            val p = line.split('\t')
            p.getOrNull(0)?.trim()?.takeIf { it.isNotEmpty() }?.let { Triple(it, p.getOrNull(1)?.trim().orEmpty().ifEmpty { it }, p.getOrNull(2)?.trim().orEmpty().ifEmpty { "auto" }) }
        }
        if (cols.isEmpty()) return f
        val out = f.rows.map { row ->
            cols.map { (sel, _, type) ->
                val v = select(f, row, sel)
                if (type == "auto") v else convert(v, type)
            }
        }
        val types = cols.mapIndexed { i, (sel, _, type) -> if (type == "auto") f.cols.getOrNull(f.index(sel.substringBefore('.')) ?: -1)?.type ?: "string" else type }
        return Frame(cols.mapIndexed { i, (_, alias, _) -> Col(alias, types[i]) }, out)
    }

    private fun select(f: Frame, row: List<Any?>, sel: String): Any? {
        f.index(sel)?.let { return row[it] }
        // путь a.b.c внутри вложенного объекта (он хранится строкой JSON)
        val head = sel.substringBefore('.')
        val i = f.index(head) ?: return null
        var cur: Any? = row[i].let { v -> if (v is String && (v.startsWith("{") || v.startsWith("["))) runCatching { Json.parseJson(v) }.getOrNull() else v }
        for (part in sel.substringAfter('.', "").split('.').filter { it.isNotEmpty() }) {
            cur = when (cur) {
                is Map<*, *> -> cur[part]
                is List<*> -> part.toIntOrNull()?.let { cur.getOrNull(it) }
                else -> null
            }
        }
        return cur
    }

    private fun csv(text: String): Frame {
        val lines = text.lines().filter { it.isNotBlank() }
        if (lines.isEmpty()) return Frame(emptyList(), emptyList())
        val d = listOf('\t', ';', ',').maxByOrNull { c -> lines[0].count { it == c } } ?: ','
        fun split(l: String): List<String> {
            val out = mutableListOf<String>()
            val sb = StringBuilder()
            var q = false
            var i = 0
            while (i < l.length) {
                val ch = l[i]
                when {
                    ch == '"' && q && i + 1 < l.length && l[i + 1] == '"' -> { sb.append('"'); i++ }
                    ch == '"' -> q = !q
                    ch == d && !q -> { out += sb.toString(); sb.clear() }
                    else -> sb.append(ch)
                }
                i++
            }
            out += sb.toString()
            return out
        }
        val header = split(lines[0]).map { it.trim() }
        return Frame(header.map { Col(it, "string") }, lines.drop(1).map { l -> split(l).let { r -> header.indices.map { r.getOrNull(it) } } }).inferTypes()
    }

    /** XML: строки — повторяющиеся элементы по пути (items/item или просто item), колонки — их дочерние элементы и атрибуты. */
    private fun xml(text: String, root: String): Frame {
        val target = root.trim().trim('/').replace('.', '/').split('/').filter { it.isNotEmpty() }
        val p = Xml.newPullParser().apply { setInput(StringReader(text)) }
        val stack = ArrayList<String>()
        val rows = ArrayList<MutableMap<String, Any?>>()
        var cur: MutableMap<String, Any?>? = null
        var depthOfRow = -1
        var field: String? = null
        val sb = StringBuilder()
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> {
                    stack += p.name
                    val match = if (target.isEmpty()) stack.size == 2 else stack.takeLast(target.size) == target
                    if (cur == null && match) {
                        cur = linkedMapOf()
                        depthOfRow = stack.size
                        for (a in 0 until p.attributeCount) cur["@" + p.getAttributeName(a)] = p.getAttributeValue(a)
                    } else if (cur != null && stack.size == depthOfRow + 1) {
                        field = p.name
                        sb.clear()
                        for (a in 0 until p.attributeCount) cur["${p.name}@${p.getAttributeName(a)}"] = p.getAttributeValue(a)
                    }
                }
                XmlPullParser.TEXT -> if (cur != null) sb.append(p.text)
                XmlPullParser.END_TAG -> {
                    if (cur != null && stack.size == depthOfRow + 1 && field != null) {
                        cur[field!!] = sb.toString().trim()
                        field = null
                    } else if (cur != null && stack.size == depthOfRow) {
                        if (cur.isEmpty()) cur["value"] = sb.toString().trim()
                        rows += cur
                        cur = null
                    }
                    stack.removeAt(stack.size - 1)
                }
            }
            ev = p.next()
        }
        return fromMaps(rows)
    }

    // ---------- значения для плитки и графика ----------

    fun aggregate(f: Frame, column: String, agg: String): Double? {
        val i = (if (column.isBlank()) f.cols.indexOfFirst { it.type == "number" } else f.index(column) ?: -1).takeIf { it >= 0 } ?: return null
        val vals = f.rows.mapNotNull { (it.getOrNull(i) as? Number)?.toDouble() ?: it.getOrNull(i)?.toString()?.toDoubleOrNull() }
        if (agg == "count") return f.rows.size.toDouble()
        if (vals.isEmpty()) return null
        return when (agg) {
            "first" -> vals.first()
            "sum" -> vals.sum()
            "avg" -> vals.average()
            "min" -> vals.min()
            "max" -> vals.max()
            else -> vals.last()
        }
    }

    /** Ряды графика: колонка времени (или номер строки) и все числовые колонки. */
    fun series(f: Frame, timeColumn: String, valueColumns: String): List<Series> {
        val ti = if (timeColumn.isBlank()) f.cols.indexOfFirst { it.type == "time" } else f.index(timeColumn) ?: -1
        val wanted = valueColumns.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val vcols = f.cols.indices.filter { i ->
            i != ti && (if (wanted.isEmpty()) f.cols[i].type == "number" else f.cols[i].name in wanted)
        }
        return vcols.map { i ->
            val pts = f.rows.mapIndexedNotNull { r, row ->
                val t = if (ti >= 0) (row.getOrNull(ti) as? Long ?: (row.getOrNull(ti) as? Number)?.toLong())?.div(1000) else r.toLong()
                val v = (row.getOrNull(i) as? Number)?.toDouble()
                if (t == null || v == null) null else t to v
            }.sortedBy { it.first }
            Series(mapOf("__name__" to f.cols[i].name), pts)
        }
    }
}

/** Ответы демо-API: тот же формат, что у панели «Tests by Originator». */
private object DemoApi {
    fun response(b: Block): String {
        if (b.root.contains("timeline")) {
            val now = System.currentTimeMillis() / 3_600_000 * 3_600_000
            val pts = (23 downTo 0).joinToString(",") { h ->
                val t = now - h * 3_600_000L
                val total = 40 + ((h * 37) % 25)
                """{"time":"${Instant.ofEpochMilli(t)}","total":$total,"failed":${(h * 7) % 5}}"""
            }
            return """{"timeline":[$pts]}"""
        }
        return """{"by_originator_rows":[
            {"originator":"api-bot","total":1284,"success":1241,"failed":43,"success_rate":96.65},
            {"originator":"web","total":512,"success":498,"failed":14,"success_rate":97.27},
            {"originator":"mobile","total":208,"success":171,"failed":37,"success_rate":82.21},
            {"originator":"cron","total":96,"success":96,"failed":0,"success_rate":100}
        ],"period":{"start":0,"end":0}}"""
    }
}
