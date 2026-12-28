package dev.rackly.ovpn

import android.content.Intent
import android.net.VpnService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Системный VPN-сервис для встроенного OpenVPN. Сам он ничего не решает —
 * только даёт [OpenVpn] создать VPN-интерфейс и защитить сокет OpenVPN от петли.
 */
class OvpnService : VpnService() {
    override fun onCreate() {
        super.onCreate()
        _instance.value = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    /** Пользователь отключил VPN в настройках Android или его заменило другое VPN-приложение. */
    override fun onRevoke() {
        OpenVpn.stopFromSystem()
        super.onRevoke()
    }

    override fun onDestroy() {
        _instance.value = null
        super.onDestroy()
    }

    fun newBuilder(): Builder = Builder()

    companion object {
        private val _instance = MutableStateFlow<OvpnService?>(null)
        val instance: StateFlow<OvpnService?> = _instance
    }
}
