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
import kotlinx.coroutines.withTimeoutOrNull

/** X keysyms the phone sends for keys a soft keyboard lacks. */
private object Sym {
    const val ESC = 0xff1b; const val TAB = 0xff09; const val ENTER = 0xff0d; const val BACKSPACE = 0xff08; const val DELETE = 0xffff
    const val LEFT = 0xff51; const val UP = 0xff52; const val RIGHT = 0xff53; const val DOWN = 0xff54
    const val HOME = 0xff50; const val END = 0xff57; const val PGUP = 0xff55; const val PGDN = 0xff56
    const val CTRL = 0xffe3; const val ALT = 0xffe9; const val SUPER = 0xffeb; const val SHIFT = 0xffe1
    fun f(n: Int) = 0xffbe + n - 1
}

private class Region(val x: Int, val y: Int, val w: Int, val h: Int)

/**
 * The computer's screen on the phone. Frames come over the paired link as JPEGs, only when the picture changes; touches and keys
 * go back as mouse and keyboard input. One monitor is shown at a time (switch with the monitor button). The stream closes while
 * Ripple is in the background, so it costs nothing when you are not looking.
 */
@Composable
fun DesktopScreen(fp: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val toast = LocalToast.current
    val link = remember(fp) { Ripple.link(fp) }
    val name = link?.computer?.name ?: "Computer"
    val resumed = rememberIsResumed()
    var frame by remember { mutableStateOf<Bitmap?>(null) }
    var region by remember { mutableStateOf(Region(0, 0, 1, 1)) }
    var cursor by remember { mutableStateOf(Offset(-1f, -1f)) }
    var error by remember { mutableStateOf<String?>(null) }
    var monitors by remember { mutableStateOf<List<String>>(emptyList()) }
    var monitor by remember { mutableIntStateOf(-1) }
    var trackpad by remember { mutableStateOf(Store.desktopTrackpad(context)) }
    var showKeys by remember { mutableStateOf(true) }
    var typing by remember { mutableStateOf(false) }
    val mods = remember { mutableStateMapOf<Int, Boolean>() }
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var boxSize by remember { mutableStateOf(IntSize(1, 1)) }
    var retry by remember { mutableIntStateOf(0) }
    val sender = remember { Executors.newSingleThreadExecutor() }
    var stream by remember { mutableLongStateOf(0L) }
    val screenW = context.resources.displayMetrics.let { max(it.widthPixels, it.heightPixels) }

    fun send(o: JSONObject) { val s = stream; if (s != 0L) sender.execute { runCatching { Native.writeJson(s, o.toString()) } } }
    fun heldMods() = org.json.JSONArray().apply { mods.filterValues { it }.keys.forEach { put(it) } }
    fun key(sym: Int) { send(JSONObject().put("t", "key").put("sym", sym).put("mods", heldMods())); mods.clear() }

    DisposableEffect(Unit) { onDispose { sender.shutdown() } }

    // The stream lives only while the screen is visible.
    LaunchedEffect(resumed, retry) {
        if (!resumed) return@LaunchedEffect
        error = null
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            var s = 0L
            try {
                val h = Transfers.handle(context, fp, 20_000)
                s = Native.open(h, JSONObject().put("op", "screen").put("w", screenW.coerceIn(1280, 2400)).put("fps", 12).put("quality", 70)
                    .apply { if (monitor >= 0) put("mon", monitor) }.toString())
                val head = JSONObject(Native.streamReply(s))
                if (head.has("error")) {
                    error = if (head.optString("error").contains("unknown request")) "The Ripple on $name is too old for remote desktop. Update it there (ripple update), then try again."
                            else head.optString("error")
                    return@withContext
                }
                val mons = head.optJSONArray("monitors")
                monitors = (0 until (mons?.length() ?: 0)).map { i -> mons!!.getJSONObject(i).let { it.optString("name").ifBlank { "Screen ${i + 1}" } + " (${it.optInt("w")}×${it.optInt("h")})" } }
                monitor = head.optInt("mon", -1)
                stream = s
                var need = 0; var got = 0; var buf = ByteArray(0); var meta: JSONObject? = null
                while (kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive == true) {
                    val f = Native.read(s) ?: break
                    if (f.isEmpty()) continue
                    if (f[0] == Native.KIND_JSON) {
                        val j = JSONObject(String(f, 1, f.size - 1))
                        when {
                            j.has("f") -> { meta = j.getJSONObject("f"); need = meta.optInt("n"); got = 0; if (buf.size < need) buf = ByteArray(need) }
                            j.has("c") -> j.getJSONArray("c").let { cursor = Offset(it.getInt(0).toFloat(), it.getInt(1).toFloat()) }
                            j.has("error") -> { error = j.optString("error"); break }
                        }
                    } else if (meta != null) {
                        val n = minOf(f.size - 1, need - got)
                        System.arraycopy(f, 1, buf, got, n); got += n
                        if (got >= need) {
                            val m = meta
                            val bmp = BitmapFactory.decodeByteArray(buf, 0, need)
                            if (bmp != null) {
                                frame = bmp
                                region = Region(m.optInt("x"), m.optInt("y"), m.optInt("rw", bmp.width), m.optInt("rh", bmp.height))
                                cursor = Offset(m.optInt("cx").toFloat(), m.optInt("cy").toFloat())
                            }
                            meta = null
                        }
                    }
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

    // Where the picture sits in the box (fit, then zoomed and panned), and the mapping from touches to screen pixels.
    // Read through functions so the touch handler always sees the current zoom, pan and monitor.
    val bmp = frame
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

    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var field by remember { mutableStateOf(TextFieldValue("  ", TextRange(2))) }

    WonderApp(appName = "Ripple", about = "Ripple", title = name, subtitle = if (error != null) "Not connected" else if (bmp == null) "Connecting…" else "Remote desktop",
        onBack = onBack,
        actions = {
            if (monitors.size > 1) ToolbarButton(WonderIcons.SwapHoriz, "Show the other screen", {
                monitor = if (monitor + 1 >= monitors.size) -1 else monitor + 1
                zoom = 1f; pan = Offset.Zero
                send(JSONObject().put("t", "q").put("mon", monitor))
                toast(if (monitor < 0) "All screens" else monitors[monitor])
            })
            ToolbarButton(if (trackpad) WonderIcons.Mouse else WonderIcons.TouchApp, if (trackpad) "Trackpad: drag moves the pointer. Tap for touch" else "Touch: tap where you want to click. Tap for trackpad", {
                trackpad = !trackpad; Store.setDesktopTrackpad(context, trackpad)
            })
            ToolbarButton(WonderIcons.Edit, "Type with the keyboard", { typing = true; focus.requestFocus(); keyboard?.show() })
        }) {
        Column(Modifier.fillMaxSize().background(Color.Black)) {
            Box(Modifier.weight(1f).fillMaxWidth().onSizeChanged { boxSize = it }
                .pointerInput(trackpad) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val start = down.position
                        var moved = false; var longDone = false; var dragging = false; var multi = false
                        var lastCentroid = start; var lastSpan = 0f; var scrollAcc = Offset.Zero; var pinching = false; var spanStart = 0f
                        var pointer = start
                        val t0Wall = System.currentTimeMillis()
                        while (true) {
                            val waitLong = !moved && !longDone && !multi
                            val ev = if (waitLong) withTimeoutOrNull((550 - (System.currentTimeMillis() - t0Wall)).coerceAtLeast(1)) { awaitPointerEvent() } else awaitPointerEvent()
                            if (ev == null) {
                                longDone = true
                                // Hold: right click (a menu), where the finger is or at the pointer.
                                val at = if (trackpad) cursor else toScreen(start)
                                send(JSONObject().put("t", "click").put("b", 3).put("x", at.x).put("y", at.y))
                                (context.getSystemService(android.os.Vibrator::class.java))?.vibrate(android.os.VibrationEffect.createOneShot(18, 120))
                                continue
                            }
                            val pressed = ev.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            if (pressed.size >= 2) {
                                val c = pressed.fold(Offset.Zero) { a, ch -> a + ch.position } / pressed.size.toFloat()
                                val span = hypot(pressed[0].position.x - pressed[1].position.x, pressed[0].position.y - pressed[1].position.y)
                                if (!multi) { multi = true; lastCentroid = c; lastSpan = span; spanStart = span; if (dragging) { send(JSONObject().put("t", "up").put("b", 1)); dragging = false } }
                                else {
                                    if (!pinching && spanStart > 0 && abs(span / spanStart - 1f) > 0.08f) pinching = true
                                    if (pinching || zoom > 1.01f) {
                                        val nz = (zoom * (if (lastSpan > 0) span / lastSpan else 1f)).coerceIn(1f, 6f)
                                        // Zoom about the fingers.
                                        val focusPt = c - Offset(boxSize.width / 2f, boxSize.height / 2f)
                                        pan = clampPan(nz, (pan - focusPt) * (nz / zoom) + focusPt + (c - lastCentroid))
                                        zoom = nz
                                    } else {
                                        // Two fingers at normal size scroll the computer, like a laptop trackpad.
                                        scrollAcc += c - lastCentroid
                                        val step = 36.dp.toPx()
                                        while (abs(scrollAcc.y) >= step) { send(JSONObject().put("t", "click").put("b", if (scrollAcc.y > 0) 4 else 5)); scrollAcc = scrollAcc.copy(y = scrollAcc.y - step * Math.signum(scrollAcc.y)) }
                                        while (abs(scrollAcc.x) >= step) { send(JSONObject().put("t", "click").put("b", if (scrollAcc.x > 0) 6 else 7)); scrollAcc = scrollAcc.copy(x = scrollAcc.x - step * Math.signum(scrollAcc.x)) }
                                    }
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
                                    val scale = region.w / (drawW().coerceAtLeast(1f)) * 1.4f
                                    val next = Offset((cursor.x + delta.x * scale).coerceIn(region.x.toFloat(), region.x + region.w - 1f), (cursor.y + delta.y * scale).coerceIn(region.y.toFloat(), region.y + region.h - 1f))
                                    cursor = next
                                    send(JSONObject().put("t", "move").put("x", next.x).put("y", next.y))
                                } else {
                                    if (!dragging) { val a = toScreen(start); send(JSONObject().put("t", "down").put("b", 1).put("x", a.x).put("y", a.y)); dragging = true }
                                    pointer = ch.position
                                    val p = toScreen(pointer); cursor = p
                                    send(JSONObject().put("t", "move").put("x", p.x).put("y", p.y))
                                }
                            }
                            ch.consume()
                        }
                        when {
                            dragging -> send(JSONObject().put("t", "up").put("b", 1))
                            !moved && !longDone && !multi -> {
                                val at = if (trackpad) cursor else toScreen(start)
                                if (!trackpad) cursor = at
                                send(JSONObject().put("t", "click").put("b", 1).put("x", at.x).put("y", at.y))
                            }
                        }
                    }
                }) {
                if (bmp != null) {
                    val img = remember(bmp) { bmp.asImageBitmap() }
                    Canvas(Modifier.fillMaxSize()) {
                        val left = left(); val top = top(); val drawW = drawW(); val drawH = drawH()
                        drawImage(img, dstOffset = androidx.compose.ui.unit.IntOffset(left.toInt(), top.toInt()), dstSize = IntSize(drawW.toInt(), drawH.toInt()),
                            filterQuality = androidx.compose.ui.graphics.FilterQuality.Medium)
                        // The computer's pointer, drawn here because screen captures leave it out.
                        if (cursor.x >= region.x && cursor.y >= region.y && cursor.x < region.x + region.w && cursor.y < region.y + region.h) {
                            val px = left + (cursor.x - region.x) / region.w * drawW; val py = top + (cursor.y - region.y) / region.h * drawH
                            val s = 22.dp.toPx()
                            val arrow = Path().apply { moveTo(px, py); lineTo(px, py + s); lineTo(px + s * .28f, py + s * .74f); lineTo(px + s * .5f, py + s * 1.1f); lineTo(px + s * .64f, py + s * 1.03f); lineTo(px + s * .44f, py + s * .68f); lineTo(px + s * .78f, py + s * .68f); close() }
                            drawPath(arrow, Color.White); drawPath(arrow, Color.Black, style = Stroke(1.5.dp.toPx()))
                        }
                    }
                } else Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (error == null) LoadingStatus("Opening $name's screen", detail = "The picture appears in a moment")
                    else {
                        Text(error!!, color = Color.White, fontSize = 15.sp)
                        Spacer(Modifier.height(12.dp))
                        WButton("Try again", { retry++ }, icon = WonderIcons.Refresh, kind = ButtonKind.Primary)
                    }
                }
                // Hidden field that takes the phone keyboard's typing and sends it as keys.
                if (typing) BasicTextField(field, { v ->
                    val old = field.text
                    when {
                        v.text.length < old.length -> repeat(old.length - v.text.length) { key(Sym.BACKSPACE) }
                        v.text.length > old.length -> {
                            val added = v.text.substring(old.length.coerceAtMost(v.text.length))
                            if (mods.any { it.value } && added.length == 1) key(added[0].code.let { if (it in 32..126) it else 0x01000000 or it })
                            else send(JSONObject().put("t", "text").put("s", added))
                        }
                    }
                    field = TextFieldValue("  ", TextRange(2))
                }, Modifier.size(1.dp).focusRequester(focus), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrect = false))
            }
            if (showKeys) DesktopKeys(mods, onKey = { key(it) }, onHide = { showKeys = false })
            else Box(Modifier.fillMaxWidth().clickable { showKeys = true }.padding(4.dp), contentAlignment = Alignment.Center) { Text("Show keys", color = Color.White.copy(alpha = .7f), fontSize = 12.sp) }
        }
    }
}

@Composable
private fun DesktopKeys(mods: MutableMap<Int, Boolean>, onKey: (Int) -> Unit, onHide: () -> Unit) {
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
        Box(Modifier.padding(4.dp).clickable(onClick = onHide).padding(6.dp)) { Text("Hide", color = p.secondaryText, fontSize = 12.sp) }
    }
}
