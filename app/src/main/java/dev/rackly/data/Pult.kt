package dev.rackly.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Откуда Пульт берёт метрики.
 * kind: "prometheus" (сейчас) или "grafana" (Grafana HTTP API — задел на будущее).
 * via: "k8s" — сервис в кластере (через прокси API Kubernetes), "server" — порт на сервере (через SSH), "demo".
 */
data class DataSource(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val kind: String = KIND_PROMETHEUS,
    val via: String = VIA_K8S,
    val clusterId: String? = null,
    val namespace: String = "monitoring",
    val service: String = "",
    val serverId: String? = null,
    val host: String = "127.0.0.1",
    val port: Int = 9090,
    val path: String = "",
    val https: Boolean = false,
    /** Для Grafana API: токен сервисного аккаунта (пока не используется). */
    val token: String = "",
    /** HTTP API: адрес целиком (для via=url), например https://api.example.com. */
    val baseUrl: String = "",
    /** HTTP API: общие заголовки, по одному в строке «Имя: значение» (например Authorization). */
    val headers: String = "",
    /** Присылать уведомления о сработавших алертах (Prometheus / Grafana). */
    val alerts: Boolean = false,
) {
    val isDemo get() = via == VIA_DEMO

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("kind", kind).put("via", via)
        .put("clusterId", clusterId).put("namespace", namespace).put("service", service)
        .put("serverId", serverId).put("host", host).put("port", port).put("path", path)
        .put("https", https).put("token", token).put("baseUrl", baseUrl).put("headers", headers).put("alerts", alerts)

    companion object {
        const val KIND_PROMETHEUS = "prometheus"
        const val KIND_GRAFANA = "grafana"
        /** Любой HTTP API: JSON, CSV, XML, текст (как плагин Infinity в Grafana). */
        const val KIND_HTTP = "http"
        const val VIA_K8S = "k8s"
        const val VIA_SERVER = "server"
        const val VIA_DEMO = "demo"
        const val VIA_URL = "url"

        fun fromJson(o: JSONObject) = DataSource(
            id = o.optString("id"), name = o.optString("name"), kind = o.optString("kind", KIND_PROMETHEUS),
            via = o.optString("via", VIA_K8S), clusterId = o.optString("clusterId").takeIf { it.isNotEmpty() && it != "null" },
            namespace = o.optString("namespace", "monitoring"), service = o.optString("service"),
            serverId = o.optString("serverId").takeIf { it.isNotEmpty() && it != "null" },
            host = o.optString("host", "127.0.0.1"), port = o.optInt("port", 9090), path = o.optString("path"),
            https = o.optBoolean("https"), token = o.optString("token"),
            baseUrl = o.optString("baseUrl"), headers = o.optString("headers"), alerts = o.optBoolean("alerts"),
        )
    }
}

/** Блок пульта. */
data class Block(
    val id: String = UUID.randomUUID().toString(),
    val type: String = TABLE,
    val title: String = "",
    val sourceId: String? = null,
    /** PromQL (для таблицы, графика, плитки) или команда (для таблицы из команды и кнопки). */
    val query: String = "",
    /** Подпись ряда как в Grafana: «{{pod}}», «{{instance}} — {{job}}». */
    val legend: String = "",
    /** Период графика: 15m, 1h, 6h, 24h, 7d. */
    val range: String = "1h",
    val unit: String = "",
    val decimals: Int = 2,
    /** Пороги цвета: выше warn — жёлтый, выше crit — красный (для «меньше — хуже» поменяйте местами). */
    val warn: Double? = null,
    val crit: Double? = null,
    /** Серверы для команды/кнопки: id или "*" — все. */
    val targets: List<String> = emptyList(),
    val confirm: Boolean = false,
    val refreshSec: Int = 30,
    // ---- блоки из HTTP API ----
    val method: String = "GET",
    /** Путь от адреса источника (или полный URL) с параметрами: /api/stats?limit=10 */
    val path: String = "",
    /** Заголовки запроса, по одному в строке «Имя: значение». */
    val reqHeaders: String = "",
    /** none | json | form | text */
    val bodyType: String = "none",
    val body: String = "",
    /** json | csv | xml | text */
    val parser: String = "json",
    /** JSONata или путь до строк (JSON), путь к повторяющемуся элементу (XML). */
    val root: String = "",
    /** Корень — один объект, а не массив (одна строка). */
    val rootIsObject: Boolean = false,
    /** Колоночный формат: {"a":[1,2],"b":[3,4]}. */
    val columnar: Boolean = false,
    /** Колонки «селектор → подпись → тип», каждая строка «sel\talias\ttype» (type: string|number|time|bool). */
    val columns: List<String> = emptyList(),
    /** Плитка: колонка и функция (last|first|sum|avg|min|max|count); график: колонка времени. */
    val valueColumn: String = "",
    val agg: String = "last",
    val timeColumn: String = "",
    // ---- панели Grafana ----
    val dashUid: String = "",
    val panelId: Int = 0,
    /** table | chart | stat */
    val display: String = "",
    /** Уведомлять, когда значение выходит за пороги (фоновая проверка). */
    val alert: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("type", type).put("title", title).put("sourceId", sourceId).put("query", query)
        .put("legend", legend).put("range", range).put("unit", unit).put("decimals", decimals)
        .put("warn", warn).put("crit", crit).put("targets", JSONArray(targets)).put("confirm", confirm)
        .put("refreshSec", refreshSec)
        .put("method", method).put("path", path).put("reqHeaders", reqHeaders).put("bodyType", bodyType).put("body", body)
        .put("parser", parser).put("root", root).put("rootIsObject", rootIsObject).put("columnar", columnar)
        .put("columns", JSONArray(columns)).put("valueColumn", valueColumn).put("agg", agg).put("timeColumn", timeColumn)
        .put("dashUid", dashUid).put("panelId", panelId).put("display", display).put("alert", alert)

    companion object {
        const val TABLE = "table"
        const val CHART = "chart"
        const val STAT = "stat"
        const val COMMAND = "command"
        const val BUTTON = "button"
        const val API_TABLE = "api_table"
        const val API_STAT = "api_stat"
        const val API_CHART = "api_chart"
        const val GRAFANA = "grafana"

        private fun JSONObject.optDoubleOrNull(k: String) = if (isNull(k) || !has(k)) null else optDouble(k).takeIf { !it.isNaN() }

        fun fromJson(o: JSONObject) = Block(
            id = o.optString("id"), type = o.optString("type", TABLE), title = o.optString("title"),
            sourceId = o.optString("sourceId").takeIf { it.isNotEmpty() && it != "null" }, query = o.optString("query"),
            legend = o.optString("legend"), range = o.optString("range", "1h"), unit = o.optString("unit"),
            decimals = o.optInt("decimals", 2), warn = o.optDoubleOrNull("warn"), crit = o.optDoubleOrNull("crit"),
            targets = o.optJSONArray("targets")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty(),
            confirm = o.optBoolean("confirm"), refreshSec = o.optInt("refreshSec", 30),
            method = o.optString("method", "GET"), path = o.optString("path"), reqHeaders = o.optString("reqHeaders"),
            bodyType = o.optString("bodyType", "none"), body = o.optString("body"), parser = o.optString("parser", "json"),
            root = o.optString("root"), rootIsObject = o.optBoolean("rootIsObject"), columnar = o.optBoolean("columnar"),
            columns = o.optJSONArray("columns")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty(),
            valueColumn = o.optString("valueColumn"), agg = o.optString("agg", "last"), timeColumn = o.optString("timeColumn"),
            dashUid = o.optString("dashUid"), panelId = o.optInt("panelId"), display = o.optString("display"), alert = o.optBoolean("alert"),
        )
    }
}

data class Board(val id: String = UUID.randomUUID().toString(), val name: String = "", val blocks: List<Block> = emptyList()) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("blocks", JSONArray(blocks.map { it.toJson() }))

    companion object {
        fun fromJson(o: JSONObject) = Board(
            o.optString("id"), o.optString("name"),
            o.optJSONArray("blocks")?.let { a -> List(a.length()) { Block.fromJson(a.getJSONObject(it)) } }.orEmpty(),
        )
    }
}

/** Пульты и источники данных (в зашифрованном файле: у Grafana-источников будут токены). */
class PultStore(context: Context) {
    private val file = EncryptedJsonFile(File(context.filesDir, "pult.bin"))
    private val _boards = MutableStateFlow<List<Board>>(emptyList())
    private val _sources = MutableStateFlow<List<DataSource>>(emptyList())
    val boards: StateFlow<List<Board>> = _boards
    val sources: StateFlow<List<DataSource>> = _sources

    init {
        runCatching {
            // Файл — массив из одного объекта {boards, sources}
            val o = file.read()?.optJSONObject(0) ?: return@runCatching
            _boards.value = o.optJSONArray("boards")?.let { a -> List(a.length()) { Board.fromJson(a.getJSONObject(it)) } }.orEmpty()
            _sources.value = o.optJSONArray("sources")?.let { a -> List(a.length()) { DataSource.fromJson(a.getJSONObject(it)) } }.orEmpty()
        }
    }

    private fun save() {
        file.write(JSONArray().put(JSONObject()
            .put("boards", JSONArray(_boards.value.map { it.toJson() }))
            .put("sources", JSONArray(_sources.value.map { it.toJson() }))))
    }

    fun board(id: String) = _boards.value.firstOrNull { it.id == id }
    fun source(id: String?) = _sources.value.firstOrNull { it.id == id }

    fun upsert(b: Board) {
        _boards.value = if (_boards.value.any { it.id == b.id }) _boards.value.map { if (it.id == b.id) b else it } else _boards.value + b
        save()
    }

    fun deleteBoard(id: String) {
        _boards.value = _boards.value.filterNot { it.id == id }
        save()
    }

    fun upsert(s: DataSource) {
        _sources.value = if (_sources.value.any { it.id == s.id }) _sources.value.map { if (it.id == s.id) s else it } else _sources.value + s
        save()
    }

    fun deleteSource(id: String) {
        _sources.value = _sources.value.filterNot { it.id == id }
        save()
    }

    /** Демо: источник с выдуманными метриками и пульт с примерами всех блоков. */
    fun addDemo(demoServerId: String?): Board {
        val src = _sources.value.firstOrNull { it.isDemo && it.kind == DataSource.KIND_PROMETHEUS } ?: DataSource(name = "Демо-Prometheus", via = DataSource.VIA_DEMO).also { upsert(it) }
        val graf = _sources.value.firstOrNull { it.isDemo && it.kind == DataSource.KIND_GRAFANA }
            ?: DataSource(name = "Демо-Grafana", kind = DataSource.KIND_GRAFANA, via = DataSource.VIA_DEMO).also { upsert(it) }
        val api = _sources.value.firstOrNull { it.isDemo && it.kind == DataSource.KIND_HTTP }
            ?: DataSource(name = "Демо-API", kind = DataSource.KIND_HTTP, via = DataSource.VIA_DEMO).also { upsert(it) }
        val targets = listOfNotNull(demoServerId)
        val b = Board(
            name = "Демо-пульт",
            blocks = listOf(
                Block(type = Block.STAT, title = "Запросов в секунду", sourceId = src.id, query = "sum(rate(http_requests_total[\$__rate_interval]))", unit = "req/s", decimals = 0),
                Block(type = Block.STAT, title = "Ошибки 5xx", sourceId = src.id, query = "sum(rate(http_requests_total{code=~\"5..\"}[5m]))", unit = "req/s", decimals = 2, warn = 0.5, crit = 2.0),
                Block(type = Block.CHART, title = "Запросы по подам", sourceId = src.id, query = "sum by (pod) (rate(http_requests_total[\$__rate_interval]))", legend = "{{pod}}", unit = "req/s", range = "1h"),
                Block(type = Block.TABLE, title = "CPU подов", sourceId = src.id, query = "sum by (namespace, pod) (rate(container_cpu_usage_seconds_total[5m])) * 100", unit = "%", decimals = 1, warn = 70.0, crit = 90.0),
                Block(
                    type = Block.API_TABLE, title = "Тесты по источникам (как Infinity)", sourceId = api.id,
                    method = "POST", path = "/api/stats", bodyType = "json", body = "{\"start\":\${__from},\"end\":\${__to}}",
                    root = "by_originator_rows", range = "24h",
                    columns = listOf("originator\tOriginator\tstring", "total\tTotal\tnumber", "success\tOK\tnumber", "failed\tFailed\tnumber", "success_rate\tSuccess %\tnumber"),
                ),
                Block(
                    type = Block.API_CHART, title = "Тесты по часам (API)", sourceId = api.id, method = "POST", path = "/api/stats",
                    bodyType = "json", body = "{\"start\":\${__from},\"end\":\${__to}}", root = "timeline", timeColumn = "time", range = "24h",
                ),
                Block(type = Block.GRAFANA, title = "Tests by Originator (из Grafana)", sourceId = graf.id, dashUid = "demo-tests", panelId = 1, display = "table", range = "24h", valueColumn = "Success %"),
                Block(type = Block.GRAFANA, title = "Успешных тестов (из Grafana)", sourceId = graf.id, dashUid = "demo-tests", panelId = 3, display = "stat"),
                Block(type = Block.COMMAND, title = "Диски сервера", query = "df -h -x tmpfs -x devtmpfs", targets = targets),
                Block(type = Block.BUTTON, title = "Аптайм на всех серверах", query = "uptime", targets = listOf("*")),
            ),
        )
        upsert(b)
        return b
    }
}
