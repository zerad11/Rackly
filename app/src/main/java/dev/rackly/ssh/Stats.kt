package dev.rackly.ssh

data class Disk(val mount: String, val device: String, val total: Long, val used: Long, val avail: Long) {
    /** Как в df: used / (used + avail), без зарезервированных блоков. */
    val fraction: Float get() = if (used + avail > 0) used.toFloat() / (used + avail) else 0f
}

data class NetIface(val name: String, val rxTotal: Long, val txTotal: Long, val rxRate: Double, val txRate: Double)

data class Proc(val pid: String, val name: String, val cpu: Double, val mem: Double)

data class WgPeer(
    val publicKey: String,
    val endpoint: String,
    val allowedIps: String,
    val handshake: Long, // unix time, 0 = ни разу
    val rx: Long,
    val tx: Long,
)

data class WgIface(val name: String, val publicKey: String, val listenPort: String, val peers: List<WgPeer>)

sealed interface WgState {
    data object NotInstalled : WgState
    data object NoAccess : WgState
    data class Ok(val ifaces: List<WgIface>) : WgState
}

data class Stats(
    val hostname: String,
    val os: String,
    val kernel: String,
    val cores: Int,
    val uptimeSec: Long,
    val serverTime: Long,
    val cpu: Double,
    val load: List<Double>,
    val memTotal: Long,
    val memAvailable: Long,
    val swapTotal: Long,
    val swapFree: Long,
    val disks: List<Disk>,
    val net: List<NetIface>,
    val procs: List<Proc>,
    val wg: WgState,
    /** Упавшие юниты systemd. */
    val failedUnits: List<String> = emptyList(),
)

/** Разбирает вывод res/raw/stats.sh (секции начинаются с @@имя). */
object StatsParser {
    private val WS = Regex("\\s+")

    fun parse(raw: String): Stats {
        val s = sections(raw)

        val loadParts = s["load"]?.firstOrNull()?.trim()?.split(WS).orEmpty()
        val load = (0 until 3).map { loadParts.getOrNull(it)?.toDoubleOrNull() ?: 0.0 }

        val mem = s["mem"].orEmpty().associate { line ->
            val p = line.trim().split(WS)
            p[0].removeSuffix(":") to (p.getOrNull(1)?.toLongOrNull() ?: 0L) * 1024L
        }

        val n1 = netDev(s["net1"].orEmpty())
        val n2 = netDev(s["net2"].orEmpty())
        val net = n2.filterKeys { it != "lo" }.map { (name, cur) ->
            val prev = n1[name] ?: cur
            NetIface(
                name = name,
                rxTotal = cur.first,
                txTotal = cur.second,
                rxRate = (cur.first - prev.first).coerceAtLeast(0L).toDouble(),
                txRate = (cur.second - prev.second).coerceAtLeast(0L).toDouble(),
            )
        }.filter { it.rxTotal + it.txTotal > 0 }.sortedByDescending { it.rxTotal + it.txTotal }

        val disks = s["disk"].orEmpty().mapNotNull { l ->
            val f = l.trim().split(WS)
            if (f.size < 6) return@mapNotNull null
            val total = f[1].toLongOrNull() ?: return@mapNotNull null
            if (total <= 0L) return@mapNotNull null
            Disk(
                mount = f.drop(5).joinToString(" "),
                device = f[0],
                total = total,
                used = f[2].toLongOrNull() ?: 0L,
                avail = f[3].toLongOrNull() ?: 0L,
            )
        }.distinctBy { it.device }

        val procs = s["ps"].orEmpty().mapNotNull { l ->
            val f = l.trim().split(WS, limit = 4)
            if (f.size < 4) null
            else Proc(pid = f[0], name = f[3], cpu = f[1].toDoubleOrNull() ?: 0.0, mem = f[2].toDoubleOrNull() ?: 0.0)
        }

        val os = s["os"].orEmpty()
        val now = s["time"]?.firstOrNull()?.trim()?.toLongOrNull() ?: (System.currentTimeMillis() / 1000)

        return Stats(
            hostname = os.getOrNull(0)?.trim().orEmpty(),
            os = os.getOrNull(1)?.trim().orEmpty(),
            kernel = os.getOrNull(2)?.trim().orEmpty(),
            cores = os.getOrNull(3)?.trim()?.toIntOrNull() ?: 0,
            uptimeSec = s["uptime"]?.firstOrNull()?.trim()?.split(WS)?.firstOrNull()?.toDoubleOrNull()?.toLong() ?: 0L,
            serverTime = now,
            cpu = cpuPercent(s["cpu1"]?.firstOrNull(), s["cpu2"]?.firstOrNull()),
            load = load,
            memTotal = mem["MemTotal"] ?: 0L,
            memAvailable = mem["MemAvailable"] ?: 0L,
            swapTotal = mem["SwapTotal"] ?: 0L,
            swapFree = mem["SwapFree"] ?: 0L,
            disks = disks,
            net = net,
            procs = procs,
            wg = wg(s["wg"].orEmpty()),
            failedUnits = s["failed"].orEmpty().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("0") },
        )
    }

    private fun sections(raw: String): Map<String, List<String>> {
        val out = HashMap<String, MutableList<String>>()
        var cur: MutableList<String>? = null
        for (line in raw.lineSequence()) {
            if (line.startsWith("@@")) {
                cur = mutableListOf()
                out[line.removePrefix("@@").trim()] = cur
            } else if (line.isNotBlank()) {
                cur?.add(line)
            }
        }
        return out
    }

    /** /proc/stat: user nice system idle iowait irq softirq steal ... */
    private fun cpuPercent(a: String?, b: String?): Double {
        fun parse(l: String?) = l?.trim()?.split(WS)?.drop(1)?.mapNotNull { it.toLongOrNull() }.orEmpty()
        val x = parse(a)
        val y = parse(b)
        if (x.size < 4 || y.size < 4) return 0.0
        fun total(v: List<Long>) = v.take(8).sum()
        fun idle(v: List<Long>) = v[3] + (v.getOrNull(4) ?: 0L)
        val dt = total(y) - total(x)
        val di = idle(y) - idle(x)
        return if (dt > 0) ((dt - di).toDouble() / dt * 100.0).coerceIn(0.0, 100.0) else 0.0
    }

    /** /proc/net/dev → имя → (rx bytes, tx bytes). */
    private fun netDev(lines: List<String>): Map<String, Pair<Long, Long>> = lines.mapNotNull { l ->
        val i = l.indexOf(':')
        if (i < 0) return@mapNotNull null
        val f = l.substring(i + 1).trim().split(WS)
        if (f.size < 9) return@mapNotNull null
        l.substring(0, i).trim() to ((f[0].toLongOrNull() ?: 0L) to (f[8].toLongOrNull() ?: 0L))
    }.toMap()

    /**
     * `wg show all dump`: строка интерфейса — 5 полей (iface, privkey, pubkey, port, fwmark),
     * строка пира — 9 полей (iface, pubkey, psk, endpoint, allowed-ips, handshake, rx, tx, keepalive).
     * Приватный ключ вырезается ещё на сервере.
     */
    private fun wg(lines: List<String>): WgState {
        when (lines.firstOrNull()?.trim()) {
            "NOWG" -> return WgState.NotInstalled
            "NOACCESS" -> return WgState.NoAccess
        }
        val ifaces = LinkedHashMap<String, WgIface>()
        val peers = HashMap<String, MutableList<WgPeer>>()
        for (l in lines) {
            val f = l.split('\t')
            when (f.size) {
                5 -> ifaces[f[0]] = WgIface(name = f[0], publicKey = f[2], listenPort = f[3], peers = emptyList())
                9 -> peers.getOrPut(f[0]) { mutableListOf() }.add(WgPeer(
                    publicKey = f[1],
                    endpoint = f[3],
                    allowedIps = f[4],
                    handshake = f[5].toLongOrNull() ?: 0L,
                    rx = f[6].toLongOrNull() ?: 0L,
                    tx = f[7].toLongOrNull() ?: 0L,
                ))
            }
        }
        return WgState.Ok(ifaces.values.map { it.copy(peers = peers[it.name].orEmpty()) })
    }
}
