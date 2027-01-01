package dev.wonderdesk.ripple

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.wonderdesk.shared.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val DEFAULT_WORDS = "You stopped, but I'm not here to check and this is not finished. Go back over my original request line by line, find anything that is missing, half done or sloppy, and fix it. Test it properly, polish it until it is excellent, and do not cut corners or be lazy. Keep working on your own until it is truly complete."
private const val TEST_WORDS = "Before you stop, actually run and test everything you built, as a user would. Fix every bug and rough edge you find, then check your work against my original request again. Do not stop until all of it works and is verified."
private const val CONTINUE_WORDS = "Keep going. Continue with the rest of the task without waiting for me."
private val COMMAND_TINT = Color(0xFF2E9E44)
private val SLEEP_TINT = Color(0xFF5B5FD6)
private val NOTIFY_TINT = Color(0xFF1E7FE8)

/** One session running Claude or OpenCode (`who`), what it is doing and what happens when it stops. */
private class Watch(val session: SessionInfo, val who: String, val state: String, val done: JSONObject?, val keep: JSONObject?) {
    val label = (keep ?: done)?.optJSONArray("sessions")?.optJSONObject(0)?.optString("status").orEmpty()
    val then = if (keep != null) 2 else if (done != null) 1 else 0
}

/** What it is doing, in words, with a colour. */
private fun stateWords(s: String): Pair<String, Color> = when (s) {
    "working" -> "Working" to Color(0xFF1E7FE8)
    "ready" -> "Finished, waiting for you" to Color(0xFF2E9E44)
    "typing" -> "You are writing to it" to Color(0xFF8A5CD6)
    "background" -> "Waiting for its background work" to Color(0xFF1E7FE8)
    "limit" -> "At a usage limit" to Color(0xFFE8831E)
    "asking" -> "Needs an answer from you" to Color(0xFFE8831E)
    "unknown" -> "Waiting for an answer, perhaps" to Color(0xFF7A7F87)
    else -> "Running" to Color(0xFF7A7F87)
}

private fun looksLikeClaude(s: SessionInfo) = listOf(s.program, s.title, s.name).any { "claude" in it.lowercase() }

private val PRESETS = listOf("Polish it" to DEFAULT_WORDS, "Test everything" to TEST_WORDS, "Just continue" to CONTINUE_WORDS)

/**
 * Every Claude and OpenCode at a glance: what it is doing, the last thing it said, a box to answer it, and what should happen when it stops. The
 * watching itself runs on the computer, not the phone, so it goes on when the phone disconnects.
 */
@Composable
fun RippleMonitorPane(link: Link, sessions: List<SessionInfo>, connected: Boolean, onOpen: (Int) -> Unit) {
    val p = wonderPalette()
    val toast = LocalToast.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val computer = link.computer.name
    var items by remember { mutableStateOf<List<JSONObject>?>(null) }
    // Which sessions run Claude and how each is doing, from the computer (null: an older Ripple there, which doesn't say).
    var states by remember { mutableStateOf<Map<Int, String>?>(null) }
    // Who runs where, and whether the computer tells this phone by itself (null: an older Ripple there, which can't).
    var agents by remember { mutableStateOf<Map<Int, String>>(emptyMap()) }
    var tellAll by remember { mutableStateOf<Boolean?>(null) }
    val said = remember { mutableStateMapOf<Int, List<String>>() }
    var busy by remember { mutableStateOf(setOf<Int>()) }
    var history by rememberSaveable { mutableStateOf(false) }
    fun takeList(obj: JSONObject) {
        val list = obj.optJSONArray("monitors") ?: JSONArray()
        items = (0 until list.length()).mapNotNull { list.optJSONObject(it) }.sortedByDescending { it.optLong("created") }
        agents = obj.optJSONObject("agents")?.let { o -> o.keys().asSequence().mapNotNull { k -> k.toIntOrNull()?.let { it to o.optString(k) } }.toMap() }.orEmpty()
        tellAll = if (obj.has("tell_all")) obj.optBoolean("tell_all") else null
        states = obj.optJSONObject("states")?.let { o -> o.keys().asSequence().mapNotNull { k -> k.toIntOrNull()?.let { it to o.optString(k) } }.toMap() }
    }
    suspend fun ask(o: JSONObject) = withContext(Dispatchers.IO) { link.ask(o) }
    suspend fun refresh() = ask(JSONObject().put("op", "monitor_list")).onSuccess { takeList(it) }.onFailure { if (items == null) items = emptyList() }
    // The terminal's keyboard has no business over this screen; fields bring it back when tapped.
    val view = androidx.compose.ui.platform.LocalView.current
    LaunchedEffect(Unit) { view.context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(view.windowToken, 0) }
    // Only while you can see it: a screen left open keeps running in the background otherwise, asking every few seconds.
    val resumed = rememberIsResumed()
    val open by rememberUpdatedState(sessions)
    LaunchedEffect(link, connected, resumed) {
        while (connected && resumed && isActive) {
            refresh()
            open.filter { states?.containsKey(it.id) ?: looksLikeClaude(it) }.take(8).forEach { s -> ask(JSONObject().put("op", "peek").put("id", s.id)).onSuccess { said[s.id] = lastSaid(it.optString("text")) } }
            // Faster while something is counting down, so the seconds tick smoothly.
            delay(if (items.orEmpty().any { it.optString("status") == "countdown" }) 1000 else 2500)
        }
    }

    val list = items.orEmpty()
    fun only(item: JSONObject): Int? = item.optJSONArray("sessions")?.takeIf { it.length() == 1 }?.optJSONObject(0)?.optInt("id")
    val live = list.filter { it.optString("status") in setOf("watching", "countdown", "running") }
    val watches = sessions.filter { states?.containsKey(it.id) ?: looksLikeClaude(it) }.map { s ->
        fun mine(what: String) = live.firstOrNull { it.optString("mode") == "claude" && only(it) == s.id && it.optString("action") == what }
        Watch(s, agents[s.id] ?: "Claude", states?.get(s.id).orEmpty(), mine("notify"), mine("nudge"))
    }.sortedBy { listOf("asking", "ready", "limit", "typing").indexOf(it.state).let { i -> if (i < 0) 9 else i } }
    val simple = watches.flatMap { listOfNotNull(it.done?.optInt("id"), it.keep?.optInt("id")) }.toSet()
    val others = live.filter { it.optInt("id") !in simple }
    val earlier = list.filter { it !in live }

    fun start(request: JSONObject, words: String) = scope.launch {
        ask(request.put("op", "monitor_start")).onSuccess { toast(words) }.onFailure { toast(friendlyError(it.message, computer)) }
        refresh()
    }
    fun edit(id: Int, body: JSONObject) = scope.launch { ask(body.put("op", "monitor_edit").put("id", id)).onFailure { toast(friendlyError(it.message, computer)) }; refresh() }
    /** What happens when one Claude stops: 0 nothing, 1 tell me, 2 keep it going. */
    fun choose(w: Watch, then: Int) {
        if (then == w.then) return
        busy = busy + w.session.id
        scope.launch {
            // The new one first: if the computer refuses it, the old one is still there.
            val r = if (then == 0) Result.success(JSONObject()) else ask(JSONObject().put("op", "monitor_start").put("sessions", JSONArray(listOf(w.session.id))).put("mode", "claude").put("condition", "all").put("action", if (then == 1) "notify" else "nudge")
                .put("message", Store.keepWords(context) ?: DEFAULT_WORDS).put("max_nudges", Store.keepTimes(context)).put("cwd", link.computer.home))
            r.onSuccess { listOfNotNull(w.done, w.keep).forEach { old -> ask(JSONObject().put("op", "monitor_cancel").put("id", old.optInt("id"))).onFailure { e -> toast(friendlyError(e.message, computer)) } } }
                .onFailure { toast(friendlyError(it.message, computer)) }
            refresh(); busy = busy - w.session.id
        }
    }
    fun type(id: Int, text: String, enter: Boolean, done: () -> Unit = {}) = scope.launch {
        val r = ask(JSONObject().put("op", "input").put("id", id).put("text", text))
        // Enter goes on its own, a moment later: together with the words Claude takes it for a line break in a paste.
        if (r.isSuccess && enter) { delay(350); ask(JSONObject().put("op", "input").put("id", id).put("text", "\r")) }
        r.onSuccess { done(); delay(500); ask(JSONObject().put("op", "peek").put("id", id)).onSuccess { said[id] = lastSaid(it.optString("text")) } }.onFailure { toast(friendlyError(it.message, computer)) }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        tellAll?.let { on -> Panel {
            var shown by remember { mutableStateOf(on) }
            LaunchedEffect(on) { shown = on }
            fun set(v: Boolean) { if (!connected) return; shown = v; scope.launch { ask(JSONObject().put("op", "monitor_tell_all").put("on", v)).onFailure { shown = on; toast(friendlyError(it.message, computer)) }; refresh() } }
            Row(Modifier.panelItem(0, 1).fillMaxWidth().clickable { set(!shown) }.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(WonderIcons.Notifications, null, Modifier.size(22.dp), tint = if (shown) NOTIFY_TINT else p.secondaryText); Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) { Text("Tell me", style = MaterialTheme.typography.titleSmall); Text("When one finishes or needs an answer", style = MaterialTheme.typography.bodySmall, color = p.secondaryText) }
                WonderSwitch(shown, { set(it) })
            }
            if (shown && !Store.alerts(context)) Text("Notifications from sessions are off in Ripple's settings on this phone, so nothing will be shown.", Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp), style = MaterialTheme.typography.bodySmall, color = p.danger)
        } }
        if (watches.isEmpty()) {
            if (connected && items == null) LoadingStatus("Looking at the sessions on $computer…")
            else EmptyState(if (connected) "Nothing to watch yet" else "Not connected", if (connected) "Start Claude or OpenCode in a session and it shows up here, with what it is doing and what it last said." else "Connect to $computer to see how they are doing.", icon = WonderIcons.Visibility)
        }
        watches.forEach { w -> key(w.session.id) {
            SessionCard(w, said[w.session.id].orEmpty(), connected, w.session.id in busy, tellAll != null, onOpen = { onOpen(w.session.id) }, onThen = { choose(w, it) }, onType = { t, e, d -> type(w.session.id, t, e, d) },
                onEdit = { body -> w.keep?.let { edit(it.optInt("id"), body) } })
        } }
        if (watches.isNotEmpty()) AllDonePanel(watches, computer, connected) { ids, action, command, words -> start(JSONObject().put("sessions", JSONArray(ids)).put("mode", "claude").put("condition", "all").put("action", action).put("command", command), words) }
        others.forEach { item -> key(item.optInt("id")) {
            Panel { MonitorCard(item, computer, Modifier.panelItem(0, 1), onEdit = { body -> edit(item.optInt("id"), body) }) {
                scope.launch { toast(ask(JSONObject().put("op", "monitor_cancel").put("id", item.optInt("id"))).fold({ "Stopped" }, { friendlyError(it.message, computer) })); refresh() }
            } }
        } }
        CommandPanel(link.computer, connected) { run, cwd, action, command -> start(JSONObject().put("sessions", JSONArray()).put("mode", "exit_success").put("condition", "all").put("action", action).put("command", command).put("run_command", run).put("cwd", cwd), "Started. It has its own session") }
        if (earlier.isNotEmpty()) Panel {
            Row(Modifier.panelItem(0, 1).fillMaxWidth().clickable { history = !history }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(WonderIcons.History, null, Modifier.size(20.dp), tint = p.secondaryText); Spacer(Modifier.width(12.dp))
                Text("Earlier", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall); Text(if (history) "Hide" else "${earlier.size}", color = p.accent, style = MaterialTheme.typography.labelLarge)
            }
            if (history) earlier.take(10).forEach { item -> PanelDivider(0.dp); MonitorCard(item, computer, Modifier, onEdit = null, onCancel = null) }
        }
        if (watches.isNotEmpty()) Text("This runs on $computer itself, also when the phone is off. Nothing is typed while you are writing or within a minute of your last key.", Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall, color = p.secondaryText)
    }
}

/** One of them: how it is doing, what it said, an answer, and what to do when it stops. */
@Composable
private fun SessionCard(w: Watch, said: List<String>, connected: Boolean, busy: Boolean, tells: Boolean, onOpen: () -> Unit, onThen: (Int) -> Unit, onType: (String, Boolean, () -> Unit) -> Unit, onEdit: (JSONObject) -> Unit) {
    val p = wonderPalette()
    val (words, tint) = stateWords(w.state)
    var all by rememberSaveable { mutableStateOf(false) }
    var tune by rememberSaveable { mutableStateOf(false) }
    var reply by rememberSaveable { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    // Moves the moment it is touched; the computer's answer follows.
    var then by remember { mutableIntStateOf(w.then) }
    LaunchedEffect(w.then, busy) { if (!busy) then = w.then }
    Panel {
        Column(Modifier.panelItem(0, 1).fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Open its terminal", onClick = onOpen).padding(start = 14.dp, end = 10.dp, top = 12.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Orb(tint, w.state == "working")
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(w.session.name.ifBlank { "Session ${w.session.id}" }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${w.who} · $words", style = MaterialTheme.typography.bodyMedium, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Icon(WonderIcons.ChevronRight, null, tint = p.secondaryText)
            }
            if (said.isNotEmpty()) Column(Modifier.padding(horizontal = 14.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(p.window.copy(alpha = .65f)).clickable { all = !all }.padding(horizontal = 11.dp, vertical = 9.dp).animateContentSize()) {
                Text(said.takeLast(if (all) 40 else 4).joinToString("\n"), style = MaterialTheme.typography.bodySmall.copy(lineHeight = androidx.compose.ui.unit.TextUnit(17f, androidx.compose.ui.unit.TextUnitType.Sp)), color = p.text.copy(alpha = .86f))
            }
            if (w.state == "asking" || w.state == "unknown") Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp).scrollRow(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Answer", style = MaterialTheme.typography.labelLarge, color = p.secondaryText)
                // Claude numbers its answers; OpenCode has them side by side.
                if (w.who == "OpenCode") { Chip("◀", false, { onType("\u001b[D", false) {} }); Chip("▶", false, { onType("\u001b[C", false) {} }) }
                else for (k in listOf("1", "2", "3")) Chip(k, false, { onType(k, false) {} })
                Chip("Enter", false, { onType("\r", false) {} }); Chip("Esc", false, { onType("\u001b", false) {} })
            }
            else Row(Modifier.padding(start = 14.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Field(reply, { reply = it.take(4000) }, "Tell ${w.who} something", Modifier.weight(1f), singleLine = false)
                androidx.compose.material3.IconButton({ sending = true; onType(reply.trim(), true) { reply = ""; sending = false } }, enabled = connected && reply.isNotBlank() && !sending) {
                    Icon(SendIcon, "Send", tint = if (reply.isNotBlank()) p.accent else p.secondaryText.copy(alpha = .5f))
                }
                LaunchedEffect(sending) { if (sending) { delay(6000); sending = false } }
            }
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // With the computer telling about all of them, one switch is left to choose for each.
                if (tells) Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { if (connected && !busy) { then = if (then == 2) 0 else 2; onThen(then) } }, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text("Keep it going", style = MaterialTheme.typography.titleSmall); if (then != 2) Text("Tells it to carry on whenever it stops", style = MaterialTheme.typography.bodySmall, color = p.secondaryText) }
                    WonderSwitch(then == 2, { if (connected && !busy) { then = if (it) 2 else 0; onThen(then) } })
                } else {
                    Text("When it stops", style = MaterialTheme.typography.labelLarge, color = p.secondaryText)
                    Segmented(listOf("Nothing", "Tell me", "Keep it going"), then) { if (connected && !busy) { then = it; onThen(it) } }
                }
                val keep = w.keep
                if (then == 1 && !tells) Text("You get one notification, then this turns itself off.", style = MaterialTheme.typography.bodySmall, color = p.secondaryText)
                if (then == 2 && keep != null) {
                    val sent = keep.optInt("nudges"); val max = keep.optInt("max_nudges"); val paused = keep.optBoolean("paused")
                    Text(listOf(if (paused) "Paused" else w.label, if (max == 0) "told $sent times" else "told $sent of $max times").filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = p.secondaryText)
                    Row(Modifier.scrollRow(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Chip(PRESETS.firstOrNull { it.second == keep.optString("message") }?.first ?: "Your words", tune, { tune = !tune }, WonderIcons.Tune)
                        Chip(if (paused) "Resume" else "Pause", paused, { onEdit(JSONObject().put("paused", !paused)) }, if (paused) WonderIcons.PlayArrow else WonderIcons.Pause)
                        Chip("Tell it now", false, { onEdit(JSONObject().put("send_now", true)) }, SendIcon)
                    }
                    if (tune) KeepSettings(keep, onEdit)
                }
            }
        }
    }
}

/** What "Keep it going" says to this session, how often and for how long. Counts at once, and is remembered for the next one. */
@Composable
private fun KeepSettings(keep: JSONObject, onEdit: (JSONObject) -> Unit) {
    val p = wonderPalette(); val context = androidx.compose.ui.platform.LocalContext.current
    var message by remember { mutableStateOf(keep.optString("message")) }
    var phrase by remember { mutableStateOf(keep.optString("finish_phrase")) }
    val max = keep.optInt("max_nudges"); val until = if (keep.isNull("until")) 0L else keep.optLong("until")
    val save by rememberUpdatedState(onEdit)
    // Typed words are sent once you pause, not at every letter.
    LaunchedEffect(message) { if (message.trim() != keep.optString("message") && message.isNotBlank()) { delay(700); save(JSONObject().put("message", message.trim())); Store.setKeep(context, message.trim(), max) } }
    LaunchedEffect(phrase) { if (phrase.trim().lowercase() != keep.optString("finish_phrase")) { delay(700); save(JSONObject().put("finish_phrase", phrase.trim())) } }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(p.window.copy(alpha = .5f)).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.scrollRow(), horizontalArrangement = Arrangement.spacedBy(6.dp)) { PRESETS.forEach { (n, t) -> Chip(n, message == t, { message = t }) } }
        Field(message, { message = it.take(2000) }, "What it says", singleLine = false, minLines = 3)
        Text("At most", style = MaterialTheme.typography.labelLarge, color = p.secondaryText)
        Row(Modifier.scrollRow(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (n in listOf(3, 10, 20, 50, 0)) Chip(if (n == 0) "No limit" else "$n times", max == n, { save(JSONObject().put("max_nudges", n)); Store.setKeep(context, message.trim(), n) })
        }
        Text(if (until > 0) "Until " + java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(until * 1000)) else "For how long", style = MaterialTheme.typography.labelLarge, color = p.secondaryText)
        Row(Modifier.scrollRow(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (h in listOf(0, 1, 3, 6, 12)) Chip(if (h == 0) "Any time" else "$h h", h == 0 && until == 0L, { save(JSONObject().put("until_hours", h)) })
        }
        Field(phrase, { phrase = it.take(120) }, "Stop when it says (optional)", supporting = "Ask for these words in your message, like “ALL DONE”")
        Text("It waits at questions and usage limits, and stops when it is ignored three times.", style = MaterialTheme.typography.bodySmall, color = p.secondaryText)
    }
}

/** What to do once all of them are finished. One tap; the ones that turn the computer off ask first. */
@Composable
private fun AllDonePanel(watches: List<Watch>, computer: String, connected: Boolean, onStart: (List<Int>, String, String, String) -> Unit) {
    val p = wonderPalette()
    var out by remember { mutableStateOf(setOf<Int>()) }          // sessions left out
    var asking by remember { mutableStateOf<String?>(null) }
    var command by rememberSaveable { mutableStateOf("") }
    val ids = watches.map { it.session.id }.filter { it !in out }
    fun go(what: String) = when (what) {
        "off" -> onStart(ids, "command", "systemctl poweroff", "$computer shuts down when they are finished")
        "sleep" -> onStart(ids, "sleep", "", "$computer goes to sleep when they are finished")
        "command" -> onStart(ids, "command", command.trim(), "Your command runs when they are finished")
        else -> onStart(ids, "notify", "", "You will hear when they are finished")
    }
    val one = watches.size == 1
    Panel(title = if (one) "When it is finished" else "When all of them are finished") {
        Column(Modifier.panelItem(0, 1).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!one) Row(Modifier.scrollRow(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                watches.forEach { w -> val id = w.session.id; Chip(w.session.name.ifBlank { "Session $id" }, id !in out, { out = if (id in out) out - id else out + id }, if (id !in out) WonderIcons.Check else null) }
            }
            val on = connected && ids.isNotEmpty()
            Row(Modifier.height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!one) DoTile("Tell me", WonderIcons.Notifications, NOTIFY_TINT, on, Modifier.weight(1f)) { go("notify") }
                DoTile("Sleep", WonderIcons.Bedtime, SLEEP_TINT, on, Modifier.weight(1f)) { asking = "sleep" }
                DoTile("Shut down", PowerIcon, Color(0xFFD8453A), on, Modifier.weight(1f)) { asking = "off" }
                DoTile("Run", WonderIcons.Code, COMMAND_TINT, on, Modifier.weight(1f)) { asking = "command" }
            }
        }
    }
    asking?.let { what ->
        WonderDialog(onDismissRequest = { asking = null }, title = { Text(when (what) { "sleep" -> "Sleep when finished?"; "off" -> "Shut down when finished?"; else -> "Run when finished" }) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (what == "command") Field(command, { command = it }, "Command, like ./deploy.sh")
                Text(when (what) { "sleep" -> "$computer goes to sleep"; "off" -> "$computer turns off. Programs that are still open are closed"; else -> "It runs on $computer" } + ". You get 30 seconds to cancel first, here or from the notification.\n\nHow they are doing is read from their screens, so now and then it may be wrong.", color = p.secondaryText)
            } },
            confirmButton = { WButton(if (what == "command") "Set" else "Yes", { asking = null; go(what) }, kind = ButtonKind.Primary, enabled = what != "command" || command.isNotBlank()) },
            dismissButton = { WButton("Cancel", { asking = null }, kind = ButtonKind.Plain) })
    }
}

/** Starts a command in a session of its own and does something when it ends without an error. */
@Composable
private fun CommandPanel(computer: Computer, connected: Boolean, onStart: (String, String, String, String) -> Unit) {
    val p = wonderPalette()
    var open by rememberSaveable { mutableStateOf(false) }
    var run by rememberSaveable { mutableStateOf("") }; var cwd by rememberSaveable { mutableStateOf(computer.home) }
    var then by rememberSaveable { mutableIntStateOf(0) }; var after by rememberSaveable { mutableStateOf("") }
    Panel {
        Row(Modifier.panelItem(0, 1).fillMaxWidth().clickable { open = !open }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(WonderIcons.Code, null, Modifier.size(20.dp), tint = COMMAND_TINT); Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) { Text("Run a command and watch it", style = MaterialTheme.typography.titleSmall); if (!open) Text("A build, a download, a test", style = MaterialTheme.typography.bodySmall, color = p.secondaryText) }
            Icon(if (open) WonderIcons.ExpandLess else WonderIcons.ExpandMore, null, tint = p.secondaryText)
        }
        if (open) Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Field(run, { run = it }, "Command, like cargo test"); Field(cwd, { cwd = it }, "In folder")
            Text("When it ends without an error", style = MaterialTheme.typography.labelLarge, color = p.secondaryText)
            Segmented(listOf("Tell me", "Sleep", "Run"), then) { then = it }
            if (then == 2) Field(after, { after = it }, "Then run")
            WButton("Start", { onStart(run.trim(), cwd, listOf("notify", "sleep", "command")[then], if (then == 2) after.trim() else ""); run = ""; open = false }, Modifier.fillMaxWidth(), icon = WonderIcons.PlayArrow, kind = ButtonKind.Primary, enabled = connected && run.isNotBlank() && (then != 2 || after.isNotBlank()))
        }
    }
}

@Composable
private fun WonderSwitch(on: Boolean, onChange: (Boolean) -> Unit) = androidx.compose.material3.Switch(on, onChange,
    colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = if (wonderPalette().look == WonderLook.AQUA) Color(0xFF34C759) else wonderPalette().accent, checkedThumbColor = Color.White))

/** A light that breathes while it works. */
@Composable
private fun Orb(tint: Color, working: Boolean) {
    val beat = if (working) androidx.compose.animation.core.rememberInfiniteTransition(label = "orb").animateFloat(0f, 1f, androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween(1500)), label = "orb").value else 0f
    androidx.compose.foundation.Canvas(Modifier.size(26.dp)) {
        val r = size.minDimension * .27f
        drawCircle(tint.copy(alpha = if (working) .34f * (1f - beat) else .18f), if (working) r * (1f + .85f * beat) else r * 1.6f)
        drawCircle(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(tint.lighten(.4f), tint, tint.darken(.12f)), center.y - r, center.y + r), r)
        drawCircle(Color.White.copy(alpha = .5f), r * .3f, androidx.compose.ui.geometry.Offset(center.x - r * .25f, center.y - r * .4f))
    }
}

@Composable
private fun DoTile(title: String, icon: ImageVector, tint: Color, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val p = wonderPalette(); val shape = RoundedCornerShape(12.dp)
    Column(modifier.fillMaxHeight().clip(shape).background(tint.copy(alpha = if (on) .12f else .05f)).border(1.dp, tint.copy(alpha = if (on) .35f else .12f), shape).clickable(enabled = on, onClick = onClick).padding(vertical = 10.dp, horizontal = 2.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Icon(icon, null, Modifier.size(24.dp), tint = if (on) tint else p.secondaryText.copy(alpha = .5f))
        Text(title, style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.sp), softWrap = false, textAlign = androidx.compose.ui.text.style.TextAlign.Center, color = if (on) p.text else p.secondaryText, maxLines = 1)
    }
}

/** One monitor: what it waits for, how each session is doing, and during the 30 second countdown a big Cancel. */
@Composable
private fun MonitorCard(item: JSONObject, computer: String, modifier: Modifier, onEdit: ((JSONObject) -> Unit)?, onCancel: (() -> Unit)?) {
    val p = wonderPalette()
    val status = item.optString("status")
    val action = item.optString("action")
    val claude = item.optString("mode") == "claude"
    val remaining = if (item.isNull("remaining")) null else item.optInt("remaining")
    val subjects = item.optJSONArray("sessions") ?: JSONArray()
    val names = (0 until subjects.length()).mapNotNull { subjects.optJSONObject(it)?.optString("name") }.filter { it.isNotBlank() }
    val (statusText, statusTint, statusIcon) = when (status) {
        "watching" -> Triple(if (action == "nudge") (if (item.optBoolean("paused")) "Paused" else "Keeping it working") else "Watching", p.accent, WonderIcons.Visibility)
        "countdown" -> Triple(when (action) { "sleep" -> "Sleeping in ${remaining ?: 0} s"; "command" -> "Running in ${remaining ?: 0} s"; else -> "Notifying" }, Color(0xFFE8831E), WonderIcons.HourglassBottom)
        "running" -> Triple("Doing it now", Color(0xFFE8831E), WonderIcons.Bolt)
        "completed" -> Triple("Done", p.success, WonderIcons.CheckCircle)
        "failed" -> Triple("Couldn't finish", p.danger, WonderIcons.Error)
        "cancelled" -> Triple("Stopped", p.secondaryText, WonderIcons.Close)
        else -> Triple(status.replaceFirstChar { it.uppercase() }, p.secondaryText, WonderIcons.Info)
    }
    val what = (if (claude) "Watching " + (names.ifEmpty { listOf("${subjects.length()} sessions") }.joinToString(", ")) else "Command " + (names.firstOrNull() ?: "")) +
        " → " + when (action) { "sleep" -> "sleep $computer"; "command" -> "run a command"; "nudge" -> "say “${item.optString("message").take(40)}…” (sent ${item.optInt("nudges")}${if (item.optInt("max_nudges") == 0) ", no limit" else " of ${item.optInt("max_nudges")} each"})"; else -> "notify" }
    Column(modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(32.dp).clip(RoundedCornerShape(9.dp)).background(statusTint.copy(alpha = .16f)), contentAlignment = Alignment.Center) {
                Icon(statusIcon, null, Modifier.size(18.dp), tint = statusTint)
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(statusText, style = MaterialTheme.typography.titleSmall, color = statusTint, fontWeight = FontWeight.SemiBold)
                Text(what, style = MaterialTheme.typography.bodySmall, color = p.secondaryText, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (onCancel != null && (status == "watching" || status == "countdown"))
                WButton(if (status == "countdown") "Cancel" else "Stop", onCancel, kind = if (status == "countdown") ButtonKind.Primary else ButtonKind.Plain)
        }
        if (action == "nudge") {
            val log = item.optJSONArray("log") ?: JSONArray()
            val reason = item.optJSONObject("result")?.optString("reason").orEmpty()
            if (reason.isNotBlank()) Text(reason, style = MaterialTheme.typography.bodySmall, color = p.secondaryText)
            for (i in maxOf(0, log.length() - 3) until log.length()) {
                val l = log.optJSONObject(i) ?: continue
                Text("#${l.optInt("n")} ${java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(l.optLong("t") * 1000))} · ${l.optString("session")}",
                    style = MaterialTheme.typography.labelSmall, color = p.secondaryText, maxLines = 1)
            }
            if (status == "watching" && onEdit != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WButton("Send to all now", { onEdit(JSONObject().put("send_now", true)) })
                WButton(if (item.optBoolean("paused")) "Resume" else "Pause", { onEdit(JSONObject().put("paused", !item.optBoolean("paused"))) })
                if (item.optInt("max_nudges") > 0) WButton("+10 more", { onEdit(JSONObject().put("max_nudges", item.optInt("max_nudges") + 10)) })
            }
        }
        if (status == "countdown" && remaining != null)
            LinearProgressIndicator(progress = { (remaining / 30f).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)), color = Color(0xFFE8831E), trackColor = p.panelBorder)
        // Each session and what Ripple thinks it is doing.
        if (subjects.length() > 0) Row(Modifier.scrollRow(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (i in 0 until subjects.length()) {
                val s = subjects.optJSONObject(i) ?: continue
                val st = s.optString("status")
                val done = listOf("finished", "succeeded", "limit").any { it in st.lowercase() }
                Row(Modifier.clip(RoundedCornerShape(10.dp)).background(if (done) p.success.copy(alpha = .14f) else p.window.copy(alpha = .7f)).padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(if (done) p.success else p.accent))
                    Spacer(Modifier.width(6.dp))
                    Text(s.optString("name") + if (st.isNotBlank()) ": $st" else "", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                }
            }
        }
    }
}
