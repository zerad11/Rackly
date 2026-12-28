package dev.rackly.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import dev.rackly.ui.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rackly.App
import dev.rackly.data.Settings
import dev.rackly.ssh.ConnLog
import dev.rackly.monitor.Monitor
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Экран блокировки: показывается, пока не подтверждён отпечаток/PIN. */
@Composable
fun LockScreen(onUnlock: () -> Unit) {
    androidx.compose.runtime.LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(300)
        onUnlock()
    }
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Filled.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(16.dp))
        Text("Rackly заблокирован", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text("В приложении ключи от ваших серверов.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(24.dp))
        Button(onClick = onUnlock) { Text("Разблокировать") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val lock by Settings.lock.collectAsStateWithLifecycle()
    val monitor by Settings.monitor.collectAsStateWithLifecycle()
    val interval by Settings.interval.collectAsStateWithLifecycle()
    val disk by Settings.diskLimit.collectAsStateWithLifecycle()
    val ram by Settings.ramLimit.collectAsStateWithLifecycle()
    val muted by Settings.muted.collectAsStateWithLifecycle()
    val peerAlerts by Settings.peers.collectAsStateWithLifecycle()
    val servers by (ctx.applicationContext as App).store.servers.collectAsStateWithLifecycle()
    var note by remember { mutableStateOf<String?>(null) }
    var showLog by remember { mutableStateOf(false) }
    val canLock = remember { Auth.available(ctx) }

    fun enableMonitor() {
        Settings.setMonitor(true)
        Monitor.schedule(ctx)
        note = "Проверка включена: раз в $interval мин. Первая — прямо сейчас."
        Monitor.runNow(ctx)
    }

    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) enableMonitor() else note = "Без разрешения на уведомления предупреждения не придут."
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Настройки") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад") } },
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ElevatedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Язык / Language", style = MaterialTheme.typography.titleMedium)
                    var lang by remember { mutableStateOf(L.mode(ctx)) }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("system" to "Как в системе", "ru" to "Русский", "en" to "English").forEach { (v, l) ->
                            FilterChip(selected = lang == v, onClick = {
                                if (lang != v) {
                                    lang = v
                                    L.setMode(ctx, v)
                                    ctx.findActivity()?.recreate()
                                }
                            }, label = { androidx.compose.material3.Text(if (v == "system") L.t(l) else l) })
                        }
                    }
                }
            }
            UpdateSettingsCard()
            AlertsCard()
            BackupCard()
            ElevatedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Безопасность", style = MaterialTheme.typography.titleMedium)
                    SwitchRow(
                        title = "Вход по отпечатку или PIN",
                        subtitle = if (canLock) "Спрашивать при запуске и после минуты в фоне. Шорткаты с подтверждением тоже потребуют отпечаток."
                        else "Сначала включите блокировку экрана в настройках телефона.",
                        checked = lock,
                        enabled = canLock,
                    ) { on ->
                        scope.launch {
                            val activity = ctx.findActivity() ?: return@launch
                            if (Auth.authenticate(activity, if (on) "Включить блокировку" else "Выключить блокировку")) Settings.setLock(on)
                        }
                    }
                    val lockAfter by Settings.lockAfter.collectAsStateWithLifecycle()
                    if (lock) {
                        Text("Снова спрашивать после фона", style = MaterialTheme.typography.labelLarge)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(0 to "сразу", 60 to "1 мин", 300 to "5 мин", 900 to "15 мин").forEach { (v, l) ->
                                FilterChip(selected = lockAfter == v, onClick = { Settings.setLockAfter(v) }, label = { Text(l) })
                            }
                        }
                    }
                    val secure by Settings.secure.collectAsStateWithLifecycle()
                    SwitchRow(
                        title = "Скрывать содержимое экрана",
                        subtitle = "Запрет скриншотов и записи экрана, в списке недавних приложений — пустое окно. Окно VNC «картинка в картинке» тоже будет скрыто.",
                        checked = secure,
                    ) { Settings.setSecure(it) }
                }
            }

            ElevatedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Фоновый мониторинг", style = MaterialTheme.typography.titleMedium)
                    SwitchRow(
                        title = "Проверять серверы и присылать уведомления",
                        subtitle = "Сервер недоступен, диск или память почти заполнены, упали сервисы systemd, пропал пир WireGuard. Уведомление приходит, когда проблема появилась и когда исчезла.",
                        checked = monitor,
                    ) { on ->
                        if (!on) {
                            Settings.setMonitor(false)
                            Monitor.cancel(ctx)
                            note = null
                        } else if (Build.VERSION.SDK_INT >= 33 &&
                            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        ) {
                            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            enableMonitor()
                        }
                    }
                    if (monitor) {
                        Text("Как часто", style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(15, 30, 60, 180).forEach { m ->
                                FilterChip(
                                    selected = interval == m,
                                    onClick = { Settings.setInterval(m); Monitor.schedule(ctx) },
                                    label = { Text(if (m < 60) "$m мин" else "${m / 60} ч") },
                                )
                            }
                        }
                        Text("Диск заполнен больше чем на $disk%", style = MaterialTheme.typography.labelLarge)
                        Slider(value = disk.toFloat(), onValueChange = { Settings.setDiskLimit(it.roundToInt()) }, valueRange = 60f..99f)
                        Text("Память занята больше чем на $ram%", style = MaterialTheme.typography.labelLarge)
                        Slider(value = ram.toFloat(), onValueChange = { Settings.setRamLimit(it.roundToInt()) }, valueRange = 60f..99f)

                        SwitchRow(
                            title = "Пиры WireGuard",
                            subtitle = "Предупреждать, если пир, который был на связи, пропал больше чем на 10 минут.",
                            checked = peerAlerts,
                        ) { Settings.setPeers(it) }

                        val real = servers.filter { !it.isDemo }
                        if (real.isNotEmpty()) {
                            HorizontalDivider()
                            Text("Какие серверы проверять", style = MaterialTheme.typography.labelLarge)
                            real.forEach { s ->
                                SwitchRow(title = s.name, subtitle = s.address, checked = s.id !in muted) { on ->
                                    Settings.setMuted(s.id, !on)
                                }
                            }
                        }
                        OutlinedButton(onClick = { Monitor.runNow(ctx); note = "Проверка запущена — результат придёт уведомлением, если есть проблемы." }) {
                            Text("Проверить сейчас")
                        }
                        Text(
                            "Если уведомления не приходят, разрешите Rackly работать в фоне: Настройки телефона → Приложения → Rackly → Батарея → «Без ограничений».",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
                }
            }

            ElevatedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Журнал подключений", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Когда и почему подключались и обрывались SSH и VPN. Если что-то отваливается — скопируйте и пришлите.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = { showLog = true }) { Text("Открыть журнал") }
                }
            }

            ElevatedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Виджет", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Долгое нажатие на рабочем столе → Виджеты → Rackly. Виджет показывает результаты фоновой проверки, поэтому включите мониторинг.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            val version = remember {
                runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"
            }
            Text("Rackly $version", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    if (showLog) {
        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
        val logVersion by ConnLog.version.collectAsStateWithLifecycle()
        val text = remember(logVersion) { ConnLog.text().ifEmpty { "Пока пусто" } }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showLog = false },
            title = { Text("Журнал подключений") },
            text = {
                androidx.compose.foundation.layout.Box(Modifier.androidx_heightLimit()) {
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Text(
                            text,
                            fontFamily = Mono,
                            fontSize = androidx.compose.ui.unit.TextUnit(10f, androidx.compose.ui.unit.TextUnitType.Sp),
                            modifier = Modifier.verticalScroll(rememberScrollState(Int.MAX_VALUE)),
                        )
                    }
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(text)) }) { Text("Копировать") }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { ConnLog.clear() }) { Text("Очистить") }
            },
        )
    }
}

private fun Modifier.androidx_heightLimit() = this.then(Modifier.height(420.dp))

@Composable
private fun SwitchRow(title: String, subtitle: String?, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}
