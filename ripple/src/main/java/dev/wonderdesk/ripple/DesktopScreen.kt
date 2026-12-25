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
import androidx.compose.ui.graphics.drawscope.rotate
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
import kotlinx.coroutines.launch
import androidx.compose.foundation.combinedClickable
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.withTimeoutOrNull

/** X keysyms the phone sends for keys a soft keyboard lacks. */
private object Sym {
    const val ESC = 0xff1b; const val TAB = 0xff09; const val ENTER = 0xff0d; const val BACKSPACE = 0xff08; const val DELETE = 0xffff
    const val LEFT = 0xff51; const val UP = 0xff52; const val RIGHT = 0xff53; const val DOWN = 0xff54
    const val INSERT = 0xff63; const val HOME = 0xff50; const val END = 0xff57; const val PGUP = 0xff55; const val PGDN = 0xff56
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
    var mode by remember { mutableStateOf(Store.desktopMode(context)) }
    /** The pointer is steered (by sliding, or with the stick) instead of jumping to where you touch. */
    val trackpad = mode != "touch"
    var speedSet by remember { mutableFloatStateOf(Store.desktopSpeed(context)) }
    var pickMode by remember { mutableStateOf(false) }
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
    var full by rememberSaveable { mutableStateOf(false) }
    var help by remember { mutableStateOf(!Store.desktopHelpSeen(context)) }
    /** The left button is held down by the Hold switch, so drags carry something along. */
    var held by remember { mutableStateOf(false) }
    /** Modifier keys that stay down until tapped again (held down longer), instead of for the next key only. */
    val locked = remember { mutableStateMapOf<Int, Boolean>() }
    val glide = rememberCoroutineScope()
    var gliding by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    fun buzz() { runCatching { context.getSystemService(android.os.Vibrator::class.java)?.vibrate(android.os.VibrationEffect.createOneShot(18, 120)) } }

    fun send(o: JSONObject) { val s = stream; if (s != 0L) runCatching { sender.execute { runCatching { Native.writeJson(s, o.toString()) } } } }
    // Only the newest pointer position matters: on a slow connection, moves that haven't left yet are replaced instead of piling up.
    val move = remember { java.util.concurrent.atomic.AtomicReference<Pair<Offset, Int>?>(null) }
    val sync = remember { PointerSync() }
    fun moveTo(p: Offset) {
        val s = stream; val n = sync.moved()
        if (move.getAndSet(p to n) == null && s != 0L) runCatching { sender.execute { move.getAndSet(null)?.let { (m, i) -> runCatching { Native.writeJson(s, JSONObject().put("t", "move").put("x", m.x).put("y", m.y).put("s", i).toString()) } } } }
    }
    /** What the computer says about its pointer. Always on the main thread, where the pointer is moved too. */
    val main = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    fun heard(x: Int, y: Int, done: Int?) { main.post { sync.heard(x.toFloat(), y.toFloat(), done, cursor.x, cursor.y)?.let { cursor = Offset(it.first, it.second) } } }
    LaunchedEffect(stream) { while (stream != 0L) { kotlinx.coroutines.delay(300); sync.settled(cursor.x, cursor.y)?.let { cursor = Offset(it.first, it.second) } } }
    fun heldMods() = org.json.JSONArray().apply { mods.filterValues { it }.keys.forEach { put(it) } }
    fun key(sym: Int) { send(JSONObject().put("t", "key").put("sym", sym).put("mods", heldMods())); mods.keys.toList().forEach { if (locked[it] != true) mods.remove(it) } }
    fun combo(sym: Int, vararg with: Int) = send(JSONObject().put("t", "key").put("sym", sym).put("mods", org.json.JSONArray(with.toList())))
    fun button(b: Int, down: Boolean) = send(JSONObject().put("t", if (down) "down" else "up").put("b", b).put("x", cursor.x).put("y", cursor.y).put("s", sync.seq))
    /** Turns finger movement into notches of the mouse wheel; what is left over counts for the next move. */
    val wheel = remember { FloatArray(2) }
    fun scroll(dx: Float, dy: Float, notch: Float) {
        wheel[0] += dx; wheel[1] += dy
        while (abs(wheel[1]) >= notch) { send(JSONObject().put("t", "click").put("b", if (wheel[1] > 0) 4 else 5)); wheel[1] -= notch * Math.signum(wheel[1]) }
        while (abs(wheel[0]) >= notch) { send(JSONObject().put("t", "click").put("b", if (wheel[0] > 0) 6 else 7)); wheel[0] -= notch * Math.signum(wheel[0]) }
    }
    /** Scrolling goes on for a moment after a flick, slowing down, like everywhere else on a phone. [speed] in pixels per second. */
    fun flick(speed: Float, notch: Float) {
        gliding?.cancel()
        if (abs(speed) < 500f) return
        gliding = glide.launch {
            var v = speed.coerceIn(-9000f, 9000f)
            while (abs(v) > 120f) { kotlinx.coroutines.delay(16); scroll(0f, v * .016f, notch); v *= .945f }
        }
    }
    fun click(button: Int, at: Offset) = send(JSONObject().put("t", "click").put("b", button).put("x", at.x).put("y", at.y).put("s", if (at == cursor) sync.moved() else sync.seq))

    DisposableEffect(Unit) { onDispose { gliding?.cancel(); if (held) button(1, false); sender.shutdown() } }
    LaunchedEffect(stream) { if (stream == 0L) held = false }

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
    /** Moves the pointer by a distance on the phone's screen. */
    fun steer(dx: Float, dy: Float, gain: Float) {
        val k = gain * speedSet * region.w / drawW().coerceAtLeast(1f)
        val from = if (cursor.x < 0) Offset(region.x + region.w / 2f, region.y + region.h / 2f) else cursor
        cursor = Offset((from.x + dx * k).coerceIn(region.x.toFloat(), region.x + region.w - 1f), (from.y + dy * k).coerceIn(region.y.toFloat(), region.y + region.h - 1f))
        moveTo(cursor); followPointer()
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
                main.post { sync.reset() }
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
                            j.has("c") -> j.getJSONArray("c").let { heard(it.getInt(0), it.getInt(1), if (it.length() > 2) it.getInt(2) else null) }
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
                    heard(m.optInt("cx"), m.optInt("cy"), if (m.has("cs")) m.optInt("cs") else null)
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
    // The bars at the top and bottom of the phone go away with the toolbar, so the computer gets the whole screen.
    val window = (androidx.compose.ui.platform.LocalView.current.context as? android.app.Activity)?.window
    DisposableEffect(full) {
        val bars = window?.insetsController
        if (full) { bars?.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE; bars?.hide(android.view.WindowInsets.Type.systemBars()) }
        onDispose { if (full) bars?.show(android.view.WindowInsets.Type.systemBars()) }
    }
    if (full) androidx.activity.compose.BackHandler { full = false }
    val body by rememberUpdatedState<@Composable () -> Unit> {
        Column(Modifier.fillMaxSize().background(Color.Black)) {
            Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().onSizeChanged { boxSize = it; pan = clampPan(zoom, pan) }
                .pointerInput(trackpad, mons, monitor) {
                    var lastTap = 0L; var lastTapAt = Offset.Zero
                    val notch = 24.dp.toPx(); val gain = PointerGain()
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        gliding?.cancel()
                        val speed = androidx.compose.ui.input.pointer.util.VelocityTracker(); var most = 1; var travelled = 0f
                        val start = down.position; gain.start()
                        var moved = false; var longDone = false; var dragging = false; var multi = false
                        var lastCentroid = start; var lastSpan = 0f; var scrolled = false; var pinching = false; var spanStart = 0f
                        var three = false; var swipe = Offset.Zero; var swiped = false; var fingers = 0
                        val t0Wall = System.currentTimeMillis()
                        // Trackpad: a tap and then a drag holds the left button, to move windows and select text.
                        val holdDrag = trackpad && t0Wall - lastTap < 280 && (start - lastTapAt).getDistance() < 48.dp.toPx()
                        while (true) {
                            val waitLong = !moved && !longDone && !multi
                            val ev = if (waitLong) withTimeoutOrNull((550 - (System.currentTimeMillis() - t0Wall)).coerceAtLeast(1)) { awaitPointerEvent() } else awaitPointerEvent()
                            if (ev == null) {
                                buzz()
                                // A right click, where the pointer is or where the finger is. On the trackpad only once the finger lifts without having
                                // moved: resting it before moving on used to pick up whatever was under the pointer and drag it along.
                                longDone = true
                                if (!trackpad) { cursor = toScreen(start); click(3, cursor) }
                                continue
                            }
                            val pressed = ev.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            if (pressed.size >= 2) {
                                most = maxOf(most, pressed.size)
                                val c = pressed.fold(Offset.Zero) { a, ch -> a + ch.position } / pressed.size.toFloat()
                                val span = hypot(pressed[0].position.x - pressed[1].position.x, pressed[0].position.y - pressed[1].position.y)
                                // A finger more or less moves the middle: start measuring again.
                                if (!multi || fingers != pressed.size) {
                                    multi = true; fingers = pressed.size; lastCentroid = c; lastSpan = span; spanStart = span
                                    if (pressed.size >= 3) three = true
                                    if (dragging) { send(JSONObject().put("t", "up").put("b", 1)); dragging = false }
                                } else {
                                    val d = c - lastCentroid; travelled += d.getDistance() + abs(span - lastSpan)
                                    speed.addPosition(ev.changes[0].uptimeMillis, c)
                                    if (!three && !pinching && spanStart > 0 && abs(span / spanStart - 1f) > 0.1f) pinching = true
                                    if (three) {
                                        // Three fingers sideways: the next or previous workspace. Up and down: scroll.
                                        swipe += d
                                        if (!swiped && abs(swipe.x) > 70.dp.toPx() && abs(swipe.x) > abs(swipe.y) * 1.5f) { swiped = true; wm.neighbour(if (swipe.x < 0) 1 else -1) { toast(it) } }
                                        if (!swiped && abs(swipe.y) > abs(swipe.x)) scroll(0f, d.y, notch)
                                    } else if (pinching) {
                                        zoomAt(zoom * (if (lastSpan > 0) span / lastSpan else 1f), c); pan = clampPan(zoom, pan + d)
                                    } else if (zoom > 1.01f && !trackpad) pan = clampPan(zoom, pan + d)
                                    // Two fingers scroll the computer, like a laptop trackpad. A tap's jitter doesn't.
                                    else if (travelled > viewConfiguration.touchSlop) { scrolled = true; if (abs(d.x) > abs(d.y) * 1.5f) scroll(d.x, 0f, notch) else scroll(0f, d.y, notch) }
                                    lastCentroid = c; lastSpan = span
                                }
                                ev.changes.forEach { it.consume() }
                                continue
                            }
                            if (multi) continue
                            val ch = pressed[0]
                            val delta = ch.positionChange()
                            if (!moved && (ch.position - start).getDistance() > viewConfiguration.touchSlop) moved = true
                            if (moved && trackpad) {
                                if (holdDrag && !dragging && !held) { button(1, true); dragging = true }
                                steer(delta.x, delta.y, gain.of(delta.getDistance() / density, ch.uptimeMillis - ch.previousUptimeMillis))
                            } else if (moved && !longDone) {
                                run {
                                    if (!dragging) { val a = toScreen(start); send(JSONObject().put("t", "down").put("b", 1).put("x", a.x).put("y", a.y)); dragging = true }
                                    cursor = toScreen(ch.position); moveTo(cursor)
                                }
                            }
                            ch.consume()
                        }
                        when {
                            // Two fingers tapped: right click. Three: middle click, which pastes the selection or opens a link in a tab.
                            multi && !scrolled && !pinching && !swiped && travelled < viewConfiguration.touchSlop && System.currentTimeMillis() - t0Wall < 350 -> {
                                if (!trackpad) cursor = toScreen(start)
                                click(if (most >= 3) 2 else 3, cursor); buzz()
                            }
                            scrolled -> flick(speed.calculateVelocity().y, notch)
                            dragging -> { send(JSONObject().put("t", "move").put("x", cursor.x).put("y", cursor.y).put("s", sync.seq)); send(JSONObject().put("t", "up").put("b", 1)) }
                            trackpad && longDone && !moved && !multi -> click(3, cursor)
                            !moved && !longDone && !multi -> {
                                val at = if (trackpad) cursor else toScreen(start)
                                if (!trackpad) cursor = at
                                if (held) { held = false; button(1, false) } else click(1, at)
                                lastTap = System.currentTimeMillis(); lastTapAt = start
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
            if (showKeys || typing) DesktopKeys(mods, locked, onKey = { key(it) }, onCombo = { sym, with -> combo(sym, *with) }, onPaste = {
                val text = context.getSystemService(android.content.ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                if (text.isNullOrEmpty()) toast("Nothing is copied on this phone") else send(JSONObject().put("t", "text").put("s", text))
            })
            if (mode == "stick" && shownBase != null) StickPad(held, onMove = { dx, dy -> gliding?.cancel(); steer(dx, dy, 1f) }, onScroll = { scroll(0f, it, 60f) },
                onHold = { held = !held; button(1, held); buzz() }, onButton = { b, down -> if (b == 1 && held) { held = false; if (!down) button(1, false) } else button(b, down) })
            if (mode == "trackpad" && shownBase != null) MouseButtons(held, onHold = { held = !held; button(1, held); buzz() }, onButton = { b, down -> if (b == 1 && held) { held = false; if (!down) button(1, false) } else button(b, down) },
                onScroll = { gliding?.cancel(); scroll(0f, it, 40f) }, onFlick = { flick(it, 40f) })
            val p = wonderPalette()
            Row(Modifier.fillMaxWidth().background(Brush.verticalGradient(p.toolbar)).padding(horizontal = 2.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                @Composable fun tool(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, on: Boolean, click: () -> Unit) = Column(
                    Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (on) p.accent.copy(alpha = .22f) else Color.Transparent).clickable(onClick = click).padding(vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    androidx.compose.material3.Icon(icon, null, Modifier.size(22.dp), tint = if (on) p.accent else p.text)
                    Text(label, color = if (on) p.accent else p.text, fontSize = 10.5.sp, letterSpacing = 0.sp, softWrap = false, maxLines = 1)
                }
                tool(when (mode) { "touch" -> WonderIcons.TouchApp; "stick" -> JoystickIcon; else -> WonderIcons.Mouse }, when (mode) { "touch" -> "Touch"; "stick" -> "Joystick"; else -> "Trackpad" }, pickMode) { pickMode = true }
                tool(WonderIcons.TextSnippet, "Keyboard", typing) { typing = !typing }
                tool(WonderIcons.Code, "Keys", showKeys) { showKeys = !showKeys }
                tool(WonderIcons.Layers, "Windows", showWindows) { showWindows = !showWindows }
                tool(if (zoom > 1.01f) WonderIcons.ZoomOut else WonderIcons.ZoomIn, if (zoom > 1.01f) "${(zoom * 100).toInt()}%" else "Zoom", zoom > 1.01f) {
                    if (zoom > 1.01f) { zoom = 1f; pan = Offset.Zero } else {
                        // To a size where text can be read, around the pointer when it is on this screen.
                        val at = Offset(left() + (cursor.x - region.x) / region.w * drawW(), top() + (cursor.y - region.y) / region.h * drawH())
                        zoomAt(max(2f, .9f / fit()), if (at.x in 0f..boxSize.width.toFloat() && at.y in 0f..boxSize.height.toFloat()) at else Offset(boxSize.width / 2f, boxSize.height / 2f)); followPointer()
                    }
                }
                tool(if (full) WonderIcons.Close else WonderIcons.Fullscreen, if (full) "Exit full" else "Full", full) { full = !full }
            }
        }
    }
    val stay = remember { movableContentOf { body() } }
    if (full) Box(Modifier.fillMaxSize().background(Color.Black)) { stay() }
    else WonderApp(appName = "Ripple", about = "Ripple", title = name,
        subtitle = if (error != null) "Not connected" else if (shownBase == null) step else rate.ifEmpty { "Remote desktop" },
        onBack = onBack,
        actions = {
            if (mons.size > 1) ToolbarButton(WonderIcons.SwapHoriz, "Show the other screen", {
                val next = if (monitor + 1 >= mons.size) -1 else monitor + 1
                showMonitor(next); toast(if (next < 0) "All screens" else mons[next].first)
            })
            ToolbarButton(WonderIcons.HelpOutline, "How to use it", { help = true })
        }) { stay() }
    if (pickMode) PointerDialog(mode, speedSet, onMode = { m ->
        if (held) { held = false; button(1, false) }
        mode = m; Store.setDesktopMode(context, m)
    }, onSpeed = { speedSet = it; Store.setDesktopSpeed(context, it) }) { pickMode = false }
    if (help) DesktopHelp(mode) { help = false; Store.setDesktopHelpSeen(context) }
}

/** What each gesture does, in the way of working that is on. */
@Composable
private fun DesktopHelp(mode: String, onDismiss: () -> Unit) {
    val p = wonderPalette(); val trackpad = mode != "touch"
    val slide = listOf("Slide" to "Moves the pointer", "Tap" to "Click", "Hold, then let go" to "Right click", "Two fingers, slide" to "Scroll", "Tap, then slide" to "Drag something", "Pinch" to "Zoom in and out", "Three fingers sideways" to "Next workspace")
    val rows = when (mode) {
        "stick" -> listOf("Joystick" to "Moves the pointer, faster the further you push", "Left, Right" to "Mouse buttons. Keep Left down and push the stick to drag", "Hold" to "Keeps the left button down until you tap it again", "Scroll" to "Push up or down and keep it there") + slide.drop(1).map { it }.take(3)
        "trackpad" -> slide + listOf("Left and Right below" to "Mouse buttons you can hold down", "Hold" to "Keeps the left button down until you tap it again")
        else -> listOf("Tap" to "Click there", "Hold" to "Right click", "Slide" to "Drag", "Two fingers, slide" to "Scroll, or move around when zoomed in", "Pinch" to "Zoom in and out", "Three fingers sideways" to "Next workspace")
    }
    WonderDialog(onDismissRequest = onDismiss, title = { Text(when (mode) { "stick" -> "Steer with the joystick"; "trackpad" -> "The screen is a trackpad"; else -> "Touch the computer's screen" }) }, confirmButton = { WButton("Got it", onDismiss, kind = ButtonKind.Primary) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            rows.forEach { (a, b) -> Row { Text(a, Modifier.weight(1f).padding(end = 10.dp), color = p.text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp); Text(b, Modifier.weight(1.2f), color = p.secondaryText, fontSize = 14.sp) } }
            Text(if (trackpad) "The first button at the bottom changes how you point: joystick, trackpad or touch, and how fast." else "Hard to hit small things? The first button at the bottom switches to a trackpad or a joystick.", color = p.secondaryText, fontSize = 13.sp)
        }
    })
}

/** How to point: three ways, and how fast. */
@Composable
private fun PointerDialog(mode: String, speed: Float, onMode: (String) -> Unit, onSpeed: (Float) -> Unit, onDismiss: () -> Unit) {
    val p = wonderPalette()
    WonderDialog(onDismissRequest = onDismiss, title = { Text("How to point") }, confirmButton = { WButton("Done", onDismiss, kind = ButtonKind.Primary) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((id, icon, words) in listOf(Triple("trackpad", WonderIcons.Mouse, "Trackpad" to "Slide anywhere on the picture"), Triple("stick", JoystickIcon, "Joystick" to "A stick for your left thumb, buttons for the right"), Triple("touch", WonderIcons.TouchApp, "Touch" to "Tap right on what you want to click"))) {
                val on = mode == id; val shape = RoundedCornerShape(12.dp)
                Row(Modifier.fillMaxWidth().clip(shape).background(if (on) p.accent.copy(alpha = .16f) else p.field).border(if (on) 2.dp else 1.dp, if (on) p.accent else p.fieldBorder, shape).clickable { onMode(id) }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.Icon(icon, null, Modifier.size(26.dp), tint = if (on) p.accent else p.secondaryText); Spacer(Modifier.width(12.dp))
                    Column { Text(words.first, color = p.text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp); Text(words.second, color = p.secondaryText, fontSize = 13.sp) }
                }
            }
            if (mode != "touch") Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Speed", color = p.text, fontSize = 14.sp); Spacer(Modifier.width(12.dp))
                androidx.compose.material3.Slider(speed, onSpeed, Modifier.weight(1f), valueRange = .4f..2.2f)
                Text("${(speed * 100).toInt()}%", Modifier.width(48.dp), color = p.secondaryText, fontSize = 13.sp, textAlign = androidx.compose.ui.text.style.TextAlign.End)
            }
        }
    })
}

/** A joystick for the left thumb, a scroll stick and mouse buttons for the right one. Each keeps to its own finger, so they work together. */
@Composable
private fun StickPad(held: Boolean, onMove: (Float, Float) -> Unit, onScroll: (Float) -> Unit, onHold: () -> Unit, onButton: (Int, Boolean) -> Unit) {
    val p = wonderPalette(); val view = androidx.compose.ui.platform.LocalView.current
    val press by rememberUpdatedState(onButton)
    @Composable fun Knob(wide: androidx.compose.ui.unit.Dp, onlyUp: Boolean, label: String, go: (Float, Float) -> Unit) {
        val run by rememberUpdatedState(go)
        var at by remember { mutableStateOf(Offset.Zero) }   // -1 to 1
        val density = androidx.compose.ui.platform.LocalDensity.current.density
        val pushed = at != Offset.Zero
        LaunchedEffect(pushed) {
            var last = 0L
            while (pushed) androidx.compose.runtime.withFrameNanos { t ->
                val dt = if (last == 0L) 0f else ((t - last) / 1e9f).coerceAtMost(.05f); last = t
                val (vx, vy) = stickSpeed(at.x, at.y); if (dt > 0 && (vx != 0f || vy != 0f)) run(vx * density * dt, vy * density * dt)
            }
        }
        val shape = RoundedCornerShape(50)
        Box(Modifier.width(wide).height(132.dp).clip(shape).background(Brush.verticalGradient(listOf(p.field.darken(.10f), p.field))).border(1.5.dp, if (pushed) p.accent else p.fieldBorder, shape)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val d = awaitFirstDown(); d.consume(); view.tick()
                    // The middle is where the thumb lands, within reason, so it needn't be aimed.
                    val c = Offset(size.width / 2f, size.height / 2f); val reach = size.height * .34f
                    val mid = (d.position - c).let { o -> if (o.getDistance() < reach * .55f) d.position else c }
                    fun put(q: Offset) { var o = (q - mid) / reach; if (onlyUp) o = Offset(0f, o.y); val l = o.getDistance(); at = if (l > 1f) o / l else if (l < .001f) Offset(.001f, 0f) else o }
                    put(d.position)
                    try { while (true) { val e = awaitPointerEvent().changes.firstOrNull { it.id == d.id } ?: break; e.consume(); if (!e.pressed) break; put(e.position) } } finally { at = Offset.Zero }
                }
            }, contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val c = Offset(size.width / 2f, size.height / 2f); val reach = size.height * .34f; val tint = p.secondaryText.copy(alpha = .55f); val a = 5.dp.toPx(); val far = size.height * .43f
                for (k in if (onlyUp) listOf(0, 2) else listOf(0, 1, 2, 3)) rotate(k * 90f, c) {
                    drawPath(Path().apply { moveTo(c.x - a, c.y - far + a); lineTo(c.x, c.y - far); lineTo(c.x + a, c.y - far + a) }, tint, style = Stroke(2.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round))
                }
                val k = Offset(c.x + at.x * reach, c.y + at.y * reach); val r = if (onlyUp) size.width * .36f else size.height * .23f
                drawCircle(Color.Black.copy(alpha = .22f), r * 1.06f, Offset(k.x, k.y + 2.5.dp.toPx()))
                drawCircle(Brush.verticalGradient(listOf(p.accent.lighten(.35f), p.accent, p.accent.darken(.18f)), k.y - r, k.y + r), r, k)
                drawCircle(Color.White.copy(alpha = .35f), r * .93f, k, style = Stroke(1.dp.toPx()))
            }
            if (label.isNotEmpty() && !pushed) androidx.compose.material3.Icon(WonderIcons.SwapVert, label, Modifier.size(20.dp), tint = Color.White)
        }
    }
    @Composable fun Pad(label: String, b: Int, modifier: Modifier) {
        var down by remember { mutableStateOf(false) }; val on = down || (b == 1 && held); val shape = RoundedCornerShape(12.dp)
        Box(modifier.clip(shape).background(if (on) p.accent.copy(alpha = .38f) else p.field).border(1.dp, if (on) p.accent else p.fieldBorder, shape).pointerInput(b) {
            awaitEachGesture {
                val d = awaitFirstDown(); d.consume(); down = true; view.tick(); press(b, true)
                try { while (true) { val e = awaitPointerEvent().changes.firstOrNull { it.id == d.id } ?: break; e.consume(); if (!e.pressed) break } } finally { down = false; press(b, false) }
            }
        }, contentAlignment = Alignment.Center) { Text(label, color = p.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
    }
    Row(Modifier.fillMaxWidth().background(Brush.verticalGradient(p.toolbar)).padding(horizontal = 10.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Knob(132.dp, false, "") { x, y -> onMove(x, y) }
        Column(Modifier.weight(1f).height(132.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Pad("Left", 1, Modifier.fillMaxWidth().weight(1.35f))
            Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val shape = RoundedCornerShape(12.dp)
                Box(Modifier.weight(1f).fillMaxHeight().clip(shape).background(if (held) p.accent.copy(alpha = .38f) else p.field).border(1.dp, if (held) p.accent else p.fieldBorder, shape).clickable(onClick = onHold), contentAlignment = Alignment.Center) { Text(if (held) "Let go" else "Hold", color = p.text, fontSize = 14.sp) }
                Pad("Right", 3, Modifier.weight(1f).fillMaxHeight())
            }
        }
        // Pushing the stick up scrolls up, and it keeps scrolling while it is held.
        Knob(52.dp, true, "Scroll") { _, y -> onScroll(-y * .8f) }
    }
}

/** The buttons under a trackpad: left, a strip to scroll on, and right. They are down for as long as a finger is on them. */
@Composable
private fun MouseButtons(held: Boolean, onHold: () -> Unit, onButton: (Int, Boolean) -> Unit, onScroll: (Float) -> Unit, onFlick: (Float) -> Unit) {
    val p = wonderPalette()
    val press by rememberUpdatedState(onButton); val roll by rememberUpdatedState(onScroll); val fling by rememberUpdatedState(onFlick)
    @Composable fun RowScope.pad(label: String, b: Int) {
        var down by remember { mutableStateOf(false) }
        val on = down || (b == 1 && held)
        Box(Modifier.weight(1f).height(46.dp).clip(RoundedCornerShape(10.dp)).background(if (on) p.accent.copy(alpha = .35f) else p.field).border(1.dp, if (on) p.accent else p.fieldBorder, RoundedCornerShape(10.dp))
            .pointerInput(b) {
                awaitEachGesture {
                    awaitFirstDown().consume(); down = true; press(b, true)
                    try { do { val e = awaitPointerEvent(); e.changes.forEach { it.consume() } } while (e.changes.any { it.pressed }) } finally { down = false; press(b, false) }
                }
            }, contentAlignment = Alignment.Center) { Text(label, color = p.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
    }
    Row(Modifier.fillMaxWidth().background(Brush.verticalGradient(p.toolbar)).padding(horizontal = 6.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        pad("Left", 1)
        Box(Modifier.width(58.dp).height(46.dp).clip(RoundedCornerShape(10.dp)).background(if (held) p.accent.copy(alpha = .35f) else p.field).border(1.dp, if (held) p.accent else p.fieldBorder, RoundedCornerShape(10.dp)).clickable(onClick = onHold), contentAlignment = Alignment.Center) {
            Text(if (held) "Let go" else "Hold", color = p.text, fontSize = 13.sp)
        }
        Box(Modifier.weight(.8f).height(46.dp).clip(RoundedCornerShape(10.dp)).background(p.field).border(1.dp, p.fieldBorder, RoundedCornerShape(10.dp)).pointerInput(Unit) {
            awaitEachGesture {
                val d = awaitFirstDown(); d.consume()
                val v = androidx.compose.ui.input.pointer.util.VelocityTracker()
                while (true) {
                    val c = awaitPointerEvent().changes.firstOrNull { it.id == d.id } ?: break
                    v.addPosition(c.uptimeMillis, c.position); roll(c.positionChange().y * 1.6f); c.consume()
                    if (!c.pressed) break
                }
                fling(v.calculateVelocity().y * 1.6f)
            }
        }, contentAlignment = Alignment.Center) { Row(verticalAlignment = Alignment.CenterVertically) { androidx.compose.material3.Icon(WonderIcons.SwapVert, null, Modifier.size(18.dp), tint = p.secondaryText); Text("Scroll", color = p.secondaryText, fontSize = 13.sp) } }
        pad("Right", 3)
    }
}

@Composable
private fun DesktopKeys(mods: MutableMap<Int, Boolean>, locked: MutableMap<Int, Boolean>, onKey: (Int) -> Unit, onCombo: (Int, IntArray) -> Unit, onPaste: () -> Unit) {
    val p = wonderPalette()
    val view = androidx.compose.ui.platform.LocalView.current
    val shape = RoundedCornerShape(8.dp)
    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Composable fun cap(label: String, on: Boolean = false, stuck: Boolean = false, hold: (() -> Unit)? = null, click: () -> Unit) {
        val bg = if (on) Brush.verticalGradient(listOf(p.accent.lighten(.3f), p.accent)) else if (p.dark) Brush.verticalGradient(listOf(Color(0xFF4A5059), Color(0xFF33373E)))
                 else Brush.verticalGradient(listOf(Color.White, Color(0xFFE4E6EA), Color(0xFFD4D7DC)))
        Box(Modifier.padding(horizontal = 2.dp, vertical = 3.dp).height(42.dp).widthIn(min = 44.dp).clip(shape).background(bg).border(if (stuck) 2.dp else 1.dp, if (stuck) p.text else p.fieldBorder, shape)
            .combinedClickable(onLongClick = hold) { view.tick(); click() }.padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
            Text(label, color = if (on) Color.White else p.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
    @Composable fun K(label: String, sym: Int) = cap(label) { onKey(sym) }
    /** Tap: for the next key. Hold: stays down until tapped. */
    @Composable fun M(label: String, sym: Int) = cap(label, mods[sym] == true, locked[sym] == true, hold = { mods[sym] = true; locked[sym] = true; view.tick() }) {
        if (mods[sym] == true) { mods.remove(sym); locked.remove(sym) } else mods[sym] = true
    }
    @Composable fun C(label: String, sym: Int, vararg with: Int) = cap(label) { onCombo(sym, with) }
    Column(Modifier.fillMaxWidth().background(Brush.verticalGradient(p.toolbar))) {
        Row(Modifier.fillMaxWidth().scrollRow().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            // The Insert and Delete forms work the same in programs, and don't stop what runs in a terminal the way Ctrl+C would.
            C("Copy", Sym.INSERT, Sym.CTRL); C("Paste", Sym.INSERT, Sym.SHIFT); C("Cut", Sym.DELETE, Sym.SHIFT); cap("Type phone's copy", click = onPaste)
            C("Undo", 'z'.code, Sym.CTRL); C("Select all", 'a'.code, Sym.CTRL); C("Save", 's'.code, Sym.CTRL); C("Find", 'f'.code, Sym.CTRL); C("New tab", 't'.code, Sym.CTRL); C("Close tab", 'w'.code, Sym.CTRL); C("Switch window", Sym.TAB, Sym.ALT)
        }
        Row(Modifier.fillMaxWidth().scrollRow().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            K("Esc", Sym.ESC); K("Tab", Sym.TAB)
            M("Ctrl", Sym.CTRL); M("Alt", Sym.ALT); M("Super", Sym.SUPER); M("Shift", Sym.SHIFT)
            K("←", Sym.LEFT); K("↑", Sym.UP); K("↓", Sym.DOWN); K("→", Sym.RIGHT)
            K("⌫", Sym.BACKSPACE); K("Del", Sym.DELETE); K("⏎", Sym.ENTER)
            K("Home", Sym.HOME); K("End", Sym.END); K("PgUp", Sym.PGUP); K("PgDn", Sym.PGDN)
            (1..12).forEach { K("F$it", Sym.f(it)) }
        }
    }
}
