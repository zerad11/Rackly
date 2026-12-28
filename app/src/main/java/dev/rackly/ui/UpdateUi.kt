package dev.rackly.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import dev.rackly.ui.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rackly.update.Updater
import dev.rackly.update.Updater.State
import kotlinx.coroutines.launch

/** Диалоги обновления поверх всего приложения + тихая проверка при запуске. */
@Composable
fun UpdateHost() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val st by Updater.state.collectAsStateWithLifecycle()
    var waitingPermission by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { Updater.autoCheck(ctx) }

    fun installOrAsk(s: State.Ready) {
        if (Updater.canInstall(ctx)) Updater.install(ctx, s.file)
        else waitingPermission = true
    }
    // Вернулись из настроек «Установка неизвестных приложений» — продолжаем сами
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val s = Updater.state.value
        if (waitingPermission && s is State.Ready && Updater.canInstall(ctx)) {
            waitingPermission = false
            Updater.install(ctx, s.file)
        }
    }

    when (val s = st) {
        is State.Available -> AlertDialog(
            onDismissRequest = { Updater.dismiss() },
            title = { Text("Доступна версия ${s.r.version}") },
            text = {
                Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                    Text("Сейчас установлена ${Updater.currentVersion(ctx)}. Серверы и настройки сохранятся.")
                    if (s.r.notes.isNotBlank()) {
                        Spacer(Modifier.padding(4.dp))
                        Text(s.r.notes.take(1500), style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { scope.launch { Updater.download(ctx, s.r) } }) { Text("Обновить") } },
            dismissButton = {
                Row {
                    TextButton(onClick = { Updater.skip(ctx, s.r) }) { Text("Пропустить") }
                    TextButton(onClick = { Updater.dismiss() }) { Text("Позже") }
                }
            },
        )
        is State.Downloading -> AlertDialog(
            onDismissRequest = {},
            title = { Text("Скачиваю ${s.r.version}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth())
                    Text("${(s.progress * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {},
        )
        is State.Ready -> {
            LaunchedEffect(s.file) { installOrAsk(s) }
            AlertDialog(
                onDismissRequest = { Updater.dismiss() },
                title = { Text("Версия ${s.r.version} скачана") },
                text = {
                    Text(
                        if (waitingPermission) "Android спросит разрешение устанавливать приложения из Rackly — включите его и вернитесь назад, установка продолжится."
                        else "Подпись проверена: это Rackly с тем же ключом. Нажмите «Установить» в окне Android."
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        if (Updater.canInstall(ctx)) Updater.install(ctx, s.file)
                        else { waitingPermission = true; ctx.startActivity(Updater.permissionIntent(ctx)) }
                    }) { Text(if (Updater.canInstall(ctx)) "Установить" else "Разрешить") }
                },
                dismissButton = { TextButton(onClick = { Updater.dismiss() }) { Text("Позже") } },
            )
        }
        is State.Failed -> if (s.r != null) AlertDialog(
            onDismissRequest = { Updater.dismiss() },
            title = { Text("Не удалось обновить") },
            text = { Text(s.message) },
            confirmButton = { TextButton(onClick = { scope.launch { Updater.download(ctx, s.r) } }) { Text("Повторить") } },
            dismissButton = { TextButton(onClick = { Updater.dismiss() }) { Text("Закрыть") } },
        )
        else -> {}
    }
}

private fun autoEnabled(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("autoUpdate", true)

@Composable
fun UpdateSettingsCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val st by Updater.state.collectAsStateWithLifecycle()
    var auto by remember { mutableStateOf(autoEnabled(ctx)) }
    ElevatedCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Обновления", style = MaterialTheme.typography.titleMedium)
            Text("Установлена версия ${Updater.currentVersion(ctx)}", style = MaterialTheme.typography.bodyMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Проверять при запуске", Modifier.weight(1f))
                Switch(checked = auto, onCheckedChange = {
                    auto = it
                    ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("autoUpdate", it).apply()
                })
            }
            OutlinedButton(enabled = st !is State.Checking && st !is State.Downloading, onClick = { scope.launch { Updater.check(ctx) } }) {
                Text(if (st is State.Checking) "Проверяю…" else "Проверить обновления")
            }
            when (val s = st) {
                is State.UpToDate -> Text("У вас последняя версия.", color = MaterialTheme.colorScheme.primary)
                is State.Failed -> if (s.r == null) Text(s.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                else -> {}
            }
            Text("Новые версии берутся из релизов github.com/${Updater.REPO}. Перед установкой проверяется подпись: поставить можно только Rackly, подписанный тем же ключом.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
