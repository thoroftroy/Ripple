package dev.wonderdesk.ripple

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateMapOf
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import dev.wonderdesk.ripple.net.Native
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

data class SessionInfo(val id: Int, val name: String, val program: String, val cwd: String, val title: String, val idleSecs: Long, val attached: Int) {
    companion object {
        fun from(o: JSONObject) = SessionInfo(
            o.optInt("id"), o.optString("name"), o.optString("program"), o.optString("cwd"), o.optString("title"),
            o.optLong("idle_secs"), o.optInt("receivers")
        )
    }
}

sealed class LinkState {
    data object Idle : LinkState()
    data class Connecting(val step: String, val attempt: Int) : LinkState()
    data class Connected(val via: String) : LinkState()
    data class Offline(val message: String, val retryAt: Long) : LinkState()
}

/** Everything in the app that talks to computers goes through here. */
object Ripple {
    lateinit var app: Context
    private val links = HashMap<String, Link>()
    val main = Handler(Looper.getMainLooper())
    @Volatile var ready = false
    var fingerprint = ""

    /** Goes up whenever a computer starts or stops being wanted or its name changes, for what lists them (the notification). */
    val changes = MutableStateFlow(0)
    fun changed() { synchronized(changes) { changes.value++ } }

    fun init(context: Context) {
        if (ready) return
        app = context.applicationContext
        val dir = java.io.File(app.filesDir, "identity").apply { mkdirs() }
        fingerprint = Native.init(dir.absolutePath, android.os.Build.MODEL ?: "Phone")
        ready = true
        watchNetwork()
    }

    /** Notices the phone switching networks for as long as Ripple's process runs. (Only the background service did this before, so
     *  leaving Wi-Fi with Ripple on screen froze it until the old connection timed out.) */
    private fun watchNetwork() {
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        var last: android.net.Network? = cm.activeNetwork
        var addresses: Set<String> = emptySet()
        runCatching { cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) { if (network != last) { last = network; addresses = emptySet(); networkChanged() } }
            // The same network, but the phone lost the address it was using there: the connection may be dead.
            override fun onLinkPropertiesChanged(network: android.net.Network, p: android.net.LinkProperties) {
                val now = p.linkAddresses.mapNotNull { it.address.hostAddress }.toSet()
                val gone = addresses.any { it !in now }; addresses = now
                if (gone) synchronized(this@Ripple) { links.values.toList() }.forEach { it.checkAlive() }
            }
        }) }
    }

    @Synchronized fun link(fp: String): Link? {
        links[fp]?.let { return it }
        val c = Store.computer(app, fp) ?: return null
        return Link(c).also { links[fp] = it }
    }

    @Synchronized fun active(): List<Link> = links.values.filter { it.wanted }

    @Synchronized fun forget(fp: String) {
        links.remove(fp)?.stop()
    }

    /**
     * True while Ripple is on screen. In the background only the small events channel stays open (alerts, the session list):
     * terminal tabs stop streaming, because a busy program redraws many times a second and would keep the radio awake for nothing.
     */
    @Volatile var onScreen = false
        private set

    fun setOnScreen(v: Boolean) {
        onScreen = v
        synchronized(this) { links.values.toList() }.forEach { if (v) { it.resumeTerminals(); it.retrySoon(); it.checkAlive() } else it.pauseTerminals() }
    }

    /** The screen came on: computers that could not be reached try again now instead of at their next (slow) retry. */
    fun retryWaiting() { synchronized(this) { links.values.toList() }.forEach { it.retrySoon() } }

    /** The phone switched networks: drop paths that can't follow and reconnect at once. */
    fun networkChanged() {
        // An attempt under way told the computer this phone's old addresses: start over with the new ones.
        if (ready) runCatching { Native.giveUp() }
        synchronized(this) { links.values.toList() }.forEach { it.reconnectNow() }
    }
}

/** A live connection to one computer that reconnects by itself and keeps its terminals attached. */
class Link(var computer: Computer) {
    val state = MutableStateFlow<LinkState>(LinkState.Idle)
    /** When a working connection dropped without being asked to (0 while connected or never connected). */
    @Volatile var lostAt = 0L
    /** The last reason a connection attempt gave, for "why is it offline". */
    @Volatile var lastError = ""
    @Volatile private var toldLost = false
    @Volatile private var userReconnect = false
    val sessions = MutableStateFlow<List<SessionInfo>>(emptyList())
    /** Sessions you ended or closed. The computer may keep listing a finished session for a while; these are hidden from the tabs. */
    val dismissed = MutableStateFlow<Set<Int>>(emptySet())

    /** Ends (if it is still running) and closes a session's tab. Safe to call for a session that has already finished. */
    fun dismiss(id: Int) {
        dismissed.value = dismissed.value + id
        closeTerminal(id)
        scope.launch { runCatching { request(JSONObject().put("op", "kill").put("id", id)) } }
    }

    /** Hides a session the phone believes has ended, without asking the computer to close anything. If the computer still
     *  lists it as running (it was only out of reach for a moment, or was being restored after a restart), it comes back
     *  as a fresh terminal instead: closing must never kill a session that is still alive on the computer. */
    fun forget(id: Int) {
        if (sessions.value.any { it.id == id }) { closeTerminal(id); return }
        dismissed.value = dismissed.value + id
        closeTerminal(id)
    }

    /** Whether the computer is in eco mode: true or false, or null when it can't tell (an older Ripple on the computer). Blocking. */
    fun ecoState(): Boolean? = runCatching { request(JSONObject().put("op", "stats")).let { if (it.has("eco") && !it.isNull("eco")) it.getBoolean("eco") else null } }.getOrNull()

    /** True when the computer's live list still has this session. */
    fun isRunning(id: Int) = sessions.value.any { it.id == id }

    fun visibleSessions(): List<SessionInfo> = sessions.value.filter { it.id !in dismissed.value }
    val terminals = mutableStateMapOf<Int, RemoteTerminal>()
    @Volatile var handle = 0L
    @Volatile var wanted = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    init {
        // Keep this computer's card on the Launcher's floating button true: on, asleep, what its sessions are doing.
        scope.launch { kotlinx.coroutines.flow.combine(state, sessions) { s, l -> s.toString() + l.joinToString { "${it.id}${it.idleSecs / 60}" } }.collect { delay(600); RippleAssist.refresh() } }
    }
    private val wake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private var watchStream = 0L
    var events: ((JSONObject) -> Unit)? = null

    fun start() {
        if (!wanted) { wanted = true; Ripple.changed() }
        if (job?.isActive == true) return
        job = scope.launch { loop() }
    }

    fun stop() {
        wanted = false; Ripple.changed()
        job?.cancel()
        val h = handle
        handle = 0
        terminals.values.forEach { it.detachStream() }
        if (h != 0L) scope.launch { runCatching { Native.close(h) } }
        state.value = LinkState.Idle
    }

    fun reconnectNow() {
        if (!wanted) return
        val h = handle
        if (h != 0L) {
            // Closing makes the watch loop return, which reconnects straight away.
            userReconnect = true
            scope.launch { runCatching { Native.close(h) } }
        } else wake.trySend(Unit)
    }

    /** How many packets have arrived on a connection. Still growing means it is alive, however slow. */
    private fun heard(h: Long) = runCatching { JSONObject(Native.connInfo(h)).optLong("rx") }.getOrDefault(0L)

    /** Ripple came on screen: a connection that died while the phone slept looks fine until it is used, so ask the computer
     *  something small and reconnect if nothing comes back, instead of showing a frozen screen for up to a minute. */
    fun checkAlive() {
        val h = handle
        if (!wanted || h == 0L) return
        scope.launch {
            val before = heard(h)
            val late = Watchdog.schedule({ if (handle == h && heard(h) == before) reconnectNow() }, 6, java.util.concurrent.TimeUnit.SECONDS)
            // An answer of any kind, even "unknown request", means the connection works.
            runCatching { Native.request(h, JSONObject().put("op", "stat").put("path", "/").toString()) }
            late.cancel(false)
        }
    }

    /** Cuts a retry wait short. Leaves a live connection alone. */
    fun retrySoon() { if (wanted && handle == 0L) wake.trySend(Unit) }

    private suspend fun loop() {
        var attempt = 0
        while (scope.isActive && wanted) {
            attempt++
            state.value = LinkState.Connecting("Starting…", attempt)
            val h = try {
                Native.connect(computer.json.toString()) { s -> state.value = LinkState.Connecting(s, attempt) }
            } catch (e: RuntimeException) {
                // Each try searches the local network, punches through routers and rings the doorbell, so a computer that stays
                // unreachable is tried less and less often: half a minute at first, then a few minutes, then every fifteen
                // (every thirty with the screen off). Opening Ripple, the screen coming on or a network change still retries at once.
                val screen = screenOn()
                // While you are looking at Ripple (or at a computer's note in Scribble) it never waits long: at most 20 seconds, or a minute once it has failed for a while.
                val cap = when { Ripple.onScreen || LinkProvider.inUse() -> if (attempt <= 10) 20 else 60; attempt <= 3 -> if (screen) 30 else 300; attempt <= 8 -> if (screen) 120 else 600; else -> if (screen) 900 else 1800 }
                val wait = minOf(cap, 2 shl minOf(attempt, 8)).toLong()
                lastError = e.message ?: ""
                state.value = LinkState.Offline(e.message ?: "Couldn't connect", System.currentTimeMillis() + wait * 1000)
                // A connection that was working dropped and can't be got back: tell the person (once per drop) if they're not looking at Ripple.
                if (lostAt > 0 && !toldLost && !Ripple.onScreen) { toldLost = true; runCatching { Notifier.lost(Ripple.app, this@Link) } }
                if (kotlinx.coroutines.withTimeoutOrNull(wait * 1000) { wake.receive() } != null) attempt = 0
                continue
            }
            handle = h
            attempt = 0
            lostAt = 0; lastError = ""
            if (toldLost) { toldLost = false; runCatching { Notifier.clearLost(Ripple.app, this@Link) } }
            val via = runCatching { JSONObject(Native.connInfo(h)).optString("via") }.getOrDefault("")
            state.value = LinkState.Connected(via)
            Store.setSeenAt(Ripple.app, computer.fp, System.currentTimeMillis()); Store.setSleptAt(Ripple.app, computer.fp, 0L)
            refreshInfo(h)
            runCatching { FolderSync.connected(Ripple.app, computer.fp) }
            // Notes written while the computer was out of reach go out now.
            scope.launch { runCatching { NoteLinks.syncAll(Ripple.app, computer.fp) } }
            if (Ripple.onScreen) Ripple.main.post { if (handle == h) terminals.values.forEach { it.attach(h) } }
            watch(h)
            handle = 0
            Store.setSeenAt(Ripple.app, computer.fp, System.currentTimeMillis())
            runCatching { Native.close(h) }
            terminals.values.forEach { it.detachStream() }
            if (wanted) {
                if (!userReconnect) lostAt = System.currentTimeMillis()
                userReconnect = false
                state.value = LinkState.Connecting("Connection lost. Reconnecting…", 1)
            }
            delay(400)
        }
    }

    private fun refreshInfo(h: Long) {
        runCatching {
            val r = JSONObject(Native.request(h, JSONObject().put("op", "info").toString()))
            val fresh = r.optJSONObject("computer")
            if (fresh != null && fresh.optString("fp") == computer.fp) {
                val renamed = fresh.optString("name") != computer.name
                computer = Computer(fresh)
                if (renamed) Ripple.changed()
                Store.saveComputer(Ripple.app, computer)
            }
            r.optJSONArray("sessions")?.let { sessions.value = parse(it) }
        }
        // Let the computer's window match this phone's Wonderdesk look.
        runCatching {
            val look = dev.wonderdesk.shared.GlobalAppearance.read(Ripple.app)?.first?.name ?: "AQUA"
            Native.request(h, JSONObject().put("op", "set_look").put("look", look).toString())
        }
    }

    private fun parse(a: JSONArray) = (0 until a.length()).map { SessionInfo.from(a.getJSONObject(it)) }

    private fun watch(h: Long) {
        val s = try { Native.open(h, JSONObject().put("op", "watch").toString()) } catch (e: RuntimeException) { return }
        watchStream = s
        runCatching { JSONObject(Native.streamReply(s)).optJSONArray("sessions")?.let { sessions.value = parse(it) } }
        while (wanted) {
            val f = Native.read(s) ?: break
            if (f.isEmpty() || f[0] != Native.KIND_JSON) continue
            val ev = runCatching { JSONObject(String(f, 1, f.size - 1)) }.getOrNull() ?: continue
            when (ev.optString("event")) {
                "sessions" -> ev.optJSONArray("sessions")?.let {
                    sessions.value = parse(it); dismissed.value = dismissed.value.filter { d -> sessions.value.any { it.id == d } }.toSet()
                    // A terminal marked ended whose session is listed again (the computer finished restoring it): start it afresh.
                    val live = sessions.value.map { s -> s.id }.toSet()
                    Ripple.main.post { terminals.filterValues { t -> t.isEnded && t.sessionId in live }.keys.forEach { id -> closeTerminal(id) } }
                }
                "clip" -> if (ev.optString("from") != "phone") ClipSync.fromComputer(Ripple.app, ev.optString("text"))
                "ended" -> {
                    val id = ev.optInt("session")
                    Ripple.main.post { terminals[id]?.ended(ev.optInt("code")) }
                }
            }
            events?.invoke(ev)
            Notifier.onEvent(this, ev)
        }
        runCatching { Native.closeStream(s) }
        watchStream = 0
    }

    // ---- requests (call from background threads)
    fun request(req: JSONObject): JSONObject {
        val h = handle
        if (h == 0L) throw RuntimeException("Not connected to ${computer.name}")
        // A quick request that gets no answer means the connection died without saying so (the computer restarted Ripple,
        // slept, or the network changed). Reconnect then, instead of waiting out the one minute idle timeout with a frozen screen.
        val slowOk = req.optString("op") in setOf("thumb", "monitor_start", "power")
        // A slow network or a big transfer also delays answers, but then packets keep arriving: that connection is left alone.
        var before = if (slowOk) 0L else heard(h)
        val watchdog = if (slowOk) null else Watchdog.scheduleWithFixedDelay({
            val now = heard(h); if (handle == h && now == before) reconnectNow(); before = now
        }, 10, 10, java.util.concurrent.TimeUnit.SECONDS)
        try { return JSONObject(Native.request(h, req.toString())) } finally { watchdog?.cancel(false) }
    }

    /** Opens (or returns) the terminal for a session. Main thread. */
    fun terminal(id: Int, name: String, client: TerminalSessionClient): RemoteTerminal {
        terminals[id]?.let { it.client.target = client; return it }
        val t = RemoteTerminal(this, id, name, ProxyClient(client))
        terminals[id] = t
        if (handle != 0L) t.attach(handle)
        return t
    }

    fun closeTerminal(id: Int) {
        terminals.remove(id)?.detachStream()
    }

    /** Ripple left the screen: stop every terminal stream (they pick up where they were when it comes back). Main thread. */
    fun pauseTerminals() { terminals.values.forEach { it.detachStream() } }

    /** Ripple is back on screen: reattach the terminals, with the history they missed. Main thread. */
    fun resumeTerminals() { val h = handle; if (h != 0L) terminals.values.forEach { it.attach(h) } }
}

/** Forwards to whichever screen currently shows the terminal. */
class ProxyClient(var target: TerminalSessionClient) : TerminalSessionClient by DelegateHolder.dummy {
    override fun onTextChanged(changedSession: TerminalSession) = target.onTextChanged(changedSession)
    override fun onTitleChanged(changedSession: TerminalSession) = target.onTitleChanged(changedSession)
    override fun onSessionFinished(finishedSession: TerminalSession) = target.onSessionFinished(finishedSession)
    override fun onCopyTextToClipboard(session: TerminalSession, text: String?) = target.onCopyTextToClipboard(session, text)
    override fun onPasteTextFromClipboard(session: TerminalSession?) = target.onPasteTextFromClipboard(session)
    override fun onBell(session: TerminalSession) = target.onBell(session)
    override fun onColorsChanged(session: TerminalSession) = target.onColorsChanged(session)
    override fun onTerminalCursorStateChange(state: Boolean) = target.onTerminalCursorStateChange(state)
    override fun getTerminalCursorStyle(): Int? = target.terminalCursorStyle
}

object DelegateHolder {
    val dummy = object : TerminalSessionClient {
        override fun onTextChanged(changedSession: TerminalSession) {}
        override fun onTitleChanged(changedSession: TerminalSession) {}
        override fun onSessionFinished(finishedSession: TerminalSession) {}
        override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {}
        override fun onPasteTextFromClipboard(session: TerminalSession?) {}
        override fun onBell(session: TerminalSession) {}
        override fun onColorsChanged(session: TerminalSession) {}
        override fun onTerminalCursorStateChange(state: Boolean) {}
        override fun setTerminalShellPid(session: TerminalSession, pid: Int) {}
        override fun getTerminalCursorStyle(): Int? = null
        override fun logError(tag: String?, message: String?) {}
        override fun logWarn(tag: String?, message: String?) {}
        override fun logInfo(tag: String?, message: String?) {}
        override fun logDebug(tag: String?, message: String?) {}
        override fun logVerbose(tag: String?, message: String?) {}
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
        override fun logStackTrace(tag: String?, e: Exception?) {}
    }
}

private val Watchdog = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ripple-watchdog").apply { isDaemon = true } }

/** One session on the computer, shown in a terminal on the phone. */
class RemoteTerminal(val link: Link, val sessionId: Int, var name: String, val client: ProxyClient) {
    private val stream = AtomicLong(0)
    @Volatile var cols = lastCols
    @Volatile var rows = lastRows
    @Volatile var isEnded = false
    @Volatile var connected = false
    @Volatile private var attachTries = 0
    private var reader: Thread? = null
    var onState: (() -> Unit)? = null

    // Nothing in this class may be Compose state: terminals are made while a screen is being composed and used at once from other
    // threads, which may not read such state yet. In 0.11.0 that killed the thread below, and new tabs stayed empty.

    companion object {
        /** The size the last terminal had on this phone, so a new one starts with the right size instead of changing it at once. */
        @Volatile var lastCols = 80
        @Volatile var lastRows = 30
    }

    /** Show the terminal at the computer's size (more text, smaller) instead of fitting this phone. */
    val pcSize = MutableStateFlow(false)
    /** [pcSize] in words the computer knows: "fit" is all that Ripple 0.1.38 there understands. */
    private fun JSONObject.sizeChoice(): JSONObject { val pc = pcSize.value; return put("fit", !pc).put("follow", pc) }
    private fun sendChoice() { val s = stream.get(); if (s != 0L) postSend { runCatching { Native.writeJson(s, JSONObject().sizeChoice().toString()) } } }
    fun usePcSize(on: Boolean) { pcSize.value = on; sendChoice() }

    /** Someone typed at the computer, so the terminal has that window's size for now. Touching it here makes it fit this phone again. */
    fun takeBack() { if (!pcSize.value && session.isMirroring) sendChoice() }
    /** Keys typed while the connection is coming back; sent as soon as it is. */
    private val pending = java.io.ByteArrayOutputStream()
    /** When the current batch of unsent keys started piling up (0 when empty). */
    private var pendingSince = 0L
    /** Unsent typing older than this is dropped on reconnect: it belongs to a dead moment,
     *  and firing it would run stale commands the user can no longer see or delete. */
    private val pendingMaxAge = 60_000L

    /** All terminal output goes through here, in order, off the UI thread: a slow
     *  connection must never freeze typing, dragging or tapping. */
    private val sender = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "ripple-send-$sessionId").apply { isDaemon = true }
    }
    private fun postSend(task: () -> Unit) {
        runCatching { sender.execute { try { task() } catch (_: Exception) { } } }
    }

    val session: TerminalSession = TerminalSession(object : TerminalSession.RemoteTransport {
        override fun send(data: ByteArray, offset: Int, count: Int) {
            // Copy: the caller's buffer is reused after we return.
            val buf = data.copyOfRange(offset, offset + count)
            postSend {
                if (isEnded) return@postSend
                val s = stream.get()
                if (s != 0L && runCatching { Native.writeData(s, buf, 0, buf.size) }.getOrDefault(false)) return@postSend
                if (!isEnded) synchronized(pending) {
                    if (pending.size() == 0) pendingSince = System.currentTimeMillis()
                    if (pending.size() + buf.size < 256 * 1024) pending.write(buf)
                }
            }
        }
        override fun resize(columns: Int, rows: Int) {
            cols = columns; this@RemoteTerminal.rows = rows
            lastCols = columns; lastRows = rows
            val s = stream.get()
            if (s != 0L) sendSize(s)
        }
        override fun close() { detachStream() }
    }, Store.scrollback(Ripple.app), client)

    private fun sendSize(s: Long) = postSend { runCatching { Native.writeJson(s, JSONObject().put("resize", JSONArray().put(cols).put(rows)).toString()) } }

    /** The connection the current stream belongs to. */
    @Volatile private var streamHandle = 0L

    fun attach(h: Long) {
        if (isEnded) return
        // A stream from a connection that has since been replaced is dead even if its reader has not noticed yet:
        // let it go, or this terminal would never be attached again after a reconnect.
        if (stream.get() != 0L && streamHandle != h) detachStream()
        if (stream.get() != 0L) return
        reader = Thread({
            val c0 = cols; val r0 = rows
            val s = try {
                // Unless the computer's size was chosen, the terminal takes this phone's size while it is looked at here. Windows on the
                // computer get theirs back when someone types there or this phone leaves.
                Native.open(h, JSONObject().put("op", "attach").put("id", sessionId).put("cols", c0).put("rows", r0).put("history", true)
                    .put("mirror", true).sizeChoice().toString())
            } catch (e: Exception) {
                if (e.message?.contains("ended") == true) {
                    // The computer may still be restoring its sessions after a restart. Only believe "ended" once the session
                    // is also gone from the computer's live list; otherwise try again shortly.
                    if (link.isRunning(sessionId) && attachTries++ < 8) Ripple.main.postDelayed({ if (!isEnded && link.handle == h && Ripple.onScreen) attach(h) }, 1_500)
                    else Ripple.main.post { ended(0) }
                } else {
                    // Whatever went wrong, never leave an empty terminal behind: try again for as long as this connection is the one in use.
                    android.util.Log.w("Ripple", "couldn't open session $sessionId, trying again", e)
                    Ripple.main.postDelayed({ if (!isEnded && link.handle == h && Ripple.onScreen) attach(h) }, 1_000)
                }
                return@Thread
            }
            stream.set(s); streamHandle = h
            attachTries = 0
            // The screen was laid out while this was connecting: that size had nowhere to go until now.
            if (cols != c0 || rows != r0) sendSize(s)
            // Ripple left the screen while this was connecting: let it go again straight away.
            if (!Ripple.onScreen) { detachStream(); return@Thread }
            connected = true
            postSend {
                val (queued, stale) = synchronized(pending) {
                    val q = pending.toByteArray().also { pending.reset() }
                    val since = pendingSince; pendingSince = 0L
                    q to (q.isNotEmpty() && System.currentTimeMillis() - since > pendingMaxAge)
                }
                if (stale) Ripple.main.post {
                    android.widget.Toast.makeText(Ripple.app, "Connection was down a while so unsent typing was dropped", android.widget.Toast.LENGTH_LONG).show()
                } else if (queued.isNotEmpty()) {
                    if (!runCatching { Native.writeData(s, queued, 0, queued.size) }.getOrDefault(false)) synchronized(pending) {
                        if (pending.size() + queued.size < 256 * 1024) { if (pending.size() == 0) pendingSince = System.currentTimeMillis(); pending.write(queued) }
                    }
                }
            }
            Ripple.main.post { onState?.invoke() }
            while (true) {
                val f = Native.read(s) ?: break
                if (f.isEmpty()) continue
                if (f[0] == Native.KIND_DATA) {
                    session.feedRemote(f.copyOfRange(1, f.size), f.size - 1)
                } else {
                    val v = runCatching { JSONObject(String(f, 1, f.size - 1)) }.getOrNull()
                    v?.optJSONArray("size")?.let { z ->
                        session.feedRemoteSize(z.getInt(0), z.getInt(1), !v.optBoolean("yours", true))
                    }
                    if (v?.has("ended") == true) {
                        Ripple.main.post { ended(v.optInt("ended")) }
                        break
                    }
                }
            }
            // Only the current stream says it is gone: a stream let go when Ripple left the screen may finish after its replacement started.
            if (stream.compareAndSet(s, 0)) {
                connected = false
                Ripple.main.post { onState?.invoke() }
                // The stream dropped while the link is (or comes back) up: attach again on the current connection.
                Ripple.main.postDelayed({ val now = link.handle; if (!isEnded && now != 0L && Ripple.onScreen && stream.get() == 0L) attach(now) }, 1_000)
            }
        }, "ripple-term-$sessionId").apply { isDaemon = true; start() }
    }

    fun detachStream() {
        val s = stream.getAndSet(0)
        connected = false
        if (s != 0L) postSend { runCatching { Native.writeJson(s, "{\"detach\":true}"); Native.closeStream(s) } }
    }

    fun ended(code: Int) {
        if (isEnded) return
        isEnded = true
        runCatching { sender.shutdown() }
        session.remoteFinished(code)
        onState?.invoke()
    }

    /** Typed text from outside the keyboard (quick commands, paste). send() queues it in order. */
    fun type(text: String) {
        val b = text.toByteArray()
        Thread { session.write(b, 0, b.size) }.start()
    }
}

/** Why a computer can't be reached, in plain words: asleep (we put it there), or off, asleep or away from the network. */
object Presence {
    private fun ago(ms: Long): String { val m = ms / 60_000; return when { m < 1 -> "a moment ago"; m < 60 -> "$m min ago"; m < 48 * 60 -> "${m / 60} h ago"; else -> "${m / 1440} days ago" } }
    private fun clock(t: Long) = android.text.format.DateFormat.getTimeFormat(Ripple.app).format(java.util.Date(t))

    /** True when the phone itself has no working internet or local network. */
    fun phoneOffline(): Boolean = runCatching {
        val cm = Ripple.app.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        caps == null || !(caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET))
    }.getOrDefault(false)

    /** Headline and detail for an offline computer: the most likely reason first. [error] is the last attempt's message, [lostAt] when a working connection dropped. */
    fun explain(c: Computer, error: String = "", lostAt: Long = 0L): Pair<String, String> {
        val slept = Store.sleptAt(Ripple.app, c.fp); val seen = Store.seenAt(Ripple.app, c.fp); val now = System.currentTimeMillis()
        val off = Store.poweredOffAt(Ripple.app, c.fp)
        return when {
            phoneOffline() -> "This phone is offline" to "Ripple can't reach ${c.name} until the phone has Wi-Fi or mobile data again. It reconnects by itself."
            // It heard us and answered, so it is certainly on: don't send the person to check its power button.
            error.contains("is on and answered", true) -> "${c.name} is on, but this network blocks the way" to "It answered, but no direct connection could be made between its network and the one this phone is on. Switching between Wi-Fi and mobile data usually helps."
            off > 0 && now - off < 24 * 3600_000L -> "${c.name} was shut down" to "Shut down from this phone at ${clock(off)}. Press its power button to turn it on."
            slept > 0 && now - slept < 24 * 3600_000L -> "${c.name} is asleep" to "Put to sleep from this phone at ${clock(slept)}. Tap Wake while you are on the same network, or press its power button."
            error.contains("doorbell relay", true) -> "Can't reach the relay" to "This phone is online, but the relay that finds ${c.name} away from home didn't answer. On the same Wi-Fi it still connects directly."
            lostAt > 0 -> "Lost the connection to ${c.name}" to "It dropped at ${clock(lostAt)}. ${c.name} may have gone to sleep, lost its network, or restarted Ripple."
            error.contains("Is Ripple running there", true) -> "${c.name} didn't answer" to "Nothing answered on your network. It may be asleep or off, or Ripple isn't running on it."
            seen > 0 -> "${c.name} isn't reachable" to "It may be asleep, shut down or off the network. Last seen ${ago(now - seen)}."
            else -> "${c.name} isn't reachable" to "It may be asleep, shut down or off the network."
        }
    }
    fun short(c: Computer): String {
        val slept = Store.sleptAt(Ripple.app, c.fp); val seen = Store.seenAt(Ripple.app, c.fp); val now = System.currentTimeMillis()
        if (phoneOffline()) return "This phone is offline"
        return if (slept > 0 && now - slept < 24 * 3600_000L) "Asleep since ${clock(slept)}" else if (seen > 0) "Not reachable · last seen ${ago(now - seen)}" else "Not reachable"
    }
}

/** True while the phone's screen is on. */
fun screenOn(): Boolean = runCatching { Ripple.app.getSystemService(android.os.PowerManager::class.java).isInteractive }.getOrDefault(true)
