package dev.rackly.web

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.webkit.WebView
import androidx.core.content.FileProvider
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** Скачанный из веб-панели файл (лежит во временной папке, пока его не отправят или не сохранят). */
class WebDownload(val file: File, val mime: String)

/**
 * Загрузки во встроенном браузере веб-панелей. Android WebView сам ничего не скачивает,
 * а Grafana и многие панели отдают CSV/PNG через blob:-ссылки, созданные прямо в странице.
 */
object WebDownloads {
    private val main = Handler(Looper.getMainLooper())

    /**
     * Перехват программных «скачиваний»: <a download href="blob:…">.click(), dispatchEvent(click)
     * (так делает FileSaver, которым пользуется Grafana) и обычные клики по ссылкам с download.
     */
    const val INTERCEPT_JS = """(function () {
  if (window.__racklyDl || !window.RacklyDl) return;
  window.__racklyDl = 1;
  // Запоминаем сами Blob-объекты при создании ссылок: читать их напрямую надёжнее, чем fetch(blob:)
  var blobs = {};
  var oco = URL.createObjectURL;
  URL.createObjectURL = function (o) {
    var u = oco.apply(URL, arguments);
    try { if (o instanceof Blob) blobs[u] = o; } catch (e) {}
    return u;
  };
  function send(b, name) {
    var fr = new FileReader();
    fr.onloadend = function () { RacklyDl.save(String(fr.result), name, b.type || ''); };
    fr.onerror = function () { RacklyDl.fail('FileReader: ' + fr.error); };
    fr.readAsDataURL(b);
  }
  function grab(a) {
    if (!a || !a.hasAttribute || !a.hasAttribute('download')) return false;
    var href = a.href || a.getAttribute('href') || '';
    var name = a.getAttribute('download') || '';
    console.log('rackly-dl: ' + name + ' ' + href.slice(0, 60));
    if (blobs[href]) { send(blobs[href], name); return true; }
    if (href.indexOf('data:') === 0 || href.indexOf('blob:') === 0) {
      var x = new XMLHttpRequest();
      x.open('GET', href);
      x.responseType = 'blob';
      x.onload = function () { send(x.response, name); };
      x.onerror = function () { RacklyDl.fail('не удалось прочитать ' + href.slice(0, 40)); };
      x.send();
      return true;
    }
    if (href) { RacklyDl.url(href, name); return true; }
    return false;
  }
  var oc = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () { if (grab(this)) return; return oc.apply(this, arguments); };
  var od = EventTarget.prototype.dispatchEvent;
  EventTarget.prototype.dispatchEvent = function (e) {
    if (e && e.type === 'click' && this instanceof HTMLAnchorElement && grab(this)) return true;
    return od.apply(this, arguments);
  };
  document.addEventListener('click', function (e) {
    var t = e.target, a = t && t.closest ? t.closest('a[download]') : null;
    if (a && grab(a)) { e.preventDefault(); e.stopPropagation(); }
  }, true);
  console.log('rackly-dl: ready');
})();"""

    /** JS для blob:-ссылки, которую WebView отдал в DownloadListener (переход на blob вместо клика). */
    fun blobJs(url: String, name: String) =
        "fetch(${quote(url)}).then(function(r){return r.blob()}).then(function(b){var fr=new FileReader();" +
            "fr.onloadend=function(){RacklyDl.save(String(fr.result),${quote(name)},b.type||'')};fr.readAsDataURL(b)})" +
            ".catch(function(e){RacklyDl.fail(String(e))});"

    private fun quote(s: String) = "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'"

    /** Мост для страницы: результаты приходят в onDone/onError на главном потоке. */
    class Bridge(
        private val ctx: Context,
        private val onDone: (WebDownload) -> Unit,
        private val onError: (String) -> Unit,
    ) {
        @JavascriptInterface
        fun save(dataUrl: String, name: String, mime: String) {
            try {
                val comma = dataUrl.indexOf(',')
                val header = dataUrl.substring(0, maxOf(comma, 0))
                val payload = dataUrl.substring(comma + 1)
                val type = mime.substringBefore(';').trim().ifEmpty { header.removePrefix("data:").substringBefore(';').ifEmpty { "application/octet-stream" } }
                val bytes = if (header.contains(";base64")) Base64.decode(payload, Base64.DEFAULT)
                else URLDecoder.decode(payload, "UTF-8").toByteArray()
                val file = store(ctx, fileName(name, type), bytes)
                main.post { onDone(WebDownload(file, type)) }
            } catch (e: Exception) {
                main.post { onError(e.message ?: e.javaClass.simpleName) }
            }
        }

        @JavascriptInterface
        fun url(href: String, name: String) {
            download(ctx, href, null, null, null, name, onDone, onError)
        }

        @JavascriptInterface
        fun fail(message: String) {
            main.post { onError(message) }
        }
    }

    /** Обычная загрузка по http(s) (через наш туннель на 127.0.0.1) с куками страницы. */
    fun download(
        ctx: Context,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        nameHint: String?,
        onDone: (WebDownload) -> Unit,
        onError: (String) -> Unit,
    ) {
        Thread {
            try {
                val conn = URL(url).openConnection() as HttpURLConnection
                if (conn is HttpsURLConnection && conn.url.host == "127.0.0.1") trustLocal(conn)
                conn.connectTimeout = 15000
                conn.readTimeout = 120000
                userAgent?.let { conn.setRequestProperty("User-Agent", it) }
                CookieManager.getInstance().getCookie(url)?.let { conn.setRequestProperty("Cookie", it) }
                val code = conn.responseCode
                if (code >= 400) throw java.io.IOException("Сервер ответил $code")
                val type = (mimeType?.takeIf { it.isNotBlank() } ?: conn.contentType ?: "application/octet-stream").substringBefore(';').trim()
                val disposition = contentDisposition?.takeIf { it.isNotBlank() } ?: conn.getHeaderField("Content-Disposition")
                val name = nameHint?.takeIf { it.isNotBlank() } ?: URLUtil.guessFileName(url, disposition, type)
                val bytes = conn.inputStream.use { it.readBytes() }
                val file = store(ctx, fileName(name, type), bytes)
                main.post { onDone(WebDownload(file, type)) }
            } catch (e: Exception) {
                main.post { onError(e.message ?: e.javaClass.simpleName) }
            }
        }.apply { isDaemon = true }.start()
    }

    /** Сертификат 127.0.0.1 проверять бессмысленно — это наш собственный туннель к своему серверу. */
    private fun trustLocal(conn: HttpsURLConnection) {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        conn.sslSocketFactory = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trustAll), null) }.socketFactory
        conn.setHostnameVerifier { host, _ -> host == "127.0.0.1" }
    }

    private fun fileName(name: String, mime: String): String {
        var n = name.substringAfterLast('/').replace(Regex("[\\\\:*?\"<>|\\u0000-\\u001f]"), "_").trim().ifEmpty { "download" }
        if (!n.contains('.')) {
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: if (mime == "text/csv") "csv" else null
            if (ext != null) n += ".$ext"
        }
        return n.take(120)
    }

    private fun store(ctx: Context, name: String, bytes: ByteArray): File {
        val dir = File(ctx.cacheDir, "share/web").apply { mkdirs() }
        return File(dir, name).apply { writeBytes(bytes) }
    }

    fun shareIntent(ctx: Context, d: WebDownload): Intent {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", d.file)
        val send = Intent(Intent.ACTION_SEND).setType(d.mime).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return Intent.createChooser(send, d.file.name).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun openIntent(ctx: Context, d: WebDownload): Intent {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", d.file)
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, d.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return Intent.createChooser(view, d.file.name).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** Сохранить в общую папку «Загрузки» (Android 10+ — без разрешений). */
    val canSaveToDownloads get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    fun saveToDownloads(ctx: Context, d: WebDownload): String {
        check(canSaveToDownloads)
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, d.file.name)
            put(MediaStore.Downloads.MIME_TYPE, d.mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw java.io.IOException("Не удалось создать файл в «Загрузках»")
        ctx.contentResolver.openOutputStream(uri)!!.use { out -> d.file.inputStream().use { it.copyTo(out) } }
        return d.file.name
    }

    /** Подключить загрузки к WebView. */
    fun attach(wv: WebView, onDone: (WebDownload) -> Unit, onError: (String) -> Unit, onStart: () -> Unit) {
        val ctx = wv.context.applicationContext
        wv.addJavascriptInterface(Bridge(ctx, { onDone(it) }, onError), "RacklyDl")
        wv.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            onStart()
            if (url.startsWith("blob:") || url.startsWith("data:")) {
                wv.evaluateJavascript(blobJs(url, URLUtil.guessFileName(url, contentDisposition, mimeType)), null)
            } else {
                download(ctx, url, userAgent, contentDisposition, mimeType, null, onDone, onError)
            }
        }
    }
}
