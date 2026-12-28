package dev.rackly.vnc

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.rackly.data.Server
import dev.rackly.ssh.Connector
import dev.rackly.ssh.VpnPermissionNeeded
import dev.rackly.ssh.chain
import dev.rackly.ssh.describeError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Одна VNC-сессия на всё приложение — её можно смотреть во вкладке, в мини-окне поверх
 * других экранов и в режиме «картинка в картинке», когда приложение свёрнуто.
 */
object Vnc {
    sealed interface Status {
        data object Idle : Status
        data object Connecting : Status
        data class Connected(val name: String) : Status
        data class Failed(val message: String, val vpnIntent: Intent?) : Status
    }

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status

    private val _frame = MutableStateFlow(0)
    /** Номер кадра — меняется после каждого обновления картинки. */
    val frame: StateFlow<Int> = _frame

    private val _bitmap = MutableStateFlow<Bitmap?>(null)
    val bitmap: StateFlow<Bitmap?> = _bitmap

    private val _serverId = MutableStateFlow<String?>(null)
    val serverId: StateFlow<String?> = _serverId
    var serverName = ""
        private set

    /** Вкладка VNC сейчас на экране — мини-окно не нужно. */
    var onScreen by mutableStateOf(false)

    @Volatile
    private var source: VncSource? = null
    @Volatile
    private var generation = 0
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val copyPending = AtomicBoolean(false)

    val isConnected: Boolean get() = _status.value is Status.Connected

    fun connect(ctx: Context, target: dev.rackly.target.Target, port: Int = target.vncPort, password: String = target.vncPassword) {
        disconnect()
        val gen = generation
        _serverId.value = target.id
        serverName = target.name
        _status.value = Status.Connecting
        scope.launch {
            var src: VncSource? = null
            try {
                val created: VncSource = if (target.isDemo) DemoVnc() else {
                    val ch = target.direct(ctx.applicationContext, "127.0.0.1", port)
                    RfbClient(ch, password).also {
                        try {
                            it.handshake()
                        } catch (e: Exception) {
                            it.close()
                            throw e
                        }
                    }
                }
                src = created
                if (gen != generation) {
                    created.close()
                    return@launch
                }
                source = created
                main.post { resetBitmap(created) }
                _status.value = Status.Connected(created.name)
                created.run(onUpdate = { scheduleCopy(created) }, onResize = { main.post { resetBitmap(created) } })
                if (gen == generation) _status.value = Status.Failed("VNC-сервер закрыл соединение", null)
            } catch (e: Exception) {
                src?.close()
                if (gen == generation) {
                    source = null
                    _status.value = Status.Failed(
                        describeVnc(e),
                        e.chain().filterIsInstance<VpnPermissionNeeded>().firstOrNull()?.intent,
                    )
                }
            }
        }
    }

    private fun describeVnc(e: Exception): String {
        val msg = describeError(e)
        return if (e.chain().any { it.message?.contains("open failed", ignoreCase = true) == true || it.message?.contains("Connect failed", ignoreCase = true) == true })
            "На сервере никто не слушает этот порт VNC. Запущен ли VNC-сервер? ($msg)"
        else msg
    }

    fun disconnect() {
        generation++
        val s = source
        source = null
        _status.value = Status.Idle
        _serverId.value = null
        if (s != null) thread(isDaemon = true) { s.close() }
    }

    fun pointer(x: Int, y: Int, mask: Int) {
        source?.pointer(x, y, mask)
    }

    fun key(keysym: Int, down: Boolean) {
        source?.key(keysym, down)
    }

    /** Нажать и отпустить клавишу (с модификаторами). */
    fun tap(keysym: Int, ctrl: Boolean = false, alt: Boolean = false) {
        if (ctrl) key(XK_CTRL, true)
        if (alt) key(XK_ALT, true)
        key(keysym, true)
        key(keysym, false)
        if (alt) key(XK_ALT, false)
        if (ctrl) key(XK_CTRL, false)
    }

    fun size(): Pair<Int, Int> = _bitmap.value?.let { it.width to it.height } ?: (16 to 9)

    private fun resetBitmap(src: VncSource) {
        synchronized(src.lock) {
            _bitmap.value = Bitmap.createBitmap(maxOf(src.width, 1), maxOf(src.height, 1), Bitmap.Config.ARGB_8888)
            src.dirty.clear()
            src.dirty.add(0, 0, src.width, src.height)
        }
        copy(src)
    }

    private fun scheduleCopy(src: VncSource) {
        if (copyPending.compareAndSet(false, true)) {
            main.post {
                copyPending.set(false)
                copy(src)
            }
        }
    }

    /** Переносит изменённую область кадра в Bitmap (главный поток). */
    private fun copy(src: VncSource) {
        if (src !== source) return
        val bmp = _bitmap.value ?: return
        synchronized(src.lock) {
            if (bmp.width != src.width || bmp.height != src.height) {
                main.post { resetBitmap(src) }
                return
            }
            val d = src.dirty
            if (d.isEmpty) return
            val l = d.left.coerceIn(0, src.width)
            val t = d.top.coerceIn(0, src.height)
            val r = d.right.coerceIn(l, src.width)
            val b = d.bottom.coerceIn(t, src.height)
            if (r > l && b > t) bmp.setPixels(src.fb, t * src.width + l, src.width, l, t, r - l, b - t)
            d.clear()
        }
        _frame.value = _frame.value + 1
    }

    const val XK_BACKSPACE = 0xff08
    const val XK_TAB = 0xff09
    const val XK_ENTER = 0xff0d
    const val XK_ESC = 0xff1b
    const val XK_LEFT = 0xff51
    const val XK_UP = 0xff52
    const val XK_RIGHT = 0xff53
    const val XK_DOWN = 0xff54
    const val XK_CTRL = 0xffe3
    const val XK_ALT = 0xffe9
    const val XK_DELETE = 0xffff

    /** Символ → keysym X11 (Латиница-1 напрямую, остальное — Unicode). */
    fun keysymOf(c: Char): Int = when {
        c == '\n' -> XK_ENTER
        c.code in 0x20..0x7e || c.code in 0xa0..0xff -> c.code
        else -> 0x01000000 or c.code
    }
}
