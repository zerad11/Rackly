package dev.rackly.ssh

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.rackly.App
import dev.rackly.MainActivity
import dev.rackly.R
import dev.rackly.term.Terminals
import dev.rackly.vnc.Vnc
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Уведомление «Подключено» и удержание процесса.
 * - Пока включён VPN приложения — всегда: видно, что включено (WireGuard / OpenVPN), и можно отключить по отдельности.
 * - Пока приложение свёрнуто, а соединения открыты — тоже: без этого Samsung и другие оболочки через пару минут
 *   усыпляют сеть приложения или выгружают его, и все SSH-сессии рвутся.
 */
class KeepConnectedService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watch: Job? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> disconnectAll(applicationContext)
            ACTION_WG_OFF -> wireGuardOff()
            ACTION_OVPN_OFF -> openVpnOff()
        }
        startForegroundCompat(Snapshot.take(this))
        // Частичный wakelock: при выключенном экране keepalive SSH и туннелей продолжает ходить
        if (wake == null) {
            wake = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rackly:connected")
                .apply { setReferenceCounted(false); acquire(4 * 60 * 60 * 1000L) }
        }
        if (watch == null) {
            watch = scope.launch {
                var last: Snapshot? = null
                while (true) {
                    val now = Snapshot.take(this@KeepConnectedService)
                    if (!now.shouldRun) {
                        stopSelf()
                        break
                    }
                    if (now != last) startForegroundCompat(now)
                    last = now
                    kotlinx.coroutines.delay(3000)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(s: Snapshot) {
        val n = notification(this, s)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    override fun onTimeout(startId: Int) {
        // Android 15: лимит dataSync исчерпан — просто перестаём держать
        stopSelf()
    }

    override fun onDestroy() {
        scope.coroutineContext[Job]?.cancel()
        runCatching { wake?.release() }
        wake = null
        super.onDestroy()
    }

    /** Что показать в уведомлении. */
    private data class Snapshot(val wg: List<String>, val ovpn: String?, val sessions: List<String>, val background: Boolean) {
        val shouldRun get() = wg.isNotEmpty() || ovpn != null || (background && sessions.isNotEmpty())

        companion object {
            fun take(ctx: Context): Snapshot {
                val v = Vpn.state.value
                return Snapshot(v.wireGuard.values.sorted(), v.openVpn?.second, activeNames(ctx), !dev.rackly.monitor.AppState.foreground)
            }
        }
    }

    companion object {
        private const val CHANNEL = "connected"
        private const val NOTIFICATION_ID = 7101
        private const val ACTION_DISCONNECT = "dev.rackly.DISCONNECT_ALL"
        private const val ACTION_WG_OFF = "dev.rackly.WG_OFF"
        private const val ACTION_OVPN_OFF = "dev.rackly.OVPN_OFF"

        /** Что сейчас открыто: имена серверов с SSH и целей с живым терминалом. */
        fun activeNames(ctx: Context): List<String> {
            val servers = (ctx.applicationContext as App).store.servers.value
            val ssh = Connector.open.value.mapNotNull { id -> servers.firstOrNull { it.id == id }?.name }
            return (ssh + Terminals.openNames()).distinct()
        }

        /** Включить или выключить уведомление по текущему состоянию (VPN, соединения, свёрнуто ли приложение). */
        fun sync(ctx: Context) {
            if (Snapshot.take(ctx).shouldRun) {
                runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, KeepConnectedService::class.java)) }
                    .onFailure { ConnLog.add(null, "Не удалось показать уведомление о подключении: ${it.message}") }
            } else {
                runCatching { ctx.stopService(Intent(ctx, KeepConnectedService::class.java)) }
            }
        }

        fun onAppBackground(ctx: Context) = sync(ctx)

        fun onAppForeground(ctx: Context) = sync(ctx)

        /** Закрыть всё, что шло через эти серверы, чтобы терминал не поднял туннель обратно. */
        private fun closeServers(ids: Collection<String>) {
            for (id in ids) {
                if (Vnc.serverId.value == id) Vnc.disconnect()
                Terminals.close(id)
                Connector.close(id)
            }
        }

        private fun wireGuardOff() {
            ConnLog.add(null, "WireGuard отключён из уведомления")
            closeServers(Vpn.state.value.wireGuard.keys)
            Vpn.downWireGuard()
        }

        private fun openVpnOff() {
            ConnLog.add(null, "OpenVPN отключён из уведомления")
            closeServers(listOfNotNull(Vpn.state.value.openVpn?.first))
            Vpn.downOpenVpn()
        }

        /** Кнопка «Отключить всё» в уведомлении. */
        fun disconnectAll(ctx: Context) {
            ConnLog.add(null, "Отключение всего из уведомления")
            Vnc.disconnect()
            Terminals.closeAll()
            for (id in Connector.open.value) Connector.close(id)
            Vpn.down(ctx)
        }

        private fun action(ctx: Context, code: Int, action: String) = PendingIntent.getService(
            ctx, code,
            Intent(ctx, KeepConnectedService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        private fun notification(ctx: Context, s: Snapshot): android.app.Notification {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Активные подключения", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
            )
            val openApp = PendingIntent.getActivity(
                ctx, 0,
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val vpnParts = listOfNotNull(
                if (s.wg.isNotEmpty()) "WireGuard: " + s.wg.joinToString(", ") else null,
                s.ovpn?.let { "OpenVPN: $it" },
            )
            val title = if (vpnParts.isNotEmpty()) vpnParts.joinToString(" · ") else "Подключено: " + s.sessions.joinToString(", ")
            val lines = buildList {
                addAll(vpnParts)
                if (s.sessions.isNotEmpty()) add("SSH: " + s.sessions.joinToString(", "))
                if (s.background && s.sessions.isNotEmpty()) add("Соединения держатся, пока приложение свёрнуто")
            }
            val b = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(dev.rackly.ui.L.t(title))
                .setContentText(dev.rackly.ui.L.t(lines.drop(vpnParts.size).firstOrNull() ?: lines.firstOrNull() ?: ""))
                .setStyle(NotificationCompat.BigTextStyle().bigText(lines.joinToString("\n")))
                .setOngoing(true)
                .setSilent(true)
                .setContentIntent(openApp)
            if (s.wg.isNotEmpty() && s.ovpn != null) {
                b.addAction(0, dev.rackly.ui.L.t("Откл. WireGuard"), action(ctx, 2, ACTION_WG_OFF))
                b.addAction(0, dev.rackly.ui.L.t("Откл. OpenVPN"), action(ctx, 3, ACTION_OVPN_OFF))
            } else if (s.wg.isNotEmpty()) {
                b.addAction(0, dev.rackly.ui.L.t("Отключить WireGuard"), action(ctx, 2, ACTION_WG_OFF))
            } else if (s.ovpn != null) {
                b.addAction(0, dev.rackly.ui.L.t("Отключить OpenVPN"), action(ctx, 3, ACTION_OVPN_OFF))
            }
            b.addAction(0, dev.rackly.ui.L.t("Отключить всё"), action(ctx, 1, ACTION_DISCONNECT))
            return b.build()
        }
    }
}
