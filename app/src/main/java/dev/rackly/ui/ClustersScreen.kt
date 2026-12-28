package dev.rackly.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import dev.rackly.ui.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rackly.data.Server
import dev.rackly.k8s.Cluster
import dev.rackly.k8s.DemoKube
import dev.rackly.k8s.ClusterStore
import dev.rackly.k8s.KubeConfig

/** Список кластеров Kubernetes (по своим kubeconfig — без привязки к серверу). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ClustersScreen(store: ClusterStore, servers: List<Server>, onOpen: (Cluster) -> Unit, onBack: (() -> Unit)?) {
    val clusters by store.all.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<Cluster?>(null) }
    var deleting by remember { mutableStateOf<Cluster?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Kubernetes") },
                navigationIcon = { if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад") } },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { editing = Cluster(name = "", kubeconfig = "") },
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text("Kubeconfig") },
            )
        },
    ) { pad ->
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding() + 8.dp, bottom = pad.calculateBottomPadding() + 88.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (clusters.isEmpty()) item {
                Text(
                    "Добавьте свой kubeconfig — тот же, с которым работает kubectl на компьютере (~/.kube/config). " +
                        "Если API кластера доступен только из сети сервера или через его WireGuard — выберите «через сервер».\n\n" +
                        "Получить файл со встроенными сертификатами: kubectl config view --raw --minify --flatten",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (clusters.none { DemoKube.isDemo(it) }) item {
                androidx.compose.material3.OutlinedButton(
                    onClick = {
                        val demo = Cluster(name = "Демо-кластер", kubeconfig = DemoKube.KUBECONFIG)
                        store.upsert(demo)
                        onOpen(demo)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Попробовать на демо-кластере") }
            }
            items(clusters, key = { it.id }) { c ->
                var menu by remember { mutableStateOf(false) }
                val info = remember(c) { runCatching { KubeConfig.parse(c.kubeconfig, c.context) }.getOrNull() }
                ElevatedCard(onClick = { onOpen(c) }, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("☸ " + c.name, style = MaterialTheme.typography.titleMedium)
                            Text(
                                (info?.server ?: "ошибка в kubeconfig") +
                                    (c.viaServerId?.let { id -> servers.firstOrNull { it.id == id }?.let { " · через ${it.name}" } } ?: "") +
                                    (if (c.usesVpn) " · через ${c.vpnLabel}" else ""),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = Mono,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Box {
                            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Действия") }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(text = { Text("Изменить") }, onClick = { menu = false; editing = c })
                                DropdownMenuItem(text = { Text("Удалить") }, onClick = { menu = false; deleting = c })
                            }
                        }
                    }
                }
            }
        }
    }

    editing?.let { c ->
        ClusterEditor(c, servers, onDismiss = { editing = null }) {
            store.upsert(it)
            editing = null
        }
    }
    deleting?.let { c ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Удалить «${c.name}»?") },
            text = { Text("Удалится только kubeconfig из приложения, кластер не изменится.") },
            confirmButton = {
                TextButton(onClick = {
                    dev.rackly.ssh.Vpn.down("k8s:${c.id}")
                    dev.rackly.k8s.KubeClients.forget(c.id)
                    store.delete(c.id)
                    deleting = null
                }) { Text("Удалить") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Отмена") } },
        )
    }
}

@Composable
private fun ClusterEditor(initial: Cluster, servers: List<Server>, onDismiss: () -> Unit, onSave: (Cluster) -> Unit) {
    val ctx = LocalContext.current
    var name by remember { mutableStateOf(initial.name) }
    var kc by remember { mutableStateOf(initial.kubeconfig) }
    var context by remember { mutableStateOf(initial.context) }
    var via by remember { mutableStateOf(initial.viaServerId) }
    var vpnKind by remember { mutableStateOf(if (initial.wgConfig.isNotBlank()) "wg" else if (initial.ovpnConfig.isNotBlank()) "ovpn" else "") }
    var wg by remember { mutableStateOf(initial.wgConfig) }
    var ovpn by remember { mutableStateOf(initial.ovpnConfig) }
    var ovpnUser by remember { mutableStateOf(initial.ovpnUser) }
    var ovpnPass by remember { mutableStateOf(initial.ovpnPassword) }
    var copyMenu by remember { mutableStateOf(false) }
    val wgError = remember(wg) { dev.rackly.ssh.Vpn.validateWireGuard(wg) }
    val ovpnError = remember(ovpn) { dev.rackly.ovpn.OpenVpn.validate(ovpn) }
    val vpnPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runCatching {
            val text = ctx.contentResolver.openInputStream(uri)!!.use { String(it.readBytes()) }
            if (vpnKind == "wg") wg = text else ovpn = text
        }.onFailure { Toast.makeText(ctx, "Не прочитать файл: ${it.message}", Toast.LENGTH_SHORT).show() }
    }
    val parsed = remember(kc, context) { if (kc.isBlank()) null else runCatching { KubeConfig.parse(kc, context) } }
    val error = parsed?.exceptionOrNull()?.message
    val cfg = parsed?.getOrNull()

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runCatching {
            kc = ctx.contentResolver.openInputStream(uri)!!.use { String(it.readBytes()) }
        }.onFailure { Toast.makeText(ctx, "Не прочитать файл: ${it.message}", Toast.LENGTH_SHORT).show() }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial.kubeconfig.isEmpty()) "Новый кластер" else "Кластер") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Название") }, singleLine = true, placeholder = { Text(cfg?.context ?: "prod") })
                OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) { Text("Выбрать файл kubeconfig") }
                OutlinedTextField(
                    kc, { kc = it },
                    label = { Text("или вставьте kubeconfig") },
                    minLines = 3,
                    maxLines = 8,
                    isError = error != null,
                    supportingText = { Text(error ?: cfg?.let { "API: ${it.server}" + (it.namespace?.let { ns -> " · namespace $ns" } ?: "") } ?: "") },
                    textStyle = TextStyle(fontFamily = Mono, fontSize = 10.sp),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (cfg != null && cfg.contexts.size > 1) {
                    Text("Контекст", style = MaterialTheme.typography.labelLarge)
                    cfg.contexts.forEach { c ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { context = c }) {
                            RadioButton(selected = cfg.context == c, onClick = { context = c })
                            Text(c, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                HorizontalDivider()
                Text("Как подключаться к API", style = MaterialTheme.typography.labelLarge)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { via = null }) {
                    RadioButton(selected = via == null, onClick = { via = null })
                    Column {
                        Text("С телефона")
                        Text("напрямую или через VPN кластера (ниже)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (via == null) {
                    Text("VPN кластера", style = MaterialTheme.typography.labelLarge)
                    Text(
                        "Включится сам, когда открываете кластер; запросы к API пойдут с телефона через него. Только трафик Rackly.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("" to "Без VPN", "wg" to "WireGuard", "ovpn" to "OpenVPN").forEach { (k, l) ->
                            FilterChip(selected = vpnKind == k, onClick = { vpnKind = k }, label = { Text(l) })
                        }
                    }
                    if (vpnKind.isNotEmpty()) {
                        val donors = servers.filter { !it.isDemo && if (vpnKind == "wg") it.wgConfig.isNotBlank() else it.ovpnConfig.isNotBlank() }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { vpnPicker.launch(arrayOf("*/*")) }) { Text(if (vpnKind == "wg") ".conf из файла" else ".ovpn из файла") }
                            if (donors.isNotEmpty()) Box {
                                OutlinedButton(onClick = { copyMenu = true }) { Text("Взять у сервера") }
                                DropdownMenu(expanded = copyMenu, onDismissRequest = { copyMenu = false }) {
                                    donors.forEach { s ->
                                        DropdownMenuItem(text = { Text(s.name) }, onClick = {
                                            copyMenu = false
                                            if (vpnKind == "wg") wg = s.wgConfig
                                            else { ovpn = s.ovpnConfig; ovpnUser = s.ovpnUser; ovpnPass = s.ovpnPassword }
                                        })
                                    }
                                }
                            }
                        }
                    }
                    if (vpnKind == "wg") OutlinedTextField(
                        wg, { wg = it },
                        label = { Text("Конфиг WireGuard") },
                        minLines = 3, maxLines = 8,
                        isError = wgError != null,
                        supportingText = { Text(wgError ?: "Тот же .conf, что для приложения WireGuard") },
                        textStyle = TextStyle(fontFamily = Mono, fontSize = 10.sp),
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (vpnKind == "ovpn") {
                        OutlinedTextField(
                            ovpn, { ovpn = it },
                            label = { Text("Конфиг .ovpn") },
                            minLines = 3, maxLines = 8,
                            isError = ovpnError != null,
                            supportingText = { Text(ovpnError ?: "Один OpenVPN одновременно — это ограничение Android") },
                            textStyle = TextStyle(fontFamily = Mono, fontSize = 10.sp),
                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(ovpnUser, { ovpnUser = it }, label = { Text("Логин VPN") }, singleLine = true, modifier = Modifier.weight(1f))
                            OutlinedTextField(
                                ovpnPass, { ovpnPass = it }, label = { Text("Пароль VPN") }, singleLine = true,
                                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                servers.filter { !it.isDemo }.forEach { s ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { via = s.id }) {
                        RadioButton(selected = via == s.id, onClick = { via = s.id })
                        Column {
                            Text("Через сервер ${s.name}")
                            Text("SSH-туннель" + if (s.usesVpn) " + ${s.vpnLabel}" else "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = cfg != null && (vpnKind != "wg" || (wg.isNotBlank() && wgError == null)) && (vpnKind != "ovpn" || (ovpn.isNotBlank() && ovpnError == null)), onClick = {
                onSave(
                    initial.copy(
                        name = name.ifBlank { cfg?.context ?: "cluster" }.trim(), kubeconfig = kc, context = cfg?.context, viaServerId = via,
                        wgConfig = if (via == null && vpnKind == "wg") wg.trim() else "",
                        ovpnConfig = if (via == null && vpnKind == "ovpn") ovpn.trim() else "",
                        ovpnUser = if (via == null && vpnKind == "ovpn") ovpnUser else "",
                        ovpnPassword = if (via == null && vpnKind == "ovpn") ovpnPass else "",
                    )
                )
            }) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}
