package dev.rackly.ssh

import android.content.Context
import android.content.Intent
import android.net.VpnService
import dev.rackly.data.Server
import dev.rackly.ovpn.OpenVpn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Android ещё не разрешил приложению создавать VPN — нужно показать системный диалог. */
class VpnPermissionNeeded(val intent: Intent) : Exception("Нужно разрешение на VPN")

/** Что сейчас включено: WireGuard-туннели (id → имя сервера) и OpenVPN (id сервера и имя). */
data class VpnState(val wireGuard: Map<String, String> = emptyMap(), val openVpn: Pair<String, String>? = null) {
    val any get() = wireGuard.isNotEmpty() || openVpn != null
    fun has(serverId: String) = serverId in wireGuard || openVpn?.first == serverId
}

/**
 * Встроенный VPN.
 * - WireGuard — внутри приложения ([WgTunnels]): несколько туннелей одновременно, системный VPN не нужен.
 * - OpenVPN — через системный VpnService ([OpenVpn]); один одновременно, это ограничение Android.
 */
object Vpn {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _openVpn = MutableStateFlow<Pair<String, String>?>(null)

    val state: StateFlow<VpnState> = combine(WgTunnels.active, _openVpn) { wg, ovpn -> VpnState(wg, ovpn) }
        .stateIn(scope, SharingStarted.Eagerly, VpnState())

    /**
     * Поднимает VPN сервера, если он нужен.
     * Для WireGuard возвращает порт SOCKS-прокси туннеля — через него надо подключаться; для остального null.
     */
    suspend fun ensure(ctx: Context, server: Server): Int? {
        if (server.usesWireGuard) return WgTunnels.ensure(server)
        if (server.usesOpenVpn) {
            VpnService.prepare(ctx)?.let { throw VpnPermissionNeeded(it) }
            OpenVpn.ensure(ctx, server)
            _openVpn.value = server.id to server.name
        }
        return null
    }

    /** Отключить всё. */
    fun down(ctx: Context) {
        downWireGuard()
        downOpenVpn()
    }

    fun downWireGuard() = WgTunnels.closeAll()

    fun downOpenVpn() {
        _openVpn.value = null
        scope.launch(Dispatchers.IO) { runCatching { OpenVpn.stop() } }
    }

    /** VPN конкретного сервера (при удалении или правке сервера). */
    fun down(serverId: String) {
        WgTunnels.close(serverId)
        if (_openVpn.value?.first == serverId) downOpenVpn()
    }

    /** OpenVPN упал сам (процесс завершился). */
    fun clearActive(serverId: String) {
        if (_openVpn.value?.first == serverId) _openVpn.value = null
    }

    /** Проверка WireGuard-конфига при сохранении сервера; null — всё в порядке. */
    fun validateWireGuard(text: String): String? =
        if (text.isBlank()) null else runCatching { WgConf.parse(text); null }.getOrElse { it.message ?: "Ошибка в конфиге" }

    /** Почему не удалось подключиться через WireGuard. Вызывать из фонового потока. */
    fun diagnose(server: Server): String = WgTunnels.diagnose(server)
}
