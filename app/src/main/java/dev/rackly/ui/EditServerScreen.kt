package dev.rackly.ui

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import dev.rackly.ui.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.rackly.data.Server
import dev.rackly.ovpn.OpenVpn
import dev.rackly.ssh.Connector
import dev.rackly.ssh.Keys
import dev.rackly.ssh.Vpn
import dev.rackly.ssh.VpnPermissionNeeded
import dev.rackly.ssh.describeError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.UUID

private fun readSmallFile(ctx: Context, uri: Uri): String {
    val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("Файл не открылся")
    require(bytes.size < 64 * 1024) { "Файл слишком большой" }
    return String(bytes)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditServerScreen(
    initial: Server?,
    onSave: (Server) -> Unit,
    onDelete: (() -> Unit)?,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val requestVpn = LocalVpnPermission.current
    val id = rememberSaveable { initial?.id ?: UUID.randomUUID().toString() }
    var name by rememberSaveable { mutableStateOf(initial?.name ?: "") }
    var host by rememberSaveable { mutableStateOf(initial?.host ?: "") }
    var port by rememberSaveable { mutableStateOf(initial?.port?.toString() ?: "22") }
    var user by rememberSaveable { mutableStateOf(initial?.user ?: "") }
    var key by rememberSaveable { mutableStateOf(initial?.privateKey ?: "") }
    var pass by rememberSaveable { mutableStateOf(initial?.passphrase ?: "") }
    var sshPassword by rememberSaveable { mutableStateOf(initial?.password ?: "") }
    var directFirst by rememberSaveable { mutableStateOf(initial?.directFirst ?: true) }
    var wg by rememberSaveable { mutableStateOf(initial?.wgConfig ?: "") }
    var ovpn by rememberSaveable { mutableStateOf(initial?.ovpnConfig ?: "") }
    var ovpnUser by rememberSaveable { mutableStateOf(initial?.ovpnUser ?: "") }
    var ovpnPass by rememberSaveable { mutableStateOf(initial?.ovpnPassword ?: "") }
    var vncPort by rememberSaveable { mutableStateOf((initial?.vncPort ?: 5900).toString()) }
    var vncPass by rememberSaveable { mutableStateOf(initial?.vncPassword ?: "") }
    var mosh by rememberSaveable { mutableStateOf(initial?.mosh ?: false) }
    var jumpId by rememberSaveable { mutableStateOf(initial?.jumpId ?: "") }
    val allServers = (ctx.applicationContext as dev.rackly.App).store.servers.value
    var confirmDelete by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var publicKey by remember { mutableStateOf<String?>(null) }
    var confirmNewKey by remember { mutableStateOf(false) }
    var installing by remember { mutableStateOf(false) }
    var installResult by remember { mutableStateOf<String?>(null) }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current

    fun generateKey() {
        val (priv, pub) = Keys.generateEd25519("rackly@${android.os.Build.MODEL.replace(' ', '-')}")
        key = priv
        pass = ""
        publicKey = pub
        installResult = null
    }

    val trimmedKey = key.trim()
    val looksPublic = trimmedKey.startsWith("ssh-") || trimmedKey.startsWith("ecdsa-")
    val portNum = port.toIntOrNull()
    val wgError = remember(wg) { Vpn.validateWireGuard(wg) }
    val ovpnError = remember(ovpn) { OpenVpn.validate(ovpn) }
    val vncPortNum = vncPort.toIntOrNull()
    val valid = host.isNotBlank() && user.isNotBlank() && (trimmedKey.isNotEmpty() || sshPassword.isNotEmpty()) && !looksPublic &&
        portNum != null && portNum in 1..65535 && wgError == null && ovpnError == null && vncPortNum != null && vncPortNum in 1..65535

    fun build() = Server(
        id = id,
        name = name.ifBlank { host.trim() },
        host = host.trim(),
        port = portNum ?: 22,
        user = user.trim(),
        privateKey = key,
        passphrase = pass,
        password = sshPassword,
        directFirst = directFirst,
        wgConfig = wg.trim(),
        ovpnConfig = ovpn.trim(),
        ovpnUser = ovpnUser.trim(),
        ovpnPassword = ovpnPass,
        vncPort = vncPortNum ?: 5900,
        vncPassword = vncPass,
        mosh = mosh,
        jumpId = jumpId,
    )

    fun test() {
        val server = build()
        testing = true
        testResult = null
        scope.launch {
            testResult = try {
                Connector.close(server.id)
                val out = Connector.runUser(ctx, server, "uname -sr; uptime -p", 20)
                "✓ Подключено " + (Connector.route(server.id) ?: "") + "\n" + out
            } catch (e: CancellationException) {
                throw e
            } catch (e: VpnPermissionNeeded) {
                testing = false
                requestVpn(e.intent) { test() }
                return@launch
            } catch (e: Exception) {
                "✗ " + describeError(e)
            } finally {
                Connector.close(server.id)
            }
            testing = false
        }
    }

    val keyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runCatching { key = readSmallFile(ctx, uri) }
            .onFailure { testResult = "✗ Не удалось прочитать файл: ${it.message}" }
    }
    val ovpnPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runCatching { ovpn = readSmallFile(ctx, uri) }
            .onFailure { testResult = "✗ Не удалось прочитать файл: ${it.message}" }
    }
    val wgPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runCatching { wg = readSmallFile(ctx, uri) }
            .onFailure { testResult = "✗ Не удалось прочитать файл: ${it.message}" }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (initial == null) "Новый сервер" else "Сервер") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад") }
                },
                actions = {
                    if (onDelete != null) {
                        IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Filled.Delete, contentDescription = "Удалить") }
                    }
                },
            )
        },
    ) { pad ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(pad)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(name, { name = it }, label = { Text("Название") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    host, { host = it },
                    label = { Text("Адрес") },
                    supportingText = { Text("IP внутри туннеля или домен") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    port, { port = it.filter(Char::isDigit).take(5) },
                    label = { Text("Порт") },
                    singleLine = true,
                    isError = portNum == null || portNum !in 1..65535,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(0.4f),
                )
            }
            OutlinedTextField(
                user, { user = it },
                label = { Text("Пользователь") },
                placeholder = { Text("как в ssh ИМЯ@сервер") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                key, { key = it },
                label = { Text("Приватный ключ") },
                placeholder = { Text("-----BEGIN OPENSSH PRIVATE KEY-----") },
                minLines = 3,
                maxLines = 6,
                isError = looksPublic,
                supportingText = {
                    Text(
                        if (looksPublic) "Это публичный ключ (.pub). Нужен приватный — файл с тем же именем, но без .pub."
                        else "Например id_ed25519. Хранится зашифрованным в Android Keystore."
                    )
                },
                textStyle = TextStyle(fontFamily = Mono, fontSize = 11.sp),
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth(),
            )
            if (trimmedKey.isNotEmpty()) OutlinedTextField(
                pass, { pass = it },
                label = { Text("Пароль от ключа (если есть)") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { keyPicker.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) {
                    Text("Из файла")
                }
                OutlinedButton(
                    onClick = { if (key.isBlank()) generateKey() else confirmNewKey = true },
                    modifier = Modifier.weight(1f),
                ) { Text("Создать ключ") }
            }
            if (trimmedKey.isNotEmpty() && !looksPublic) {
                OutlinedButton(onClick = {
                    publicKey = runCatching { Keys.publicOf(key, pass, "rackly@${android.os.Build.MODEL.replace(' ', '-')}") }
                        .getOrElse { testResult = "✗ Не удалось прочитать ключ: ${describeError(it)}"; null }
                }, modifier = Modifier.fillMaxWidth()) { Text("Публичный ключ / установить на сервер") }
            }

            HorizontalDivider()
            OutlinedTextField(
                sshPassword, { sshPassword = it },
                label = { Text("Пароль SSH") },
                supportingText = { Text("Можно вместо ключа или вместе с ним. Хранится зашифрованным.") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )

            HorizontalDivider()
            Text("WireGuard (встроенный)", style = MaterialTheme.typography.titleSmall)
            OutlinedTextField(
                wg, { wg = it },
                label = { Text("Конфиг клиента, необязательно") },
                placeholder = { Text("[Interface]\nPrivateKey = …\nAddress = 10.8.0.5/32\n\n[Peer]\n…") },
                minLines = 3,
                maxLines = 10,
                isError = wgError != null,
                supportingText = {
                    Text(
                        wgError ?: "Тот же .conf, что для приложения WireGuard. Через туннель пойдёт только трафик Rackly, остальной телефон — как обычно."
                    )
                },
                textStyle = TextStyle(fontFamily = Mono, fontSize = 11.sp),
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { wgPicker.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) {
                    Text(".conf из файла")
                }
                OutlinedButton(
                    onClick = { scanQr(ctx, onResult = { wg = it }, onError = { testResult = "✗ $it" }) },
                    modifier = Modifier.weight(1f),
                ) { Text("Сканировать QR") }
            }

            HorizontalDivider()
            Text("OpenVPN (встроенный)", style = MaterialTheme.typography.titleSmall)
            OutlinedTextField(
                ovpn, { ovpn = it },
                label = { Text("Конфиг .ovpn, необязательно") },
                placeholder = { Text("client\ndev tun\nremote vpn.example.com 1194\n<ca>…</ca>") },
                minLines = 3,
                maxLines = 10,
                isError = ovpnError != null,
                supportingText = {
                    Text(
                        ovpnError ?: if (wg.isNotBlank() && ovpn.isNotBlank()) "Заполнен WireGuard — будет использоваться он, а не OpenVPN."
                        else "Обычный .ovpn со встроенными сертификатами. Через туннель пойдёт только трафик Rackly."
                    )
                },
                textStyle = TextStyle(fontFamily = Mono, fontSize = 11.sp),
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(onClick = { ovpnPicker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
                Text(".ovpn из файла")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    ovpnUser, { ovpnUser = it },
                    label = { Text("Логин VPN") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    ovpnPass, { ovpnPass = it },
                    label = { Text("Пароль VPN") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                "Логин и пароль — если сервер их спрашивает (auth-user-pass) или ключ в .ovpn зашифрован.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (wg.isNotBlank() || ovpn.isNotBlank()) {
                Row(
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable { directFirst = !directFirst },
                ) {
                    androidx.compose.material3.Checkbox(checked = directFirst, onCheckedChange = { directFirst = it })
                    Column {
                        Text("Сначала напрямую, без VPN")
                        Text(
                            "Если сервер отвечает по адресу без туннеля (дома в той же сети) — подключаться так. Вне дома VPN включится сам.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            HorizontalDivider()
            Text("VNC (через SSH-туннель)", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    vncPort, { vncPort = it.filter(Char::isDigit).take(5) },
                    label = { Text("Порт VNC") },
                    supportingText = { Text("на сервере, обычно 5900") },
                    singleLine = true,
                    isError = vncPortNum == null || vncPortNum !in 1..65535,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(0.45f),
                )
                OutlinedTextField(
                    vncPass, { vncPass = it },
                    label = { Text("Пароль VNC") },
                    supportingText = { Text("если задан") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.weight(0.55f),
                )
            }

            HorizontalDivider()
            Text("Терминал", style = MaterialTheme.typography.titleSmall)
            androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                androidx.compose.material3.Switch(checked = mosh, onCheckedChange = { mosh = it })
                androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp))
                androidx.compose.foundation.layout.Column {
                    Text("Через mosh — для плохой связи")
                    Text(
                        "Терминал не рвётся при смене Wi-Fi/LTE и на слабом сигнале. На сервере нужен пакет mosh (sudo apt install mosh) и открытые UDP 60000–61000. " +
                            "Если mosh недоступен, откроется обычный SSH.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            val jumpCandidates = allServers.filter { it.id != id && !it.isDemo && it.jumpId.isBlank() }
            if (jumpCandidates.isNotEmpty()) {
                HorizontalDivider()
                Text("Через другой сервер (бастион)", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Rackly подключится к выбранному серверу (с его ключом и VPN), а оттуда — к этому по адресу и порту выше. Так работает ssh -J.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                androidx.compose.foundation.layout.Row(
                    Modifier.horizontalScroll(androidx.compose.foundation.rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    androidx.compose.material3.FilterChip(selected = jumpId.isBlank(), onClick = { jumpId = "" }, label = { Text("Напрямую") })
                    jumpCandidates.forEach { j ->
                        androidx.compose.material3.FilterChip(selected = jumpId == j.id, onClick = { jumpId = j.id }, label = { Text(j.name) })
                    }
                }
                if (jumpId.isNotBlank() && (wg.isNotBlank() || ovpn.isNotBlank())) Text(
                    "VPN этого сервера не используется, когда выбран бастион — сеть обеспечивает бастион.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }

            HorizontalDivider()
            OutlinedButton(enabled = valid && !testing, onClick = { test() }, modifier = Modifier.fillMaxWidth()) {
                if (testing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Text("Проверить подключение")
            }
            testResult?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (it.startsWith("✓")) Good else MaterialTheme.colorScheme.error,
                )
            }
            Button(onClick = { onSave(build()) }, enabled = valid, modifier = Modifier.fillMaxWidth()) {
                Text("Сохранить")
            }
        }
    }

    if (confirmNewKey) {
        AlertDialog(
            onDismissRequest = { confirmNewKey = false },
            title = { Text("Создать новый ключ?") },
            text = { Text("Текущий ключ в поле будет заменён. Если он нужен для входа на сервер — сначала установите новый ключ на сервер, потом сохраняйте.") },
            confirmButton = { TextButton(onClick = { confirmNewKey = false; generateKey() }) { Text("Создать") } },
            dismissButton = { TextButton(onClick = { confirmNewKey = false }) { Text("Отмена") } },
        )
    }

    publicKey?.let { pub ->
        var password by remember { mutableStateOf(sshPassword) }
        AlertDialog(
            onDismissRequest = { if (!installing) publicKey = null },
            title = { Text("Публичный ключ") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Text(pub, fontFamily = Mono, fontSize = 11.sp)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(pub)) }) { Text("Копировать") }
                        OutlinedButton(onClick = { shareText(ctx, "Публичный ключ", pub) }) { Text("Поделиться") }
                    }
                    HorizontalDivider()
                    Text("Установить на сервер", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Войду на ${user.ifBlank { "?" }}@${host.ifBlank { "?" }} по паролю один раз и допишу ключ в ~/.ssh/authorized_keys. Пароль не сохраняется.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        password, { password = it },
                        label = { Text("Пароль пользователя на сервере") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                    if (installing) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    installResult?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = if (it.startsWith("✓")) Good else MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = password.isNotEmpty() && host.isNotBlank() && user.isNotBlank() && !installing,
                    onClick = {
                        installing = true
                        installResult = null
                        val target = build()
                        scope.launch {
                            installResult = try {
                                "✓ " + Keys.installWithPassword(ctx, target, password, pub)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: VpnPermissionNeeded) {
                                requestVpn(e.intent) {}
                                "✗ Разрешите VPN и нажмите ещё раз"
                            } catch (e: Exception) {
                                "✗ " + describeError(e)
                            }
                            installing = false
                        }
                    },
                ) { Text("Установить") }
            },
            dismissButton = { TextButton(enabled = !installing, onClick = { publicKey = null }) { Text("Готово") } },
        )
    }

    if (confirmDelete && onDelete != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Удалить сервер?") },
            text = { Text("Сервер, ключ и WireGuard-конфиг будут удалены из приложения. На самом сервере ничего не изменится.") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; onDelete() }) { Text("Удалить") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Отмена") } },
        )
    }
}
