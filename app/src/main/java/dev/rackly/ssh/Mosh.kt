package dev.rackly.ssh

import android.content.Context
import android.util.Base64
import dev.rackly.data.Server
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.OCBBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.concurrent.thread

/**
 * Клиент mosh (State Synchronization Protocol поверх UDP): терминал не рвётся при смене сети
 * и переживает плохую связь. Сервер запускается через SSH (`mosh-server new`), дальше — свой UDP.
 * Вывод сервера — escape-последовательности, они идут прямо в xterm.js.
 */
object Mosh {
    class NotInstalled : IOException("На сервере нет mosh-server — установите: sudo apt install mosh")

    /** Запуск mosh-server по SSH и UDP-сессия. Бросает исключение, если mosh недоступен. */
    suspend fun open(ctx: Context, server: Server, cols: Int, rows: Int): ShellChannel {
        val start = "if command -v mosh-server >/dev/null 2>&1; then LC_ALL=C.UTF-8 mosh-server new -s -c 256 -l LC_ALL=C.UTF-8 -l LANG=C.UTF-8 2>&1; else echo RACKLY_NO_MOSH; fi"
        val r = Connector.exec(ctx, server, start, 30)
        val out = r.output + "\n" + r.error
        if (out.contains("RACKLY_NO_MOSH")) throw NotInstalled()
        val m = Regex("MOSH CONNECT (\\d+) ([A-Za-z0-9/+]{22})").find(out)
            ?: throw IOException("mosh-server не запустился: " + out.lines().filter { it.isNotBlank() }.takeLast(3).joinToString(" ").take(300))
        val port = m.groupValues[1].toInt()
        val key = Base64.decode(m.groupValues[2] + "==", Base64.DEFAULT)
        // Через WireGuard внутри приложения UDP идёт через ретранслятор туннеля; напрямую и через OpenVPN — сразу на сервер
        val remote = if (Connector.route(server.id)?.startsWith("через WireGuard") == true) {
            InetSocketAddress(InetAddress.getByName("127.0.0.1"), WgTunnels.relayUdp(server, server.host, port))
        } else withContext(Dispatchers.IO) { InetSocketAddress(InetAddress.getByName(server.host), port) }
        val s = MoshSession(remote, key, cols, rows)
        withContext(Dispatchers.IO) { s.start() }
        ConnLog.add(server.name, "mosh: UDP-сессия на порту $port")
        return s
    }
}

/** Одна сессия SSP. Сетевой поток принимает пакеты и по таймерам отправляет ввод, подтверждения и пульс. */
private class MoshSession(private val remote: InetSocketAddress, key: ByteArray, cols: Int, rows: Int) : ShellChannel {
    private val keyParam = KeyParameter(key)
    private val sock = DatagramSocket().apply { soTimeout = 20 }
    private val pipeOut = PipedOutputStream()
    override val input: InputStream = PipedInputStream(pipeOut, 512 * 1024)

    private val lock = Object()
    // Отправка: события пользователя с номерами состояний
    private val events = ArrayList<Pair<Long, ByteArray>>()
    private var localNum = 0L
    private var serverAcked = 0L
    private var seq = 0L
    private var instrId = 0L
    private var lastDataSend = 0L
    private var lastAnySend = 0L
    private var rto = 250L
    // Приём
    private var remoteNum = 0L
    private var remoteChangedAt = 0L
    private var ackedRemote = 0L
    private var lastRecv = 0L
    private var serverTs = -1
    private var serverTsAt = 0L
    private var fragId = -1L
    private val frags = HashMap<Int, ByteArray>()
    private var fragFinal = -1

    @Volatile private var closed = false
    @Volatile private var shuttingDown = false
    private var shutdownStarted = 0L
    @Volatile private var firstReply = false

    init {
        resizeEvent(cols, rows)
    }

    fun start() {
        thread(isDaemon = true, name = "mosh") { loop() }
        // Ждём ответа сервера: если UDP не проходит, честно говорим об этом, а не висим молча
        val until = System.currentTimeMillis() + 7000
        while (!firstReply && System.currentTimeMillis() < until && !closed) Thread.sleep(50)
        if (!firstReply) {
            close()
            throw IOException("mosh: сервер не отвечает по UDP (порт ${remote.port}). Откройте на сервере UDP 60000–61000 или выключите mosh в настройках сервера")
        }
    }

    // ---------- события пользователя ----------

    private fun resizeEvent(cols: Int, rows: Int) {
        // UserMessage.Instruction { resize(3) { width(5), height(6) } }
        val rs = Pb().varint(5, cols.toLong()).varint(6, rows.toLong()).bytes()
        addEvent(Pb().bytes(3, rs).bytes())
    }

    private fun addEvent(instruction: ByteArray) = synchronized(lock) {
        localNum++
        events += localNum to instruction
        lastDataSend = 0 // отправить как можно скорее
    }

    override fun write(bytes: ByteArray) {
        if (closed || shuttingDown || bytes.isEmpty()) return
        val ks = Pb().bytes(4, bytes).bytes()
        addEvent(Pb().bytes(2, ks).bytes())
    }

    override fun resize(cols: Int, rows: Int) {
        if (!closed && !shuttingDown) resizeEvent(cols, rows)
    }

    override fun close() {
        if (closed || shuttingDown) return
        // Сообщаем серверу о завершении и ждём подтверждения (до 2,5 с), чтобы mosh-server не остался висеть
        shutdownStarted = System.currentTimeMillis()
        shuttingDown = true
        runCatching { pipeOut.close() }
    }

    private fun finish() {
        closed = true
        runCatching { sock.close() }
        runCatching { pipeOut.close() }
    }

    // ---------- сетевой цикл ----------

    private fun loop() {
        val buf = ByteArray(2048)
        val pkt = DatagramPacket(buf, buf.size)
        while (!closed) {
            try {
                sock.receive(pkt)
                handle(buf.copyOf(pkt.length))
            } catch (_: SocketTimeoutException) {
            } catch (e: Exception) {
                if (closed) break
            }
            try {
                tick()
            } catch (_: Exception) {
                if (closed) break
            }
        }
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        if (shuttingDown) {
            if (now - shutdownStarted > 2500) finish()
            else if (now - lastAnySend >= 150) sendInstruction(shutdown = true)
            return
        }
        val pending: Boolean
        val needAck: Boolean
        synchronized(lock) {
            pending = events.any { it.first > serverAcked }
            needAck = remoteNum != ackedRemote && now - remoteChangedAt >= 20
        }
        when {
            pending && now - lastDataSend >= rto -> {
                sendInstruction()
                if (lastDataSend != 0L) rto = (rto * 2).coerceAtMost(1000)
                lastDataSend = now
            }
            needAck -> sendInstruction()
            now - lastAnySend >= 3000 -> sendInstruction() // пульс: сервер видит, что мы живы, и узнаёт новый адрес при роуминге
        }
    }

    private fun sendInstruction(shutdown: Boolean = false) {
        val now = System.currentTimeMillis()
        val instr: ByteArray
        synchronized(lock) {
            val diff = Pb()
            events.filter { it.first > serverAcked }.forEach { diff.bytes(1, it.second) }
            val ins = Pb().varint(1, 2).varint(2, serverAcked).varint(3, if (shutdown) -1L else localNum)
                .varint(4, remoteNum).varint(5, serverAcked)
            val d = diff.bytes()
            if (d.isNotEmpty()) ins.bytes(6, d)
            instr = ins.bytes()
            ackedRemote = remoteNum
        }
        val compressed = Deflater().run {
            setInput(instr); finish()
            val out = ByteArrayOutputStream()
            val b = ByteArray(4096)
            while (!finished()) out.write(b, 0, deflate(b))
            end(); out.toByteArray()
        }
        val id = instrId++
        val chunk = 1200
        val parts = (compressed.size + chunk - 1) / chunk
        for (i in 0 until maxOf(parts, 1)) {
            val data = compressed.copyOfRange(i * chunk, minOf(compressed.size, (i + 1) * chunk))
            val frag = ByteBuffer.allocate(10 + data.size).putLong(id).putShort(((if (i == maxOf(parts, 1) - 1) 0x8000 else 0) or i).toShort()).put(data).array()
            val ts = (now and 0xFFFF).toInt()
            val reply = if (serverTs >= 0 && now - serverTsAt < 1000) ((serverTs + (now - serverTsAt)) and 0xFFFF).toInt() else 0xFFFF
            val plain = ByteBuffer.allocate(4 + frag.size).putShort(ts.toShort()).putShort(reply.toShort()).put(frag).array()
            val wire = seal(seq++, plain)
            sock.send(DatagramPacket(wire, wire.size, remote))
        }
        lastAnySend = now
    }

    private fun handle(packet: ByteArray) {
        val plain = open(packet) ?: return
        val now = System.currentTimeMillis()
        lastRecv = now
        val bb = ByteBuffer.wrap(plain)
        serverTs = bb.short.toInt() and 0xFFFF
        serverTsAt = now
        bb.short // timestamp_reply — для оценки RTT, нам не нужен
        if (bb.remaining() < 10) return
        val id = bb.long
        val fn = bb.short.toInt() and 0xFFFF
        val data = ByteArray(bb.remaining()).also { bb.get(it) }
        if (id != fragId) { fragId = id; frags.clear(); fragFinal = -1 }
        val num = fn and 0x7FFF
        frags[num] = data
        if (fn and 0x8000 != 0) fragFinal = num
        if (fragFinal < 0 || (0..fragFinal).any { it !in frags }) return
        val whole = ByteArrayOutputStream().also { o -> (0..fragFinal).forEach { o.write(frags[it]!!) } }.toByteArray()
        frags.clear(); fragFinal = -1; fragId = -1
        val raw = Inflater().run {
            setInput(whole)
            val out = ByteArrayOutputStream()
            val b = ByteArray(8192)
            while (!finished()) { val n = inflate(b); if (n == 0 && (needsInput() || needsDictionary())) break; out.write(b, 0, n) }
            end(); out.toByteArray()
        }
        instruction(Pb.parse(raw))
    }

    private fun instruction(f: Map<Int, List<Any>>) {
        firstReply = true
        val old = (f[2]?.firstOrNull() as? Long) ?: 0L
        val new = (f[3]?.firstOrNull() as? Long) ?: 0L
        val ack = (f[4]?.firstOrNull() as? Long) ?: 0L
        val diff = f[6]?.firstOrNull() as? ByteArray
        if (shuttingDown) { if (ack == -1L) finish(); return }
        synchronized(lock) {
            if (ack > serverAcked && ack <= localNum) {
                serverAcked = ack
                events.removeAll { it.first <= ack }
                rto = 250
            }
        }
        if (new == -1L) { // сервер завершил сессию (оболочка вышла)
            synchronized(lock) { remoteNum = -1L; remoteChangedAt = 0 }
            runCatching { sendInstruction() }
            finish()
            return
        }
        // Применяем только diff от нашего текущего состояния; остальное сервер пришлёт заново, когда увидит подтверждение
        if (new == remoteNum) return // пульс или повтор — уже есть
        if (new < remoteNum || old != remoteNum) {
            synchronized(lock) { remoteChangedAt = 0; ackedRemote = -2 } // переподтвердить своё состояние
            return
        }
        if (diff != null && diff.isNotEmpty()) {
            val host = Pb.parse(diff)
            host[1]?.forEach { ins ->
                val i = Pb.parse(ins as ByteArray)
                (i[2]?.firstOrNull() as? ByteArray)?.let { hb -> (Pb.parse(hb)[4]?.firstOrNull() as? ByteArray)?.let { s -> runCatching { pipeOut.write(s); pipeOut.flush() } } }
            }
        }
        synchronized(lock) {
            remoteNum = new
            remoteChangedAt = System.currentTimeMillis()
        }
    }

    // ---------- шифрование: AES-128-OCB, nonce = 4 нулевых байта + направление|номер ----------

    private fun cipher(encrypt: Boolean, tail: ByteArray) = OCBBlockCipher(AESEngine.newInstance(), AESEngine.newInstance()).apply {
        init(encrypt, AEADParameters(keyParam, 128, ByteArray(4) + tail))
    }

    private fun seal(n: Long, plain: ByteArray): ByteArray {
        val tail = ByteBuffer.allocate(8).putLong(n and Long.MAX_VALUE).array() // клиент → сервер: старший бит 0
        val c = cipher(true, tail)
        val out = ByteArray(c.getOutputSize(plain.size))
        var len = c.processBytes(plain, 0, plain.size, out, 0)
        len += c.doFinal(out, len)
        return tail + out.copyOf(len)
    }

    private fun open(pkt: ByteArray): ByteArray? {
        if (pkt.size < 8 + 16 + 4) return null
        val tail = pkt.copyOfRange(0, 8)
        if (tail[0].toInt() and 0x80 == 0) return null // не от сервера
        return runCatching {
            val c = cipher(false, tail)
            val out = ByteArray(c.getOutputSize(pkt.size - 8))
            var len = c.processBytes(pkt, 8, pkt.size - 8, out, 0)
            len += c.doFinal(out, len)
            out.copyOf(len)
        }.getOrNull()
    }
}

/** Минимальный protobuf: запись varint/bytes и разбор в карту «номер поля → значения». */
private class Pb {
    private val out = ByteArrayOutputStream()

    private fun raw(v: Long) {
        var x = v
        while (true) {
            if (x and 0x7FL.inv() == 0L) { out.write(x.toInt()); return }
            out.write(((x and 0x7F) or 0x80).toInt())
            x = x ushr 7
        }
    }

    fun varint(field: Int, v: Long) = apply { raw((field shl 3).toLong()); raw(v) }
    fun bytes(field: Int, b: ByteArray) = apply { raw(((field shl 3) or 2).toLong()); raw(b.size.toLong()); out.write(b) }
    fun bytes(): ByteArray = out.toByteArray()

    companion object {
        fun parse(b: ByteArray): Map<Int, List<Any>> {
            val m = HashMap<Int, MutableList<Any>>()
            var i = 0
            fun rd(): Long {
                var r = 0L
                var s = 0
                while (i < b.size) {
                    val x = b[i++].toInt() and 0xFF
                    r = r or ((x and 0x7F).toLong() shl s)
                    if (x and 0x80 == 0) return r
                    s += 7
                }
                return r
            }
            while (i < b.size) {
                val tag = rd()
                val field = (tag ushr 3).toInt()
                when ((tag and 7).toInt()) {
                    0 -> m.getOrPut(field) { mutableListOf() } += rd()
                    2 -> { val n = rd().toInt(); if (n < 0 || i + n > b.size) return m; m.getOrPut(field) { mutableListOf() } += b.copyOfRange(i, i + n); i += n }
                    1 -> i += 8
                    5 -> i += 4
                    else -> return m
                }
            }
            return m
        }
    }
}
