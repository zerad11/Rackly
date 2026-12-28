package dev.rackly.vnc

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sin

/** Демо-«рабочий стол»: живая картинка, клики и ввод с клавиатуры видны на экране. */
class DemoVnc : VncSource {
    override val width = 1280
    override val height = 720
    override val name = "Демо-рабочий стол"
    override val fb = IntArray(width * height)
    override val dirty = DirtyRect()
    override val lock = Any()

    private val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bmp)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clicks = ArrayDeque<Pair<Float, Float>>()
    private val typed = StringBuilder()
    private var cursor = Pair(640f, 360f)
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    @Volatile
    private var closed = false

    override fun run(onUpdate: () -> Unit, onResize: () -> Unit) {
        var t = 0
        while (!closed) {
            draw(t++)
            synchronized(lock) {
                bmp.getPixels(fb, 0, width, 0, 0, width, height)
                dirty.add(0, 0, width, height)
            }
            onUpdate()
            try {
                Thread.sleep(200)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    @Synchronized
    private fun draw(t: Int) {
        canvas.drawColor(0xFF1E2A38.toInt())
        // «окно» с графиком
        paint.color = 0xFF2B3A4D.toInt()
        canvas.drawRoundRect(RectF(80f, 80f, 860f, 560f), 18f, 18f, paint)
        paint.color = 0xFF37506B.toInt()
        canvas.drawRoundRect(RectF(80f, 80f, 860f, 130f), 18f, 18f, paint)
        paint.color = 0xFFE6EDF3.toInt()
        paint.textSize = 26f
        canvas.drawText("Мониторинг — демо", 110f, 114f, paint)
        for (i in 0 until 24) {
            val h = 60f + 140f * (1f + sin((t * 0.25f) + i * 0.5f).toFloat())
            paint.color = if (h > 300f) 0xFFE0A100.toInt() else 0xFF7FD1AE.toInt()
            canvas.drawRect(120f + i * 30f, 530f - h, 142f + i * 30f, 530f, paint)
        }
        // часы и подсказки
        paint.color = 0xFFE6EDF3.toInt()
        paint.textSize = 72f
        canvas.drawText(clock.format(Date()), 920f, 180f, paint)
        paint.textSize = 24f
        paint.color = 0xFF9BB8AD.toInt()
        canvas.drawText("Нажмите на экран — появится точка", 920f, 240f, paint)
        canvas.drawText("Наберите текст — он появится ниже", 920f, 275f, paint)
        paint.color = 0xFFE6EDF3.toInt()
        paint.textSize = 30f
        canvas.drawText("> " + typed.takeLast(26) + if (t % 4 < 2) "_" else "", 920f, 340f, paint)
        // клики и курсор
        paint.color = 0xFFF2B8B5.toInt()
        clicks.forEach { (x, y) -> canvas.drawCircle(x, y, 12f, paint) }
        paint.color = 0xFFFFFFFF.toInt()
        canvas.drawCircle(cursor.first, cursor.second, 6f, paint)
    }

    @Synchronized
    override fun pointer(x: Int, y: Int, mask: Int) {
        cursor = Pair(x.toFloat(), y.toFloat())
        if (mask != 0) {
            clicks.addLast(Pair(x.toFloat(), y.toFloat()))
            while (clicks.size > 30) clicks.removeFirst()
        }
    }

    @Synchronized
    override fun key(keysym: Int, down: Boolean) {
        if (!down) return
        when {
            keysym == 0xff08 -> if (typed.isNotEmpty()) typed.deleteCharAt(typed.length - 1)
            keysym == 0xff0d -> typed.clear()
            keysym in 0x20..0xff -> typed.append(keysym.toChar())
            keysym and 0x01000000 != 0 -> typed.appendCodePoint(keysym and 0xffffff)
        }
    }

    override fun close() {
        closed = true
    }
}
