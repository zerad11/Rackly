package dev.rackly.ui

import android.app.Activity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import dev.rackly.ui.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rackly.target.ServerTarget
import dev.rackly.target.Target
import dev.rackly.vnc.Vnc
import kotlin.math.min
import kotlin.math.roundToInt

/** Вкладка VNC сервера. */
@Composable
fun VncTab(target: Target) {
    val ctx = LocalContext.current
    val status by Vnc.status.collectAsStateWithLifecycle()
    val activeId by Vnc.serverId.collectAsStateWithLifecycle()
    val requestVpn = LocalVpnPermission.current
    val keyboard = LocalSoftwareKeyboardController.current
    val input = remember { TermInputHandle() }
    var showKeys by remember { mutableStateOf(false) }
    var ctrl by remember { mutableStateOf(false) }
    var alt by remember { mutableStateOf(false) }
    var resetView by remember { mutableIntStateOf(0) }
    val mine = activeId == target.id
    // Для пода порт и пароль VNC задаются прямо здесь (у сервера — в его настройках)
    val podLike = target !is ServerTarget && !target.isDemo
    var port by rememberSaveable(target.id) { mutableStateOf(target.vncPort.toString()) }
    var password by rememberSaveable(target.id) { mutableStateOf(target.vncPassword) }
    fun connect() = Vnc.connect(ctx, target, port.toIntOrNull() ?: 5900, password)

    DisposableEffect(Unit) {
        Vnc.onScreen = true
        onDispose { Vnc.onScreen = false }
    }

    fun keysym(ks: Int) {
        Vnc.tap(ks, ctrl, alt)
        ctrl = false
        alt = false
    }

    val st = status
    when {
        !mine || st is Vnc.Status.Idle -> ConnectCard(
            target, otherActive = activeId != null && !mine,
            podLike = podLike, port = port, onPort = { port = it.filter(Char::isDigit).take(5) }, password = password, onPassword = { password = it },
        ) { connect() }

        st is Vnc.Status.Connecting -> Column(
            Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CircularProgressIndicator()
            Spacer(Modifier.height(12.dp))
            Text(if (target.isDemo) "Запускаю демо-рабочий стол…" else if (podLike) "Подключаюсь к VNC через port-forward…" else "Подключаюсь к VNC через SSH…")
        }

        st is Vnc.Status.Failed -> Column(Modifier.fillMaxSize().padding(16.dp)) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(st.message, color = MaterialTheme.colorScheme.onErrorContainer)
                    val intent = st.vpnIntent
                    if (intent != null) Button(onClick = { requestVpn(intent) { connect() } }) { Text("Разрешить VPN") }
                    else Button(onClick = { connect() }) { Text("Повторить") }
                }
            }
            Spacer(Modifier.height(12.dp))
            VncHelp(target)
        }

        else -> Column(Modifier.fillMaxSize()) {
            VncView(Modifier.weight(1f).fillMaxWidth(), interactive = true, resetKey = resetView)
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainer)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // На узких экранах кнопки не ломаются в столбик, а прокручиваются
                TextButton(onClick = {
                    showKeys = !showKeys
                    if (!showKeys) input.hide()
                }) { Text(if (showKeys) "⌨ Скрыть" else "⌨ Клавиши", maxLines = 1, softWrap = false) }
                TextButton(onClick = { resetView++ }) { Text("⤢ Вписать", maxLines = 1, softWrap = false) }
                TextButton(onClick = { (ctx as? Activity)?.let { enterVncPip(it) } }) { Text("▣ В окно", maxLines = 1, softWrap = false) }
                TextButton(onClick = { Vnc.disconnect() }) { Text("✕ Отключить", maxLines = 1, softWrap = false) }
            }
            if (showKeys) {
                ExtraKeys(
                    ctrl = ctrl,
                    alt = alt,
                    onCtrl = { ctrl = !ctrl },
                    onAlt = { alt = !alt },
                    onText = { t ->
                        when (t) {
                            "\u001b" -> keysym(Vnc.XK_ESC)
                            "\t" -> keysym(Vnc.XK_TAB)
                            else -> t.forEach { keysym(Vnc.keysymOf(it)) }
                        }
                    },
                    onSpecial = { name ->
                        keysym(
                            when (name) {
                                "up" -> Vnc.XK_UP
                                "down" -> Vnc.XK_DOWN
                                "left" -> Vnc.XK_LEFT
                                "right" -> Vnc.XK_RIGHT
                                "home" -> 0xff50
                                "end" -> 0xff57
                                "pgup" -> 0xff55
                                else -> 0xff56
                            }
                        )
                    },
                )
                KeyInput(
                    handle = input,
                    onText = { t -> t.forEach { keysym(Vnc.keysymOf(it)) } },
                    onBackspace = { keysym(Vnc.XK_BACKSPACE) },
                    onEnter = { keysym(Vnc.XK_ENTER) },
                )
                // Фокус — только после того, как поле ввода появилось на экране
                LaunchedEffect(Unit) { input.show() }
            }
        }
    }
}

@Composable
private fun ConnectCard(
    target: Target,
    otherActive: Boolean,
    podLike: Boolean,
    port: String,
    onPort: (String) -> Unit,
    password: String,
    onPassword: (String) -> Unit,
    onConnect: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ElevatedCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Удалённый рабочий стол", style = MaterialTheme.typography.titleMedium)
                Text(
                    when {
                        target.isDemo -> "Демо-рабочий стол: можно потрогать жесты, клавиатуру и окно поверх других приложений."
                        podLike -> "VNC идёт через Kubernetes port-forward к порту контейнера — Service и Ingress не нужны."
                        else -> "VNC идёт через SSH-туннель к 127.0.0.1:${target.vncPort} на сервере — открывать порт VNC наружу не нужно."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (otherActive) {
                    Text(
                        "Сейчас открыт VNC сервера «${Vnc.serverName}» — он отключится.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (podLike) {
                    OutlinedTextField(port, onPort, label = { Text("Порт VNC в контейнере") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(
                        password, onPassword,
                        label = { Text("Пароль VNC (если есть)") },
                        singleLine = true,
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Button(onClick = onConnect, modifier = Modifier.fillMaxWidth()) { Text("Подключить VNC") }
            }
        }
        VncHelp(target)
    }
}

@Composable
private fun VncHelp(target: Target) {
    if (target.isDemo) return
    val pod = target !is ServerTarget
    ElevatedCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Управление", style = MaterialTheme.typography.titleSmall)
            Text(
                "Касание — клик · удержание — правый клик · провести пальцем — перетаскивание · двумя пальцами — масштаб и сдвиг. " +
                    "При сворачивании приложения картинка остаётся в маленьком окне.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (pod) {
                Text("VNC в контейнере", style = MaterialTheme.typography.titleSmall)
                Text(
                    "В контейнере должен слушать VNC-сервер (x11vnc, tigervnc, образы вроде dorowu/ubuntu-desktop-lxde-vnc). " +
                        "Поднять его можно сценарием «VNC в поде» на вкладке «Сценарии».",
                    style = MaterialTheme.typography.bodySmall,
                )
                return@Column
            }
            Text("Если VNC ещё не настроен на сервере", style = MaterialTheme.typography.titleSmall)
            Text(
                "Рабочий стол уже запущен (X11):\n  sudo apt install x11vnc\n  x11vnc -storepasswd\n  x11vnc -localhost -display :0 -forever -rfbauth ~/.vnc/passwd\n\n" +
                    "Отдельный рабочий стол:\n  sudo apt install tigervnc-standalone-server\n  vncserver -localhost yes :0\n\n" +
                    "Порт и пароль VNC — в настройках сервера (кнопка ✎ сверху).",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = Mono,
            )
        }
    }
}

/**
 * Картинка VNC. interactive: касания уходят на сервер как мышь, двумя пальцами — масштаб.
 */
@Composable
fun VncView(modifier: Modifier = Modifier, interactive: Boolean, resetKey: Int = 0) {
    val bmp by Vnc.bitmap.collectAsStateWithLifecycle()
    val frame = Vnc.frame.collectAsStateWithLifecycle()
    var zoom by remember(resetKey) { mutableFloatStateOf(1f) }
    var pan by remember(resetKey) { mutableStateOf(Offset.Zero) }
    val img = remember(bmp) { bmp?.asImageBitmap() }

    // Геометрия: картинка вписана в область и центрирована, плюс масштаб и сдвиг пользователя
    fun scaleFor(w: Float, h: Float): Float {
        val b = bmp ?: return 1f
        return min(w / b.width, h / b.height) * zoom
    }

    fun origin(w: Float, h: Float, sc: Float): Offset {
        val b = bmp ?: return Offset.Zero
        return Offset((w - b.width * sc) / 2 + pan.x, (h - b.height * sc) / 2 + pan.y)
    }

    fun toImage(p: Offset, size: IntSize): Pair<Int, Int>? {
        val b = bmp ?: return null
        val sc = scaleFor(size.width.toFloat(), size.height.toFloat())
        val o = origin(size.width.toFloat(), size.height.toFloat(), sc)
        val x = ((p.x - o.x) / sc).toInt().coerceIn(0, b.width - 1)
        val y = ((p.y - o.y) / sc).toInt().coerceIn(0, b.height - 1)
        return x to y
    }

    fun transform(zoomChange: Float, panChange: Offset, centroid: Offset, size: IntSize) {
        val b = bmp ?: return
        val w = size.width.toFloat()
        val h = size.height.toFloat()
        val oldSc = scaleFor(w, h)
        val o = origin(w, h, oldSc)
        val ix = (centroid.x - o.x) / oldSc
        val iy = (centroid.y - o.y) / oldSc
        val newZoom = (zoom * zoomChange).coerceIn(1f, 8f)
        val newSc = min(w / b.width, h / b.height) * newZoom
        val baseX = (w - b.width * newSc) / 2
        val baseY = (h - b.height * newSc) / 2
        zoom = newZoom
        pan = if (newZoom <= 1.01f) Offset.Zero
        else Offset(centroid.x - ix * newSc - baseX + panChange.x, centroid.y - iy * newSc - baseY + panChange.y)
    }

    val gestures = if (!interactive) Modifier else Modifier.pointerInput(resetKey) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val start = down.position
            val t0 = down.uptimeMillis
            var tEnd = t0
            var multi = false
            var dragging = false
            var last = start
            while (true) {
                val ev = awaitPointerEvent()
                val pressed = ev.changes.filter { it.pressed }
                if (pressed.isEmpty()) {
                    tEnd = ev.changes.firstOrNull()?.uptimeMillis ?: t0
                    break
                }
                if (pressed.size >= 2) {
                    if (dragging) {
                        toImage(last, size)?.let { (x, y) -> Vnc.pointer(x, y, 0) }
                        dragging = false
                    }
                    multi = true
                    transform(ev.calculateZoom(), ev.calculatePan(), ev.calculateCentroid(), size)
                    ev.changes.forEach { it.consume() }
                } else if (!multi) {
                    val p = pressed[0].position
                    if (!dragging && (p - start).getDistance() > viewConfiguration.touchSlop) {
                        dragging = true
                        toImage(start, size)?.let { (x, y) -> Vnc.pointer(x, y, 1) }
                    }
                    if (dragging) {
                        toImage(p, size)?.let { (x, y) -> Vnc.pointer(x, y, 1) }
                        last = p
                    }
                    pressed[0].consume()
                }
            }
            if (!multi) {
                if (dragging) {
                    toImage(last, size)?.let { (x, y) -> Vnc.pointer(x, y, 0) }
                } else {
                    toImage(start, size)?.let { (x, y) ->
                        val button = if (tEnd - t0 > 450) 4 else 1 // удержание — правая кнопка
                        Vnc.pointer(x, y, 0)
                        Vnc.pointer(x, y, button)
                        Vnc.pointer(x, y, 0)
                    }
                }
            }
        }
    }

    Canvas(modifier.background(Color.Black).clipToBounds().then(gestures)) {
        frame.value // перерисовка на каждый новый кадр
        val i = img ?: return@Canvas
        val sc = scaleFor(size.width, size.height)
        val o = origin(size.width, size.height, sc)
        drawImage(
            image = i,
            srcOffset = IntOffset.Zero,
            srcSize = IntSize(i.width, i.height),
            dstOffset = IntOffset(o.x.roundToInt(), o.y.roundToInt()),
            dstSize = IntSize((i.width * sc).roundToInt(), (i.height * sc).roundToInt()),
            filterQuality = if (sc < 1f) FilterQuality.Medium else FilterQuality.Low,
        )
    }
}

/** Мини-окно VNC поверх любых экранов приложения. Перетаскивается; касание — открыть VNC. */
@Composable
fun VncMiniPlayer(onOpen: (serverId: String) -> Unit) {
    val status by Vnc.status.collectAsStateWithLifecycle()
    val serverId by Vnc.serverId.collectAsStateWithLifecycle()
    val bmp by Vnc.bitmap.collectAsStateWithLifecycle()
    val id = serverId
    if (status !is Vnc.Status.Connected || Vnc.onScreen || id == null) return
    var offset by remember { mutableStateOf(Offset.Zero) }
    val ratio = bmp?.let { it.width.toFloat() / it.height.coerceAtLeast(1) }?.coerceIn(0.5f, 2.5f) ?: (16f / 9f)

    Box(Modifier.fillMaxSize().systemBarsPadding().padding(start = 12.dp, end = 12.dp, bottom = 96.dp), contentAlignment = Alignment.BottomEnd) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            shadowElevation = 10.dp,
            modifier = Modifier
                .offset { IntOffset(offset.x.roundToInt(), offset.y.roundToInt()) }
                .width(210.dp)
                .aspectRatio(ratio)
                .pointerInput(Unit) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        offset += drag
                    }
                },
        ) {
            Box(Modifier.clickable { onOpen(id) }) {
                VncView(Modifier.fillMaxSize(), interactive = false)
                Text(
                    Vnc.serverName,
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .background(Color(0x99000000))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
                IconButton(onClick = { Vnc.disconnect() }, modifier = Modifier.align(Alignment.TopEnd).size(32.dp)) {
                    Icon(Icons.Filled.Close, contentDescription = "Закрыть VNC", tint = Color.White)
                }
            }
        }
    }
}
