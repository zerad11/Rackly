package dev.rackly.monitor

import android.content.Context
import dev.rackly.ssh.Stats
import org.json.JSONArray
import java.io.File

/** История метрик сервера на телефоне: CPU, память, самый полный диск — за 7 дней, точка не чаще раза в 5 минут. */
object MetricsHistory {
    data class Point(val t: Long, val cpu: Float, val mem: Float, val disk: Float)

    private const val KEEP_MS = 7L * 24 * 3600_000
    private const val STEP_MS = 5L * 60_000
    private val lock = Any()

    private fun file(ctx: Context, id: String) = File(File(ctx.filesDir, "metrics").apply { mkdirs() }, "$id.json")

    fun read(ctx: Context, id: String): List<Point> = synchronized(lock) {
        runCatching {
            val a = JSONArray(file(ctx, id).readText())
            List(a.length()) { i -> a.getJSONArray(i).let { p -> Point(p.getLong(0), p.getDouble(1).toFloat(), p.getDouble(2).toFloat(), p.getDouble(3).toFloat()) } }
        }.getOrDefault(emptyList())
    }

    fun add(ctx: Context, id: String, s: Stats) {
        val mem = if (s.memTotal > 0) (s.memTotal - s.memAvailable) * 100f / s.memTotal else 0f
        val disk = (s.disks.maxOfOrNull { it.fraction } ?: 0.0).toFloat() * 100f
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val cur = read(ctx, id)
            if (cur.isNotEmpty() && now - cur.last().t < STEP_MS) return
            val list = (cur + Point(now, s.cpu.toFloat(), mem, disk)).filter { now - it.t < KEEP_MS }
            val a = JSONArray()
            list.forEach { p -> a.put(JSONArray().put(p.t).put(p.cpu.toDouble()).put(p.mem.toDouble()).put(p.disk.toDouble())) }
            runCatching { file(ctx, id).writeText(a.toString()) }
        }
    }

    fun forget(ctx: Context, id: String) { runCatching { file(ctx, id).delete() } }

    /** Через сколько дней диск заполнится до 100% (линейный тренд за последние 3 дня), null — не растёт или мало данных. */
    fun daysToFull(points: List<Point>): Double? {
        val now = System.currentTimeMillis()
        val p = points.filter { now - it.t < 3L * 24 * 3600_000 }
        if (p.size < 12 || p.last().t - p.first().t < 6 * 3600_000) return null
        val xs = p.map { (it.t - p.first().t) / 86_400_000.0 }
        val ys = p.map { it.disk.toDouble() }
        val mx = xs.average(); val my = ys.average()
        val num = xs.indices.sumOf { (xs[it] - mx) * (ys[it] - my) }
        val den = xs.indices.sumOf { (xs[it] - mx) * (xs[it] - mx) }
        if (den == 0.0) return null
        val slope = num / den // процентов в день
        if (slope <= 0.05) return null
        return ((100 - ys.last()) / slope).takeIf { it > 0 }
    }
}
