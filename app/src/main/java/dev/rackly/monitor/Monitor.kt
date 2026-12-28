package dev.rackly.monitor

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.rackly.App
import dev.rackly.MainActivity
import dev.rackly.R
import dev.rackly.data.Server
import dev.rackly.data.Settings
import dev.rackly.ssh.Connector
import dev.rackly.ssh.Stats
import dev.rackly.ssh.StatsParser
import dev.rackly.ssh.Vpn
import dev.rackly.ssh.WgState
import dev.rackly.ssh.describeError
import dev.rackly.term.Terminals
import dev.rackly.vnc.Vnc
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Приложение сейчас на экране (выставляет MainActivity). */
object AppState {
    @Volatile
    var foreground = false
}

/** Результат последней фоновой проверки сервера. */
data class Health(
    val serverId: String,
    val checkedAt: Long,
    val online: Boolean,
    val error: String? = null,
    val cpu: Int = 0,
    val mem: Int = 0,
    val disk: Int = 0,
    /** Ключ проблемы → описание. */
    val problems: Map<String, String> = emptyMap(),
    /** Пиры WireGuard, которые хоть раз были на связи — за ними следим. */
    val watchedPeers: Set<String> = emptySet(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", serverId); put("at", checkedAt); put("online", online); put("err", error)
        put("cpu", cpu); put("mem", mem); put("disk", disk)
        put("problems", JSONObject(problems))
        put("peers", JSONArray(watchedPeers.toList()))
    }

    companion object {
        fun fromJson(o: JSONObject): Health {
            val p = o.optJSONObject("problems") ?: JSONObject()
            val peers = o.optJSONArray("peers") ?: JSONArray()
            return Health(
                serverId = o.getString("id"),
                checkedAt = o.optLong("at"),
                online = o.optBoolean("online"),
                error = if (o.isNull("err")) null else o.optString("err"),
                cpu = o.optInt("cpu"), mem = o.optInt("mem"), disk = o.optInt("disk"),
                problems = p.keys().asSequence().associateWith { p.getString(it) },
                watchedPeers = List(peers.length()) { peers.getString(it) }.toSet(),
            )
        }
    }
}

object Monitor {
    private const val PERIODIC = "monitor"
    private const val NOW = "monitor-now"
    const val CHANNEL_ALERTS = "alerts"
    const val CHANNEL_WORK = "monitor"

    private val _health = MutableStateFlow<Map<String, Health>>(emptyMap())
    /** Последние результаты проверки по серверам — для списка серверов и виджета. */
    val health: StateFlow<Map<String, Health>> = _health

    fun init(ctx: Context) {
        val prefs = ctx.getSharedPreferences("monitor", Context.MODE_PRIVATE)
        _health.value = runCatching {
            val arr = JSONArray(prefs.getString("health", "[]"))
            List(arr.length()) { Health.fromJson(arr.getJSONObject(it)) }.associateBy { it.serverId }
        }.getOrDefault(emptyMap())
        createChannels(ctx)
    }

    private fun save(ctx: Context) {
        val arr = JSONArray().apply { _health.value.values.forEach { put(it.toJson()) } }
        ctx.getSharedPreferences("monitor", Context.MODE_PRIVATE).edit().putString("health", arr.toString()).apply()
    }

    fun schedule(ctx: Context) {
        if (!Settings.monitor.value) return
        val req = PeriodicWorkRequestBuilder<MonitorWorker>(Settings.interval.value.toLong().coerceAtLeast(15), TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, req)
    }

    fun cancel(ctx: Context) {
        WorkManager.getInstance(ctx).cancelUniqueWork(PERIODIC)
    }

    fun runNow(ctx: Context) {
        val req = OneTimeWorkRequestBuilder<MonitorWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE, req)
    }

    fun forget(ctx: Context, serverId: String) {
        _health.value = _health.value - serverId
        save(ctx)
    }

    /** Сравнивает новое состояние с прошлым и шлёт уведомления о новых и исчезнувших проблемах. */
    fun record(ctx: Context, server: Server, stats: Stats?, error: String?) {
        val prev = _health.value[server.id]
        val problems = LinkedHashMap<String, String>()
        var watched = prev?.watchedPeers ?: emptySet()
        var cpu = 0; var mem = 0; var disk = 0

        if (stats != null) MetricsHistory.add(ctx, server.id, stats)
        if (stats == null) {
            problems["down"] = "недоступен: ${error ?: "нет ответа"}"
        } else {
            cpu = stats.cpu.toInt()
            mem = if (stats.memTotal > 0) ((stats.memTotal - stats.memAvailable) * 100 / stats.memTotal).toInt() else 0
            disk = stats.disks.maxOfOrNull { (it.fraction * 100).toInt() } ?: 0
            stats.disks.forEach { d ->
                val pct = (d.fraction * 100).toInt()
                if (pct >= Settings.diskLimit.value) problems["disk:${d.mount}"] = "диск ${d.mount} заполнен на $pct%"
            }
            if (mem >= Settings.ramLimit.value) problems["ram"] = "память занята на $mem%"
            stats.failedUnits.forEach { problems["unit:$it"] = "упал сервис $it" }

            val wg = stats.wg
            if (wg is WgState.Ok) {
                val peers = wg.ifaces.flatMap { i -> i.peers.map { i.name to it } }
                val present = peers.map { it.second.publicKey }.toSet()
                val online = peers.filter { (_, p) -> p.handshake > 0 && stats.serverTime - p.handshake < 300 }
                    .map { it.second.publicKey }.toSet()
                watched = (watched intersect present) + online
                if (Settings.peers.value) {
                    peers.forEach { (iface, p) ->
                        val age = if (p.handshake > 0) stats.serverTime - p.handshake else Long.MAX_VALUE
                        if (p.publicKey in watched && age > 600) {
                            problems["peer:${p.publicKey}"] = "пир $iface ${p.allowedIps} не на связи больше 10 мин"
                        }
                    }
                }
            }
        }

        val now = Health(server.id, System.currentTimeMillis(), stats != null, error, cpu, mem, disk, problems, watched)
        _health.value = _health.value + (server.id to now)
        save(ctx)

        val before = prev?.problems ?: emptyMap()
        val appeared = problems.filterKeys { it !in before }
        val gone = before.filterKeys { it !in problems }
        if (appeared.isNotEmpty()) {
            notify(ctx, server, "⚠ ${server.name}", appeared.values.joinToString("\n"), alert = true)
        } else if (gone.isNotEmpty() && problems.isEmpty()) {
            notify(ctx, server, "✓ ${server.name}: всё в порядке", "Исправлено: " + gone.values.joinToString("; "), alert = false)
        }
    }

    private fun createChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ALERTS, "Проблемы на серверах", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_WORK, "Фоновая проверка", NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) }
        )
    }

    private fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(
        ctx, 0,
        Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun notify(ctx: Context, server: Server, title: String, text: String, alert: Boolean) {
        val n = NotificationCompat.Builder(ctx, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(dev.rackly.ui.L.t(title))
            .setContentText(dev.rackly.ui.L.t(text.lineSequence().first()))
            .setStyle(NotificationCompat.BigTextStyle().bigText(dev.rackly.ui.L.t(text)))
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true)
            .setPriority(if (alert) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setColor(if (alert) 0xFFE0A100.toInt() else 0xFF2E9E6A.toInt())
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(server.id.hashCode(), n) } // нет разрешения — молча
    }

    internal fun workNotification(ctx: Context) = NotificationCompat.Builder(ctx, CHANNEL_WORK)
        .setSmallIcon(R.drawable.ic_stat)
        .setContentTitle(dev.rackly.ui.L.t("Rackly проверяет серверы"))
        .setPriority(NotificationCompat.PRIORITY_MIN)
        .setOngoing(true)
        .setSilent(true)
        .build()
}

class MonitorWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val n = Monitor.workNotification(applicationContext)
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(7001, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(7001, n)
    }

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val app = ctx as App
        val servers = app.store.servers.value.filter { !it.isDemo && it.id !in Settings.muted.value }
        // Алерты Prometheus/Grafana и пороги блоков Пульта
        if (Alerts.configured(ctx)) {
            if (app.clusters.all.value.any { it.usesVpn }) runCatching { setForeground(getForegroundInfo()) }
            runCatching { withTimeout(120_000) { Alerts.check(ctx) } }
        }
        if (servers.isEmpty()) {
            Widget.update(ctx)
            return Result.success()
        }
        // Чтобы в фоне поднять VPN, процессу нужен статус «на переднем плане» (тихое уведомление на время проверки)
        if (servers.any { it.usesVpn }) runCatching { setForeground(getForegroundInfo()) }

        val vpnBefore = Vpn.state.value
        val script = ctx.resources.openRawResource(R.raw.stats).bufferedReader().use { it.readText() }
        for (s in servers) {
            var stats: Stats? = null
            var error: String? = null
            try {
                stats = withTimeout(60_000) { StatsParser.parse(Connector.exec(ctx, s, script, 45).output) }
            } catch (e: Exception) {
                error = describeError(e)
            }
            Monitor.record(ctx, s, stats, error)
            // Если пользователь сейчас не работает с этим сервером — не держим соединение
            if (!AppState.foreground && Vnc.serverId.value != s.id && !Terminals.isOpen(s.id)) Connector.close(s.id)
        }
        if (!AppState.foreground) {
            // Закрываем VPN, которые подняла только проверка
            dev.rackly.ssh.WgTunnels.active.value.keys
                .filter { it !in vpnBefore.wireGuard && Vnc.serverId.value != it && !Terminals.isOpen(it) }
                .forEach { dev.rackly.ssh.WgTunnels.close(it) }
            if (vpnBefore.openVpn == null && Vpn.state.value.openVpn != null) runCatching { Vpn.downOpenVpn() }
        }
        Widget.update(ctx)
        return Result.success()
    }
}
