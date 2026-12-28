package dev.rackly.pult

import android.content.Context
import android.util.Base64
import dev.rackly.App
import dev.rackly.data.Block
import dev.rackly.data.DataSource
import dev.rackly.k8s.KubeClients
import dev.rackly.k8s.PodTarget
import dev.rackly.ssh.Connector
import dev.rackly.target.ServerTarget
import dev.rackly.web.Forwards
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * Панели Grafana как есть: дашборд и панель берутся из Grafana API, запросы панели
 * (Prometheus, Infinity, Loki — любые) выполняет сама Grafana через /api/ds/query.
 */
object GrafanaData {
    data class Dash(val uid: String, val title: String, val folder: String)
    data class PanelInfo(val id: Int, val title: String, val type: String) {
        /** Как показать панель в Пульте. */
        val display: String
            get() = when (type) {
                "timeseries", "graph", "trend", "xychart", "state-timeline", "barchart" -> "chart"
                "stat", "gauge", "bargauge", "singlestat" -> "stat"
                else -> "table"
            }
    }

    /** Результат панели: таблицы по refId, единицы и пороги из настроек панели. */
    class PanelData(
        val frames: List<Pair<String, Frame>>, val unit: String, val warn: Double?, val crit: Double?, val calc: String, val type: String,
        /** Шаги порогов Grafana по возрастанию: (значение или null для базового, уровень 0/1/2). */
        val steps: List<Pair<Double?, Int>> = emptyList(),
    ) {
        /** Уровень как в Grafana: цвет последнего шага, чьё значение не больше v. */
        fun level(v: Double?): Int {
            if (v == null || v.isNaN() || steps.isEmpty()) return 0
            var lvl = 0
            for ((t, l) in steps) if (t == null || v >= t) lvl = l
            return lvl
        }
    }

    private val http by lazy { OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build() }
    private val dashCache = ConcurrentHashMap<String, Pair<Long, JSONObject>>()
    private val podCache = ConcurrentHashMap<String, Pair<Long, Pair<String, Int>>>()

    // ---------- HTTP к Grafana ----------

    private fun auth(src: DataSource): List<Pair<String, String>> {
        val t = src.token.trim()
        val h = mutableListOf<Pair<String, String>>()
        when {
            t.isEmpty() -> {}
            t.startsWith("Bearer ", true) || t.startsWith("Basic ", true) -> h += "Authorization" to t
            t.contains(':') && !t.startsWith("glsa_") -> h += "Authorization" to "Basic " + Base64.encodeToString(t.toByteArray(), Base64.NO_WRAP)
            else -> h += "Authorization" to "Bearer $t"
        }
        h += ApiData.headerList(src.headers)
        return h
    }

    /** Базовый адрес Grafana для этого источника (поднимает туннель, если нужно). */
    private suspend fun base(ctx: Context, src: DataSource): String {
        val app = ctx.applicationContext as App
        return when (src.via) {
            DataSource.VIA_SERVER -> {
                val server = app.store.servers.value.firstOrNull { it.id == src.serverId } ?: throw SourceException("Сервер источника «${src.name}» удалён")
                Connector.exec(ctx, server, "true", 20)
                val lp = withContext(Dispatchers.IO) { Forwards.localPort(ctx, ServerTarget(server), src.host, src.port) }
                "http://127.0.0.1:$lp"
            }
            DataSource.VIA_K8S -> {
                // Прокси сервисов Kubernetes забирает заголовок Authorization себе, поэтому идём
                // в под Grafana через port-forward — так токен доходит до Grafana.
                val cluster = app.clusters.get(src.clusterId ?: "") ?: throw SourceException("Кластер источника «${src.name}» удалён")
                val via = cluster.viaServerId?.let { id -> app.store.servers.value.firstOrNull { it.id == id } }
                val (pod, port) = podFor(ctx, src)
                val lp = withContext(Dispatchers.IO) { Forwards.localPort(ctx, PodTarget(cluster, via, src.namespace, pod, null), "127.0.0.1", port) }
                "http://127.0.0.1:$lp"
            }
            else -> src.baseUrl.trimEnd('/')
        } + src.path.trimEnd('/')
    }

    /** Под и порт контейнера за сервисом Grafana. */
    private suspend fun podFor(ctx: Context, src: DataSource): Pair<String, Int> {
        val key = "${src.clusterId}/${src.namespace}/${src.service}/${src.port}"
        podCache[key]?.let { (t, v) -> if (System.currentTimeMillis() - t < 10 * 60_000) return v }
        val app = ctx.applicationContext as App
        val cluster = app.clusters.get(src.clusterId ?: "") ?: throw SourceException("Кластер удалён")
        val via = cluster.viaServerId?.let { id -> app.store.servers.value.firstOrNull { it.id == id } }
        val client = KubeClients.get(ctx, cluster, via)
        val ns = URLEncoder.encode(src.namespace, "UTF-8")
        val svcName = URLEncoder.encode(src.service, "UTF-8")
        val svc = runCatching { client.get("/api/v1/namespaces/$ns/services/$svcName") }.getOrNull()
            ?: throw SourceException("Сервис «${src.service}» в namespace «${src.namespace}» не найден")
        val sports = svc.optJSONObject("spec")?.optJSONArray("ports") ?: JSONArray()
        val sp = (0 until sports.length()).map { sports.getJSONObject(it) }.let { l -> l.firstOrNull { it.optInt("port") == src.port } ?: l.firstOrNull() }
            ?: throw SourceException("У сервиса «${src.service}» нет портов")
        val ep = client.get("/api/v1/namespaces/$ns/endpoints/$svcName")
        val subsets = ep.optJSONArray("subsets") ?: JSONArray()
        for (i in 0 until subsets.length()) {
            val s = subsets.getJSONObject(i)
            val addr = s.optJSONArray("addresses")?.optJSONObject(0) ?: continue
            val pod = addr.optJSONObject("targetRef")?.optString("name") ?: continue
            val ports = s.optJSONArray("ports") ?: JSONArray()
            val port = (0 until ports.length()).map { ports.getJSONObject(it) }.let { l ->
                l.firstOrNull { it.optString("name").isNotEmpty() && it.optString("name") == sp.optString("name") } ?: l.firstOrNull()
            }?.optInt("port") ?: sp.optInt("targetPort", sp.optInt("port"))
            val v = pod to port
            podCache[key] = System.currentTimeMillis() to v
            return v
        }
        throw SourceException("У сервиса «${src.service}» нет готовых подов")
    }

    private suspend fun call(ctx: Context, src: DataSource, method: String, path: String, body: String? = null): String {
        if (src.isDemo) return DemoGrafana.respond(method, path, body)
        val url = base(ctx, src) + path
        return withContext(Dispatchers.IO) {
            val rb = body?.toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url(url).method(method, rb).header("Accept", "application/json")
                .apply { auth(src).forEach { (k, v) -> header(k, v) } }.build()
            http.newCall(req).execute().use { r ->
                val text = r.body?.string().orEmpty()
                when {
                    r.isSuccessful -> text
                    r.code == 401 -> throw SourceException("Grafana не приняла токен (401). Создайте сервисный аккаунт с ролью Viewer: Administration → Service accounts → Add token.")
                    r.code == 403 -> throw SourceException("Нет доступа (403): у токена нет прав на этот дашборд или источник данных.")
                    else -> throw SourceException("Grafana ответила ${r.code}: " + (runCatching { JSONObject(text).optString("message") }.getOrNull()?.takeIf { it.isNotBlank() } ?: text.take(200)))
                }
            }
        }
    }

    internal suspend fun get(ctx: Context, src: DataSource, path: String): String = call(ctx, src, "GET", path)

    /** Проверка источника: версия и доступ к поиску. */
    suspend fun test(ctx: Context, src: DataSource): String {
        val health = runCatching { JSONObject(call(ctx, src, "GET", "/api/health")) }.getOrNull()
        val n = JSONArray(call(ctx, src, "GET", "/api/search?type=dash-db&limit=500")).length()
        return "Работает: Grafana ${health?.optString("version") ?: "?"}, дашбордов доступно: $n"
    }

    suspend fun dashboards(ctx: Context, src: DataSource, query: String = ""): List<Dash> {
        val arr = JSONArray(call(ctx, src, "GET", "/api/search?type=dash-db&limit=500&query=" + URLEncoder.encode(query, "UTF-8")))
        return (0 until arr.length()).map { arr.getJSONObject(it) }.map { Dash(it.optString("uid"), it.optString("title"), it.optString("folderTitle", "General")) }
    }

    private suspend fun dashboard(ctx: Context, src: DataSource, uid: String): JSONObject {
        val key = src.id + "/" + uid
        dashCache[key]?.let { (t, d) -> if (System.currentTimeMillis() - t < 60_000) return d }
        val d = JSONObject(call(ctx, src, "GET", "/api/dashboards/uid/" + URLEncoder.encode(uid, "UTF-8"))).getJSONObject("dashboard")
        dashCache[key] = System.currentTimeMillis() to d
        return d
    }

    /** Все панели дашборда, включая свёрнутые строки (row). */
    private fun flatPanels(d: JSONObject): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        fun walk(a: JSONArray?) {
            for (i in 0 until (a?.length() ?: 0)) {
                val p = a!!.getJSONObject(i)
                if (p.optString("type") == "row") walk(p.optJSONArray("panels")) else out += p
                p.optJSONArray("panels")?.takeIf { p.optString("type") != "row" }?.let { walk(it) }
            }
        }
        walk(d.optJSONArray("panels"))
        d.optJSONArray("rows")?.let { rows -> for (i in 0 until rows.length()) walk(rows.getJSONObject(i).optJSONArray("panels")) } // старый формат
        return out
    }

    suspend fun panels(ctx: Context, src: DataSource, uid: String): List<PanelInfo> =
        flatPanels(dashboard(ctx, src, uid)).filter { it.optString("type") !in setOf("text", "news", "dashlist", "alertlist", "annolist", "welcome") }
            .map { PanelInfo(it.optInt("id"), it.optString("title").ifBlank { "Панель ${it.optInt("id")}" }, it.optString("type")) }

    // ---------- переменные дашборда ----------

    private fun variables(d: JSONObject): Map<String, List<String>> {
        val list = d.optJSONObject("templating")?.optJSONArray("list") ?: return emptyMap()
        val m = mutableMapOf<String, List<String>>()
        for (i in 0 until list.length()) {
            val v = list.getJSONObject(i)
            val cur = v.optJSONObject("current") ?: continue
            val value = cur.opt("value")
            val vals = when (value) {
                is JSONArray -> List(value.length()) { value.optString(it) }
                null, JSONObject.NULL -> emptyList()
                else -> listOf(value.toString())
            }.map { if (it == "\$__all") (v.optString("allValue").ifBlank { ".*" }) else it }
            m[v.optString("name")] = vals
        }
        return m
    }

    private val varRe = Regex("""\$\{(\w+)(?::(\w+))?\}|\[\[(\w+)]]|\$(\w+)""")

    /** Подставляет переменные дашборда; встроенные $__… оставляет Grafana. */
    private fun interpolate(s: String, vars: Map<String, List<String>>, range: String): String {
        val withTime = if (s.contains("__from") || s.contains("__to")) ApiData.macros(s.replace("\$__interval", "\u0000I").replace("\$__rate_interval", "\u0000R"), range)
            .replace("\u0000I", "\$__interval").replace("\u0000R", "\$__rate_interval") else s
        return varRe.replace(withTime) { m ->
            val name = m.groupValues[1].ifEmpty { m.groupValues[3] }.ifEmpty { m.groupValues[4] }
            if (name.startsWith("__")) return@replace m.value
            val vals = vars[name] ?: return@replace m.value
            when (m.groupValues[2]) {
                "csv" -> vals.joinToString(",")
                "pipe" -> vals.joinToString("|")
                "json" -> JSONArray(vals).toString()
                "singlequote" -> vals.joinToString(",") { "'$it'" }
                "doublequote" -> vals.joinToString(",") { "\"$it\"" }
                "raw", "text" -> vals.joinToString(",")
                else -> if (vals.size == 1) vals[0] else vals.joinToString("|", "(", ")")
            }
        }
    }

    private fun interpolateJson(v: Any?, vars: Map<String, List<String>>, range: String): Any? = when (v) {
        is String -> interpolate(v, vars, range)
        is JSONObject -> JSONObject().also { o -> v.keys().forEach { k -> o.put(k, interpolateJson(v.get(k), vars, range)) } }
        is JSONArray -> JSONArray().also { a -> for (i in 0 until v.length()) a.put(interpolateJson(v.get(i), vars, range)) }
        else -> v
    }

    // ---------- запрос панели ----------

    private suspend fun dsRef(ctx: Context, src: DataSource, raw: Any?, vars: Map<String, List<String>>, range: String): JSONObject? {
        return when (raw) {
            is JSONObject -> JSONObject(raw.toString()).also { o -> o.optString("uid").takeIf { it.isNotEmpty() }?.let { o.put("uid", interpolate(it, vars, range)) } }
                .takeIf { it.optString("uid").isNotEmpty() || it.optString("type").isNotEmpty() }
            is String -> if (raw.isBlank()) null else {
                val name = interpolate(raw, vars, range)
                runCatching { JSONObject(call(ctx, src, "GET", "/api/datasources/name/" + URLEncoder.encode(name, "UTF-8"))) }.getOrNull()
                    ?.let { JSONObject().put("uid", it.optString("uid")).put("type", it.optString("type")) }
                    ?: JSONObject().put("uid", name)
            }
            else -> null
        }
    }

    suspend fun query(ctx: Context, src: DataSource, b: Block, range: String): PanelData {
        val d = dashboard(ctx, src, b.dashUid)
        val panel = flatPanels(d).firstOrNull { it.optInt("id") == b.panelId }
            ?: throw SourceException("Панели больше нет в дашборде «${d.optString("title")}» — удалите блок или импортируйте заново")
        val vars = variables(d)
        val panelDs = dsRef(ctx, src, panel.opt("datasource"), vars, range)
        val sec = PultData.rangeSec(range)
        val to = System.currentTimeMillis()
        val from = to - sec * 1000
        val maxPoints = 300
        val queries = JSONArray()
        val targets = panel.optJSONArray("targets") ?: JSONArray()
        for (i in 0 until targets.length()) {
            val t = targets.getJSONObject(i)
            if (t.optBoolean("hide")) continue
            val q = interpolateJson(t, vars, range) as JSONObject
            val ds = dsRef(ctx, src, t.opt("datasource"), vars, range)?.takeIf { it.optString("uid") != "-- Mixed --" }
                ?: panelDs?.takeIf { it.optString("uid") != "-- Mixed --" }
            if (ds != null) q.put("datasource", ds)
            if (!q.has("refId")) q.put("refId", ('A' + i).toString())
            q.put("intervalMs", max(sec * 1000 / maxPoints, 15_000)).put("maxDataPoints", maxPoints)
            queries.put(q)
        }
        if (queries.length() == 0) throw SourceException("У панели нет запросов")
        val body = JSONObject().put("queries", queries).put("from", from.toString()).put("to", to.toString())
        val resp = JSONObject(call(ctx, src, "POST", "/api/ds/query", body.toString()))
        val results = resp.optJSONObject("results") ?: JSONObject()
        val frames = mutableListOf<Pair<String, Frame>>()
        val errors = mutableListOf<String>()
        results.keys().forEach { ref ->
            val r = results.getJSONObject(ref)
            r.optString("error").takeIf { it.isNotBlank() }?.let { errors += "$ref: $it" }
            val fa = r.optJSONArray("frames") ?: JSONArray()
            for (k in 0 until fa.length()) frames += ref to toFrame(fa.getJSONObject(k))
        }
        if (frames.isEmpty() && errors.isNotEmpty()) throw SourceException(errors.joinToString("; ").take(400))
        val defaults = panel.optJSONObject("fieldConfig")?.optJSONObject("defaults") ?: JSONObject()
        val (warn, crit) = thresholds(defaults)
        val calc = panel.optJSONObject("options")?.optJSONObject("reduceOptions")?.optJSONArray("calcs")?.optString(0) ?: "lastNotNull"
        // Пороги показываем, только если панель ими красит (иначе базовые зелёный/красный из шаблона дают ложный красный)
        val colorMode = panel.optJSONObject("options")?.optString("colorMode").orEmpty()
        val usesThresholds = panel.optString("type") in setOf("stat", "gauge", "bargauge") && colorMode != "none" ||
            defaults.optJSONObject("custom")?.optJSONObject("cellOptions")?.optString("type")?.contains("color") == true ||
            defaults.optJSONObject("color")?.optString("mode") == "thresholds"
        return PanelData(frames, unit(defaults.optString("unit")), warn, crit, calc, panel.optString("type"), if (usesThresholds) steps(defaults) else emptyList())
    }

    /** Кадр данных Grafana (колоночный) → таблица Пульта. */
    private fun toFrame(f: JSONObject): Frame {
        val fields = f.optJSONObject("schema")?.optJSONArray("fields") ?: JSONArray()
        val values = f.optJSONObject("data")?.optJSONArray("values") ?: JSONArray()
        val cols = mutableListOf<Col>()
        for (i in 0 until fields.length()) {
            val fd = fields.getJSONObject(i)
            val cfg = fd.optJSONObject("config")
            val labels = fd.optJSONObject("labels")
            var name = cfg?.optString("displayNameFromDS")?.takeIf { it.isNotBlank() } ?: cfg?.optString("displayName")?.takeIf { it.isNotBlank() } ?: fd.optString("name")
            if (labels != null && labels.length() > 0 && (cfg?.optString("displayNameFromDS").isNullOrBlank())) {
                val l = labels.keys().asSequence().filter { it != "__name__" }.joinToString(", ") { "$it=${labels.optString(it)}" }
                if (l.isNotEmpty()) name = if (name == "Value" || name == "value") l else "$name {$l}"
            }
            val type = when (fd.optString("type")) { "time" -> "time"; "number" -> "number"; "boolean" -> "bool"; else -> "string" }
            cols += Col(name, type)
        }
        val n = (0 until values.length()).maxOfOrNull { values.optJSONArray(it)?.length() ?: 0 } ?: 0
        val rows = List(n) { r ->
            List(cols.size) { c ->
                val col = values.optJSONArray(c)
                val v = col?.opt(r)
                when {
                    v == null || v == JSONObject.NULL -> null
                    cols[c].type == "time" -> (v as? Number)?.toLong() ?: v.toString().toLongOrNull()
                    cols[c].type == "number" -> (v as? Number)?.toDouble() ?: v.toString().toDoubleOrNull()
                    cols[c].type == "bool" -> v as? Boolean ?: (v.toString() == "true")
                    else -> v.toString()
                }
            }
        }
        return Frame(cols, rows)
    }

    private fun steps(defaults: JSONObject): List<Pair<Double?, Int>> {
        val arr = defaults.optJSONObject("thresholds")?.optJSONArray("steps") ?: return emptyList()
        return (0 until arr.length()).map { arr.getJSONObject(it) }.map { st ->
            val c = st.optString("color").lowercase()
            val lvl = when { c.contains("red") -> 2; c.contains("yellow") || c.contains("orange") -> 1; else -> 0 }
            (if (st.isNull("value")) null else st.optDouble("value")) to lvl
        }
    }

    private fun thresholds(defaults: JSONObject): Pair<Double?, Double?> {
        val steps = defaults.optJSONObject("thresholds")?.optJSONArray("steps") ?: return null to null
        var warn: Double? = null
        var crit: Double? = null
        for (i in 0 until steps.length()) {
            val s = steps.getJSONObject(i)
            if (s.isNull("value")) continue
            val v = s.optDouble("value")
            val c = s.optString("color").lowercase()
            when {
                c.contains("red") -> if (crit == null) crit = v
                c.contains("yellow") || c.contains("orange") -> if (warn == null) warn = v
            }
        }
        return warn to crit
    }

    private fun unit(u: String): String = when (u) {
        "percent" -> "%"
        "percentunit" -> "percentunit"
        "bytes", "decbytes", "deckbytes" -> "bytes"
        "s", "dtdurations" -> "s"
        "ms" -> "ms"
        "short", "none", "" -> if (u == "short") "short" else ""
        "reqps", "rps" -> "req/s"
        else -> ""
    }

    // ---------- представления ----------

    /** Ряды для графика: в каждом кадре колонка времени и числовые колонки. */
    fun series(d: PanelData): List<Series> = d.frames.flatMap { (_, f) ->
        val t = f.cols.indexOfFirst { it.type == "time" }
        if (t < 0) return@flatMap emptyList<Series>()
        f.cols.indices.filter { f.cols[it].type == "number" }.map { c ->
            val pts = f.rows.mapNotNull { r -> val x = r[t] as? Long; val y = r[c] as? Double; if (x != null && y != null) x to scale(y, d.unit) else null }
            Series(mapOf("__name__" to f.cols[c].name), pts)
        }
    }

    /** Значения для плитки: по одному на каждую числовую колонку каждого кадра. */
    fun stats(d: PanelData): List<Pair<String, Double?>> = d.frames.flatMap { (_, f) ->
        f.cols.indices.filter { f.cols[it].type == "number" }.map { c ->
            val vals = f.rows.mapNotNull { it[c] as? Double }
            val v = when (d.calc) {
                "mean" -> vals.average().takeIf { vals.isNotEmpty() }
                "max" -> vals.maxOrNull()
                "min" -> vals.minOrNull()
                "sum" -> vals.sum()
                "count" -> vals.size.toDouble()
                "first", "firstNotNull" -> vals.firstOrNull()
                else -> vals.lastOrNull()
            }
            f.cols[c].name to v?.let { scale(it, d.unit) }
        }
    }

    /** Таблица: один кадр как есть; несколько рядов времени — по строке на ряд с последним значением. */
    fun table(d: PanelData): Frame {
        if (d.frames.size == 1) return d.frames[0].second
        val timeSeries = d.frames.all { (_, f) -> f.cols.any { it.type == "time" } && f.cols.count { it.type == "number" } == 1 }
        if (timeSeries) {
            val rows = d.frames.map { (_, f) ->
                val c = f.cols.indexOfFirst { it.type == "number" }
                listOf<Any?>(f.cols[c].name, f.rows.lastOrNull()?.get(c))
            }
            return Frame(listOf(Col("ряд", "string"), Col("значение", "number")), rows)
        }
        // Одинаковые колонки — склеиваем, иначе первый кадр
        val first = d.frames[0].second
        return if (d.frames.all { (_, f) -> f.cols == first.cols }) Frame(first.cols, d.frames.flatMap { it.second.rows }) else first
    }

    private fun scale(v: Double, unit: String) = if (unit == "percentunit") v * 100 else v

    fun displayUnit(unit: String) = if (unit == "percentunit") "%" else unit
}

/** Демо-Grafana для демо-пульта и тестов. */
object DemoGrafana {
    fun respond(method: String, path: String, body: String?): String = when {
        path.startsWith("/api/health") -> """{"version":"11.4.0","database":"ok"}"""
        path.startsWith("/api/search") -> """[{"uid":"demo-tests","title":"Tester — обзор","folderTitle":"Demo"},{"uid":"demo-nodes","title":"Node Exporter / Nodes","folderTitle":"Demo"}]"""
        path.startsWith("/api/dashboards/uid/") -> """{"dashboard":{"title":"Tester — обзор","templating":{"list":[{"name":"env","current":{"value":"prod"}}]},
            "panels":[
             {"id":1,"type":"table","title":"Tests by Originator (period)","datasource":{"type":"yesoreyeram-infinity-datasource","uid":"inf"},
              "targets":[{"refId":"A","url":"/api/stats","url_options":{"method":"POST","data":"{\"start\":${'$'}{__from},\"end\":${'$'}{__to},\"env\":\"${'$'}env\"}"}}]},
             {"id":2,"type":"timeseries","title":"Запросы в секунду","fieldConfig":{"defaults":{"unit":"reqps"}},"datasource":{"type":"prometheus","uid":"prom"},
              "targets":[{"refId":"A","expr":"sum(rate(http_requests_total{env=\"${'$'}env\"}[${'$'}__rate_interval]))"}]},
             {"id":4,"type":"row","title":"Ресурсы","collapsed":true,"panels":[
               {"id":3,"type":"stat","title":"Успешных тестов","fieldConfig":{"defaults":{"unit":"percent","thresholds":{"steps":[{"color":"red","value":null},{"color":"red","value":0},{"color":"yellow","value":90},{"color":"green","value":97}]}}},
                "datasource":{"type":"prometheus","uid":"prom"},"targets":[{"refId":"A","expr":"avg(success_rate)"}]}]}
            ]}}"""
        path.startsWith("/api/ds/query") -> demoQuery(body.orEmpty())
        else -> "{}"
    }

    private fun demoQuery(body: String): String {
        val q = JSONObject(body).getJSONArray("queries").getJSONObject(0)
        val now = System.currentTimeMillis()
        val text = q.optString("url") + " " + q.optString("expr")
        return when {
            text.contains("/api/stats") -> """{"results":{"A":{"frames":[{"schema":{"fields":[
                {"name":"Originator","type":"string"},{"name":"Total","type":"number"},{"name":"OK","type":"number"},{"name":"Failed","type":"number"},{"name":"Success %","type":"number"}]},
                "data":{"values":[["api-bot","web","mobile","cron"],[1284,512,208,96],[1241,498,171,96],[43,14,37,0],[96.65,97.27,82.21,100]]}}]}}}"""
            text.contains("http_requests_total") -> {
                val ts = JSONArray()
                val vs = JSONArray()
                for (i in 0 until 60) { ts.put(now - (59 - i) * 60_000L); vs.put(40 + 25 * kotlin.math.sin(i / 6.0) + (i % 7)) }
                """{"results":{"A":{"frames":[{"schema":{"fields":[{"name":"Time","type":"time"},{"name":"Value","type":"number","labels":{"env":"prod"}}]},"data":{"values":[$ts,$vs]}}]}}}"""
            }
            else -> """{"results":{"A":{"frames":[{"schema":{"fields":[{"name":"Time","type":"time"},{"name":"Value","type":"number"}]},"data":{"values":[[$now],[94.3]]}}]}}}"""
        }
    }
}
