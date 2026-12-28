package dev.rackly.k8s

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/** Демо-кластер: Kubernetes API отвечает из памяти — чтобы потрогать всё без настоящего кластера. */
object DemoKube {
    const val HOST = "demo.rackly.local"

    val KUBECONFIG = """
        apiVersion: v1
        kind: Config
        current-context: demo
        clusters:
        - name: demo
          cluster:
            server: https://$HOST
            insecure-skip-tls-verify: true
        contexts:
        - name: demo
          context:
            cluster: demo
            user: demo
            namespace: default
        users:
        - name: demo
          user:
            token: demo
    """.trimIndent()

    fun isDemo(c: Cluster) = c.kubeconfig.contains("https://$HOST")

    fun http(): OkHttpClient = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        val req = chain.request()
        val path = req.url.encodedPath
        val (code, body) = runCatching { route(req.method, path, req.url.queryParameter("labelSelector"), req.url.queryParameter("fieldSelector")) }
            .getOrElse { 500 to JSONObject().put("message", it.toString()).toString() }
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "Error")
            .body(body.toResponseBody((if (body.startsWith("{")) "application/json" else "text/plain").toMediaType()))
            .build()
    }).build()

    private fun ago(sec: Long) = Instant.ofEpochMilli(System.currentTimeMillis() - sec * 1000).toString()
    private fun list(items: List<JSONObject>) = JSONObject().put("items", JSONArray(items)).toString()

    private class P(
        val ns: String, val name: String, val phase: String, val ready: Boolean, val restarts: Int,
        val age: Long, val reason: String? = null, val containers: List<String> = listOf("app"),
        val node: String = "demo-node-1", val app: String = name.substringBeforeLast('-').substringBeforeLast('-'),
        val cpu: String = "15m", val mem: String = "64Mi",
    )

    private val pods = listOf(
        P("default", "web-7d4b9c8f6-x2lkq", "Running", true, 0, 3 * 86400, app = "web", cpu = "42m", mem = "128Mi"),
        P("default", "web-7d4b9c8f6-p9wzt", "Running", true, 1, 3 * 86400, app = "web", node = "demo-node-2", cpu = "37m", mem = "121Mi"),
        P("default", "api-5f6c7d8b9-m4n5b", "Running", true, 0, 5 * 3600, null, listOf("api", "envoy"), app = "api", cpu = "210m", mem = "412Mi"),
        P("default", "worker-6b8d9f7c5-q1w2e", "Running", false, 7, 2 * 3600, "CrashLoopBackOff", app = "worker", cpu = "3m", mem = "18Mi"),
        P("default", "postgres-0", "Running", true, 0, 12 * 86400, app = "postgres", cpu = "95m", mem = "780Mi"),
        P("default", "migrate-28937415-abcde", "Succeeded", false, 0, 50 * 60, "Completed", app = "migrate", cpu = "0m", mem = "0Mi"),
        P("default", "desktop-0", "Running", true, 0, 26 * 3600, app = "desktop", cpu = "120m", mem = "900Mi"),
        P("monitoring", "grafana-6c9d8f7b4-zz8xx", "Running", true, 0, 9 * 86400, app = "grafana", cpu = "12m", mem = "96Mi"),
        P("monitoring", "prometheus-0", "Pending", false, 0, 90, "ContainerCreating", app = "prometheus", cpu = "0m", mem = "0Mi"),
        P("kube-system", "coredns-5d78c9869d-7hj2k", "Running", true, 0, 30 * 86400, app = "coredns", cpu = "4m", mem = "22Mi"),
        P("kube-system", "kube-proxy-8f7d6", "Running", true, 0, 30 * 86400, app = "kube-proxy", cpu = "2m", mem = "19Mi"),
    )

    private fun pod(p: P): JSONObject {
        val cs = JSONArray(p.containers.map { c ->
            val state = when {
                p.reason == "Completed" -> JSONObject().put("terminated", JSONObject().put("reason", "Completed").put("exitCode", 0))
                p.reason != null -> JSONObject().put("waiting", JSONObject().put("reason", p.reason))
                else -> JSONObject().put("running", JSONObject().put("startedAt", ago(p.age)))
            }
            JSONObject().put("name", c).put("ready", p.ready).put("restartCount", p.restarts).put("state", state).put("image", "demo/${p.app}:1.4")
        })
        return JSONObject()
            .put("metadata", JSONObject().put("name", p.name).put("namespace", p.ns).put("uid", "uid-" + p.name)
                .put("creationTimestamp", ago(p.age)).put("labels", JSONObject().put("app", p.app)))
            .put("spec", JSONObject().put("nodeName", p.node)
                .put("containers", JSONArray(p.containers.map { JSONObject().put("name", it).put("image", "demo/${p.app}:1.4") })))
            .put("status", JSONObject().put("phase", p.phase).put("podIP", "10.42.0.${p.name.length}").put("containerStatuses", cs))
    }

    private fun workload(ns: String, name: String, want: Int, ready: Int, age: Long, kind: String) = JSONObject()
        .put("kind", kind)
        .put("metadata", JSONObject().put("name", name).put("namespace", ns).put("uid", "uid-$name").put("creationTimestamp", ago(age)))
        .put("spec", JSONObject().put("replicas", want).put("selector", JSONObject().put("matchLabels", JSONObject().put("app", name)))
            .put("template", JSONObject().put("spec", JSONObject().put("containers", JSONArray().put(JSONObject().put("name", "app").put("image", "demo/$name:1.4"))))))
        .put("status", JSONObject().put("readyReplicas", ready).put("updatedReplicas", ready).put("replicas", want)
            .put("numberReady", ready).put("desiredNumberScheduled", want).put("availableReplicas", ready))

    private fun byNs(items: List<JSONObject>, ns: String?) =
        if (ns == null) items else items.filter { it.getJSONObject("metadata").optString("namespace") == ns }

    private fun meta(ns: String?, name: String, age: Long) = JSONObject().put("name", name).put("uid", "uid-$name").put("creationTimestamp", ago(age))
        .also { if (ns != null) it.put("namespace", ns) }

    private fun route(method: String, path: String, selector: String?, field: String?): Pair<Int, String> {
        if (method != "GET") return 200 to "{}"
        val seg = path.trim('/').split('/')
        // /api/v1/namespaces/{ns}/... или /apis/{group}/{ver}/namespaces/{ns}/...
        val nsIdx = seg.indexOf("namespaces")
        val ns = if (nsIdx >= 0 && seg.size > nsIdx + 2) seg[nsIdx + 1] else null
        val rest = if (ns != null) seg.drop(nsIdx + 2) else seg.drop(if (seg[0] == "api") 2 else 3)
        val res = rest.firstOrNull() ?: ""
        val name = rest.getOrNull(1)
        val sub = rest.getOrNull(2)

        if (path.contains("metrics.k8s.io")) {
            if (res == "nodes") return 200 to list(listOf("demo-node-1" to "620m" to "5200Mi", "demo-node-2" to "410m" to "3900Mi").map { (a, mem) ->
                JSONObject().put("metadata", JSONObject().put("name", a.first)).put("usage", JSONObject().put("cpu", a.second).put("memory", mem))
            })
            return 200 to list(pods.filter { ns == null || it.ns == ns }.map { p ->
                JSONObject().put("metadata", JSONObject().put("name", p.name).put("namespace", p.ns))
                    .put("containers", JSONArray(p.containers.map { JSONObject().put("name", it).put("usage", JSONObject().put("cpu", p.cpu).put("memory", p.mem)) }))
            })
        }

        return when (res) {
            "namespaces" -> 200 to list(listOf("default", "monitoring", "kube-system").map { JSONObject().put("metadata", meta(null, it, 40 * 86400)).put("status", JSONObject().put("phase", "Active")) })
            "pods" -> when {
                name == null -> {
                    var items = pods.filter { ns == null || it.ns == ns }
                    if (selector != null && selector.startsWith("app=")) items = items.filter { it.app == selector.removePrefix("app=") }
                    if (field != null && field.startsWith("spec.nodeName=")) items = items.filter { it.node == field.removePrefix("spec.nodeName=") }
                    200 to list(items.map(::pod))
                }
                sub == "log" -> 200 to (1..40).joinToString("\n") { i ->
                    "${ago((40 - i) * 7L)} INFO  ${name}: request ${1000 + i} handled in ${(i * 37) % 250}ms"
                } + "\n${ago(1)} WARN  ${name}: slow upstream response (812ms)\n"
                else -> pods.firstOrNull { it.name == name }?.let { 200 to pod(it).toString() } ?: (404 to JSONObject().put("message", "pod not found").toString())
            }
            "deployments" -> 200 to list(byNs(listOf(
                workload("default", "web", 2, 2, 3 * 86400, "Deployment"),
                workload("default", "api", 1, 1, 20 * 86400, "Deployment"),
                workload("default", "worker", 1, 0, 6 * 86400, "Deployment"),
                workload("monitoring", "grafana", 1, 1, 9 * 86400, "Deployment"),
                workload("kube-system", "coredns", 1, 1, 30 * 86400, "Deployment"),
            ), ns))
            "statefulsets" -> 200 to list(byNs(listOf(
                workload("default", "postgres", 1, 1, 12 * 86400, "StatefulSet"),
                workload("default", "desktop", 1, 1, 26 * 3600, "StatefulSet"),
                workload("monitoring", "prometheus", 1, 0, 90, "StatefulSet"),
            ), ns))
            "daemonsets" -> 200 to list(byNs(listOf(workload("kube-system", "kube-proxy", 2, 2, 30 * 86400, "DaemonSet")), ns))
            "jobs" -> 200 to list(byNs(listOf(JSONObject().put("metadata", meta("default", "migrate-28937415", 3000))
                .put("spec", JSONObject().put("completions", 1)).put("status", JSONObject().put("succeeded", 1))), ns))
            "cronjobs" -> 200 to list(byNs(listOf(JSONObject().put("metadata", meta("default", "migrate", 40 * 86400))
                .put("spec", JSONObject().put("schedule", "*/30 * * * *").put("suspend", false))
                .put("status", JSONObject().put("lastScheduleTime", ago(3000)))), ns))
            "services" -> 200 to list(byNs(listOf(
                JSONObject().put("metadata", meta("default", "web", 3 * 86400)).put("spec", JSONObject().put("type", "ClusterIP").put("clusterIP", "10.43.12.7")
                    .put("ports", JSONArray().put(JSONObject().put("port", 80).put("targetPort", 8080).put("protocol", "TCP")))),
                JSONObject().put("metadata", meta("default", "postgres", 12 * 86400)).put("spec", JSONObject().put("type", "ClusterIP").put("clusterIP", "10.43.40.2")
                    .put("ports", JSONArray().put(JSONObject().put("port", 5432).put("protocol", "TCP")))),
                JSONObject().put("metadata", meta("monitoring", "grafana", 9 * 86400)).put("spec", JSONObject().put("type", "NodePort").put("clusterIP", "10.43.5.9")
                    .put("ports", JSONArray().put(JSONObject().put("port", 3000).put("nodePort", 30300).put("protocol", "TCP")))),
            ), ns))
            "ingresses" -> 200 to list(byNs(listOf(JSONObject().put("metadata", meta("default", "web", 3 * 86400))
                .put("spec", JSONObject().put("rules", JSONArray().put(JSONObject().put("host", "demo.example.com"))))), ns))
            "configmaps" -> 200 to list(byNs(listOf(JSONObject().put("metadata", meta("default", "web-config", 3 * 86400))
                .put("data", JSONObject().put("nginx.conf", "server { listen 8080; }").put("LOG_LEVEL", "info"))), ns))
            "secrets" -> 200 to list(byNs(listOf(JSONObject().put("metadata", meta("default", "db-credentials", 12 * 86400)).put("type", "Opaque")
                .put("data", JSONObject().put("username", "YXBw").put("password", "czNjcjN0"))), ns))
            "persistentvolumeclaims" -> {
                val spec = JSONObject().put("storageClassName", "local-path")
                    .put("resources", JSONObject().put("requests", JSONObject().put("storage", "10Gi")))
                val status = JSONObject().put("phase", "Bound").put("capacity", JSONObject().put("storage", "10Gi"))
                200 to list(byNs(listOf(JSONObject().put("metadata", meta("default", "data-postgres-0", 12 * 86400)).put("spec", spec).put("status", status)), ns))
            }
            "nodes" -> 200 to list(listOf("demo-node-1", "demo-node-2").mapIndexed { i, n ->
                JSONObject().put("metadata", meta(null, n, 60 * 86400).put("labels", JSONObject().apply { if (i == 0) put("node-role.kubernetes.io/control-plane", "") }))
                    .put("spec", JSONObject().put("unschedulable", false))
                    .put("status", JSONObject().put("conditions", JSONArray().put(JSONObject().put("type", "Ready").put("status", "True")))
                        .put("nodeInfo", JSONObject().put("kubeletVersion", "v1.31.2").put("osImage", "Ubuntu 24.04.1 LTS"))
                        .put("capacity", JSONObject().put("cpu", "4").put("memory", "8Gi").put("pods", "110"))
                        .put("allocatable", JSONObject().put("cpu", "4").put("memory", "7800Mi")))
            })
            "events" -> 200 to list(eventsAll().filter { e ->
                field == null || !field.startsWith("involvedObject.name=") ||
                    e.getJSONObject("involvedObject").optString("name") == field.removePrefix("involvedObject.name=")
            })
            else -> 404 to JSONObject().put("message", "демо: $path").toString()
        }
    }

    private fun eventsAll(): List<JSONObject> = listOf(
                Triple("Warning", "BackOff", "worker-6b8d9f7c5-q1w2e" to "Back-off restarting failed container"),
                Triple("Normal", "Pulled", "web-7d4b9c8f6-x2lkq" to "Container image \"demo/web:1.4\" already present on machine"),
                Triple("Warning", "FailedScheduling", "prometheus-0" to "0/2 nodes are available: 2 Insufficient memory."),
                Triple("Normal", "ScalingReplicaSet", "web" to "Scaled up replica set web-7d4b9c8f6 to 2"),
            ).mapIndexed { i, (type, reason, objMsg) ->
                JSONObject().put("type", type).put("reason", reason).put("message", objMsg.second).put("count", if (type == "Warning") 12 else 1)
                    .put("lastTimestamp", ago(60L * (i + 1)))
                    .put("metadata", JSONObject().put("uid", "ev$i").put("creationTimestamp", ago(60L * (i + 1))))
                    .put("involvedObject", JSONObject().put("kind", if (objMsg.first == "web") "Deployment" else "Pod").put("name", objMsg.first).put("namespace", "default"))
            }
}
