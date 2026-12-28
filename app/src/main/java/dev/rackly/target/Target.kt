package dev.rackly.target

import android.content.Context
import dev.rackly.data.Server
import dev.rackly.files.FileSource
import dev.rackly.files.RemoteFiles
import dev.rackly.ssh.Connector
import dev.rackly.ssh.ExecResult
import dev.rackly.ssh.RawChannel
import dev.rackly.ssh.ShellChannel
import dev.rackly.ssh.StreamChannel
import dev.rackly.ssh.shQuote
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.schmizz.sshj.sftp.OpenMode
import java.util.EnumSet

/**
 * Где выполняются вкладки Терминал / Сценарии / Файлы / Экран:
 * сервер по SSH или контейнер пода через Kubernetes API.
 */
interface Target {
    /** Уникальный ключ (сессии терминала, запуски сценариев, VNC). */
    val id: String
    /** Имя для заголовков и журнала. */
    val name: String
    /** Подпись в строке терминала: «user@name». */
    val label: String
    val isDemo: Boolean
    val vncPort: Int
    val vncPassword: String
    /** Есть ли смысл предлагать sudo (в контейнере обычно нет). */
    val supportsSudo: Boolean

    suspend fun shell(ctx: Context, cols: Int, rows: Int): ShellChannel
    /** Запуск скрипта с потоковым выводом. */
    suspend fun runScript(ctx: Context, script: String, sudo: Boolean): StreamChannel
    suspend fun files(ctx: Context): FileSource
    /** Короткая команда через sh -c. */
    suspend fun exec(ctx: Context, command: String, timeoutSec: Long = 60): ExecResult
    /** TCP-канал к host:port «изнутри» цели (VNC, веб-панели). */
    suspend fun direct(ctx: Context, host: String, port: Int): RawChannel
}

/** Сервер по SSH — то, что было всегда. */
data class ServerTarget(val server: Server) : Target {
    override val id get() = server.id
    override val name get() = server.name
    override val label get() = "${server.user}@${server.name}"
    override val isDemo get() = server.isDemo
    override val vncPort get() = server.vncPort
    override val vncPassword get() = server.vncPassword
    override val supportsSudo get() = !server.isDemo

    override suspend fun shell(ctx: Context, cols: Int, rows: Int): ShellChannel {
        if (!server.mosh || server.isDemo) return Connector.shell(ctx, server, cols, rows)
        if (server.jumpId.isNotBlank()) return Connector.shell(ctx, server, cols, rows).withNotice("mosh не работает через промежуточный сервер — обычный SSH")
        return try {
            dev.rackly.ssh.Mosh.open(ctx, server, cols, rows)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // mosh не поднялся — не оставляем без терминала, а объясняем и открываем обычный SSH
            dev.rackly.ssh.ConnLog.add(server.name, "mosh: ${dev.rackly.ssh.describeError(e)}")
            Connector.shell(ctx, server, cols, rows).withNotice(dev.rackly.ssh.describeError(e) + " — открыт обычный SSH")
        }
    }

    override suspend fun runScript(ctx: Context, script: String, sudo: Boolean): StreamChannel {
        val path = "/tmp/.rackly-scn-${System.currentTimeMillis()}.sh"
        // Скрипт кладём файлом через SFTP — так нет ограничений на размер и экранирование
        val sftp = Connector.sftp(ctx, server)
        withContext(Dispatchers.IO) {
            sftp.open(path, EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC)).use { rf ->
                rf.RemoteFileOutputStream().use { it.write(script.replace("\r\n", "\n").toByteArray()) }
            }
            sftp.chmod(path, 448) // 0700
        }
        val runner = if (script.trimStart().startsWith("#!")) shQuote(path) else "bash " + shQuote(path)
        val cmd = (if (sudo) "sudo -n " else "") + runner + "; rc=\$?; rm -f " + shQuote(path) + "; exit \$rc"
        return Connector.stream(ctx, server, cmd)
    }

    override suspend fun files(ctx: Context): FileSource = RemoteFiles.source(ctx, server)

    override suspend fun exec(ctx: Context, command: String, timeoutSec: Long) = Connector.exec(ctx, server, command, timeoutSec)

    override suspend fun direct(ctx: Context, host: String, port: Int) = Connector.direct(ctx, server, host, port)
}


/** Добавляет серую строку-пояснение в начало вывода оболочки. */
fun ShellChannel.withNotice(text: String): ShellChannel {
    val base = this
    val prefix = "\u001b[2m[$text]\u001b[0m\r\n".toByteArray()
    return object : ShellChannel {
        override val input = java.io.SequenceInputStream(java.io.ByteArrayInputStream(prefix), base.input)
        override fun write(bytes: ByteArray) = base.write(bytes)
        override fun resize(cols: Int, rows: Int) = base.resize(cols, rows)
        override fun close() = base.close()
    }
}
