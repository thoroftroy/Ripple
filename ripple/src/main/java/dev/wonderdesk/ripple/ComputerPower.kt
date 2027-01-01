package dev.wonderdesk.ripple

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.wonderdesk.shared.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import dev.wonderdesk.ripple.net.Native
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/** How busy the computer is, from the daemon's `stats` request. */
data class Usage(
    val cpu: Int, val cores: Int, val memUsed: Long, val memTotal: Long, val swapUsed: Long, val swapTotal: Long,
    val gpu: Int?, val temp: Int?, val down: Long, val up: Long, val diskFree: Long, val diskTotal: Long,
    val load: Double, val uptime: Long,
) {
    val memPct get() = if (memTotal > 0) (memUsed * 100 / memTotal).toInt() else 0

    /** One short line for the top bar. */
    fun line(): String = buildList {
        add("CPU $cpu%")
        add("RAM $memPct%")
        gpu?.let { add("GPU $it%") }
        temp?.let { add("$it°C") }
    }.joinToString(" · ")

    companion object {
        fun from(o: JSONObject) = Usage(
            o.optInt("cpu"), o.optInt("cores", 1), o.optLong("mem_used"), o.optLong("mem_total"), o.optLong("swap_used"), o.optLong("swap_total"),
            if (o.isNull("gpu") || !o.has("gpu")) null else o.optInt("gpu"),
            if (o.isNull("temp") || !o.has("temp")) null else o.optInt("temp"),
            o.optLong("net_down"), o.optLong("net_up"), o.optLong("disk_free"), o.optLong("disk_total"),
            o.optJSONArray("load")?.optDouble(0, 0.0) ?: 0.0, o.optLong("uptime"),
        )
    }
}

/** A transfer rate in a few characters: 58K, 1.2M. */
fun rate(n: Long): String = when { n >= 1L shl 20 -> "%.1fM".format(n / (1L shl 20).toDouble()); n >= 1L shl 10 -> "${n shr 10}K"; else -> "${n}B" }

fun bytes(n: Long): String = when {
    n >= 1L shl 30 -> "%.1f GB".format(n / (1L shl 30).toDouble())
    n >= 1L shl 20 -> "%.0f MB".format(n / (1L shl 20).toDouble())
    n >= 1L shl 10 -> "%.0f KB".format(n / 1024.0)
    else -> "$n B"
}

private fun span(secs: Long): String {
    val d = secs / 86400; val h = secs % 86400 / 3600; val m = secs % 3600 / 60
    return if (d > 0) "${d}d ${h}h" else if (h > 0) "${h}h ${m}m" else "${m}m"
}

/** A slim strip under the toolbar with the computer's load, each figure with a small bar. Tap it for the details. */
@Composable
fun UsageStrip(u: Usage, onClick: () -> Unit) {
    val p = wonderPalette()
    @Composable fun stat(label: String, value: String, pct: Int?) {
        Column(Modifier.padding(horizontal = 7.dp, vertical = 4.dp), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(label, style = androidx.compose.material3.MaterialTheme.typography.labelSmall, color = p.secondaryText)
                Spacer(Modifier.width(4.dp))
                Text(value, style = androidx.compose.material3.MaterialTheme.typography.labelLarge.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), color = p.text)
            }
            if (pct != null) {
                val c = if (pct < 60) androidx.compose.ui.graphics.Color(0xFF34C759) else if (pct < 85) androidx.compose.ui.graphics.Color(0xFFF2A516) else androidx.compose.ui.graphics.Color(0xFFE5483C)
                Box(Modifier.padding(top = 2.dp).width(44.dp).height(3.dp).background(p.panelBorder, androidx.compose.foundation.shape.RoundedCornerShape(2.dp))) {
                    Box(Modifier.fillMaxWidth(pct.coerceIn(2, 100) / 100f).fillMaxHeight().background(c, androidx.compose.foundation.shape.RoundedCornerShape(2.dp)))
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth().background(p.panel).clickable(onClick = onClick).horizontalScroll(androidx.compose.foundation.rememberScrollState()).padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        stat("CPU", "${u.cpu}%", u.cpu)
        stat("RAM", "${u.memPct}%", u.memPct)
        u.gpu?.let { stat("GPU", "$it%", it) }
        u.temp?.let { stat("TEMP", "$it°", (it - 30) * 100 / 60) }
        stat("NET", "↓" + rate(u.down), null)
    }
}

/** What the usage strip shows: figures, or a note that the computer's Ripple is too old to report them. */
data class UsageState(val usage: Usage? = null, val old: Boolean = false, val error: String? = null)

/** Turns a failed request into something a person can act on. */
fun friendlyError(e: String?, computer: String): String =
    if (e != null && e.startsWith("unknown request")) "$computer is running an older Ripple that can't do this yet. It updates itself within hours, or run the installer again to update now."
    else e ?: "Something went wrong"

/** Polls the computer's usage every few seconds, only while the screen is showing and the link is up. */
@Composable
fun rememberUsage(link: Link, connected: Boolean, enabled: Boolean): State<UsageState> {
    val usage = remember(link) { mutableStateOf(UsageState()) }
    val resumed = rememberIsResumed()
    LaunchedEffect(link, connected, enabled, resumed) {
        if (!connected || !enabled || !resumed) return@LaunchedEffect
        while (isActive) {
            val r = withContext(Dispatchers.IO) { runCatching { link.request(JSONObject().put("op", "stats")) } }
            r.onSuccess { o -> usage.value = if (o.has("error")) o.optString("error").let { e -> UsageState(old = e.startsWith("unknown request"), error = e) } else UsageState(Usage.from(o)) }
            r.onFailure { e -> if (e.message?.startsWith("unknown request") == true) usage.value = UsageState(old = true) else if (usage.value.usage == null) usage.value = UsageState(error = e.message ?: "The computer didn't answer") }
            delay(3000)
        }
    }
    return usage
}

@Composable
fun UsageDialog(computerName: String, state: UsageState, onDismiss: () -> Unit) {
    WonderDialog(
        onDismissRequest = onDismiss,
        title = { Text(computerName) },
        text = {
            val u = state.usage
            if (u == null) { if (state.old || state.error != null) Text(if (state.old) friendlyError("unknown request", computerName) else state.error.orEmpty()) else LoadingStatus("Reading $computerName…", Modifier.fillMaxWidth()) }
            else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                fun row(k: String, v: String) = k to v
                listOfNotNull(
                    row("Processor", "${u.cpu}% of ${u.cores} cores"),
                    row("Memory", "${bytes(u.memUsed)} of ${bytes(u.memTotal)} (${u.memPct}%)"),
                    if (u.swapTotal > 0) row("Swap", "${bytes(u.swapUsed)} of ${bytes(u.swapTotal)}") else null,
                    u.gpu?.let { row("Graphics", "$it%") },
                    u.temp?.let { row("Temperature", "$it°C") },
                    row("Network", "↓ ${bytes(u.down)}/s   ↑ ${bytes(u.up)}/s"),
                    row("Disk", "${bytes(u.diskFree)} free of ${bytes(u.diskTotal)}"),
                    row("Load", "%.2f".format(u.load)),
                    row("Up for", span(u.uptime)),
                ).forEach { (k, v) ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.Top) {
                        Text(k, Modifier.padding(end = 14.dp), color = wonderPalette().secondaryText)
                        Text(v, Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.End)
                    }
                }
            }
        },
        confirmButton = { WButton("Done", onDismiss, kind = ButtonKind.Primary) },
    )
}

/**
 * Waking a computer. Two ways, both tried every time:
 * - A wake message on the computer's doorbell relay. A computer in check-in sleep (Ripple for Linux 0.1.37+, after `ripple wake-setup`)
 *   wakes for a moment every few minutes, reads it, and stays awake. Works from any network.
 * - Wake-on-LAN. A magic packet only travels on the computer's own network, so on the home network the phone sends it directly; away from
 *   home it asks any other computer of yours that is awake and connected to send it for it. Instant, but only where it reaches.
 */
object Wake {
    fun send(computer: Computer): String {
        val macs = computer.macs
        val checkin = SleepChoice.current(Ripple.app, computer.fp) * 60L
        val bell = if (computer.hasDoorbell) runCatching { Native.wake(computer.json.toString()) }.getOrElse { it.message ?: "failed" } else "no doorbell"
        val belled = bell.isEmpty()
        if (belled) reconnectAfter(computer, if (checkin > 0) checkin else 120)
        if (macs.isEmpty() && !belled) return "Update Ripple on ${computer.name} and connect once, so this phone can learn how to wake it."
        val direct = if (macs.isEmpty()) 0 else sendDirect(computer, macs)
        // Ask other connected computers to send it on their network too: this is what makes waking work away from home.
        var helpers = 0
        Store.computers(Ripple.app).filter { it.fp != computer.fp }.forEach { other ->
            val link = Ripple.link(other.fp) ?: return@forEach
            if (link.state.value is LinkState.Connected) runCatching {
                val r = link.request(JSONObject().put("op", "wake_others").put("macs", org.json.JSONArray(macs)))
                if (r.optBoolean("ok")) helpers++
            }
        }
        if (belled && checkin > 0) {
            val mins = (checkin + 59) / 60
            return if (helpers > 0) "Asked ${computer.name} to wake up. It checks in every $mins min while asleep (also asked $helpers other computer${if (helpers > 1) "s" else ""} on its network)."
            else "Asked ${computer.name} to wake up. It checks in every $mins min while asleep, so it will be back within $mins min${if (direct > 0) " (sooner if you're on its network)" else ""}."
        }
        return when {
            direct > 0 && helpers > 0 -> "Wake-up sent to ${computer.name}, also from $helpers other computer${if (helpers > 1) "s" else ""}. It can take up to a minute to come back."
            helpers > 0 -> "Asked $helpers other computer${if (helpers > 1) "s" else ""} on its network to wake ${computer.name}. It can take up to a minute."
            direct > 0 -> "Wake-up sent to ${computer.name}. It only works on the computer's own network unless another of your computers is awake and connected to send it. It can take up to a minute."
            else -> "Couldn't send the wake-up. You're not on ${computer.name}'s network, and no other connected computer could send it for you."
        }
    }

    /** Keeps trying to connect while the computer is due to check in, so it shows up as soon as it is awake. */
    private fun reconnectAfter(computer: Computer, checkinSecs: Long) {
        Thread {
            val until = System.currentTimeMillis() + (checkinSecs + 90) * 1000
            while (System.currentTimeMillis() < until) {
                Thread.sleep(20_000)
                val link = Ripple.link(computer.fp) ?: return@Thread
                if (link.state.value is LinkState.Connected) return@Thread
                link.retrySoon()
            }
        }.apply { isDaemon = true; name = "ripple-wake-watch" }.start()
    }

    private fun sendDirect(computer: Computer, macs: List<String>): Int {
        val targets = linkedSetOf("255.255.255.255")
        computer.addresses.forEach { a ->
            val ip = a.substringBeforeLast(':').trim('[', ']')
            val p = ip.split('.')
            if (p.size == 4 && p.all { it.toIntOrNull() != null }) { targets += "${p[0]}.${p[1]}.${p[2]}.255"; targets += ip }
        }
        var sent = 0
        runCatching {
            DatagramSocket().use { s ->
                s.broadcast = true
                // Three rounds a little apart: a sleeping Wi-Fi card only listens now and then (and the router may hold
                // packets for it until then), so one burst is easy to miss. Wired cards simply get it three times.
                repeat(3) { round ->
                    if (round > 0) Thread.sleep(700)
                    for (mac in macs) {
                        val hw = mac.split(':').mapNotNull { it.toIntOrNull(16)?.toByte() }
                        if (hw.size != 6) continue
                        val payload = ByteArray(6) { 0xFF.toByte() } + (1..16).flatMap { hw }.toByteArray()
                        for (t in targets) for (port in intArrayOf(9, 7)) {
                            runCatching { s.send(DatagramPacket(payload, payload.size, InetAddress.getByName(t), port)); if (round == 0) sent++ }
                        }
                    }
                }
            }
        }
        return sent
    }
}

/**
 * How a sleep ends, chosen each time on the phone: check in every N minutes (the computer wakes for a few seconds to see whether
 * Wake was pressed, from any network), and/or wake up for good after a set time. Both 0 = plain sleep. Remembered per computer.
 */
object SleepChoice {
    private fun prefs(c: android.content.Context) = c.getSharedPreferences("ripple", android.content.Context.MODE_PRIVATE)
    fun every(c: android.content.Context, fp: String) = prefs(c).getInt("sleep_every_$fp", 0)
    fun forMinutes(c: android.content.Context, fp: String) = prefs(c).getInt("sleep_for_$fp", 0)
    fun save(c: android.content.Context, fp: String, every: Int, forMinutes: Int) =
        prefs(c).edit().putInt("sleep_every_$fp", every).putInt("sleep_for_$fp", forMinutes).apply()
    /** The check-in gap of the sleep the computer is in now (what the last sleep from this phone chose). */
    fun current(c: android.content.Context, fp: String) = prefs(c).getInt("slept_every_$fp", 0)

    fun request(c: android.content.Context, fp: String, every: Int = every(c, fp), forMinutes: Int = forMinutes(c, fp)): JSONObject =
        JSONObject().put("op", "power").put("action", "sleep").put("checkin_minutes", every).put("wake_after_minutes", forMinutes)

    /** Call when a sleep request succeeded. */
    fun slept(c: android.content.Context, fp: String, every: Int) {
        prefs(c).edit().putInt("slept_every_$fp", every).apply()
        Store.setSleptAt(c, fp, System.currentTimeMillis())
    }

    fun label(min: Int): String = when {
        min <= 0 -> "Never"
        min % 60 == 0 -> "${min / 60} h"
        min > 60 -> "${min / 60} h ${min % 60} min"
        else -> "$min min"
    }

    fun summary(every: Int, forMinutes: Int): String = when {
        every > 0 && forMinutes > 0 -> "It wakes for a few seconds every ${label(every)} to see whether you pressed Wake, and wakes up for good after ${label(forMinutes)}."
        every > 0 -> "It wakes for a few seconds every ${label(every)} to see whether you pressed Wake, so Wake works from any network and takes up to ${label(every)}."
        forMinutes > 0 -> "It sleeps without waking and wakes up for good after ${label(forMinutes)}. Before then, only its power button or a key wakes it."
        else -> "It sleeps without waking. Only its power button, a key, or Wake from its own Wi-Fi network wakes it."
    }
}

/** Sleep with the choice of check-ins and a wake-up timer. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun SleepDialog(c: Computer, onDismiss: () -> Unit, onSleep: (every: Int, forMinutes: Int) -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val p = wonderPalette()
    val canAlarm = c.json.optBoolean("wake_alarm")
    var every by remember { mutableIntStateOf(if (canAlarm) SleepChoice.every(ctx, c.fp) else 0) }
    var forMinutes by remember { mutableIntStateOf(if (canAlarm) SleepChoice.forMinutes(ctx, c.fp) else 0) }
    var custom by remember { mutableStateOf<String?>(null) }
    @Composable fun choices(presets: List<Int>, value: Int, which: String, set: (Int) -> Unit) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            presets.forEach { m -> Chip(SleepChoice.label(m), value == m, { if (canAlarm || m == 0) set(m) }) }
            Chip(if (value !in presets) "Custom: ${SleepChoice.label(value)}" else "Custom…", value !in presets, { if (canAlarm) custom = which })
        }
    }
    WonderDialog(onDismissRequest = onDismiss, title = { Text("Sleep ${c.name}?") }, text = {
        Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Check in while asleep", style = androidx.compose.material3.MaterialTheme.typography.titleSmall, color = p.text)
            Text("So you can wake it from anywhere. Fewer check-ins mean fewer wake-ups but a longer wait after Wake.", style = androidx.compose.material3.MaterialTheme.typography.bodySmall, color = p.secondaryText)
            choices(listOf(0, 5, 10, 30, 60, 180), every, "every") { every = it }
            Text("Wake up by itself after", style = androidx.compose.material3.MaterialTheme.typography.titleSmall, color = p.text)
            choices(listOf(0, 30, 60, 120, 240, 480), forMinutes, "for") { forMinutes = it }
            Text(SleepChoice.summary(every, forMinutes), style = androidx.compose.material3.MaterialTheme.typography.bodyMedium, color = p.text)
            if (!canAlarm) Text("To use check-ins or a timer, run  ripple wake-setup  on ${c.name} once (it asks for the computer's password), then connect again.", style = androidx.compose.material3.MaterialTheme.typography.bodySmall, color = p.secondaryText)
        }
    }, confirmButton = { androidx.compose.material3.TextButton(onClick = { SleepChoice.save(ctx, c.fp, every, forMinutes); onSleep(every, forMinutes) }) { Text("Sleep") } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = onDismiss) { Text("Cancel") } })
    custom?.let { which ->
        InputDialog(if (which == "every") "Check in every (minutes)" else "Wake up after (minutes)", "Minutes", "", "Set", { custom = null }) { v ->
            v.toIntOrNull()?.takeIf { it > 0 }?.let { m -> if (which == "every") every = m.coerceAtMost(24 * 60) else forMinutes = m.coerceAtMost(7 * 24 * 60) }
        }
    }
}

/** Runs a request and counts a reply with an error in it as a failure. */
fun Link.ask(o: JSONObject): Result<JSONObject> = runCatching { request(o).also { if (it.has("error")) throw RuntimeException(it.getString("error")) } }

/** Shown in place of the usage strip when there are no figures yet. */
@Composable
fun UsageNote(old: Boolean, name: String) {
    val p = wonderPalette()
    Text(if (old) "Usage needs the newer Ripple on $name. It updates itself, or run the installer again." else "Reading $name…",
        Modifier.fillMaxWidth().background(p.panel).padding(horizontal = 12.dp, vertical = 8.dp), style = androidx.compose.material3.MaterialTheme.typography.labelMedium, color = p.secondaryText)
}
