package dev.rackly.ovpn

import android.content.Context
import android.content.Intent
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import dev.rackly.data.Server
import dev.rackly.ssh.Vpn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class OpenVpnException(message: String) : IOException(message)

/**
 * Встроенный OpenVPN 2 (нативная часть из проекта «OpenVPN for Android», GPLv2).
 * Процесс OpenVPN управляется через management-сокет: мы отдаём ему логин/пароль,
 * создаём VPN-интерфейс по его запросу (только для трафика Rackly) и защищаем его сокет от петли.
 */
object OpenVpn {
    private val lock = Mutex()

    @Volatile
    private var session: Session? = null

    @Volatile
    private var activeKey: String? = null

    /** Проверка .ovpn до подключения; null — всё в порядке. */
    fun validate(config: String): String? {
        if (config.isBlank()) return null
        if (Regex("(?im)^\\s*dev\\s+tap").containsMatchIn(config)) return "Режим «dev tap» на Android не работает — нужен «dev tun»."
        if (!Regex("(?im)^\\s*(remote\\s|<connection>)").containsMatchIn(config)) return "В конфиге нет строки «remote» с адресом сервера."
        return null
    }

    suspend fun ensure(ctx: Context, server: Server) = lock.withLock {
        val key = server.id + ":" + listOf(server.ovpnConfig, server.ovpnUser, server.ovpnPassword).hashCode()
        val cur = session
        if (cur != null && cur.connected && activeKey == key) return@withLock
        stopLocked()
        validate(server.ovpnConfig)?.let { throw OpenVpnException(it) }

        val app = ctx.applicationContext
        val exe = File(app.applicationInfo.nativeLibraryDir, "libovpnexec.so")
        if (!exe.exists()) throw OpenVpnException("В этой сборке Rackly нет OpenVPN — установите свежую версию из Releases.")

        app.startService(Intent(app, OvpnService::class.java))
        val svc = withTimeoutOrNull(5_000) { OvpnService.instance.filterNotNull().first() }
            ?: throw OpenVpnException("Не удалось запустить VPN-сервис OpenVPN")

        val s = withContext(Dispatchers.IO) { start(app, svc, exe, server) }
        session = s
        try {
            withContext(Dispatchers.IO) { s.awaitConnected(45_000) }
        } catch (e: Exception) {
            s.stop()
            session = null
            throw e
        }
        activeKey = key
    }

    suspend fun stop() = lock.withLock { stopLocked() }

    private fun stopLocked() {
        session?.stop()
        session = null
        activeKey = null
        OvpnService.instance.value?.stopSelf()
    }

    /** VPN отозвал Android или другое приложение. */
    fun stopFromSystem() {
        val s = session
        session = null
        activeKey = null
        s?.stop()
        s?.serverId?.let { Vpn.clearActive(it) }
    }

    private fun onExited(s: Session) {
        if (session === s) {
            session = null
            activeKey = null
            Vpn.clearActive(s.serverId)
        }
    }

    private fun start(app: Context, svc: OvpnService, exe: File, server: Server): Session {
        val dir = File(app.cacheDir, "ovpn").apply { mkdirs() }
        val sockFile = File(dir, "mgmt").apply { delete() }
        val bound = LocalSocket()
        bound.bind(LocalSocketAddress(sockFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
        val listener = LocalServerSocket(bound.fileDescriptor)

        val s = Session(server.id, svc, listener, bound, server.ovpnUser, server.ovpnPassword, app.packageName) { onExited(it) }
        thread(isDaemon = true, name = "ovpn-mgmt") { s.runManagement() }

        val pb = ProcessBuilder(exe.absolutePath, "--config", "stdin").redirectErrorStream(true).directory(dir)
        pb.environment()["LD_LIBRARY_PATH"] = app.applicationInfo.nativeLibraryDir
        pb.environment()["TMPDIR"] = dir.absolutePath
        val p = pb.start()
        s.process = p
        thread(isDaemon = true, name = "ovpn-out") {
            runCatching { p.inputStream.bufferedReader().forEachLine { s.output(it) } }
            s.processExited()
        }
        p.outputStream.use { it.write(buildConfig(server.ovpnConfig, sockFile.absolutePath).toByteArray()) }
        return s
    }

    /** Конфиг пользователя без несовместимых с Android директив + наши настройки управления. */
    internal fun buildConfig(user: String, socketPath: String): String {
        val skip = listOf(
            "management", "up ", "down ", "script-security", "route-up", "route-pre-down", "ipchange",
            "log ", "log-append", "daemon", "status ", "writepid", "dev-node", "verb ", "plugin",
            "learn-address", "cd ", "chroot", "user ", "group ", "service ",
        )
        val out = StringBuilder()
        var inBlock = false
        for (raw in user.replace("\r\n", "\n").lines()) {
            val t = raw.trim()
            if (inBlock) {
                out.append(raw).append('\n')
                if (t.startsWith("</")) inBlock = false
                continue
            }
            if (t.startsWith("<") && !t.startsWith("</")) {
                inBlock = true
                out.append(raw).append('\n')
                continue
            }
            val low = t.lowercase()
            if (skip.any { low.startsWith(it) }) continue
            if (low.startsWith("auth-user-pass")) {
                out.append("auth-user-pass\n") // логин и пароль отдаём через management
                continue
            }
            out.append(raw).append('\n')
        }
        out.append(
            """

            # --- Rackly ---
            management $socketPath unix
            management-client
            management-query-passwords
            management-hold
            machine-readable-output
            allow-recursive-routing
            ifconfig-nowarn
            verb 3
            """.trimIndent()
        ).append('\n')
        return out.toString()
    }
}

private class Session(
    val serverId: String,
    private val svc: OvpnService,
    private val listener: LocalServerSocket,
    private val bound: LocalSocket,
    private val user: String,
    private val pass: String,
    private val pkg: String,
    private val onExit: (Session) -> Unit,
) {
    @Volatile
    var connected = false
        private set

    @Volatile
    private var failure: String? = null
    private val done = CountDownLatch(1)

    @Volatile
    private var socket: LocalSocket? = null

    @Volatile
    var process: Process? = null

    @Volatile
    private var stopped = false

    private val log = ArrayDeque<String>()
    private val fds = ArrayDeque<FileDescriptor>()

    // Параметры интерфейса, которые присылает сервер перед OPENTUN
    private var ip4: Pair<String, Int>? = null
    private var ip6: Pair<String, Int>? = null
    private var mtu = 1500
    private val routes = mutableListOf<Pair<String, Int>>()
    private val routes6 = mutableListOf<Pair<String, Int>>()
    private val dns = mutableListOf<String>()
    private var domain: String? = null

    fun awaitConnected(timeoutMs: Long) {
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw OpenVpnException("OpenVPN не подключился за ${timeoutMs / 1000} с." + tail())
        }
        failure?.let { throw OpenVpnException(it + tail()) }
    }

    fun runManagement() {
        try {
            val s = listener.accept()
            socket = s
            runCatching { listener.close() }
            send("version 3\n")
            send("state on\n")
            val input = s.inputStream
            val buf = ByteArray(4096)
            val pending = StringBuilder()
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                s.ancillaryFileDescriptors?.let { arr -> synchronized(fds) { arr.forEach { fds.addLast(it) } } }
                pending.append(String(buf, 0, n, Charsets.UTF_8))
                while (true) {
                    val nl = pending.indexOf("\n")
                    if (nl < 0) break
                    val line = pending.substring(0, nl).trimEnd('\r')
                    pending.delete(0, nl + 1)
                    try {
                        handle(line)
                    } catch (e: Exception) {
                        addLog("Ошибка обработки «$line»: ${e.message}")
                    }
                }
            }
        } catch (_: IOException) {
        }
        if (!connected) fail("OpenVPN закрыл управление до подключения.")
        connected = false
    }

    private fun handle(line: String) {
        when {
            line.startsWith(">") -> {
                val body = line.substring(1)
                val i = body.indexOf(':')
                if (i < 0) return
                val arg = body.substring(i + 1)
                when (body.substring(0, i)) {
                    "HOLD" -> send("hold release\n")
                    "PASSWORD" -> password(arg)
                    "NEED-OK" -> needOk(arg)
                    "STATE" -> state(arg)
                    "LOG" -> addLog(arg.split(',', limit = 3).last())
                    "FATAL" -> {
                        addLog(arg)
                        fail("OpenVPN: $arg")
                    }
                }
            }
            line.startsWith("PROTECTFD:") -> protect()
            line.startsWith("ERROR:") -> addLog(line)
        }
    }

    private fun password(arg: String) {
        when {
            arg.startsWith("Auth-Token") -> {}
            arg.startsWith("Verification Failed") -> fail("Сервер OpenVPN не принял логин или пароль.")
            else -> when (val needed = arg.substringAfter('\'').substringBefore('\'')) {
                "Auth" ->
                    if (user.isEmpty()) fail("Сервер OpenVPN просит логин и пароль — укажите их в настройках сервера.")
                    else {
                        send("username 'Auth' ${quote(user)}\n")
                        send("password 'Auth' ${quote(pass)}\n")
                    }
                "Private Key" ->
                    if (pass.isEmpty()) fail("Ключ в .ovpn зашифрован — укажите пароль OpenVPN в настройках сервера.")
                    else send("password 'Private Key' ${quote(pass)}\n")
                else -> fail("OpenVPN просит «$needed» — такой способ входа пока не поддерживается.")
            }
        }
    }

    private fun needOk(arg: String) {
        val needed = arg.substringAfter('\'').substringBefore('\'')
        val extra = arg.split(":", limit = 2).getOrElse(1) { "" }.trim()
        var status = "ok"
        when (needed) {
            "PROTECTFD" -> protect()
            "DNSSERVER", "DNS6SERVER" -> dns += extra
            "DNSDOMAIN" -> domain = extra
            "ROUTE" -> {
                val p = extra.split(" ")
                if (p.size >= 2) prefixOf(p[1])?.let { routes += p[0] to it }
            }
            "ROUTE6" -> cidr(extra.split(" ")[0])?.let { routes6 += it }
            "IFCONFIG" -> {
                val p = extra.split(" ")
                mtu = p.getOrNull(2)?.toIntOrNull() ?: 1500
                val prefix = when (p.getOrNull(3)) {
                    "subnet" -> p.getOrNull(1)?.let { prefixOf(it) } ?: 32
                    "net30" -> 30
                    else -> 32
                }
                ip4 = p[0] to prefix
            }
            "IFCONFIG6" -> {
                val p = extra.split(" ")
                ip6 = cidr(p[0])
                p.getOrNull(1)?.toIntOrNull()?.let { mtu = it }
            }
            "PERSIST_TUN_ACTION" -> status = "OPEN_BEFORE_CLOSE"
            "OPENTUN" -> if (openTun(extra)) return else status = "cancel"
        }
        send("needok '$needed' $status\n")
    }

    private fun state(arg: String) {
        val p = arg.split(',')
        when (p.getOrNull(1)) {
            "CONNECTED" -> {
                connected = true
                done.countDown()
            }
            "RECONNECTING" -> {
                if (p.getOrNull(2) == "auth-failure") fail("Сервер OpenVPN не принял логин или пароль.")
                connected = false
            }
            "EXITING" -> if (!connected) fail("OpenVPN остановился (${p.getOrNull(2) ?: "без причины"}).")
        }
    }

    /** Создаёт VPN-интерфейс и передаёт его дескриптор процессу OpenVPN. */
    private fun openTun(type: String): Boolean {
        if (type != "tun") {
            fail("Поддерживается только «dev tun», а не «$type».")
            return false
        }
        val b = svc.newBuilder()
        b.setSession("Rackly OpenVPN")
        b.setMtu(mtu)
        ip4?.let { (a, l) -> b.addAddress(a, l) }
        ip6?.let { (a, l) -> runCatching { b.addAddress(a, l) } }
        for ((net, len) in routes) {
            runCatching { b.addRoute(maskV4(net, len), len) }.onFailure { addLog("Маршрут $net/$len пропущен: ${it.message}") }
        }
        for ((net, len) in routes6) runCatching { b.addRoute(net, len) }
        if (routes.isEmpty()) ip4?.let { (a, l) -> runCatching { b.addRoute(maskV4(a, l), l) } }
        dns.forEach { runCatching { b.addDnsServer(it) } }
        domain?.let { runCatching { b.addSearchDomain(it) } }
        // В туннель идёт только трафик самого Rackly — остальные приложения телефона работают как обычно
        runCatching { b.addAllowedApplication(pkg) }
        if (Build.VERSION.SDK_INT >= 29) b.setMetered(false)

        val pfd = b.establish()
        if (pfd == null) {
            fail("Android не дал создать VPN — разрешите его для Rackly.")
            return false
        }
        val s = socket ?: return false
        synchronized(this) {
            s.setFileDescriptorsForSend(arrayOf(pfd.fileDescriptor))
            s.outputStream.write("needok 'OPENTUN' ok\n".toByteArray())
            s.outputStream.flush()
            s.setFileDescriptorsForSend(null)
        }
        pfd.close()
        routes.clear(); routes6.clear(); dns.clear()
        ip4 = null; ip6 = null; domain = null
        return true
    }

    /** Сокет OpenVPN до сервера не должен уходить в собственный туннель. */
    private fun protect() {
        val fd = synchronized(fds) { fds.removeFirstOrNull() } ?: return
        try {
            ParcelFileDescriptor.dup(fd).use { dup ->
                if (!svc.protect(dup.fd)) addLog("Не удалось защитить сокет OpenVPN")
            }
        } finally {
            runCatching { Os.close(fd) }
        }
    }

    fun output(line: String) {
        // machine-readable-output: «время,флаги,сообщение»
        val parts = line.split(',', limit = 3)
        addLog(if (parts.size == 3 && parts[0].all { it.isDigit() }) parts[2] else line)
    }

    fun processExited() {
        if (!connected && !stopped) fail("Процесс OpenVPN завершился.")
        connected = false
        runCatching { socket?.close() }
        runCatching { bound.close() }
        onExit(this)
    }

    fun stop() {
        if (stopped) return
        stopped = true
        connected = false
        fail("Остановлено")
        thread(isDaemon = true) {
            runCatching { send("signal SIGINT\n") }
            Thread.sleep(1500)
            runCatching { process?.destroy() }
            runCatching { socket?.close() }
            runCatching { listener.close() }
            runCatching { bound.close() }
        }
    }

    private fun fail(msg: String) {
        if (failure == null) failure = msg
        done.countDown()
    }

    private fun send(cmd: String) = synchronized(this) {
        val s = socket ?: return@synchronized
        s.outputStream.write(cmd.toByteArray())
        s.outputStream.flush()
    }

    private fun addLog(l: String) = synchronized(log) {
        log.addLast(l)
        while (log.size > 40) log.removeFirst()
    }

    private fun tail(): String = synchronized(log) {
        val last = log.filter { it.isNotBlank() }.takeLast(4)
        if (last.isEmpty()) "" else "\nOpenVPN: " + last.joinToString(" · ")
    }

    private fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun prefixOf(mask: String): Int? {
        val b = runCatching { InetAddress.getByName(mask).address }.getOrNull() ?: return null
        if (b.size != 4) return null
        val v = b.fold(0L) { acc, x -> (acc shl 8) or (x.toLong() and 0xff) }
        val bits = java.lang.Long.bitCount(v)
        return if (v == ((0xffffffffL shl (32 - bits)) and 0xffffffffL)) bits else null
    }

    private fun cidr(s: String): Pair<String, Int>? {
        val i = s.indexOf('/')
        if (i < 0) return null
        return s.substring(0, i) to (s.substring(i + 1).toIntOrNull() ?: return null)
    }

    private fun maskV4(addr: String, len: Int): String {
        val b = InetAddress.getByName(addr).address
        if (b.size != 4) return addr
        val v = b.fold(0L) { acc, x -> (acc shl 8) or (x.toLong() and 0xff) }
        val m = if (len == 0) 0L else (0xffffffffL shl (32 - len)) and 0xffffffffL
        val r = v and m
        return "${r shr 24 and 0xff}.${r shr 16 and 0xff}.${r shr 8 and 0xff}.${r and 0xff}"
    }
}
