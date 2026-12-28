package dev.rackly.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import dev.rackly.ui.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.rackly.data.Backup
import dev.rackly.ssh.describeError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Настройки → Резервная копия: сохранить всё в файл под паролем и восстановить на другом телефоне. */
@Composable
fun BackupCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var dialog by remember { mutableStateOf<String?>(null) } // "save" | "open"
    var pass by remember { mutableStateOf("") }
    var pass2 by remember { mutableStateOf("") }
    var secrets by remember { mutableStateOf(true) }
    var note by remember { mutableStateOf<String?>(null) }
    var pendingUri by remember { mutableStateOf<Uri?>(null) }
    var loaded by remember { mutableStateOf<JSONObject?>(null) }
    var busy by remember { mutableStateOf(false) }

    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            note = try {
                val bytes = withContext(Dispatchers.Default) { Backup.encrypt(Backup.export(ctx, secrets), pass) }
                withContext(Dispatchers.IO) { ctx.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) } }
                "Копия сохранена" + if (secrets) ". В ней ключи и пароли — храните файл и пароль отдельно." else " без ключей и паролей."
            } catch (e: Exception) { "Не удалось сохранить: " + describeError(e) }
            pass = ""; pass2 = ""; busy = false
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { pendingUri = uri; pass = ""; dialog = "open" }
    }

    ElevatedCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Резервная копия", style = MaterialTheme.typography.titleMedium)
            Text("Все серверы, кластеры, шорткаты, сценарии, пульты и настройки одним файлом под паролем — для переезда на новый телефон или чтобы поделиться набором серверов.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = !busy, onClick = { pass = ""; pass2 = ""; dialog = "save" }) { Text("Сохранить копию") }
                OutlinedButton(enabled = !busy, onClick = { open.launch(arrayOf("*/*")) }) { Text("Восстановить") }
            }
            note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }

    when (dialog) {
        "save" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Пароль для копии") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(pass, { pass = it }, label = { Text("Пароль") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
                    OutlinedTextField(pass2, { pass2 = it }, label = { Text("Ещё раз") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                        isError = pass2.isNotEmpty() && pass2 != pass)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = secrets, onCheckedChange = { secrets = it })
                        Spacer(Modifier.width(8.dp))
                        Text(if (secrets) "С ключами и паролями (для себя)" else "Без ключей, паролей и VPN (чтобы поделиться)")
                    }
                    Text("Без пароля копию не открыть — его нельзя восстановить.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                TextButton(enabled = pass.length >= 6 && pass == pass2, onClick = {
                    dialog = null
                    create.launch("rackly-" + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()) + ".rackly")
                }) { Text("Сохранить") }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Отмена") } },
        )
        "open" -> {
            val l = loaded
            AlertDialog(
                onDismissRequest = { dialog = null; loaded = null },
                title = { Text(if (l == null) "Открыть копию" else "Восстановить?") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (l == null) {
                            OutlinedTextField(pass, { pass = it }, label = { Text("Пароль копии") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
                        } else {
                            val s = Backup.summary(l)
                            Text("Копия от ${SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(s.created))}" + if (!s.secrets) " (без ключей и паролей)" else "")
                            Text("Серверов: ${s.servers}, кластеров: ${s.clusters}, шорткатов: ${s.shortcuts}, сценариев: ${s.scenarios}, пультов: ${s.boards}")
                            Text("«Добавить» — к текущим (совпадающие обновятся). «Заменить всё» — удалит то, чего нет в копии.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        note?.takeIf { l == null && dialog == "open" && it.startsWith("Ошибка") }?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    }
                },
                confirmButton = {
                    if (l == null) TextButton(enabled = pass.isNotEmpty(), onClick = {
                        val uri = pendingUri ?: return@TextButton
                        scope.launch {
                            try {
                                val bytes = withContext(Dispatchers.IO) { ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() } }
                                loaded = withContext(Dispatchers.Default) { Backup.decrypt(bytes, pass) }
                                note = null
                            } catch (e: Exception) { note = "Ошибка: " + describeError(e) }
                        }
                    }) { Text("Открыть") }
                    else Row {
                        TextButton(onClick = { Backup.restore(ctx, l, replace = true); dialog = null; loaded = null; note = "Восстановлено из копии (заменено всё)" }) { Text("Заменить всё") }
                        TextButton(onClick = { Backup.restore(ctx, l, replace = false); dialog = null; loaded = null; note = "Восстановлено из копии" }) { Text("Добавить") }
                    }
                },
                dismissButton = { TextButton(onClick = { dialog = null; loaded = null }) { Text("Отмена") } },
            )
        }
    }
}
