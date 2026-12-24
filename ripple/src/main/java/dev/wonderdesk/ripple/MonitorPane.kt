package dev.wonderdesk.ripple

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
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
private val CLAUDE_TINT = Color(0xFFD9772B)
private val COMMAND_TINT = Color(0xFF2E9E44)
private val SLEEP_TINT = Color(0xFF5B5FD6)
private val NOTIFY_TINT = Color(0xFF1E7FE8)

private class Watch(val session: SessionInfo, val state: String, val done: JSONObject?, val keep: JSONObject?, val label: String)

/** What Claude is doing, in words, with a colour. */
private fun stateWords(s: String): Pair<String, Color> = when (s) {
    "working" -> "Working" to Color(0xFF1E7FE8)
    "ready" -> "Finished, waiting for you" to Color(0xFF2E9E44)
    "typing" -> "You are writing to it" to Color(0xFF8A5CD6)
    "background" -> "Waiting for its background work" to Color(0xFF1E7FE8)
    "limit" -> "At a usage limit" to Color(0xFFE8831E)
    "asking" -> "Needs an answer from you" to Color(0xFFE8831E)
    else -> "" to Color(0xFF7A7F87)
}

private fun looksLikeClaude(s: SessionInfo) = listOf(s.program, s.title, s.name).any { "claude" in it.lowercase() }

/**
 * Watches that run on the computer, not the phone: "when Claude finishes in these sessions" or "when this command finishes",
 * then notify, put the computer to sleep or run a command. They keep going when the phone disconnects.
 */
@Composable
fun RippleMonitorPane(link: Link, sessions: List<SessionInfo>, connected: Boolean, usage: Usage?, showStats: () -> Unit) {
    val p = wonderPalette()
    val toast = LocalToast.current
    val context = androidx.compose.ui.platform.LocalContext.current
    var mode by remember { mutableStateOf("claude") }               // claude or exit_success
    var selected by remember { mutableStateOf(setOf<Int>()) }
    var condition by remember { mutableStateOf("all") }
    var action by remember { mutableStateOf("notify") }
    var command by remember { mutableStateOf("") }
    var runCommand by remember { mutableStateOf("") }
    var message by remember { mutableStateOf(Store.keepWords(context) ?: DEFAULT_WORDS) }
    var maxNudges by remember { mutableStateOf(Store.keepTimes(context)) }
    var hours by remember { mutableStateOf(0) }
    var cwd by remember(link) { mutableStateOf(link.computer.home) }
    var items by remember { mutableStateOf<List<JSONObject>?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var starting by remember { mutableStateOf(false) }
    var showEarlier by remember { mutableStateOf(false) }
    // Which sessions run Claude and how each is doing, from the computer (null: an older Ripple there, which doesn't say).
    var states by remember { mutableStateOf<Map<Int, String>?>(null) }
    var more by rememberSaveable { mutableStateOf(false) }
    var tuning by rememberSaveable { mutableStateOf(false) }
    fun takeList(obj: JSONObject) {
        val list = obj.optJSONArray("monitors") ?: JSONArray()
        items = (0 until list.length()).mapNotNull { list.optJSONObject(it) }.sortedByDescending { it.optLong("created") }
        states = obj.optJSONObject("states")?.let { o -> o.keys().asSequence().mapNotNull { k -> k.toIntOrNull()?.let { it to o.optString(k) } }.toMap() }
    }
    val scope = rememberCoroutineScope()
    val claudeSessions = sessions.filter(::looksLikeClaude)
    // The terminal's keyboard has no business over this form; fields bring it back when tapped.
    val view = androidx.compose.ui.platform.LocalView.current
    LaunchedEffect(Unit) { view.context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(view.windowToken, 0) }
    // The Claude sessions are picked for you the first time; you can change it.
    LaunchedEffect(sessions.map { it.id }) {
        if (selected.isEmpty() && claudeSessions.isNotEmpty()) selected = claudeSessions.map { it.id }.toSet()
        selected = selected.filter { id -> sessions.any { it.id == id } }.toSet()
    }
    fun refreshList() = scope.launch {
        withContext(Dispatchers.IO) { link.ask(JSONObject().put("op", "monitor_list")) }.onSuccess { obj ->
            takeList(obj)
        }
    }
    // Only while you can see it: a screen left open keeps running in the background otherwise, asking every few seconds.
    val resumed = rememberIsResumed()
    LaunchedEffect(link, connected, resumed) {
        if (!connected || !resumed) return@LaunchedEffect
        while (isActive) {
            val r = withContext(Dispatchers.IO) { link.ask(JSONObject().put("op", "monitor_list")) }
            r.onSuccess { takeList(it) }.onFailure { if (items == null) items = emptyList() }
            // Faster while something is counting down, so the seconds tick smoothly.
            delay(if (items.orEmpty().any { it.optString("status") == "countdown" }) 1000 else 3000)
        }
    }

    // Sending words only makes sense for Claude, so switching to a command watch picks something else.
    LaunchedEffect(mode) { if (mode != "claude" && action == "nudge") action = "notify" }
    val ready = connected && when (mode) {
        "claude" -> selected.isNotEmpty()
        else -> runCommand.isNotBlank()
    } && (action != "command" || command.isNotBlank()) && (action != "nudge" || message.isNotBlank())
    val summary = buildString {
        append("When ")
        if (mode == "claude") {
            val n = selected.size
            append(when {
                n == 0 -> "Claude finishes"
                n == 1 -> "Claude finishes in ${sessions.find { it.id in selected }?.name ?: "1 session"}"
                condition == "all" -> "Claude finishes in all $n sessions"
                else -> "Claude finishes in any of $n sessions"
            })
        } else append(if (runCommand.isBlank()) "the command finishes" else "“${runCommand.trim()}” finishes without errors")
        append(", ")
        append(when (action) {
            "nudge" -> "type your words to each selected session so it keeps working (${if (maxNudges == 0) "until you stop it" else "up to $maxNudges times each"}${if (hours > 0) ", for ${hours} h" else ""})"
            "sleep" -> "put ${link.computer.name} to sleep"
            "command" -> if (command.isBlank()) "run a command" else "run “${command.trim()}”"
            else -> "send a notification to this phone"
        })
        append(".")
    }
    fun start() {
        starting = true
        val request = JSONObject().put("op", "monitor_start").put("sessions", JSONArray(if (mode == "claude") selected.toList() else emptyList<Int>()))
            .put("mode", mode).put("condition", condition).put("action", action).put("command", command.trim())
            .put("run_command", if (mode == "exit_success") runCommand.trim() else "").put("cwd", cwd)
            .put("message", message.trim()).put("max_nudges", maxNudges).put("until_hours", hours)
        scope.launch {
            val result = withContext(Dispatchers.IO) { link.ask(request) }
            starting = false
            result.onSuccess { toast("Watching. It keeps going even if this phone disconnects"); if (mode == "exit_success") runCommand = ""; refreshList() }
                .onFailure { toast(friendlyError(it.message, link.computer.name)) }
        }
    }

    fun edit(id: Int, body: JSONObject) = scope.launch {
        val r = withContext(Dispatchers.IO) { link.ask(body.put("op", "monitor_edit").put("id", id)) }
        r.onFailure { toast(friendlyError(it.message, link.computer.name)) }; refreshList()
    }
    val list = items.orEmpty()
    fun only(item: JSONObject): Int? = item.optJSONArray("sessions")?.takeIf { it.length() == 1 }?.optJSONObject(0)?.optInt("id")
    val live = list.filter { it.optString("status") in setOf("watching", "countdown", "running") && it.optString("mode") == "claude" }
    val watches = sessions.filter { states?.containsKey(it.id) ?: looksLikeClaude(it) }.map { s ->
        val done = live.firstOrNull { only(it) == s.id && it.optString("action") == "notify" }; val keep = live.firstOrNull { only(it) == s.id && it.optString("action") == "nudge" }
        Watch(s, states?.get(s.id).orEmpty(), done, keep, (keep ?: done)?.optJSONArray("sessions")?.optJSONObject(0)?.optString("status").orEmpty())
    }
    val simple = watches.flatMap { listOfNotNull(it.done?.optInt("id"), it.keep?.optInt("id")) }.toSet()
    /** One switch: turns a watch for one session on or off. Shown at once, put back if the computer says no. */
    var busy by remember { mutableStateOf(setOf<String>()) }
    fun flip(w: Watch, what: String, on: Boolean) {
        val k = "${w.session.id}$what"; busy = busy + k
        scope.launch {
            val old = if (what == "nudge") w.keep else w.done
            val r = withContext(Dispatchers.IO) {
                if (on) link.ask(JSONObject().put("op", "monitor_start").put("sessions", JSONArray(listOf(w.session.id))).put("mode", "claude").put("condition", "all").put("action", what)
                    .put("message", message.trim().ifBlank { DEFAULT_WORDS }).put("max_nudges", maxNudges).put("until_hours", hours).put("cwd", cwd))
                else link.ask(JSONObject().put("op", "monitor_cancel").put("id", old?.optInt("id") ?: 0))
            }
            r.onFailure { toast(friendlyError(it.message, link.computer.name)) }
            withContext(Dispatchers.IO) { link.ask(JSONObject().put("op", "monitor_list")) }.onSuccess { takeList(it) }
            busy = busy - k
        }
    }
    /** New words or limits also count for the sessions already being kept going. */
    fun retune() {
        Store.setKeep(context, message, maxNudges)
        watches.mapNotNull { it.keep }.forEach { k -> edit(k.optInt("id"), JSONObject().put("message", message.trim()).put("max_nudges", maxNudges).put("until_hours", hours)) }
    }
    val active = list.filter { it.optString("status") in setOf("watching", "countdown", "running") && it.optInt("id") !in simple }
    val earlier = list.filter { it !in active }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {

        Panel(title = "Claude", footer = if (watches.isEmpty()) null else "Works on ${link.computer.name} itself, also when this phone is off. Nothing is ever typed while you are writing or within a minute of your last key.") {
            if (watches.isEmpty()) Text(if (!connected) "Connect to ${link.computer.name} to see its sessions." else if (items == null) "Looking at the sessions…" else "Claude isn't running in any session. Start it in one and it shows up here.",
                Modifier.panelItem(0, 1).padding(16.dp), style = MaterialTheme.typography.bodyMedium, color = p.secondaryText)
            watches.forEachIndexed { i, w ->
                Column(Modifier.panelItem(i, watches.size).padding(horizontal = 14.dp, vertical = 10.dp)) {
                    val (words, tint) = stateWords(w.state)
                    Text(w.session.name.ifBlank { "Session ${w.session.id}" }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (words.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(tint)); Spacer(Modifier.width(7.dp))
                        Text(words, style = MaterialTheme.typography.bodyMedium, color = p.secondaryText)
                    }
                    WatchSwitch("Tell me when it's done", "One notification, then this turns itself off", w.done != null, "${w.session.id}notify" in busy, connected) { flip(w, "notify", it) }
                    val times = w.keep?.optInt("nudges") ?: 0
                    WatchSwitch("Keep it going", when {
                        w.keep == null -> "Tells it to carry on whenever it stops"
                        w.keep.optBoolean("paused") -> "Paused"
                        else -> listOf(w.label, if (times == 0) "" else if (times == 1) "sent once" else "sent $times times").filter { it.isNotBlank() }.joinToString(" · ")
                    }, w.keep != null, "${w.session.id}nudge" in busy, connected) { flip(w, "nudge", it) }
                }
                if (i < watches.lastIndex) PanelDivider(0.dp)
            }
        }
        if (watches.isNotEmpty()) Panel {
            Row(Modifier.panelItem(0, 1).fillMaxWidth().clickable { if (tuning) retune(); tuning = !tuning }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("What “Keep it going” says", style = MaterialTheme.typography.titleSmall)
                    if (!tuning) Text(when (message) { DEFAULT_WORDS -> "Polish it"; TEST_WORDS -> "Test everything"; CONTINUE_WORDS -> "Just continue"; else -> message } + if (maxNudges == 0) ", as often as it takes" else ", at most $maxNudges times",
                        style = MaterialTheme.typography.bodySmall, color = p.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(if (tuning) "Done" else "Change", color = p.accent, style = MaterialTheme.typography.labelLarge)
            }
            if (tuning) Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.scrollRow(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Chip("Polish it", message == DEFAULT_WORDS, { message = DEFAULT_WORDS; retune() })
                    Chip("Test everything", message == TEST_WORDS, { message = TEST_WORDS; retune() })
                    Chip("Just continue", message == CONTINUE_WORDS, { message = CONTINUE_WORDS; retune() })
                }
                Field(message, { message = it.take(2000) }, "In your own words", singleLine = false, minLines = 3)
                Row(Modifier.scrollRow(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("At most", style = MaterialTheme.typography.bodyMedium, color = p.secondaryText)
                    for (n in listOf(3, 10, 20, 50)) Chip("$n times", maxNudges == n, { maxNudges = n; retune() })
                    Chip("No limit", maxNudges == 0, { maxNudges = 0; retune() })
                }
                Row(Modifier.scrollRow(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("For", style = MaterialTheme.typography.bodyMedium, color = p.secondaryText)
                    Chip("Any time", hours == 0, { hours = 0; retune() })
                    for (h in listOf(1, 3, 6, 12)) Chip("$h h", hours == h, { hours = h; retune() })
                }
                Text("It waits at questions and usage limits, and stops when it is ignored three times.", style = MaterialTheme.typography.bodySmall, color = p.secondaryText)
            }
        }

        // What is being watched right now comes first: a countdown is something you may want to stop.
        if (active.isNotEmpty()) Panel(title = "Also watching") {
            active.forEachIndexed { i, item ->
                MonitorCard(item, link.computer.name, Modifier.panelItem(i, active.size), onEdit = { body -> edit(item.optInt("id"), body) }) {
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { link.ask(JSONObject().put("op", "monitor_cancel").put("id", item.optInt("id"))) }
                        toast(r.fold({ "Stopped" }, { friendlyError(it.message, link.computer.name) })); refreshList()
                    }
                }
                if (i < active.lastIndex) PanelDivider(0.dp)
            }
        }

        WButton(if (more) "Hide the other options" else "More: sleep or run something afterwards", { more = !more }, Modifier.fillMaxWidth(), kind = ButtonKind.Plain)
        if (more) Panel(title = "When something finishes", footer = "Runs on ${link.computer.name}, so it keeps watching when this phone is off or away. Claude is judged from its screen, so now and then it may guess wrong.") {
            Column(Modifier.panelItem(0, 1).padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                StepTitle(1, "Watch for")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChoiceTile("Claude finishes", "Replies, or stops at a usage limit", WonderIcons.Lightbulb, CLAUDE_TINT, mode == "claude", Modifier.weight(1f)) { mode = "claude" }
                    ChoiceTile("A command finishes", "Starts it now and waits for it to end", WonderIcons.Code, COMMAND_TINT, mode == "exit_success", Modifier.weight(1f)) { mode = "exit_success" }
                }

                StepTitle(2, if (mode == "claude") "In which sessions" else "Which command")
                if (mode == "claude") {
                    if (sessions.isEmpty()) Text("No sessions are open on ${link.computer.name}. Start Claude in a session, then come back here.", style = MaterialTheme.typography.bodyMedium, color = p.secondaryText)
                    else {
                        val ordered = sessions.sortedByDescending(::looksLikeClaude)
                        Column(Modifier.clip(RoundedCornerShape(12.dp)).border(1.dp, p.panelBorder, RoundedCornerShape(12.dp))) {
                            ordered.forEachIndexed { i, s ->
                                val on = s.id in selected
                                Row(Modifier.fillMaxWidth().background(if (on) p.accent.copy(alpha = .10f) else Color.Transparent)
                                    .clickable { selected = if (on) selected - s.id else selected + s.id }.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Tick(on)
                                    Spacer(Modifier.width(12.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(s.name.ifBlank { "Session ${s.id}" }, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(listOf(s.program, s.cwd.replaceFirst(link.computer.home, "~")).filter { it.isNotBlank() }.joinToString(" · "),
                                            style = MaterialTheme.typography.bodySmall, color = p.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    if (looksLikeClaude(s)) Badge("Claude", CLAUDE_TINT)
                                }
                                if (i < ordered.lastIndex) Box(Modifier.fillMaxWidth().height(1.dp).background(p.separator))
                            }
                        }
                        Row(Modifier.scrollRow(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (claudeSessions.isNotEmpty() && claudeSessions.size < sessions.size) Chip("Just Claude", selected == claudeSessions.map { it.id }.toSet(), { selected = claudeSessions.map { it.id }.toSet() })
                            Chip("All", selected.size == sessions.size, { selected = sessions.map { it.id }.toSet() })
                            Chip("None", selected.isEmpty(), { selected = emptySet() })
                        }
                        AnimatedVisibility(selected.size > 1) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("Act when", style = MaterialTheme.typography.bodyMedium, color = p.secondaryText)
                                Chip("all are done", condition == "all", { condition = "all" })
                                Chip("any is done", condition == "any", { condition = "any" })
                            }
                        }
                    }
                } else {
                    Field(runCommand, { runCommand = it }, "Command, like ./build.sh or cargo test")
                    Field(cwd, { cwd = it }, "In folder")
                    Text("It opens in a new session you can watch, and counts as finished when it ends without an error.", style = MaterialTheme.typography.bodySmall, color = p.secondaryText)
                }

                StepTitle(3, "Then")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChoiceTile("Notify me", "On this phone", WonderIcons.Notifications, NOTIFY_TINT, action == "notify", Modifier.weight(1f)) { action = "notify" }
                    ChoiceTile("Sleep", "Put ${link.computer.name} to sleep", WonderIcons.Bedtime, SLEEP_TINT, action == "sleep", Modifier.weight(1f)) { action = "sleep" }
                    ChoiceTile("Run", "A command of yours", WonderIcons.PlayArrow, COMMAND_TINT, action == "command", Modifier.weight(1f)) { action = "command" }
                }
                if (action == "command") Field(command, { command = it }, "Command to run, like systemctl poweroff")
                if (action == "sleep" || action == "command") Text("You get 30 seconds to cancel first, from here or the notification.", style = MaterialTheme.typography.bodySmall, color = p.secondaryText)

                // The whole thing in one plain sentence before you start it.
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(p.accent.copy(alpha = .08f)).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(WonderIcons.Visibility, null, Modifier.size(20.dp), tint = p.accent)
                    Spacer(Modifier.width(10.dp))
                    Text(summary, style = MaterialTheme.typography.bodyMedium)
                }
                WButton(if (starting) "Starting…" else "Start watching", { if (action == "notify") start() else confirm = true }, Modifier.fillMaxWidth(),
                    icon = WonderIcons.Visibility, kind = ButtonKind.Primary, enabled = ready && !starting)
                if (!connected) Text("Connect to ${link.computer.name} to start a monitor.", style = MaterialTheme.typography.bodySmall, color = p.secondaryText)
            }
        }

        if (more && earlier.isNotEmpty()) Panel(title = "Earlier", trailing = {
            Text(if (showEarlier) "Hide" else "Show ${earlier.size}", Modifier.clickable { showEarlier = !showEarlier }.padding(6.dp), color = p.accent, style = MaterialTheme.typography.labelLarge)
        }) {
            if (showEarlier) earlier.take(10).let { shown ->
                shown.forEachIndexed { i, item ->
                    MonitorCard(item, link.computer.name, Modifier.panelItem(i, shown.size), onEdit = null, onCancel = null)
                    if (i < shown.lastIndex) PanelDivider(0.dp)
                }
            }
        }
        if (items == null && connected) LoadingStatus("Asking ${link.computer.name} what it is watching…", compact = true)
    }

    if (confirm) {
        val what = if (action == "sleep") "${link.computer.name} goes to sleep" else "this runs on ${link.computer.name}:\n${command.trim()}"
        ConfirmDialog("Start this monitor?", "$summary\n\nWhen it happens you get 30 seconds to cancel, then $what" +
            (if (mode == "claude") "\n\nClaude is judged from its screen, so it can occasionally be wrong." else ""),
            "Start", { confirm = false; start() }, { confirm = false }, danger = true)
    }
}

/** A switch with room for how it is going. */
@Composable
private fun WatchSwitch(title: String, detail: String, on: Boolean, busy: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val p = wonderPalette()
    // Moves the moment it is touched; the computer's answer follows.
    var shown by remember { mutableStateOf(on) }
    LaunchedEffect(on, busy) { if (!busy) shown = on }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(enabled = enabled && !busy) { shown = !shown; onChange(shown) }.padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = p.text)
            if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall, color = p.secondaryText, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        androidx.compose.material3.Switch(shown, { shown = it; onChange(it) }, enabled = enabled && !busy,
            colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = if (p.look == WonderLook.AQUA) Color(0xFF34C759) else p.accent, checkedThumbColor = Color.White))
    }
}

@Composable
private fun StepTitle(n: Int, text: String) {
    val p = wonderPalette()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(22.dp).clip(CircleShape).background(p.accent), contentAlignment = Alignment.Center) {
            Text("$n", color = p.onAccent, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    }
}

/** A big tappable option with an icon, like a radio button you can't miss. */
@Composable
private fun ChoiceTile(title: String, detail: String, icon: ImageVector, tint: Color, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val p = wonderPalette()
    Column(modifier.clip(RoundedCornerShape(14.dp)).background(if (on) tint.copy(alpha = .14f) else p.window.copy(alpha = .6f))
        .border(if (on) 2.dp else 1.dp, if (on) tint else p.panelBorder, RoundedCornerShape(14.dp)).clickable(onClick = onClick)
        .padding(10.dp).animateContentSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(30.dp).clip(RoundedCornerShape(9.dp)).background(tint), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(18.dp), tint = Color.White)
        }
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = if (on) FontWeight.SemiBold else null, maxLines = 2)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = p.secondaryText, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Tick(on: Boolean) {
    val p = wonderPalette()
    Box(Modifier.size(24.dp).clip(CircleShape).background(if (on) p.accent else Color.Transparent).border(2.dp, if (on) p.accent else p.panelBorder, CircleShape),
        contentAlignment = Alignment.Center) { if (on) Icon(WonderIcons.Check, null, Modifier.size(15.dp), tint = p.onAccent) }
}

@Composable
private fun Badge(text: String, tint: Color) {
    Text(text, Modifier.clip(RoundedCornerShape(8.dp)).background(tint.copy(alpha = .15f)).padding(horizontal = 7.dp, vertical = 2.dp),
        color = tint, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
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
    val what = (if (claude) "Claude in " + (names.ifEmpty { listOf("${subjects.length()} sessions") }.joinToString(", ")) else "Command " + (names.firstOrNull() ?: "")) +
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
