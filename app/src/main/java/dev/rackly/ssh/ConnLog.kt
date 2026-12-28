package dev.rackly.ssh

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Журнал подключений: открытия/обрывы SSH, VPN, ошибки — чтобы было видно, почему отвалилось.
 * Хранит последние 400 строк (и в файле, чтобы пережить перезапуск).
 */
object ConnLog {
    private const val MAX = 400
    private var file: File? = null
    private val lines = ArrayDeque<String>()
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version
    private val fmt = SimpleDateFormat("dd.MM HH:mm:ss", Locale.US)

    fun init(ctx: Context) {
        val f = File(ctx.filesDir, "connection.log")
        file = f
        runCatching { f.readLines().takeLast(MAX).forEach { lines.addLast(it) } }
    }

    fun add(server: String?, event: String) {
        val line = fmt.format(Date()) + (if (server != null) " [$server]" else "") + " " + event.replace('\n', ' ')
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > MAX) lines.removeFirst()
            if (lines.size % 50 == 0) runCatching { file?.writeText(lines.joinToString("\n") + "\n") }
            else runCatching { file?.appendText(line + "\n") }
        }
        _version.value++
    }

    fun text(): String = synchronized(lines) { lines.joinToString("\n") }

    fun clear() {
        synchronized(lines) {
            lines.clear()
            runCatching { file?.writeText("") }
        }
        _version.value++
    }
}
