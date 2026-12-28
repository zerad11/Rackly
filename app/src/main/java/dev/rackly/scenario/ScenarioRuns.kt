package dev.rackly.scenario

import android.content.Context
import dev.rackly.target.Target
import dev.rackly.data.Shortcut
import dev.rackly.ssh.ConnLog
import dev.rackly.ssh.Demo
import dev.rackly.ssh.StreamChannel
import dev.rackly.ssh.describeError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.thread

/** Один запуск сценария. Живёт отдельно от экрана — уход с вкладки его не прерывает. */
class ScenarioRun(val title: String, val target: Target, val node: Shortcut, val script: String) {
    private val _output = MutableStateFlow("")
    val output: StateFlow<String> = _output
    val running = MutableStateFlow(true)
    val exitCode = MutableStateFlow<Int?>(null)
    val error = MutableStateFlow<String?>(null)
    val startedAt = System.currentTimeMillis()

    @Volatile
    internal var channel: StreamChannel? = null
    internal var job: Job? = null

    @Volatile
    internal var stopped = false

    @Synchronized
    internal fun append(raw: String) {
        val t = ANSI.replace(raw, "").replace("\r\n", "\n").replace('\r', '\n')
        if (t.isEmpty()) return
        val cur = _output.value + t
        _output.value = if (cur.length > LIMIT) cur.takeLast(LIMIT) else cur
    }

    /** Отправить текст в стандартный ввод скрипта (ответить на вопрос, Ctrl-C = "\u0003"). */
    fun send(text: String) {
        val ch = channel ?: return
        thread(isDaemon = true) {
            runCatching {
                ch.output.write(text.toByteArray())
                ch.output.flush()
            }
        }
    }

    fun stop() {
        stopped = true
        job?.cancel()
        channel?.let { ch -> thread(isDaemon = true) { ch.close() } }
    }

    private companion object {
        const val LIMIT = 300_000
        val ANSI = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]|\u001B\\][^\u0007\u001B]*(\u0007|\u001B\\\\)|\u001B[()][A-Z0-9]|\u001B[=>]")
    }
}

object ScenarioRuns {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _runs = MutableStateFlow<Map<String, ScenarioRun>>(emptyMap())
    /** Последний запуск на каждом сервере. */
    val runs: StateFlow<Map<String, ScenarioRun>> = _runs

    fun start(ctx: Context, target: Target, node: Shortcut, script: String): ScenarioRun {
        _runs.value[target.id]?.takeIf { it.running.value }?.stop()
        val run = ScenarioRun(node.name, target, node, script)
        _runs.value = _runs.value + (target.id to run)
        ConnLog.add(target.name, "Сценарий «${node.name}» запущен")
        run.job = scope.launch {
            try {
                if (target.isDemo) demo(run) else remote(ctx.applicationContext, run)
            } catch (e: CancellationException) {
                run.append("\n[остановлено]\n")
            } catch (e: Exception) {
                if (run.stopped) run.append("\n[остановлено]\n") else run.error.value = describeError(e)
            } finally {
                run.running.value = false
                run.channel?.let { ch -> thread(isDaemon = true) { ch.close() } }
            }
        }
        return run
    }

    fun clear(serverId: String) {
        _runs.value[serverId]?.stop()
        _runs.value = _runs.value - serverId
    }

    private suspend fun remote(ctx: Context, run: ScenarioRun) {
        val ch = run.target.runScript(ctx, run.script, run.node.sudo && run.target.supportsSudo)
        run.channel = ch
        withContext(Dispatchers.IO) {
            val reader = ch.input.reader(Charsets.UTF_8)
            val buf = CharArray(4096)
            while (true) {
                val n = reader.read(buf)
                if (n < 0) break
                run.append(String(buf, 0, n))
            }
            run.exitCode.value = ch.exit()
        }
        ConnLog.add(run.target.name, "Сценарий «${run.title}» завершён, код ${run.exitCode.value}")
    }

    /** Демо: «выполняем» строки скрипта по очереди. */
    private suspend fun demo(run: ScenarioRun) {
        run.append("(демо) сценарий выполняется понарошку\n\n")
        for (line in run.script.lines()) {
            val l = line.trim()
            if (l.isEmpty() || l.startsWith("#")) continue
            delay(250)
            run.append("$ $l\n")
            if (l.startsWith("echo ")) run.append(l.removePrefix("echo ").trim('"', '\'') + "\n")
            else if (!l.contains("=") && !l.startsWith("h ") && !l.endsWith("{") && l != "}") run.append(Demo.exec(l).output + "\n")
        }
        run.exitCode.value = 0
    }
}
