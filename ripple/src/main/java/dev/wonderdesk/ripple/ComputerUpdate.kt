package dev.wonderdesk.ripple

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.wonderdesk.ripple.net.Native
import dev.wonderdesk.shared.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Updates Ripple on a computer from the phone and comes back to it. The computer downloads the new version, tries it out and then switches
 * to it in place, so programs in the terminals keep running; if anything is wrong it stays on (or goes back to) the version it has.
 */
object ComputerUpdate {
    enum class Phase { IDLE, RUNNING, DONE, FAILED, OLD }
    class Step(val text: String, val at: Long)
    class Run(val fp: String) {
        val steps = mutableStateListOf<Step>()
        var phase by mutableStateOf(Phase.IDLE)
        var result by mutableStateOf("")
        val started = System.currentTimeMillis()
        internal fun say(s: String) { Ripple.main.post { if (steps.lastOrNull()?.text != s) steps += Step(s, System.currentTimeMillis()) } }
        internal fun end(p: Phase, s: String) { Ripple.main.post { result = s; phase = p } }
    }
    /** Runs on after the screen is left; opening it again shows the same one. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val runs = mutableStateMapOf<String, Run>()
    /** Newer versions found on GitHub by the computers themselves: fp to version ("" when the computer is too old to say). */
    val ready = mutableStateMapOf<String, String>()
    private val asked = HashMap<String, Long>()

    private fun version(link: Link) = link.computer.json.optString("version")

    /** Asks the computer (at most every six hours) whether there is a newer Ripple for it. */
    fun check(link: Link) {
        val fp = link.computer.fp
        val now = System.currentTimeMillis()
        synchronized(asked) { if (now - (asked[fp] ?: 0L) < 6 * 3600_000L) return; asked[fp] = now }
        scope.launch {
            val found = try {
                val r = last(link, JSONObject().put("op", "update").put("check", true)) {}
                if (r.optBoolean("newer")) r.optString("to") else null
            } catch (e: Exception) {
                if (e.message?.contains("unknown request") == true) "" else { synchronized(asked) { asked.remove(fp) }; null }
            }
            Ripple.main.post { if (found == null) ready.remove(fp) else ready[fp] = found }
        }
    }

    /** Sends a request that answers with several lines; returns the last one, or null when the connection closed first. */
    private fun last(link: Link, req: JSONObject, onStep: (String) -> Unit): JSONObject {
        val h = link.handle; if (h == 0L) throw RuntimeException("Not connected to ${link.computer.name}")
        val s = Native.open(h, req.toString())
        try {
            var v: JSONObject? = JSONObject(Native.streamReply(s))
            while (v != null) {
                if (v.has("error")) throw RuntimeException(v.optString("error"))
                if (!v.has("step")) return v
                onStep(v.optString("step"))
                v = Native.read(s)?.takeIf { it.isNotEmpty() && it[0] == Native.KIND_JSON }?.let { JSONObject(String(it, 1, it.size - 1)) }
            }
            return JSONObject().put("closed", true)
        } finally { runCatching { Native.closeStream(s) } }
    }

    /** Waits until the computer answers as another version than [old] (or exactly [want]). Returns the version, or null in time. */
    private fun comeBack(link: Link, old: String, want: String?, seconds: Int): Pair<String, Int>? {
        val end = System.currentTimeMillis() + seconds * 1000L
        while (System.currentTimeMillis() < end) {
            Thread.sleep(700)
            link.retrySoon()
            val r = runCatching { link.request(JSONObject().put("op", "info")) }.getOrNull() ?: continue
            val now = r.optJSONObject("computer")?.optString("version").orEmpty()
            if (now.isNotEmpty() && (if (want != null) now == want else now != old)) return now to (r.optJSONArray("sessions")?.length() ?: 0)
        }
        return null
    }

    fun start(link: Link) {
        val fp = link.computer.fp; val name = link.computer.name
        if (runs[fp]?.phase == Phase.RUNNING) return
        val run = Run(fp).also { it.phase = Phase.RUNNING; runs[fp] = it }
        scope.launch {
            val old = version(link)
            try {
                run.say("Asking $name (Ripple $old)")
                val r = last(link, JSONObject().put("op", "update")) { run.say(it) }
                if (!r.optBoolean("closed") && !r.optBoolean("switching")) { found(fp); run.end(Phase.DONE, "$name already has the newest Ripple, ${r.optString("from", old)}."); return@launch }
                val to = r.optString("to").ifEmpty { null }
                run.say("Switching to Ripple ${to ?: "the new version"}. Programs in the terminals keep running")
                val back = comeBack(link, old, to, 90)
                if (back == null) run.end(Phase.FAILED, "$name hasn't answered as the new version yet. Ripple keeps trying to connect; if it stays on $old, it went back to that by itself.")
                else { found(fp); run.say("Connected again"); run.end(Phase.DONE, "$name now runs Ripple ${back.first}. " + (if (back.second == 1) "1 session is" else "${back.second} sessions are") + " still open.") }
            } catch (e: Exception) {
                if (e.message?.contains("unknown request") == true) run.end(Phase.OLD, old) else run.end(Phase.FAILED, friendlyError(e.message, name))
            }
        }
    }

    /** For a Ripple from before it could switch in place: updates and restarts it, which stops what runs in the terminals. Asked for separately. */
    fun startOld(c: Context, link: Link) {
        val fp = link.computer.fp; val name = link.computer.name
        val run = Run(fp).also { it.phase = Phase.RUNNING; runs[fp] = it }
        scope.launch {
            val old = version(link)
            try {
                run.say("Telling $name to download the newest Ripple and restart it")
                FolderSync.updateComputer(c, fp)
                run.say("Waiting for $name to come back as a newer version (it was $old)")
                val back = comeBack(link, old, null, 180)
                if (back == null) run.end(Phase.FAILED, "$name still answers as Ripple $old, or not at all. There may be no newer version yet, or the download failed. On the computer, ripple update says more.")
                else { found(fp); run.end(Phase.DONE, "$name now runs Ripple ${back.first}. From this version on, updates keep your programs running.") }
            } catch (e: Exception) { run.end(Phase.FAILED, friendlyError(e.message, name)) }
        }
    }

    private fun found(fp: String) { Ripple.main.post { ready.remove(fp) } }
}

@Composable
fun ComputerUpdateDialog(link: Link, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val p = wonderPalette()
    val name = link.computer.name
    val run = ComputerUpdate.runs[link.computer.fp]
    LaunchedEffect(Unit) { if (run == null || run.phase != ComputerUpdate.Phase.RUNNING) ComputerUpdate.start(link) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(500); now = System.currentTimeMillis() } }
    val phase = run?.phase ?: ComputerUpdate.Phase.RUNNING
    WonderDialog(onDismissRequest = onDismiss, title = { Text("Ripple on $name") }, confirmButton = {
        when (phase) {
            ComputerUpdate.Phase.OLD -> WButton("Update and restart", { ComputerUpdate.startOld(context, link) }, kind = ButtonKind.Danger)
            ComputerUpdate.Phase.FAILED -> WButton("Try again", { ComputerUpdate.start(link) }, kind = ButtonKind.Primary)
            ComputerUpdate.Phase.RUNNING -> WButton("Hide", onDismiss)
            else -> WButton("Done", onDismiss, kind = ButtonKind.Primary)
        }
    }, dismissButton = if (phase == ComputerUpdate.Phase.OLD || phase == ComputerUpdate.Phase.FAILED) ({ WButton("Not now", onDismiss, kind = ButtonKind.Plain) }) else null, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val scroll = rememberScrollState()
        LaunchedEffect(run?.steps?.size) { scroll.animateScrollTo(Int.MAX_VALUE) }
        Column(Modifier.fillMaxWidth().heightIn(max = 300.dp).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val steps = run?.steps.orEmpty()
            steps.forEachIndexed { i, s ->
                val end = steps.getOrNull(i + 1)?.at ?: if (phase == ComputerUpdate.Phase.RUNNING) now else s.at
                val busy = i == steps.lastIndex && phase == ComputerUpdate.Phase.RUNNING
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(s.text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = if (busy) p.text else p.secondaryText)
                    Spacer(Modifier.width(10.dp))
                    Text("%.1f s".format((end - s.at).coerceAtLeast(0) / 1000.0), style = MaterialTheme.typography.bodySmall, color = p.secondaryText)
                }
            }
        }
            if (phase == ComputerUpdate.Phase.RUNNING) AquaProgress(null, Modifier.fillMaxWidth())
            if (phase == ComputerUpdate.Phase.OLD) Text("$name has Ripple ${run?.result}, which can't update while running. This one time Ripple has to restart there: the terminals come back, but programs running in them stop. After this, updates keep them running.", style = MaterialTheme.typography.bodyMedium)
            else if (run != null && run.result.isNotEmpty() && phase != ComputerUpdate.Phase.RUNNING) Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(if (phase == ComputerUpdate.Phase.DONE) WonderIcons.Check else WonderIcons.Warning, null, tint = if (phase == ComputerUpdate.Phase.DONE) p.accent else p.warning)
                Spacer(Modifier.width(10.dp))
                Text(run.result, style = MaterialTheme.typography.bodyMedium)
            }
        }
    })
}
