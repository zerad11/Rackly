package dev.rackly.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import dev.rackly.ui.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.rackly.data.Block
import dev.rackly.data.PultStore
import dev.rackly.pult.ApiData
import dev.rackly.pult.Frame
import dev.rackly.pult.PultData
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

private val PERIOD_VARS = listOf("__from", "__to", "__range", "__interval")

private fun usesPeriod(b: Block) = PERIOD_VARS.any { v -> b.path.contains(v) || b.body.contains(v) || b.reqHeaders.contains(v) }

/** Переключатель периода у блока — если в запросе есть ${__from}/${__to}. */
@Composable
internal fun PeriodChips(b: Block, range: String, onRange: (String) -> Unit) {
    if (b.type != Block.GRAFANA && !usesPeriod(b)) return
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("15m", "1h", "6h", "24h", "7d", "30d").forEach { r -> FilterChip(selected = range == r, onClick = { onRange(r) }, label = { Text(r) }) }
    }
}

/** Значение ячейки: целые без дробной части, время — датой, да/нет — галочкой. */
private fun cell(v: Any?, type: String, decimals: Int): String = when {
    v == null -> "—"
    type == "time" && v is Long -> SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date(v))
    type == "bool" && v is Boolean -> if (v) "✓" else "✗"
    v is Double -> if (abs(v - v.roundToLong()) < 1e-9 && abs(v) < 1e15) v.roundToLong().toString() else "%.${decimals.coerceIn(0, 6)}f".format(v)
    else -> v.toString()
}

@Composable
internal fun ApiTableBlock(b: Block, store: PultStore, tick: Int) {
    val ctx = LocalContext.current
    var range by remember(b.id) { mutableStateOf(b.range) }
    val state = rememberLoad(b.copy(range = range), tick, b.refreshSec) { ApiData.frame(ctx, requireSource(store, b), b.copy(range = range)) }
    PeriodChips(b, range) { range = it }
    LoadState(state) {
        val f = (state as Load.Done<Frame>).value
        if (f.rows.isEmpty()) {
            Text("Нет строк — проверьте путь до данных (Rows/Root)", style = MaterialTheme.typography.bodySmall)
            return@LoadState
        }
        FrameTable(f, b, b.valueColumn, b.warn, b.crit)
        UpdatedAt(state)
    }
}

/** Таблица с сортировкой по нажатию на заголовок и подсветкой колонки по порогам. */
@Composable
internal fun FrameTable(f: Frame, b: Block, highlight: String, warn: Double?, crit: Double?, unit: String = "", levelOf: ((Double?) -> Int)? = null) {
    var sortCol by remember(b.id) { mutableStateOf(-1) }
    var desc by remember(b.id) { mutableStateOf(true) }
    val hl = highlight.takeIf { it.isNotBlank() }?.let { f.index(it) }
    val rows = if (sortCol < 0) f.rows else f.rows.sortedWith { x, y ->
        val a = x.getOrNull(sortCol)
        val c = y.getOrNull(sortCol)
        val r = when {
            a is Number && c is Number -> a.toDouble().compareTo(c.toDouble())
            a == null -> -1
            c == null -> 1
            else -> a.toString().compareTo(c.toString(), ignoreCase = true)
        }
        if (desc) -r else r
    }
    Column(Modifier.horizontalScroll(rememberScrollState())) {
        Row(Modifier.padding(vertical = 2.dp)) {
            f.cols.forEachIndexed { i, c ->
                TableCell(
                    c.name + if (sortCol == i) (if (desc) " ↓" else " ↑") else "",
                    header = true,
                    modifier = Modifier.clickable { if (sortCol == i) desc = !desc else { sortCol = i; desc = true } },
                )
            }
        }
        HorizontalDivider()
        rows.take(500).forEach { r ->
            Row(Modifier.padding(vertical = 1.dp)) {
                f.cols.forEachIndexed { i, c ->
                    val v = r.getOrNull(i)
                    val num = (v as? Number)?.toDouble()
                    val color = if (i == hl) levelColor(levelOf?.invoke(num) ?: PultData.level(num, warn, crit)) else androidx.compose.ui.graphics.Color.Unspecified
                    val text = if (unit.isNotEmpty() && v is Double && c.type == "number") PultData.format(v, unit, b.decimals) else cell(v, c.type, b.decimals)
                    TableCell(text, bold = i == hl, color = color)
                }
            }
        }
        if (rows.size > 500) Text("…и ещё ${rows.size - 500}", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun ApiStatBlock(b: Block, store: PultStore, tick: Int) {
    val ctx = LocalContext.current
    var range by remember(b.id) { mutableStateOf(b.range) }
    val state = rememberLoad(b.copy(range = range), tick, b.refreshSec) { ApiData.frame(ctx, requireSource(store, b), b.copy(range = range)) }
    PeriodChips(b, range) { range = it }
    LoadState(state) {
        val f = (state as Load.Done<Frame>).value
        val v = ApiData.aggregate(f, b.valueColumn, b.agg)
        Text(
            PultData.format(v, b.unit, b.decimals),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
            color = levelColor(PultData.level(v, b.warn, b.crit)),
        )
        Text(
            listOf(b.agg.let { mapOf("last" to "последнее", "first" to "первое", "sum" to "сумма", "avg" to "среднее", "min" to "минимум", "max" to "максимум", "count" to "строк")[it] ?: it }, b.valueColumn).filter { it.isNotBlank() }.joinToString(" · "),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun ApiChartBlock(b: Block, store: PultStore, tick: Int) {
    val ctx = LocalContext.current
    var range by remember(b.id) { mutableStateOf(b.range) }
    val state = rememberLoad(b.copy(range = range), tick, b.refreshSec.coerceAtLeast(15)) { ApiData.frame(ctx, requireSource(store, b), b.copy(range = range)) }
    PeriodChips(b, range) { range = it }
    LoadState(state) {
        val f = (state as Load.Done<Frame>).value
        val series = ApiData.series(f, b.timeColumn, b.valueColumn)
        if (series.isEmpty()) {
            Text("Нет числовых колонок для графика (колонки: ${f.cols.joinToString { "${it.name}:${it.type}" }})", style = MaterialTheme.typography.bodySmall)
            return@LoadState
        }
        SeriesChart(series, b)
    }
}

/** Поля запроса и разбора — как в Infinity. */
@Composable
internal fun ApiEditorFields(b: Block, onChange: (Block) -> Unit, type: String) {
    Text("Запрос", style = MaterialTheme.typography.labelLarge)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("GET", "POST", "PUT", "PATCH", "DELETE").forEach { m ->
            FilterChip(selected = b.method == m, onClick = { onChange(b.copy(method = m)) }, label = { Text(m) })
        }
    }
    OutlinedTextField(
        b.path, { onChange(b.copy(path = it.trim())) },
        label = { Text("Путь или URL") },
        placeholder = { Text("/api/stats?limit=100") },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        b.reqHeaders, { onChange(b.copy(reqHeaders = it)) },
        label = { Text("Заголовки (необязательно)") },
        placeholder = { Text("Accept: application/json") },
        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
        modifier = Modifier.fillMaxWidth(),
    )
    if (b.method != "GET") {
        Text("Тело", style = MaterialTheme.typography.labelLarge)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("none" to "Нет", "json" to "JSON", "form" to "x-www-form-urlencoded", "text" to "Текст").forEach { (k, l) ->
                FilterChip(selected = b.bodyType == k, onClick = { onChange(b.copy(bodyType = k)) }, label = { Text(l) })
            }
        }
        if (b.bodyType != "none") OutlinedTextField(
            b.body, { onChange(b.copy(body = it)) },
            label = { Text("Тело запроса") },
            placeholder = { Text("{\"start\":\${__from},\"end\":\${__to}}") },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
            modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp),
        )
    }
    Text(
        "Переменные Grafana: \${__from}, \${__to} (мс), \${__from:date:seconds}, \${__from:date:iso}, \$__interval, \${__range_s} — подставятся по выбранному периоду.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    Text("Разбор ответа", style = MaterialTheme.typography.labelLarge)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("json" to "JSON", "csv" to "CSV/TSV", "xml" to "XML", "text" to "Текст колонками").forEach { (k, l) ->
            FilterChip(selected = b.parser == k, onClick = { onChange(b.copy(parser = k)) }, label = { Text(l) })
        }
    }
    if (b.parser == "json" || b.parser == "xml") OutlinedTextField(
        b.root, { onChange(b.copy(root = it)) },
        label = { Text(if (b.parser == "json") "Rows/Root — JSONata или путь" else "Путь к повторяющемуся элементу") },
        placeholder = { Text(if (b.parser == "json") "by_originator_rows" else "items/item") },
        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
        modifier = Modifier.fillMaxWidth(),
    )
    if (b.parser == "json") {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { onChange(b.copy(rootIsObject = !b.rootIsObject)) }) {
            Checkbox(checked = b.rootIsObject, onCheckedChange = null)
            Spacer(Modifier.width(6.dp))
            Text("Корень — объект, а не массив (одна строка)")
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { onChange(b.copy(columnar = !b.columnar)) }) {
            Checkbox(checked = b.columnar, onCheckedChange = null)
            Spacer(Modifier.width(6.dp))
            Text("Данные по колонкам ({\"a\":[…],\"b\":[…]})")
        }
    }

    Text("Колонки (необязательно — иначе все)", style = MaterialTheme.typography.labelLarge)
    val specs = b.columns.map { it.split('\t').let { p -> Triple(p.getOrElse(0) { "" }, p.getOrElse(1) { "" }, p.getOrElse(2) { "auto" }) } }
    fun save(list: List<Triple<String, String, String>>) = onChange(b.copy(columns = list.map { "${it.first}\t${it.second}\t${it.third}" }))
    specs.forEachIndexed { i, (sel, alias, t) ->
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(sel, { v -> save(specs.toMutableList().also { it[i] = Triple(v.trim(), alias, t) }) }, label = { Text("Селектор") }, singleLine = true, modifier = Modifier.weight(1f))
                OutlinedTextField(alias, { v -> save(specs.toMutableList().also { it[i] = Triple(sel, v, t) }) }, label = { Text("как") }, singleLine = true, modifier = Modifier.weight(1f))
                IconButton(onClick = { save(specs.toMutableList().also { it.removeAt(i) }) }) { Icon(Icons.Filled.Close, contentDescription = "Убрать колонку") }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf("auto" to "авто", "string" to "строка", "number" to "число", "time" to "время", "bool" to "да/нет").forEach { (k, l) ->
                    FilterChip(selected = t == k, onClick = { save(specs.toMutableList().also { it[i] = Triple(sel, alias, k) }) }, label = { Text(l) })
                }
            }
        }
    }
    OutlinedButton(onClick = { save(specs + Triple("", "", "auto")) }) { Text("+ Колонка") }

    when (type) {
        Block.API_TABLE -> OutlinedTextField(
            b.valueColumn, { onChange(b.copy(valueColumn = it.trim())) },
            label = { Text("Подсветить колонку порогами (необязательно)") },
            placeholder = { Text("Success %") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Block.API_STAT -> {
            OutlinedTextField(b.valueColumn, { onChange(b.copy(valueColumn = it.trim())) }, label = { Text("Колонка значения") }, placeholder = { Text("первая числовая") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("last" to "последнее", "first" to "первое", "sum" to "сумма", "avg" to "среднее", "min" to "мин", "max" to "макс", "count" to "число строк").forEach { (k, l) ->
                    FilterChip(selected = b.agg == k, onClick = { onChange(b.copy(agg = k)) }, label = { Text(l) })
                }
            }
        }
        Block.API_CHART -> {
            OutlinedTextField(b.timeColumn, { onChange(b.copy(timeColumn = it.trim())) }, label = { Text("Колонка времени") }, placeholder = { Text("найдётся сама (time, timestamp…)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(b.valueColumn, { onChange(b.copy(valueColumn = it)) }, label = { Text("Колонки значений через запятую") }, placeholder = { Text("все числовые") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
    }
}
