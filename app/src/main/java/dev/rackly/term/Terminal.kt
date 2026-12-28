package dev.rackly.term

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import dev.rackly.target.Target
import dev.rackly.ssh.ShellChannel
import dev.rackly.ssh.VpnPermissionNeeded
import dev.rackly.ssh.chain
import dev.rackly.ssh.describeError
import dev.rackly.ssh.ConnLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.concurrent.thread

sealed interface TermStatus {
    data object Idle : TermStatus
    data object Connecting : TermStatus
    data object Connected : TermStatus
    data class Closed(val message: String) : TermStatus
    data class Failed(val message: String, val vpnIntent: Intent?) : TermStatus
}

/**
 * Терминальная сессия сервера. Живёт отдельно от экрана: при переключении вкладок
 * или выходе к списку серверов оболочка продолжает работать, а экран просто
 * перерисовывает накопленный вывод.
 */
class TermSession(val target: Target) {
    private val _status = MutableStateFlow<TermStatus>(TermStatus.Idle)
    val status: StateFlow<TermStatus> = _status

    private val chunks = ArrayDeque<ByteArray>()
    private var size = 0
    private var total = 0L

    @Volatile
    private var channel: ShellChannel? = null
    private val writer = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Получатель вывода (экран терминала): кусок и номер последнего байта. Вызывается в главном потоке. */
    var sink: ((ByteArray, Long) -> Unit)? = null

    var cols = 80
        private set
    var rows = 24
        private set

    /** Весь накопленный вывод и номер последнего байта — чтобы новый экран показал историю. */
    fun snapshot(): Pair<ByteArray, Long> = synchronized(chunks) {
        val out = ByteArrayOutputStream(size)
        chunks.forEach { out.write(it) }
        out.toByteArray() to total
    }

    @Volatile
    private var userClosed = false
    private var appCtx: Context? = null
    private val reconnects = ArrayDeque<Long>()

    suspend fun connect(ctx: Context) {
        userClosed = false
        appCtx = ctx.applicationContext
        val st = _status.value
        if (st is TermStatus.Connecting || st is TermStatus.Connected) return
        if (st is TermStatus.Closed || st is TermStatus.Failed) append("\r\n\u001b[2m--- подключение ---\u001b[0m\r\n".toByteArray())
        _status.value = TermStatus.Connecting
        try {
            val ch = target.shell(ctx.applicationContext, cols, rows)
            channel = ch
            _status.value = TermStatus.Connected
            thread(isDaemon = true, name = "term-reader") { readLoop(ch) }
        } catch (e: CancellationException) {
            _status.value = TermStatus.Idle
            throw e
        } catch (e: Exception) {
            _status.value = TermStatus.Failed(
                describeError(e),
                e.chain().filterIsInstance<VpnPermissionNeeded>().firstOrNull()?.intent,
            )
        }
    }

    private fun readLoop(ch: ShellChannel) {
        val buf = ByteArray(16 * 1024)
        try {
            while (true) {
                val n = ch.input.read(buf)
                if (n < 0) break
                if (n > 0) append(buf.copyOf(n))
            }
        } catch (_: Exception) {
        }
        if (channel === ch) {
            channel = null
            val now = System.currentTimeMillis()
            while (reconnects.isNotEmpty() && now - reconnects.first() > 120_000) reconnects.removeFirst()
            val ctx = appCtx
            if (!userClosed && ctx != null && reconnects.size < 3) {
                // Оборвалось само (сеть, VPN) — переподключаемся, история экрана сохраняется
                reconnects.addLast(now)
                ConnLog.add(target.name, "Терминал: сессия оборвалась, переподключаюсь")
                _status.value = TermStatus.Closed("Соединение оборвалось — переподключаюсь…")
                main.postDelayed({ scope.launch { connect(ctx) } }, 2000)
            } else {
                _status.value = TermStatus.Closed("Сессия завершена")
            }
        }
    }

    private fun append(chunk: ByteArray) {
        val end = synchronized(chunks) {
            chunks.addLast(chunk)
            size += chunk.size
            total += chunk.size
            while (size > HISTORY_BYTES && chunks.size > 1) size -= chunks.removeFirst().size
            total
        }
        main.post { sink?.invoke(chunk, end) }
    }

    fun send(text: String) {
        track(text)
        sendBytes(text.toByteArray())
    }

    // ---- строка ввода: для истории команд и подсказок путей ----
    private val line = StringBuilder()
    @Volatile private var lineDirty = false

    /** Текущая набираемая строка, если её удалось отследить (без стрелок и вставок из истории оболочки). */
    fun currentLine(): String? = synchronized(line) { if (lineDirty) null else line.toString() }

    private fun track(text: String) = synchronized(line) {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\r' || c == '\n' -> {
                    val cmd = line.toString().trim()
                    if (!lineDirty && cmd.isNotEmpty()) TermHistory.add(appCtx, target.id, cmd)
                    line.clear(); lineDirty = false
                }
                c == '\u007f' || c == '\b' -> if (line.isNotEmpty()) line.setLength(line.length - 1)
                c == '\u0015' || c == '\u0003' -> { line.clear(); lineDirty = false } // Ctrl+U, Ctrl+C
                c == '\u001b' -> { lineDirty = true; break } // стрелки, Alt — дальше строку не знаем
                c == '\t' -> lineDirty = true // дополнение оболочки меняет строку
                c < ' ' -> lineDirty = true
                else -> line.append(c)
            }
            i++
        }
    }

    fun sendBytes(bytes: ByteArray) {
        val ch = channel ?: return
        writer.execute { runCatching { ch.write(bytes) } }
    }

    fun resize(c: Int, r: Int) {
        if (c <= 0 || r <= 0 || (c == cols && r == rows)) return
        cols = c
        rows = r
        val ch = channel ?: return
        writer.execute { ch.resize(c, r) }
    }

    fun close() {
        userClosed = true
        val ch = channel
        channel = null
        _status.value = TermStatus.Closed("Сессия закрыта")
        if (ch != null) writer.execute { ch.close() }
    }

    private companion object {
        const val HISTORY_BYTES = 256 * 1024
    }
}

object Terminals {
    private val sessions = HashMap<String, TermSession>()

    private fun key(targetId: String, index: Int) = if (index == 0) targetId else "$targetId#$index"

    /** Сессия цели (index — вкладка терминала); если настройки цели поменялись — старая закрывается. */
    fun get(target: Target, index: Int = 0): TermSession = synchronized(sessions) {
        val k = key(target.id, index)
        val cur = sessions[k]
        if (cur != null && cur.target == target) return cur
        cur?.close()
        TermSession(target).also { sessions[k] = it }
    }

    /** Открытые вкладки терминала цели. */
    fun indices(targetId: String): List<Int> = synchronized(sessions) {
        sessions.keys.mapNotNull { k -> if (k == targetId) 0 else if (k.startsWith("$targetId#")) k.substringAfter('#').toIntOrNull() else null }.sorted()
    }

    fun close(target: Target, index: Int) = synchronized(sessions) { sessions.remove(key(target.id, index))?.close() }

    /** Имена целей с живым терминалом (для уведомления «Подключено»). */
    fun openNames(): List<String> = synchronized(sessions) {
        sessions.values.filter { it.status.value is TermStatus.Connected || it.status.value is TermStatus.Connecting }.map { it.target.name }
    }

    /** Есть живая терминальная сессия этого сервера. */
    fun isOpen(serverId: String): Boolean = synchronized(sessions) {
        sessions.filterKeys { it == serverId || it.startsWith("$serverId#") }.values
            .any { s -> s.status.value.let { it is TermStatus.Connected || it is TermStatus.Connecting } }
    }

    fun close(serverId: String) = synchronized(sessions) {
        sessions.keys.filter { it == serverId || it.startsWith("$serverId#") }.forEach { sessions.remove(it)?.close() }
    }

    fun closeAll() = synchronized(sessions) {
        sessions.values.forEach { it.close() }
        sessions.clear()
    }
}


/** История команд терминала по серверам (на телефоне, последние 300). */
object TermHistory {
    private const val MAX = 300

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("term_history", Context.MODE_PRIVATE)

    fun list(ctx: Context, targetId: String): List<String> =
        runCatching { org.json.JSONArray(prefs(ctx).getString(targetId, "[]")) }.getOrNull()
            ?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty()

    fun add(ctx: Context?, targetId: String, cmd: String) {
        if (ctx == null || cmd.length > 2000) return
        val cur = list(ctx, targetId).filter { it != cmd } + cmd
        prefs(ctx).edit().putString(targetId, org.json.JSONArray(cur.takeLast(MAX)).toString()).apply()
    }

    fun remove(ctx: Context, targetId: String, cmd: String) {
        prefs(ctx).edit().putString(targetId, org.json.JSONArray(list(ctx, targetId).filter { it != cmd }).toString()).apply()
    }

    fun clear(ctx: Context, targetId: String) = prefs(ctx).edit().remove(targetId).apply()
}
