package dev.rackly.files

import android.content.Context
import dev.rackly.data.Server
import dev.rackly.ssh.Connector
import dev.rackly.ssh.shQuote
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.SFTPClient
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.EnumSet

data class RemoteFile(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    /** Время изменения, секунды unix. */
    val mtime: Long,
    val isLink: Boolean = false,
)

/** Файлы сервера. Все методы блокирующие — вызывать из фонового потока. */
interface FileSource {
    fun home(): String
    fun list(path: String): List<RemoteFile>
    fun read(path: String, limit: Int): ByteArray
    fun write(path: String, bytes: ByteArray)
    fun openRead(path: String): InputStream
    fun openWrite(path: String): OutputStream
    fun mkdir(path: String)
    fun delete(file: RemoteFile)
    fun rename(from: String, to: String)
}

fun parentOf(path: String): String = if (path == "/" || !path.contains('/')) "/" else path.substringBeforeLast('/').ifEmpty { "/" }
fun childOf(dir: String, name: String): String = if (dir.endsWith("/")) dir + name else "$dir/$name"

object RemoteFiles {
    /** Источник файлов сервера: SFTP или демо-папки. */
    suspend fun source(ctx: Context, server: Server): FileSource =
        if (server.isDemo) DemoFiles else SftpFiles(Connector.sftp(ctx, server))

    /** Прочитать/записать файл с правами root через sudo -n (для /etc и подобного). */
    suspend fun sudoRead(ctx: Context, target: dev.rackly.target.Target, path: String): ByteArray {
        val r = target.exec(ctx, "sudo -n cat -- " + shQuote(path), 30)
        if (r.exitCode != 0) throw IOException(r.error.ifBlank { "sudo без пароля недоступен" })
        return r.output.toByteArray()
    }

    suspend fun sudoWrite(ctx: Context, target: dev.rackly.target.Target, src: FileSource, path: String, bytes: ByteArray) {
        val tmp = "/tmp/.rackly-" + System.currentTimeMillis()
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { src.write(tmp, bytes) }
        val r = target.exec(
            ctx,
            "sudo -n sh -c " + shQuote("cat ${shQuote(tmp)} > ${shQuote(path)}") + "; rc=\$?; rm -f " + shQuote(tmp) + "; exit \$rc",
            30,
        )
        if (r.exitCode != 0) throw IOException(r.error.ifBlank { "sudo без пароля недоступен" })
    }
}

private class SftpFiles(private val sftp: SFTPClient) : FileSource {
    override fun home(): String = sftp.canonicalize(".")

    override fun list(path: String): List<RemoteFile> = sftp.ls(path).map { r ->
        val a = r.attributes
        val link = a.type == FileMode.Type.SYMLINK
        val dir = if (link) runCatching { sftp.stat(r.path).type == FileMode.Type.DIRECTORY }.getOrDefault(false)
        else a.type == FileMode.Type.DIRECTORY
        RemoteFile(r.name, r.path, dir, a.size, a.mtime, link)
    }.sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))

    override fun read(path: String, limit: Int): ByteArray = openRead(path).use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(32 * 1024)
        while (out.size() < limit) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        out.toByteArray()
    }

    override fun write(path: String, bytes: ByteArray) = openWrite(path).use { it.write(bytes) }

    override fun openRead(path: String): InputStream {
        val rf = sftp.open(path, EnumSet.of(OpenMode.READ))
        return object : FilterInputStream(rf.RemoteFileInputStream()) {
            override fun close() {
                runCatching { super.close() }
                rf.close()
            }
        }
    }

    override fun openWrite(path: String): OutputStream {
        val rf = sftp.open(path, EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC))
        return object : FilterOutputStream(rf.RemoteFileOutputStream()) {
            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len) // без побайтовой записи FilterOutputStream
            }

            override fun close() {
                runCatching { super.close() }
                rf.close()
            }
        }
    }

    override fun mkdir(path: String) = sftp.mkdir(path)

    override fun delete(file: RemoteFile) {
        if (file.isDir && !file.isLink) deleteTree(file.path) else sftp.rm(file.path)
    }

    private fun deleteTree(path: String) {
        sftp.ls(path).forEach { r ->
            if (r.attributes.type == FileMode.Type.DIRECTORY) deleteTree(r.path) else sftp.rm(r.path)
        }
        sftp.rmdir(path)
    }

    override fun rename(from: String, to: String) = sftp.rename(from, to)
}

/** Демо-папки в памяти: чтобы потрогать файловый менеджер без сервера. */
internal object DemoFiles : FileSource {
    private val dirs = linkedSetOf("/", "/home", "/home/demo", "/home/demo/app", "/etc", "/etc/nginx", "/var", "/var/log")
    private val files = linkedMapOf(
        "/home/demo/notes.txt" to "Демо-файл Rackly.\nОткройте, поправьте и сохраните — изменения живут, пока открыто приложение.\n",
        "/home/demo/app/docker-compose.yml" to "services:\n  web:\n    image: nginx:alpine\n    ports:\n      - \"8080:80\"\n",
        "/etc/nginx/nginx.conf" to "worker_processes auto;\nevents { worker_connections 1024; }\nhttp {\n    server { listen 80; root /var/www; }\n}\n",
        "/etc/hostname" to "demo-node-1\n",
        "/var/log/syslog" to "Dec 13 14:02:11 demo-node-1 systemd[1]: Started nginx.\nDec 13 14:05:40 demo-node-1 app[812]: slow query 812ms\n",
    ).mapValues { it.value.toByteArray() }.toMutableMap()

    override fun home() = "/home/demo"

    @Synchronized
    override fun list(path: String): List<RemoteFile> {
        if (path !in dirs) throw IOException("Нет такой папки: $path")
        val now = System.currentTimeMillis() / 1000
        val subDirs = dirs.filter { it != path && parentOf(it) == path }
            .map { RemoteFile(it.substringAfterLast('/'), it, true, 4096, now - 86400) }
        val f = files.filterKeys { parentOf(it) == path }
            .map { (p, b) -> RemoteFile(p.substringAfterLast('/'), p, false, b.size.toLong(), now - 3600) }
        return (subDirs + f).sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
    }

    @Synchronized
    override fun read(path: String, limit: Int) = (files[path] ?: throw IOException("Нет файла")).let { it.copyOf(minOf(it.size, limit)) }

    @Synchronized
    override fun write(path: String, bytes: ByteArray) {
        files[path] = bytes
    }

    override fun openRead(path: String): InputStream = ByteArrayInputStream(read(path, Int.MAX_VALUE))

    override fun openWrite(path: String): OutputStream = object : ByteArrayOutputStream() {
        override fun close() = this@DemoFiles.write(path, toByteArray())
    }

    @Synchronized
    override fun mkdir(path: String) {
        dirs += path
    }

    @Synchronized
    override fun delete(file: RemoteFile) {
        if (file.isDir) {
            dirs.removeAll { it == file.path || it.startsWith(file.path + "/") }
            files.keys.removeAll { it.startsWith(file.path + "/") }
        } else files.remove(file.path)
    }

    @Synchronized
    override fun rename(from: String, to: String) {
        files.remove(from)?.let { files[to] = it }
        if (dirs.remove(from)) dirs += to
    }
}
