package dev.rackly.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import dev.rackly.ui.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rackly.data.Block
import dev.rackly.data.DataSource
import dev.rackly.data.PultStore
import dev.rackly.pult.GrafanaData
import dev.rackly.pult.PultData
import dev.rackly.ssh.describeError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Панель Grafana в Пульте. */
@Composable
internal fun GrafanaBlock(b: Block, store: PultStore, tick: Int) {
    val ctx = LocalContext.current
    var range by remember(b.id) { mutableStateOf(b.range) }
    val state = rememberLoad(b.copy(range = range), tick, if (b.display == "chart") b.refreshSec.coerceAtLeast(15) else b.refreshSec) {
        GrafanaData.query(ctx, requireSource(store, b), b, range)
    }
    PeriodChips(b, range) { range = it }
    LoadState(state) {
        val d = (state as Load.Done<GrafanaData.PanelData>).value
        val unit = b.unit.ifBlank { GrafanaData.displayUnit(d.unit) }
        val own = b.warn != null || b.crit != null
        val warn = b.warn
        val crit = b.crit
        val lvl: (Double?) -> Int = { v -> if (own) PultData.level(v, warn, crit) else d.level(v) }
        when (b.display) {
            "chart" -> {
                val series = GrafanaData.series(d)
                if (series.isEmpty()) Text("Нет рядов времени — переключите вид на «Таблица» (✎)", style = MaterialTheme.typography.bodySmall)
                else SeriesChart(series, b.copy(unit = unit))
            }
            "stat" -> {
                val vals = GrafanaData.stats(d)
                if (vals.isEmpty()) Text("Нет числовых значений", style = MaterialTheme.typography.bodySmall)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    vals.take(8).forEach { (name, v) ->
                        Column {
                            Text(PultData.format(v, unit, b.decimals), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold,
                                color = levelColor(lvl(v)))
                            if (vals.size > 1) Text(name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            else -> {
                val f = GrafanaData.table(d)
                if (f.rows.isEmpty()) Text("Нет строк за этот период", style = MaterialTheme.typography.bodySmall)
                else FrameTable(f, b, b.valueColumn, warn, crit, unit, levelOf = lvl)
            }
        }
        UpdatedAt(state)
    }
}

/** Импорт панелей: источник → дашборд → галочки на панелях. */
@Composable
internal fun GrafanaImportDialog(store: PultStore, onDismiss: () -> Unit, onAdd: (List<Block>) -> Unit, onNewSource: () -> Unit) {
    val ctx = LocalContext.current
    val sources by store.sources.collectAsStateWithLifecycle()
    val graf = sources.filter { it.kind == DataSource.KIND_GRAFANA }
    var src by remember { mutableStateOf(graf.firstOrNull()) }
    var query by remember { mutableStateOf("") }
    var dashes by remember { mutableStateOf<List<GrafanaData.Dash>?>(null) }
    var dash by remember { mutableStateOf<GrafanaData.Dash?>(null) }
    var panels by remember { mutableStateOf<List<GrafanaData.PanelInfo>?>(null) }
    val picked = remember { mutableStateMapOf<Int, Boolean>() }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(src?.id, query) {
        val s = src ?: return@LaunchedEffect
        delay(if (query.isEmpty()) 0 else 400)
        error = null
        dashes = null
        try { dashes = GrafanaData.dashboards(ctx, s, query) } catch (e: CancellationException) { throw e } catch (e: Exception) { error = describeError(e) }
    }
    LaunchedEffect(dash?.uid) {
        val s = src ?: return@LaunchedEffect
        val d = dash ?: return@LaunchedEffect
        panels = null
        picked.clear()
        try {
            panels = GrafanaData.panels(ctx, s, d.uid).also { list -> list.forEach { picked[it.id] = true } }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = describeError(e) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(dash?.title ?: "Панели из Grafana") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (graf.isEmpty()) {
                    Text("Сначала добавьте источник «Grafana»: адрес и токен сервисного аккаунта.")
                    return@Column
                }
                if (dash == null) {
                    if (graf.size > 1) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        graf.forEach { g -> FilterChip(selected = src?.id == g.id, onClick = { src = g }, label = { Text(g.name) }) }
                    }
                    OutlinedTextField(query, { query = it }, label = { Text("Поиск дашборда") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (dash == null) {
                    val list = dashes
                    if (list == null && error == null) CircularProgressIndicator(Modifier.padding(8.dp))
                    if (list != null) LazyColumn(Modifier.heightIn(max = 380.dp)) {
                        if (list.isEmpty()) item { Text("Дашбордов не найдено", style = MaterialTheme.typography.bodySmall) }
                        items(list, key = { it.uid }) { d ->
                            Column(Modifier.fillMaxWidth().clickable { dash = d }.padding(vertical = 8.dp)) {
                                Text(d.title)
                                Text(d.folder, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                } else {
                    val list = panels
                    if (list == null && error == null) CircularProgressIndicator(Modifier.padding(8.dp))
                    if (list != null) LazyColumn(Modifier.heightIn(max = 380.dp)) {
                        if (list.isEmpty()) item { Text("В дашборде нет панелей с данными", style = MaterialTheme.typography.bodySmall) }
                        items(list, key = { it.id }) { p ->
                            Row(Modifier.fillMaxWidth().clickable { picked[p.id] = !(picked[p.id] ?: false) }, verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = picked[p.id] == true, onCheckedChange = { picked[p.id] = it })
                                Column {
                                    Text(p.title)
                                    Text(p.type + " → " + when (p.display) { "chart" -> "график"; "stat" -> "плитка"; else -> "таблица" },
                                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            when {
                graf.isEmpty() -> TextButton(onClick = onNewSource) { Text("Добавить источник") }
                dash != null -> {
                    val n = picked.count { it.value }
                    TextButton(enabled = n > 0, onClick = {
                        val s = src!!
                        val d = dash!!
                        onAdd(panels.orEmpty().filter { picked[it.id] == true }.map { p ->
                            Block(type = Block.GRAFANA, title = p.title, sourceId = s.id, dashUid = d.uid, panelId = p.id, display = p.display,
                                range = "1h", refreshSec = if (p.display == "chart") 60 else 30)
                        })
                    }) { Text("Добавить ($n)") }
                }
                else -> {}
            }
        },
        dismissButton = {
            TextButton(onClick = { if (dash != null) { dash = null; panels = null } else onDismiss() }) { Text(if (dash != null) "Назад" else "Отмена") }
        },
    )
}
