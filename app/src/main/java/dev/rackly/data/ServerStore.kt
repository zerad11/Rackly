package dev.rackly.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

const val DEMO_HOST = "demo"

data class Server(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val host: String,
    val port: Int = 22,
    val user: String = "root",
    val privateKey: String,
    val passphrase: String = "",
    /** Пароль SSH — вместо ключа или вместе с ним. */
    val password: String = "",
    /** Сначала пробовать подключиться без VPN (например, дома в той же сети). */
    val directFirst: Boolean = true,
    /** Конфиг WireGuard (формат wg-quick). Пусто — подключаемся напрямую. */
    val wgConfig: String = "",
    /** Конфиг OpenVPN (.ovpn). Используется, если нет WireGuard. */
    val ovpnConfig: String = "",
    val ovpnUser: String = "",
    val ovpnPassword: String = "",
    /** VNC на самом сервере, подключение через SSH-туннель к 127.0.0.1:vncPort. */
    val vncPort: Int = 5900,
    val vncPassword: String = "",
    /** Терминал через mosh (UDP): переживает смену сети и плохую связь. */
    val mosh: Boolean = false,
    /** Подключаться через другой сервер (jump host / бастион): id сервера или пусто. */
    val jumpId: String = "",
) {
    val address: String
        get() = if (isDemo) "демо-режим" else "$user@$host" + if (port != 22) ":$port" else ""

    /** Демо-сервер: статистика и ответы генерируются в приложении, сеть не нужна. */
    val isDemo: Boolean get() = host == DEMO_HOST

    val usesWireGuard: Boolean get() = wgConfig.isNotBlank() && !isDemo
    val usesOpenVpn: Boolean get() = !usesWireGuard && ovpnConfig.isNotBlank() && !isDemo
    val usesVpn: Boolean get() = usesWireGuard || usesOpenVpn
    val vpnLabel: String get() = if (usesWireGuard) "WireGuard" else if (usesOpenVpn) "OpenVPN" else ""

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("host", host).put("port", port)
        .put("user", user).put("key", privateKey).put("pass", passphrase).put("wg", wgConfig)
        .put("sshPass", password).put("direct", directFirst)
        .put("ovpn", ovpnConfig).put("ovpnUser", ovpnUser).put("ovpnPass", ovpnPassword)
        .put("vncPort", vncPort).put("vncPass", vncPassword).put("mosh", mosh).put("jump", jumpId)

    companion object {
        fun fromJson(o: JSONObject) = Server(
            id = o.getString("id"),
            name = o.getString("name"),
            host = o.getString("host"),
            port = o.optInt("port", 22),
            user = o.optString("user", "root"),
            privateKey = o.getString("key"),
            passphrase = o.optString("pass", ""),
            wgConfig = o.optString("wg", ""),
            password = o.optString("sshPass", ""),
            directFirst = o.optBoolean("direct", true),
            ovpnConfig = o.optString("ovpn", ""),
            ovpnUser = o.optString("ovpnUser", ""),
            ovpnPassword = o.optString("ovpnPass", ""),
            vncPort = o.optInt("vncPort", 5900),
            vncPassword = o.optString("vncPass", ""),
            mosh = o.optBoolean("mosh", false),
            jumpId = o.optString("jump", ""),
        )

        fun demo() = Server(name = "Демо-сервер", host = DEMO_HOST, user = "demo", privateKey = "demo")
    }
}

/**
 * Список серверов (вместе с приватными ключами и конфигами WG) хранится одним файлом,
 * зашифрованным AES-256-GCM. Ключ шифрования живёт в Android Keystore и не покидает устройство.
 */
class ServerStore(context: Context) {
    private val file = EncryptedJsonFile(File(context.filesDir, "servers.bin"))
    private val _servers = MutableStateFlow(load())
    val servers: StateFlow<List<Server>> = _servers

    fun get(id: String): Server? = _servers.value.firstOrNull { it.id == id }

    @Synchronized
    fun upsert(server: Server) {
        val cur = _servers.value
        save(
            if (cur.any { it.id == server.id }) cur.map { if (it.id == server.id) server else it }
            else cur + server
        )
    }

    @Synchronized
    fun delete(id: String) = save(_servers.value.filterNot { it.id == id })

    private fun save(list: List<Server>) {
        file.write(JSONArray().apply { list.forEach { put(it.toJson()) } })
        _servers.value = list
    }

    private fun load(): List<Server> = runCatching {
        val arr = file.read() ?: return emptyList()
        List(arr.length()) { Server.fromJson(arr.getJSONObject(it)) }
    }.getOrDefault(emptyList())
}

/** JSON-массив в зашифрованном файле с атомарной записью. */
class EncryptedJsonFile(private val file: File) {
    val exists: Boolean get() = file.exists()

    fun read(): JSONArray? {
        if (!file.exists()) return null
        return JSONArray(String(Crypto.decrypt(file.readBytes())))
    }

    fun write(arr: JSONArray) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(Crypto.encrypt(arr.toString().toByteArray()))
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }
}

private object Crypto {
    private const val ALIAS = "rackly_master"
    private const val IV_LEN = 12

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun encrypt(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        return c.iv + c.doFinal(plain)
    }

    fun decrypt(data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, IV_LEN))
        return c.doFinal(data, IV_LEN, data.size - IV_LEN)
    }
}
