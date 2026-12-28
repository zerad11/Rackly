package dev.rackly.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import dev.rackly.ui.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.rackly.monitor.Alerts
import dev.rackly.ssh.describeError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Настройки → Алерты: что включено и что горит сейчас. */
@Composable
fun AlertsCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Pair<List<Alerts.Item>, List<String>>?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    ElevatedCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Алерты", style = MaterialTheme.typography.titleMedium)
            Text(
                "Уведомления о сработавших правилах Prometheus и Grafana (включаются в источнике Пульта) " +
                    "и о блоках Пульта за порогами (переключатель в блоке). Проверяются вместе с фоновой проверкой серверов.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(enabled = !busy, onClick = {
                busy = true
                err = null
                scope.launch {
                    try { result = Alerts.collect(ctx) } catch (e: CancellationException) { throw e } catch (e: Exception) { err = describeError(e) }
                    busy = false
                }
            }) { Text(if (busy) "Проверяю…" else "Что горит сейчас") }
            if (!Alerts.configured(ctx)) Text("Пока ничего не включено.", style = MaterialTheme.typography.bodySmall)
            err?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            result?.let { (items, errors) ->
                if (items.isEmpty() && errors.isEmpty()) Text("Всё спокойно — ни одного алерта.", color = MaterialTheme.colorScheme.primary)
                items.take(30).forEach { a ->
                    Column {
                        Text((if (a.critical) "🔥 " else "⚠ ") + a.title, style = MaterialTheme.typography.bodyMedium)
                        Text(a.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                errors.forEach { Text("Не удалось опросить: $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}
