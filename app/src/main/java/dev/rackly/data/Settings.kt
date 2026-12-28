package dev.rackly.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Настройки приложения (не секретные — обычные SharedPreferences). */
object Settings {
    private lateinit var prefs: SharedPreferences

    private val _lock = MutableStateFlow(false)
    /** Блокировка приложения отпечатком/PIN и подтверждение опасных команд. */
    val lock: StateFlow<Boolean> = _lock

    private val _monitor = MutableStateFlow(false)
    /** Фоновая проверка серверов с уведомлениями. */
    val monitor: StateFlow<Boolean> = _monitor

    private val _interval = MutableStateFlow(15)
    /** Период фоновой проверки, минут (Android не даёт чаще 15). */
    val interval: StateFlow<Int> = _interval

    private val _diskLimit = MutableStateFlow(90)
    /** Порог заполнения диска для уведомления, %. */
    val diskLimit: StateFlow<Int> = _diskLimit

    private val _ramLimit = MutableStateFlow(95)
    val ramLimit: StateFlow<Int> = _ramLimit

    private val _peers = MutableStateFlow(true)
    /** Уведомлять, когда пир WireGuard пропал больше чем на 10 минут. */
    val peers: StateFlow<Boolean> = _peers

    private val _secure = MutableStateFlow(false)
    /** Запрет скриншотов и скрытие содержимого в списке недавних приложений (FLAG_SECURE). */
    val secure: StateFlow<Boolean> = _secure

    private val _lockAfter = MutableStateFlow(60)
    /** Через сколько секунд в фоне снова спрашивать отпечаток (0 — каждый раз). */
    val lockAfter: StateFlow<Int> = _lockAfter

    /** Серверы, которые не нужно проверять в фоне. */
    private val _muted = MutableStateFlow<Set<String>>(emptySet())
    val muted: StateFlow<Set<String>> = _muted

    fun init(ctx: Context) {
        prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        _lock.value = prefs.getBoolean("lock", false)
        _monitor.value = prefs.getBoolean("monitor", false)
        _interval.value = prefs.getInt("interval", 15)
        _diskLimit.value = prefs.getInt("disk", 90)
        _ramLimit.value = prefs.getInt("ram", 95)
        _peers.value = prefs.getBoolean("peers", true)
        _muted.value = prefs.getStringSet("muted", emptySet())!!.toSet()
        _secure.value = prefs.getBoolean("secure", false)
        _lockAfter.value = prefs.getInt("lockAfter", 60)
    }

    fun setSecure(v: Boolean) { _secure.value = v; prefs.edit().putBoolean("secure", v).apply() }
    fun setLockAfter(v: Int) { _lockAfter.value = v; prefs.edit().putInt("lockAfter", v).apply() }

    fun setLock(v: Boolean) { _lock.value = v; prefs.edit().putBoolean("lock", v).apply() }
    fun setMonitor(v: Boolean) { _monitor.value = v; prefs.edit().putBoolean("monitor", v).apply() }
    fun setInterval(v: Int) { _interval.value = v; prefs.edit().putInt("interval", v).apply() }
    fun setDiskLimit(v: Int) { _diskLimit.value = v; prefs.edit().putInt("disk", v).apply() }
    fun setRamLimit(v: Int) { _ramLimit.value = v; prefs.edit().putInt("ram", v).apply() }

    fun setPeers(v: Boolean) { _peers.value = v; prefs.edit().putBoolean("peers", v).apply() }

    fun setMuted(serverId: String, muted: Boolean) {
        val s = if (muted) _muted.value + serverId else _muted.value - serverId
        _muted.value = s
        prefs.edit().putStringSet("muted", s).apply()
    }
}
