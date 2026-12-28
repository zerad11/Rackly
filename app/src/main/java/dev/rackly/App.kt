package dev.rackly

import kotlinx.coroutines.launch
import android.app.Application
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import dev.rackly.data.ServerStore
import dev.rackly.data.Settings
import dev.rackly.monitor.Monitor
import dev.rackly.web.WebPanels
import dev.rackly.data.ShortcutStore
import dev.rackly.data.scenarioExamples
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.Security

class App : Application() {
    /** Текст последнего падения (если было) — показывается при следующем запуске. */
    val crashFile get() = File(filesDir, "last_crash.txt")

    private fun installCrashLog() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching {
                val sw = StringWriter()
                e.printStackTrace(PrintWriter(sw))
                val info = packageManager.getPackageInfo(packageName, 0)
                crashFile.writeText(
                    "Rackly ${info.versionName} · Android ${Build.VERSION.RELEASE} · ${Build.MANUFACTURER} ${Build.MODEL}\n" +
                        "Поток: ${thread.name}\n\n$sw"
                )
            }
            previous?.uncaughtException(thread, e)
        }
    }

    lateinit var store: ServerStore
        private set
    lateinit var shortcuts: ShortcutStore
        private set
    lateinit var scenarios: ShortcutStore
        private set
    lateinit var clusters: dev.rackly.k8s.ClusterStore

    /** Пульты и источники метрик. */
    lateinit var pult: dev.rackly.data.PultStore
    lateinit var cloud: dev.rackly.cloud.CloudStore
        private set

    override fun onCreate() {
        super.onCreate()
        dev.rackly.ui.L.init(this)
        installCrashLog()
        // В Android встроен урезанный провайдер "BC" без Ed25519/X25519.
        // Заменяем его полноценным, sshj обращается к нему по имени "BC".
        Security.removeProvider("BC")
        Security.addProvider(BouncyCastleProvider())
        Settings.init(this)
        dev.rackly.ssh.ConnLog.init(this)
        store = ServerStore(this)
        shortcuts = ShortcutStore(this)
        scenarios = ShortcutStore(this, "scenarios.bin", ::scenarioExamples)
        clusters = dev.rackly.k8s.ClusterStore(this)
        pult = dev.rackly.data.PultStore(this)
        cloud = dev.rackly.cloud.CloudStore(this)
        WebPanels.init(this)
        Monitor.init(this)
        Monitor.schedule(this)
        // Уведомление о VPN появляется и исчезает вместе с туннелями
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main).launch {
            dev.rackly.ssh.Vpn.state.collect { dev.rackly.ssh.KeepConnectedService.sync(this@App) }
        }
    }
}
