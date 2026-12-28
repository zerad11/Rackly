package dev.rackly.ui

import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import dev.rackly.ui.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

/** Управление полем ввода терминала извне: показать/спрятать клавиатуру. */
class TermInputHandle {
    internal var view: TermInputView? = null
    internal var pendingShow = false

    fun show() {
        val v = view
        if (v == null) pendingShow = true else v.showKeyboard()
    }

    fun hide() {
        pendingShow = false
        view?.hideKeyboard()
    }
}

/**
 * Поле ввода для терминала и VNC, как в Termux: клавиатура отдаёт каждое нажатие напрямую,
 * без промежуточного текстового поля. Так символы не теряются и не дублируются при быстром наборе.
 */
internal class TermInputView(context: Context) : View(context) {
    var onText: (String) -> Unit = {}
    var onBackspace: () -> Unit = {}
    var onEnter: () -> Unit = {}
    var onFocus: (Boolean) -> Unit = {}

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        contentDescription = "Нажмите сюда, чтобы печатать"
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(out: EditorInfo): InputConnection {
        // «Видимый пароль» без подсказок: клавиатура не исправляет слова и шлёт символы сразу
        out.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        out.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, true) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                super.commitText(text, newCursorPosition)
                flush()
                return true
            }

            override fun finishComposingText(): Boolean {
                super.finishComposingText()
                flush()
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                // Пока ничего не набирается (буфер пуст) — это Backspace для терминала
                if (editable.isNullOrEmpty()) repeat(beforeLength.coerceAtLeast(1)) { onBackspace() }
                return super.deleteSurroundingText(beforeLength, afterLength)
            }

            private fun flush() {
                val e = editable ?: return
                val s = e.toString()
                e.clear()
                emit(s)
            }
        }
    }

    private fun emit(s: String) {
        if (s.isEmpty()) return
        val buf = StringBuilder()
        for (c in s) {
            if (c == '\n') {
                if (buf.isNotEmpty()) onText(buf.toString())
                buf.clear()
                onEnter()
            } else {
                buf.append(c)
            }
        }
        if (buf.isNotEmpty()) onText(buf.toString())
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_BACK -> return super.onKeyDown(keyCode, event)
            KeyEvent.KEYCODE_DEL -> onBackspace()
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> onEnter()
            KeyEvent.KEYCODE_TAB -> onText("\t")
            KeyEvent.KEYCODE_ESCAPE -> onText("\u001b")
            else -> {
                val c = event.getUnicodeChar(event.metaState and KeyEvent.META_CTRL_MASK.inv())
                if (c == 0) return super.onKeyDown(keyCode, event)
                val s = String(Character.toChars(c))
                // Ctrl с физической клавиатуры
                onText(if (event.isCtrlPressed && s.length == 1 && s[0].lowercaseChar() in 'a'..'z') Char(s[0].lowercaseChar() - 'a' + 1).toString() else s)
            }
        }
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP) {
            performClick()
            showKeyboard()
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        onFocus(gainFocus)
    }

    fun showKeyboard() {
        requestFocus()
        post {
            requestFocus()
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    fun hideKeyboard() {
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(windowToken, 0)
        clearFocus()
    }
}

/** Полоска «нажмите, чтобы печатать» с нативным полем ввода под ней. */
@Composable
internal fun KeyInput(handle: TermInputHandle, onText: (String) -> Unit, onBackspace: () -> Unit, onEnter: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val text by rememberUpdatedState(onText)
    val back by rememberUpdatedState(onBackspace)
    val enter by rememberUpdatedState(onEnter)
    Box(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .height(40.dp)
            .background(MaterialTheme.colorScheme.surfaceContainer),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            if (focused) "⌨ Печатайте — символы сразу уходят в терминал, ⏎ — Enter"
            else "⌨ Нажмите сюда или на терминал, чтобы печатать",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
        AndroidView(
            factory = { c ->
                TermInputView(c).also { v ->
                    v.onText = { text(it) }
                    v.onBackspace = { back() }
                    v.onEnter = { enter() }
                    v.onFocus = { focused = it }
                    handle.view = v
                    if (handle.pendingShow) {
                        handle.pendingShow = false
                        v.post { v.showKeyboard() }
                    }
                }
            },
            onRelease = { v ->
                if (handle.view === v) handle.view = null
            },
            modifier = Modifier.matchParentSize(),
        )
    }
}
