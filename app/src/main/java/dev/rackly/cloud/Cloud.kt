package dev.rackly.cloud

import android.content.Context
import android.util.Base64
import dev.rackly.App
import dev.rackly.data.EncryptedJsonFile
import dev.rackly.target.ServerTarget
import dev.rackly.web.Forwards
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.PSSParameterSpec
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Аварийный доступ через API хостинга: список машин, перезагрузка и жёсткий сброс, питание,
 * rescue-режим и консоль — когда сам сервер по SSH уже не отвечает.
 */
data class CloudAccount(
    val id: String = UUID.randomUUID().toString(),
    val kind: String,
    val name: String,
    /** Токен API (Hetzner, DigitalOcean, Vultr, Timeweb), OAuth-токен или JSON ключа сервисного аккаунта (Яндекс), секрет токена (Proxmox). */
    val token: String = "",
    /** Яндекс: folderId. OpenStack: projectId. Proxmox: id токена user@pam!имя. */
    val scope: String = "",
    /** OpenStack: адрес Keystone. Proxmox: https://адрес:8006. */
    val url: String = "",
    val user: String = "",
    val password: String = "",
    /** OpenStack: домен пользователя. */
    val domain: String = "",
    val region: String = "",
    /** Proxmox: не проверять сертификат (самоподписанный). */
    val insecure: Boolean = false,
    /** Proxmox в локальной сети: ходить через SSH-туннель этого сервера Rackly. */
    val viaServerId: String = "",
) {
    fun toJson() = JSONObject().put("id", id).put("kind", kind).put("name", name).put("token", token).put("scope", scope).put("url", url)
        .put("user", user).put("password", password).put("domain", domain).put("region", region).put("insecure", insecure).put("via", viaServerId)

    companion object {
        fun fromJson(o: JSONObject) = CloudAccount(
            o.optString("id"), o.optString("kind"), o.optString("name"), o.optString("token"), o.optString("scope"), o.optString("url"),
            o.optString("user"), o.optString("password"), o.optString("domain"), o.optString("region"), o.optBoolean("insecure"), o.optString("via"),
        )
    }
}

data class CloudVm(
    val accountId: String, val id: String, val name: String, val status: String, val ips: List<String>,
    /** Proxmox: узел и тип (qemu/lxc). */
    val node: String = "", val type: String = "",
    val consoleUrl: String = "",
) {
    val running get() = status.lowercase() in setOf("running", "active", "on", "ok")
    fun toJson() = JSONObject().put("a", accountId).put("id", id).put("name", name).put("status", status).put("ips", JSONArray(ips))
        .put("node", node).put("type", type).put("console", consoleUrl)

    companion object {
        fun fromJson(o: JSONObject) = CloudVm(o.optString("a"), o.optString("id"), o.optString("name"), o.optString("status"),
            o.optJSONArray("ips")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty(), o.optString("node"), o.optString("type"), o.optString("console"))
    }
}

enum class VmAction(val label: String) {
    REBOOT("Перезагрузить"), RESET("Жёсткий сброс"), START("Включить"), STOP("Выключить"), RESCUE("Rescue-режим")
}

object Providers {
    const val HETZNER = "hetzner"
    const val DIGITALOCEAN = "digitalocean"
    const val VULTR = "vultr"
    const val TIMEWEB = "timeweb"
    const val YANDEX = "yandex"
    const val OPENSTACK = "openstack"
    const val VK = "vk"
    const val SELECTEL = "selectel"
    const val PROXMOX = "proxmox"

    val all = listOf(
        HETZNER to "Hetzner Cloud", DIGITALOCEAN to "DigitalOcean", VULTR to "Vultr", TIMEWEB to "Timeweb Cloud",
        YANDEX to "Yandex Cloud", VK to "VK Cloud", SELECTEL to "Selectel", OPENSTACK to "OpenStack (другой)", PROXMOX to "Proxmox VE",
    )

    fun label(kind: String) = all.firstOrNull { it.first == kind }?.second ?: kind

    /** Какие действия умеет провайдер. */
    fun actions(kind: String, vm: CloudVm): List<VmAction> = when (kind) {
        HETZNER, OPENSTACK, VK, SELECTEL -> VmAction.entries.toList()
        PROXMOX -> if (vm.type == "lxc") listOf(VmAction.REBOOT, VmAction.START, VmAction.STOP) else listOf(VmAction.REBOOT, VmAction.RESET, VmAction.START, VmAction.STOP)
        else -> listOf(VmAction.REBOOT, VmAction.RESET, VmAction.START, VmAction.STOP)
    }
}

class CloudStore(ctx: Context) {
    private val file = EncryptedJsonFile(File(ctx.filesDir, "cloud.bin"))
    private val _accounts = MutableStateFlow<List<CloudAccount>>(emptyList())
    val accounts: StateFlow<List<CloudAccount>> = _accounts
    private val _vms = MutableStateFlow<List<CloudVm>>(emptyList())
    /** Последние известные машины (для привязки к серверам Rackly без запроса в сеть). */
    val vms: StateFlow<List<CloudVm>> = _vms
    private val prefs = ctx.getSharedPreferences("cloud_links", Context.MODE_PRIVATE)

    init {
        runCatching {
            val o = file.read()?.optJSONObject(0) ?: return@runCatching
            _accounts.value = o.optJSONArray("accounts")?.let { a -> List(a.length()) { CloudAccount.fromJson(a.getJSONObject(it)) } }.orEmpty()
            _vms.value = o.optJSONArray("vms")?.let { a -> List(a.length()) { CloudVm.fromJson(a.getJSONObject(it)) } }.orEmpty()
        }
    }

    private fun save() {
        file.write(JSONArray().put(JSONObject()
            .put("accounts", JSONArray(_accounts.value.map { it.toJson() }))
            .put("vms", JSONArray(_vms.value.map { it.toJson() }))))
    }

    @Synchronized
    fun upsert(a: CloudAccount) {
        val cur = _accounts.value
        _accounts.value = if (cur.any { it.id == a.id }) cur.map { if (it.id == a.id) a else it } else cur + a
        save()
    }

    @Synchronized
    fun delete(id: String) {
        _accounts.value = _accounts.value.filterNot { it.id == id }
        _vms.value = _vms.value.filterNot { it.accountId == id }
        save()
    }

    @Synchronized
    fun setVms(accountId: String, list: List<CloudVm>) {
        _vms.value = _vms.value.filterNot { it.accountId == accountId } + list
        save()
    }

    fun account(id: String) = _accounts.value.firstOrNull { it.id == id }

    /** Привязка «сервер Rackly → машина»: вручную или автоматически по IP / имени. */
    fun linkFor(serverId: String, host: String, name: String): CloudVm? {
        prefs.getString(serverId, null)?.let { k -> _vms.value.firstOrNull { "${it.accountId}/${it.id}" == k }?.let { return it } }
        return _vms.value.firstOrNull { host in it.ips } ?: _vms.value.firstOrNull { it.name.equals(name, true) || it.name.equals(host, true) }
    }

    fun link(serverId: String, vm: CloudVm?) {
        if (vm == null) prefs.edit().remove(serverId).apply() else prefs.edit().putString(serverId, "${vm.accountId}/${vm.id}").apply()
    }
}

object Cloud {
    private val http by lazy { OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(40, TimeUnit.SECONDS).build() }
    private val insecureHttp by lazy {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<X509Certificate>, a: String) {}
            override fun checkServerTrusted(c: Array<X509Certificate>, a: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        http.newBuilder().sslSocketFactory(ssl.socketFactory, tm).hostnameVerifier { _, _ -> true }.build()
    }
    private val tokens = ConcurrentHashMap<String, Pair<Long, Pair<String, String>>>() // id аккаунта → (до, (токен, адрес compute))

    private suspend fun req(a: CloudAccount, method: String, url: String, body: JSONObject? = null, headers: Map<String, String> = emptyMap()): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            val rb = body?.toString()?.toRequestBody("application/json".toMediaType()) ?: if (method == "POST") "".toRequestBody(null) else null
            val r = Request.Builder().url(url).method(method, rb).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
            (if (a.insecure) insecureHttp else http).newCall(r).execute().use { it.code to (it.body?.string().orEmpty()) }
        }

    private fun check(code: Int, text: String, what: String): String {
        if (code in 200..299) return text
        val msg = runCatching {
            val o = JSONObject(text)
            o.optJSONObject("error")?.let { e -> e.optString("message").ifEmpty { e.optString("code") } }
                ?: o.optString("message").ifEmpty { o.optString("error_message") }.ifEmpty { o.optString("errors") }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: text.take(200)
        throw IOException("$what: HTTP $code" + if (code == 401 || code == 403) " — проверьте токен и его права. $msg" else " — $msg")
    }

    /** Все IPv4 из ответа (у провайдеров разная структура). */
    private fun ips(o: Any?): List<String> {
        val out = LinkedHashSet<String>()
        fun walk(x: Any?) {
            when (x) {
                is JSONObject -> x.keys().forEach { walk(x.get(it)) }
                is JSONArray -> for (i in 0 until x.length()) walk(x.get(i))
                is String -> if (Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(x) && !x.startsWith("0.") && !x.startsWith("255.")) out += x
            }
        }
        walk(o)
        return out.toList()
    }

    // ---------- Яндекс: IAM-токен из OAuth-токена или ключа сервисного аккаунта ----------

    private suspend fun yandexToken(a: CloudAccount): String {
        tokens[a.id]?.let { (until, v) -> if (System.currentTimeMillis() < until) return v.first }
        val t = a.token.trim()
        val body = if (t.startsWith("{")) JSONObject().put("jwt", yandexJwt(JSONObject(t))) else JSONObject().put("yandexPassportOauthToken", t)
        val (code, text) = req(a, "POST", "https://iam.api.cloud.yandex.net/iam/v1/tokens", body)
        val iam = JSONObject(check(code, text, "Яндекс IAM")).getString("iamToken")
        tokens[a.id] = (System.currentTimeMillis() + 50 * 60_000) to (iam to "")
        return iam
    }

    /** JWT (PS256) из авторизованного ключа сервисного аккаунта (JSON из консоли Yandex Cloud). */
    private fun yandexJwt(key: JSONObject): String {
        fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val now = System.currentTimeMillis() / 1000
        val header = JSONObject().put("typ", "JWT").put("alg", "PS256").put("kid", key.getString("id"))
        val payload = JSONObject().put("aud", "https://iam.api.cloud.yandex.net/iam/v1/tokens").put("iss", key.getString("service_account_id"))
            .put("iat", now).put("exp", now + 3600)
        val signingInput = b64(header.toString().toByteArray()) + "." + b64(payload.toString().toByteArray())
        val pem = key.getString("private_key").lines().filter { !it.startsWith("-----") && !it.startsWith("PLEASE") && it.isNotBlank() }.joinToString("")
        val pk = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.decode(pem, Base64.DEFAULT)))
        val sig = Signature.getInstance("SHA256withRSA/PSS").apply {
            setParameter(PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1))
            initSign(pk)
            update(signingInput.toByteArray())
        }.sign()
        return signingInput + "." + b64(sig)
    }

    // ---------- OpenStack (VK Cloud, Selectel и др.): токен Keystone и адрес Nova из каталога ----------

    private suspend fun openstack(a: CloudAccount): Pair<String, String> {
        tokens[a.id]?.let { (until, v) -> if (System.currentTimeMillis() < until) return v }
        val auth = JSONObject().put("auth", JSONObject()
            .put("identity", JSONObject().put("methods", JSONArray().put("password"))
                .put("password", JSONObject().put("user", JSONObject().put("name", a.user).put("password", a.password)
                    .put("domain", JSONObject().put("name", a.domain.ifBlank { "Default" })))))
            .put("scope", JSONObject().put("project", JSONObject().put("id", a.scope))))
        val url = a.url.trimEnd('/') + "/auth/tokens"
        val (token, text) = withContext(Dispatchers.IO) {
            val r = Request.Builder().url(url).post(auth.toString().toRequestBody("application/json".toMediaType())).build()
            http.newCall(r).execute().use { resp ->
                val t = resp.body?.string().orEmpty()
                check(resp.code, t, "Keystone")
                (resp.header("X-Subject-Token") ?: throw IOException("Keystone не вернул токен")) to t
            }
        }
        val catalog = JSONObject(text).getJSONObject("token").optJSONArray("catalog") ?: JSONArray()
        var compute = ""
        for (i in 0 until catalog.length()) {
            val s = catalog.getJSONObject(i)
            if (s.optString("type") != "compute") continue
            val eps = s.optJSONArray("endpoints") ?: continue
            val list = (0 until eps.length()).map { eps.getJSONObject(it) }.filter { it.optString("interface") == "public" }
            compute = (list.firstOrNull { a.region.isNotBlank() && (it.optString("region") == a.region || it.optString("region_id") == a.region) } ?: list.firstOrNull())
                ?.optString("url").orEmpty()
        }
        if (compute.isEmpty()) throw IOException("В каталоге Keystone нет сервиса compute" + if (a.region.isNotBlank()) " для региона ${a.region}" else "")
        val v = token to compute.trimEnd('/')
        tokens[a.id] = (System.currentTimeMillis() + 50 * 60_000) to v
        return v
    }

    // ---------- Proxmox: адрес (напрямую или через SSH-туннель) ----------

    private suspend fun proxmoxBase(ctx: Context, a: CloudAccount): String {
        val u = a.url.trimEnd('/')
        if (a.viaServerId.isBlank()) return u
        val app = ctx.applicationContext as App
        val server = app.store.get(a.viaServerId) ?: throw IOException("Сервер для туннеля удалён")
        dev.rackly.ssh.Connector.exec(ctx, server, "true", 20)
        val p = android.net.Uri.parse(u)
        val lp = withContext(Dispatchers.IO) { Forwards.localPort(ctx, ServerTarget(server), p.host ?: "127.0.0.1", if (p.port > 0) p.port else 8006) }
        return "https://127.0.0.1:$lp"
    }

    private fun pveAuth(a: CloudAccount) = mapOf("Authorization" to "PVEAPIToken=${a.scope}=${a.token}")

    // ---------- список машин ----------

    suspend fun list(ctx: Context, a: CloudAccount): List<CloudVm> {
        val bearer = mapOf("Authorization" to "Bearer ${a.token.trim()}")
        return when (a.kind) {
            Providers.HETZNER -> {
                val (c, t) = req(a, "GET", "https://api.hetzner.cloud/v1/servers?per_page=50", headers = bearer)
                val arr = JSONObject(check(c, t, "Hetzner")).optJSONArray("servers") ?: JSONArray()
                (0 until arr.length()).map { arr.getJSONObject(it) }.map { s ->
                    CloudVm(a.id, s.optString("id"), s.optString("name"), s.optString("status"), ips(s.optJSONObject("public_net")) + ips(s.optJSONArray("private_net")),
                        consoleUrl = "https://console.hetzner.cloud/")
                }
            }
            Providers.DIGITALOCEAN -> {
                val (c, t) = req(a, "GET", "https://api.digitalocean.com/v2/droplets?per_page=200", headers = bearer)
                val arr = JSONObject(check(c, t, "DigitalOcean")).optJSONArray("droplets") ?: JSONArray()
                (0 until arr.length()).map { arr.getJSONObject(it) }.map { s ->
                    CloudVm(a.id, s.optString("id"), s.optString("name"), s.optString("status"), ips(s.optJSONObject("networks")),
                        consoleUrl = "https://cloud.digitalocean.com/droplets/${s.optString("id")}")
                }
            }
            Providers.VULTR -> {
                val (c, t) = req(a, "GET", "https://api.vultr.com/v2/instances?per_page=500", headers = bearer)
                val arr = JSONObject(check(c, t, "Vultr")).optJSONArray("instances") ?: JSONArray()
                (0 until arr.length()).map { arr.getJSONObject(it) }.map { s ->
                    CloudVm(a.id, s.optString("id"), s.optString("label").ifBlank { s.optString("hostname") },
                        s.optString("power_status").ifBlank { s.optString("status") }, listOf(s.optString("main_ip"), s.optString("internal_ip")).filter { it.isNotBlank() && it != "0.0.0.0" },
                        consoleUrl = s.optString("kvm"))
                }
            }
            Providers.TIMEWEB -> {
                val (c, t) = req(a, "GET", "https://api.timeweb.cloud/api/v1/servers?limit=100", headers = bearer)
                val arr = JSONObject(check(c, t, "Timeweb")).optJSONArray("servers") ?: JSONArray()
                (0 until arr.length()).map { arr.getJSONObject(it) }.map { s ->
                    CloudVm(a.id, s.optString("id"), s.optString("name"), s.optString("status"), ips(s.optJSONArray("networks")),
                        consoleUrl = "https://timeweb.cloud/my/servers/${s.optString("id")}")
                }
            }
            Providers.YANDEX -> {
                if (a.scope.isBlank()) throw IOException("Укажите ID каталога (folderId)")
                val (c, t) = req(a, "GET", "https://compute.api.cloud.yandex.net/compute/v1/instances?folderId=${a.scope.trim()}&pageSize=1000",
                    headers = mapOf("Authorization" to "Bearer ${yandexToken(a)}"))
                val arr = JSONObject(check(c, t, "Yandex Cloud")).optJSONArray("instances") ?: JSONArray()
                (0 until arr.length()).map { arr.getJSONObject(it) }.map { s ->
                    CloudVm(a.id, s.optString("id"), s.optString("name"), s.optString("status"), ips(s.optJSONArray("networkInterfaces")),
                        consoleUrl = "https://console.yandex.cloud/folders/${a.scope.trim()}/compute/instance/${s.optString("id")}/serial-console")
                }
            }
            Providers.OPENSTACK, Providers.VK, Providers.SELECTEL -> {
                val (tok, compute) = openstack(a)
                val (c, t) = req(a, "GET", "$compute/servers/detail", headers = mapOf("X-Auth-Token" to tok))
                val arr = JSONObject(check(c, t, "OpenStack")).optJSONArray("servers") ?: JSONArray()
                (0 until arr.length()).map { arr.getJSONObject(it) }.map { s ->
                    CloudVm(a.id, s.optString("id"), s.optString("name"), s.optString("status"), ips(s.optJSONObject("addresses")))
                }
            }
            Providers.PROXMOX -> {
                val base = proxmoxBase(ctx, a)
                val (c, t) = req(a, "GET", "$base/api2/json/cluster/resources?type=vm", headers = pveAuth(a))
                val arr = JSONObject(check(c, t, "Proxmox")).optJSONArray("data") ?: JSONArray()
                (0 until arr.length()).map { arr.getJSONObject(it) }.filter { it.optInt("template") != 1 }.map { s ->
                    val type = s.optString("type")
                    val vmid = s.optString("vmid")
                    CloudVm(a.id, vmid, s.optString("name").ifBlank { "VM $vmid" }, s.optString("status"), emptyList(), node = s.optString("node"), type = type,
                        consoleUrl = "${a.url.trimEnd('/')}/?console=${if (type == "lxc") "lxc" else "kvm"}&novnc=1&vmid=$vmid&node=${s.optString("node")}")
                }
            }
            else -> throw IOException("Неизвестный провайдер")
        }.also { (ctx.applicationContext as App).cloud.setVms(a.id, it) }
    }

    // ---------- действия ----------

    /** Выполнить действие. Возвращает текст для пользователя (для rescue — пароль). */
    suspend fun act(ctx: Context, a: CloudAccount, vm: CloudVm, action: VmAction): String {
        val bearer = mapOf("Authorization" to "Bearer ${a.token.trim()}")
        val what = Providers.label(a.kind)
        return when (a.kind) {
            Providers.HETZNER -> {
                val path = when (action) { VmAction.REBOOT -> "reboot"; VmAction.RESET -> "reset"; VmAction.START -> "poweron"; VmAction.STOP -> "shutdown"; VmAction.RESCUE -> "enable_rescue" }
                val body = if (action == VmAction.RESCUE) JSONObject().put("type", "linux64") else null
                val (c, t) = req(a, "POST", "https://api.hetzner.cloud/v1/servers/${vm.id}/actions/$path", body, bearer)
                val o = JSONObject(check(c, t, what))
                if (action == VmAction.RESCUE) {
                    // Rescue включается при следующей загрузке — сразу делаем сброс
                    req(a, "POST", "https://api.hetzner.cloud/v1/servers/${vm.id}/actions/reset", null, bearer)
                    "Rescue включён, сервер перезагружается в него. Вход: ssh root@${vm.ips.firstOrNull() ?: "IP"}, пароль: ${o.optString("root_password")}"
                } else "Команда отправлена"
            }
            Providers.DIGITALOCEAN -> {
                val type = when (action) { VmAction.REBOOT -> "reboot"; VmAction.RESET -> "power_cycle"; VmAction.START -> "power_on"; VmAction.STOP -> "shutdown"; else -> throw IOException("Не поддерживается") }
                val (c, t) = req(a, "POST", "https://api.digitalocean.com/v2/droplets/${vm.id}/actions", JSONObject().put("type", type), bearer)
                check(c, t, what); "Команда отправлена"
            }
            Providers.VULTR -> {
                val path = when (action) { VmAction.REBOOT, VmAction.RESET -> "reboot"; VmAction.START -> "start"; VmAction.STOP -> "halt"; else -> throw IOException("Не поддерживается") }
                val (c, t) = req(a, "POST", "https://api.vultr.com/v2/instances/${vm.id}/$path", JSONObject(), bearer)
                check(c, t, what); "Команда отправлена"
            }
            Providers.TIMEWEB -> {
                val act = when (action) { VmAction.REBOOT -> "reboot"; VmAction.RESET -> "hard_reboot"; VmAction.START -> "start"; VmAction.STOP -> "shutdown"; else -> throw IOException("Не поддерживается") }
                val (c, t) = req(a, "POST", "https://api.timeweb.cloud/api/v1/servers/${vm.id}/action", JSONObject().put("action", act), bearer)
                check(c, t, what); "Команда отправлена"
            }
            Providers.YANDEX -> {
                // У Яндекса нет мягкой перезагрузки через гостевую ОС: restart — это перезапуск ВМ
                val op = when (action) { VmAction.REBOOT, VmAction.RESET -> "restart"; VmAction.START -> "start"; VmAction.STOP -> "stop"; else -> throw IOException("Не поддерживается") }
                val (c, t) = req(a, "POST", "https://compute.api.cloud.yandex.net/compute/v1/instances/${vm.id}:$op", JSONObject(),
                    mapOf("Authorization" to "Bearer ${yandexToken(a)}"))
                check(c, t, what); "Команда отправлена"
            }
            Providers.OPENSTACK, Providers.VK, Providers.SELECTEL -> {
                val (tok, compute) = openstack(a)
                val body = when (action) {
                    VmAction.REBOOT -> JSONObject().put("reboot", JSONObject().put("type", "SOFT"))
                    VmAction.RESET -> JSONObject().put("reboot", JSONObject().put("type", "HARD"))
                    VmAction.START -> JSONObject().put("os-start", JSONObject.NULL)
                    VmAction.STOP -> JSONObject().put("os-stop", JSONObject.NULL)
                    VmAction.RESCUE -> JSONObject().put("rescue", JSONObject())
                }
                val (c, t) = req(a, "POST", "$compute/servers/${vm.id}/action", body, mapOf("X-Auth-Token" to tok))
                val text = check(c, t, what)
                if (action == VmAction.RESCUE) "Сервер загружается в rescue. Пароль: " + (runCatching { JSONObject(text).optString("adminPass") }.getOrNull() ?: "—") +
                    ". Выйти из rescue — в панели провайдера (unrescue)." else "Команда отправлена"
            }
            Providers.PROXMOX -> {
                val op = when (action) { VmAction.REBOOT -> "reboot"; VmAction.RESET -> "reset"; VmAction.START -> "start"; VmAction.STOP -> "shutdown"; else -> throw IOException("Не поддерживается") }
                val base = proxmoxBase(ctx, a)
                val (c, t) = req(a, "POST", "$base/api2/json/nodes/${vm.node}/${vm.type.ifBlank { "qemu" }}/${vm.id}/status/$op", null, pveAuth(a))
                check(c, t, what); "Команда отправлена"
            }
            else -> throw IOException("Неизвестный провайдер")
        }
    }

    /** Консоль: текст последовательного порта (Яндекс) или ссылка на веб-консоль (OpenStack noVNC, остальные — страница панели). */
    suspend fun console(ctx: Context, a: CloudAccount, vm: CloudVm): Pair<String?, String?> {
        return when (a.kind) {
            Providers.YANDEX -> {
                val (c, t) = req(a, "GET", "https://compute.api.cloud.yandex.net/compute/v1/instances/${vm.id}:serialPortOutput",
                    headers = mapOf("Authorization" to "Bearer ${yandexToken(a)}"))
                JSONObject(check(c, t, "Yandex Cloud")).optString("contents").takeLast(20_000) to vm.consoleUrl
            }
            Providers.OPENSTACK, Providers.VK, Providers.SELECTEL -> {
                val (tok, compute) = openstack(a)
                val (c, t) = req(a, "POST", "$compute/servers/${vm.id}/action", JSONObject().put("os-getVNCConsole", JSONObject().put("type", "novnc")), mapOf("X-Auth-Token" to tok))
                null to JSONObject(check(c, t, "OpenStack")).optJSONObject("console")?.optString("url")
            }
            else -> null to vm.consoleUrl.ifBlank { null }
        }
    }
}
