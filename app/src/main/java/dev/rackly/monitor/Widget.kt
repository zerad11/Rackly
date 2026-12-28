package dev.rackly.monitor

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.graphics.Typeface
import android.view.View
import android.widget.RemoteViews
import dev.rackly.App
import dev.rackly.MainActivity
import dev.rackly.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Виджет «Состояние серверов» на рабочем столе. Данные — из фоновой проверки. */
class StatusWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        Widget.update(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH) Monitor.runNow(context)
    }

    companion object {
        const val ACTION_REFRESH = "dev.rackly.widget.REFRESH"
    }
}

object Widget {
    private val rows = intArrayOf(R.id.row1, R.id.row2, R.id.row3, R.id.row4, R.id.row5)

    fun update(ctx: Context) {
        val mgr = AppWidgetManager.getInstance(ctx)
        val ids = mgr.getAppWidgetIds(ComponentName(ctx, StatusWidget::class.java))
        if (ids.isEmpty()) return
        val app = ctx.applicationContext as App
        val health = Monitor.health.value
        val servers = app.store.servers.value.filter { !it.isDemo }

        val v = RemoteViews(ctx.packageName, R.layout.widget_status)
        val open = PendingIntent.getActivity(
            ctx, 1, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val refresh = PendingIntent.getBroadcast(
            ctx, 2, Intent(ctx, StatusWidget::class.java).setAction(StatusWidget.ACTION_REFRESH),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        v.setOnClickPendingIntent(R.id.widget_root, open)
        v.setOnClickPendingIntent(R.id.widget_refresh, refresh)

        val last = health.values.maxOfOrNull { it.checkedAt }
        v.setTextViewText(
            R.id.widget_time,
            if (last == null) "" else SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(last)),
        )

        if (servers.isEmpty() || health.isEmpty()) {
            v.setViewVisibility(R.id.widget_empty, View.VISIBLE)
            v.setTextViewText(
                R.id.widget_empty,
                if (servers.isEmpty()) "Добавьте сервер в Rackly" else "Нет данных — включите фоновый мониторинг в настройках Rackly",
            )
            rows.forEach { v.setViewVisibility(it, View.GONE) }
        } else {
            v.setViewVisibility(R.id.widget_empty, View.GONE)
            rows.forEachIndexed { i, id ->
                val s = servers.getOrNull(i)
                if (s == null) {
                    v.setViewVisibility(id, View.GONE)
                    return@forEachIndexed
                }
                v.setViewVisibility(id, View.VISIBLE)
                val h = health[s.id]
                val sb = SpannableStringBuilder()
                val dotColor = when {
                    h == null -> 0xFF8A8F98.toInt()
                    !h.online -> 0xFFE5484D.toInt()
                    h.problems.isNotEmpty() -> 0xFFE0A100.toInt()
                    else -> 0xFF2E9E6A.toInt()
                }
                sb.append("● ", ForegroundColorSpan(dotColor), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.append(s.name, StyleSpan(Typeface.BOLD), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.append(
                    when {
                        h == null -> "  —"
                        !h.online -> "  недоступен"
                        else -> "  CPU ${h.cpu}% · RAM ${h.mem}% · диск ${h.disk}%" +
                            if (h.problems.isNotEmpty()) " · ⚠${h.problems.size}" else ""
                    }
                )
                v.setTextViewText(id, sb)
            }
        }
        mgr.updateAppWidget(ids, v)
    }
}
