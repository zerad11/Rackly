package dev.rackly.ssh

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import dev.rackly.data.Server
import dev.rackly.ovpn.OpenVpnException
import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.keepalive.KeepAliveRunner
import net.schmizz.sshj.transport.DisconnectListener
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.connection.channel.direct.PTYMode
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.method.AuthKeyboardInteractive
import net.schmizz.sshj.userauth.method.AuthMethod
import net.schmizz.sshj.userauth.method.AuthPublickey
import net.schmizz.sshj.userauth.method.AuthPassword
import net.schmizz.sshj.userauth.method.PasswordResponseProvider
import net.schmizz.sshj.userauth.password.PasswordUtils
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.PublicKey
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ExecResult(val output: String, val error: String, val exitCode: Int?)

/** Интерактивная оболочка с PTY (терминал). */
interface ShellChannel {
    val input: InputStream
    fun write(bytes: ByteArray)
    fun resize(cols: Int, rows: Int)
    fun close()
}

/** Команда с PTY и потоковым выводом (сценарии). */
class StreamChannel(
    val input: InputStream,
    val output: OutputStream,
    private val exitCode: () -> Int?,
    private val closer: () -> Unit,
) {
    fun exit(): Int? = exitCode()
    fun close() = closer()
}

/** Сырой TCP-канал (например, проброс до VNC через SSH). */
class RawChannel(val input: InputStream, val output: OutputStream, private val closer: () -> Unit) {
    fun close() = closer()
}

/** Ключ хоста не совпал с запомненным при первом подключении. */
/** Подключение через VPN не удалось — с объяснением, на каком шаге. */
class VpnDiagnosis(message: String, cause: Throwable) : IOException(message, cause)

/** Сервер не пустил — с подсказкой, под каким пользователем и с каким ключом пробовали. */
class AuthDiagnosis(message: String, cause: Throwable) : IOException(message, cause)

class HostKeyChangedException(val fingerprint: String, cause: Throwable) :
    Exception("Host key changed", cause)

class SshSession private constructor(private val client: SSHClient) : Closeable {

    val isAlive: Boolean get() = client.isConnected && client.isAuthenticated

    /** Блокирующий вызов — только из фонового потока. */
    fun exec(command: String, timeoutSec: Long = 60): ExecResult {
        client.startSession().use { session ->
            val cmd = session.exec(command)
            val err = ByteArrayOutputStream()
            val errReader = thread(isDaemon = true) { runCatching { cmd.errorStream.copyTo(err) } }
            val out = cmd.inputStream.readBytes()
            errReader.join(5_000)
            runCatching { cmd.join(timeoutSec, TimeUnit.SECONDS) }
            return ExecResult(String(out), err.toString(), cmd.exitStatus)
        }
    }

    /** Оболочка с терминалом xterm-256color. Блокирующий вызов. */
    fun openShell(cols: Int, rows: Int): ShellChannel {
        val session = client.startSession()
        try {
            session.allocatePTY("xterm-256color", cols, rows, 0, 0, emptyMap<PTYMode, Int>())
            val shell = session.startShell()
            return object : ShellChannel {
                override val input: InputStream = shell.inputStream
                override fun write(bytes: ByteArray) {
                    shell.outputStream.write(bytes)
                    shell.outputStream.flush()
                }
                override fun resize(cols: Int, rows: Int) {
                    runCatching { shell.changeWindowDimensions(cols, rows, 0, 0) }
                }
                override fun close() {
                    runCatching { session.close() }
                }
            }
        } catch (e: Exception) {
            runCatching { session.close() }
            throw e
        }
    }

    private var sftpClient: SFTPClient? = null

    /** SFTP поверх этого же соединения (один на сессию). Блокирующий вызов. */
    @Synchronized
    fun sftp(): SFTPClient = sftpClient ?: client.newSFTPClient().also { sftpClient = it }

    /** Запуск команды с PTY: вывод приходит сразу, Ctrl-C/ввод работают. Блокирующий вызов. */
    fun openStream(command: String): StreamChannel {
        val session = client.startSession()
        try {
            session.allocatePTY("xterm", 160, 50, 0, 0, emptyMap<PTYMode, Int>())
            val cmd = session.exec(command)
            return StreamChannel(
                cmd.inputStream,
                cmd.outputStream,
                { runCatching { cmd.join(3, TimeUnit.SECONDS) }; cmd.exitStatus },
                { runCatching { session.close() } },
            )
        } catch (e: Exception) {
            runCatching { session.close() }
            throw e
        }
    }

    /** TCP-соединение «с сервера» к host:port (direct-tcpip). Блокирующий вызов. */
    fun openDirect(host: String, port: Int): RawChannel {
        val dc = client.newDirectConnection(host, port)
        return RawChannel(dc.inputStream, dc.outputStream) { runCatching { dc.close() } }
    }

    override fun close() {
        runCatching { client.disconnect() }
    }

    companion object {
        /** Блокирующий вызов — только из фонового потока. */
        fun connect(context: Context, server: Server, socksPort: Int? = null, via: SshSession? = null): SshSession = establish(context, server, socksPort, via) { client ->
            val methods = mutableListOf<AuthMethod>()
            if (server.privateKey.isNotBlank()) {
                val finder = server.passphrase.takeIf { it.isNotEmpty() }
                    ?.let { PasswordUtils.createOneOff(it.toCharArray()) }
                val key = server.privateKey.replace("\r\n", "\n").trim() + "\n"
                try {
                    methods += AuthPublickey(client.loadKeys(key, null as String?, finder))
                } catch (e: Exception) {
                    if (server.password.isEmpty()) throw e // ключ битый и пароля нет — сообщаем об ошибке ключа
                }
            }
            if (server.password.isNotEmpty()) {
                methods += AuthPassword(PasswordUtils.createOneOff(server.password.toCharArray()))
                methods += AuthKeyboardInteractive(PasswordResponseProvider(PasswordUtils.createOneOff(server.password.toCharArray())))
            }
            client.auth(server.user, methods)
        }

        /** Вход по паролю — только чтобы установить ключ. Пароль нигде не сохраняется. */
        fun connectWithPassword(context: Context, server: Server, password: String, socksPort: Int? = null): SshSession = establish(context, server, socksPort) { client ->
            val finder = PasswordUtils.createOneOff(password.toCharArray())
            client.auth(server.user, AuthPassword(finder), AuthKeyboardInteractive(PasswordResponseProvider(PasswordUtils.createOneOff(password.toCharArray()))))
        }

        private fun establish(context: Context, server: Server, socksPort: Int?, via: SshSession? = null, auth: (SSHClient) -> Unit): SshSession {
            val verifier = TofuVerifier(prefs(context), hostId(server))
            val config = DefaultConfig().apply { keepAliveProvider = KeepAliveProvider.KEEP_ALIVE }
            val client = SSHClient(config)
            client.addHostKeyVerifier(verifier)
            // WireGuard внутри приложения: TCP идёт через SOCKS-прокси туннеля
            if (socksPort != null) client.socketFactory = WgTunnels.socketFactory(socksPort)
            client.connectTimeout = 10_000
            // Мобильная сеть бывает «задумчивой»: проверяем раз в 20 с и рвём только после ~3 минут тишины
            client.connection.keepAlive.keepAliveInterval = 20
            (client.connection.keepAlive as? KeepAliveRunner)?.maxAliveCount = 9
            client.transport.disconnectListener = DisconnectListener { reason, message ->
                ConnLog.add(server.name, "SSH разорван: $reason ${message.orEmpty()}")
            }
            try {
                // Через бастион: TCP-канал direct-tcpip с промежуточного сервера до целевого
                if (via != null) client.connectVia(via.client.newDirectConnection(server.host, server.port))
                else client.connect(server.host, server.port)
                auth(client)
            } catch (e: Exception) {
                runCatching { client.disconnect() }
                verifier.mismatch?.let { throw HostKeyChangedException(it, e) }
                throw e
            }
            return SshSession(client)
        }

        /** Забыть отпечаток ключа хоста (после переустановки сервера). */
        fun forgetHostKey(context: Context, server: Server) {
            prefs(context).edit().remove(hostId(server)).apply()
        }

        private fun prefs(c: Context) = c.getSharedPreferences("known_hosts", Context.MODE_PRIVATE)
        private fun hostId(s: Server) = "${s.id}|${s.host}:${s.port}"
    }
}

/** Trust On First Use: запоминаем ключ хоста при первом подключении, дальше сверяем. */
private class TofuVerifier(private val prefs: SharedPreferences, private val id: String) : HostKeyVerifier {
    @Volatile
    var mismatch: String? = null

    override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
        val fp = fingerprint(key)
        val known = prefs.getString(id, null)
        if (known == null) {
            prefs.edit().putString(id, fp).apply()
            return true
        }
        if (known == fp) return true
        mismatch = fp
        return false
    }

    override fun findExistingAlgorithms(hostname: String, port: Int): List<String> = emptyList()
}

/** Отпечаток в том же формате, что `ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub`. */
fun fingerprint(key: PublicKey): String {
    val blob = Buffer.PlainBuffer().putPublicKey(key).compactData
    val hash = MessageDigest.getInstance("SHA-256").digest(blob)
    return "SHA256:" + Base64.encodeToString(hash, Base64.NO_PADDING or Base64.NO_WRAP)
}

fun Throwable.chain(): List<Throwable> = generateSequence(this) { it.cause }.take(10).toList()

/** Ошибки, после которых нет смысла переподключаться автоматически. */
fun Throwable.isFatal(): Boolean = chain().any {
    it is UserAuthException || it is HostKeyChangedException || it is VpnPermissionNeeded ||
        it is WgConfigException || it is OpenVpnException
}

fun describeError(e: Throwable): String {
    val chain = e.chain()
    return when {
        chain.any { it is VpnPermissionNeeded } ->
            "Нужно разрешить Rackly создавать VPN — это встроенный OpenVPN."
        chain.any { it is VpnDiagnosis } -> chain.first { it is VpnDiagnosis }.message ?: "Ошибка VPN"
        chain.any { it is AuthDiagnosis } -> chain.first { it is AuthDiagnosis }.message ?: "Ошибка входа"
        chain.any { it is OpenVpnException } -> chain.first { it is OpenVpnException }.message ?: "Ошибка OpenVPN"
        chain.any { it is WgConfigException } -> chain.first { it is WgConfigException }.message ?: "Ошибка WireGuard"
        chain.any { it is HostKeyChangedException } ->
            "Ключ хоста изменился! Если вы не переустанавливали сервер — это может быть подмена."
        chain.any { it is UserAuthException } ->
            "Сервер не принял ключ. Проверьте пользователя и что публичный ключ есть в ~/.ssh/authorized_keys."
        chain.any { it is UnknownHostException } -> "Хост не найден. Проверьте адрес."
        chain.any { it is SocketTimeoutException || it is ConnectException || it is NoRouteToHostException } ->
            "Сервер недоступен по адресу и порту из настроек."
        chain.any { it.message?.contains("decrypt", ignoreCase = true) == true } ->
            "Не удалось расшифровать ключ — проверьте пароль от ключа."
        else -> e.message ?: e.javaClass.simpleName
    }
}

/** Экранирование для `sh -c '...'`. */
fun shQuote(s: String) = "'" + s.replace("'", "'\\''") + "'"
