package dev.wonderdesk.ripple

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.clickable
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.termux.view.TerminalView
import dev.wonderdesk.shared.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

sealed class Screen {
    data object Home : Screen()
    data class Pair(val uri: String? = null) : Screen()
    data class Remote(val fp: String, val session: Int = -1) : Screen()
    data class Files(val fp: String, val path: String = "") : Screen()
    data class Notepads(val fp: String) : Screen()
    data class Desktop(val fp: String) : Screen()
    data object Phone : Screen()
    data object Power : Screen()
}

class MainActivity : WonderActivity() {
    private var screen by mutableStateOf<Screen>(Screen.Home)
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { askNearby() }
    private val nearbyPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
    /** Newer Android versions fence off computers on the home network until Nearby devices is allowed. */
    private fun askNearby() {
        val want = listOf("android.permission.NEARBY_WIFI_DEVICES", "android.permission.ACCESS_LOCAL_NETWORK")
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (want.isNotEmpty() && Build.VERSION.SDK_INT >= 33) runCatching { nearbyPermission.launch(want.toTypedArray()) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Ripple.init(this)
        handle(intent, first = true)
        super.onCreate(savedInstanceState)
        Notifier.channels(this)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else askNearby()
    }

    @Composable
    override fun Content() = App()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent, first = false)
    }

    private fun handle(intent: Intent?, first: Boolean) {
        val data = intent?.data
        if (data?.scheme == "ripple") { screen = Screen.Pair(data.toString()); return }
        val fp = intent?.getStringExtra("computer")
        when (intent?.getStringExtra("open")) {
            "notepads" -> { (fp ?: Store.computers(this).firstOrNull()?.fp)?.let { screen = Screen.Notepads(it); return } }
            "files" -> { (fp ?: Store.computers(this).firstOrNull()?.fp)?.let { screen = Screen.Files(it); return } }
        }
        if (fp != null && Store.computer(this, fp) != null) { screen = Screen.Remote(fp, intent.getIntExtra("session", -1)); return }
        if (first) {
            // Open where you left off.
            val last = Store.lastComputer(this)
            if (last != null && Store.computer(this, last) != null) screen = Screen.Remote(last)
        }
    }

    override fun onStart() {
        super.onStart()
        Ripple.setOnScreen(true)
        RippleService.stop(this)
    }

    override fun onStop() {
        super.onStop()
        visibleSession = null
        Ripple.setOnScreen(false)
        // Keep connections in the background (alerts) if allowed; otherwise let them go.
        if (Ripple.active().isNotEmpty()) {
            if (Store.stayConnected(this)) RippleService.start(this)
            else Ripple.active().forEach { it.stop() }
        }
    }

    @Composable
    private fun App() {
        when (val s = screen) {
            Screen.Home -> HomeScreen(open = { screen = it })
            is Screen.Pair -> PairScreen(s.uri, onDone = { fp -> screen = if (fp != null) Screen.Remote(fp) else Screen.Home })
            is Screen.Remote -> RemoteScreen(s.fp, s.session, open = { screen = it })
            is Screen.Files -> FilesScreen(s.fp, s.path, onBack = { screen = Screen.Remote(s.fp) })
            is Screen.Notepads -> NotepadsScreen(s.fp, onBack = { screen = Screen.Remote(s.fp) })
            is Screen.Desktop -> DesktopScreen(s.fp, onBack = { screen = Screen.Remote(s.fp) })
            Screen.Phone -> PhoneShellScreen(onBack = { screen = Screen.Home })
            Screen.Power -> PowerManagerScreen(onBack = { screen = Screen.Home })
        }
    }

    companion object {
        /** Computer + session currently on screen, so alerts for it aren't duplicated as notifications. */
        @Volatile var visibleSession: kotlin.Pair<String, Int>? = null
    }
}

/* ------------------------------------------------------------------ Home */

@Composable
fun HomeScreen(open: (Screen) -> Unit) {
    val context = LocalContext.current
    var computers by remember { mutableStateOf(Store.computers(context)) }
    var menuFor by remember { mutableStateOf<Computer?>(null) }
    var confirmForget by remember { mutableStateOf<Computer?>(null) }
    val scope = rememberCoroutineScope()
    val toast: (String) -> Unit = { android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_LONG).show() }
    WonderApp(
        appName = "Ripple",
        about = "Your computer's terminal on your phone: run programs there, keep them going when you disconnect, and pick up from anywhere. Files move both ways. Everything connects directly between your own devices.",
        actions = { if (computers.isNotEmpty()) ToolbarButton(WonderIcons.Bolt, "Power and wake", { open(Screen.Power) }); ToolbarButton(WonderIcons.Add, "Add a computer", { open(Screen.Pair()) }) },
        settings = { RippleSettings() },
    ) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            if (computers.isEmpty()) {
                EmptyState(
                    "Add your computer",
                    "Install Ripple on your Linux computer, open it and choose “Pair a phone”. Then scan the code here.",
                    action = { WButton("Add a computer", { open(Screen.Pair()) }, kind = ButtonKind.Primary, icon = WonderIcons.Add) }
                )
                Panel(title = "Get Ripple for Linux") {
                    ListRow("github.com/thoroftroy/Ripple", subtitle = "Download the Linux release and run install.sh (no root needed)", icon = WonderIcons.Download, onClick = {
                        context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/thoroftroy/Ripple/releases")))
                    })
                }
            } else {
                Panel(title = "Computers") {
                    computers.forEachIndexed { i, c ->
                        val link = remember(c.fp) { Ripple.link(c.fp) }
                        val st by (link?.state ?: kotlinx.coroutines.flow.MutableStateFlow(LinkState.Idle)).collectAsState()
                        val sub = when (val x = st) {
                            is LinkState.Connected -> "Connected · ${x.via}"
                            is LinkState.Connecting -> x.step
                            is LinkState.Offline -> Presence.short(c)
                            LinkState.Idle -> if (c.hasDoorbell) "Reachable at home and away" else "Reachable on its home network"
                        }
                        Box {
                            ListRow(c.name, subtitle = sub, icon = WonderIcons.DeveloperBoard, chevron = true,
                                onLongClick = { menuFor = c }, onClick = { open(Screen.Remote(c.fp)) })
                            DropdownMenu(menuFor == c, { menuFor = null }) { MenuBack { menuFor = null };
                                DropdownMenuItem({ Text("Files") }, { menuFor = null; open(Screen.Files(c.fp)) })
                                DropdownMenuItem({ Text("Wake it up") }, { menuFor = null; scope.launch { toast(withContext(Dispatchers.IO) { Wake.send(c) }) } })
                                DropdownMenuItem({ Text("Forget this computer") }, { menuFor = null; confirmForget = c })
                            }
                        }
                        if (i < computers.lastIndex) PanelDivider()
                    }
                }
                WButton("Add another computer", { open(Screen.Pair()) }, Modifier.fillMaxWidth(), icon = WonderIcons.Add)
            }
            Panel(title = "This phone", footer = "A command line for Android itself, with wd commands for managing your Wonderdesk apps.") {
                ListRow("Android command line", subtitle = "Shell on this phone", icon = WonderIcons.PhoneAndroid, chevron = true, onClick = { open(Screen.Phone) })
            }
        }
    }
    confirmForget?.let { c ->
        ConfirmDialog("Forget ${c.name}?", "This phone stops connecting to it. To unpair on the computer too, remove this phone under Settings › Phones there.", "Forget", {
            Ripple.forget(c.fp); Store.removeComputer(context, c.fp); computers = Store.computers(context); confirmForget = null
        }, { confirmForget = null }, danger = true)
    }
}

/* ------------------------------------------------------------------ Remote terminal */

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RemoteScreen(fp: String, startSession: Int, open: (Screen) -> Unit) {
    val context = LocalContext.current
    val link = remember(fp) { Ripple.link(fp) }
    if (link == null) { LaunchedEffect(Unit) { open(Screen.Home) }; return }
    LaunchedEffect(fp) { link.openedAt = System.currentTimeMillis(); link.start(); Store.setLastComputer(context, fp) }
    val state by link.state.collectAsState()
    val rawSessions by link.sessions.collectAsState()
    val dismissed by link.dismissed.collectAsState()
    val sessions = remember(rawSessions, dismissed) { rawSessions.filter { it.id !in dismissed } }
    var current by rememberSaveable(fp) { mutableIntStateOf(if (startSession >= 0) startSession else Store.lastSession(context, fp)) }
    var termView by remember { mutableStateOf<TerminalView?>(null) }
    val client = remember { ScreenClient(context) { termView } }
    val mods = remember { Modifiers() }
    var showNew by remember { mutableStateOf(false) }
    var tabMenu by remember { mutableStateOf<SessionInfo?>(null) }
    var renaming by remember { mutableStateOf<SessionInfo?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val toast: (String) -> Unit = { android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_LONG).show() }

    // Pick a session: the one asked for, else the most recent.
    LaunchedEffect(sessions) {
        // The one you were on is gone: go to the session used most recently (least idle), not simply the newest.
        if (sessions.isNotEmpty() && sessions.none { it.id == current }) current = sessions.minByOrNull { it.idleSecs }!!.id
        if (sessions.isEmpty() && state is LinkState.Connected) current = -1
    }
    val info = sessions.firstOrNull { it.id == current }
    val terminal = remember(current, info != null, link.terminals[current]) {
        if (info != null) link.terminal(info.id, info.name, client).also { it.onState = { refresh++ } } else null
    }
    DisposableEffect(current) {
        MainActivity.visibleSession = fp to current
        if (current >= 0) Store.setLastSession(context, fp, current)
        onDispose { }
    }
    // Put the keyboard away when leaving the terminal.
    DisposableEffect(Unit) {
        onDispose { termView?.let { v -> context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(v.windowToken, 0) } }
    }
    val connected = state is LinkState.Connected
    var updating by rememberSaveable(fp) { mutableStateOf(false) }
    LaunchedEffect(link, connected) { if (connected) { delay(3000); ComputerUpdate.check(link) } }
    var showMonitor by rememberSaveable(fp) { mutableStateOf(false) }
    // Back closes the monitor first, not the whole computer.
    androidx.activity.compose.BackHandler(showMonitor) { showMonitor = false }
    var watching by remember(link) { mutableIntStateOf(0) }
    val looking = rememberIsResumed()
    LaunchedEffect(link, connected, looking, showMonitor) {
        while (connected && looking) {
            withContext(Dispatchers.IO) { link.ask(JSONObject().put("op", "monitor_list")) }.onSuccess { o -> val l = o.optJSONArray("monitors"); watching = (0 until (l?.length() ?: 0)).count { l!!.optJSONObject(it)?.optString("status") in setOf("watching", "countdown") } }
            delay(if (showMonitor) 5000 else 30_000)
        }
    }
    val showUsage = remember { Store.showUsage(context) }
    val usageState by rememberUsage(link, connected, showUsage)
    var eco by remember(link) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(link, connected) { if (connected) eco = withContext(Dispatchers.IO) { link.ecoState() } }
    val usage = usageState.usage
    val showPower = remember { Store.showPower(context) }
    val showFiles = remember { Store.showFiles(context) }
    val showTabs = remember { Store.showSessionTabs(context) }
    var clips by remember { mutableStateOf(false) }
    var showStats by remember { mutableStateOf(false) }
    var confirmSleep by remember { mutableStateOf(false) }
    val subtitle = when (val s = state) {
        is LinkState.Connected -> s.via.replaceFirstChar { it.uppercase() }
        is LinkState.Connecting -> s.step
        is LinkState.Offline -> when {
            Presence.phoneOffline() -> "Phone offline"
            Store.gone(context, link.computer.fp) != null -> Presence.short(link.computer)
            link.lostAt > 0 -> "Connection lost"
            else -> "Not reachable"
        }
        LinkState.Idle -> null
    }
    // The scene shows the link: lively teal when connected, an amber pulse while it looks for the computer, grey and still when the
    // computer is asleep or out of reach.
    val asleep = state is LinkState.Offline && Store.sleptAt(context, link.computer.fp) > 0
    SceneMoodEffect(when (state) {
        is LinkState.Connected -> SceneMood(hue = 172f, tint = android.graphics.Color.argb(40, 60, 200, 190), energy = 1.25f)
        is LinkState.Connecting -> SceneMood(hue = 40f, tint = android.graphics.Color.argb(70, 245, 180, 60), energy = 1.6f, pulse = .45f, glyphs = listOf("…", "↔", "•", "?"))
        is LinkState.Offline -> if (asleep) SceneMood(hue = 240f, energy = .3f, hush = .45f, glyphs = listOf("z", "☾", "·")) else SceneMood(energy = .25f, hush = .7f, glyphs = listOf("✕", "·", "•"))
        LinkState.Idle -> SceneMood()
    })
    LaunchedEffect(connected) { if (connected) WonderMood.celebrate(listOf(">", "_", "✓", "✦")) }
    // Offline or asleep, no rings spread at all: the water is still until the computer is back.
    SideEffect { SceneFeed.state = if (state is LinkState.Offline) "offline" else "" }

    WonderApp(
        appName = "Ripple",
        about = "Ripple",
        title = link.computer.name,
        subtitle = subtitle,
        onBack = { open(Screen.Home) },
        actions = {
            ToolbarButton(WonderIcons.Add, "New session", { showNew = true }, enabled = connected)
            Box {
                ToolbarButton(WonderIcons.Visibility, if (showMonitor) "Back to the terminal" else "How Claude is doing", { showMonitor = !showMonitor }, enabled = connected || showMonitor, tint = if (showMonitor) wonderPalette().accent else null)
                // How many are being watched.
                if (watching > 0) Box(Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 4.dp).size(16.dp).clip(RoundedCornerShape(50)).background(Color(0xFF2E9E44)), contentAlignment = Alignment.Center) {
                    Text("$watching", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold, lineHeight = 10.sp)
                }
            }
            if (showFiles) ToolbarButton(WonderIcons.Folder, "Files", { open(Screen.Files(fp, info?.cwd ?: "")) })
        },
        menu = listOfNotNull(
            info?.let { WonderMenuItem("Rename session", WonderIcons.Edit) { renaming = it } },
            // The switch is in the tab row; without that row it is here.
            if (!showTabs && terminal != null) WonderMenuItem(if (terminal.pcSize.collectAsState().value) "Fit the terminal to this phone" else "Show the terminal at the computer's size", WonderIcons.Code) { terminal.usePcSize(!terminal.pcSize.value) } else null,
            info?.let { WonderMenuItem("End session", WonderIcons.Close, danger = true) { link.dismiss(it.id) } },
            if (connected) WonderMenuItem("Computer usage", WonderIcons.Speed) { if (usage != null) showStats = true else toast(if (usageState.old) friendlyError("unknown request", link.computer.name) else "Reading the computer…") } else null,
            if (connected && Store.clipSync(context)) WonderMenuItem("Clipboard history", WonderIcons.ContentPaste) { clips = true } else null,
            if (connected) WonderMenuItem("Remote desktop (see and control the screen)", WonderIcons.Cast) { open(Screen.Desktop(fp)) } else null,
            WonderMenuItem("Notepads and folders (with Scribble)", WonderIcons.Notes) { open(Screen.Notepads(fp)) },
            if (connected && showPower) WonderMenuItem("Sleep the computer", WonderIcons.Bedtime) { confirmSleep = true } else null,
            if (connected && showPower) WonderMenuItem("Lock the computer", WonderIcons.Lock) {
                scope.launch {
                    val r = withContext(Dispatchers.IO) { link.ask(JSONObject().put("op", "power").put("action", "lock")) }
                    toast(r.fold({ "Locked ${link.computer.name}" }, { friendlyError(it.message, link.computer.name) }))
                }
            } else null,
            // Offer the one that applies: the computer says whether it is in eco mode (an older Ripple there can't, so both show).
            if (connected && showPower && eco != true) WonderMenuItem("Eco mode (stay reachable, use less power)", WonderIcons.Bedtime) {
                scope.launch {
                    val r = withContext(Dispatchers.IO) { link.ask(JSONObject().put("op", "power").put("action", "eco")) }
                    toast(r.fold({ "${link.computer.name} is in eco mode: screen off, low power, still reachable. Use “Leave eco mode” to go back." }, { friendlyError(it.message, link.computer.name) }))
                    if (r.isSuccess) eco = true
                }
            } else null,
            if (connected && showPower && eco != false) WonderMenuItem(if (eco == null) "Leave eco mode (if it is in it)" else "Leave eco mode", WonderIcons.Bolt) {
                scope.launch {
                    val r = withContext(Dispatchers.IO) { link.ask(JSONObject().put("op", "power").put("action", "eco_off")) }
                    toast(r.fold({ "${link.computer.name} is back to normal power" }, { friendlyError(it.message, link.computer.name) }))
                    if (r.isSuccess) eco = false
                }
            } else null,
            if (!connected && showPower) WonderMenuItem("Wake the computer", WonderIcons.Bolt) {
                scope.launch { toast(withContext(Dispatchers.IO) { Wake.send(link.computer) }) }
            } else null,
            WonderMenuItem("Reconnect", WonderIcons.Refresh) { link.reconnectNow() },
            if (connected) WonderMenuItem("Update Ripple on ${link.computer.name}", WonderIcons.Download) { updating = true } else null,
        ),
        settings = { RippleSettings() },
    ) {
        Column(Modifier.fillMaxSize()) {
            if (showUsage && connected) { if (usage != null) UsageStrip(usage) { showStats = true } else UsageNote(usageState.old, link.computer.name) }
            // Connection banner while not connected.
            when (val s = state) {
                is LinkState.Connecting -> Banner { LoadingStatus(s.step, compact = true, detail = if (s.attempt > 1) "Attempt ${s.attempt}" else null) }
                is LinkState.Offline -> Banner {
                    var left by remember(s) { mutableLongStateOf((s.retryAt - System.currentTimeMillis()) / 1000) }
                    LaunchedEffect(s) { while (left > 0) { delay(1000); left = (s.retryAt - System.currentTimeMillis()) / 1000 } }
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(WonderIcons.Warning, null, tint = wonderPalette().warning)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            val why = remember(s) { Presence.explain(link.computer, s.message, link.lostAt) }
                            Text(why.first, style = MaterialTheme.typography.titleSmall)
                            Text(why.second, style = MaterialTheme.typography.bodySmall, color = wonderPalette().secondaryText)
                            if (s.retryAt > 0) Text(if (left > 0) "Trying again in ${left}s" else "Trying again…", style = MaterialTheme.typography.bodySmall, color = wonderPalette().secondaryText)
                        }
                        WButton("Wake", { scope.launch { toast(withContext(Dispatchers.IO) { Wake.send(link.computer) }) } }, kind = ButtonKind.Plain)
                        WButton("Try now", { link.reconnectNow() })
                    }
                }
                else -> {}
            }
            val newer = ComputerUpdate.ready[fp]
            if (connected && newer != null && ComputerUpdate.runs[fp]?.phase != ComputerUpdate.Phase.RUNNING) Banner {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (newer.isEmpty()) "${link.computer.name} has an older Ripple (${link.computer.json.optString("version")})" else "Ripple $newer is ready for ${link.computer.name}", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    WButton("Later", { ComputerUpdate.ready.remove(fp) }, kind = ButtonKind.Plain)
                    WButton("Update", { updating = true }, kind = ButtonKind.Primary)
                }
            }
            ComputerUpdate.runs[fp]?.let { r -> if (r.phase == ComputerUpdate.Phase.RUNNING && !updating) Banner { LoadingStatus(r.steps.lastOrNull()?.text ?: "Updating Ripple on ${link.computer.name}", compact = true) } }
            // Session tabs.
            if (showTabs) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).scrollRow().padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    sessions.forEach { s ->
                        Box {
                            SessionTab(s, s.id == current && !showMonitor, onClick = { current = s.id; showMonitor = false }, onLong = { tabMenu = s })
                            DropdownMenu(tabMenu == s, { tabMenu = null }) { MenuBack { tabMenu = null };
                                DropdownMenuItem({ Text("Rename") }, { tabMenu = null; renaming = s })
                                DropdownMenuItem({ Text("Files in this folder") }, { tabMenu = null; open(Screen.Files(fp, s.cwd)) })
                                DropdownMenuItem({ Text("End session") }, {
                                    tabMenu = null
                                    link.dismiss(s.id)
                                })
                            }
                        }
                    }
                    Spacer(Modifier.width(4.dp))
                    SessionTabAdd { showNew = true }
                }
                if (terminal != null && !showMonitor) SizeSwitch(terminal)
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (showMonitor) {
                    RippleMonitorPane(link, sessions, connected) { id -> current = id; showMonitor = false }
                } else if (terminal != null) {
                    key(terminal) {
                        TerminalPane(terminal.session, Modifier.fillMaxSize(), mods, onViewReady = { termView = it }, onTap = { terminal.takeBack() })
                    }
                    if (!terminal.connected && !terminal.isEnded && state !is LinkState.Connected) {
                        Text(
                            if (Store.gone(context, link.computer.fp).let { it != null && it.why != "restart" }) "Keys you type are sent when it's back" else "Reconnecting… keys you type are sent when it's back",
                            Modifier.align(Alignment.TopCenter).padding(8.dp).clip(RoundedCornerShape(50))
                                .background(Color(0xE0202326)).padding(horizontal = 14.dp, vertical = 6.dp),
                            color = Color.White, fontSize = 12.sp
                        )
                    }
                    if (terminal.isEnded) {
                        Banner(Modifier.align(Alignment.BottomCenter)) {
                            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("This session has ended.", Modifier.weight(1f))
                                // Only forgets it on this phone. It never closes anything on the computer.
                                WButton("Close", { val id = terminal.sessionId; val alive = link.isRunning(id); link.forget(id); if (!alive) current = -1 })
                            }
                        }
                    }
                } else if (connected) {
                    EmptyState("No sessions running", "Start one to use ${link.computer.name}'s terminal. It keeps running when you leave.", icon = WonderIcons.Code,
                        action = { WButton("Start a session", { showNew = true }, kind = ButtonKind.Primary, icon = WonderIcons.Add) })
                } else if (state !is LinkState.Offline) {
                    LoadingPane((state as? LinkState.Connecting)?.step ?: "Connecting to ${link.computer.name}…")
                }
            }
            if (!showMonitor && terminal != null && Store.extraKeys(context)) {
                ExtraKeys({ termView }, mods,
                    onPaste = {
                        val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
                        val text = clip?.getItemAt(0)?.coerceToText(context)?.toString()
                        if (text != null) terminal.session.emulator?.paste(text)
                    },
                    onKeyboard = {
                        termView?.let { v -> v.requestFocus(); context.getSystemService(InputMethodManager::class.java).toggleSoftInput(0, 0) }
                    })
            }
        }
    }
    // Copied text follows you between this phone and the computer while this screen is open.
    DisposableEffect(link, connected) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        val l = ClipboardManager.OnPrimaryClipChangedListener { ClipSync.current(context)?.let { ClipSync.toComputer(context, link, it) } }
        cm.addPrimaryClipChangedListener(l)
        onDispose { cm.removePrimaryClipChangedListener(l) }
    }
    val resumedNow = rememberIsResumed()
    LaunchedEffect(resumedNow, connected) { if (resumedNow && connected) { delay(400); ClipSync.current(context)?.let { ClipSync.toComputer(context, link, it) } } }
    if (updating) ComputerUpdateDialog(link) { updating = false }
    if (clips) ClipHistoryDialog(link) { clips = false }
    if (showStats) usage?.let { UsageDialog(link.computer.name, it) { showStats = false } }
    if (confirmSleep) SleepDialog(link.computer, onDismiss = { confirmSleep = false }) { every, forMinutes ->
        confirmSleep = false
        scope.launch {
            val r = withContext(Dispatchers.IO) { link.ask(SleepChoice.request(context, link.computer.fp, every, forMinutes)) }
            if (r.isSuccess) SleepChoice.slept(context, link.computer.fp, every)
            toast(r.fold({ "${link.computer.name} is going to sleep. " + SleepChoice.summary(every, forMinutes) }, { friendlyError(it.message, link.computer.name) }))
        }
    }
    if (showNew) NewSessionDialog(link, info?.cwd, onDismiss = { showNew = false }) { id -> showNew = false; current = id }
    renaming?.let { s ->
        InputDialog("Rename session", "Name", s.name, "Rename", { renaming = null }) { name ->
            renaming = null
            scope.launch(Dispatchers.IO) { runCatching { link.request(JSONObject().put("op", "rename").put("id", s.id).put("name", name)) } }
        }
    }
    @Suppress("UNUSED_EXPRESSION") refresh
}

/** Small switch at the end of the tabs: text that fits this phone, or the whole width of the computer's window (smaller, pinch to zoom). */
@Composable
private fun SizeSwitch(t: RemoteTerminal) {
    val p = wonderPalette()
    val pc by t.pcSize.collectAsState()
    val shape = RoundedCornerShape(if (LocalLook.current == WonderLook.BLISS) 3.dp else 9.dp)
    @Composable
    fun Half(label: String, what: String, on: Boolean, pick: () -> Unit) {
        Box(Modifier.background(if (on) p.accent else Color.Transparent).clickable(onClickLabel = what, onClick = pick).padding(horizontal = 8.dp, vertical = 8.dp)) {
            Text(label, color = if (on) Color.White else p.text, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
    Row(Modifier.padding(end = 6.dp).clip(shape).background(p.panel).border(1.dp, p.fieldBorder, shape)) {
        Half("Phone", "Fit the text to this phone", !pc) { t.usePcSize(false) }
        Half("PC", "Show the computer's whole window, smaller", pc) { t.usePcSize(true) }
    }
}

@Composable
private fun Banner(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val p = wonderPalette()
    Box(modifier.fillMaxWidth().background(p.panel).border(1.dp, p.panelBorder)) { content() }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SessionTab(s: SessionInfo, selected: Boolean, onClick: () -> Unit, onLong: () -> Unit) {
    val p = wonderPalette()
    val shape = RoundedCornerShape(if (LocalLook.current == WonderLook.BLISS) 3.dp else 10.dp)
    val bg = if (selected) Brush.verticalGradient(listOf(p.accent.lighten(.35f), p.accent, p.accent.darken(.12f)))
    else Brush.verticalGradient(if (p.dark) listOf(Color(0xFF3A3F47), Color(0xFF2B2F35)) else listOf(Color.White, Color(0xFFE6E8EB)))
    val label = s.name.ifBlank { s.program }
    val busy = s.idleSecs < 3
    Row(
        Modifier.padding(horizontal = 3.dp).clip(shape).background(bg).border(1.dp, if (selected) p.accent.darken(.3f) else p.fieldBorder, shape)
            .combinedClickable(onClick = onClick, onLongClick = onLong).padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(7.dp).clip(RoundedCornerShape(50)).background(if (busy) Color(0xFF34C759) else if (selected) Color.White.copy(.6f) else p.secondaryText.copy(.5f)))
        Spacer(Modifier.width(7.dp))
        Column {
            Text(label, color = if (selected) Color.White else p.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 150.dp))
            if (s.program.isNotBlank() && s.program != label) Text(s.program, color = if (selected) Color.White.copy(.8f) else p.secondaryText, fontSize = 10.sp, maxLines = 1)
        }
    }
}

@Composable
private fun SessionTabAdd(onClick: () -> Unit) {
    val p = wonderPalette()
    Box(Modifier.size(34.dp).clip(RoundedCornerShape(50)).border(1.dp, p.fieldBorder, RoundedCornerShape(50)).combinedClickableCompat(onClick), contentAlignment = Alignment.Center) {
        Icon(WonderIcons.Add, "New session", tint = p.accent, modifier = Modifier.size(18.dp))
    }
}

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.combinedClickableCompat(onClick: () -> Unit) = this.combinedClickable(onClick = onClick)

@Composable
fun NewSessionDialog(link: Link, currentCwd: String?, onDismiss: () -> Unit, onStarted: (Int) -> Unit) {
    val context = LocalContext.current
    val recents = remember { Store.recentFolders(context, link.computer.fp) }
    // New sessions start at home; the current folder and recents are one tap away as chips.
    var folder by remember { mutableStateOf(link.computer.home) }
    var command by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val quick = remember { Store.quickCommands(context) }
    val scope = rememberCoroutineScope()
    fun start(cmd: String, dir: String, label: String) {
        busy = true; error = null
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    link.request(JSONObject().put("op", "new").put("cwd", dir).put("command", cmd.ifBlank { null }).put("name", label.ifBlank { null }).put("cols", RemoteTerminal.lastCols).put("rows", RemoteTerminal.lastRows))
                }
            }
            busy = false
            r.onSuccess { Store.rememberFolder(context, link.computer.fp, dir); onStarted(it.optInt("id")) }.onFailure { error = it.message }
        }
    }
    WonderDialog(
        onDismissRequest = onDismiss,
        title = { Text("New session") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Field(folder, { folder = it }, "Folder")
                val home = link.computer.home
                val chips = (listOfNotNull(currentCwd) + recents + listOf(home)).distinct().take(6)
                Row(Modifier.scrollRow(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    chips.forEach { f -> Chip(f.replaceFirst(home, "~").ifBlank { "/" }, f == folder, { folder = f }, WonderIcons.Folder) }
                }
                Field(command, { command = it }, "Run (optional)", supporting = "Leave empty for a shell. A command runs in its own session, which ends when it exits.")
                Field(name, { name = it }, "Tab name (optional)")
                if (quick.isNotEmpty()) {
                    SectionLabel("Quick commands")
                    quick.forEach { q -> ListRow(q.label.ifBlank { q.command }, subtitle = listOf(q.command, q.folder).filter { it.isNotBlank() }.joinToString(" · "), icon = WonderIcons.PlayArrow, onClick = { start(q.command, q.folder.ifBlank { folder }, q.label) }) }
                }
                if (busy) LoadingStatus("Starting the session…", compact = true)
                error?.let { Text(it, color = wonderPalette().danger) }
            }
        },
        confirmButton = { WButton("Start", { start(command, folder, name) }, kind = ButtonKind.Primary, enabled = !busy) },
        dismissButton = { WButton("Cancel", onDismiss, kind = ButtonKind.Plain) },
    )
}
