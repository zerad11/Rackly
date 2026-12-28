package dev.rackly.ui

import android.util.Base64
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.rackly.App
import dev.rackly.data.Server
import dev.rackly.ssh.Connector
import dev.rackly.ssh.describeError
import dev.rackly.ssh.shQuote
import kotlinx.coroutines.launch
import org.json.JSONObject

private fun su(s: Server) = if (s.user == "root") "" else "sudo -n "
private fun b64(t: String) = Base64.encodeToString(t.toByteArray(), Base64.NO_WRAP)

/** Моноширинный вывод с прокруткой. */
@Composable
private fun Output(text: String, max: Int = 360) {
    SelectionContainer { Text(text, fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.heightIn(max = max.dp).verticalScroll(rememberScrollState())) }
}

// =====================================================================
// Docker Compose: стеки и правка docker-compose.yml с проверкой
// =====================================================================

@Composable
fun ComposePane(server: Server) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var stacks by remember { mutableStateOf<List<Triple<String, String, String>>?>(null) } // имя, статус, файл
    var error by remember { mutableStateOf<String?>(null) }
    var out by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var edit by remember { mutableStateOf<Pair<String, String>?>(null) } // файл, текст
    val S = su(server)

    LaunchedEffect(reload) {
        error = null
        try {
            val r = Connector.exec(ctx, server, "${S}docker compose ls -a --format json 2>&1", 30)
            val t = r.output.trim()
            if (!t.startsWith("[")) throw Exception(if (t.contains("unknown") || t.contains("not found")) "Нет Docker Compose v2 (docker compose). Установите docker-compose-plugin." else t.take(300))
            val a = org.json.JSONArray(t)
            stacks = List(a.length()) { a.getJSONObject(it) }.map { Triple(it.optString("Name"), it.optString("Status"), it.optString("ConfigFiles").substringBefore(',')) }
        } catch (e: Exception) { error = e.message ?: describeError(e) }
    }

    fun act(name: String, file: String, cmd: String) {
        busy = name
        scope.launch {
            out = try {
                val r = Connector.exec(ctx, server, "${S}docker compose -p ${shQuote(name)} -f ${shQuote(file)} $cmd 2>&1 | tail -60", 900)
                "$ docker compose $cmd\n" + r.output.trim().ifBlank { "Готово" }
            } catch (e: Exception) { "Ошибка: " + describeError(e) }
            busy = null; reload++
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        if (stacks == null && error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        stacks?.let { if (it.isEmpty()) Text("Стеков Compose нет") }
        stacks?.forEach { (name, status, file) ->
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(name, style = MaterialTheme.typography.titleSmall)
                    Text("$status · $file", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (busy == name) LinearProgressIndicator(Modifier.fillMaxWidth())
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        listOf("up -d" to "Запустить", "pull" to "Обновить образы", "restart" to "Перезапустить", "down" to "Остановить", "logs --tail 80" to "Логи", "ps" to "Контейнеры").forEach { (c, l) ->
                            TextButton(enabled = busy == null, onClick = { act(name, file, c) }) { Text(l) }
                        }
                        TextButton(enabled = busy == null, onClick = {
                            scope.launch {
                                runCatching { edit = file to Connector.exec(ctx, server, "${S}cat ${shQuote(file)}", 20).output }.onFailure { out = describeError(it) }
                            }
                        }) { Text("Изменить файл") }
                    }
                }
            }
        }
        out?.let { ElevatedCard { Column(Modifier.padding(10.dp)) { Output(it) } } }
    }

    edit?.let { (file, text) ->
        var t by remember(file) { mutableStateOf(text) }
        var check by remember(file) { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { edit = null },
            title = { Text(file.substringAfterLast('/')) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(t, { t = it }, textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), modifier = Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 420.dp))
                    check?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (it.startsWith("✓")) Good else MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        // Проверка: docker compose config на временной копии рядом с оригиналом, затем замена и up -d
                        val dir = file.substringBeforeLast('/')
                        val tmp = "$dir/.rackly-compose.yml"
                        val cmd = "set -e; echo ${b64(t)} | base64 -d | ${S}tee ${shQuote(tmp)} >/dev/null; " +
                            "if ${S}docker compose -f ${shQuote(tmp)} --project-directory ${shQuote(dir)} config -q 2>&1; then ${S}cp ${shQuote(file)} ${shQuote("$file.bak")}; ${S}mv ${shQuote(tmp)} ${shQuote(file)}; echo RACKLY_OK; else ${S}rm -f ${shQuote(tmp)}; fi"
                        val r = runCatching { Connector.exec(ctx, server, cmd, 60) }
                        val o = r.getOrNull()?.let { it.output + it.error }.orEmpty()
                        if (o.contains("RACKLY_OK")) {
                            edit = null
                            val name = stacks?.firstOrNull { it.third == file }?.first ?: dir.substringAfterLast('/')
                            act(name, file, "up -d")
                        } else check = "Ошибка в файле, ничего не изменено:\n" + (r.exceptionOrNull()?.let { describeError(it) } ?: o.trim().take(600))
                    }
                }) { Text("Проверить и применить") }
            },
            dismissButton = { TextButton(onClick = { edit = null }) { Text("Отмена") } },
        )
    }
}

// =====================================================================
// Cron и systemd-таймеры
// =====================================================================

@Composable
fun CronPane(server: Server) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var timers by remember { mutableStateOf<String?>(null) }
    var cron by remember { mutableStateOf<String?>(null) }
    var cronD by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    val S = su(server)
    LaunchedEffect(reload) {
        runCatching {
            val r = Connector.exec(ctx, server, "export LC_ALL=C; echo @@T; ${S}systemctl list-timers --all --no-pager 2>&1 | head -60; " +
                "for t in ${'$'}(systemctl list-timers --all --no-legend --plain 2>/dev/null | awk '{for(i=1;i<=NF;i++) if(${'$'}i ~ /\\.timer${'$'}/) print ${'$'}(i+1)}' | head -40); do " +
                "echo \"\$t: ${'$'}(systemctl show -p Result --value \$t 2>/dev/null) (код ${'$'}(systemctl show -p ExecMainStatus --value \$t 2>/dev/null))\"; done; " +
                "echo @@C; crontab -l 2>&1; echo @@D; ${S}sh -c 'for f in /etc/crontab /etc/cron.d/*; do [ -f \"\$f\" ] && { echo \"# \$f\"; grep -v \"^#\" \"\$f\" | grep .; }; done' 2>&1 | head -120", 30).output
            timers = r.substringAfter("@@T").substringBefore("@@C").trim()
            cron = r.substringAfter("@@C").substringBefore("@@D").trim().let { if (it.startsWith("no crontab")) "" else it }
            cronD = r.substringAfter("@@D").trim()
        }.onFailure { msg = describeError(it) }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        msg?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        SectionCard("systemd-таймеры", trailing = { TextButton(onClick = { reload++ }) { Text("Обновить") } }) {
            timers?.let { Output(it, 300) } ?: LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("Внизу — результат последнего запуска службы каждого таймера.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        SectionCard("crontab ${server.user}", trailing = { TextButton(enabled = cron != null, onClick = { editing = true }) { Text("Изменить") } }) {
            cron?.let { Output(it.ifBlank { "(пусто)" }, 240) } ?: LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        SectionCard("/etc/crontab и /etc/cron.d") { cronD?.let { Output(it.ifBlank { "(пусто)" }, 300) } }
    }
    if (editing) {
        var t by remember { mutableStateOf(cron.orEmpty()) }
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text("crontab ${server.user}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("мин час день месяц день_недели команда. Например: 0 3 * * * /usr/local/bin/backup.sh", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(t, { t = it }, textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp, max = 400.dp))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    editing = false
                    scope.launch {
                        // crontab сам проверяет синтаксис и не примет файл с ошибкой
                        msg = runCatching { Connector.exec(ctx, server, "echo ${b64(t.trimEnd() + "\n")} | base64 -d | crontab - 2>&1 && echo Сохранено", 20).output.trim() }
                            .getOrElse { describeError(it) }
                        reload++
                    }
                }) { Text("Сохранить") }
            },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("Отмена") } },
        )
    }
}

// =====================================================================
// Аудит безопасности
// =====================================================================

private val AUDIT = """export LC_ALL=C
echo "@@SSHD"; sshd -T 2>/dev/null | grep -Ei '^(permitrootlogin|passwordauthentication|port|pubkeyauthentication|kbdinteractiveauthentication) '
echo "@@FAILED"; (journalctl -u ssh -u sshd --since "24 hours ago" --no-pager -q 2>/dev/null || cat /var/log/auth.log 2>/dev/null) | grep -Eo '(Failed password|Invalid user|authentication failure).* from [0-9.]+' | grep -Eo 'from [0-9.]+' | awk '{print ${'$'}2}' | sort | uniq -c | sort -rn | head -10
echo "@@LAST"; last -n 10 -w 2>/dev/null | head -10
echo "@@PORTS"; ss -tulpnH 2>/dev/null | awk '{print ${'$'}1, ${'$'}5, ${'$'}7}' | sort -u | head -40
echo "@@F2B"; fail2ban-client status sshd 2>/dev/null | grep -E 'Currently banned|Total banned|Banned IP' || echo "fail2ban не установлен или нет jail sshd"
echo "@@UFW"; ufw status 2>/dev/null | head -20 || echo "ufw нет"
echo "@@UPD"; [ -f /etc/apt/apt.conf.d/20auto-upgrades ] && grep -h Unattended /etc/apt/apt.conf.d/20auto-upgrades || echo "автообновления не настроены"
"""

@Composable
fun AuditPane(server: Server) {
    val ctx = LocalContext.current
    var report by remember { mutableStateOf<Map<String, String>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(reload) {
        report = null
        runCatching {
            val out = Connector.exec(ctx, server, su(server) + "bash -c " + shQuote(AUDIT), 60).output
            out.split("@@").filter { it.isNotBlank() }.associate { it.substringBefore('\n').trim() to it.substringAfter('\n').trim() }
        }.onSuccess { report = it }.onFailure { error = describeError(it) }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val r = report
        if (r == null && error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (r != null) {
            val sshd = r["SSHD"].orEmpty().lowercase()
            val warn = mutableListOf<String>()
            if (sshd.isBlank()) warn += "Не удалось прочитать настройки sshd (нужен root или sudo без пароля)"
            if (Regex("permitrootlogin yes").containsMatchIn(sshd) && Regex("passwordauthentication yes").containsMatchIn(sshd)) warn += "Вход root по паролю разрешён — включите только ключи"
            else if (Regex("passwordauthentication yes").containsMatchIn(sshd)) warn += "Вход по паролю разрешён — подбор паролей возможен"
            if (r["F2B"].orEmpty().contains("не установлен")) warn += "fail2ban не установлен"
            if (r["UFW"].orEmpty().contains("inactive")) warn += "ufw выключен"
            if (r["UPD"].orEmpty().contains("не настроены") || r["UPD"].orEmpty().contains("\"0\"")) warn += "Автообновления безопасности не включены"
            SectionCard("Итог", trailing = { TextButton(onClick = { reload++ }) { Text("Обновить") } }) {
                if (warn.isEmpty()) Text("✓ Основные настройки в порядке", color = Good)
                warn.forEach { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
                if (warn.isNotEmpty()) Text("Исправить можно мастером на вкладке «Настройка».", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            listOf("FAILED" to "Неудачные входы за сутки (по IP)", "LAST" to "Последние входы", "PORTS" to "Открытые порты", "F2B" to "fail2ban", "UFW" to "ufw", "SSHD" to "sshd").forEach { (k, t) ->
                SectionCard(t) { Output(r[k].orEmpty().ifBlank { "нет" }, 260) }
            }
        }
    }
}

// =====================================================================
// Мастер первичной настройки сервера
// =====================================================================

@Composable
fun SetupPane(server: Server) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val app = ctx.applicationContext as App
    var newUser by remember { mutableStateOf(if (server.user == "root") "" else server.user) }
    var mkUser by remember { mutableStateOf(server.user == "root") }
    var noPass by remember { mutableStateOf(server.privateKey.isNotBlank()) }
    var noRoot by remember { mutableStateOf(false) }
    var ufw by remember { mutableStateOf(true) }
    var f2b by remember { mutableStateOf(true) }
    var auto by remember { mutableStateOf(true) }
    var mosh by remember { mutableStateOf(false) }
    var wg by remember { mutableStateOf(false) }
    var out by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var showScript by remember { mutableStateOf(false) }
    var switchTo by remember { mutableStateOf<String?>(null) }

    val user = newUser.trim()
    val userOk = !mkUser || Regex("^[a-z_][a-z0-9_-]{0,30}$").matches(user)
    val canNoRoot = server.user != "root" || (mkUser && userOk && user.isNotEmpty())

    fun script(): String = buildString {
        appendLine("set -e; export DEBIAN_FRONTEND=noninteractive")
        appendLine("echo '== Rackly: настройка сервера'")
        if (mkUser && user.isNotEmpty()) {
            appendLine("if ! id $user >/dev/null 2>&1; then adduser --disabled-password --gecos '' $user; fi")
            appendLine("usermod -aG sudo $user")
            appendLine("echo '$user ALL=(ALL) NOPASSWD:ALL' > /etc/sudoers.d/90-$user && chmod 440 /etc/sudoers.d/90-$user")
            appendLine("install -d -m 700 -o $user -g $user /home/$user/.ssh")
            appendLine("cat ~${server.user}/.ssh/authorized_keys >> /home/$user/.ssh/authorized_keys 2>/dev/null || true")
            appendLine("sort -u -o /home/$user/.ssh/authorized_keys /home/$user/.ssh/authorized_keys; chown $user:$user /home/$user/.ssh/authorized_keys; chmod 600 /home/$user/.ssh/authorized_keys")
            appendLine("echo '✓ пользователь $user с sudo и вашими ключами'")
        }
        val pkgs = listOfNotNull("ufw".takeIf { ufw }, "fail2ban".takeIf { f2b }, "unattended-upgrades".takeIf { auto }, "mosh".takeIf { mosh }, "wireguard".takeIf { wg })
        if (pkgs.isNotEmpty()) appendLine("apt-get update -qq && apt-get install -y -qq ${pkgs.joinToString(" ")} >/dev/null && echo '✓ установлено: ${pkgs.joinToString(", ")}'")
        if (noPass || noRoot) {
            appendLine("mkdir -p /etc/ssh/sshd_config.d")
            appendLine("{ ${if (noPass) "echo 'PasswordAuthentication no'; echo 'KbdInteractiveAuthentication no';" else ""} ${if (noRoot) "echo 'PermitRootLogin no';" else "echo 'PermitRootLogin prohibit-password';"} } > /etc/ssh/sshd_config.d/10-rackly.conf")
            appendLine("sshd -t && (systemctl reload ssh 2>/dev/null || systemctl reload sshd) && echo '✓ sshd: ${listOfNotNull("вход по паролю выключен".takeIf { noPass }, "root запрещён".takeIf { noRoot }).joinToString(", ")}'")
        }
        if (ufw) {
            val p = server.port
            appendLine("ufw allow $p/tcp >/dev/null; ${if (mosh) "ufw allow 60000:61000/udp >/dev/null;" else ""} ${if (wg) "ufw allow 51820/udp >/dev/null;" else ""} ufw --force enable >/dev/null && echo '✓ ufw включён, открыт SSH $p${if (mosh) " и mosh" else ""}${if (wg) " и WireGuard 51820" else ""}'")
        }
        if (f2b) appendLine("systemctl enable --now fail2ban >/dev/null 2>&1 && echo '✓ fail2ban работает'")
        if (auto) appendLine("printf 'APT::Periodic::Update-Package-Lists \"1\";\\nAPT::Periodic::Unattended-Upgrade \"1\";\\n' > /etc/apt/apt.conf.d/20auto-upgrades && echo '✓ автообновления безопасности включены'")
        if (wg) appendLine("echo 'WireGuard установлен — конфиг сервера создайте отдельно (wg-quick), Rackly подключится по нему.'")
        appendLine("echo '== Готово'")
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Базовая защита свежей Ubuntu. Скрипт показывается перед запуском, нужен root или sudo без пароля.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        @Composable fun Opt(v: Boolean, enabled: Boolean = true, text: String, set: (Boolean) -> Unit) =
            Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(checked = v && enabled, enabled = enabled, onCheckedChange = set); Text(text, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline) }
        Opt(mkUser, text = "Создать пользователя с sudo и вашими ключами") { mkUser = it }
        if (mkUser) OutlinedTextField(newUser, { newUser = it.lowercase().trim() }, label = { Text("Имя пользователя") }, singleLine = true, isError = !userOk, modifier = Modifier.padding(start = 48.dp))
        Opt(noPass, enabled = server.privateKey.isNotBlank(), text = "Вход только по ключу (выключить пароли)" + if (server.privateKey.isBlank()) " — сначала настройте ключ в Rackly" else "") { noPass = it }
        Opt(noRoot, enabled = canNoRoot, text = "Запретить вход root" + if (!canNoRoot) " — сначала создайте пользователя" else "") { noRoot = it }
        Opt(ufw, text = "Фаервол ufw (открыть SSH ${server.port})") { ufw = it }
        Opt(f2b, text = "fail2ban — блокировать подбор паролей") { f2b = it }
        Opt(auto, text = "Автообновления безопасности") { auto = it }
        Opt(mosh, text = "mosh — терминал для плохой связи") { mosh = it }
        Opt(wg, text = "Пакет WireGuard") { wg = it }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { showScript = true }) { Text("Показать скрипт") }
            OutlinedButton(enabled = !busy && userOk, onClick = {
                busy = true
                out = null
                scope.launch {
                    if (!Auth.confirm(ctx, "Настройка сервера ${server.name}")) { busy = false; return@launch }
                    val sudo = server.user != "root"
                    out = try {
                        val r = Connector.exec(ctx, server, (if (sudo) "sudo -n " else "") + "bash -c " + shQuote(script()) + " 2>&1", 900)
                        (r.output + "\n" + r.error).trim()
                    } catch (e: Exception) { "Ошибка: " + describeError(e) }
                    busy = false
                    if (mkUser && user.isNotEmpty() && out?.contains("== Готово") == true && server.user == "root") switchTo = user
                }
            }) { Text("Применить") }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        out?.let { ElevatedCard { Column(Modifier.padding(10.dp)) { Output(it) } } }
        if (mkUser || noRoot) Text("Rackly сначала проверяет конфиг sshd (sshd -t), поэтому сломать вход опечаткой нельзя. Текущая SSH-сессия не рвётся.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (showScript) AlertDialog(onDismissRequest = { showScript = false }, title = { Text("Скрипт") }, text = { Output(script(), 460) },
        confirmButton = { TextButton(onClick = { showScript = false }) { Text("Закрыть") } })
    switchTo?.let { u ->
        AlertDialog(
            onDismissRequest = { switchTo = null },
            title = { Text("Входить как $u?") },
            text = { Text("Пользователь $u создан с вашими ключами и sudo. Переключить Rackly на него? " + if (noRoot) "Вход root запрещён — без переключения Rackly больше не войдёт." else "") },
            confirmButton = {
                TextButton(onClick = {
                    Connector.close(server.id)
                    app.store.upsert(server.copy(user = u))
                    switchTo = null
                }) { Text("Переключить") }
            },
            dismissButton = { TextButton(onClick = { switchTo = null }) { Text("Позже") } },
        )
    }
}
