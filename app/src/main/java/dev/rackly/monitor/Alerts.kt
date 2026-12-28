package dev.rackly.monitor

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.rackly.App
import dev.rackly.MainActivity
import dev.rackly.R
import dev.rackly.data.Block
import dev.rackly.data.DataSource
import dev.rackly.pult.ApiData
import dev.rackly.pult.GrafanaData
import dev.rackly.pult.PultData
import dev.rackly.ssh.describeError
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/**
 * Алерты в уведомлениях: сработавшие правила Prometheus и Grafana, а также блоки Пульта,
 * у которых включено «Уведомлять при выходе за порог». Проверяются вместе с фоновой проверкой серверов.
 */
object Alerts {
    data class Item(val key: String, val title: String, val detail: String, val critical: Boolean)

    private const val PREF_KEYS = "alertsFiring"
    private val SKIP = setOf("Watchdog", "InfoInhibitor")

    fun configured(ctx: Context): Boolean {
        val pult = (ctx.applicationContext as App).pult
        return pult.sources.value.any { it.alerts && !it.isDemo } || pult.boards.value.any { b -> b.blocks.any { it.alert } } ||
            dev.rackly.ui.Certs.domains(ctx).isNotEmpty() || ctx.getSharedPreferences("certs", Context.MODE_PRIVATE).getBoolean("alerts", false)
    }

    /** Что горит прямо сейчас + ошибки опроса. */
    suspend fun collect(ctx: Context): Pair<List<Item>, List<String>> {
        val pult = (ctx.applicationContext as App).pult
        val items = mutableListOf<Item>()
        val errors = mutableListOf<String>()
        for (src in pult.sources.value.filter { it.alerts && !it.isDemo }) {
            try {
                withTimeout(45_000) {
                    when (src.kind) {
                        DataSource.KIND_PROMETHEUS -> items += prometheus(ctx, src)
                        DataSource.KIND_GRAFANA -> items += grafana(ctx, src)
                    }
                }
            } catch (e: Exception) {
                errors += "${src.name}: ${describeError(e)}"
            }
        }
        // Сертификаты — не чаще раза в 6 часов, результат кэшируется
        runCatching {
            val cp = ctx.getSharedPreferences("certs", Context.MODE_PRIVATE)
            if (dev.rackly.ui.Certs.domains(ctx).isNotEmpty() || cp.getBoolean("alerts", false)) {
                val now = System.currentTimeMillis()
                var cached = cp.getString("cache", null)
                if (cached == null || now - cp.getLong("checked", 0) > 6 * 3600_000L) {
                    val list = dev.rackly.ui.Certs.all(ctx, (ctx.applicationContext as App).store.servers.value)
                    cached = JSONArray(list.filter { it.notAfter != null }.map { JSONObject().put("w", it.where).put("n", it.name).put("t", it.notAfter) }).toString()
                    cp.edit().putString("cache", cached).putLong("checked", now).apply()
                }
                val a = JSONArray(cached)
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    val days = (o.getLong("t") - now) / 86_400_000
                    if (days < 14) items += Item("c:${o.optString("w")}:${o.optString("n")}", "Сертификат ${o.optString("n")}",
                        (if (days < 0) "Истёк" else "Истекает через $days дн.") + " · ${o.optString("w")}", critical = days < 3)
                }
            }
        }
        for (board in pult.boards.value) for (b in board.blocks.filter { it.alert && (it.warn != null || it.crit != null || it.type == Block.GRAFANA) }) {
            val src = pult.source(b.sourceId)
            try {
                withTimeout(45_000) { items += block(ctx, board.name, b, src) }
            } catch (e: Exception) {
                errors += "${board.name} / ${b.title}: ${describeError(e)}"
            }
        }
        return items to errors
    }

    private fun severity(labels: JSONObject?) = labels?.optString("severity")?.lowercase().orEmpty()

    private fun labelLine(labels: JSONObject?): String {
        if (labels == null) return ""
        val skip = setOf("alertname", "severity", "prometheus", "__alert_rule_uid__", "grafana_folder")
        return labels.keys().asSequence().filter { it !in skip }.sorted().take(5).joinToString(", ") { "$it=${labels.optString(it)}" }
    }

    private suspend fun prometheus(ctx: Context, src: DataSource): List<Item> {
        val o = JSONObject(PultData.fetch(ctx, src, "/api/v1/alerts"))
        val arr = o.optJSONObject("data")?.optJSONArray("alerts") ?: JSONArray()
        return (0 until arr.length()).map { arr.getJSONObject(it) }.filter { a ->
            val l = a.optJSONObject("labels")
            a.optString("state") == "firing" && l?.optString("alertname") !in SKIP && severity(l) !in setOf("none", "info")
        }.map { a ->
            val l = a.optJSONObject("labels")
            val ann = a.optJSONObject("annotations")
            val name = l?.optString("alertname").orEmpty()
            Item(
                key = "p:${src.id}:$name:${labelLine(l)}",
                title = name + severity(l).takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty(),
                detail = listOfNotNull(
                    ann?.optString("summary")?.takeIf { it.isNotBlank() } ?: ann?.optString("description")?.takeIf { it.isNotBlank() },
                    labelLine(l).takeIf { it.isNotEmpty() },
                    src.name,
                ).joinToString("\n"),
                critical = severity(l) == "critical",
            )
        }
    }

    private suspend fun grafana(ctx: Context, src: DataSource): List<Item> {
        val arr = JSONArray(GrafanaData.get(ctx, src, "/api/alertmanager/grafana/api/v2/alerts?active=true&silenced=false&inhibited=false"))
        return (0 until arr.length()).map { arr.getJSONObject(it) }.filter { a ->
            a.optJSONObject("status")?.optString("state", "active") == "active" && a.optJSONObject("labels")?.optString("alertname") !in SKIP
        }.map { a ->
            val l = a.optJSONObject("labels")
            val ann = a.optJSONObject("annotations")
            Item(
                key = "g:${src.id}:" + a.optString("fingerprint").ifEmpty { labelLine(l) },
                title = l?.optString("alertname").orEmpty() + severity(l).takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty(),
                detail = listOfNotNull(ann?.optString("summary")?.takeIf { it.isNotBlank() } ?: ann?.optString("description")?.takeIf { it.isNotBlank() },
                    labelLine(l).takeIf { it.isNotEmpty() }, src.name).joinToString("\n"),
                critical = severity(l) == "critical",
            )
        }
    }

    /** Значения блока за порогами: (подпись, значение). */
    private suspend fun block(ctx: Context, boardName: String, b: Block, src: DataSource?): List<Item> {
        var grafanaLevels: GrafanaData.PanelData? = null
        val values: List<Pair<String, Double?>> = when (b.type) {
            Block.STAT, Block.TABLE -> {
                val s = src ?: return emptyList()
                val r = PultData.instant(ctx, s, b.query)
                if (r.scalar != null) listOf("" to r.scalar) else r.series.map { PultData.legend(b.legend, it) to it.last }
            }
            Block.API_STAT -> {
                val f = ApiData.frame(ctx, src ?: return emptyList(), b)
                listOf("" to ApiData.aggregate(f, b.valueColumn, b.agg))
            }
            Block.API_TABLE -> {
                val f = ApiData.frame(ctx, src ?: return emptyList(), b)
                val c = f.index(b.valueColumn) ?: return emptyList()
                f.rows.map { r -> r.firstOrNull { it is String }?.toString().orEmpty() to (r.getOrNull(c) as? Number)?.toDouble() }
            }
            Block.GRAFANA -> {
                val d = GrafanaData.query(ctx, src ?: return emptyList(), b, b.range)
                grafanaLevels = d
                if (b.display == "table") {
                    val f = GrafanaData.table(d)
                    val c = f.index(b.valueColumn) ?: return emptyList()
                    f.rows.map { r -> r.firstOrNull { it is String }?.toString().orEmpty() to (r.getOrNull(c) as? Number)?.toDouble() }
                } else GrafanaData.stats(d)
            }
            else -> emptyList()
        }
        val unit = b.unit
        val own = b.warn != null || b.crit != null
        return values.mapNotNull { (label, v) ->
            val level = if (!own && grafanaLevels != null) grafanaLevels!!.level(v) else PultData.level(v, b.warn, b.crit)
            if (level == 0) null else Item(
                key = "b:${b.id}:$label:$level",
                title = "$boardName: ${b.title}" + if (label.isNotEmpty()) " — $label" else "",
                detail = "Значение ${PultData.format(v, unit, b.decimals)}" + if (own) " (порог ${PultData.format(if (level == 2) b.crit else b.warn, unit, b.decimals)})" else " (пороги из Grafana)",
                critical = level == 2,
            )
        }
    }

    /** Фоновая проверка: уведомить о новых, сообщить о решённых. */
    suspend fun check(ctx: Context) {
        if (!configured(ctx)) return
        val (items, errors) = collect(ctx)
        val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val prev = runCatching { JSONObject(prefs.getString(PREF_KEYS, "{}")!!) }.getOrDefault(JSONObject())
        // Если источник не ответил, его прежние алерты не считаем решёнными
        val failedPrefixes = errors.size
        val cur = JSONObject()
        items.forEach { cur.put(it.key, it.title) }
        val fresh = items.filter { !prev.has(it.key) }
        val resolved = prev.keys().asSequence().filter { !cur.has(it) }.toList()
        for (it in fresh.take(10)) notify(ctx, it.key.hashCode(), (if (it.critical) "🔥 " else "⚠ ") + it.title, it.detail, alert = true)
        if (fresh.size > 10) notify(ctx, 7300, "И ещё ${fresh.size - 10} алертов", fresh.drop(10).joinToString("\n") { it.title }, alert = true)
        if (resolved.isNotEmpty() && failedPrefixes == 0) {
            resolved.forEach { k -> runCatching { NotificationManagerCompat.from(ctx).cancel(k.hashCode()) } }
            notify(ctx, 7301, "✓ Решено: ${resolved.size}", resolved.joinToString("\n") { prev.optString(it) }, alert = false)
        }
        val keep = if (failedPrefixes == 0) cur else JSONObject(prev.toString()).also { p -> cur.keys().forEach { p.put(it, cur.getString(it)) } }
        prefs.edit().putString(PREF_KEYS, keep.toString()).apply()
    }

    private fun notify(ctx: Context, id: Int, title: String, text: String, alert: Boolean) {
        val pi = PendingIntent.getActivity(
            ctx, 1, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(ctx, Monitor.CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(dev.rackly.ui.L.t(title))
            .setContentText(dev.rackly.ui.L.t(text.lineSequence().firstOrNull().orEmpty()))
            .setStyle(NotificationCompat.BigTextStyle().bigText(dev.rackly.ui.L.t(text)))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(if (alert) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setColor(if (alert) 0xFFD93025.toInt() else 0xFF2E9E6A.toInt())
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(id, n) }
    }
}
