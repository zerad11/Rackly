package dev.rackly.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import java.util.Locale

val Mono = FontFamily.Monospace
val Warn = Color(0xFFE0A100)
val Good = Color(0xFF2E9E6A)

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        // Android 12+: цвета из обоев (Material You)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme(primary = Color(0xFF7FD1AE), secondary = Color(0xFF9CC9FF), tertiary = Color(0xFFF2B8B5))
        else -> lightColorScheme(primary = Color(0xFF006C4C), secondary = Color(0xFF2F5F95), tertiary = Color(0xFF9C4146))
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
fun levelColor(fraction: Float): Color = when {
    fraction < 0.7f -> MaterialTheme.colorScheme.primary
    fraction < 0.9f -> Warn
    else -> MaterialTheme.colorScheme.error
}

fun fmtBytes(b: Long): String = fmtUnits(b.toDouble(), arrayOf("Б", "КБ", "МБ", "ГБ", "ТБ"))

fun fmtRate(bytesPerSec: Double): String = fmtUnits(bytesPerSec, arrayOf("Б/с", "КБ/с", "МБ/с", "ГБ/с"))

private fun fmtUnits(v: Double, units: Array<String>): String {
    var x = v
    var i = 0
    while (x >= 1024 && i < units.lastIndex) {
        x /= 1024
        i++
    }
    val pattern = if (i == 0 || x >= 100) "%.0f %s" else "%.1f %s"
    return String.format(Locale.US, pattern, x, units[i])
}

fun fmtDuration(sec: Long): String {
    val d = sec / 86400
    val h = sec % 86400 / 3600
    val m = sec % 3600 / 60
    return when {
        d > 0 -> "$d д $h ч"
        h > 0 -> "$h ч $m мин"
        else -> "$m мин"
    }
}

fun fmtAgo(sec: Long): String = when {
    sec < 60 -> "$sec с назад"
    sec < 3600 -> "${sec / 60} мин назад"
    sec < 86400 -> "${sec / 3600} ч назад"
    else -> "${sec / 86400} д назад"
}

fun fmtNum(v: Double): String = String.format(Locale.US, "%.2f", v)
