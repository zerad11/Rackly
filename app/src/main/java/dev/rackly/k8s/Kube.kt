package dev.rackly.k8s

import android.content.Context
import android.util.Base64
import dev.rackly.data.EncryptedJsonFile
import dev.rackly.data.Server
import dev.rackly.web.Forwards
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.openssl.PEMKeyPair
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter
import org.json.JSONArray
import org.json.JSONObject
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.net.URI
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Кластер из kubeconfig. viaServerId — ходить к API через SSH-туннель этого сервера. */
data class Cluster(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val kubeconfig: String,
    val context: String? = null,
    val viaServerId: String? = null,
    /** Свой VPN кластера: запросы к API идут с телефона через него (WireGuard важнее OpenVPN). */
    val wgConfig: String = "",
    val ovpnConfig: String = "",
    val ovpnUser: String = "",
    val ovpnPassword: String = "",
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("kc", kubeconfig)
        .put("ctx", context).put("via", viaServerId)
        .put("wg", wgConfig).put("ovpn", ovpnConfig).put("ovpnUser", ovpnUser).put("ovpnPass", ovpnPassword)

    val usesVpn get() = viaServerId == null && (wgConfig.isNotBlank() || ovpnConfig.isNotBlank())
    val vpnLabel get() = if (wgConfig.isNotBlank()) "WireGuard" else "OpenVPN"

    /** VPN кластера в виде «сервера» — так его поднимает тот же код, что и для серверов. */
    fun vpnServer(apiHost: String): Server? = if (!usesVpn) null else Server(
        id = "k8s:$id", name = "☸ $name", host = apiHost, privateKey = "", directFirst = false,
        wgConfig = wgConfig, ovpnConfig = if (wgConfig.isNotBlank()) "" else ovpnConfig,
        ovpnUser = ovpnUser, ovpnPassword = ovpnPassword,
    )

    companion object {
        fun fromJson(o: JSONObject) = Cluster(
            o.getString("id"), o.getString("name"), o.getString("kc"),
            if (o.isNull("ctx")) null else o.optString("ctx"),
            if (o.isNull("via")) null else o.optString("via"),
            wgConfig = o.optString("wg"), ovpnConfig = o.optString("ovpn"),
            ovpnUser = o.optString("ovpnUser"), ovpnPassword = o.optString("ovpnPass"),
        )
    }
}

/** Кластеры хранятся зашифрованными, как и серверы (в kubeconfig ключи доступа). */
class ClusterStore(ctx: Context) {
    private val file = EncryptedJsonFile(File(ctx.filesDir, "clusters.bin"))
    private val _all = MutableStateFlow(load())
    val all: StateFlow<List<Cluster>> = _all

    fun get(id: String) = _all.value.firstOrNull { it.id == id }

    @Synchronized
    fun upsert(c: Cluster) {
        val cur = _all.value
        save(if (cur.any { it.id == c.id }) cur.map { if (it.id == c.id) c else it } else cur + c)
    }

    @Synchronized
    fun delete(id: String) = save(_all.value.filterNot { it.id == id })

    private fun save(list: List<Cluster>) {
        file.write(JSONArray().apply { list.forEach { put(it.toJson()) } })
        _all.value = list
    }

    private fun load(): List<Cluster> = runCatching {
        val arr = file.read() ?: return emptyList()
        List(arr.length()) { Cluster.fromJson(arr.getJSONObject(it)) }
    }.getOrDefault(emptyList())
}

/** Нужное из kubeconfig для одного контекста. */
class KubeConfig(
    val contexts: List<String>,
    val context: String,
    val server: String,
    val namespace: String?,
    val caPem: ByteArray?,
    val insecure: Boolean,
    val certPem: ByteArray?,
    val keyPem: ByteArray?,
    val token: String?,
    val username: String?,
    val password: String?,
) {
    companion object {
        @Suppress("UNCHECKED_CAST")
        fun parse(text: String, contextName: String? = null): KubeConfig {
            val root = Load(LoadSettings.builder().build()).loadFromString(text) as? Map<String, Any?>
                ?: throw IOException("Это не kubeconfig")
            fun list(key: String) = (root[key] as? List<Map<String, Any?>>).orEmpty()
            fun named(key: String, name: String?, inner: String) =
                list(key).firstOrNull { it["name"] == name }?.get(inner) as? Map<String, Any?>

            val contexts = list("contexts").mapNotNull { it["name"] as? String }
            val ctxName = contextName?.takeIf { it in contexts } ?: (root["current-context"] as? String) ?: contexts.firstOrNull()
                ?: throw IOException("В kubeconfig нет контекстов")
            val ctx = named("contexts", ctxName, "context") ?: throw IOException("Контекст $ctxName не найден")
            val cluster = named("clusters", ctx["cluster"] as? String, "cluster") ?: throw IOException("Кластер для контекста $ctxName не найден")
            val user = named("users", ctx["user"] as? String, "user") ?: emptyMap()
            if (user["exec"] != null || user["auth-provider"] != null) {
                throw IOException("Вход через exec/auth-provider (aws, gke, oidc) не поддерживается — нужен kubeconfig с токеном или клиентским сертификатом.")
            }
            if (cluster["certificate-authority"] != null && cluster["certificate-authority-data"] == null) {
                throw IOException("Сертификат кластера указан путём к файлу — нужен kubeconfig со встроенным certificate-authority-data (kubectl config view --raw --minify).")
            }
            if (user["client-certificate"] != null && user["client-certificate-data"] == null) {
                throw IOException("Сертификат пользователя указан путём к файлу — экспортируйте: kubectl config view --raw --minify --flatten.")
            }
            fun b64(v: Any?) = (v as? String)?.let { Base64.decode(it.trim(), Base64.DEFAULT) }
            return KubeConfig(
                contexts = contexts,
                context = ctxName,
                server = cluster["server"] as? String ?: throw IOException("В кластере нет адреса server"),
                namespace = ctx["namespace"] as? String,
                caPem = b64(cluster["certificate-authority-data"]),
                insecure = cluster["insecure-skip-tls-verify"] == true,
                certPem = b64(user["client-certificate-data"]),
                keyPem = b64(user["client-key-data"]),
                token = user["token"] as? String,
                username = user["username"] as? String,
                password = user["password"] as? String,
            )
        }
    }
}

class KubeException(val code: Int, message: String) : IOException(message)

/** Клиент Kubernetes API. Все вызовы — из фонового потока (или через suspend-обёртки). */
class KubeClient private constructor(
    private val http: OkHttpClient,
    private val base: String,
    private val kc: KubeConfig,
) {
    val defaultNamespace: String? get() = kc.namespace

    private fun request(path: String): Request.Builder {
        val b = Request.Builder().url(base + path)
        kc.token?.let { b.header("Authorization", "Bearer $it") }
        if (kc.token == null && kc.username != null) {
            b.header("Authorization", okhttp3.Credentials.basic(kc.username, kc.password.orEmpty()))
        }
        return b
    }

    private fun exec(req: Request): String = http.newCall(req).execute().use { r ->
        val body = r.body?.string().orEmpty()
        if (!r.isSuccessful) {
            val msg = runCatching { JSONObject(body).optString("message") }.getOrNull()?.takeIf { it.isNotBlank() } ?: body.take(300)
            throw KubeException(r.code, when (r.code) {
                401 -> "Kubernetes не принял учётные данные (401). $msg"
                403 -> "Нет прав (403): $msg"
                404 -> "Не найдено (404): $msg"
                else -> "Kubernetes ответил ${r.code}: $msg"
            })
        }
        body
    }

    suspend fun get(path: String): JSONObject = withContext(Dispatchers.IO) { JSONObject(exec(request(path).get().build())) }

    suspend fun text(path: String): String = withContext(Dispatchers.IO) { exec(request(path).get().build()) }

    suspend fun delete(path: String): String = withContext(Dispatchers.IO) { exec(request(path).delete().build()) }

    suspend fun patch(path: String, json: String, type: String = "application/merge-patch+json"): String = withContext(Dispatchers.IO) {
        exec(request(path).patch(json.toRequestBody(type.toMediaType())).build())
    }

    /** Произвольный запрос (прокси сервисов для Пульта): код ответа и тело, без разбора ошибок. */
    suspend fun call(method: String, path: String, body: String?, contentType: String?, headers: List<Pair<String, String>>): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            val noBody = method == "GET" || method == "HEAD"
            val rb = if (noBody) null else (body ?: "").toRequestBody((contentType ?: "application/json").toMediaType())
            val b = request(path)
            headers.forEach { (k, v) -> if (!k.equals("Authorization", true)) b.header(k, v) }
            http.newCall(b.method(method, rb).build()).execute().use { r -> r.code to (r.body?.string().orEmpty()) }
        }

    suspend fun post(path: String, json: String): String = withContext(Dispatchers.IO) {
        exec(request(path).post(json.toRequestBody("application/json".toMediaType())).build())
    }

    suspend fun put(path: String, json: String): String = withContext(Dispatchers.IO) {
        exec(request(path).put(json.toRequestBody("application/json".toMediaType())).build())
    }

    /** Поток строк (логи с follow=true). Блокирующий: читает, пока не закроют. */
    fun streamLines(path: String, onCall: (okhttp3.Call) -> Unit, onLine: (String) -> Unit) {
        val call = wsHttp.newCall(request(path).get().build())
        onCall(call)
        call.execute().use { r ->
            if (!r.isSuccessful) {
                val body = r.body?.string().orEmpty()
                val msg = runCatching { JSONObject(body).optString("message") }.getOrNull()?.takeIf { it.isNotBlank() } ?: body.take(300)
                throw KubeException(r.code, "Kubernetes ответил ${r.code}: $msg")
            }
            val src = r.body?.source() ?: return
            while (!src.exhausted()) {
                val line = src.readUtf8Line() ?: break
                onLine(line)
            }
        }
    }

    /** Без таймаута чтения — для exec, port-forward и follow-логов. */
    private val wsHttp by lazy {
        http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(20, TimeUnit.SECONDS).build()
    }

    /**
     * WebSocket к API по протоколу v4.channel.k8s.io (exec, port-forward): первый байт кадра — номер канала.
     * Блокирующий: ждёт открытия или ошибки.
     */
    fun openSocket(path: String, onFrame: (Int, ByteArray) -> Unit, onClosed: (String?) -> Unit): okhttp3.WebSocket {
        val opened = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        var failure: Exception? = null
        val req = request(path).header("Sec-WebSocket-Protocol", "v4.channel.k8s.io").build()
        val ws = wsHttp.newWebSocket(req, object : okhttp3.WebSocketListener() {
            override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) {
                opened.countDown()
            }

            override fun onMessage(webSocket: okhttp3.WebSocket, bytes: okio.ByteString) {
                if (bytes.size > 0) onFrame(bytes[0].toInt() and 0xff, bytes.substring(1).toByteArray())
            }

            override fun onClosing(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (done.compareAndSet(false, true)) onClosed(null)
            }

            override fun onClosed(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
                if (done.compareAndSet(false, true)) onClosed(null)
            }

            override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) {
                if (opened.count > 0) {
                    val body = runCatching { response?.body?.string() }.getOrNull().orEmpty()
                    val msg = runCatching { JSONObject(body).optString("message") }.getOrNull()?.takeIf { it.isNotBlank() } ?: body.take(300)
                    failure = when {
                        response != null && response.code >= 400 -> KubeException(response.code, when (response.code) {
                            401 -> "Kubernetes не принял учётные данные (401). $msg"
                            403 -> "Нет прав (403): $msg"
                            404 -> "Не найдено (404): $msg"
                            else -> "Kubernetes ответил ${response.code}: $msg"
                        })
                        t is Exception -> t
                        else -> IOException(t.message, t)
                    }
                    opened.countDown()
                } else if (done.compareAndSet(false, true)) {
                    onClosed(t.message ?: t.javaClass.simpleName)
                }
            }
        })
        if (!opened.await(25, TimeUnit.SECONDS)) {
            ws.cancel()
            throw IOException("Kubernetes не ответил за 25 с")
        }
        failure?.let { throw it }
        return ws
    }

    companion object {
        /** Готовит клиент: TLS из kubeconfig, при необходимости — SSH-туннель через сервер. */
        suspend fun create(ctx: Context, cluster: Cluster, via: Server?): KubeClient = withContext(Dispatchers.IO) {
            val kc = KubeConfig.parse(cluster.kubeconfig, cluster.context)
            val uri = URI(kc.server)
            val host = uri.host ?: throw IOException("Неверный адрес API: ${kc.server}")
            if (host == DemoKube.HOST) return@withContext KubeClient(DemoKube.http(), "https://$host", kc)
            val port = if (uri.port > 0) uri.port else if (uri.scheme == "http") 80 else 443

            val trust: X509TrustManager = when {
                kc.insecure -> TrustAll
                kc.caPem != null -> {
                    val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
                    CertificateFactory.getInstance("X.509").generateCertificates(kc.caPem.inputStream())
                        .forEachIndexed { i, c -> ks.setCertificateEntry("ca$i", c) }
                    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
                    tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
                }
                else -> {
                    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
                    tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
                }
            }
            val keyManagers = if (kc.certPem != null && kc.keyPem != null) {
                val certs = CertificateFactory.getInstance("X.509").generateCertificates(kc.certPem.inputStream())
                    .map { it as X509Certificate }.toTypedArray()
                val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
                ks.setKeyEntry("client", privateKey(kc.keyPem), CharArray(0), certs)
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, CharArray(0)) }.keyManagers
            } else null
            val ssl = SSLContext.getInstance("TLS").apply { init(keyManagers, arrayOf(trust), SecureRandom()) }

            // Через сервер: локальный порт → SSH → host:port. Сертификат проверяем по настоящему имени API.
            val base = if (via != null) {
                val lp = Forwards.localPort(ctx, dev.rackly.target.ServerTarget(via), host, port)
                "${uri.scheme}://127.0.0.1:$lp"
            } else "${uri.scheme}://$host:$port"
            val prefix = uri.path.orEmpty().trimEnd('/')

            // Свой VPN кластера: поднимаем сейчас (понятные ошибки, разрешение на VPN) и перед каждым запросом
            val vpn = cluster.vpnServer(host)
            val socks = vpn?.let { dev.rackly.ssh.Vpn.ensure(ctx, it) }
            val app = ctx.applicationContext

            val http = OkHttpClient.Builder()
                .apply {
                    if (vpn != null) addInterceptor { chain ->
                        kotlinx.coroutines.runBlocking { dev.rackly.ssh.Vpn.ensure(app, vpn) }
                        chain.proceed(chain.request())
                    }
                    // WireGuard внутри приложения: соединения идут через SOCKS-прокси туннеля
                    if (socks != null) {
                        socketFactory(dev.rackly.ssh.WgTunnels.socketFactory(vpn!!))
                        dns(dev.rackly.ssh.WgTunnels.dns)
                    }
                }
                .sslSocketFactory(ssl.socketFactory, trust)
                .hostnameVerifier { _, session ->
                    kc.insecure || HttpsURLConnection.getDefaultHostnameVerifier().verify(host, session)
                }
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .build()
            KubeClient(http, base + prefix, kc)
        }

        /** PEM-ключ (RSA/EC, PKCS#1/SEC1/PKCS#8) → ключ стандартного провайдера Android. */
        private fun privateKey(pem: ByteArray): PrivateKey {
            val obj = PEMParser(StringReader(String(pem))).use { it.readObject() }
            val conv = JcaPEMKeyConverter()
            val k = when (obj) {
                is PEMKeyPair -> conv.getKeyPair(obj).private
                is PrivateKeyInfo -> conv.getPrivateKey(obj)
                else -> throw IOException("Не удалось прочитать client-key-data")
            }
            val alg = when (k.algorithm.uppercase()) {
                "ECDSA", "EC" -> "EC"
                else -> k.algorithm
            }
            return runCatching { KeyFactory.getInstance(alg).generatePrivate(PKCS8EncodedKeySpec(k.encoded)) }.getOrDefault(k)
        }
    }
}

private object TrustAll : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Возраст объекта по creationTimestamp: «5m», «3h», «12d». */
fun kubeAge(ts: String?): String {
    if (ts.isNullOrBlank()) return "?"
    val t = runCatching { java.time.Instant.parse(ts).toEpochMilli() }.getOrNull() ?: return "?"
    val s = (System.currentTimeMillis() - t) / 1000
    return when {
        s < 120 -> "${s}s"
        s < 7200 -> "${s / 60}m"
        s < 172800 -> "${s / 3600}h"
        else -> "${s / 86400}d"
    }
}
