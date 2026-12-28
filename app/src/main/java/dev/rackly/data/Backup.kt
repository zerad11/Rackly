package dev.rackly.data

import android.content.Context
import dev.rackly.App
import dev.rackly.k8s.Cluster
import dev.rackly.monitor.Monitor
import dev.rackly.ui.PortFwd
import dev.rackly.web.WebPanel
import dev.rackly.web.WebPanels
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Резервная копия всего Rackly одним файлом под паролем: серверы, кластеры, шорткаты, сценарии,
 * пульты, веб-панели, пробросы портов и настройки. Шифрование: PBKDF2-SHA256 (200 000 итераций) → AES-256-GCM.
 */
object Backup {
    private val MAGIC = "RACKLYBK1".toByteArray()
    private const val ITER = 200_000

    data class Summary(val servers: Int, val clusters: Int, val shortcuts: Int, val scenarios: Int, val boards: Int, val created: Long, val secrets: Boolean)

    fun summary(o: JSONObject) = Summary(
        o.optJSONArray("servers")?.length() ?: 0, o.optJSONArray("clusters")?.length() ?: 0,
        o.optJSONArray("shortcuts")?.length() ?: 0, o.optJSONArray("scenarios")?.length() ?: 0,
        o.optJSONObject("pult")?.optJSONArray("boards")?.length() ?: 0, o.optLong("created"), o.optBoolean("secrets", true),
    )

    /** Собрать JSON. withSecrets = false — без ключей, паролей и VPN-конфигов (чтобы поделиться набором). */
    fun export(ctx: Context, withSecrets: Boolean): JSONObject {
        val app = ctx.applicationContext as App
        val servers = app.store.servers.value.filter { !it.isDemo }.map { s ->
            if (withSecrets) s else s.copy(privateKey = "", passphrase = "", password = "", wgConfig = "", ovpnConfig = "", ovpnUser = "", ovpnPassword = "", vncPassword = "")
        }
        val o = JSONObject()
            .put("format", "rackly-backup").put("version", 1).put("created", System.currentTimeMillis()).put("secrets", withSecrets)
            .put("servers", JSONArray(servers.map { it.toJson() }))
            .put("shortcuts", JSONArray(app.shortcuts.root.value.map { it.toJson() }))
            .put("scenarios", JSONArray(app.scenarios.root.value.map { it.toJson() }))
        if (withSecrets) o.put("clusters", JSONArray(app.clusters.all.value.map { it.toJson() }))
        val sources = app.pult.sources.value.filter { !it.isDemo }.map { if (withSecrets) it else it.copy(token = "", headers = "") }
        o.put("pult", JSONObject().put("boards", JSONArray(app.pult.boards.value.map { it.toJson() })).put("sources", JSONArray(sources.map { it.toJson() })))
        val ids = servers.map { it.id }.toSet()
        o.put("webPanels", JSONObject().also { w -> WebPanels.all.value.filterKeys { it in ids }.forEach { (k, v) -> w.put(k, JSONArray(v.map { it.toJson() })) } })
        o.put("portForwards", JSONObject().also { w -> ids.forEach { id -> PortFwd.list(ctx, id).takeIf { it.isNotEmpty() }?.let { w.put(id, JSONArray(it.map { f -> f.toJson() })) } } })
        val p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        o.put("settings", JSONObject().also { j ->
            for ((k, v) in p.all) when {
                k in setOf("updateChecked", "updateSkip", "alertsFiring") -> {}
                v is Boolean || v is Int || v is String || v is Long -> j.put(k, v)
                v is Set<*> -> j.put(k, JSONArray(v.toList()))
            }
        })
        return o
    }

    fun encrypt(json: JSONObject, password: String): ByteArray {
        val raw = ByteArrayOutputStream().also { b -> GZIPOutputStream(b).use { it.write(json.toString().toByteArray()) } }.toByteArray()
        val rnd = SecureRandom()
        val salt = ByteArray(16).also { rnd.nextBytes(it) }
        val iv = ByteArray(12).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key(password, salt), GCMParameterSpec(128, iv))
        c.updateAAD(MAGIC)
        return MAGIC + salt + iv + c.doFinal(raw)
    }

    fun decrypt(data: ByteArray, password: String): JSONObject {
        if (data.size < MAGIC.size + 28 || !data.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) throw IOException("Это не резервная копия Rackly")
        val salt = data.copyOfRange(MAGIC.size, MAGIC.size + 16)
        val iv = data.copyOfRange(MAGIC.size + 16, MAGIC.size + 28)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(password, salt), GCMParameterSpec(128, iv))
        c.updateAAD(MAGIC)
        val raw = try { c.doFinal(data, MAGIC.size + 28, data.size - MAGIC.size - 28) } catch (e: Exception) { throw IOException("Неверный пароль или файл повреждён") }
        val text = GZIPInputStream(raw.inputStream()).use { it.readBytes() }.toString(Charsets.UTF_8)
        val o = JSONObject(text)
        if (o.optString("format") != "rackly-backup") throw IOException("Неизвестный формат копии")
        return o
    }

    private fun key(password: String, salt: ByteArray) =
        SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(password.toCharArray(), salt, ITER, 256)).encoded, "AES")

    /** Восстановить. replace = true — заменить всё; иначе добавить (совпадающие по id заменяются). */
    fun restore(ctx: Context, o: JSONObject, replace: Boolean) {
        val app = ctx.applicationContext as App
        fun arr(k: String) = o.optJSONArray(k) ?: JSONArray()
        fun <T> list(a: JSONArray, f: (JSONObject) -> T) = List(a.length()) { f(a.getJSONObject(it)) }

        val servers = list(arr("servers")) { Server.fromJson(it) }
        if (replace) app.store.servers.value.filter { !it.isDemo && servers.none { s -> s.id == it.id } }.forEach { app.store.delete(it.id) }
        servers.forEach { s ->
            // Копия без секретов не затирает ключи уже настроенного сервера
            val cur = app.store.get(s.id)
            app.store.upsert(if (!o.optBoolean("secrets", true) && cur != null) s.copy(
                privateKey = cur.privateKey, passphrase = cur.passphrase, password = cur.password, wgConfig = cur.wgConfig,
                ovpnConfig = cur.ovpnConfig, ovpnUser = cur.ovpnUser, ovpnPassword = cur.ovpnPassword, vncPassword = cur.vncPassword,
            ) else s)
        }
        o.optJSONArray("clusters")?.let { a ->
            val cl = list(a) { Cluster.fromJson(it) }
            if (replace) app.clusters.all.value.filter { c -> cl.none { it.id == c.id } }.forEach { app.clusters.delete(it.id) }
            cl.forEach { app.clusters.upsert(it) }
        }
        app.shortcuts.importAll(list(arr("shortcuts")) { Shortcut.fromJson(it) }, replace)
        app.scenarios.importAll(list(arr("scenarios")) { Shortcut.fromJson(it) }, replace)
        o.optJSONObject("pult")?.let { p ->
            val boards = list(p.optJSONArray("boards") ?: JSONArray()) { Board.fromJson(it) }
            val sources = list(p.optJSONArray("sources") ?: JSONArray()) { DataSource.fromJson(it) }
            if (replace) {
                app.pult.boards.value.filter { b -> boards.none { it.id == b.id } }.forEach { app.pult.deleteBoard(it.id) }
                app.pult.sources.value.filter { s -> !s.isDemo && sources.none { it.id == s.id } }.forEach { app.pult.deleteSource(it.id) }
            }
            sources.forEach { s ->
                val cur = app.pult.source(s.id)
                app.pult.upsert(if (!o.optBoolean("secrets", true) && cur != null) s.copy(token = cur.token, headers = cur.headers) else s)
            }
            boards.forEach { app.pult.upsert(it) }
        }
        o.optJSONObject("webPanels")?.let { w -> w.keys().forEach { id -> WebPanels.save(id, list(w.getJSONArray(id)) { WebPanel.fromJson(it) }) } }
        o.optJSONObject("portForwards")?.let { w -> w.keys().forEach { id -> PortFwd.save(ctx, id, list(w.getJSONArray(id)) { PortFwd.fromJson(it) }) } }
        o.optJSONObject("settings")?.let { j ->
            val e = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            j.keys().forEach { k ->
                when (val v = j.get(k)) {
                    is Boolean -> e.putBoolean(k, v)
                    is Int -> e.putInt(k, v)
                    is Long -> e.putLong(k, v)
                    is String -> e.putString(k, v)
                    is JSONArray -> e.putStringSet(k, List(v.length()) { v.getString(it) }.toSet())
                }
            }
            e.apply()
            Settings.init(ctx)
            if (Settings.monitor.value) Monitor.schedule(ctx)
        }
    }
}
