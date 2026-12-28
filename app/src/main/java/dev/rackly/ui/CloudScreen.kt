package dev.rackly.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rackly.App
import dev.rackly.cloud.Cloud
import dev.rackly.cloud.CloudAccount
import dev.rackly.cloud.CloudVm
import dev.rackly.cloud.Providers
import dev.rackly.cloud.VmAction
import dev.rackly.data.Server
import dev.rackly.ssh.describeError
import kotlinx.coroutines.launch

/** Хостинг и облака: аккаунты провайдеров и их машины с аварийными действиями. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloudScreen(servers: List<Server>, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val store = (ctx.applicationContext as App).cloud
    val accounts by store.accounts.collectAsStateWithLifecycle()
    val vms by store.vms.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<CloudAccount?>(null) }
    var errors by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var loading by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf<CloudVm?>(null) }

    fun refresh() {
        loading = true
        scope.launch {
            val e = HashMap<String, String>()
            accounts.forEach { a -> runCatching { Cloud.list(ctx, a) }.onFailure { e[a.id] = describeError(it) } }
            errors = e
            loading = false
        }
    }
    LaunchedEffect(accounts.size) { if (accounts.isNotEmpty()) refresh() }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Хостинг и облака") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад") } },
            actions = { TextButton(onClick = { refresh() }, enabled = !loading) { Text("Обновить") } },
        )
    }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("Когда сервер завис и не отвечает по SSH — перезагрузить, сбросить питание, загрузить rescue или открыть консоль через API хостинга. " +
                "Машины сами связываются с серверами Rackly по IP или имени.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            accounts.forEach { a ->
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(a.name, style = MaterialTheme.typography.titleSmall)
                                Text(Providers.label(a.kind), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(onClick = { editing = a }) { Text("Изменить") }
                        }
                        errors[a.id]?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                        vms.filter { it.accountId == a.id }.forEach { vm ->
                            val linked = servers.firstOrNull { s -> store.linkFor(s.id, s.host, s.name)?.let { it.id == vm.id && it.accountId == a.id } == true }
                            Row(Modifier.fillMaxWidth().clickable { open = vm }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(if (vm.running) "●" else "○", color = if (vm.running) Good else MaterialTheme.colorScheme.outline)
                                Spacer(Modifier.width(8.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(vm.name)
                                    Text(listOfNotNull(vm.status, vm.ips.firstOrNull(), linked?.let { "↔ ${it.name}" }).joinToString(" · "),
                                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
            OutlinedButton(onClick = { editing = CloudAccount(kind = Providers.HETZNER, name = "") }) { Text("+ Аккаунт хостинга") }
        }
    }

    editing?.let { a -> AccountEditor(a, servers, onDismiss = { editing = null }, onDelete = { store.delete(a.id); editing = null }) { store.upsert(it); editing = null } }
    open?.let { vm -> VmSheet(vm, servers, onDismiss = { open = null }) }
}

/** Карточка машины: действия, консоль, привязка к серверу Rackly. */
@Composable
fun VmSheet(vm: CloudVm, servers: List<Server>, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val store = (ctx.applicationContext as App).cloud
    val account = store.account(vm.accountId) ?: return
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf<String?>(null) }
    var serial by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<VmAction?>(null) }
    var linking by remember { mutableStateOf(false) }

    fun openUrl(u: String) = runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Column { Text(vm.name); Text("${Providers.label(account.kind)} · ${vm.status}", style = MaterialTheme.typography.labelMedium) } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (vm.ips.isNotEmpty()) Text(vm.ips.joinToString(", "), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Providers.actions(account.kind, vm).forEach { act ->
                        OutlinedButton(enabled = !busy, onClick = { confirm = act }) { Text(act.label) }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(enabled = !busy, onClick = {
                        busy = true
                        scope.launch {
                            try {
                                val (text, url) = Cloud.console(ctx, account, vm)
                                serial = text
                                if (text == null && url != null) openUrl(url)
                                if (text == null && url == null) result = "Консоль открывается только в панели провайдера"
                            } catch (e: Exception) { result = describeError(e) }
                            busy = false
                        }
                    }) { Text(if (account.kind == Providers.YANDEX) "Лог консоли" else "Консоль") }
                    OutlinedButton(onClick = { linking = !linking }) { Text("Связать") }
                }
                result?.let { SelectionContainer { Text(it, style = MaterialTheme.typography.bodySmall) } }
                serial?.let {
                    SelectionContainer {
                        Text(it.takeLast(8000), fontFamily = FontFamily.Monospace, fontSize = 10.sp,
                            modifier = Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()))
                    }
                    if (vm.consoleUrl.isNotBlank()) TextButton(onClick = { openUrl(vm.consoleUrl) }) { Text("Открыть консоль в браузере") }
                }
                if (linking) {
                    Text("Сервер Rackly для этой машины", style = MaterialTheme.typography.labelLarge)
                    servers.filter { !it.isDemo }.forEach { s ->
                        Text(s.name, modifier = Modifier.fillMaxWidth().clickable { store.link(s.id, vm); linking = false; result = "Связано с «${s.name}»" }.padding(vertical = 6.dp))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } },
    )

    confirm?.let { act ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("${act.label}: ${vm.name}?") },
            text = {
                Text(when (act) {
                    VmAction.RESET -> "Как выдернуть шнур: несохранённые данные на сервере могут пропасть. Используйте, если обычная перезагрузка не помогла."
                    VmAction.STOP -> "Сервер выключится и перестанет отвечать, пока его не включат."
                    VmAction.RESCUE -> "Сервер перезагрузится в аварийную систему. Ваши диски можно будет подключить и починить."
                    else -> "Команда уйдёт в API ${Providers.label(account.kind)}."
                })
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    busy = true
                    scope.launch {
                        result = try {
                            val ok = Auth.confirm(ctx, "${act.label}: ${vm.name}")
                            if (!ok) "Отменено" else Cloud.act(ctx, account, vm, act)
                        } catch (e: Exception) { describeError(e) }
                        busy = false
                    }
                }) { Text(act.label) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Отмена") } },
        )
    }
}

@Composable
private fun AccountEditor(initial: CloudAccount, servers: List<Server>, onDismiss: () -> Unit, onDelete: () -> Unit, onSave: (CloudAccount) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var a by remember { mutableStateOf(initial) }
    var status by remember { mutableStateOf<String?>(null) }
    val isNew = initial.name.isEmpty()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) "Аккаунт хостинга" else a.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Providers.all.forEach { (k, l) ->
                        FilterChip(selected = a.kind == k, onClick = {
                            a = when (k) {
                                Providers.VK -> a.copy(kind = k, url = "https://infra.mail.ru/infra/identity/v3", domain = a.domain.ifBlank { "users" })
                                Providers.SELECTEL -> a.copy(kind = k, url = "https://cloud.api.selcloud.ru/identity/v3")
                                else -> a.copy(kind = k)
                            }
                        }, label = { Text(l) })
                    }
                }
                OutlinedTextField(a.name, { a = a.copy(name = it) }, label = { Text("Название") }, placeholder = { Text(Providers.label(a.kind)) }, singleLine = true)
                val hint = when (a.kind) {
                    Providers.HETZNER -> "Токен: Cloud Console → проект → Security → API tokens → Read & Write."
                    Providers.DIGITALOCEAN -> "Токен: API → Personal access tokens, права Read и Write."
                    Providers.VULTR -> "Ключ: Account → API, включите API и разрешите доступ с вашего IP (или со всех)."
                    Providers.TIMEWEB -> "Токен: панель → API и Terraform → Создать токен."
                    Providers.YANDEX -> "OAuth-токен Яндекс ID (oauth.yandex.ru → токен для Yandex Cloud) или JSON авторизованного ключа сервисного аккаунта с ролью compute.operator. ID каталога — в консоли рядом с названием каталога."
                    Providers.VK -> "Логин и пароль VK Cloud, Project ID — в настройках проекта → «Доступ по API». Включите там доступ по API (нужна 2FA)."
                    Providers.SELECTEL -> "Сервисный пользователь Selectel с ролью на проект. Домен — номер аккаунта, Project ID и регион (например ru-9) — в панели облака."
                    Providers.OPENSTACK -> "Данные из openrc.sh: OS_AUTH_URL (v3), OS_USERNAME, OS_PASSWORD, OS_USER_DOMAIN_NAME, OS_PROJECT_ID, OS_REGION_NAME."
                    else -> "API-токен Proxmox: Datacenter → Permissions → API Tokens. Права VM.PowerMgmt и VM.Audit. ID токена вида root@pam!rackly."
                }
                Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                when (a.kind) {
                    Providers.OPENSTACK, Providers.VK, Providers.SELECTEL -> {
                        OutlinedTextField(a.url, { a = a.copy(url = it.trim()) }, label = { Text("Keystone (Auth URL)") }, singleLine = true)
                        OutlinedTextField(a.user, { a = a.copy(user = it.trim()) }, label = { Text("Пользователь") }, singleLine = true)
                        OutlinedTextField(a.password, { a = a.copy(password = it) }, label = { Text("Пароль") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
                        OutlinedTextField(a.domain, { a = a.copy(domain = it.trim()) }, label = { Text("Домен пользователя") }, singleLine = true)
                        OutlinedTextField(a.scope, { a = a.copy(scope = it.trim()) }, label = { Text("Project ID") }, singleLine = true)
                        OutlinedTextField(a.region, { a = a.copy(region = it.trim()) }, label = { Text("Регион (необязательно)") }, singleLine = true)
                    }
                    Providers.PROXMOX -> {
                        OutlinedTextField(a.url, { a = a.copy(url = it.trim()) }, label = { Text("Адрес") }, placeholder = { Text("https://192.168.1.5:8006") }, singleLine = true)
                        OutlinedTextField(a.scope, { a = a.copy(scope = it.trim()) }, label = { Text("ID токена") }, placeholder = { Text("root@pam!rackly") }, singleLine = true)
                        OutlinedTextField(a.token, { a = a.copy(token = it.trim()) }, label = { Text("Секрет токена") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(checked = a.insecure, onCheckedChange = { a = a.copy(insecure = it) }); Spacer(Modifier.width(8.dp)); Text("Самоподписанный сертификат")
                        }
                        Text("Если Proxmox в домашней сети — через SSH-туннель сервера:", style = MaterialTheme.typography.labelMedium)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(selected = a.viaServerId.isBlank(), onClick = { a = a.copy(viaServerId = "") }, label = { Text("Напрямую") })
                            servers.filter { !it.isDemo }.forEach { s -> FilterChip(selected = a.viaServerId == s.id, onClick = { a = a.copy(viaServerId = s.id, insecure = true) }, label = { Text(s.name) }) }
                        }
                    }
                    else -> {
                        OutlinedTextField(a.token, { a = a.copy(token = it) }, label = { Text(if (a.kind == Providers.YANDEX) "OAuth-токен или JSON ключа" else "Токен API") },
                            singleLine = a.kind != Providers.YANDEX, minLines = if (a.kind == Providers.YANDEX) 2 else 1,
                            visualTransformation = if (a.kind == Providers.YANDEX) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation())
                        if (a.kind == Providers.YANDEX) OutlinedTextField(a.scope, { a = a.copy(scope = it.trim()) }, label = { Text("ID каталога (folderId)") }, singleLine = true)
                    }
                }
                Text("Хранится в зашифрованном виде.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = {
                    status = "Проверяю…"
                    scope.launch {
                        status = try { "Работает: машин ${Cloud.list(ctx, a.copy(name = a.name.ifBlank { Providers.label(a.kind) })).size}" } catch (e: Exception) { "Ошибка: " + describeError(e) }
                    }
                }) { Text("Проверить") }
                status?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (it.startsWith("Ошибка")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface) }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(a.copy(name = a.name.ifBlank { Providers.label(a.kind) })) }) { Text("Сохранить") } },
        dismissButton = {
            Row {
                if (!isNew) TextButton(onClick = onDelete) { Text("Удалить") }
                TextButton(onClick = onDismiss) { Text("Отмена") }
            }
        },
    )
}
