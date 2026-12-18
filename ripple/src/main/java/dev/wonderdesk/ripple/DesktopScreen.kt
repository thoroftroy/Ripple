package dev.wonderdesk.ripple

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.wonderdesk.ripple.net.Native
import dev.wonderdesk.shared.*
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withTimeoutOrNull

/** X keysyms the phone sends for keys a soft keyboard lacks. */
private object Sym {
    const val ESC = 0xff1b; const val TAB = 0xff09; const val ENTER = 0xff0d; const val BACKSPACE = 0xff08; const val DELETE = 0xffff
    const val LEFT = 0xff51; const val UP = 0xff52; const val RIGHT = 0xff53; const val DOWN = 0xff54
    const val HOME = 0xff50; const val END = 0xff57; const val PGUP = 0xff55; const val PGDN = 0xff56
    const val CTRL = 0xffe3; const val ALT = 0xffe9; const val SUPER = 0xffeb; const val SHIFT = 0xffe1
    fun f(n: Int) = 0xffbe + n - 1
}

private class Region(val x: Int, val y: Int, val w: Int, val h: Int) {
    fun same(o: Region) = x == o.x && y == o.y && w == o.w && h == o.h
}

/** A part of the computer's screen as a picture. Newer computers send only what changed, drawn into [bmp]. */
private class Layer(val region: Region, val bmp: Bitmap)

/**
 * The computer's screen on the phone. Pictures come over the paired link: the whole monitor at the phone's own size, and when zoomed in
 * the visible part at full sharpness on top of it. Only parts that changed are sent, and the phone confirms each one, so a slow connection
 * shows fewer pictures instead of old ones. Touches and keys go back as mouse and keyboard input, and with the i3 window manager the
 * Windows panel goes to workspaces and focuses, moves and arranges windows. The stream closes while Ripple is in the background.
 */
@Composable
fun DesktopScreen(fp: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val toast = LocalToast.current
    val link = remember(fp) { Ripple.link(fp) }
    val name = link?.computer?.name ?: "Computer"
    val resumed = rememberIsResumed()
    var base by remember { mutableStateOf<Layer?>(null) }
    var detail by remember { mutableStateOf<Layer?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    var region by remember { mutableStateOf(Region(0, 0, 1, 1)) }
    var cursor by remember { mutableStateOf(Offset(-1f, -1f)) }
    var error by remember { mutableStateOf<String?>(null) }
    var step by remember { mutableStateOf("Connecting to $name") }
    var mons by remember { mutableStateOf<List<Pair<String, Region>>>(emptyList()) }
    var all by remember { mutableStateOf(Region(0, 0, 1, 1)) }
    var monitor by remember { mutableIntStateOf(-1) }
    var tiles by remember { mutableStateOf(false) }
    var trackpad by remember { mutableStateOf(Store.desktopTrackpad(context)) }
    var showKeys by remember { mutableStateOf(false) }
    var typing by remember { mutableStateOf(false) }
    var showWindows by remember { mutableStateOf(false) }
    val mods = remember { mutableStateMapOf<Int, Boolean>() }
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var boxSize by remember { mutableStateOf(IntSize(1, 1)) }
    var retry by remember { mutableIntStateOf(0) }
    var rate by remember { mutableStateOf("") }
    val sender = remember { Executors.newSingleThreadExecutor() }
    var stream by remember { mutableLongStateOf(0L) }
    val wm = remember(fp) { WindowControl(link) }

    fun send(o: JSONObject) { val s = stream; if (s != 0L) runCatching { sender.execute { runCatching { Native.writeJson(s, o.toString()) } } } }
    // Only the newest pointer position matters: on a slow connection, moves that haven't left yet are replaced instead of piling up.
    val move = remember { java.util.concurrent.atomic.AtomicReference<Offset?>(null) }
    fun moveTo(p: Offset) {
        val s = stream
        if (move.getAndSet(p) == null && s != 0L) runCatching { sender.execute { move.getAndSet(null)?.let { m -> runCatching { Native.writeJson(s, JSONObject().put("t", "move").put("x", m.x).put("y", m.y).toString()) } } } }
    }
    fun heldMods() = org.json.JSONArray().apply { mods.filterValues { it }.keys.forEach { put(it) } }
    fun key(sym: Int) { send(JSONObject().put("t", "key").put("sym", sym).put("mods", heldMods())); mods.clear() }
    fun click(button: Int, at: Offset) = send(JSONObject().put("t", "click").put("b", button).put("x", at.x).put("y", at.y))

    DisposableEffect(Unit) { onDispose { sender.shutdown() } }

    // Where the picture sits in the box (fit, then zoomed and panned), and the mapping from touches to screen pixels.
    // Read through functions so the touch handler always sees the current zoom, pan and monitor.
    fun fit() = minOf(boxSize.width / region.w.toFloat(), boxSize.height / region.h.toFloat())
    fun drawW() = region.w * fit() * zoom
    fun drawH() = region.h * fit() * zoom
    fun left() = (boxSize.width - drawW()) / 2f + pan.x
    fun top() = (boxSize.height - drawH()) / 2f + pan.y
    fun toScreen(p: Offset) = Offset(region.x + ((p.x - left()) / drawW() * region.w).coerceIn(0f, region.w - 1f), region.y + ((p.y - top()) / drawH() * region.h).coerceIn(0f, region.h - 1f))
    fun clampPan(z: Float, p: Offset): Offset {
        val w = region.w * fit() * z; val h = region.h * fit() * z
        val mx = max(0f, (w - boxSize.width) / 2f); val my = max(0f, (h - boxSize.height) / 2f)
        return Offset(p.x.coerceIn(-mx, mx), p.y.coerceIn(-my, my))
    }
    /** As close as one computer pixel on three phone pixels. */
    fun maxZoom() = max(6f, 3f / fit())
    fun zoomAt(nz: Float, at: Offset) {
        val z = nz.coerceIn(1f, maxZoom()); val focus = at - Offset(boxSize.width / 2f, boxSize.height / 2f)
        pan = clampPan(z, (pan - focus) * (z / zoom) + focus); zoom = z
    }
    /** Fills the view with a part of the screen, such as one window. */
    fun zoomTo(r: Region) {
        val z = (minOf(boxSize.width / r.w.toFloat(), boxSize.height / r.h.toFloat()) / fit()).coerceIn(1f, maxZoom())
        val cx = (r.x + r.w / 2f - region.x - region.w / 2f) * fit() * z; val cy = (r.y + r.h / 2f - region.y - region.h / 2f) * fit() * z
        zoom = z; pan = clampPan(z, Offset(-cx, -cy))
    }
    /** Keeps the pointer in view while it is moved with the trackpad. */
    fun followPointer() {
        if (zoom <= 1.01f) return
        val x = left() + (cursor.x - region.x) / region.w * drawW(); val y = top() + (cursor.y - region.y) / region.h * drawH()
        val m = minOf(boxSize.width, boxSize.height) * .12f
        val dx = if (x < m) m - x else if (x > boxSize.width - m) boxSize.width - m - x else 0f
        val dy = if (y < m) m - y else if (y > boxSize.height - m) boxSize.height - m - y else 0f
        if (dx != 0f || dy != 0f) pan = clampPan(zoom, pan + Offset(dx, dy))
    }
    fun showMonitor(i: Int) {
        monitor = i; region = if (i in mons.indices) mons[i].second else all
        zoom = 1f; pan = Offset.Zero; base = null; detail = null
        send(JSONObject().put("t", "q").put("mon", i))
    }

    // The stream lives only while the screen is visible.
    LaunchedEffect(resumed, retry) {
        if (!resumed) return@LaunchedEffect
        error = null; step = "Connecting to $name"
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            var s = 0L
            try {
                val h = Transfers.handle(context, fp, 20_000)
                step = "Asking $name for its screen"
                val px = context.resources.displayMetrics.widthPixels
                s = Native.open(h, JSONObject().put("op", "screen").put("tiles", true).put("w", px.coerceIn(640, 2560)).put("fps", 24).put("quality", 80)
                    .apply { if (monitor >= 0) put("mon", monitor) }.toString())
                val head = JSONObject(Native.streamReply(s))
                if (head.has("error")) {
                    error = if (head.optString("error").contains("unknown request")) "The Ripple on $name is too old for remote desktop. Update it from this computer's menu, then try again."
                            else head.optString("error")
                    return@withContext
                }
                val list = head.optJSONArray("monitors")
                mons = (0 until (list?.length() ?: 0)).map { i -> list!!.getJSONObject(i).let { (it.optString("name").ifBlank { "Screen ${i + 1}" } + " (${it.optInt("w")}×${it.optInt("h")})") to Region(it.optInt("x"), it.optInt("y"), it.optInt("w"), it.optInt("h")) } }
                all = Region(0, 0, head.optInt("w", 1), head.optInt("h", 1))
                monitor = head.optInt("mon", -1)
                region = mons.getOrNull(monitor)?.second ?: all
                tiles = head.optBoolean("tiles")
                detail = null
                stream = s
                step = "Waiting for the first picture"
                var need = 0; var got = 0; var buf = ByteArray(0); var meta: JSONObject? = null
                var bytes = 0L; var shots = 0; var since = System.currentTimeMillis()
                val paint = android.graphics.Paint()
                while (kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive == true) {
                    val f = Native.read(s) ?: break
                    if (f.isEmpty()) continue
                    if (f[0] == Native.KIND_JSON) {
                        val j = JSONObject(String(f, 1, f.size - 1))
                        when {
                            j.has("f") -> { meta = j.getJSONObject("f"); need = meta.optInt("n"); got = 0; if (buf.size < need) buf = ByteArray(need) }
                            j.has("c") -> j.getJSONArray("c").let { if (!trackpad || move.get() == null) cursor = Offset(it.getInt(0).toFloat(), it.getInt(1).toFloat()) }
                            j.has("error") -> { error = j.optString("error"); break }
                        }
                        continue
                    }
                    val m = meta ?: continue
                    val n = minOf(f.size - 1, need - got)
                    System.arraycopy(f, 1, buf, got, n); got += n
                    if (got < need) continue
                    meta = null; bytes += need; shots++
                    val at = Region(m.optInt("x"), m.optInt("y"), m.optInt("rw", 1), m.optInt("rh", 1))
                    val parts = m.optJSONArray("t")
                    val shown = region; val whole = at.same(shown)
                    if (parts == null) {
                        // An older Ripple on the computer: one whole picture each time.
                        BitmapFactory.decodeByteArray(buf, 0, need)?.let { base = Layer(at, it); region = at }
                    } else {
                        val w = m.optInt("w"); val hh = m.optInt("h")
                        val old = if (whole) base else detail
                        val keep = old != null && old.region.same(at) && old.bmp.width == w && old.bmp.height == hh
                        // Changes to a picture this phone doesn't have (it was let go) can't be shown; the next whole one will be.
                        if (keep || m.optBoolean("all")) {
                            val bmp = if (keep) old!!.bmp else Bitmap.createBitmap(w, hh, Bitmap.Config.ARGB_8888)
                            val canvas = android.graphics.Canvas(bmp); var off = 0
                            for (i in 0 until parts.length()) {
                                val t = parts.getJSONArray(i); val len = t.getInt(4)
                                BitmapFactory.decodeByteArray(buf, off, len)?.let { canvas.drawBitmap(it, t.getInt(0).toFloat(), t.getInt(1).toFloat(), paint); it.recycle() }
                                off += len
                            }
                            if (!keep) { if (whole) { base = Layer(at, bmp); if (zoom <= 1.05f) detail = null } else if (base != null || zoom > 1.05f) detail = Layer(at, bmp) }
                        }
                        send(JSONObject().put("t", "ack").put("id", m.optLong("id")))
                    }
                    if (!trackpad || move.get() == null) cursor = Offset(m.optInt("cx").toFloat(), m.optInt("cy").toFloat())
                    tick++
                    val now = System.currentTimeMillis()
                    if (now - since > 1000) { rate = "${shots * 1000 / (now - since)} pictures/s · ${bytes / (now - since)} kB/s"; since = now; bytes = 0; shots = 0 }
                }
                if (error == null && resumed) error = "The connection to $name dropped."
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                error = friendlyError(e.message, name)
            } finally {
                stream = 0L
                if (s != 0L) { val closing = s; Thread { runCatching { Native.writeJson(closing, "{\"close\":true}"); Native.closeStream(closing) } }.start() }
            }
        }
    }
    // The connection came back by itself: carry on without being asked.
    val state by (link?.state ?: remember { kotlinx.coroutines.flow.MutableStateFlow<LinkState>(LinkState.Idle) }).collectAsState()
    LaunchedEffect(state, error) { if (state is LinkState.Connected && error?.contains("dropped") == true) { kotlinx.coroutines.delay(600); retry++ } }

    // Tell the computer what is being looked at: the whole monitor at the size it is drawn, or the visible part, sharp.
    LaunchedEffect(stream, tiles, boxSize, region, zoom > 1.05f) {
        if (stream == 0L || !tiles || boxSize.width < 2) return@LaunchedEffect
        val px = (region.w * fit()).toInt().coerceIn(320, 3840)
        send(JSONObject().put("t", "q").put("w", px))
        if (zoom <= 1.05f) { send(JSONObject().put("t", "view")); return@LaunchedEffect }
        snapshotFlow { zoom to pan }.collectLatest { (z, _) ->
            kotlinx.coroutines.delay(140)
            val k = fit() * z
            val w = boxSize.width / k; val hh = boxSize.height / k
            val a = toScreen(Offset.Zero)
            // A margin around it, so small moves show sharp picture straight away.
            val mx = w * .12f; val my = hh * .12f
            val vw = (w + 2 * mx).coerceAtMost(region.w.toFloat()); val vh = (hh + 2 * my).coerceAtMost(region.h.toFloat())
            send(JSONObject().put("t", "view").put("x", (a.x - mx).toInt()).put("y", (a.y - my).toInt()).put("w", vw.toInt()).put("h", vh.toInt()).put("px", (vw * minOf(k, 1f)).toInt().coerceAtLeast(320)))
        }
    }
    LaunchedEffect(showWindows, resumed) { while (showWindows && resumed) { wm.look(); kotlinx.coroutines.delay(2000) } }

    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    // What the keyboard has typed so far, after some blanks for Backspace to eat. Each change is compared with the text before it, kept
    // apart from the field: the field catches up a moment later, and quick typing compared with that sent letters twice.
    val blank = remember { " ".repeat(40) }
    var field by remember { mutableStateOf(TextFieldValue(blank, TextRange(40))) }
    val typed = remember { java.util.concurrent.atomic.AtomicReference(blank) }
    LaunchedEffect(field) { if (field.text != blank) { kotlinx.coroutines.delay(2500); typed.set(blank); field = TextFieldValue(blank, TextRange(40)) } }
    // The field has to exist and hold the focus before the keyboard can open, so this runs after it was laid out.
    LaunchedEffect(typing) { if (typing) { kotlinx.coroutines.delay(60); runCatching { focus.requestFocus() }; keyboard?.show() } else keyboard?.hide() }

    val shownBase = base
    WonderApp(appName = "Ripple", about = "Ripple", title = name,
        subtitle = if (error != null) "Not connected" else if (shownBase == null) step else rate.ifEmpty { "Remote desktop" },
        onBack = onBack,
        actions = {
            if (mons.size > 1) ToolbarButton(WonderIcons.SwapHoriz, "Show the other screen", {
                val next = if (monitor + 1 >= mons.size) -1 else monitor + 1
                showMonitor(next); toast(if (next < 0) "All screens" else mons[next].first)
            })
            ToolbarButton(if (trackpad) WonderIcons.Mouse else WonderIcons.TouchApp, if (trackpad) "Trackpad: drag moves the pointer. Tap for touch" else "Touch: tap where you want to click. Tap for trackpad", {
                trackpad = !trackpad; Store.setDesktopTrackpad(context, trackpad)
                toast(if (trackpad) "Trackpad: drag to move the pointer, tap to click, tap then drag to hold the button, two fingers to scroll" else "Touch: tap where you want to click, drag to drag, hold for a right click")
            })
        }) {
        Column(Modifier.fillMaxSize().background(Color.Black)) {
            Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().onSizeChanged { boxSize = it; pan = clampPan(zoom, pan) }
                .pointerInput(trackpad) {
                    var lastTap = 0L; var lastTapAt = Offset.Zero
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val start = down.position
                        var moved = false; var longDone = false; var dragging = false; var multi = false
                        var lastCentroid = start; var lastSpan = 0f; var scrollAcc = Offset.Zero; var pinching = false; var spanStart = 0f
                        var three = false; var swipe = Offset.Zero; var swiped = false; var fingers = 0
                        val t0Wall = System.currentTimeMillis()
                        // Trackpad: a tap and then a drag holds the left button, to move windows and select text.
                        val holdDrag = trackpad && t0Wall - lastTap < 280 && (start - lastTapAt).getDistance() < 48.dp.toPx()
                        while (true) {
                            val waitLong = !moved && !longDone && !multi
                            val ev = if (waitLong) withTimeoutOrNull((550 - (System.currentTimeMillis() - t0Wall)).coerceAtLeast(1)) { awaitPointerEvent() } else awaitPointerEvent()
                            if (ev == null) {
                                longDone = true
                                // Hold: right click (a menu), where the finger is or at the pointer.
                                click(3, if (trackpad) cursor else toScreen(start))
                                (context.getSystemService(android.os.Vibrator::class.java))?.vibrate(android.os.VibrationEffect.createOneShot(18, 120))
                                continue
                            }
                            val pressed = ev.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            if (pressed.size >= 2) {
                                val c = pressed.fold(Offset.Zero) { a, ch -> a + ch.position } / pressed.size.toFloat()
                                val span = hypot(pressed[0].position.x - pressed[1].position.x, pressed[0].position.y - pressed[1].position.y)
                                // A finger more or less moves the middle: start measuring again.
                                if (!multi || fingers != pressed.size) {
                                    multi = true; fingers = pressed.size; lastCentroid = c; lastSpan = span; spanStart = span
                                    if (pressed.size >= 3) three = true
                                    if (dragging) { send(JSONObject().put("t", "up").put("b", 1)); dragging = false }
                                } else {
                                    val d = c - lastCentroid
                                    if (!three && !pinching && spanStart > 0 && abs(span / spanStart - 1f) > 0.1f) pinching = true
                                    if (three) {
                                        // Three fingers sideways: the next or previous workspace. Up and down: scroll.
                                        swipe += d
                                        if (!swiped && abs(swipe.x) > 70.dp.toPx() && abs(swipe.x) > abs(swipe.y) * 1.5f) { swiped = true; wm.neighbour(if (swipe.x < 0) 1 else -1) { toast(it) } }
                                        if (!swiped && abs(swipe.y) > abs(swipe.x)) scrollAcc += Offset(0f, d.y)
                                    } else if (pinching) {
                                        zoomAt(zoom * (if (lastSpan > 0) span / lastSpan else 1f), c); pan = clampPan(zoom, pan + d)
                                    } else if (zoom > 1.01f && !trackpad) pan = clampPan(zoom, pan + d)
                                    else scrollAcc += d // Two fingers scroll the computer, like a laptop trackpad.
                                    val notch = 28.dp.toPx()
                                    while (abs(scrollAcc.y) >= notch) { send(JSONObject().put("t", "click").put("b", if (scrollAcc.y > 0) 4 else 5)); scrollAcc = scrollAcc.copy(y = scrollAcc.y - notch * Math.signum(scrollAcc.y)) }
                                    while (abs(scrollAcc.x) >= notch) { send(JSONObject().put("t", "click").put("b", if (scrollAcc.x > 0) 6 else 7)); scrollAcc = scrollAcc.copy(x = scrollAcc.x - notch * Math.signum(scrollAcc.x)) }
                                    lastCentroid = c; lastSpan = span
                                }
                                ev.changes.forEach { it.consume() }
                                continue
                            }
                            if (multi) continue
                            val ch = pressed[0]
                            val delta = ch.positionChange()
                            if (!moved && (ch.position - start).getDistance() > viewConfiguration.touchSlop) moved = true
                            if (moved && !longDone) {
                                if (trackpad) {
                                    if (holdDrag && !dragging) { send(JSONObject().put("t", "down").put("b", 1).put("x", cursor.x).put("y", cursor.y)); dragging = true }
                                    // Slow moves are fine, quick ones cover ground.
                                    val speed = 1f + (delta.getDistance() / 14.dp.toPx()).coerceAtMost(1.6f)
                                    val k = speed * region.w / drawW().coerceAtLeast(1f)
                                    cursor = Offset((cursor.x + delta.x * k).coerceIn(region.x.toFloat(), region.x + region.w - 1f), (cursor.y + delta.y * k).coerceIn(region.y.toFloat(), region.y + region.h - 1f))
                                    moveTo(cursor); followPointer()
                                } else {
                                    if (!dragging) { val a = toScreen(start); send(JSONObject().put("t", "down").put("b", 1).put("x", a.x).put("y", a.y)); dragging = true }
                                    cursor = toScreen(ch.position); moveTo(cursor)
                                }
                            }
                            ch.consume()
                        }
                        when {
                            dragging -> { send(JSONObject().put("t", "move").put("x", cursor.x).put("y", cursor.y)); send(JSONObject().put("t", "up").put("b", 1)) }
                            !moved && !longDone && !multi -> {
                                val at = if (trackpad) cursor else toScreen(start)
                                if (!trackpad) cursor = at
                                click(1, at); lastTap = System.currentTimeMillis(); lastTapAt = start
                            }
                        }
                    }
                }) {
                if (shownBase != null) {
                    val img = remember(shownBase) { shownBase.bmp.asImageBitmap() }
                    val sharp = detail; val sharpImg = remember(sharp) { sharp?.bmp?.asImageBitmap() }
                    Canvas(Modifier.fillMaxSize()) {
                        tick // drawn again whenever a part changed
                        val left = left(); val top = top(); val k = fit() * zoom
                        fun put(i: androidx.compose.ui.graphics.ImageBitmap, r: Region) = drawImage(i,
                            dstOffset = androidx.compose.ui.unit.IntOffset((left + (r.x - region.x) * k).toInt(), (top + (r.y - region.y) * k).toInt()),
                            dstSize = IntSize((r.w * k).toInt().coerceAtLeast(1), (r.h * k).toInt().coerceAtLeast(1)), filterQuality = androidx.compose.ui.graphics.FilterQuality.Medium)
                        put(img, shownBase.region)
                        if (zoom > 1.05f && sharp != null && sharpImg != null) put(sharpImg, sharp.region)
                        // The computer's pointer, drawn here because screen captures leave it out.
                        if (cursor.x >= region.x && cursor.y >= region.y && cursor.x < region.x + region.w && cursor.y < region.y + region.h) {
                            val px = left + (cursor.x - region.x) * k; val py = top + (cursor.y - region.y) * k
                            val s = 22.dp.toPx()
                            val arrow = Path().apply { moveTo(px, py); lineTo(px, py + s); lineTo(px + s * .28f, py + s * .74f); lineTo(px + s * .5f, py + s * 1.1f); lineTo(px + s * .64f, py + s * 1.03f); lineTo(px + s * .44f, py + s * .68f); lineTo(px + s * .78f, py + s * .68f); close() }
                            drawPath(arrow, Color.White); drawPath(arrow, Color.Black, style = Stroke(1.5.dp.toPx()))
                        }
                    }
                    if (error != null) Row(Modifier.align(Alignment.TopCenter).padding(8.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xE0202326)).padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(error!!, Modifier.weight(1f, fill = false), color = Color.White, fontSize = 13.sp); Spacer(Modifier.width(8.dp)); WButton("Reconnect", { retry++ })
                    }
                } else Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (error == null) LoadingStatus(step)
                    else {
                        Text(error!!, color = Color.White, fontSize = 15.sp)
                        Spacer(Modifier.height(12.dp))
                        WButton("Try again", { retry++ }, icon = WonderIcons.Refresh, kind = ButtonKind.Primary)
                    }
                }
                // Hidden field that takes the phone keyboard's typing and sends it as keys.
                BasicTextField(field, { v ->
                    val old = typed.getAndSet(v.text); val same = old.commonPrefixWith(v.text).length
                    repeat(old.length - same) { key(Sym.BACKSPACE) }
                    val added = v.text.substring(same)
                    if (added.length == 1 && mods.any { it.value }) key(added[0].code.let { if (it in 32..126) it else 0x01000000 or it })
                    else if (added.isNotEmpty()) send(JSONObject().put("t", "text").put("s", added))
                    field = v
                }, Modifier.size(1.dp).focusRequester(focus), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrect = false))
            }
            if (showWindows) WindowPanel(wm, onZoom = { x, y, w, h ->
                // The window may be on another monitor than the one shown.
                val i = mons.indexOfFirst { (_, m) -> x + w / 2 in m.x until m.x + m.w && y + h / 2 in m.y until m.y + m.h }
                if (monitor >= 0 && i >= 0 && i != monitor) showMonitor(i)
                zoomTo(Region(x, y, w, h))
            }, toast = toast)
            if (showKeys || typing) DesktopKeys(mods, onKey = { key(it) })
            val p = wonderPalette()
            Row(Modifier.fillMaxWidth().background(Brush.verticalGradient(p.toolbar)).scrollRow().padding(horizontal = 6.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Chip("Keyboard", typing, { typing = !typing })
                Chip("Windows", showWindows, { showWindows = !showWindows })
                val middle = Offset(boxSize.width / 2f, boxSize.height / 2f)
                ToolbarButton(WonderIcons.ZoomOut, "Zoom out", { zoomAt(zoom / 1.5f, middle) }, enabled = zoom > 1.01f)
                Text("${(zoom * 100).toInt()}%", color = p.text, fontSize = 12.sp, modifier = Modifier.clickable { zoom = 1f; pan = Offset.Zero })
                ToolbarButton(WonderIcons.ZoomIn, "Zoom in", {
                    // Towards the pointer when it is on this screen.
                    val at = Offset(left() + (cursor.x - region.x) / region.w * drawW(), top() + (cursor.y - region.y) / region.h * drawH())
                    zoomAt(zoom * 1.5f, if (at.x in 0f..boxSize.width.toFloat() && at.y in 0f..boxSize.height.toFloat()) at else middle)
                }, enabled = zoom < maxZoom() - .01f)
                Chip("Keys", showKeys, { showKeys = !showKeys })
            }
        }
    }
}

@Composable
private fun DesktopKeys(mods: MutableMap<Int, Boolean>, onKey: (Int) -> Unit) {
    val p = wonderPalette()
    val shape = RoundedCornerShape(7.dp)
    @Composable fun K(label: String, sym: Int, sticky: Boolean = false) {
        val on = sticky && mods[sym] == true
        val bg = if (on) Brush.verticalGradient(listOf(p.accent.lighten(.3f), p.accent)) else if (p.dark) Brush.verticalGradient(listOf(Color(0xFF4A5059), Color(0xFF33373E)))
                 else Brush.verticalGradient(listOf(Color.White, Color(0xFFE4E6EA), Color(0xFFD4D7DC)))
        Box(Modifier.padding(horizontal = 2.dp, vertical = 3.dp).height(36.dp).widthIn(min = 40.dp).clip(shape).background(bg).border(1.dp, p.fieldBorder, shape)
            .clickable { if (sticky) mods[sym] = !(mods[sym] ?: false) else onKey(sym) }.padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
            Text(label, color = if (on) Color.White else p.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
    Row(Modifier.fillMaxWidth().background(Brush.verticalGradient(p.toolbar)).scrollRow().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        K("Esc", Sym.ESC); K("Tab", Sym.TAB)
        K("Ctrl", Sym.CTRL, sticky = true); K("Alt", Sym.ALT, sticky = true); K("Super", Sym.SUPER, sticky = true); K("Shift", Sym.SHIFT, sticky = true)
        K("←", Sym.LEFT); K("↑", Sym.UP); K("↓", Sym.DOWN); K("→", Sym.RIGHT)
        K("⌫", Sym.BACKSPACE); K("Del", Sym.DELETE); K("⏎", Sym.ENTER)
        K("Home", Sym.HOME); K("End", Sym.END); K("PgUp", Sym.PGUP); K("PgDn", Sym.PGDN)
        (1..12).forEach { K("F$it", Sym.f(it)) }
    }
}
