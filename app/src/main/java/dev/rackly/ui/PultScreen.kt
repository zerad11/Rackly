package dev.rackly.ui

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import dev.rackly.ui.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rackly.App
import dev.rackly.data.Block
import dev.rackly.data.Board
import dev.rackly.data.DataSource
import dev.rackly.data.PultStore
import dev.rackly.data.Server
import dev.rackly.pult.PromResult
import dev.rackly.pult.PultData
import dev.rackly.ssh.Connector
import dev.rackly.ssh.describeError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Цвета рядов графика (различимы на светлой и тёмной теме). */
private val SeriesColors = listOf(
    Color(0xFF3B82F6), Color(0xFF10B981), Color(0xFFF59E0B), Color(0xFFEF4444),
    Color(0xFF8B5CF6), Color(0xFF06B6D4), Color(0xFFEC4899), Color(0xFF84CC16),
)

private val BlockTypes = listOf(
    Block.TABLE to "Таблица (PromQL)",
    Block.CHART to "График (PromQL)",
    Block.STAT to "Плитка-показатель (PromQL)",
    Block.COMMAND to "Таблица из команды",
    Block.BUTTON to "Кнопка: запуск на серверах",
    Block.API_TABLE to "Таблица из API (JSON, CSV, XML — как Infinity)",
    Block.API_STAT to "Плитка из API",
    Block.API_CHART to "График из API",
)

private fun typeLabel(t: String) = BlockTypes.firstOrNull { it.first == t }?.second ?: t

// =====================================================================
// Вкладка «Пульт»: список пультов
// =====================================================================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PultHome(store: PultStore, servers: List<Server>, onOpen: (Board) -> Unit) {
    val boards by store.boards.collectAsStateWithLifecycle()
    var creating by remember { mutableStateOf(false) }
    var sources by remember { mutableStateOf(false) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Пульт") },
                actions = { TextButton(onClick = { sources = true }) { Text("Источники") } },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { creating = true },
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text("Новый пульт") },
            )
        },
    ) { pad ->
        LazyColumn(Modifier.fillMaxSize().padding(pad), contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp)) {
            items(boards, key = { it.id }) { b ->
                ElevatedCard(Modifier.fillMaxWidth().padding(vertical = 6.dp).clickable { onOpen(b) }) {
                    Column(Modifier.padding(16.dp)) {
                        Text(b.name, style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (b.blocks.isEmpty()) "Пусто — добавьте блоки"
                            else b.blocks.groupingBy { typeLabel(it.type).substringBefore(" (").substringBefore(":") }.eachCount()
                                .entries.joinToString(" · ") { "${it.key}: ${it.value}" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            item {
                Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (boards.isEmpty()) Text(
                        "Пульт — ваши собственные экраны: таблицы и графики из Prometheus (те же запросы, что в Grafana), " +
                            "плитки-показатели, таблицы из вывода команд и кнопки, которые запускают команду сразу на нескольких серверах.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (boards.none { it.name == "Демо-пульт" }) OutlinedButton(
                        onClick = { onOpen(store.addDemo(servers.firstOrNull { it.isDemo }?.id)) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Попробовать на демо-пульте") }
                    Spacer(Modifier.height(72.dp))
                }
            }
        }
    }
    if (creating) NameDialog("Новый пульт", "", onDismiss = { creating = false }) { name ->
        creating = false
        val b = Board(name = name)
        store.upsert(b)
        onOpen(b)
    }
    if (sources) SourcesDialog(store, servers, onDismiss = { sources = false })
}

@Composable
private fun NameDialog(title: String, initial: String, onDismiss: () -> Unit, onOk: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(name, { name = it }, label = { Text("Название") }, singleLine = true) },
        confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { onOk(name.trim()) }) { Text("Готово") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

// =====================================================================
// Экран пульта
// =====================================================================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BoardScreen(store: PultStore, boardId: String, servers: List<Server>, onBack: () -> Unit) {
    val boards by store.boards.collectAsStateWithLifecycle()
    val board = boards.firstOrNull { it.id == boardId }
    if (board == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    var editMode by rememberSaveable { mutableStateOf(board.blocks.isEmpty()) }
    var editing by remember { mutableStateOf<Block?>(null) }
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var newGrafana by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }

    fun save(blocks: List<Block>) = store.upsert(board.copy(blocks = blocks))

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(board.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад") } },
                actions = {
                    IconButton(onClick = { tick++ }) { Icon(Icons.Filled.Refresh, contentDescription = "Обновить") }
                    IconButton(onClick = { editMode = !editMode }) {
                        Icon(Icons.Filled.Edit, contentDescription = "Изменить", tint = if (editMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                    }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Ещё") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Переименовать") }, onClick = { menu = false; renaming = true })
                            DropdownMenuItem(text = { Text("Удалить пульт") }, onClick = { menu = false; deleting = true })
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            if (editMode) Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ExtendedFloatingActionButton(
                    onClick = { importing = true },
                    icon = { Text("G", fontWeight = FontWeight.Bold) },
                    text = { Text("Из Grafana") },
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                )
                ExtendedFloatingActionButton(
                    onClick = { editing = Block(type = "") },
                    icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                    text = { Text("Блок") },
                )
            }
        },
    ) { pad ->
        // Подряд идущие плитки — по две в ряд
        val rows = remember(board.blocks) {
            val out = mutableListOf<List<Block>>()
            var i = 0
            val bs = board.blocks
            while (i < bs.size) {
                if (bs[i].type == Block.STAT && i + 1 < bs.size && bs[i + 1].type == Block.STAT) {
                    out += listOf(bs[i], bs[i + 1]); i += 2
                } else {
                    out += listOf(bs[i]); i++
                }
            }
            out
        }
        LazyColumn(Modifier.fillMaxSize().padding(pad), contentPadding = androidx.compose.foundation.layout.PaddingValues(10.dp)) {
            if (board.blocks.isEmpty()) item {
                Text(
                    "Пульт пуст. Нажмите «Блок», чтобы добавить таблицу, график, плитку или кнопку.",
                    modifier = Modifier.padding(8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(rows, key = { r -> r.joinToString { it.id } }) { row ->
                Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { b ->
                        Box(Modifier.weight(1f)) {
                            BlockCard(
                                block = b,
                                store = store,
                                servers = servers,
                                tick = tick,
                                editMode = editMode,
                                onEdit = { editing = b },
                                onDelete = { save(board.blocks.filterNot { it.id == b.id }) },
                                onMove = { dir ->
                                    val list = board.blocks.toMutableList()
                                    val i = list.indexOfFirst { it.id == b.id }
                                    val j = i + dir
                                    if (i >= 0 && j in list.indices) {
                                        list[i] = list[j].also { list[j] = list[i] }
                                        save(list)
                                    }
                                },
                            )
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(80.dp)) }
        }
    }

    editing?.let { b ->
        BlockEditor(
            initial = b,
            store = store,
            servers = servers,
            onDismiss = { editing = null },
            onSave = { nb ->
                editing = null
                save(if (board.blocks.any { it.id == nb.id }) board.blocks.map { if (it.id == nb.id) nb else it } else board.blocks + nb)
            },
        )
    }
    if (importing) GrafanaImportDialog(
        store = store,
        onDismiss = { importing = false },
        onAdd = { list -> importing = false; save(board.blocks + list); editMode = false },
        onNewSource = { importing = false; newGrafana = true },
    )
    if (newGrafana) SourceEditor(
        initial = DataSource(name = "Grafana", kind = DataSource.KIND_GRAFANA, port = 80, namespace = "monitoring"),
        store = store, servers = servers,
        onDismiss = { newGrafana = false },
        onSave = { s -> store.upsert(s); newGrafana = false; importing = true },
    )
    if (renaming) NameDialog("Название пульта", board.name, onDismiss = { renaming = false }) { renaming = false; store.upsert(board.copy(name = it)) }
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text("Удалить пульт «${board.name}»?") },
        confirmButton = { TextButton(onClick = { deleting = false; store.deleteBoard(board.id); onBack() }) { Text("Удалить") } },
        dismissButton = { TextButton(onClick = { deleting = false }) { Text("Отмена") } },
    )
}

// =====================================================================
// Блоки
// =====================================================================

/** Состояние загрузки блока. */
internal sealed interface Load<out T> {
    data object Loading : Load<Nothing>
    data class Done<T>(val value: T, val at: Long = System.currentTimeMillis()) : Load<T>
    data class Failed(val message: String) : Load<Nothing>
}

/** Периодически загружает данные блока, пока он на экране. */
@Composable
internal fun <T> rememberLoad(key: Any, tick: Int, refreshSec: Int, loader: suspend () -> T): Load<T> {
    var state by remember(key) { mutableStateOf<Load<T>>(Load.Loading) }
    LaunchedEffect(key, tick) {
        while (true) {
            state = try {
                Load.Done(loader())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Load.Failed(describeError(e))
            }
            if (refreshSec <= 0) break
            delay(refreshSec * 1000L)
        }
    }
    return state
}

@Composable
private fun BlockCard(
    block: Block,
    store: PultStore,
    servers: List<Server>,
    tick: Int,
    editMode: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onMove: (Int) -> Unit,
) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    block.title.ifBlank { typeLabel(block.type) },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (editMode) {
                    IconButton(onClick = { onMove(-1) }, modifier = Modifier.size(32.dp)) { Icon(Icons.Filled.KeyboardArrowUp, contentDescription = "Выше") }
                    IconButton(onClick = { onMove(1) }, modifier = Modifier.size(32.dp)) { Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Ниже") }
                    IconButton(onClick = onEdit, modifier = Modifier.size(32.dp)) { Icon(Icons.Filled.Edit, contentDescription = "Изменить блок") }
                    IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) { Icon(Icons.Filled.Delete, contentDescription = "Удалить блок") }
                }
            }
            when (block.type) {
                Block.TABLE -> PromTableBlock(block, store, tick)
                Block.CHART -> PromChartBlock(block, store, tick)
                Block.STAT -> StatBlock(block, store, tick)
                Block.COMMAND -> CommandBlock(block, servers, tick)
                Block.BUTTON -> ButtonBlock(block, servers)
                Block.API_TABLE -> ApiTableBlock(block, store, tick)
                Block.API_STAT -> ApiStatBlock(block, store, tick)
                Block.API_CHART -> ApiChartBlock(block, store, tick)
                Block.GRAFANA -> GrafanaBlock(block, store, tick)
            }
        }
    }
}

@Composable
internal fun LoadState(state: Load<*>, content: @Composable () -> Unit) {
    when (state) {
        Load.Loading -> Box(Modifier.fillMaxWidth().height(48.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(22.dp)) }
        is Load.Failed -> Text(state.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        is Load.Done<*> -> content()
    }
}

@Composable
internal fun levelColor(level: Int): Color = when (level) {
    2 -> MaterialTheme.colorScheme.error
    1 -> Warn
    else -> MaterialTheme.colorScheme.onSurface
}

internal fun requireSource(store: PultStore, b: Block): DataSource =
    store.source(b.sourceId) ?: throw dev.rackly.pult.SourceException("У блока не выбран источник данных — откройте ✎ и выберите")

@Composable
private fun PromTableBlock(b: Block, store: PultStore, tick: Int) {
    val ctx = LocalContext.current
    val state = rememberLoad(b, tick, b.refreshSec) { PultData.instant(ctx, requireSource(store, b), b.query) }
    var sortDesc by remember { mutableStateOf(true) }
    LoadState(state) {
        val res = (state as Load.Done<PromResult>).value
        if (res.scalar != null) {
            Text(PultData.format(res.scalar, b.unit, b.decimals), style = MaterialTheme.typography.headlineSmall)
            return@LoadState
        }
        if (res.series.isEmpty()) {
            Text("Нет данных — запрос ничего не вернул", style = MaterialTheme.typography.bodySmall)
            return@LoadState
        }
        // Колонки: метки (кроме __name__) или подпись по шаблону, затем значение
        val labelCols = if (b.legend.isNotBlank()) listOf("") else res.series.flatMap { it.labels.keys }.distinct().filter { it != "__name__" }.ifEmpty { listOf("") }
        val rows = res.series.sortedBy { s -> (s.last ?: 0.0).let { if (sortDesc) -it else it } }
        Column(Modifier.horizontalScroll(rememberScrollState())) {
            Row(Modifier.padding(vertical = 2.dp)) {
                labelCols.forEach { c -> TableCell(if (c.isEmpty()) "ряд" else c, header = true) }
                TableCell("значение " + if (sortDesc) "↓" else "↑", header = true, modifier = Modifier.clickable { sortDesc = !sortDesc })
            }
            HorizontalDivider()
            rows.take(200).forEach { s ->
                Row(Modifier.padding(vertical = 1.dp)) {
                    labelCols.forEach { c -> TableCell(if (c.isEmpty()) PultData.legend(b.legend, s) else s.labels[c].orEmpty()) }
                    TableCell(PultData.format(s.last, b.unit, b.decimals), color = levelColor(PultData.level(s.last, b.warn, b.crit)), bold = true)
                }
            }
            if (rows.size > 200) Text("…и ещё ${rows.size - 200}", style = MaterialTheme.typography.bodySmall)
        }
        UpdatedAt(state)
    }
}

@Composable
internal fun TableCell(text: String, header: Boolean = false, bold: Boolean = false, color: Color = Color.Unspecified, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier.widthIn(min = 64.dp, max = 260.dp).padding(end = 12.dp),
        style = MaterialTheme.typography.bodySmall,
        fontFamily = if (header) null else Mono,
        fontWeight = if (header || bold) FontWeight.SemiBold else null,
        color = if (header) MaterialTheme.colorScheme.onSurfaceVariant else color,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun UpdatedAt(state: Load<*>) {
    val at = (state as? Load.Done<*>)?.at ?: return
    Text(
        "обновлено " + SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(at)),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun StatBlock(b: Block, store: PultStore, tick: Int) {
    val ctx = LocalContext.current
    val state = rememberLoad(b, tick, b.refreshSec) { PultData.instant(ctx, requireSource(store, b), b.query) }
    LoadState(state) {
        val res = (state as Load.Done<PromResult>).value
        val values = if (res.scalar != null) listOf("" to res.scalar) else res.series.map { PultData.legend(b.legend, it) to it.last }
        if (values.isEmpty()) {
            Text("—", style = MaterialTheme.typography.headlineMedium)
            return@LoadState
        }
        if (values.size == 1) {
            val v = values[0].second
            Text(
                PultData.format(v, b.unit, b.decimals),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
                color = levelColor(PultData.level(v, b.warn, b.crit)),
            )
        } else values.take(6).forEach { (name, v) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(PultData.format(v, b.unit, b.decimals), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = levelColor(PultData.level(v, b.warn, b.crit)))
            }
        }
    }
}

@Composable
private fun PromChartBlock(b: Block, store: PultStore, tick: Int) {
    val ctx = LocalContext.current
    var range by remember(b.id) { mutableStateOf(b.range) }
    val state = rememberLoad(b.copy(range = range), tick, b.refreshSec.coerceAtLeast(30)) { PultData.range(ctx, requireSource(store, b), b.query, range) }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("15m", "1h", "6h", "24h", "7d").forEach { r ->
            FilterChip(selected = range == r, onClick = { range = r }, label = { Text(r) })
        }
    }
    LoadState(state) {
        SeriesChart((state as Load.Done<PromResult>).value.series, b)
    }
}

@Composable
internal fun SeriesChart(allSeries: List<dev.rackly.pult.Series>, b: Block) {
    run {
        val series = allSeries.take(SeriesColors.size)
        if (series.isEmpty() || series.all { it.points.isEmpty() }) {
            Text("Нет данных за этот период", style = MaterialTheme.typography.bodySmall)
            return@run
        }
        val all = series.flatMap { s -> s.points.map { it.second }.filter { !it.isNaN() } }
        val minV = (all.minOrNull() ?: 0.0).let { if (it > 0 && it < (all.maxOrNull() ?: 0.0) * 0.3) 0.0 else it }
        val maxV = (all.maxOrNull() ?: 1.0).let { if (it == minV) it + 1 else it }
        val t0 = series.minOf { s -> s.points.firstOrNull()?.first ?: Long.MAX_VALUE }
        val t1 = series.maxOf { s -> s.points.lastOrNull()?.first ?: 0L }
        val grid = MaterialTheme.colorScheme.outlineVariant
        Row {
            Column(Modifier.height(160.dp).padding(end = 4.dp), verticalArrangement = Arrangement.SpaceBetween) {
                Text(PultData.format(maxV, b.unit, b.decimals), style = MaterialTheme.typography.labelSmall)
                Text(PultData.format((maxV + minV) / 2, b.unit, b.decimals), style = MaterialTheme.typography.labelSmall)
                Text(PultData.format(minV, b.unit, b.decimals), style = MaterialTheme.typography.labelSmall)
            }
            Canvas(Modifier.weight(1f).height(160.dp)) {
                val w = size.width
                val h = size.height
                for (i in 0..2) {
                    val y = h * i / 2f
                    drawLine(grid, Offset(0f, y), Offset(w, y), strokeWidth = 1f)
                }
                val span = (t1 - t0).coerceAtLeast(1)
                series.forEachIndexed { idx, s ->
                    val path = Path()
                    var started = false
                    s.points.forEach { (t, v) ->
                        if (v.isNaN()) { started = false; return@forEach }
                        val x = w * (t - t0) / span.toFloat()
                        val y = h - (h * ((v - minV) / (maxV - minV))).toFloat()
                        if (!started) { path.moveTo(x, y); started = true } else path.lineTo(x, y)
                    }
                    drawPath(path, SeriesColors[idx % SeriesColors.size], style = Stroke(width = 2.dp.toPx()))
                }
            }
        }
        val fmt = SimpleDateFormat(if (t1 - t0 > 86400) "dd.MM HH:mm" else "HH:mm", Locale.getDefault())
        Row(Modifier.fillMaxWidth()) {
            Text(fmt.format(Date(t0 * 1000)), style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
            Text(fmt.format(Date(t1 * 1000)), style = MaterialTheme.typography.labelSmall)
        }
        series.forEachIndexed { idx, s ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).background(SeriesColors[idx % SeriesColors.size], CircleShape))
                Spacer(Modifier.width(6.dp))
                Text(PultData.legend(b.legend, s), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(PultData.format(s.last, b.unit, b.decimals), style = MaterialTheme.typography.bodySmall, fontFamily = Mono)
            }
        }
        if (allSeries.size > series.size) Text("показано ${series.size} рядов из ${allSeries.size}", style = MaterialTheme.typography.labelSmall)
    }
}

private fun targetsOf(b: Block, servers: List<Server>): List<Server> =
    if ("*" in b.targets) servers else servers.filter { it.id in b.targets }

@Composable
private fun CommandBlock(b: Block, servers: List<Server>, tick: Int) {
    val ctx = LocalContext.current
    val server = targetsOf(b, servers).firstOrNull()
    val state = rememberLoad(b, tick, b.refreshSec) {
        val s = server ?: throw dev.rackly.pult.SourceException("Выберите сервер в настройках блока (✎)")
        val r = Connector.exec(ctx, s, b.query, 60)
        if (r.exitCode != 0 && r.output.isBlank()) throw dev.rackly.pult.SourceException(r.error.ifBlank { "код выхода ${r.exitCode}" })
        PultData.parseTable(r.output)
    }
    LoadState(state) {
        val (cols, rows) = (state as Load.Done<Pair<List<String>, List<List<String>>>>).value
        if (server != null) Text(server.name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.horizontalScroll(rememberScrollState())) {
            Row { cols.forEach { TableCell(it, header = true) } }
            HorizontalDivider()
            rows.take(300).forEach { r -> Row { cols.indices.forEach { i -> TableCell(r.getOrNull(i).orEmpty()) } } }
        }
        UpdatedAt(state)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ButtonBlock(b: Block, servers: List<Server>) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val targets = targetsOf(b, servers)
    var running by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<PultData.RunResult>?>(null) }
    var confirm by remember { mutableStateOf(false) }

    fun run(list: List<Server>) {
        running = true
        scope.launch {
            val r = PultData.runOnAll(ctx, list, b.query)
            // Повторный запуск упавших — заменяем их строки
            results = (results.orEmpty().filterNot { old -> r.any { it.server.id == old.server.id } } + r)
                .sortedWith(compareBy({ it.ok }, { it.server.name }))
            running = false
        }
    }

    Text(
        "${b.query.lines().first().take(60)} → " + if ("*" in b.targets) "все серверы (${targets.size})" else targets.joinToString(", ") { it.name }.ifEmpty { "серверы не выбраны" },
        style = MaterialTheme.typography.bodySmall,
        fontFamily = Mono,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
    Button(
        enabled = !running && targets.isNotEmpty(),
        onClick = { if (b.confirm) confirm = true else { results = null; run(targets) } },
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (running) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text("▶ Запустить")
    }
    results?.let { r ->
        val ok = r.count { it.ok }
        Text(
            "Успешно $ok из ${r.size}" + if (ok < r.size) " · ошибок ${r.size - ok}" else "",
            style = MaterialTheme.typography.bodySmall,
            color = if (ok < r.size) MaterialTheme.colorScheme.error else Good,
            modifier = Modifier.clickable { },
        )
        r.forEach { rr -> RunRow(rr) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (ok < r.size) OutlinedButton(enabled = !running, onClick = { run(r.filterNot { it.ok }.map { it.server }) }) { Text("Повторить упавшие") }
            OutlinedButton(onClick = {
                val csv = "server,ok,ms,output\n" + r.joinToString("\n") { rr ->
                    listOf(rr.server.name, rr.ok.toString(), rr.ms.toString(), rr.output.replace("\"", "\"\"")).joinToString(",") { "\"$it\"" }
                }
                shareText(ctx, "${b.title.ifBlank { "результаты" }}.csv", csv)
            }) { Text("Поделиться CSV") }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Запустить на ${targets.size} серверах?") },
        text = { Text(b.query, fontFamily = Mono, fontSize = 12.sp) },
        confirmButton = {
            TextButton(onClick = {
                confirm = false
                scope.launch {
                    if (Auth.confirm(ctx, "Запуск «${b.title}»")) { results = null; run(targets) }
                }
            }) { Text("Запустить") }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } },
    )
}

@Composable
private fun RunRow(r: PultData.RunResult) {
    var open by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clickable { open = !open }.padding(vertical = 3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (r.ok) "✓" else "✗", color = if (r.ok) Good else MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(8.dp))
            Text(r.server.name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text("${r.ms / 1000.0} с", style = MaterialTheme.typography.labelSmall)
        }
        Text(
            r.output,
            fontFamily = Mono,
            fontSize = 11.sp,
            maxLines = if (open) 200 else 2,
            overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// =====================================================================
// Редактор блока
// =====================================================================

@Composable
private fun BlockEditor(initial: Block, store: PultStore, servers: List<Server>, onDismiss: () -> Unit, onSave: (Block) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val sources by store.sources.collectAsStateWithLifecycle()
    var type by remember { mutableStateOf(initial.type) }
    var title by remember { mutableStateOf(initial.title) }
    var sourceId by remember { mutableStateOf(initial.sourceId ?: sources.firstOrNull()?.id) }
    var query by remember { mutableStateOf(initial.query) }
    var legend by remember { mutableStateOf(initial.legend) }
    var range by remember { mutableStateOf(initial.range) }
    var unit by remember { mutableStateOf(initial.unit) }
    var decimals by remember { mutableStateOf(initial.decimals.toString()) }
    var warn by remember { mutableStateOf(initial.warn?.toString().orEmpty()) }
    var crit by remember { mutableStateOf(initial.crit?.toString().orEmpty()) }
    var targets by remember { mutableStateOf(initial.targets.toSet()) }
    var confirm by remember { mutableStateOf(initial.confirm) }
    var refresh by remember { mutableStateOf(initial.refreshSec.toString()) }
    var test by remember { mutableStateOf<String?>(null) }
    var newSource by remember { mutableStateOf(false) }
    var apiBlock by remember { mutableStateOf(initial) }
    var display by remember { mutableStateOf(initial.display.ifEmpty { "table" }) }
    var alertOn by remember { mutableStateOf(initial.alert) }
    var valueCol by remember { mutableStateOf(initial.valueColumn) }
    val prom = type == Block.TABLE || type == Block.CHART || type == Block.STAT
    val api = type == Block.API_TABLE || type == Block.API_STAT || type == Block.API_CHART
    val graf = type == Block.GRAFANA
    val wantKind = when { api -> DataSource.KIND_HTTP; graf -> DataSource.KIND_GRAFANA; else -> DataSource.KIND_PROMETHEUS }
    val fitting = sources.filter { it.kind == wantKind }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        androidx.compose.material3.Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onDismiss) { Text("Отмена") }
                    Text(if (initial.type.isEmpty()) "Новый блок" else "Блок", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(enabled = type.isNotEmpty() && (if (api || graf) sourceId != null else query.isNotBlank()), onClick = {
                        if (graf) onSave(
                            initial.copy(
                                title = title.trim(), sourceId = sourceId, range = range, unit = unit, decimals = decimals.toIntOrNull() ?: 2,
                                warn = warn.replace(',', '.').toDoubleOrNull(), crit = crit.replace(',', '.').toDoubleOrNull(),
                                refreshSec = refresh.toIntOrNull() ?: 30, display = display, valueColumn = valueCol.trim(), alert = alertOn,
                            )
                        ).also { if (alertOn) enableBackground(ctx) } else if (api) onSave(
                            apiBlock.copy(
                                type = type, title = title.trim(), sourceId = sourceId, range = range, unit = unit,
                                decimals = decimals.toIntOrNull() ?: 2, warn = warn.replace(',', '.').toDoubleOrNull(),
                                crit = crit.replace(',', '.').toDoubleOrNull(), refreshSec = refresh.toIntOrNull() ?: 30, alert = alertOn,
                            )
                        ).also { if (alertOn) enableBackground(ctx) } else onSave(
                            initial.copy(
                                type = type, title = title.trim(), sourceId = if (prom) sourceId else null, query = query.trim(), legend = legend.trim(),
                                range = range, unit = unit, decimals = decimals.toIntOrNull() ?: 2,
                                warn = warn.replace(',', '.').toDoubleOrNull(), crit = crit.replace(',', '.').toDoubleOrNull(),
                                targets = targets.toList(), confirm = confirm, refreshSec = refresh.toIntOrNull() ?: 30,
                                alert = alertOn && prom,
                            )
                        ).also { if (alertOn && prom) enableBackground(ctx) }
                    }) { Text("Сохранить") }
                }
                HorizontalDivider()
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).navigationBarsPadding(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (type.isEmpty()) {
                        Text("Что добавить?", style = MaterialTheme.typography.titleSmall)
                        BlockTypes.forEach { (t, label) ->
                            OutlinedButton(onClick = { type = t }, modifier = Modifier.fillMaxWidth()) { Text(label) }
                        }
                        return@Column
                    }
                    Text(typeLabel(type), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                    OutlinedTextField(title, { title = it }, label = { Text("Заголовок") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    if (prom || api || graf) {
                        Text(if (api) "Источник: HTTP API" else if (graf) "Источник: Grafana" else "Источник данных", style = MaterialTheme.typography.labelLarge)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            fitting.forEach { s -> FilterChip(selected = sourceId == s.id, onClick = { sourceId = s.id }, label = { Text(s.name) }) }
                            FilterChip(selected = false, onClick = { newSource = true }, label = { Text("+ Новый") })
                        }
                        if (sourceId != null && fitting.none { it.id == sourceId }) LaunchedEffect(type) { sourceId = fitting.firstOrNull()?.id }
                    }
                    if (graf) {
                        Text("Панель №${initial.panelId} дашборда ${initial.dashUid}. Запрос, единицы и пороги берутся из Grafana; ниже можно их переопределить.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("Вид", style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("table" to "Таблица", "chart" to "График", "stat" to "Плитка").forEach { (v, l) ->
                                FilterChip(selected = display == v, onClick = { display = v }, label = { Text(l) })
                            }
                        }
                        Text("Период по умолчанию", style = MaterialTheme.typography.labelLarge)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("15m", "1h", "6h", "24h", "7d", "30d").forEach { r -> FilterChip(selected = range == r, onClick = { range = r }, label = { Text(r) }) }
                        }
                        Text("Единицы", style = MaterialTheme.typography.labelLarge)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("" to "как в Grafana", "short" to "1.2K", "%" to "%", "bytes" to "байты", "s" to "секунды", "ms" to "мс").forEach { (u, l) ->
                                FilterChip(selected = unit == u, onClick = { unit = u }, label = { Text(l) })
                            }
                        }
                        if (display == "table") OutlinedTextField(valueCol, { valueCol = it }, label = { Text("Подсветить колонку по порогам") },
                            placeholder = { Text("Success %") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(decimals, { decimals = it.filter(Char::isDigit).take(1) }, label = { Text("Знаков") }, singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
                            OutlinedTextField(warn, { warn = it }, label = { Text("Жёлтый от") }, placeholder = { Text("из Grafana") }, singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                            OutlinedTextField(crit, { crit = it }, label = { Text("Красный от") }, placeholder = { Text("из Grafana") }, singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                        }
                    }
                    if (api) {
                        ApiEditorFields(apiBlock, onChange = { apiBlock = it }, type = type)
                        Text("Период для \${__from} / \${__to}", style = MaterialTheme.typography.labelLarge)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("15m", "1h", "6h", "24h", "7d", "30d").forEach { r -> FilterChip(selected = range == r, onClick = { range = r }, label = { Text(r) }) }
                        }
                        if (type != Block.API_TABLE) {
                            Text("Единицы", style = MaterialTheme.typography.labelLarge)
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf("" to "число", "short" to "1.2K", "%" to "%", "bytes" to "байты", "s" to "секунды", "ms" to "мс").forEach { (u, l) ->
                                    FilterChip(selected = unit == u, onClick = { unit = u }, label = { Text(l) })
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(decimals, { decimals = it.filter(Char::isDigit).take(1) }, label = { Text("Знаков") }, singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
                            OutlinedTextField(warn, { warn = it }, label = { Text("Жёлтый от") }, singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                            OutlinedTextField(crit, { crit = it }, label = { Text("Красный от") }, singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                        }
                        if (type == Block.API_TABLE) Text("Пороги цвета применяются к колонке из поля «Подсветить колонку».", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (prom) {
                        OutlinedTextField(
                            query, { query = it },
                            label = { Text("PromQL") },
                            placeholder = { Text("sum by (pod) (rate(container_cpu_usage_seconds_total[5m]))") },
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp),
                        )
                        Text(
                            "Запрос можно скопировать из панели Grafana («Edit» → запрос). \$__rate_interval, \$__interval и \$__range подставятся сами, свои переменные (\$namespace…) замените значениями.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(legend, { legend = it }, label = { Text("Подпись ряда (как в Grafana)") }, placeholder = { Text("{{pod}}") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        if (type == Block.CHART) {
                            Text("Период по умолчанию", style = MaterialTheme.typography.labelLarge)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf("15m", "1h", "6h", "24h", "7d").forEach { r -> FilterChip(selected = range == r, onClick = { range = r }, label = { Text(r) }) }
                            }
                        }
                        Text("Единицы", style = MaterialTheme.typography.labelLarge)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("" to "число", "short" to "1.2K", "%" to "%", "bytes" to "байты", "s" to "секунды", "ms" to "мс", "req/s" to "req/s").forEach { (u, l) ->
                                FilterChip(selected = unit == u, onClick = { unit = u }, label = { Text(l) })
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(decimals, { decimals = it.filter(Char::isDigit).take(1) }, label = { Text("Знаков") }, singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
                            OutlinedTextField(warn, { warn = it }, label = { Text("Жёлтый от") }, singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                            OutlinedTextField(crit, { crit = it }, label = { Text("Красный от") }, singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                        }
                        Text("Если «меньше — хуже» (например, свободное место), укажите жёлтый порог больше красного.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else if (!api && !graf) {
                        OutlinedTextField(
                            query, { query = it },
                            label = { Text(if (type == Block.BUTTON) "Команда или скрипт" else "Команда") },
                            placeholder = { Text(if (type == Block.BUTTON) "uptime" else "df -h") },
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp),
                        )
                        if (type == Block.COMMAND) Text(
                            "Вывод разбирается в таблицу: JSON-массив объектов, CSV или колонки через пробелы с заголовком в первой строке (df, docker ps, kubectl get…).",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(if (type == Block.BUTTON) "На каких серверах" else "Сервер", style = MaterialTheme.typography.labelLarge)
                        if (type == Block.BUTTON) Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = "*" in targets, onCheckedChange = { targets = if (it) setOf("*") else emptySet() })
                            Text("Все серверы (и новые тоже)")
                        }
                        if ("*" !in targets) servers.forEach { s ->
                            Row(Modifier.fillMaxWidth().clickable {
                                targets = if (type == Block.COMMAND) setOf(s.id) else if (s.id in targets) targets - s.id else targets + s.id
                            }, verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = s.id in targets, onCheckedChange = null)
                                Text(s.name + if (s.usesVpn) " · ${s.vpnLabel}" else "")
                            }
                        }
                        if (type == Block.BUTTON) Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(checked = confirm, onCheckedChange = { confirm = it })
                            Spacer(Modifier.width(8.dp))
                            Text("Спрашивать подтверждение (и отпечаток)")
                        }
                    }
                    val alertable = type in setOf(Block.STAT, Block.TABLE, Block.API_STAT, Block.API_TABLE) || (graf && display != "chart")
                    if (alertable) Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = alertOn, onCheckedChange = { alertOn = it })
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text("Уведомлять при выходе за порог")
                            Text(if (warn.isBlank() && crit.isBlank() && !graf) "Сначала задайте жёлтый или красный порог" else "Проверяется в фоне вместе с серверами" +
                                if (type == Block.API_TABLE || (graf && display == "table")) " (по колонке подсветки)" else "",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (type != Block.BUTTON) OutlinedTextField(
                        refresh, { refresh = it.filter(Char::isDigit).take(4) },
                        label = { Text("Обновлять раз в, секунд (0 — вручную)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (type != Block.BUTTON) OutlinedButton(enabled = if (api || graf) sourceId != null else query.isNotBlank(), onClick = {
                        test = "Проверяю…"
                        scope.launch {
                            test = try {
                                if (graf) {
                                    val src = store.source(sourceId) ?: throw dev.rackly.pult.SourceException("Выберите источник")
                                    val d = dev.rackly.pult.GrafanaData.query(ctx, src, initial, range)
                                    "Кадров: ${d.frames.size}" + d.frames.take(4).joinToString("") { (ref, f) -> "\n$ref: строк ${f.rows.size}, колонки: " + f.cols.take(8).joinToString { it.name } } +
                                        "\nЕдиницы: ${d.unit.ifEmpty { "—" }}, пороги: ${d.warn ?: "—"} / ${d.crit ?: "—"}"
                                } else if (api) {
                                    val src = store.source(sourceId) ?: throw dev.rackly.pult.SourceException("Выберите источник")
                                    val probe = apiBlock.copy(range = range)
                                    val r = dev.rackly.pult.ApiData.request(ctx, src, probe)
                                    val f = runCatching { dev.rackly.pult.ApiData.parse(r.body, probe) }
                                    (r.note?.let { "⚠ $it\n\n" } ?: "") + if (r.code >= 400) "Ошибка: API ответил HTTP ${r.code}\n\nОтвет: " + r.body.take(400) else "HTTP ${r.code} · " + f.fold(
                                        { fr -> "колонок ${fr.cols.size}, строк ${fr.rows.size}: " + fr.cols.take(8).joinToString { "${it.name} (${it.type})" } },
                                        { e -> "не разобрать: ${e.message}" },
                                    ) + "\n\nОтвет: " + r.body.take(400)
                                } else if (prom) {
                                    val src = store.source(sourceId) ?: throw dev.rackly.pult.SourceException("Выберите источник")
                                    val r = PultData.instant(ctx, src, query)
                                    if (r.scalar != null) "Число: ${r.scalar}" else "Рядов: ${r.series.size}" +
                                        (r.series.firstOrNull()?.let { "; первый: ${PultData.legend(legend, it)} = ${PultData.format(it.last, unit, decimals.toIntOrNull() ?: 2)}" } ?: "")
                                } else {
                                    val s = servers.firstOrNull { it.id in targets } ?: throw dev.rackly.pult.SourceException("Выберите сервер")
                                    val (cols, rows) = PultData.parseTable(Connector.exec(ctx, s, query, 60).output)
                                    "Колонок: ${cols.size}, строк: ${rows.size}" + if (cols.isNotEmpty()) " (${cols.take(5).joinToString()})" else ""
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                "Ошибка: " + describeError(e)
                            }
                        }
                    }) { Text("Проверить") }
                    test?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (it.startsWith("Ошибка")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface) }
                }
            }
        }
    }
    if (newSource) SourceEditor(
        if (api) DataSource(name = "API", kind = DataSource.KIND_HTTP, port = 80) else DataSource(name = "Prometheus"),
        store, servers, onDismiss = { newSource = false },
    ) { s ->
        newSource = false
        store.upsert(s)
        sourceId = s.id
    }
}

// =====================================================================
// Источники данных
// =====================================================================

@Composable
private fun SourcesDialog(store: PultStore, servers: List<Server>, onDismiss: () -> Unit) {
    val sources by store.sources.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<DataSource?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Источники данных") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (sources.isEmpty()) Text("Пока нет. Добавьте Prometheus — из кластера Kubernetes или с сервера.", style = MaterialTheme.typography.bodySmall)
                sources.forEach { s ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { editing = s }) {
                        Column(Modifier.weight(1f)) {
                            Text(s.name)
                            Text(describeSource(s, servers), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = { store.deleteSource(s.id) }) { Icon(Icons.Filled.Delete, contentDescription = "Удалить") }
                    }
                }
                OutlinedButton(onClick = { editing = DataSource(name = "Prometheus") }, modifier = Modifier.fillMaxWidth()) { Text("+ Добавить источник") }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } },
    )
    editing?.let { s -> SourceEditor(s, store, servers, onDismiss = { editing = null }) { store.upsert(it); editing = null } }
}

@Composable
private fun describeSource(s: DataSource, servers: List<Server>): String {
    val app = LocalContext.current.applicationContext as App
    return when (s.via) {
        DataSource.VIA_DEMO -> if (s.kind == DataSource.KIND_HTTP) "демо-ответы" else "демо-метрики"
        DataSource.VIA_K8S -> "☸ ${app.clusters.get(s.clusterId ?: "")?.name ?: "?"} · ${s.namespace}/${s.service}:${s.port}"
        DataSource.VIA_URL -> s.baseUrl
        else -> "${servers.firstOrNull { it.id == s.serverId }?.name ?: "?"} · ${s.host}:${s.port}${s.path}"
    } + when (s.kind) { DataSource.KIND_GRAFANA -> " · Grafana API"; DataSource.KIND_HTTP -> " · HTTP API"; else -> " · Prometheus" }
}

@Composable
private fun SourceEditor(initial: DataSource, store: PultStore, servers: List<Server>, onDismiss: () -> Unit, onSave: (DataSource) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val app = ctx.applicationContext as App
    val clusters by app.clusters.all.collectAsStateWithLifecycle()
    var s by remember { mutableStateOf(initial.copy(clusterId = initial.clusterId ?: clusters.firstOrNull()?.id, serverId = initial.serverId ?: servers.firstOrNull()?.id)) }
    var port by remember { mutableStateOf(s.port.toString()) }
    var found by remember { mutableStateOf<List<Triple<String, String, Int>>?>(null) }
    var status by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Источник данных") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(s.name, { s = s.copy(name = it) }, label = { Text("Название") }, singleLine = true)
                Text("Тип", style = MaterialTheme.typography.labelLarge)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = s.kind == DataSource.KIND_PROMETHEUS, onClick = { s = s.copy(kind = DataSource.KIND_PROMETHEUS); port = "9090" }, label = { Text("Prometheus") })
                    FilterChip(selected = s.kind == DataSource.KIND_HTTP, onClick = { s = s.copy(kind = DataSource.KIND_HTTP) }, label = { Text("HTTP API") })
                    FilterChip(selected = s.kind == DataSource.KIND_GRAFANA, onClick = { s = s.copy(kind = DataSource.KIND_GRAFANA); port = "80" }, label = { Text("Grafana") })
                }
                if (s.kind == DataSource.KIND_GRAFANA && !s.isDemo) Text(
                    "Панели Grafana как есть: дашборды и запросы панелей (Prometheus, Infinity, Loki…) выполняет сама Grafana. " +
                        "Нужен токен сервисного аккаунта: Administration → Users and access → Service accounts → Add → роль Viewer → Add token.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if ((s.kind == DataSource.KIND_HTTP || s.kind == DataSource.KIND_GRAFANA) && !s.isDemo) {
                    if (s.kind == DataSource.KIND_HTTP) Text(
                        "Любой API с JSON, CSV или XML — как плагин Infinity. Вставьте адрес (например «Base URL» источника Infinity в Grafana): " +
                            "адрес сервиса в кластере (…svc.cluster.local) приложение распознает само.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    var pasted by remember { mutableStateOf(s.baseUrl) }
                    OutlinedTextField(
                        pasted,
                        { v ->
                            pasted = v
                            val svc = dev.rackly.pult.ApiData.parseServiceUrl(v)
                            if (svc != null) {
                                s = s.copy(via = DataSource.VIA_K8S, namespace = svc.namespace, service = svc.service, https = svc.https, path = svc.path, baseUrl = v.trim())
                                port = svc.port.toString()
                            } else if (v.startsWith("http")) s = s.copy(via = DataSource.VIA_URL, baseUrl = v.trim())
                        },
                        label = { Text(if (s.kind == DataSource.KIND_GRAFANA) "Адрес Grafana" else "Адрес API") },
                        placeholder = { Text(if (s.kind == DataSource.KIND_GRAFANA) "http://grafana.monitoring.svc.cluster.local или https://grafana.example.com" else "http://tester-api.tester.svc.cluster.local:8000") },
                        singleLine = true,
                    )
                }
                if (!s.isDemo) {
                    Text("Где находится", style = MaterialTheme.typography.labelLarge)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = s.via == DataSource.VIA_K8S, onClick = { s = s.copy(via = DataSource.VIA_K8S); if (s.kind == DataSource.KIND_PROMETHEUS) port = "9090" }, label = { Text("☸ Сервис в кластере") })
                        FilterChip(selected = s.via == DataSource.VIA_SERVER, onClick = { s = s.copy(via = DataSource.VIA_SERVER) }, label = { Text("Сервер (SSH)") })
                        if (s.kind != DataSource.KIND_PROMETHEUS) FilterChip(selected = s.via == DataSource.VIA_URL, onClick = { s = s.copy(via = DataSource.VIA_URL) }, label = { Text("URL") })
                    }
                }
                when (s.via) {
                    DataSource.VIA_K8S -> {
                        if (clusters.isEmpty()) Text("Сначала добавьте кластер на вкладке Kubernetes.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            clusters.forEach { c -> FilterChip(selected = s.clusterId == c.id, onClick = { s = s.copy(clusterId = c.id); found = null }, label = { Text(c.name) }) }
                        }
                        if (s.kind != DataSource.KIND_HTTP) OutlinedButton(enabled = s.clusterId != null, onClick = {
                            val graf = s.kind == DataSource.KIND_GRAFANA
                            val kw = if (graf) "grafana" else "prometheus"
                            status = "Ищу $kw в кластере…"
                            scope.launch {
                                try {
                                    found = PultData.discover(ctx, s.clusterId!!, kw, if (graf) 80 else 9090)
                                    status = if (found!!.isEmpty()) "Не нашёл сервисов с «$kw» в имени — впишите вручную" else null
                                    found!!.firstOrNull()?.let { (ns, name, p) -> s = s.copy(namespace = ns, service = name); port = p.toString() }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    status = "Ошибка: " + describeError(e)
                                }
                            }
                        }) { Text(if (s.kind == DataSource.KIND_GRAFANA) "Найти Grafana" else "Найти Prometheus") }
                        found?.takeIf { it.size > 1 }?.forEach { (ns, name, p) ->
                            Text(
                                "${if (s.service == name && s.namespace == ns) "● " else "○ "}$ns/$name:$p",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = Mono,
                                modifier = Modifier.fillMaxWidth().clickable { s = s.copy(namespace = ns, service = name); port = p.toString() }.padding(vertical = 4.dp),
                            )
                        }
                        OutlinedTextField(s.namespace, { s = s.copy(namespace = it.trim()) }, label = { Text("Namespace") }, singleLine = true)
                        OutlinedTextField(s.service, { s = s.copy(service = it.trim()) }, label = { Text("Сервис") }, placeholder = { Text(if (s.kind == DataSource.KIND_HTTP) "tester-api" else "kube-prometheus-stack-prometheus") }, singleLine = true)
                        if (s.kind == DataSource.KIND_HTTP) OutlinedTextField(s.path, { s = s.copy(path = it.trim()) }, label = { Text("Общий путь (необязательно)") }, placeholder = { Text("/v1") }, singleLine = true)
                    }
                    DataSource.VIA_URL -> OutlinedTextField(s.baseUrl, { s = s.copy(baseUrl = it.trim()) }, label = { Text("Базовый URL") }, placeholder = { Text("https://api.example.com") }, singleLine = true)
                    DataSource.VIA_SERVER -> {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            servers.filterNot { it.isDemo }.forEach { sv -> FilterChip(selected = s.serverId == sv.id, onClick = { s = s.copy(serverId = sv.id) }, label = { Text(sv.name) }) }
                        }
                        OutlinedTextField(s.host, { s = s.copy(host = it.trim()) }, label = { Text("Адрес на сервере") }, singleLine = true)
                        OutlinedTextField(s.path, { s = s.copy(path = it.trim()) }, label = { Text("Путь (если Prometheus не в корне)") }, placeholder = { Text("/prometheus") }, singleLine = true)
                    }
                }
                if (s.kind == DataSource.KIND_GRAFANA && !s.isDemo) OutlinedTextField(
                    s.token, { s = s.copy(token = it.trim()) },
                    label = { Text("Токен сервисного аккаунта") },
                    placeholder = { Text("glsa_… (или логин:пароль)") },
                    supportingText = { Text("Хранится в зашифрованном виде.") },
                    singleLine = true,
                )
                if (s.kind == DataSource.KIND_HTTP && !s.isDemo) OutlinedTextField(
                    s.headers, { s = s.copy(headers = it) },
                    label = { Text("Общие заголовки (необязательно)") },
                    placeholder = { Text("Authorization: Bearer …\nX-Api-Key: …") },
                    supportingText = { Text("По одному в строке «Имя: значение». Хранятся в зашифрованном виде.") },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                    minLines = 2,
                )
                if (!s.isDemo && s.via != DataSource.VIA_URL) {
                    OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Порт") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = s.https, onCheckedChange = { s = s.copy(https = it) })
                        Spacer(Modifier.width(8.dp))
                        Text("HTTPS")
                    }
                }
                if (!s.isDemo && s.kind != DataSource.KIND_HTTP) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = s.alerts, onCheckedChange = { s = s.copy(alerts = it) })
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text("Уведомлять об алертах")
                            Text(if (s.kind == DataSource.KIND_GRAFANA) "Сработавшие правила Grafana Alerting" else "Сработавшие правила Prometheus (warning и critical)",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                OutlinedButton(onClick = {
                    status = "Проверяю…"
                    scope.launch {
                        status = try {
                            if (s.kind == DataSource.KIND_GRAFANA) {
                                dev.rackly.pult.GrafanaData.test(ctx, s.copy(port = port.toIntOrNull() ?: 80))
                            } else if (s.kind == DataSource.KIND_HTTP) {
                                val r = dev.rackly.pult.ApiData.request(ctx, s.copy(port = port.toIntOrNull() ?: 80), Block(type = Block.API_TABLE, path = "/"))
                                "Сервер ответил HTTP ${r.code}: ${r.body.take(160)}"
                            } else {
                                val r = PultData.instant(ctx, s.copy(port = port.toIntOrNull() ?: 9090), "up")
                                "Работает: целей сбора ${r.series.size}, из них живых ${r.series.count { it.last == 1.0 }}"
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            "Ошибка: " + describeError(e)
                        }
                    }
                }) { Text("Проверить") }
                status?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (it.startsWith("Ошибка")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface) }
            }
        },
        confirmButton = {
            TextButton(enabled = s.name.isNotBlank() && (s.isDemo || (s.via == DataSource.VIA_K8S && s.clusterId != null && s.service.isNotBlank()) ||
                (s.via == DataSource.VIA_SERVER && s.serverId != null) || (s.via == DataSource.VIA_URL && s.baseUrl.startsWith("http"))), onClick = {
                if (s.alerts) enableBackground(ctx)
                onSave(s.copy(port = port.toIntOrNull() ?: if (s.kind == DataSource.KIND_PROMETHEUS) 9090 else 80))
            }) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}


/** Алерты проверяет фоновая проверка — включаем её, если была выключена. */
internal fun enableBackground(ctx: android.content.Context) {
    if (!dev.rackly.data.Settings.monitor.value) {
        dev.rackly.data.Settings.setMonitor(true)
        dev.rackly.monitor.Monitor.schedule(ctx)
    }
}
