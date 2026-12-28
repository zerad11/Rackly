package dev.rackly.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import dev.rackly.ui.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.rackly.data.Server
import dev.rackly.monitor.Monitor
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerListScreen(
    servers: List<Server>,
    onOpen: (Server) -> Unit,
    onEdit: (Server) -> Unit,
    onAdd: () -> Unit,
    onAddDemo: () -> Unit,
    onShortcuts: () -> Unit,
    onSettings: () -> Unit,
    onClusters: () -> Unit,
    vpnActive: Boolean,
    onVpnOff: () -> Unit,
    onTool: (String) -> Unit = {},
) {
    var menu by remember { mutableStateOf(false) }
    val health by Monitor.health.collectAsStateWithLifecycle()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Rackly") },
                actions = {
                    if (vpnActive) {
                        TextButton(onClick = onVpnOff) { Text("Отключить VPN") }
                    }
                    IconButton(onClick = onShortcuts) { Icon(Icons.Filled.Star, contentDescription = "Шорткаты") }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Ещё") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Обновления пакетов") }, onClick = { menu = false; onTool("updates") })
                            DropdownMenuItem(text = { Text("Логи по серверам") }, onClick = { menu = false; onTool("logs") })
                            DropdownMenuItem(text = { Text("Сертификаты") }, onClick = { menu = false; onTool("certs") })
                            DropdownMenuItem(text = { Text("Хостинг и облака") }, onClick = { menu = false; onTool("cloud") })
                            DropdownMenuItem(text = { Text("Настройки") }, onClick = { menu = false; onSettings() })
                            DropdownMenuItem(text = { Text("Добавить демо-сервер") }, onClick = { menu = false; onAddDemo() })
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onAdd,
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text("Добавить") },
            )
        },
    ) { pad ->
        if (servers.isEmpty()) {
            Column(
                Modifier.fillMaxSize().padding(pad).padding(32.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    "Добавьте первый сервер: адрес, пользователь и приватный SSH-ключ.",
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(onClick = onAddDemo) { Text("Попробовать на демо-сервере") }
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(
                    start = 16.dp, end = 16.dp,
                    top = pad.calculateTopPadding() + 8.dp,
                    bottom = pad.calculateBottomPadding() + 88.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(servers, key = { it.id }) { s ->
                    ElevatedCard(onClick = { onOpen(s) }, modifier = Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(s.name, style = MaterialTheme.typography.titleMedium)
                                Text(
                                    s.address,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = Mono,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                health[s.id]?.let { h ->
                                    val mins = ((System.currentTimeMillis() - h.checkedAt) / 60_000).coerceAtLeast(0)
                                    Text(
                                        when {
                                            !h.online -> "● недоступен · ${mins} мин назад"
                                            h.problems.isNotEmpty() -> "● ${h.problems.values.first()}" + if (h.problems.size > 1) " и ещё ${h.problems.size - 1}" else ""
                                            else -> "● CPU ${h.cpu}% · RAM ${h.mem}% · диск ${h.disk}% · ${mins} мин назад"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = when {
                                            !h.online -> MaterialTheme.colorScheme.error
                                            h.problems.isNotEmpty() -> Warn
                                            else -> Good
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            IconButton(onClick = { onEdit(s) }) {
                                Icon(Icons.Filled.Edit, contentDescription = "Изменить")
                            }
                        }
                    }
                }
            }
        }
    }
}
