package dev.rackly.ssh

import android.util.Base64
import dev.rackly.data.Server
import dev.rackly.ovpn.OvpnService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

/** Ошибка в WireGuard-конфиге (понятный текст). */
class WgConfigException(message: String) : IOException(message)

/** Минимальный разбор wg-quick: что нужно для проверки и диагностики. */
class WgConf(val addresses: List<String>, val dns: List<String>, val peers: List<Peer>) {
    class Peer(val publicKey: String, val endpoint: String?, val allowedIps: List<String>)

    companion object {
        private fun key(v: String, what: String) {
            val raw = runCatching { Base64.decode(v.trim(), Base64.DEFAULT) }.getOrNull()
            if (raw == null || raw.size != 32) throw WgConfigException("$what: неверный ключ (нужна строка base64 из 44 символов)")
        }

        fun parse(text: String): WgConf {
            var section = ""
            val addrs = mutableListOf<String>()
            val dns = mutableListOf<String>()
            val peers = mutableListOf<Peer>()
            var pk: String? = null
            var ep: String? = null
            var allowed = mutableListOf<String>()
            var havePrivate = false
            fun flush() {
                if (section == "peer") {
                    peers += Peer(pk ?: throw WgConfigException("[Peer]: нет PublicKey"), ep, allowed)
                }
                pk = null; ep = null; allowed = mutableListOf()
            }
            for (raw in text.replace("\r\n", "\n").lines()) {
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty()) continue
                if (line.startsWith("[")) {
                    flush()
                    section = line.trim('[', ']', ' ').lowercase()
                    continue
                }
                val k = line.substringBefore('=').trim().lowercase()
                val v = line.substringAfter('=', "").trim()
                val list = v.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                when (section) {
                    "interface" -> when (k) {
                        "privatekey" -> { key(v, "PrivateKey"); havePrivate = true }
                        "address" -> addrs += list
                        "dns" -> dns += list
                    }
                    "peer" -> when (k) {
                        "publickey" -> { key(v, "PublicKey"); pk = v }
                        "presharedkey" -> key(v, "PresharedKey")
                        "endpoint" -> ep = v
                        "allowedips" -> allowed += list
                    }
                }
            }
            flush()
            if (!havePrivate) throw WgConfigException("[Interface]: нет PrivateKey")
            if (addrs.isEmpty()) throw WgConfigException("[Interface]: нет Address")
            if (peers.isEmpty()) throw WgConfigException("Нет раздела [Peer]")
            return WgConf(addrs, dns, peers)
        }
    }
}

/**
 * WireGuard внутри приложения: каждый сервер со своим конфигом — свой туннель (нативная библиотека wgnet,
 * wireguard-go + сетевой стек gVisor). Системный VPN не нужен, туннелей может быть сколько угодно,
 * и они не мешают OpenVPN. SSH ходит в туннель через его SOCKS5-прокси на 127.0.0.1.
 */
object WgTunnels {
    private class Entry(val key: String, val serverName: String, val tunnel: wgnet.Tunnel, val started: Long)

    private val tunnels = HashMap<String, Entry>() // id сервера → туннель
    private val lock = Mutex()
    private val _active = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Поднятые туннели: id сервера → имя сервера. */
    val active: StateFlow<Map<String, String>> = _active
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        // Пока работает OpenVPN приложения, его VPN захватывает весь наш трафик — и UDP туннелей тоже.
        // Защищаем их сокеты через VpnService.protect и пересоздаём при каждом запуске/остановке OpenVPN.
        scope.launch {
            OvpnService.instance.collect { svc ->
                wgnet.Wgnet.setProtector(svc?.let { s -> wgnet.Protector { fd -> s.protect(fd.toInt()) } })
                synchronized(tunnels) { tunnels.values.toList() }.forEach { runCatching { it.tunnel.rebind() } }
            }
        }
    }

    private fun publish() {
        _active.value = synchronized(tunnels) { tunnels.mapValues { it.value.serverName } }
    }

    /** UDP-ретранслятор через туннель сервера (для mosh): локальный порт на 127.0.0.1. */
    suspend fun relayUdp(server: Server, host: String, port: Int): Int {
        ensure(server)
        val e = synchronized(tunnels) { tunnels[server.id] } ?: throw java.io.IOException("Туннель WireGuard не поднят")
        return withContext(Dispatchers.IO) { e.tunnel.relayUDP(host, port.toLong()).toInt() }
    }

    /** Поднять туннель сервера (если ещё нет) и вернуть порт его SOCKS-прокси. */
    suspend fun ensure(server: Server): Int = lock.withLock {
        val key = server.wgConfig.hashCode().toString()
        synchronized(tunnels) { tunnels[server.id] }?.let { e ->
            if (e.key == key) return@withLock e.tunnel.port().toInt()
            close(server.id)
        }
        withContext(Dispatchers.IO) {
            WgConf.parse(server.wgConfig) // понятные ошибки до запуска
            val prepared = prepare(server.wgConfig)
            ConnLog.add(server.name, "WireGuard: поднимаю туннель внутри приложения")
            val t = try {
                wgnet.Wgnet.start(prepared)
            } catch (e: Exception) {
                throw WgConfigException("Не удалось поднять WireGuard: ${e.message}")
            }
            synchronized(tunnels) { tunnels[server.id] = Entry(key, server.name, t, System.currentTimeMillis()) }
            publish()
            t.port().toInt()
        }
    }

    /**
     * Endpoint с именем хоста переводим в IP через обычный DNS телефона.
     * Если PersistentKeepalive не задан — 25 с: мобильные операторы закрывают UDP в NAT за минуту тишины.
     */
    private fun prepare(text: String): String {
        var t = text.replace("\r\n", "\n")
        t = Regex("(?im)^(\\s*Endpoint\\s*=\\s*)(\\S+)\\s*$").replace(t) { m ->
            val ep = m.groupValues[2]
            val host = if (ep.startsWith("[")) ep.substringAfter('[').substringBefore(']') else ep.substringBeforeLast(':')
            val port = ep.substringAfterLast(':')
            val isIp = host.matches(Regex("[0-9.]+")) || host.contains(':')
            if (isIp) m.value
            else {
                val ip = runCatching { InetAddress.getByName(host).hostAddress }.getOrElse {
                    throw WgConfigException("Не удалось найти адрес Endpoint «$host» — проверьте интернет и имя сервера")
                }
                val shown = if (ip!!.contains(':')) "[$ip]" else ip
                m.groupValues[1] + "$shown:$port"
            }
        }
        if (!t.lowercase().contains("persistentkeepalive")) {
            t = t.replace(Regex("(?im)^\\s*\\[Peer\\]\\s*$"), "[Peer]\nPersistentKeepalive = 25")
        }
        return t
    }

    fun close(serverId: String) {
        val e = synchronized(tunnels) { tunnels.remove(serverId) } ?: return
        runCatching { e.tunnel.close() }
        ConnLog.add(e.serverName, "WireGuard: туннель закрыт")
        publish()
    }

    fun closeAll() {
        synchronized(tunnels) { tunnels.keys.toList() }.forEach { close(it) }
    }

    /** Состояние: (рукопожатие, мс назад или null; принято; отправлено; журнал). */
    fun status(serverId: String): Triple<Long?, Pair<Long, Long>, String>? {
        val e = synchronized(tunnels) { tunnels[serverId] } ?: return null
        val p = e.tunnel.status().split(' ').map { it.toLongOrNull() ?: 0L }
        val hs = p.getOrElse(0) { 0L }
        val ago = if (hs > 0) System.currentTimeMillis() - hs * 1000 else null
        return Triple(ago, p.getOrElse(1) { 0L } to p.getOrElse(2) { 0L }, e.tunnel.log())
    }

    /** Почему не удалось подключиться через WireGuard — для понятной ошибки. */
    fun diagnose(server: Server): String {
        val cfg = runCatching { WgConf.parse(server.wgConfig) }.getOrElse { return it.message ?: "Ошибка в WireGuard-конфиге" }
        val peer = cfg.peers.first()
        val st = status(server.id)
        val inTunnel = hostInAllowed(server.host, cfg.peers.flatMap { it.allowedIps })
        val (ago, traffic, log) = st ?: Triple(null, 0L to 0L, "")
        val lastLog = log.lines().lastOrNull { it.contains("ошибка") || it.contains("не удалось") }?.substringAfter(' ')
        return when {
            ago == null ->
                "WireGuard не получил ответа от сервера (Endpoint ${peer.endpoint ?: "не указан"}, получено ${traffic.first} Б, отправлено ${traffic.second} Б). " +
                    "Проверьте Endpoint и что UDP-порт WireGuard открыт. Дома роутер может не пускать на свой внешний адрес — " +
                    "с включённым «Сначала напрямую» по внутреннему IP подключится без VPN."
            !inTunnel ->
                "Туннель работает, но адрес ${server.host} не входит в AllowedIPs (${cfg.peers.flatMap { it.allowedIps }.joinToString(", ")}). " +
                    "Укажите адрес сервера внутри WireGuard (обычно 10.x.x.1)."
            else ->
                "Туннель работает (рукопожатие ${ago / 1000} с назад), но SSH на ${server.host}:${server.port} не отвечает." +
                    (lastLog?.let { " Туннель сообщает: $it." } ?: "") +
                    " Проверьте, что это адрес сервера внутри WireGuard и что SSH слушает на нём."
        }
    }

    private fun hostInAllowed(host: String, allowed: List<String>): Boolean {
        if (!host.matches(Regex("[0-9.]+|[0-9a-fA-F:]+"))) return true // имя хоста — не проверяем
        val ip = runCatching { InetAddress.getByName(host).address }.getOrNull() ?: return true
        return allowed.any { cidr ->
            val net = runCatching { InetAddress.getByName(cidr.substringBefore('/')).address }.getOrNull() ?: return@any false
            if (net.size != ip.size) return@any false
            var bits = cidr.substringAfter('/', (net.size * 8).toString()).toIntOrNull() ?: return@any false
            for (i in net.indices) {
                val m = when {
                    bits >= 8 -> 0xff
                    bits <= 0 -> 0
                    else -> (0xff shl (8 - bits)) and 0xff
                }
                if ((net[i].toInt() and m) != (ip[i].toInt() and m)) return@any false
                bits -= 8
            }
            true
        }
    }

    /** Сокеты для sshj, которые подключаются через SOCKS5-прокси туннеля. */
    fun socketFactory(socksPort: Int): SocketFactory = factory { socksPort }

    /**
     * Сокеты через туннель сервера (или VPN кластера): туннель поднимается при каждом подключении,
     * если его успели закрыть — например, кнопкой в уведомлении.
     */
    fun socketFactory(server: Server): SocketFactory = factory { kotlinx.coroutines.runBlocking { ensure(server) } }

    private fun factory(port: () -> Int): SocketFactory = object : SocketFactory() {
        override fun createSocket(): Socket = Socks5Socket(port)
        override fun createSocket(host: String, port: Int) = createSocket().apply { connect(InetSocketAddress(host, port)) }
        override fun createSocket(host: String, port: Int, localHost: InetAddress?, localPort: Int) = createSocket(host, port)
        override fun createSocket(host: InetAddress, port: Int) = createSocket().apply { connect(InetSocketAddress(host, port)) }
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress?, localPort: Int) = createSocket(address, port)
    }

    /** Нулевой адрес-заглушка: «имя не нашлось в обычном DNS — пусть его разрешит DNS туннеля». */
    internal val UNRESOLVED = byteArrayOf(0, 0, 0, 0)

    /** DNS для OkHttp через туннель: имена внутри VPN обычный DNS не знает — тогда их разрешит DNS из конфига. */
    val dns = object : okhttp3.Dns {
        override fun lookup(hostname: String): List<InetAddress> = try {
            okhttp3.Dns.SYSTEM.lookup(hostname)
        } catch (e: java.net.UnknownHostException) {
            listOf(InetAddress.getByAddress(hostname, UNRESOLVED))
        }
    }
}

/**
 * Сокет, который сначала подключается к локальному SOCKS5-прокси туннеля, а потом просит его
 * соединить с нужным адресом. (Встроенный SOCKS в Android умеет только SOCKS4.)
 */
private class Socks5Socket(private val proxyPort: () -> Int) : Socket() {
    override fun connect(endpoint: SocketAddress, timeout: Int) {
        val target = endpoint as InetSocketAddress
        // Явно 127.0.0.1: на Android getLoopbackAddress() — это IPv6 ::1, а прокси туннеля слушает IPv4
        super.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), proxyPort()), timeout)
        val old = soTimeout
        soTimeout = if (timeout > 0) timeout + 10_000 else 30_000
        val out: OutputStream = getOutputStream()
        val inp: InputStream = getInputStream()
        out.write(byteArrayOf(5, 1, 0))
        out.flush()
        val hello = readN(inp, 2)
        if (hello[0].toInt() != 5 || hello[1].toInt() != 0) throw IOException("Туннель WireGuard не ответил")
        val host = target.hostString
        // Заглушка 0.0.0.0 — имя не нашлось в обычном DNS: отдаём имя туннелю, пусть разрешит его DNS из конфига
        val addr = target.address?.takeIf { !it.address.contentEquals(WgTunnels.UNRESOLVED) }
        val req = java.io.ByteArrayOutputStream()
        req.write(byteArrayOf(5, 1, 0))
        when {
            addr != null && addr.address.size == 4 -> { req.write(1); req.write(addr.address) }
            addr != null && addr.address.size == 16 -> { req.write(4); req.write(addr.address) }
            else -> { val b = host.toByteArray(); req.write(3); req.write(b.size); req.write(b) }
        }
        req.write(target.port shr 8)
        req.write(target.port and 0xff)
        out.write(req.toByteArray())
        out.flush()
        val resp = readN(inp, 4)
        if (resp[1].toInt() != 0) {
            close()
            throw java.net.ConnectException(
                when (resp[1].toInt()) {
                    4 -> "Через WireGuard адрес ${target.hostString}:${target.port} недоступен (таймаут)"
                    5 -> "Через WireGuard ${target.hostString}:${target.port}: соединение отклонено"
                    else -> "Через WireGuard не удалось подключиться к ${target.hostString}:${target.port}"
                }
            )
        }
        val skip = when (resp[3].toInt()) { 1 -> 4; 4 -> 16; 3 -> readN(inp, 1)[0].toInt() and 0xff; else -> 0 } + 2
        readN(inp, skip)
        soTimeout = old
    }

    private fun readN(inp: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = inp.read(b, off, n - off)
            if (r < 0) throw IOException("Туннель WireGuard закрыл соединение")
            off += r
        }
        return b
    }
}
