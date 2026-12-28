package dev.rackly.ssh

import android.content.Context
import dev.rackly.data.Server
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.thread
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Единая точка выполнения команд на сервере: поднимает VPN (если нужен),
 * держит одно SSH-соединение на сервер и переиспользует его для дашборда и шорткатов.
 */
object Connector {
    private val sessions = HashMap<String, SshSession>()
    private val locks = HashMap<String, Mutex>()
    private val routes = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val _open = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())

    /** id серверов с открытым SSH-соединением. */
    val open: kotlinx.coroutines.flow.StateFlow<Set<String>> = _open

    /** Каким путём установлено последнее подключение к серверу. */
    fun route(serverId: String): String? = routes[serverId]

    private fun lockFor(id: String) = synchronized(locks) { locks.getOrPut(id) { Mutex() } }

    suspend fun exec(ctx: Context, server: Server, command: String, timeoutSec: Long = 60): ExecResult {
        if (server.isDemo) {
            delay(350)
            return Demo.exec(command)
        }
        val s = session(ctx.applicationContext, server)
        return try {
            withContext(Dispatchers.IO) { s.exec(command, timeoutSec) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Соединение общее (терминал, VNC) — рвём его, только если оно действительно умерло
            if (!s.isAlive) {
                ConnLog.add(server.name, "Команда не выполнилась, соединение мёртвое: ${describeError(e)}")
                close(server.id)
            }
            throw e
        }
    }

    /** Интерактивная оболочка для терминала. */
    suspend fun shell(ctx: Context, server: Server, cols: Int, rows: Int): ShellChannel {
        if (server.isDemo) return DemoShell()
        val s = session(ctx.applicationContext, server)
        return withContext(Dispatchers.IO) { s.openShell(cols, rows) }
    }

    /** Команда с потоковым выводом (для сценариев). */
    suspend fun stream(ctx: Context, server: Server, command: String): StreamChannel {
        val s = session(ctx.applicationContext, server)
        return withContext(Dispatchers.IO) { s.openStream(command) }
    }

    /** SFTP-клиент сервера (файловый менеджер). */
    suspend fun sftp(ctx: Context, server: Server): net.schmizz.sshj.sftp.SFTPClient {
        val s = session(ctx.applicationContext, server)
        return withContext(Dispatchers.IO) { s.sftp() }
    }

    /** TCP-канал с сервера на host:port (VNC обычно слушает 127.0.0.1:5900 на самом сервере). */
    suspend fun direct(ctx: Context, server: Server, host: String, port: Int): RawChannel {
        val s = session(ctx.applicationContext, server)
        return withContext(Dispatchers.IO) { s.openDirect(host, port) }
    }

    /** Команда пользователя: таймаут на стороне сервера, вывод stdout+stderr одним текстом. */
    suspend fun runUser(ctx: Context, server: Server, command: String, timeoutSec: Long = 120): String {
        val r = exec(ctx, server, "timeout $timeoutSec sh -c " + shQuote(command), timeoutSec + 10)
        return buildString {
            append(r.output)
            if (r.error.isNotBlank()) append(r.error)
            when (r.exitCode) {
                0 -> {}
                124 -> append("\n[прервано по таймауту ${timeoutSec} с]")
                else -> append("\n[код выхода: ${r.exitCode ?: "?"}]")
            }
        }.trimEnd().ifEmpty { "(пустой вывод)" }.takeLast(30_000)
    }

    private suspend fun session(ctx: Context, server: Server): SshSession = lockFor(server.id).withLock {
        synchronized(sessions) { sessions[server.id] }?.let { if (it.isAlive) return@withLock it }
        close(server.id)
        // Через бастион: сначала сессия промежуточного сервера (со своим VPN), затем канал до целевого
        val app = ctx.applicationContext as dev.rackly.App
        val jump = server.jumpId.takeIf { it.isNotBlank() && it != server.id }?.let { id -> app.store.servers.value.firstOrNull { it.id == id } }
        if (jump != null) {
            if (jump.jumpId.isNotBlank()) throw java.io.IOException("Бастион «${jump.name}» сам подключается через другой сервер — поддерживается только один промежуточный сервер")
            val js = session(ctx, jump)
            val started = System.currentTimeMillis()
            val s = try {
                withContext(NonCancellable + Dispatchers.IO) { SshSession.connect(ctx, server, null, via = js) }
            } catch (e: Exception) {
                ConnLog.add(server.name, "Не подключился через ${jump.name}: ${describeError(e)}")
                if (e.chain().any { it is net.schmizz.sshj.userauth.UserAuthException }) throw AuthDiagnosis(authHint(server), e)
                throw java.io.IOException("Через «${jump.name}» до ${server.host}:${server.port} не подключиться: ${describeError(e)}", e)
            }
            synchronized(sessions) {
                sessions[server.id] = s
                _open.value = sessions.keys.toSet()
            }
            ConnLog.add(server.name, "SSH подключён через ${jump.name} за ${System.currentTimeMillis() - started} мс")
            routes[server.id] = "через ${jump.name}"
            return@withLock s
        }
        // Дома в той же сети сервер часто доступен напрямую, а до внешнего адреса роутера WireGuard не достучится
        val viaVpn = server.usesVpn && !(server.directFirst && reachableDirectly(server))
        // Для WireGuard — порт SOCKS-прокси туннеля внутри приложения
        val socks = if (viaVpn) Vpn.ensure(ctx, server) else null
        val started = System.currentTimeMillis()
        val s = try {
            // NonCancellable: если экран ушёл посреди подключения, соединение всё равно сохранится, а не повиснет
            withContext(NonCancellable + Dispatchers.IO) { SshSession.connect(ctx, server, socks) }
        } catch (e: Exception) {
            ConnLog.add(server.name, "Не подключился (${if (viaVpn) "через ${server.vpnLabel}" else "напрямую"}): ${describeError(e)}")
            if (viaVpn && server.usesWireGuard && e.isNetworkError()) {
                val cause = e.chain().lastOrNull { !it.message.isNullOrBlank() }?.message
                throw VpnDiagnosis(withContext(Dispatchers.IO) { Vpn.diagnose(server) } + (cause?.let { " Подробности: $it" } ?: ""), e)
            }
            if (e.chain().any { it is net.schmizz.sshj.userauth.UserAuthException }) throw AuthDiagnosis(authHint(server), e)
            throw e
        }
        synchronized(sessions) {
            sessions[server.id] = s
            _open.value = sessions.keys.toSet()
        }
        ConnLog.add(server.name, "SSH подключён ${if (viaVpn) "через ${server.vpnLabel}" else "напрямую"} за ${System.currentTimeMillis() - started} мс")
        routes[server.id] = if (viaVpn) "через ${server.vpnLabel}" else if (server.usesVpn) "напрямую, без VPN" else "напрямую"
        s
    }

    /** Подсказка, почему сервер мог не пустить: пользователь, тип и отпечаток ключа. */
    private fun authHint(server: Server): String {
        val key = if (server.privateKey.isBlank()) null else runCatching {
            val line = Keys.publicOf(server.privateKey, server.passphrase)
            val parts = line.split(" ")
            val blob = android.util.Base64.decode(parts[1], android.util.Base64.NO_WRAP)
            val fp = android.util.Base64.encodeToString(
                java.security.MessageDigest.getInstance("SHA-256").digest(blob),
                android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP,
            )
            "${parts[0].removePrefix("ssh-")}, SHA256:$fp"
        }.getOrNull()
        val how = listOfNotNull(key?.let { "ключ $it" }, if (server.password.isNotEmpty()) "пароль" else null).joinToString(" и ")
        return "Сервер не пустил пользователя «${server.user}» ($how).\n\n" +
            "• Имя пользователя должно быть то же, что вы пишете на компьютере: ssh ИМЯ@сервер. Ключ лежит в authorized_keys именно этого пользователя.\n" +
            (if (key != null) "• Сверьте ключ: на компьютере выполните ssh-keygen -lf ~/.ssh/id_ed25519.pub (или id_rsa.pub) — отпечаток должен совпасть.\n" else "") +
            "• Если root: на сервере вход root может быть запрещён (PermitRootLogin)."
    }

    /** Быстрая проверка: открывается ли SSH-порт без VPN (2,5 с). */
    private suspend fun reachableDirectly(server: Server): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            Socket().use { it.connect(InetSocketAddress(server.host, server.port), 2500) }
            true
        }.getOrDefault(false)
    }

    private fun Throwable.isNetworkError() = chain().any {
        it is SocketTimeoutException || it is ConnectException || it is NoRouteToHostException ||
            it is UnknownHostException
    }

    /** Закрыть соединение (в фоне — на главном потоке сеть запрещена). */
    fun close(serverId: String) {
        val s = synchronized(sessions) {
            sessions.remove(serverId).also { _open.value = sessions.keys.toSet() }
        } ?: return
        ConnLog.add(null, "Закрываю соединение (${Throwable().stackTrace.getOrNull(1)?.let { it.className.substringAfterLast('.') + "." + it.methodName } ?: "?"})")
        thread(isDaemon = true) { s.close() }
    }
}
