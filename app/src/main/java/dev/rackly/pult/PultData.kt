package dev.rackly.pult

import android.content.Context
import dev.rackly.App
import dev.rackly.data.DataSource
import dev.rackly.data.Server
import dev.rackly.k8s.KubeClients
import dev.rackly.ssh.Connector
import dev.rackly.target.ServerTarget
import dev.rackly.web.Forwards
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong
import kotlin.math.sin

/** Ряд метрик: метки и точки (время в секундах, значение). */
class Series(val labels: Map<String, String>, val points: List<Pair<Long, Double>>) {
    val last get() = points.lastOrNull()?.second
}

class PromResult(val series: List<Series>, val scalar: Double? = null)

/** Ошибка запроса к источнику — с понятным текстом. */
class SourceException(message: String) : IOException(message)

object PultData {
    private val http by lazy { OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build() }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** Секунды из «15m», «1h», «7d». */
    fun rangeSec(r: String): Long {
        val n = r.dropLast(1).toLongOrNull() ?: return 3600
        return when (r.last()) { 's' -> n; 'm' -> n * 60; 'h' -> n * 3600; 'd' -> n * 86400; else -> 3600 }
    }

    /** Переменные Grafana, которые встречаются в скопированных запросах. */
    fun expand(q: String, rangeSec: Long, stepSec: Long): String {
        val rate = "${max(4 * stepSec, 60)}s"
        return q.replace("\$__rate_interval", rate).replace("\${__rate_interval}", rate)
            .replace("\$__interval", "${stepSec}s").replace("\${__interval}", "${stepSec}s")
            .replace("\$__range_s", rangeSec.toString()).replace("\$__range", "${rangeSec}s").replace("\${__range}", "${rangeSec}s")
    }

    /** Текущее значение (instant query). */
    suspend fun instant(ctx: Context, src: DataSource, query: String): PromResult =
        prom(ctx, src, "/api/v1/query?query=" + enc(expand(query, 300, 15)), query, null)

    /** Ряды за период (range query), ~120 точек. */
    suspend fun range(ctx: Context, src: DataSource, query: String, range: String): PromResult {
        val sec = rangeSec(range)
        val step = max(sec / 120, 15)
        val end = System.currentTimeMillis() / 1000
        val path = "/api/v1/query_range?query=" + enc(expand(query, sec, step)) + "&start=${end - sec}&end=$end&step=$step"
        return prom(ctx, src, path, query, sec to step)
    }

    private suspend fun prom(ctx: Context, src: DataSource, apiPath: String, rawQuery: String, rangeInfo: Pair<Long, Long>?): PromResult {
        if (src.kind == DataSource.KIND_GRAFANA) throw SourceException("Для источника Grafana используйте «Из Grafana» — панели целиком")
        if (src.isDemo) return DemoMetrics.query(rawQuery, rangeInfo)
        val body = fetch(ctx, src, apiPath)
        val o = runCatching { JSONObject(body) }.getOrElse { throw SourceException("Prometheus вернул не JSON: ${body.take(200)}") }
        if (o.optString("status") != "success") throw SourceException("Prometheus: ${o.optString("errorType")} ${o.optString("error")}".trim())
        val data = o.getJSONObject("data")
        val result = data.get("result")
        return when (data.optString("resultType")) {
            "scalar" -> (result as JSONArray).let { PromResult(emptyList(), it.optString(1).toDoubleOrNull()) }
            "vector" -> PromResult((result as JSONArray).let { a ->
                List(a.length()) { i ->
                    val s = a.getJSONObject(i)
                    val v = s.getJSONArray("value")
                    Series(labels(s.optJSONObject("metric")), listOf(v.getDouble(0).toLong() to (v.optString(1).toDoubleOrNull() ?: Double.NaN)))
                }
            })
            "matrix" -> PromResult((result as JSONArray).let { a ->
                List(a.length()) { i ->
                    val s = a.getJSONObject(i)
                    val vs = s.getJSONArray("values")
                    Series(labels(s.optJSONObject("metric")), List(vs.length()) { j ->
                        vs.getJSONArray(j).let { p -> p.getDouble(0).toLong() to (p.optString(1).toDoubleOrNull() ?: Double.NaN) }
                    })
                }
            })
            else -> PromResult(emptyList())
        }
    }

    private fun labels(o: JSONObject?): Map<String, String> =
        o?.keys()?.asSequence()?.associateWith { o.optString(it) }?.toSortedMap().orEmpty()

    /** HTTP GET к источнику: через прокси сервисов Kubernetes или через SSH-туннель к порту сервера. */
    internal suspend fun fetch(ctx: Context, src: DataSource, apiPath: String): String {
        val app = ctx.applicationContext as App
        val prefix = src.path.trimEnd('/')
        return when (src.via) {
            DataSource.VIA_K8S -> {
                val cluster = app.clusters.get(src.clusterId ?: "") ?: throw SourceException("Кластер источника «${src.name}» удалён")
                val via = cluster.viaServerId?.let { id -> app.store.servers.value.firstOrNull { it.id == id } }
                val client = KubeClients.get(ctx, cluster, via)
                val scheme = if (src.https) "https" else "http"
                // Прокси API Kubernetes: /api/v1/namespaces/<ns>/services/<scheme>:<имя>:<порт>/proxy/...
                val path = "/api/v1/namespaces/${enc(src.namespace)}/services/$scheme:${enc(src.service)}:${src.port}/proxy$prefix$apiPath"
                try {
                    client.text(path)
                } catch (e: dev.rackly.k8s.KubeException) {
                    throw SourceException(
                        if (e.code == 404) "Сервис ${src.namespace}/${src.service}:${src.port} не найден — проверьте имя и порт (кнопка «Найти Prometheus» подберёт)."
                        else if (e.code == 403) "Нет прав на прокси сервисов (services/proxy) в ${src.namespace}: ${e.message}"
                        else e.message ?: "Ошибка Kubernetes"
                    )
                }
            }
            DataSource.VIA_SERVER -> {
                val server: Server = app.store.servers.value.firstOrNull { it.id == src.serverId }
                    ?: throw SourceException("Сервер источника «${src.name}» удалён")
                Connector.exec(ctx, server, "true", 20) // поднять VPN/SSH заранее — понятные ошибки
                val lp = withContext(Dispatchers.IO) { Forwards.localPort(ctx, ServerTarget(server), src.host, src.port) }
                val url = "http://127.0.0.1:$lp$prefix$apiPath"
                withContext(Dispatchers.IO) {
                    http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                        val b = r.body?.string().orEmpty()
                        if (!r.isSuccessful && !b.trimStart().startsWith("{")) throw SourceException("Prometheus ответил ${r.code}: ${b.take(200)}")
                        b
                    }
                }
            }
            else -> throw SourceException("Неизвестный тип источника")
        }
    }

    /** Найти Prometheus в кластере: сервисы с «prometheus» в имени и портом 9090. */
    suspend fun discover(ctx: Context, clusterId: String, keyword: String = "prometheus", preferPort: Int = 9090): List<Triple<String, String, Int>> {
        val app = ctx.applicationContext as App
        val cluster = app.clusters.get(clusterId) ?: return emptyList()
        val via = cluster.viaServerId?.let { id -> app.store.servers.value.firstOrNull { it.id == id } }
        val client = KubeClients.get(ctx, cluster, via)
        val items = client.get("/api/v1/services").optJSONArray("items") ?: JSONArray()
        val found = (0 until items.length()).mapNotNull { i ->
            val o = items.getJSONObject(i)
            val name = o.getJSONObject("metadata").optString("name")
            val ns = o.getJSONObject("metadata").optString("namespace")
            val ports = o.optJSONObject("spec")?.optJSONArray("ports") ?: JSONArray()
            val port = (0 until ports.length()).map { ports.getJSONObject(it).optInt("port") }.let { p -> p.firstOrNull { it == preferPort } ?: p.firstOrNull() }
            if (port == null || !name.contains(keyword, true)) null else Triple(ns, name, port)
        }
        // Сначала сам Prometheus, а не оператор, alertmanager или экспортеры
        return found.sortedBy { (_, n, p) ->
            (if (p == preferPort) 0 else 2) + (if (Regex("operator|alertmanager|exporter|node|pushgateway|adapter|image-renderer", RegexOption.IGNORE_CASE).containsMatchIn(n)) 4 else 0) +
                (if (n.endsWith(keyword)) 0 else 1)
        }
    }

    // ---------- форматирование ----------

    fun legend(template: String, s: Series): String {
        if (template.isBlank()) {
            val l = s.labels.filterKeys { it != "__name__" }
            return if (l.isEmpty()) s.labels["__name__"] ?: "значение" else l.entries.joinToString(", ") { "${it.key}=${it.value}" }
        }
        return Regex("\\{\\{\\s*([\\w.]+)\\s*\\}\\}").replace(template) { s.labels[it.groupValues[1]].orEmpty() }
    }

    fun format(v: Double?, unit: String, decimals: Int): String {
        if (v == null || v.isNaN()) return "—"
        fun d(x: Double) = "%.${decimals.coerceIn(0, 6)}f".format(x)
        fun scaled(x: Double, base: Double, units: List<String>): String {
            var value = x
            var i = 0
            while (abs(value) >= base && i < units.size - 1) { value /= base; i++ }
            return d(value) + " " + units[i]
        }
        return when (unit) {
            "%" -> d(v) + "%"
            "bytes" -> scaled(v, 1024.0, listOf("Б", "КБ", "МБ", "ГБ", "ТБ"))
            "s" -> when {
                v >= 86400 -> d(v / 86400) + " д"
                v >= 3600 -> d(v / 3600) + " ч"
                v >= 60 -> d(v / 60) + " мин"
                v >= 1 || v == 0.0 -> d(v) + " с"
                else -> d(v * 1000) + " мс"
            }
            "ms" -> if (v >= 1000) d(v / 1000) + " с" else d(v) + " мс"
            "short" -> scaled(v, 1000.0, listOf("", "K", "M", "B", "T")).trim()
            "" -> d(v)
            else -> d(v) + " " + unit
        }
    }

    /** Цвет по порогам: 0 — норма, 1 — внимание, 2 — плохо. Если warn > crit, «меньше — хуже». */
    fun level(v: Double?, warn: Double?, crit: Double?): Int {
        if (v == null || v.isNaN()) return 0
        val lowerIsWorse = warn != null && crit != null && warn > crit
        fun past(t: Double?) = t != null && if (lowerIsWorse) v <= t else v >= t
        return when { past(crit) -> 2; past(warn) -> 1; else -> 0 }
    }

    // ---------- таблица из вывода команды ----------

    /** JSON-массив объектов, CSV или колонки через пробелы (первая строка — заголовок). */
    fun parseTable(out: String): Pair<List<String>, List<List<String>>> {
        val text = out.trim()
        if (text.startsWith("[")) runCatching {
            val a = JSONArray(text)
            val objs = List(a.length()) { a.getJSONObject(it) }
            val cols = objs.flatMap { it.keys().asSequence().toList() }.distinct()
            return cols to objs.map { o -> cols.map { o.opt(it)?.toString().orEmpty() } }
        }
        val lines = text.lines().filter { it.isNotBlank() }
        if (lines.isEmpty()) return emptyList<String>() to emptyList()
        val commas = lines.map { it.count { c -> c == ',' } }
        if (lines.size > 1 && commas[0] > 0 && commas.all { it == commas[0] }) {
            val rows = lines.map { it.split(',').map { c -> c.trim().trim('"') } }
            return rows[0] to rows.drop(1)
        }
        val header = lines[0].trim().split(Regex("\\s+"))
        val rows = lines.drop(1).map { l ->
            val parts = l.trim().split(Regex("\\s+"))
            // Последняя колонка забирает остаток строки (пути, команды с пробелами)
            if (parts.size > header.size) parts.take(header.size - 1) + parts.drop(header.size - 1).joinToString(" ") else parts
        }
        return header to rows
    }

    // ---------- массовый запуск ----------

    class RunResult(val server: Server, val ok: Boolean, val ms: Long, val output: String)

    private val ovpnLock = Mutex()

    /**
     * Команда на нескольких серверах параллельно. Серверы за OpenVPN идут по очереди
     * (Android держит один системный VPN), WireGuard и прямые — все сразу.
     */
    suspend fun runOnAll(ctx: Context, servers: List<Server>, command: String, timeoutSec: Long = 120): List<RunResult> = coroutineScope {
        servers.map { s ->
            async(Dispatchers.IO) {
                val started = System.currentTimeMillis()
                suspend fun run() = runCatching { Connector.exec(ctx, s, command, timeoutSec) }
                val r = if (s.usesOpenVpn) ovpnLock.withLock { run() } else run()
                val ms = System.currentTimeMillis() - started
                r.fold(
                    onSuccess = { e -> RunResult(s, e.exitCode == 0, ms, (e.output + if (e.error.isNotBlank()) "\n" + e.error else "").trim().ifEmpty { "(пусто)" }) },
                    onFailure = { e -> RunResult(s, false, ms, dev.rackly.ssh.describeError(e)) },
                )
            }
        }.awaitAll()
    }
}

/** Выдуманные метрики для демо-источника: правдоподобные и меняющиеся во времени. */
private object DemoMetrics {
    private val pods = listOf("web-7d4b9c8f6-x2lkq", "web-7d4b9c8f6-p9wzt", "api-5f6c7d8b9-m4n5b", "worker-6b8d9f7c5-q1w2e")

    private fun wave(t: Long, seed: Int, base: Double, amp: Double) =
        base + amp * sin(t / 300.0 + seed) + amp * 0.3 * sin(t / 47.0 + seed * 2)

    fun query(q: String, range: Pair<Long, Long>?): PromResult {
        val now = System.currentTimeMillis() / 1000
        val byPod = q.contains("by (pod)") || q.contains("by (namespace, pod)") || q.contains("pod")
        val errors = q.contains("5..")
        val cpu = q.contains("cpu", true)
        val names = if (byPod) pods else listOf("")
        fun value(t: Long, i: Int) = when {
            errors -> (wave(t, i, 0.6, 0.5)).coerceAtLeast(0.0)
            cpu -> wave(t, i, listOf(35.0, 31.0, 78.0, 4.0)[i % 4], 10.0).coerceIn(0.0, 100.0)
            byPod -> wave(t, i, listOf(420.0, 395.0, 260.0, 40.0)[i % 4], 60.0)
            else -> wave(t, i, 1120.0, 150.0)
        }
        fun labels(i: Int) = if (names[i].isEmpty()) emptyMap() else mapOf("namespace" to "default", "pod" to names[i])
        return if (range == null) {
            PromResult(names.indices.map { i -> Series(labels(i), listOf(now to (value(now, i) * 100).roundToLong() / 100.0)) })
        } else {
            val (sec, step) = range
            PromResult(names.indices.map { i ->
                Series(labels(i), ((now - sec)..now step step).map { t -> t to value(t, i) })
            })
        }
    }
}
