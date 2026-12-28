package dev.rackly.web

import android.content.Context
import android.content.SharedPreferences
import dev.rackly.data.Server
import dev.rackly.target.Target
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import kotlin.concurrent.thread

/** Веб-панель на сервере (Grafana, Portainer, Proxmox…), доступная только изнутри. */
data class WebPanel(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val host: String = "127.0.0.1",
    val port: Int,
    val path: String = "/",
    val https: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("host", host)
        .put("port", port).put("path", path).put("https", https)

    companion object {
        fun fromJson(o: JSONObject) = WebPanel(
            o.getString("id"), o.getString("name"), o.optString("host", "127.0.0.1"),
            o.getInt("port"), o.optString("path", "/"), o.optBoolean("https"),
        )
    }
}

/** Список панелей по серверам (не секрет — обычные SharedPreferences). */
object WebPanels {
    private lateinit var prefs: SharedPreferences
    private val _all = MutableStateFlow<Map<String, List<WebPanel>>>(emptyMap())
    val all: StateFlow<Map<String, List<WebPanel>>> = _all

    fun init(ctx: Context) {
        prefs = ctx.getSharedPreferences("web_panels", Context.MODE_PRIVATE)
        _all.value = prefs.all.mapNotNull { (k, v) ->
            runCatching {
                val arr = JSONArray(v as String)
                k to List(arr.length()) { WebPanel.fromJson(arr.getJSONObject(it)) }
            }.getOrNull()
        }.toMap()
    }

    fun save(serverId: String, list: List<WebPanel>) {
        _all.value = _all.value + (serverId to list)
        prefs.edit().putString(serverId, JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()).apply()
    }

    fun upsert(serverId: String, p: WebPanel) {
        val cur = _all.value[serverId].orEmpty()
        save(serverId, if (cur.any { it.id == p.id }) cur.map { if (it.id == p.id) p else it } else cur + p)
    }

    fun delete(serverId: String, id: String) = save(serverId, _all.value[serverId].orEmpty().filterNot { it.id == id })
}

/**
 * Проброс порта: локальный 127.0.0.1:N на телефоне → host:port на стороне сервера через SSH.
 * WebView открывает http://127.0.0.1:N — запросы уходят в туннель.
 */
object Forwards {
    private class Fwd(val socket: ServerSocket, val target: Target)

    private val active = HashMap<String, Fwd>()

    /** Локальный порт для панели (переиспользуется, пока работает приложение). Блокирующий вызов. */
    fun localPort(ctx: Context, target: Target, host: String, port: Int): Int = synchronized(active) {
        val key = "${target.id}|$host:$port"
        active[key]?.takeIf { !it.socket.isClosed && it.target == target }?.let { return it.socket.localPort }
        active.remove(key)?.let { runCatching { it.socket.close() } }
        val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        active[key] = Fwd(ss, target)
        val app = ctx.applicationContext
        thread(isDaemon = true, name = "fwd-$port") {
            while (!ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { serve(app, target, host, port, client) }
            }
        }
        ss.localPort
    }

    private val fixed = HashMap<Int, Fwd>()
    private val _fixedActive = kotlinx.coroutines.flow.MutableStateFlow<Set<Int>>(emptySet())
    /** Включённые пробросы с постоянным локальным портом. */
    val fixedActive: kotlinx.coroutines.flow.StateFlow<Set<Int>> = _fixedActive

    /** Проброс на постоянный порт 127.0.0.1:localPort (для других приложений: клиент БД, браузер). */
    fun startFixed(ctx: Context, target: Target, host: String, port: Int, localPort: Int) = synchronized(fixed) {
        fixed.remove(localPort)?.let { runCatching { it.socket.close() } }
        val ss = try {
            ServerSocket().apply { reuseAddress = true; bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), localPort), 50) }
        } catch (e: Exception) {
            throw java.io.IOException("Порт $localPort на телефоне занят другим приложением — выберите другой", e)
        }
        fixed[localPort] = Fwd(ss, target)
        _fixedActive.value = fixed.keys.toSet()
        val app = ctx.applicationContext
        thread(isDaemon = true, name = "pfwd-$localPort") {
            while (!ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { serve(app, target, host, port, client, http = false) }
            }
        }
    }

    fun stopFixed(localPort: Int) = synchronized(fixed) {
        fixed.remove(localPort)?.let { runCatching { it.socket.close() } }
        _fixedActive.value = fixed.keys.toSet()
    }

    fun stopAllFixed() = synchronized(fixed) {
        fixed.values.forEach { runCatching { it.socket.close() } }
        fixed.clear()
        _fixedActive.value = emptySet()
    }

    private fun serve(ctx: Context, target: Target, host: String, port: Int, client: Socket, http: Boolean = true) {
        val ch = try {
            runBlocking { target.direct(ctx, host, port) }
        } catch (e: Exception) {
            if (!http) { runCatching { client.close() }; return }
            runCatching {
                val msg = "Rackly: не удалось открыть $host:$port на сервере — ${e.message}"
                client.getOutputStream().write(
                    ("HTTP/1.1 502 Bad Gateway\r\nContent-Type: text/plain; charset=utf-8\r\nConnection: close\r\n\r\n$msg").toByteArray()
                )
            }
            runCatching { client.close() }
            return
        }
        val closeAll = {
            runCatching { client.close() }
            ch.close()
        }
        thread(isDaemon = true) { pipe(client.getInputStream(), ch.output, closeAll) }
        pipe(ch.input, client.getOutputStream(), closeAll)
    }

    private fun pipe(input: InputStream, output: OutputStream, onEnd: () -> Unit) {
        val buf = ByteArray(32 * 1024)
        try {
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                output.write(buf, 0, n)
                output.flush()
            }
        } catch (_: Exception) {
        }
        onEnd()
    }
}
