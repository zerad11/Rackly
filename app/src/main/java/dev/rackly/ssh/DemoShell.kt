package dev.rackly.ssh

import java.io.InputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Демо-оболочка: эхо, правка строки, ответы как у демо-сервера. Для проверки терминала без сервера. */
class DemoShell : ShellChannel {
    private val stream = QueueInputStream()
    override val input: InputStream = stream
    private val line = StringBuilder()
    private var esc = false

    init {
        emit(
            "\u001b[1mДемо-терминал Rackly\u001b[0m — без настоящего сервера.\r\n" +
                "Попробуйте: uptime, df -h, free -h, kubectl get pods, docker ps, clear\r\n\r\n" + PROMPT
        )
    }

    private fun emit(s: String) = stream.push(s.toByteArray())

    @Synchronized
    override fun write(bytes: ByteArray) {
        for (ch in String(bytes)) {
            if (esc) {
                if (ch.isLetter() || ch == '~') esc = false
                continue
            }
            when (ch) {
                '\u001b' -> esc = true
                '\r', '\n' -> {
                    emit("\r\n")
                    val cmd = line.toString().trim()
                    line.clear()
                    when {
                        cmd.isEmpty() -> {}
                        cmd == "clear" -> emit("\u001b[2J\u001b[H")
                        cmd == "exit" -> { emit("logout\r\n"); stream.closed = true; return }
                        else -> emit(Demo.exec(cmd).output.replace("\n", "\r\n") + "\r\n")
                    }
                    emit(PROMPT)
                }
                '\u007f', '\b' -> if (line.isNotEmpty()) {
                    line.deleteCharAt(line.length - 1)
                    emit("\b \b")
                }
                '\u0003' -> { line.clear(); emit("^C\r\n$PROMPT") }
                '\u0004' -> if (line.isEmpty()) { emit("logout\r\n"); stream.closed = true; return }
                '\t' -> {}
                else -> if (ch >= ' ') {
                    line.append(ch)
                    emit(ch.toString())
                }
            }
        }
    }

    override fun resize(cols: Int, rows: Int) {}

    override fun close() {
        stream.closed = true
    }

    private companion object {
        const val PROMPT = "\u001b[32mdemo@demo-node-1\u001b[0m:\u001b[34m~\u001b[0m$ "
    }
}

/** InputStream, в который можно дописывать данные из другого потока. */
class QueueInputStream : InputStream() {
    private val queue = LinkedBlockingQueue<ByteArray>()
    private var cur: ByteArray? = null
    private var pos = 0

    @Volatile
    var closed = false

    /** Если задано — после конца данных чтение бросит ошибку с этим текстом, а не вернёт -1. */
    @Volatile
    var error: String? = null

    fun push(b: ByteArray) {
        queue.put(b)
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        while (true) {
            val c = cur
            if (c != null && pos < c.size) {
                val n = minOf(len, c.size - pos)
                System.arraycopy(c, pos, b, off, n)
                pos += n
                return n
            }
            if (closed && queue.isEmpty()) {
                error?.let { throw java.io.IOException(it) }
                return -1
            }
            cur = queue.poll(200, TimeUnit.MILLISECONDS)
            pos = 0
        }
    }
}
