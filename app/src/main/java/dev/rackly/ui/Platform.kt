package dev.rackly.ui

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.util.Rational
import dev.rackly.vnc.Vnc
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * Показать системный запрос разрешения на VPN; колбэк вызовется, если пользователь согласился.
 * Реализация — в MainActivity.
 */
val LocalVpnPermission = staticCompositionLocalOf<(Intent, () -> Unit) -> Unit> { { _, _ -> } }

/** QR-код из текста или null, если текст не помещается. */
fun qrBitmap(text: String, size: Int = 900): ImageBitmap? = runCatching {
    val hints = mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L)
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
    val px = IntArray(m.width * m.height) { i -> if (m.get(i % m.width, i / m.width)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
    Bitmap.createBitmap(px, m.width, m.height, Bitmap.Config.ARGB_8888).asImageBitmap()
}.getOrNull()

/** Сканер QR из Google Play services: своя камера-активность, разрешение на камеру не нужно. */
fun scanQr(context: Context, onResult: (String) -> Unit, onError: (String) -> Unit) {
    val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
    GmsBarcodeScanning.getClient(context, options).startScan()
        .addOnSuccessListener { code -> code.rawValue?.let(onResult) ?: onError("Пустой QR-код") }
        .addOnCanceledListener { }
        .addOnFailureListener { e -> onError("Сканер недоступен: ${e.message}") }
}

fun shareText(context: Context, title: String, text: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    context.startActivity(Intent.createChooser(send, title))
}

/** Свернуть приложение в окно «картинка в картинке» с картинкой VNC. */
fun enterVncPip(activity: Activity) {
    val (w, h) = Vnc.size()
    val ratio = (w.toFloat() / h.coerceAtLeast(1)).coerceIn(0.42f, 2.38f)
    runCatching {
        activity.enterPictureInPictureMode(
            PictureInPictureParams.Builder().setAspectRatio(Rational((ratio * 1000).toInt(), 1000)).build()
        )
    }
}
