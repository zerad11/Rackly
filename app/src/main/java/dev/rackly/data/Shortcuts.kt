package dev.rackly.data

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

private fun newId() = UUID.randomUUID().toString()

/**
 * Шорткат: либо команда (command != null), либо группа-папка (command == null) с вложенными шорткатами.
 * В команде можно писать переменные вида {{pod}} — значения спросятся перед запуском.
 */
data class Shortcut(
    val id: String = newId(),
    val name: String,
    val command: String? = null,
    val children: List<Shortcut> = emptyList(),
    /** Привязка к серверу; null — выбирается при запуске (или текущий сервер). */
    val serverId: String? = null,
    /** Спрашивать подтверждение перед запуском. */
    val confirm: Boolean = false,
    /** Для сценариев: запускать через sudo. */
    val sudo: Boolean = false,
) {
    val isGroup: Boolean get() = command == null

    /** Имена переменных {{...}} в порядке появления. */
    val variables: List<String>
        get() = command?.let { VAR.findAll(it).map { m -> m.groupValues[1].trim() }.distinct().toList() }.orEmpty()

    fun countCommands(): Int = if (isGroup) children.sumOf { it.countCommands() } else 1

    fun toJson(export: Boolean = false): JSONObject = JSONObject().apply {
        if (!export) put("id", id)
        put("name", name)
        if (command != null) put("cmd", command)
        if (confirm) put("confirm", true)
        if (sudo) put("sudo", true)
        if (!export && serverId != null) put("server", serverId)
        if (isGroup) put("items", JSONArray().apply { children.forEach { put(it.toJson(export)) } })
    }

    companion object {
        /** {{имя}}; шаблоны Go вида {{.Names}} (docker, kubectl) не трогаем. */
        val VAR = Regex("""\{\{\s*([^.}\s][^}]*?)\s*\}\}""")

        fun fromJson(o: JSONObject, newIds: Boolean = false): Shortcut {
            val items = o.optJSONArray("items")
            return Shortcut(
                id = if (newIds || !o.has("id")) newId() else o.getString("id"),
                name = o.optString("name", "Без имени"),
                command = if (o.has("cmd")) o.getString("cmd") else null,
                children = if (items == null) emptyList() else List(items.length()) { fromJson(items.getJSONObject(it), newIds) },
                serverId = if (newIds) null else o.optString("server", "").ifEmpty { null },
                confirm = o.optBoolean("confirm", false),
                sudo = o.optBoolean("sudo", false),
            )
        }

        fun substitute(command: String, values: Map<String, String>): String =
            VAR.replace(command) { m -> values[m.groupValues[1].trim()] ?: m.value }
    }
}

fun List<Shortcut>.findNode(id: String): Shortcut? {
    for (s in this) {
        if (s.id == id) return s
        s.children.findNode(id)?.let { return it }
    }
    return null
}

private fun List<Shortcut>.addInto(parentId: String, nodes: List<Shortcut>): List<Shortcut> = map {
    when {
        it.id == parentId -> it.copy(children = it.children + nodes)
        it.isGroup -> it.copy(children = it.children.addInto(parentId, nodes))
        else -> it
    }
}

private fun List<Shortcut>.replaceNode(n: Shortcut): List<Shortcut> = map {
    when {
        it.id == n.id -> n
        it.isGroup -> it.copy(children = it.children.replaceNode(n))
        else -> it
    }
}

private fun List<Shortcut>.removeNode(id: String): List<Shortcut> =
    filterNot { it.id == id }.map { if (it.isGroup) it.copy(children = it.children.removeNode(id)) else it }

/** Дерево шорткатов (или сценариев — тот же формат, другой файл и примеры). */
class ShortcutStore(
    context: Context,
    fileName: String = "shortcuts.bin",
    private val defaults: () -> List<Shortcut> = ::shortcutExamples,
) {
    private val file = EncryptedJsonFile(File(context.filesDir, fileName))
    private val _root = MutableStateFlow(load())
    val root: StateFlow<List<Shortcut>> = _root

    /** Добавить в папку parentId (null — в корень). */
    @Synchronized
    fun add(parentId: String?, nodes: List<Shortcut>) =
        save(if (parentId == null) _root.value + nodes else _root.value.addInto(parentId, nodes))

    @Synchronized
    fun update(node: Shortcut) = save(_root.value.replaceNode(node))

    @Synchronized
    fun delete(id: String) = save(_root.value.removeNode(id))

    private fun save(list: List<Shortcut>) {
        persist(list)
        _root.value = list
    }

    /** Для восстановления из копии: заменить всё или добавить недостающие корневые узлы. */
    @Synchronized
    fun importAll(list: List<Shortcut>, replace: Boolean) {
        val ids = _root.value.map { it.id }.toSet()
        save(if (replace) list else _root.value + list.filter { it.id !in ids })
    }

    private fun persist(list: List<Shortcut>) = file.write(JSONArray().apply { list.forEach { put(it.toJson()) } })

    private fun load(): List<Shortcut> = runCatching {
        val arr = file.read() ?: return defaults().also { persist(it) }
        List(arr.length()) { Shortcut.fromJson(arr.getJSONObject(it)) }
    }.getOrDefault(emptyList())

}

/** Примеры шорткатов при первом запуске — их можно удалить или переделать. */
private fun shortcutExamples() = listOf(
        Shortcut(
            name = "Система", children = listOf(
                Shortcut(name = "Аптайм", command = "uptime"),
                Shortcut(name = "Память", command = "free -h"),
                Shortcut(name = "Упавшие сервисы", command = "systemctl --failed"),
                Shortcut(name = "Перезапустить сервис", command = "sudo -n systemctl restart {{сервис}}", confirm = true),
            )
        ),
        Shortcut(
            name = "Kubernetes", children = listOf(
                Shortcut(name = "Ноды", command = "kubectl get nodes -o wide"),
                Shortcut(
                    name = "Поды", children = listOf(
                        Shortcut(name = "Все поды", command = "kubectl get pods -A"),
                        Shortcut(name = "Логи пода", command = "kubectl logs -n {{namespace}} {{pod}} --tail=100"),
                        Shortcut(name = "Exec в под", command = "kubectl exec -n {{namespace}} {{pod}} -- {{команда}}"),
                        Shortcut(name = "Удалить под", command = "kubectl delete pod -n {{namespace}} {{pod}}", confirm = true),
                    )
                ),
            )
        ),
        Shortcut(
            name = "Docker", children = listOf(
                Shortcut(name = "Контейнеры", command = "docker ps --format 'table {{.Names}}\\t{{.Status}}'"),
                Shortcut(name = "Логи контейнера", command = "docker logs --tail 100 {{контейнер}}"),
            )
        ),
    )

/** Упаковка шорткатов в короткую строку для QR / отправки текстом. */
object ShareCodec {
    private const val PREFIX = "RACKLY1:"

    /** Примерный предел байтового QR с минимальной коррекцией ошибок. */
    const val QR_LIMIT = 2900

    fun encode(nodes: List<Shortcut>): String {
        val json = JSONArray().apply { nodes.forEach { put(it.toJson(export = true)) } }.toString().toByteArray()
        val bos = ByteArrayOutputStream()
        DeflaterOutputStream(bos, Deflater(Deflater.BEST_COMPRESSION)).use { it.write(json) }
        return PREFIX + Base64.encodeToString(bos.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    fun decode(text: String): List<Shortcut> {
        val t = text.trim()
        require(t.startsWith(PREFIX)) { "Это не код шорткатов Rackly" }
        val bytes = Base64.decode(t.removePrefix(PREFIX), Base64.URL_SAFE)
        val json = InflaterInputStream(bytes.inputStream()).use { it.readBytes() }.toString(Charsets.UTF_8)
        val arr = JSONArray(json)
        return List(arr.length()) { Shortcut.fromJson(arr.getJSONObject(it), newIds = true) }
    }
}
