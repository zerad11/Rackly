package dev.rackly.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Обновление из релизов GitHub: проверяет releases/latest, скачивает Rackly.apk,
 * сверяет подпись с установленной версией и открывает установщик Android.
 */
object Updater {
    const val REPO = "zerad11/Rackly"

    data class Release(val version: String, val notes: String, val apkUrl: String, val size: Long, val page: String)

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Available(val r: Release) : State
        data class Downloading(val r: Release, val progress: Float) : State
        data class Ready(val r: Release, val file: File) : State
        data class Failed(val message: String, val r: Release? = null) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    }

    fun currentVersion(ctx: Context): String =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "0"

    /** Сравнение версий вида 0.4.12 (лишние части и префикс v игнорируются). */
    fun newer(a: String, b: String): Boolean {
        fun parts(v: String) = v.trimStart('v', 'V').split('.', '-').map { it.toIntOrNull() ?: 0 }
        val x = parts(a)
        val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    /** Тихая проверка при запуске: не чаще раза в 6 часов. */
    suspend fun autoCheck(ctx: Context) {
        val p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (!p.getBoolean("autoUpdate", true)) return
        val last = p.getLong("updateChecked", 0)
        if (System.currentTimeMillis() - last < 6 * 3600_000L && _state.value !is State.Available) return
        p.edit().putLong("updateChecked", System.currentTimeMillis()).apply()
        check(ctx, quiet = true)
    }

    suspend fun check(ctx: Context, quiet: Boolean = false) {
        if (_state.value is State.Downloading) return
        _state.value = State.Checking
        _state.value = try {
            val r = latest()
            if (r != null && newer(r.version, currentVersion(ctx))) {
                val skipped = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("updateSkip", "")
                if (quiet && skipped == r.version) State.Idle else State.Available(r)
            } else State.UpToDate
        } catch (e: Exception) {
            if (quiet) State.Idle else State.Failed(e.message ?: e.toString())
        }
    }

    fun skip(ctx: Context, r: Release) {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString("updateSkip", r.version).apply()
        _state.value = State.Idle
    }

    fun dismiss() {
        if (_state.value !is State.Downloading) _state.value = State.Idle
    }

    private suspend fun latest(): Release? = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("https://api.github.com/repos/$REPO/releases/latest")
            .header("Accept", "application/vnd.github+json").header("User-Agent", "Rackly").build()
        http.newCall(req).execute().use { resp ->
            when (resp.code) {
                200 -> {}
                404 -> throw IOException("Релизы недоступны: репозиторий $REPO закрыт или в нём ещё нет релизов. Пока скачивайте APK по ссылке вручную.")
                403, 429 -> throw IOException("GitHub временно ограничил запросы, попробуйте позже")
                else -> throw IOException("GitHub ответил ${resp.code}")
            }
            val o = JSONObject(resp.body!!.string())
            val assets = o.optJSONArray("assets")
            var url = ""
            var size = 0L
            for (i in 0 until (assets?.length() ?: 0)) {
                val a = assets!!.getJSONObject(i)
                if (a.optString("name").endsWith(".apk")) {
                    url = a.optString("browser_download_url")
                    size = a.optLong("size")
                    break
                }
            }
            if (url.isEmpty()) return@withContext null
            Release(o.optString("tag_name").trimStart('v'), o.optString("body").trim(), url, size, o.optString("html_url"))
        }
    }

    suspend fun download(ctx: Context, r: Release) {
        _state.value = State.Downloading(r, 0f)
        try {
            val file = withContext(Dispatchers.IO) {
                val dir = File(ctx.cacheDir, "share/update").apply { deleteRecursively(); mkdirs() }
                val out = File(dir, "Rackly-${r.version}.apk")
                val req = Request.Builder().url(r.apkUrl).header("User-Agent", "Rackly").build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("скачивание: HTTP ${resp.code}")
                    val body = resp.body!!
                    val total = body.contentLength().takeIf { it > 0 } ?: r.size
                    body.byteStream().use { input ->
                        out.outputStream().use { o ->
                            val buf = ByteArray(64 * 1024)
                            var done = 0L
                            var lastEmit = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                o.write(buf, 0, n)
                                done += n
                                if (total > 0 && done - lastEmit > 256 * 1024) {
                                    lastEmit = done
                                    _state.value = State.Downloading(r, (done.toFloat() / total).coerceIn(0f, 1f))
                                }
                            }
                        }
                    }
                }
                verify(ctx, out)
                out
            }
            _state.value = State.Ready(r, file)
        } catch (e: Exception) {
            _state.value = State.Failed(e.message ?: e.toString(), r)
        }
    }

    /** Проверяет, что APK — это Rackly, новее текущего и подписан тем же ключом. */
    private fun verify(ctx: Context, apk: File) {
        val pm = ctx.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        val info = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: throw IOException("файл повреждён — скачайте ещё раз")
        if (info.packageName != ctx.packageName) throw IOException("это не Rackly (${info.packageName})")
        val mine = pm.getPackageInfo(ctx.packageName, flags)
        if (Build.VERSION.SDK_INT >= 28 && longCode(info) <= longCode(mine)) throw IOException("скачанная версия не новее установленной")
        if (certs(info).isNotEmpty() && certs(info) != certs(mine)) {
            throw IOException("APK подписан другим ключом — Android не поставит его поверх. Установка отменена.")
        }
    }

    private fun longCode(p: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else @Suppress("DEPRECATION") p.versionCode.toLong()

    private fun certs(p: PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= 28) {
            val si = p.signingInfo ?: return emptySet()
            if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
        } else @Suppress("DEPRECATION") p.signatures
        val md = MessageDigest.getInstance("SHA-256")
        return sigs.orEmpty().map { s -> md.digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }.toSet()
    }

    fun canInstall(ctx: Context): Boolean = Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    fun permissionIntent(ctx: Context): Intent =
        Intent(AndroidSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))

    fun install(ctx: Context, file: File) {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)
        val i = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(i)
    }
}
