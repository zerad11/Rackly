package dev.rackly.vnc

import dev.rackly.ssh.RawChannel
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/** Изменённая область кадра (объединение прямоугольников). */
class DirtyRect {
    var left = 0; var top = 0; var right = 0; var bottom = 0
    val isEmpty get() = right <= left || bottom <= top

    fun add(x: Int, y: Int, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        if (isEmpty) {
            left = x; top = y; right = x + w; bottom = y + h
        } else {
            left = minOf(left, x); top = minOf(top, y)
            right = maxOf(right, x + w); bottom = maxOf(bottom, y + h)
        }
    }

    fun clear() {
        left = 0; top = 0; right = 0; bottom = 0
    }
}

/** Источник картинки для VNC-экрана: настоящий сервер или демо. */
interface VncSource {
    val width: Int
    val height: Int
    val name: String
    /** Кадр 0xAARRGGBB, width*height; менять и читать — под [lock]. */
    val fb: IntArray
    val dirty: DirtyRect
    val lock: Any

    /** Блокирующий цикл приёма обновлений. */
    fun run(onUpdate: () -> Unit, onResize: () -> Unit)
    fun pointer(x: Int, y: Int, mask: Int)
    fun key(keysym: Int, down: Boolean)
    fun close()
}

/**
 * Клиент VNC (RFB 3.3–3.8). Без пароля или с VNC-паролем; кодировки ZRLE, CopyRect, Raw, смена размера.
 * Работает поверх любого потока — у нас это канал через SSH до 127.0.0.1:5900 на сервере.
 */
class RfbClient(private val channel: RawChannel, private val password: String) : VncSource {
    private val inp = DataInputStream(BufferedInputStream(channel.input, 128 * 1024))
    private val out = channel.output
    private val queue = LinkedBlockingQueue<ByteArray>()

    @Volatile
    private var closed = false

    private var w0 = 0
    private var h0 = 0
    private var name0 = ""
    @Volatile
    private var fb0 = IntArray(0)
    override val width get() = w0
    override val height get() = h0
    override val name get() = name0
    override val fb get() = fb0
    override val dirty = DirtyRect()
    override val lock = Any()

    private val inflater = Inflater()
    private var zin = ByteArray(64 * 1024)
    private var zout = ByteArray(256 * 1024)
    private var raw = ByteArray(64 * 1024)
    private val scratch = ByteArray(8192)

    fun handshake() {
        val ver = ByteArray(12).also { inp.readFully(it) }
        val v = String(ver, Charsets.US_ASCII)
        if (!v.startsWith("RFB ")) throw IOException("По этому порту отвечает не VNC-сервер")
        val major = v.substring(4, 7).toIntOrNull() ?: 3
        val minor = v.substring(8, 11).toIntOrNull() ?: 3
        val use = when {
            major > 3 || minor >= 8 -> 8
            minor >= 7 -> 7
            else -> 3
        }
        writeNow("RFB 003.00$use\n".toByteArray())

        val sec: Int
        if (use >= 7) {
            val n = inp.readUnsignedByte()
            if (n == 0) throw IOException("VNC отказал: " + readString())
            val types = ByteArray(n).also { inp.readFully(it) }.map { it.toInt() and 0xff }
            sec = when {
                2 in types && password.isNotEmpty() -> 2
                1 in types -> 1
                2 in types -> 2
                else -> throw IOException("Неподдерживаемая защита VNC $types. Нужен режим без пароля или с обычным VNC-паролем.")
            }
            writeNow(byteArrayOf(sec.toByte()))
        } else {
            sec = inp.readInt()
            if (sec == 0) throw IOException("VNC отказал: " + readString())
            if (sec != 1 && sec != 2) throw IOException("Неподдерживаемая защита VNC: $sec")
        }
        if (sec == 2) {
            if (password.isEmpty()) throw IOException("VNC просит пароль — укажите его в настройках сервера.")
            val challenge = ByteArray(16).also { inp.readFully(it) }
            writeNow(vncAuth(password, challenge))
        }
        if (sec == 2 || use >= 8) {
            if (inp.readInt() != 0) {
                throw IOException(if (use >= 8) "Вход в VNC не удался: " + readString() else "Неверный VNC-пароль")
            }
        }

        writeNow(byteArrayOf(1)) // shared: не выкидывать других зрителей
        w0 = inp.readUnsignedShort()
        h0 = inp.readUnsignedShort()
        skipFully(16) // формат пикселей сервера — зададим свой
        name0 = String(ByteArray(inp.readInt()).also { inp.readFully(it) })
        fb0 = IntArray(w0 * h0)

        // 32 бита, глубина 24, little-endian, true colour: байты B,G,R,X → 0x00RRGGBB
        writeNow(ByteBuffer.allocate(20).apply {
            put(0.toByte()); put(0.toByte()); put(0.toByte()); put(0.toByte())
            put(32.toByte()); put(24.toByte()); put(0.toByte()); put(1.toByte())
            putShort(255.toShort()); putShort(255.toShort()); putShort(255.toShort())
            put(16.toByte()); put(8.toByte()); put(0.toByte())
            put(0.toByte()); put(0.toByte()); put(0.toByte())
        }.array())
        val encodings = intArrayOf(ENC_ZRLE, ENC_COPYRECT, ENC_RAW, ENC_DESKTOP_SIZE)
        writeNow(ByteBuffer.allocate(4 + 4 * encodings.size).apply {
            put(2.toByte()); put(0.toByte()); putShort(encodings.size.toShort())
            encodings.forEach { putInt(it) }
        }.array())
        thread(isDaemon = true, name = "vnc-send") { sendLoop() }
        requestUpdate(incremental = false)
    }

    override fun run(onUpdate: () -> Unit, onResize: () -> Unit) {
        while (!closed) {
            when (val type = inp.readUnsignedByte()) {
                0 -> {
                    readUpdate(onResize)
                    onUpdate()
                    requestUpdate(incremental = true)
                }
                1 -> { // палитра — не используем
                    skipFully(3)
                    skipFully(inp.readUnsignedShort() * 6)
                }
                2 -> {} // звонок
                3 -> { // буфер обмена сервера
                    skipFully(3)
                    skipFully(inp.readInt())
                }
                else -> throw IOException("Неизвестное сообщение VNC: $type")
            }
        }
    }

    private fun readUpdate(onResize: () -> Unit) {
        skipFully(1)
        val n = inp.readUnsignedShort()
        repeat(n) {
            val x = inp.readUnsignedShort()
            val y = inp.readUnsignedShort()
            val w = inp.readUnsignedShort()
            val h = inp.readUnsignedShort()
            when (val enc = inp.readInt()) {
                ENC_RAW -> readRaw(x, y, w, h)
                ENC_COPYRECT -> copyRect(inp.readUnsignedShort(), inp.readUnsignedShort(), x, y, w, h)
                ENC_ZRLE -> readZrle(x, y, w, h)
                ENC_DESKTOP_SIZE -> {
                    synchronized(lock) {
                        w0 = w
                        h0 = h
                        fb0 = IntArray(w * h)
                        dirty.clear()
                        dirty.add(0, 0, w, h)
                    }
                    onResize()
                }
                else -> throw IOException("Неподдерживаемая кодировка VNC: $enc")
            }
        }
    }

    private fun check(x: Int, y: Int, w: Int, h: Int) {
        if (x + w > width || y + h > height) throw IOException("VNC прислал прямоугольник за пределами экрана")
    }

    private fun readRaw(x: Int, y: Int, w: Int, h: Int) {
        check(x, y, w, h)
        val len = w * h * 4
        if (raw.size < len) raw = ByteArray(len)
        inp.readFully(raw, 0, len)
        synchronized(lock) {
            val fb = fb0 // локальные копии: быстрее в горячих циклах
            val width = w0
            var p = 0
            for (row in 0 until h) {
                var o = (y + row) * width + x
                repeat(w) {
                    fb[o++] = OPAQUE or ((raw[p + 2].toInt() and 0xff) shl 16) or
                        ((raw[p + 1].toInt() and 0xff) shl 8) or (raw[p].toInt() and 0xff)
                    p += 4
                }
            }
            dirty.add(x, y, w, h)
        }
    }

    private fun copyRect(sx: Int, sy: Int, x: Int, y: Int, w: Int, h: Int) {
        check(x, y, w, h)
        check(sx, sy, w, h)
        synchronized(lock) {
            val fb = fb0 // локальные копии: быстрее в горячих циклах
            val width = w0
            val tmp = IntArray(w * h)
            for (r in 0 until h) System.arraycopy(fb, (sy + r) * width + sx, tmp, r * w, w)
            for (r in 0 until h) System.arraycopy(tmp, r * w, fb, (y + r) * width + x, w)
            dirty.add(x, y, w, h)
        }
    }

    /** ZRLE: zlib-поток (один на всё соединение) с тайлами 64×64. */
    private fun readZrle(x: Int, y: Int, w: Int, h: Int) {
        check(x, y, w, h)
        val len = inp.readInt()
        if (zin.size < len) zin = ByteArray(len)
        inp.readFully(zin, 0, len)
        inflater.setInput(zin, 0, len)
        var n = 0
        while (true) {
            if (n == zout.size) zout = zout.copyOf(zout.size * 2)
            val got = inflater.inflate(zout, n, zout.size - n)
            n += got
            if (got == 0 && (inflater.needsInput() || inflater.finished() || inflater.needsDictionary())) break
        }
        val z = zout
        var p = 0
        fun cpix(i: Int) = OPAQUE or ((z[i + 2].toInt() and 0xff) shl 16) or ((z[i + 1].toInt() and 0xff) shl 8) or (z[i].toInt() and 0xff)
        fun runLength(): Int {
            var run = 1
            var b: Int
            do {
                b = z[p++].toInt() and 0xff
                run += b
            } while (b == 255)
            return run
        }

        synchronized(lock) {
            val fb = fb0 // локальные копии: быстрее в горячих циклах
            val width = w0
            var ty = y
            while (ty < y + h) {
                val th = minOf(64, y + h - ty)
                var tx = x
                while (tx < x + w) {
                    val tw = minOf(64, x + w - tx)
                    val total = tw * th
                    val sub = z[p++].toInt() and 0xff
                    when {
                        sub == 0 -> for (r in 0 until th) {
                            var o = (ty + r) * width + tx
                            repeat(tw) { fb[o++] = cpix(p); p += 3 }
                        }
                        sub == 1 -> {
                            val c = cpix(p); p += 3
                            for (r in 0 until th) java.util.Arrays.fill(fb, (ty + r) * width + tx, (ty + r) * width + tx + tw, c)
                        }
                        sub in 2..16 -> {
                            val pal = IntArray(sub) { cpix(p + it * 3) }
                            p += sub * 3
                            val bits = if (sub == 2) 1 else if (sub <= 4) 2 else 4
                            val mask = (1 shl bits) - 1
                            for (r in 0 until th) {
                                var o = (ty + r) * width + tx
                                var bitPos = 0
                                var byte = 0
                                repeat(tw) {
                                    if (bitPos == 0) { byte = z[p++].toInt() and 0xff; bitPos = 8 }
                                    bitPos -= bits
                                    fb[o++] = pal[(byte shr bitPos) and mask]
                                }
                            }
                        }
                        sub == 128 -> {
                            var i = 0
                            while (i < total) {
                                val c = cpix(p); p += 3
                                val run = runLength()
                                repeat(run) {
                                    if (i < total) fb[(ty + i / tw) * width + tx + i % tw] = c
                                    i++
                                }
                            }
                        }
                        sub >= 130 -> {
                            val pal = IntArray(sub - 128) { cpix(p + it * 3) }
                            p += (sub - 128) * 3
                            var i = 0
                            while (i < total) {
                                val idx = z[p++].toInt() and 0xff
                                val run = if (idx and 128 != 0) runLength() else 1
                                val c = pal[idx and 127]
                                repeat(run) {
                                    if (i < total) fb[(ty + i / tw) * width + tx + i % tw] = c
                                    i++
                                }
                            }
                        }
                        else -> throw IOException("ZRLE: неизвестная подкодировка $sub")
                    }
                    tx += 64
                }
                ty += 64
            }
            dirty.add(x, y, w, h)
        }
    }

    private fun requestUpdate(incremental: Boolean) {
        queue.put(ByteBuffer.allocate(10).apply {
            put(3.toByte()); put((if (incremental) 1 else 0).toByte())
            putShort(0.toShort()); putShort(0.toShort())
            putShort(width.toShort()); putShort(height.toShort())
        }.array())
    }

    override fun pointer(x: Int, y: Int, mask: Int) {
        queue.put(ByteBuffer.allocate(6).apply {
            put(5.toByte()); put(mask.toByte()); putShort(x.toShort()); putShort(y.toShort())
        }.array())
    }

    override fun key(keysym: Int, down: Boolean) {
        queue.put(ByteBuffer.allocate(8).apply {
            put(4.toByte()); put((if (down) 1 else 0).toByte()); putShort(0.toShort()); putInt(keysym)
        }.array())
    }

    private fun sendLoop() {
        try {
            while (!closed) {
                val msg = queue.poll(1, TimeUnit.SECONDS) ?: continue
                synchronized(out) {
                    out.write(msg)
                    out.flush()
                }
            }
        } catch (_: Exception) {
            closed = true
        }
    }

    private fun writeNow(b: ByteArray) = synchronized(out) {
        out.write(b)
        out.flush()
    }

    private fun readString(): String {
        val len = inp.readInt().coerceIn(0, 4096)
        return String(ByteArray(len).also { inp.readFully(it) })
    }

    private fun skipFully(n: Int) {
        var left = n
        while (left > 0) {
            val r = inp.read(scratch, 0, minOf(left, scratch.size))
            if (r < 0) throw IOException("VNC: соединение оборвалось")
            left -= r
        }
    }

    override fun close() {
        closed = true
        channel.close()
        runCatching { inflater.end() }
    }

    private companion object {
        const val OPAQUE = 0xFF000000.toInt()
        const val ENC_RAW = 0
        const val ENC_COPYRECT = 1
        const val ENC_ZRLE = 16
        const val ENC_DESKTOP_SIZE = -223

        /** VNC Authentication: DES(challenge) ключом из пароля с перевёрнутыми битами. */
        fun vncAuth(password: String, challenge: ByteArray): ByteArray {
            val pw = password.toByteArray(Charsets.ISO_8859_1)
            val key = ByteArray(8) { i ->
                val b = if (i < pw.size) pw[i].toInt() and 0xff else 0
                (Integer.reverse(b) ushr 24).toByte()
            }
            val des = Cipher.getInstance("DES/ECB/NoPadding")
            des.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "DES"))
            return des.doFinal(challenge)
        }
    }
}
