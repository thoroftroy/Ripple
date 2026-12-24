package dev.wonderdesk.ripple

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.wonderdesk.ripple.net.Native
import dev.wonderdesk.shared.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * A note that lives in two places: a Markdown file on this phone (edited in Wonderdesk Scribble) and the same file in a folder
 * on a computer. Whichever side changed is copied to the other; if both changed, the phone's version wins and the computer's is
 * kept next to it so nothing is lost.
 */
data class NoteLink(val id: String, val fp: String, val name: String, val local: String, val remoteDir: String, val pushed: Long = 0L, val remoteStamp: Long = 0L, val tidied: Boolean = false,
    /** The file's name on the computer. Differs from the phone's after a rename that hasn't reached the computer yet. */
    val remoteName: String = File(local).name) {
    val file: File get() = File(local)
    fun toJson() = JSONObject().put("id", id).put("fp", fp).put("name", name).put("local", local).put("remoteDir", remoteDir).put("pushed", pushed).put("remoteStamp", remoteStamp).put("tidied", tidied).put("remoteName", remoteName)
    /** Holds words the computer doesn't have yet. */
    fun waiting() = file.exists() && (file.lastModified() != pushed && !(file.length() == 0L && pushed == 0L) || remoteName != file.name && pushed != 0L)
}

object NoteLinks {
    private fun prefs(c: Context) = c.getSharedPreferences("note_links", Context.MODE_PRIVATE)
    @Synchronized fun all(c: Context): List<NoteLink> = runCatching {
        val a = JSONArray(prefs(c).getString("links", "[]")); (0 until a.length()).map { i -> a.getJSONObject(i).let { NoteLink(it.getString("id"), it.getString("fp"), it.getString("name"), it.getString("local"), it.getString("remoteDir"), it.optLong("pushed"), it.optLong("remoteStamp"), it.optBoolean("tidied"), it.optString("remoteName").ifEmpty { File(it.getString("local")).name }) } }
    }.getOrDefault(emptyList())
    @Synchronized private fun save(c: Context, l: List<NoteLink>) = prefs(c).edit().putString("links", JSONArray(l.map { it.toJson() }).toString()).apply()
    @Synchronized fun add(c: Context, n: NoteLink) = save(c, all(c) + n)
    @Synchronized fun remove(c: Context, id: String) = save(c, all(c).filter { it.id != id })
    @Synchronized private fun update(c: Context, n: NoteLink) = save(c, all(c).map { if (it.id == n.id) n else it })

    private fun byPath(c: Context, path: String) = all(c).firstOrNull { it.local == path }

    /** Scribble gave a note's file another name (its title was changed): keep following it. */
    @Synchronized fun moved(c: Context, from: String, to: String) {
        val n = byPath(c, from) ?: return
        if (byPath(c, to) != null) return
        update(c, n.copy(local = to, name = File(to).nameWithoutExtension))
    }

    /** What to tell the person writing the note at [path]: the words, and whether something is still waiting to go out. Null when it isn't a Ripple note. */
    fun status(c: Context, path: String): Pair<String, Boolean>? {
        val n = byPath(c, path) ?: return null
        val name = Store.computer(c, n.fp)?.name ?: "your computer"
        val connected = (Ripple.link(n.fp)?.handle ?: 0L) != 0L
        return when {
            Presence.phoneOffline() -> "This phone is offline. Your note is saved here and goes to $name once you're back online" to true
            connected && n.waiting() -> "Sending to $name" to false
            connected -> (if (n.pushed == 0L) "Goes to $name as you write" else "Saved on $name too") to false
            Ripple.link(n.fp)?.state?.value is LinkState.Connecting && n.waiting().not() -> "Connecting to $name. Your note is saved on this phone" to true
            else -> "$name can't be reached right now. Your note is saved on this phone and is sent as soon as it can be" to true
        }
    }

    /** Sends one note now, connecting first if needed. Blocking. If it can't go out, Android runs [NoteJob] when there is a network. */
    fun send(c: Context, path: String) {
        val n = byPath(c, path) ?: return
        NoteJob.schedule(c)
        Transfers.handle(c, n.fp, 25_000)
        syncOne(c, n)
    }

    /** Notes in Ripple's folder on this phone that no computer gets: earlier versions lost track of a note when its title was changed. */
    fun strays(c: Context): List<File> {
        val known = all(c).map { it.local }.toSet()
        return File(defaultFolder()).listFiles { f -> f.isFile && f.length() > 0 && f.extension.lowercase() in setOf("md", "txt") && f.path !in known }?.sortedByDescending { it.lastModified() }.orEmpty()
    }

    fun defaultFolder() = File(android.os.Environment.getExternalStorageDirectory(), "Documents/Ripple Notes").path
    /** Where notes go on the computer unless you pick a folder: inside Ripple's own folder, next to everything else Ripple keeps there. */
    fun defaultRemote(home: String) = home.ifBlank { "~" }.trimEnd('/') + "/Ripple/notes"
    private fun oldDefaultRemote(home: String) = home.ifBlank { "~" }.trimEnd('/') + "/Notes"
    const val DUPLICATES = "Duplicates (safe to delete)"

    /** Makes the local file (empty if new) and the link. */
    fun create(c: Context, fp: String, name: String, localDir: String, remoteDir: String): NoteLink {
        val safe = name.trim().replace(Regex("[\\\\/:*?\"<>|]"), " ").ifBlank { "Notes" }
        val f = File(localDir, if (safe.contains('.')) safe else "$safe.md").also { it.parentFile?.mkdirs(); if (!it.exists()) it.writeText("") }
        return NoteLink(java.util.UUID.randomUUID().toString(), fp, f.nameWithoutExtension, f.path, remoteDir).also { add(c, it) }
    }

    /** Starts syncing a note that is already on this phone. One of the same name on the computer is kept beside it. */
    fun adopt(c: Context, fp: String, f: File, remoteDir: String) = add(c, NoteLink(java.util.UUID.randomUUID().toString(), fp, f.nameWithoutExtension, f.path, remoteDir, tidied = true))

    /** Opens the note in Scribble, which saves straight into the file. */
    fun openInScribble(c: Context, n: NoteLink) = openInScribble(c, n.local)
    fun openInScribble(c: Context, path: String): Boolean {
        NoteJob.schedule(c)
        val i = c.packageManager.getLaunchIntentForPackage("dev.wonderdesk.scribble") ?: return false
        i.putExtra("path", path).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return runCatching { c.startActivity(i) }.isSuccess
    }

    private fun req(h: Long, o: JSONObject): JSONObject? = runCatching { JSONObject(Native.request(h, o.toString())) }.getOrNull()
    private fun ls(h: Long, path: String): List<JSONObject> = req(h, JSONObject().put("op", "ls").put("path", path))?.optJSONArray("entries")
        ?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty()

    /**
     * One-time tidy for notes made by Ripple 0.8.1 and earlier: those saved in ~/Notes move into ~/Ripple/notes, and the
     * "Note (2).md", "Note (3).md"... copies that every sync used to leave behind are moved into a "Duplicates (safe to delete)"
     * folder beside the note, nothing deleted.
     */
    private fun tidy(c: Context, n: NoteLink, h: Long, home: String): NoteLink {
        var dir = n.remoteDir.trimEnd('/')
        val name = n.file.name
        if (home.isNotBlank() && (dir == oldDefaultRemote(home) || dir == "~/Notes")) {
            val target = defaultRemote(home)
            req(h, JSONObject().put("op", "mkdir").put("path", target))
            if (stat(h, "$target/$name") == null && stat(h, "$dir/$name") != null) req(h, JSONObject().put("op", "mv").put("path", "$dir/$name").put("to", "$target/$name"))
            // Its old duplicates go along into the new folder's Duplicates folder.
            moveDuplicates(h, dir, name, target)
            dir = target
        }
        moveDuplicates(h, dir, name, dir)
        // Send the phone's copy once more: the file left on the computer is often the blank first copy, with the words in a duplicate.
        // remoteStamp stays as it was (a move keeps the time), so a note edited on the computer is still noticed and kept.
        return change(c, n.id) { it.copy(remoteDir = dir, tidied = true, pushed = if (n.file.length() > 0) 0L else n.pushed) } ?: n
    }

    private fun moveDuplicates(h: Long, from: String, name: String, toDir: String) {
        val stem = name.substringBeforeLast('.'); val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        val dup = Regex("^" + Regex.escape(stem) + " \\(\\d+\\)" + Regex.escape(ext) + "$")
        val copies = ls(h, from).filter { !it.optBoolean("dir") && dup.matches(it.optString("name")) }
        if (copies.isEmpty()) return
        val bin = "$toDir/$DUPLICATES"
        req(h, JSONObject().put("op", "mkdir").put("path", bin))
        copies.forEach { e -> val nm = e.optString("name"); req(h, JSONObject().put("op", "mv").put("path", "$from/$nm").put("to", "$bin/$nm")) }
    }

    /** The computer's copy, or null when there is none. Throws when the computer didn't answer: that must never be taken for "no file there". */
    private fun stat(h: Long, path: String): JSONObject? = try { JSONObject(Native.request(h, JSONObject().put("op", "stat").put("path", path).toString())).optJSONObject("entry") }
        catch (e: RuntimeException) { if (e.message?.contains("doesn't exist") == true) null else throw e }

    private val busy = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /** Brings one link up to date. Returns what happened, or null when nothing needed doing. Needs a live connection; throws when it fails halfway. */
    fun syncOne(c: Context, link0: NoteLink): String? = synchronized(busy.getOrPut(link0.id) { Any() }) {
        var n = all(c).firstOrNull { it.id == link0.id } ?: return null   // as it is now: another sync may just have finished
        val link = Ripple.link(n.fp) ?: return null
        val h = link.handle; if (h == 0L) return null
        if (!n.tidied) n = tidy(c, n, h, link.computer.home)
        val f = n.file; val dir = n.remoteDir.trimEnd('/')
        // Renamed here: rename the computer's file too, unless that name is taken there.
        if (n.remoteName != f.name && f.exists()) {
            if (stat(h, "$dir/${n.remoteName}") != null && stat(h, "$dir/${f.name}") == null)
                JSONObject(Native.request(h, JSONObject().put("op", "mv").put("path", "$dir/${n.remoteName}").put("to", "$dir/${f.name}").toString())).optString("error").takeIf { it.isNotEmpty() }?.let { throw RuntimeException(it) }
            n = change(c, n.id) { it.copy(remoteName = f.name) } ?: return null
        }
        val remote = "$dir/${f.name}"
        val r = stat(h, remote)
        // A note you have only just made is empty until you type: there is nothing to send yet (that was the stream of blank notes).
        if (f.exists() && f.length() == 0L && n.pushed == 0L && r == null) return null
        val rStamp = r?.optLong("mtime") ?: 0L
        val here = f.lastModified()
        val localChanged = f.exists() && here != n.pushed
        val remoteChanged = r != null && rStamp != n.remoteStamp
        when {
            localChanged && !remoteChanged -> return push(c, n, h, remote)
            localChanged && remoteChanged -> {
                val theirs = Transfers.downloadToCache(c, n.fp, remote) { _, _ -> }
                if (theirs.readBytes().contentEquals(f.readBytes())) { change(c, n.id) { it.copy(pushed = here, remoteStamp = rStamp) }; return null }
                // Both sides changed: keep the computer's copy beside the phone's, then send the phone's. Not being able to keep it stops here.
                var kept: String? = null
                if (theirs.length() > 0) {
                    val tag = java.text.SimpleDateFormat("yyyy-MM-dd HH.mm.ss", java.util.Locale.US).format(java.util.Date())
                    val copy = File(f.parentFile, "${f.nameWithoutExtension} (from ${link.computer.name.replace(Regex("[\\\\/:*?\"<>|]"), " ")} $tag).${f.extension.ifEmpty { "md" }}")
                    theirs.copyTo(copy); kept = copy.name
                    if (copy.length() != theirs.length()) throw RuntimeException("Couldn't keep the computer's version on this phone")
                }
                return push(c, n, h, remote) + (kept?.let { "; the computer's version was kept as $it" } ?: "")
            }
            !f.exists() && r != null || remoteChanged -> {
                val got = Transfers.downloadToCache(c, n.fp, remote) { _, _ -> }
                if (f.lastModified() != here) return null   // written to here meanwhile: the next round sorts it out
                f.parentFile?.mkdirs()
                val part = File(f.parentFile, ".${f.name}.ripple-part"); got.copyTo(part, overwrite = true)
                if (!part.renameTo(f)) { part.delete(); throw RuntimeException("Couldn't save ${f.name} on this phone") }
                change(c, n.id) { it.copy(pushed = f.lastModified(), remoteStamp = rStamp) }
                c.contentResolver.notifyChange(FolderSync.CHANGED, null)
                return "Updated ${f.name} from ${link.computer.name}"
            }
        }
        return null
    }

    /** Changes a link as it is stored now, so a rename that arrived during a sync is not undone. */
    @Synchronized private fun change(c: Context, id: String, how: (NoteLink) -> NoteLink): NoteLink? = all(c).firstOrNull { it.id == id }?.let(how)?.also { update(c, it) }

    private fun push(c: Context, n: NoteLink, h: Long, remote: String): String {
        // The time before sending: words typed while it is on its way count as new and go out next.
        val stamp = n.file.lastModified()
        // Replace the computer's copy in place. Without this the computer saved every sync as a new "Note (2).md", "Note (3).md"...
        Transfers.upload(c, n.fp, android.net.Uri.fromFile(n.file), n.remoteDir, notify = false, overwrite = true)
        val st = stat(h, remote)
        change(c, n.id) { it.copy(pushed = stamp, remoteStamp = st?.optLong("mtime") ?: 0L) }
        return "Sent ${n.file.name} to ${Ripple.link(n.fp)?.computer?.name ?: "the computer"}"
    }

    /** Syncs every link (of computer [fp], or of all) whose computer is connected right now. */
    fun syncAll(c: Context, fp: String? = null): List<String> = all(c).filter { fp == null || it.fp == fp }.mapNotNull { n -> runCatching { syncOne(c, n) }.getOrNull() }
        .also { c.contentResolver.notifyChange(FolderSync.STATUS, null) }
}

/**
 * Sends notes and folder edits that are still waiting, even when neither Ripple nor Scribble is open. Android starts it when there is
 * a network, and again later (less and less often) while something is still waiting.
 */
class NoteJob : android.app.job.JobService() {
    @Volatile private var worker: Thread? = null
    override fun onStartJob(p: android.app.job.JobParameters): Boolean {
        Ripple.init(this)
        worker = Thread {
            val fps = waitingFor(this)
            fps.forEach { fp ->
                val link = Ripple.link(fp) ?: return@forEach
                val mine = !link.wanted
                runCatching { Transfers.handle(this, fp, 45_000); Outbox.flushAndWait(this, fp, 120); NoteLinks.syncAll(this, fp); FolderSync.catchUp(this) }
                // Don't leave a connection behind that nobody asked for.
                if (mine && !Ripple.onScreen && !LinkProvider.inUse()) link.stop()
            }
            if (worker != null) jobFinished(p, waitingFor(this).isNotEmpty())
        }.also { it.start() }
        return true
    }
    override fun onNetworkChanged(p: android.app.job.JobParameters) {}
    override fun onStopJob(p: android.app.job.JobParameters): Boolean { worker = null; return true }

    companion object {
        private const val ID = 7100
        private fun waitingFor(c: Context) = (NoteLinks.all(c).filter { it.waiting() }.map { it.fp } + FolderSync.waitingComputers(c) + Outbox.computers(c)).distinct()
        fun schedule(c: Context) {
            val js = c.getSystemService(android.app.job.JobScheduler::class.java)
            if (js.getPendingJob(ID) != null) return   // keeps its place in the queue
            runCatching { js.schedule(android.app.job.JobInfo.Builder(ID, android.content.ComponentName(c, NoteJob::class.java))
                .setRequiredNetworkType(android.app.job.JobInfo.NETWORK_TYPE_ANY).setMinimumLatency(60_000)
                .setBackoffCriteria(60_000, android.app.job.JobInfo.BACKOFF_POLICY_EXPONENTIAL).setPersisted(true).build()) }
        }
    }
}

@Composable
fun NotepadsScreen(fp: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    val link = remember(fp) { Ripple.link(fp) }
    val computerName = link?.computer?.name ?: "computer"
    val home = link?.computer?.home?.ifBlank { "~" } ?: "~"
    var rev by remember { mutableIntStateOf(0) }
    var ui by remember { mutableIntStateOf(0) }
    val links = remember(rev, ui) { NoteLinks.all(context).filter { it.fp == fp } }
    var adding by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<NoteLink?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var stopping by remember { mutableStateOf<SyncedFolder?>(null) }
    LaunchedEffect(link) { link?.start() }
    var strays by remember { mutableStateOf<List<File>>(emptyList()) }
    LaunchedEffect(rev, ui) { strays = withContext(Dispatchers.IO) { NoteLinks.strays(context) } }
    val connected by (link?.state ?: kotlinx.coroutines.flow.MutableStateFlow<LinkState>(LinkState.Idle)).collectAsState()
    // Sync now, then every 20 seconds while this screen is open and on screen.
    val resumed = rememberIsResumed()
    LaunchedEffect(connected, resumed) {
        while (resumed && connected is LinkState.Connected) {
            val done = withContext(Dispatchers.IO) { NoteLinks.syncAll(context) }
            if (done.isNotEmpty()) status = done.last()
            ui++; delay(20_000)
        }
    }
    WonderApp(appName = "Ripple", about = "Ripple", title = "Notepads", subtitle = computerName, onBack = onBack,
        actions = { ToolbarButton(WonderIcons.Add, "New notepad", { adding = true }) }) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("A notepad is a note you write in Scribble on this phone. Ripple keeps it in a folder on $computerName, so it is already there when you get to the computer.", style = MaterialTheme.typography.bodyMedium, color = wonderPalette().secondaryText)
            if (!android.os.Environment.isExternalStorageManager()) Panel { ListRow("Allow all files access", subtitle = "Needed so Scribble and Ripple can share the note's file", icon = WonderIcons.Storage, tint = Color(0xFFE39A12), chevron = true, onClick = { runCatching { context.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).setData(android.net.Uri.parse("package:" + context.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }, help = "Lets Ripple browse the phone's files so you can send them to the computer.") }
            if (connected !is LinkState.Connected) {
                val st = connected
                val why = if (Presence.phoneOffline() || st is LinkState.Offline) link?.let { Presence.explain(it.computer, (st as? LinkState.Offline)?.message ?: "", it.lostAt).first } else null
                Panel { ListRow(why ?: "Connecting to $computerName…", subtitle = "Notes are saved on this phone and sent when it is back.",
                    icon = WonderIcons.Warning, tint = Color(0xFFE39A12)) }
            }
            if (strays.isNotEmpty()) Panel(title = "Only on this phone", footer = "Found in Ripple's notes folder, but no computer gets them. Notes whose title was changed ended up here before Ripple 0.10.2.") {
                strays.take(6).forEachIndexed { i, f -> if (i > 0) PanelDivider(); ListRow(f.nameWithoutExtension, icon = WonderIcons.Notes, tint = Color(0xFF7A7F87), chevron = true, onClick = { NoteLinks.openInScribble(context, f.path) }) }
                PanelDivider()
                ListRow("Send ${if (strays.size == 1) "it" else "all ${strays.size}"} to $computerName", icon = WonderIcons.UploadFile, tint = Color(0xFF1E7FE8), onClick = {
                    strays.forEach { NoteLinks.adopt(context, fp, it, NoteLinks.defaultRemote(home)) }; NoteJob.schedule(context); rev++
                    scope.launch(Dispatchers.IO) { NoteLinks.syncAll(context, fp); ui++ } })
            }
            status?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = wonderPalette().success) }
            val folders = remember(rev, ui) { FolderSync.all(context).filter { it.fp == fp } }
            if (folders.isNotEmpty()) Panel(title = "Whole folders", footer = "Hold one to stop syncing it. Open more from Files, or from Scribble.") {
                folders.forEachIndexed { i, f ->
                    if (i > 0) PanelDivider()
                    ListRow(f.name, subtitle = FolderSync.status(context, f).text, icon = WonderIcons.FolderOpen, tint = Color(0xFF1C7C8C), chevron = true,
                        onLongClick = { stopping = f }, onClick = { if (!FolderSync.openInScribble(context, f)) toast("Install Wonderdesk Scribble to edit this folder") })
                }
            }
            if (links.isEmpty()) EmptyState("No notepads yet", "Make one for a project, like “Wonderdesk ideas” saved in your project folder on $computerName.", action = { WButton("New notepad", { adding = true }, icon = WonderIcons.NoteAdd, kind = ButtonKind.Primary) })
            else Panel {
                links.forEachIndexed { i, n ->
                    if (i > 0) PanelDivider()
                    val waiting = n.waiting()
                    ListRow(n.name, subtitle = n.remoteDir.replaceFirst(home, "~") + " on $computerName · " + (if (!waiting) (if (n.pushed == 0L) "empty so far" else "in sync") else if (connected is LinkState.Connected) "sending" else "saved here, waiting for $computerName"),
                        icon = WonderIcons.Notes, tint = Color(0xFF1E7FE8), chevron = true,
                        onLongClick = { removing = n },
                        onClick = { if (!NoteLinks.openInScribble(context, n)) toast("Install Wonderdesk Scribble to edit notepads") })
                }
            }
        }
    }
    if (adding) NewNotepadDialog(home, computerName, { adding = false }) { name, local, remote ->
        adding = false
        scope.launch(Dispatchers.IO) {
            val n = runCatching { NoteLinks.create(context, fp, name, local, remote) }.getOrNull()
            withContext(Dispatchers.Main) { if (n == null) toast("Couldn't create the note in that folder") else { rev++; NoteLinks.openInScribble(context, n) } }
        }
    }
    stopping?.let { f -> ConfirmDialog("Stop syncing “${f.name}”?", "The files stay on this phone and on $computerName. They just stop updating each other.", "Stop syncing", { FolderSync.remove(context, f.id); stopping = null; rev++ }, { stopping = null }) }
    removing?.let { n -> ConfirmDialog("Stop syncing “${n.name}”?", "The note stays on this phone and on $computerName. They just stop updating each other.", "Stop syncing", { NoteLinks.remove(context, n.id); removing = null; rev++ }, { removing = null }) }
}

@Composable
private fun NewNotepadDialog(home: String, computer: String, onDismiss: () -> Unit, onCreate: (String, String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var local by remember { mutableStateOf(NoteLinks.defaultFolder()) }
    var remote by remember { mutableStateOf(NoteLinks.defaultRemote(home)) }
    WonderDialog(onDismissRequest = onDismiss, title = { Text("New notepad") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Name") }, placeholder = { Text("Wonderdesk ideas") })
            OutlinedTextField(local, { local = it }, Modifier.fillMaxWidth(), label = { Text("Folder on this phone") })
            OutlinedTextField(remote, { remote = it }, Modifier.fillMaxWidth(), label = { Text("Folder on $computer") })
            Text("Put it anywhere you like, such as your project's folder, so the note lives with the work.", style = MaterialTheme.typography.bodySmall, color = wonderPalette().secondaryText)
        }
    }, confirmButton = { TextButton(onClick = { if (name.isNotBlank()) onCreate(name, local.trim(), remote.trim()) }, enabled = name.isNotBlank()) { Text("Create and open") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
