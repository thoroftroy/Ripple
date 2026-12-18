package dev.wonderdesk.ripple

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.wonderdesk.shared.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.Executors

/** The computer's window manager (i3) as seen from the phone: what is open where, and moving around in it. */
class WindowControl(private val link: Link?) {
    class Space(val name: String, val focused: Boolean, val visible: Boolean, val urgent: Boolean, val output: String)
    class Win(val id: Long, val title: String, val app: String, val space: String, val focused: Boolean, val x: Int, val y: Int, val w: Int, val h: Int)
    var spaces by mutableStateOf<List<Space>>(emptyList())
    var windows by mutableStateOf<List<Win>>(emptyList())
    /** Why there is nothing to control, or null. */
    var none by mutableStateOf<String?>(null)
    var loaded by mutableStateOf(false)
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "ripple-windows").apply { isDaemon = true } }

    private fun take(r: JSONObject) {
        r.optString("error").takeIf { it.isNotEmpty() }?.let { throw RuntimeException(it) }
        val ws = r.optJSONArray("workspaces") ?: return
        val wins = r.optJSONArray("windows") ?: return
        val s = (0 until ws.length()).map { ws.getJSONObject(it) }.map { Space(it.optString("name"), it.optBoolean("focused"), it.optBoolean("visible"), it.optBoolean("urgent"), it.optString("output")) }
        val w = (0 until wins.length()).map { wins.getJSONObject(it) }.map { val q = it.getJSONArray("rect"); Win(it.optLong("id"), it.optString("title"), it.optString("app"), it.optString("ws"), it.optBoolean("focused"), q.optInt(0), q.optInt(1), q.optInt(2), q.optInt(3)) }
        val why = if (r.isNull("wm")) "This computer's window manager isn't i3, so there is nothing to control here. The mouse and keyboard work as usual." else null
        Ripple.main.post { spaces = s; windows = w; none = why; loaded = true }
    }

    suspend fun look() = withContext(Dispatchers.IO) {
        try { take(link!!.request(JSONObject().put("op", "wm"))) } catch (e: Exception) {
            val why = if (e.message?.contains("unknown request") == true) "The Ripple on ${link?.computer?.name} is too old for this. Update it from this computer's menu." else friendlyError(e.message, link?.computer?.name ?: "the computer")
            Ripple.main.post { none = why; loaded = true }
        }
    }

    /** One action, in order with the others; [say] hears what went wrong. [then] gets the state after it. */
    fun act(what: String, vararg extra: Pair<String, Any>, say: (String) -> Unit, then: () -> Unit = {}) {
        worker.execute {
            try {
                val q = JSONObject().put("op", "wm").put("do", what); extra.forEach { (k, v) -> q.put(k, v) }
                take(link!!.request(q)); Ripple.main.post(then)
            } catch (e: Exception) { val m = friendlyError(e.message, link?.computer?.name ?: "the computer"); Ripple.main.post { say(m) } }
        }
    }

    /** Goes to the next (1) or previous (-1) workspace on the same monitor. */
    fun neighbour(by: Int, say: (String) -> Unit) {
        worker.execute {
            try {
                val ws = link!!.request(JSONObject().put("op", "wm")).also { take(it) }.optJSONArray("workspaces") ?: return@execute
                val list = (0 until ws.length()).map { ws.getJSONObject(it) }
                val now = list.firstOrNull { it.optBoolean("focused") } ?: return@execute
                val here = list.filter { it.optString("output") == now.optString("output") }
                val to = here.getOrNull(here.indexOf(now) + by) ?: return@execute Ripple.main.post { say(if (by > 0) "That is the last workspace here" else "That is the first workspace here") }.let { }
                take(link.request(JSONObject().put("op", "wm").put("do", "workspace").put("name", to.optString("name"))))
                Ripple.main.post { say("Workspace ${to.optString("name")}") }
            } catch (e: Exception) { val m = friendlyError(e.message, link?.computer?.name ?: "the computer"); Ripple.main.post { say(m) } }
        }
    }

    fun apps(): List<Pair<String, String>> = link!!.request(JSONObject().put("op", "wm").put("do", "apps")).let { r ->
        r.optString("error").takeIf { it.isNotEmpty() }?.let { throw RuntimeException(it) }
        val a = r.getJSONArray("apps"); (0 until a.length()).map { a.getJSONObject(it).let { o -> o.optString("id") to o.optString("name") } }
    }
}

/** Workspaces, open windows and the window moves, under the picture. */
@Composable
fun WindowPanel(wm: WindowControl, onZoom: (Int, Int, Int, Int) -> Unit, toast: (String) -> Unit) {
    val p = wonderPalette()
    var moving by remember { mutableStateOf(false) }
    var apps by remember { mutableStateOf(false) }
    var sendTo by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(p.panel).padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        wm.none?.let { Text(it, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium, color = p.text); return@Column }
        if (!wm.loaded) { LoadingStatus("Asking i3 which windows are open", Modifier.padding(8.dp), compact = true); return@Column }
        @Composable fun line(content: @Composable RowScope.() -> Unit) = Row(Modifier.fillMaxWidth().scrollRow().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically, content = content)
        line {
            Text(if (sendTo) "Send window to" else "Go to", color = p.secondaryText, fontSize = 12.sp)
            wm.spaces.forEach { s ->
                Chip(s.name + if (s.urgent) " !" else "", s.focused || (s.visible && !sendTo), {
                    if (sendTo) { sendTo = false; wm.act("send", "name" to s.name, say = toast) { wm.act("workspace", "name" to s.name, say = toast) } } else wm.act("workspace", "name" to s.name, say = toast)
                })
            }
            val free = (1..20).first { n -> wm.spaces.none { it.name.substringBefore(':') == "$n" } }.toString()
            Chip("+ $free", false, { if (sendTo) { sendTo = false; wm.act("send", "name" to free, say = toast) { wm.act("workspace", "name" to free, say = toast) } } else wm.act("workspace", "name" to free, say = toast) })
            Chip("Send window…", sendTo, { sendTo = !sendTo })
        }
        val here = wm.spaces.firstOrNull { it.focused }?.name
        line {
            wm.windows.sortedBy { it.space != here }.forEach { w ->
                val shape = RoundedCornerShape(8.dp)
                Column(Modifier.widthIn(max = 190.dp).clip(shape).background(if (w.focused) p.accent.copy(alpha = .22f) else p.field).border(1.dp, if (w.focused) p.accent else p.fieldBorder, shape)
                    .clickable { wm.act("focus", "window" to w.id, say = toast) { wm.windows.firstOrNull { it.id == w.id }?.let { onZoom(it.x, it.y, it.w, it.h) } } }.padding(horizontal = 10.dp, vertical = 5.dp)) {
                    Text(w.title.ifBlank { w.app }, fontSize = 13.sp, color = p.text, fontWeight = if (w.focused) FontWeight.SemiBold else null, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${w.app} · workspace ${w.space}", fontSize = 10.sp, color = p.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (wm.windows.isEmpty()) Text("No windows open", color = p.secondaryText, fontSize = 13.sp)
        }
        line {
            Chip(if (moving) "Moving" else "Move", moving, { moving = !moving })
            listOf("←" to "left", "↓" to "down", "↑" to "up", "→" to "right").forEach { (l, d) ->
                Box(Modifier.size(46.dp, 36.dp).clip(RoundedCornerShape(8.dp)).background(Brush.verticalGradient(p.toolbar)).border(1.dp, p.fieldBorder, RoundedCornerShape(8.dp))
                    .clickable { wm.act(if (moving) "move" else "focus", "dir" to d, say = toast) }, contentAlignment = Alignment.Center) { Text(l, color = p.text, fontSize = 18.sp) }
            }
            Text(if (moving) "moves the window" else "picks a window", color = p.secondaryText, fontSize = 12.sp)
        }
        line {
            Chip("Open app…", false, { apps = true })
            Chip("Full screen", false, { wm.act("fullscreen", say = toast) })
            Chip("Float", false, { wm.act("float", say = toast) })
            Chip("Wider", false, { wm.act("grow", "side" to "width", say = toast) })
            Chip("Narrower", false, { wm.act("grow", "side" to "width", "less" to true, say = toast) })
            Chip("Taller", false, { wm.act("grow", "side" to "height", say = toast) })
            Chip("Shorter", false, { wm.act("grow", "side" to "height", "less" to true, say = toast) })
            Chip("Next beside", false, { wm.act("split", "way" to "h", say = toast) { toast("The next window opens beside this one") } })
            Chip("Next below", false, { wm.act("split", "way" to "v", say = toast) { toast("The next window opens below this one") } })
            Chip("Tabs", false, { wm.act("layout", "way" to "tabbed", say = toast) })
            Chip("Stack", false, { wm.act("layout", "way" to "stacking", say = toast) })
            Chip("Side by side", false, { wm.act("layout", "way" to "split", say = toast) })
            Chip("Other monitor", false, { wm.act("output", say = toast) })
            Chip("Close window", false, { wm.act("close", say = toast) })
        }
    }
    if (apps) AppsDialog(wm, { apps = false }, toast)
}

@Composable
private fun AppsDialog(wm: WindowControl, onDismiss: () -> Unit, toast: (String) -> Unit) {
    val p = wonderPalette()
    var q by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val list by produceState<List<Pair<String, String>>?>(null) { value = withContext(Dispatchers.IO) { runCatching { wm.apps() }.onFailure { error = friendlyError(it.message, "the computer") }.getOrNull() } }
    WonderDialog(onDismissRequest = onDismiss, title = { Text("Open on the computer") }, confirmButton = { WButton("Cancel", onDismiss, kind = ButtonKind.Plain) }, text = {
        Column(Modifier.height(380.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SearchField(q, { q = it }, "Programs")
            val all = list
            if (error != null) Text(error!!, color = p.danger) else if (all == null) LoadingStatus("Reading the computer's program menu", compact = true)
            else LazyColumn(Modifier.fillMaxSize()) {
                items(all.filter { it.second.contains(q.trim(), true) }, key = { it.first }) { (id, n) ->
                    Text(n, Modifier.fillMaxWidth().clickable { onDismiss(); wm.act("launch", "id" to id, say = toast) { toast("Opening $n") } }.padding(horizontal = 6.dp, vertical = 11.dp), style = MaterialTheme.typography.bodyLarge, color = p.text)
                }
            }
        }
    })
}
