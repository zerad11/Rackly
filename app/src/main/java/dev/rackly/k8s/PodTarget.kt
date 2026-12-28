package dev.rackly.k8s

import android.content.Context
import dev.rackly.data.Server
import dev.rackly.files.DemoFiles
import dev.rackly.files.FileSource
import dev.rackly.files.RemoteFile
import dev.rackly.files.childOf
import dev.rackly.ssh.Demo
import dev.rackly.ssh.DemoShell
import dev.rackly.ssh.ExecResult
import dev.rackly.ssh.QueueInputStream
import dev.rackly.ssh.RawChannel
import dev.rackly.ssh.ShellChannel
import dev.rackly.ssh.StreamChannel
import dev.rackly.target.Target
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.WebSocket
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Готовые клиенты кластеров: один на кластер, чтобы не поднимать TLS и SSH-туннель заново. */
object KubeClients {
    private val cache = HashMap<String, Pair<Int, KubeClient>>()
    private val lock = Mutex()

    suspend fun get(ctx: Context, cluster: Cluster, via: Server?): KubeClient = lock.withLock {
        val stamp = (cluster to via).hashCode()
        cache[cluster.id]?.takeIf { it.first == stamp }?.let { return@withLock it.second }
        val c = KubeClient.create(ctx.applicationContext, cluster, via)
        cache[cluster.id] = stamp to c
        c
    }

    fun forget(clusterId: String) = synchronized(cache) { cache.remove(clusterId) }
}

/** Под и контейнер внутри него. */
data class PodRef(val namespace: String, val pod: String, val container: String?) {
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    val base get() = "/api/v1/namespaces/${enc(namespace)}/pods/${enc(pod)}"

    fun execPath(command: List<String>, stdin: Boolean, tty: Boolean): String {
        val q = StringBuilder("$base/exec?stdout=true")
        q.append(if (tty) "&tty=true" else "&stderr=true")
        if (stdin) q.append("&stdin=true")
        container?.let { q.append("&container=").append(enc(it)) }
        command.forEach { q.append("&command=").append(enc(it)) }
        return q.toString()
    }
}

/** Кадр канала: первый байт — номер канала (0 — stdin, 4 — размер окна). */
private fun WebSocket.sendFrame(channel: Int, data: ByteArray, off: Int = 0, len: Int = data.size) {
    var pos = off
    val end = off + len
    do {
        // Не переполняем очередь OkHttp (16 МБ) при загрузке больших файлов
        while (queueSize() > 4L * 1024 * 1024) Thread.sleep(20)
        val n = minOf(32 * 1024, end - pos)
        val frame = ByteArray(n + 1)
        frame[0] = channel.toByte()
        System.arraycopy(data, pos, frame, 1, n)
        if (!send(frame.toByteString())) throw IOException("Соединение с подом закрыто")
        pos += n
    } while (pos < end)
}

/** Статус из канала 3: код выхода или текст ошибки запуска. */
private class ExecStatus(val exit: Int?, val error: String?)

private fun parseStatus(data: ByteArray): ExecStatus {
    val o = runCatching { JSONObject(String(data)) }.getOrNull() ?: return ExecStatus(null, String(data))
    if (o.optString("status") == "Success") return ExecStatus(0, null)
    val causes = o.optJSONObject("details")?.optJSONArray("causes")
    if (causes != null) for (i in 0 until causes.length()) {
        val c = causes.getJSONObject(i)
        if (c.optString("reason") == "ExitCode") return ExecStatus(c.optString("message").toIntOrNull() ?: 1, null)
    }
    return ExecStatus(null, friendlyExecError(o.optString("message")))
}

/** Понятный текст для типичных ошибок exec. */
internal fun friendlyExecError(msg: String): String = when {
    msg.contains("executable file not found", true) || msg.contains("no such file or directory", true) && msg.contains("exec", true) ->
        "В контейнере нет оболочки sh (образ distroless/scratch). Терминал, файлы и сценарии в нём недоступны — выберите другой контейнер пода.\n\n$msg"
    msg.contains("container not found", true) -> "Контейнер не найден или ещё не запущен.\n\n$msg"
    else -> msg
}

/** Интерактивная оболочка в контейнере (как kubectl exec -it). */
class PodShell(client: KubeClient, ref: PodRef, cols: Int, rows: Int) : ShellChannel {
    private val stream = QueueInputStream()
    override val input: InputStream = stream
    private val ws: WebSocket = client.openSocket(
        ref.execPath(SHELL, stdin = true, tty = true),
        onFrame = { ch, data ->
            when (ch) {
                1, 2 -> stream.push(data)
                3 -> parseStatus(data).error?.let { stream.push("\r\n\u001b[31m$it\u001b[0m\r\n".replace("\n", "\r\n").toByteArray()) }
            }
        },
        onClosed = { err ->
            err?.let { stream.push("\r\n[соединение с подом оборвалось: $it]\r\n".toByteArray()) }
            stream.closed = true
        },
    )

    init {
        resize(cols, rows)
    }

    override fun write(bytes: ByteArray) = ws.sendFrame(0, bytes)

    override fun resize(cols: Int, rows: Int) {
        runCatching { ws.sendFrame(4, """{"Width":$cols,"Height":$rows}""".toByteArray()) }
    }

    override fun close() {
        ws.close(1000, null)
        stream.closed = true
    }

    private companion object {
        val SHELL = listOf(
            "sh", "-c",
            "export TERM=xterm-256color; [ -n \"\$HOME\" ] && cd \"\$HOME\" 2>/dev/null; " +
                "if command -v bash >/dev/null 2>&1; then exec bash -l; else exec sh; fi",
        )
    }
}

/** Результат короткой команды в контейнере. */
class PodExecResult(val stdout: ByteArray, val stderr: String, val exit: Int?)

/** Команда без терминала: ждём завершения и собираем вывод. Блокирующий вызов. */
fun podExec(client: KubeClient, ref: PodRef, command: List<String>, stdin: ByteArray? = null, timeoutSec: Long = 60): PodExecResult {
    val out = ByteArrayOutputStream()
    val err = ByteArrayOutputStream()
    var status: ExecStatus? = null
    var closedWith: String? = null
    val done = CountDownLatch(1)
    val ws = client.openSocket(
        ref.execPath(command, stdin = stdin != null, tty = false),
        onFrame = { ch, data ->
            synchronized(out) {
                when (ch) {
                    1 -> out.write(data)
                    2 -> err.write(data)
                    3 -> status = parseStatus(data)
                }
            }
        },
        onClosed = { e ->
            closedWith = e
            done.countDown()
        },
    )
    try {
        if (stdin != null && stdin.isNotEmpty()) ws.sendFrame(0, stdin)
        if (!done.await(timeoutSec, TimeUnit.SECONDS)) throw IOException("Команда в поде не завершилась за $timeoutSec с")
    } finally {
        ws.close(1000, null)
    }
    val st = status
    if (st?.error != null) throw IOException(st.error)
    if (st == null && closedWith != null) throw IOException("Соединение с подом оборвалось: $closedWith")
    return synchronized(out) { PodExecResult(out.toByteArray(), err.toString(), st?.exit) }
}

/** Скрипт с терминалом и потоковым выводом (сценарии). */
fun podStream(client: KubeClient, ref: PodRef, command: List<String>): StreamChannel {
    val stream = QueueInputStream()
    var exit: Int? = null
    val ws = client.openSocket(
        ref.execPath(command, stdin = true, tty = true),
        onFrame = { ch, data ->
            when (ch) {
                1, 2 -> stream.push(data)
                3 -> parseStatus(data).let { st ->
                    exit = st.exit
                    st.error?.let { stream.push("\n$it\n".toByteArray()) }
                }
            }
        },
        onClosed = { e ->
            e?.let { stream.push("\n[соединение с подом оборвалось: $it]\n".toByteArray()) }
            stream.closed = true
        },
    )
    runCatching { ws.sendFrame(4, """{"Width":160,"Height":50}""".toByteArray()) }
    val output = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) = ws.sendFrame(0, b, off, len)
    }
    return StreamChannel(stream, output, { exit }, {
        ws.close(1000, null)
        stream.closed = true
    })
}

/**
 * Проброс порта контейнера (как kubectl port-forward): каналы 0 — данные, 1 — ошибки.
 * Первый кадр каждого канала от сервера — номер порта (2 байта).
 */
fun podPortForward(client: KubeClient, ref: PodRef, port: Int): RawChannel {
    val input = QueueInputStream()
    val seen = BooleanArray(2)
    val errors = StringBuilder()
    val ws = client.openSocket(
        "${ref.base}/portforward?ports=$port",
        onFrame = { ch, raw ->
            var data = raw
            if (ch < 2 && !seen[ch]) {
                seen[ch] = true
                data = if (raw.size > 2) raw.copyOfRange(2, raw.size) else ByteArray(0)
            }
            when (ch) {
                0 -> if (data.isNotEmpty()) input.push(data)
                1 -> if (data.isNotEmpty()) {
                    errors.append(String(data))
                    input.error = "Порт $port в поде: " + errors.toString().trim()
                    input.closed = true
                }
            }
        },
        onClosed = { input.closed = true },
    )
    val output = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) = ws.sendFrame(0, b, off, len)
    }
    return RawChannel(input, output) {
        ws.close(1000, null)
        input.closed = true
    }
}

/** Файлы контейнера через обычные команды (ls/stat/cat/head) — работает и в busybox. */
private class PodFiles(private val client: KubeClient, private val ref: PodRef) : FileSource {
    private fun run(vararg cmd: String, stdin: ByteArray? = null, timeout: Long = 60): PodExecResult {
        val r = podExec(client, ref, cmd.toList(), stdin, timeout)
        if (r.exit != 0) throw IOException(r.stderr.trim().ifEmpty { "код выхода ${r.exit}" })
        return r
    }

    override fun home(): String =
        runCatching { String(run("sh", "-c", "cd ~ 2>/dev/null && pwd || pwd").stdout).trim() }.getOrNull()?.ifEmpty { null } ?: "/"

    override fun list(path: String): List<RemoteFile> {
        val out = String(run("sh", "-c", LIST, "sh", path).stdout)
        val (types, stats) = out.split("\n@@\n", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        val meta = HashMap<String, Pair<Long, Long>>()
        stats.lineSequence().forEach { line ->
            val p = line.split(' ', limit = 3)
            if (p.size == 3) meta[p[2]] = (p[0].toLongOrNull() ?: 0L) to (p[1].toLongOrNull() ?: 0L)
        }
        return types.lineSequence().filter { it.length > 3 }.map { line ->
            val name = line.substring(3)
            val (size, mtime) = meta[name] ?: (0L to 0L)
            RemoteFile(name, childOf(path, name), line[0] == 'd', size, mtime, line[1] == '1')
        }.toList().sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
    }

    override fun read(path: String, limit: Int): ByteArray = run("sh", "-c", "head -c $limit -- \"\$1\"", "sh", path, timeout = 120).stdout

    override fun write(path: String, bytes: ByteArray) {
        // В протоколе v4 нельзя закрыть stdin — поэтому читаем ровно N байт
        run("sh", "-c", "head -c \"\$2\" > \"\$1\"", "sh", path, bytes.size.toString(), stdin = bytes, timeout = 300)
    }

    override fun openRead(path: String): InputStream = ByteArrayInputStream(run("cat", "--", path, timeout = 300).stdout)

    override fun openWrite(path: String): OutputStream = object : ByteArrayOutputStream() {
        private var closed = false
        override fun close() {
            if (closed) return
            closed = true
            write(path, toByteArray())
        }
    }

    override fun mkdir(path: String) {
        run("mkdir", "-p", "--", path)
    }

    override fun delete(file: RemoteFile) {
        run("rm", if (file.isDir && !file.isLink) "-rf" else "-f", "--", file.path)
    }

    override fun rename(from: String, to: String) {
        run("mv", "--", from, to)
    }

    private companion object {
        // Сначала тип каждого файла (d/f, ссылка 0/1), затем размеры и даты одним stat
        const val LIST = "cd -- \"\$1\" || exit 1\n" +
            "for f in .* *; do\n" +
            "  case \"\$f\" in .|..) continue;; esac\n" +
            "  [ -e \"\$f\" ] || [ -L \"\$f\" ] || continue\n" +
            "  t=f; [ -d \"\$f\" ] && t=d; l=0; [ -L \"\$f\" ] && l=1\n" +
            "  echo \"\$t\$l \$f\"\n" +
            "done\n" +
            "echo @@\n" +
            "stat -c '%s %Y %n' -- .* * 2>/dev/null\n" +
            "exit 0"
    }
}

/** Контейнер пода как цель для вкладок Терминал / Сценарии / Файлы / Экран. */
data class PodTarget(
    val cluster: Cluster,
    val via: Server?,
    val namespace: String,
    val pod: String,
    val container: String?,
) : Target {
    val ref get() = PodRef(namespace, pod, container)
    override val id get() = "pod:${cluster.id}/$namespace/$pod/${container.orEmpty()}"
    override val name get() = if (container != null) "$pod/$container" else pod
    override val label get() = "${container ?: "pod"}@$pod"
    override val isDemo get() = DemoKube.isDemo(cluster)
    override val vncPort get() = 5900
    override val vncPassword get() = ""
    override val supportsSudo get() = false

    private suspend fun client(ctx: Context) = KubeClients.get(ctx, cluster, via)

    override suspend fun shell(ctx: Context, cols: Int, rows: Int): ShellChannel {
        if (isDemo) return DemoShell()
        val c = client(ctx)
        return withContext(Dispatchers.IO) { PodShell(c, ref, cols, rows) }
    }

    override suspend fun runScript(ctx: Context, script: String, sudo: Boolean): StreamChannel {
        val c = client(ctx)
        return withContext(Dispatchers.IO) { podStream(c, ref, listOf("sh", "-c", RUNNER, "sh", script.replace("\r\n", "\n"))) }
    }

    override suspend fun files(ctx: Context): FileSource {
        if (isDemo) return DemoFiles
        return PodFiles(client(ctx), ref)
    }

    override suspend fun exec(ctx: Context, command: String, timeoutSec: Long): ExecResult {
        if (isDemo) return Demo.exec(command)
        val c = client(ctx)
        return withContext(Dispatchers.IO) {
            val r = podExec(c, ref, listOf("sh", "-c", command), null, timeoutSec)
            ExecResult(String(r.stdout), r.stderr, r.exit)
        }
    }

    override suspend fun direct(ctx: Context, host: String, port: Int): RawChannel {
        if (isDemo) throw IOException("В демо-кластере нет настоящих портов")
        val c = client(ctx)
        return withContext(Dispatchers.IO) { podPortForward(c, ref, port) }
    }

    private companion object {
        // Скрипт приходит аргументом: пишем во временный файл (с учётом #!), если /tmp только для чтения — выполняем напрямую
        const val RUNNER = "f=/tmp/.rackly-scn-\$\$\n" +
            "if printf '%s' \"\$1\" > \"\$f\" 2>/dev/null; then\n" +
            "  chmod 700 \"\$f\"\n" +
            "  case \"\$(head -c 2 \"\$f\")\" in\n" +
            "    '#!') \"\$f\" ;;\n" +
            "    *) if command -v bash >/dev/null 2>&1; then bash \"\$f\"; else sh \"\$f\"; fi ;;\n" +
            "  esac\n" +
            "  rc=\$?; rm -f \"\$f\"; exit \$rc\n" +
            "else\n" +
            "  exec sh -c \"\$1\"\n" +
            "fi"
    }
}
