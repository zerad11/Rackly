package dev.rackly.ui

import android.content.Context
import android.util.LruCache
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import java.util.Locale

/**
 * Перевод интерфейса. Тексты приложения пишутся по-русски; для английского они подменяются
 * по словарю assets/i18n/en.tsv: целиком, а составные строки (с числами, именами) — по кусочкам.
 */
object L {
    @Volatile var english = false
        private set
    private var exact: Map<String, String> = emptyMap()
    private var pieces: Regex? = null
    private val cache = LruCache<String, String>(3000)
    private val cyr = Regex("[А-Яа-яЁё]")

    /** "system" | "ru" | "en" */
    fun mode(ctx: Context): String = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("lang", "system") ?: "system"

    fun setMode(ctx: Context, m: String) {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString("lang", m).apply()
        init(ctx)
    }

    fun init(ctx: Context) {
        val m = mode(ctx)
        english = m == "en" || (m == "system" && Locale.getDefault().language != "ru")
        cache.evictAll()
        if (english && exact.isEmpty()) runCatching { load(ctx) }
    }

    private fun unesc(s: String): String {
        val b = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) { 'n' -> b.append('\n'); 't' -> b.append('\t'); 'r' -> b.append('\r'); '\\' -> b.append('\\'); else -> b.append(s[i + 1]) }
                i += 2
            } else { b.append(c); i++ }
        }
        return b.toString()
    }

    private fun load(ctx: Context) {
        val m = HashMap<String, String>()
        ctx.assets.open("i18n/en.tsv").bufferedReader().useLines { lines ->
            lines.forEach { l ->
                val tab = l.indexOf('\t')
                if (tab > 0) m[unesc(l.substring(0, tab))] = unesc(l.substring(tab + 1))
            }
        }
        exact = m
        // Короткие кусочки (единицы «с», «мин») — только как отдельные слова, иначе испортят другие слова
        val alt = m.keys.filter { it.isNotBlank() }.sortedByDescending { it.length }.joinToString("|") { k ->
            val q = Regex.escape(k)
            if (k.trim().length <= 4 && k.trim().all { it.isLetter() }) "(?<!\\p{L})$q(?!\\p{L})" else q
        }
        pieces = Regex(alt)
    }

    /** Перевести строку для показа. */
    fun t(s: String): String {
        if (!english || s.isEmpty() || !cyr.containsMatchIn(s)) return s
        exact[s]?.let { return it }
        cache.get(s)?.let { return it }
        val r = pieces?.replace(s) { mr -> exact[mr.value] ?: mr.value } ?: s
        cache.put(s, r)
        return r
    }
}

/** Text с переводом: подменяет material3.Text во всём приложении. */
@Composable
fun Text(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontStyle: FontStyle? = null,
    fontWeight: FontWeight? = null,
    fontFamily: FontFamily? = null,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    textDecoration: TextDecoration? = null,
    textAlign: TextAlign? = null,
    lineHeight: TextUnit = TextUnit.Unspecified,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    onTextLayout: ((TextLayoutResult) -> Unit)? = null,
    style: TextStyle = LocalTextStyle.current,
) = androidx.compose.material3.Text(
    text = L.t(text), modifier = modifier, color = color, fontSize = fontSize, fontStyle = fontStyle, fontWeight = fontWeight,
    fontFamily = fontFamily, letterSpacing = letterSpacing, textDecoration = textDecoration, textAlign = textAlign,
    lineHeight = lineHeight, overflow = overflow, softWrap = softWrap, maxLines = maxLines, minLines = minLines,
    onTextLayout = onTextLayout, style = style,
)
