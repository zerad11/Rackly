package dev.rackly.ui

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import dev.rackly.data.Server
import dev.rackly.ssh.Connector
import dev.rackly.ssh.Demo
import dev.rackly.ssh.HostKeyChangedException
import dev.rackly.ssh.SshSession
import dev.rackly.ssh.Stats
import dev.rackly.ssh.StatsParser
import dev.rackly.ssh.VpnPermissionNeeded
import dev.rackly.ssh.chain
import dev.rackly.ssh.describeError
import dev.rackly.ssh.isFatal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Опрашивает статистику сервера, пока открыт экран.
 * Всё состояние — Compose state, меняется только из главного потока.
 */
class DashboardController(private val ctx: Context, val server: Server, private val script: String) {
    var stats by mutableStateOf<Stats?>(null); private set
    var error by mutableStateOf<String?>(null); private set
    var connecting by mutableStateOf(true); private set
    /** Новый отпечаток ключа хоста, если он сменился. */
    var hostKeyChanged by mutableStateOf<String?>(null); private set
    /** Системный запрос разрешения на VPN, если оно нужно. */
    var vpnIntent by mutableStateOf<Intent?>(null); private set
    /** Опрос остановлен из-за ошибки, которую не исправить повтором. */
    var paused by mutableStateOf(false); private set
    /** Увеличивается, чтобы перезапустить цикл опроса. */
    var generation by mutableIntStateOf(0); private set

    val cpuHist: SnapshotStateList<Float> = mutableStateListOf()
    val rxHist: SnapshotStateList<Float> = mutableStateListOf()
    val txHist: SnapshotStateList<Float> = mutableStateListOf()

    var cmdOutput by mutableStateOf<String?>(null); private set
    var cmdRunning by mutableStateOf(false); private set

    suspend fun pollLoop() {
        if (paused) return
        var failures = 0
        while (true) {
            try {
                if (stats == null) connecting = true
                val st = if (server.isDemo) {
                    delay(300)
                    Demo.stats()
                } else {
                    StatsParser.parse(Connector.exec(ctx, server, script, 30).output)
                }
                stats = st
                if (!server.isDemo) dev.rackly.monitor.MetricsHistory.add(ctx, server.id, st)
                error = null
                connecting = false
                failures = 0
                push(cpuHist, st.cpu.toFloat())
                push(rxHist, st.net.sumOf { it.rxRate }.toFloat())
                push(txHist, st.net.sumOf { it.txRate }.toFloat())
                delay(if (server.isDemo) 2000 else 1500)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Соединение общее с терминалом и VNC — Connector сам закроет его, если оно умерло
                connecting = false
                error = describeError(e)
                if (e.isFatal()) {
                    hostKeyChanged = e.chain().filterIsInstance<HostKeyChangedException>().firstOrNull()?.fingerprint
                    vpnIntent = e.chain().filterIsInstance<VpnPermissionNeeded>().firstOrNull()?.intent
                    paused = true
                    return // не долбим сервер неверным ключом — fail2ban забанит
                }
                failures++
                delay((3_000L shl (failures - 1).coerceAtMost(3)).coerceAtMost(30_000L))
            }
        }
    }

    fun retry() {
        paused = false
        error = null
        vpnIntent = null
        generation++
    }

    fun trustNewKey() {
        SshSession.forgetHostKey(ctx, server)
        hostKeyChanged = null
        retry()
    }

    suspend fun run(cmd: String) {
        if (cmd.isBlank() || cmdRunning) return
        cmdRunning = true
        cmdOutput = try {
            "$ $cmd\n" + Connector.runUser(ctx, server, cmd)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "Ошибка: " + describeError(e)
        } finally {
            cmdRunning = false
        }
    }

    fun close() = Connector.close(server.id)

    private fun push(list: SnapshotStateList<Float>, v: Float) {
        list.add(v)
        while (list.size > HISTORY) list.removeAt(0)
    }
}
