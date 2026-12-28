package dev.rackly

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.rackly.ssh.Vpn

/** Плитка в шторке: показывает, какие VPN Rackly включены; нажатие выключает их или открывает приложение. */
class VpnTile : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        update()
    }

    private fun update() {
        val t = qsTile ?: return
        val st = Vpn.state.value
        t.state = if (st.any) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = "Rackly VPN"
        if (Build.VERSION.SDK_INT >= 29) t.subtitle = if (st.any) (st.wireGuard.values + listOfNotNull(st.openVpn?.second)).joinToString(", ").take(40)
            else dev.rackly.ui.L.t("выключен")
        t.updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (Vpn.state.value.any) {
            Vpn.down(applicationContext)
            update()
        } else {
            val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE))
            else @Suppress("DEPRECATION") startActivityAndCollapse(i)
        }
    }
}
