package dev.wonderdesk.ripple

import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.border
import androidx.compose.material3.Text
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import dev.wonderdesk.shared.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

data class RemoteEntry(val name: String, val dir: Boolean, val size: Long, val mtime: Long, val hidden: Boolean)

@Composable
fun FilesScreen(fp: String, startPath: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val link = remember(fp) { Ripple.link(fp) } ?: run { onBack(); return }
    LaunchedEffect(Unit) { link.start() }
    val state by link.state.collectAsState()
    val home = link.computer.home.ifBlank { "~" }
    var path by rememberSaveable(fp) { mutableStateOf(startPath.ifBlank { home }) }
    var entries by remember { mutableStateOf<List<RemoteEntry>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var showHidden by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf<String?>(null) }
    var busyProgress by remember { mutableStateOf<Float?>(null) }
    var busyDetail by remember { mutableStateOf<String?>(null) }
    var selected by remember(path) { mutableStateOf(setOf<String>()) }
    // What was chosen to copy or move, until it is put down in another folder.
    var carried by remember { mutableStateOf<Pair<List<String>, Boolean>?>(null) }
    var stop by remember { mutableStateOf(false) }
    var canStop by remember { mutableStateOf(false) }
    var sort by remember { mutableStateOf(Store.fileSort(context)) }
    var sorting by remember { mutableStateOf(false) }
    var zipping by remember { mutableStateOf<List<String>?>(null) }
    var about by remember { mutableStateOf<List<RemoteEntry>?>(null) }
    var renaming by remember { mutableStateOf<RemoteEntry?>(null) }
    var deleting by remember { mutableStateOf<List<RemoteEntry>>(emptyList()) }
    var newFolder by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val toast = LocalToast.current
    val listState = rememberLazyListState()

    fun child(e: RemoteEntry) = path.trimEnd('/') + "/" + e.name

    // Where you have been, like a browser: Back returns to the previous folder (at the same place in the list), not just its parent.
    var history by rememberSaveable(fp) { mutableStateOf(listOf<String>()) }
    val scrollAt = remember { mutableMapOf<String, Int>() }
    var restoreTo by remember { mutableIntStateOf(0) }
    fun go(to: String) {
        if (to == path) return
        scrollAt[path] = listState.firstVisibleItemIndex
        history = (history + path).takeLast(50); restoreTo = 0; path = to
    }
    fun back(): Boolean {
        val prev = history.lastOrNull() ?: return false
        history = history.dropLast(1); restoreTo = scrollAt[prev] ?: 0; path = prev
        return true
    }
    fun parentOf(p: String) = p.trimEnd('/').substringBeforeLast('/').ifBlank { "/" }

    LaunchedEffect(path, reload, state is LinkState.Connected) {
        if (state !is LinkState.Connected) return@LaunchedEffect
        error = null
        val r = withContext(Dispatchers.IO) { runCatching { link.request(JSONObject().put("op", "ls").put("path", path)) } }
        r.onSuccess { o ->
            path = o.optString("path", path)
            val a = o.optJSONArray("entries")
            entries = (0 until (a?.length() ?: 0)).map { i -> a!!.getJSONObject(i).let { RemoteEntry(it.optString("name"), it.optBoolean("dir"), it.optLong("size"), it.optLong("mtime"), it.optBoolean("hidden")) } }
            listState.scrollToItem(restoreTo.coerceAtMost((entries?.size ?: 1) - 1).coerceAtLeast(0)); restoreTo = 0
        }.onFailure { error = it.message; entries = emptyList() }
    }

    fun work(label: String, block: suspend () -> Unit) {
        busy = label; busyProgress = null; busyDetail = null
        scope.launch {
            try { block() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { toast(friendlyError(e.message, link.computer.name)) }
            busy = null; canStop = false
        }
    }

    /** Something the computer does by itself, for as many files and folders as you like. */
    fun job(label: String, done: String, kind: String, paths: List<String>, to: String?) {
        if (busy != null) { toast("Wait until this is done: $busy"); return }
        selected = emptySet(); stop = false
        work(label) {
            canStop = true
            try { FileJobs.run(context, link, kind, paths, to, { stop }) { s -> busyProgress = s.part; busyDetail = s.now.ifBlank { null } }; toast(done) }
            finally { reload++ }
        }
    }

    val upload = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        work("Sending ${uris.size} file${if (uris.size == 1) "" else "s"}…") {
            uris.forEachIndexed { i, u ->
                val (name, _) = Transfers.displayName(context, u)
                busy = "Sending $name (${i + 1} of ${uris.size})"
                withContext(Dispatchers.IO) {
                    Transfers.upload(context, fp, u, path, onProgress = { t, pct -> busyDetail = t; busyProgress = pct / 100f }, notify = false)
                }
            }
            toast("Sent to ${path.replaceFirst(home, "~")}")
            reload++
        }
    }

    fun open(e: RemoteEntry, share: Boolean, choose: Boolean = false) {
        // A note inside a folder that is kept on this phone: open that copy, so edits go back to the computer.
        if (!share && !choose && e.name.substringAfterLast('.', "").lowercase() in setOf("md", "markdown", "txt")) {
            val kept = FolderSync.all(context).firstOrNull { it.fp == fp && child(e).startsWith(it.remote.trimEnd('/') + "/") }
            val copy = kept?.let { java.io.File(it.local, child(e).removePrefix(it.remote.trimEnd('/') + "/")) }
            if (copy?.isFile == true && NoteLinks.openInScribble(context, copy.path)) return
        }
        // Any other text file opens in Scribble where it is, on the computer: edits are saved straight back and no copy is left on this phone.
        if (!share && !choose && e.size < 4L * 1024 * 1024 && e.name.substringAfterLast('.', "").lowercase() in setOf("md", "markdown", "txt", "text", "org", "csv", "log", "json", "xml", "yaml", "yml", "ini", "conf", "srt", "tex", "rst", "adoc") &&
            context.packageManager.getLaunchIntentForPackage("dev.wonderdesk.scribble") != null) {
            val doc = android.provider.DocumentsContract.buildDocumentUri("dev.wonderdesk.ripple.files", "$fp|${child(e)}")
            val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(e.name.substringAfterLast('.', "").lowercase())?.takeIf { it.startsWith("text/") } ?: "text/plain"
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(doc, type).setPackage("dev.wonderdesk.scribble")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            intent.clipData = android.content.ClipData.newRawUri(e.name, doc)
            if (runCatching { context.startActivity(intent) }.isSuccess) return
        }
        // A picture or video opens with the rest of its folder to swipe through; Back comes back here.
        if (!share && !choose && mediaType(e.name) != null) {
            val near = entries.orEmpty().filter { !it.dir && (showHidden || !it.hidden) && mediaType(it.name) != null }.arranged(sort.first, sort.second)
            val at = near.indexOfFirst { it.name == e.name }
            if (at >= 0) {
                // Around the one you opened: Android can't hand over thousands at once.
                val from = (at - 250).coerceAtLeast(0); val part = near.subList(from, minOf(near.size, from + 500))
                val uris = part.map { liveUri(fp, child(it), it) }
                val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uris[at - from], mediaType(e.name)).setClassName("dev.wonderdesk.memories", "dev.wonderdesk.memories.MainActivity")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("dev.wonderdesk.FOLDER_INDEX", at - from)
                intent.clipData = android.content.ClipData.newRawUri("folder", uris[0]).apply { uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) } }
                if (runCatching { context.startActivity(intent) }.isSuccess) return
            }
        }
        // Videos and music open in Memories or Bliss Player right away and are read as they play, instead of downloading first.
        if (!share) {
            val t = MimeTypeMap.getSingleton().getMimeTypeFromExtension(e.name.substringAfterLast('.', "").lowercase()) ?: ""
            val player = when { t.startsWith("video/") -> "dev.wonderdesk.memories"; t.startsWith("audio/") -> "com.blissplayer.music.debug"; else -> null }
            if (player != null) {
                val live = liveUri(fp, child(e), e)
                val intent = Intent(Intent.ACTION_VIEW).setDataAndType(live, t).setPackage(player).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                intent.clipData = android.content.ClipData.newRawUri(e.name, live)
                if (runCatching { context.startActivity(intent) }.isSuccess) return
            }
        }
        work("Opening ${e.name}…") {
            val f = withContext(Dispatchers.IO) { Transfers.downloadToCache(context, fp, child(e)) { t, pct -> busyDetail = t; busyProgress = pct / 100f } }
            val uri = FileProvider.getUriForFile(context, "dev.wonderdesk.ripple.share", f)
            val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(e.name.substringAfterLast('.', "").lowercase()) ?: "*/*"
            val intent = if (share) Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri)
            else Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            runCatching { context.startActivity(Intent.createChooser(intent, if (share) "Share ${e.name}" else "Open ${e.name} with")) }
                .onFailure { toast("No app here can open ${e.name}") }
        }
    }

    fun shareAll(list: List<RemoteEntry>) {
        if (list.size == 1) { open(list[0], true); return }
        work("Getting ${list.size} files to share…") {
            val uris = list.mapIndexed { i, e -> busy = "Getting ${e.name} (${i + 1} of ${list.size})"
                FileProvider.getUriForFile(context, "dev.wonderdesk.ripple.share", withContext(Dispatchers.IO) { Transfers.downloadToCache(context, fp, child(e)) { t, pct -> busyDetail = t; busyProgress = pct / 100f } }) }
            val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.clipData = android.content.ClipData.newRawUri("files", uris[0]).apply { uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) } }
            context.startActivity(Intent.createChooser(intent, "Share ${list.size} files"))
        }
    }

    /** Keeps the folder on this phone, in step with the computer, and opens it in Scribble. */
    fun openAsVault(dir: String) {
        val name = dir.trimEnd('/').substringAfterLast('/')
        if (!FolderSync.allowed()) {
            toast("Turn on all files access for Ripple, then try again")
            runCatching { context.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).setData(Uri.parse("package:" + context.packageName))) }
            return
        }
        work("Copying $name to this phone…") {
            val f = withContext(Dispatchers.IO) {
                val before = FolderSync.all(context).map { it.id }
                FolderSync.add(context, fp, dir).also { f ->
                    try { FolderSync.sync(context, f) } catch (e: Exception) { if (f.id !in before) FolderSync.remove(context, f.id); throw RuntimeException(friendlyError(e.message, link.computer.name)) }
                    FolderSync.follow(context, f)
                }
            }
            if (!FolderSync.openInScribble(context, f)) toast("Install Wonderdesk Scribble to edit this folder")
        }
    }

    val shown = remember(entries, showHidden, sort) { entries?.filter { showHidden || !it.hidden }?.arranged(sort.first, sort.second) }
    val chosen = shown.orEmpty().filter { it.name in selected }
    val choosing = chosen.isNotEmpty()
    val on = state is LinkState.Connected
    fun count(n: Int) = if (n == 1) "1 item" else "$n items"
    BackHandlerCompat(enabled = choosing || history.isNotEmpty()) { if (choosing) selected = emptySet() else back() }

    WonderApp(
        appName = "Ripple", about = "Ripple",
        title = if (choosing) "${chosen.size} selected" else path.substringAfterLast('/').ifBlank { "/" },
        subtitle = "${link.computer.name} · ${path.replaceFirst(home, "~")}",
        // The arrow steps back through the folders you opened; the cross leaves Files from wherever you are.
        onBack = { if (choosing) selected = emptySet() else if (!back()) onBack() },
        actions = {
            if (choosing) {
                ToolbarButton(WonderIcons.ContentCopy, "Copy", { carried = chosen.map { child(it) } to false; selected = emptySet(); toast("Go to a folder and tap Copy here") })
                ToolbarButton(WonderIcons.ContentCut, "Move", { carried = chosen.map { child(it) } to true; selected = emptySet(); toast("Go to a folder and tap Move here") })
                ToolbarButton(WonderIcons.Delete, "Delete", { deleting = chosen }, enabled = on)
                ToolbarButton(WonderIcons.SelectAll, "Select all", { selected = if (chosen.size == shown.orEmpty().size) emptySet() else shown.orEmpty().map { it.name }.toSet() })
            } else {
                ToolbarButton(WonderIcons.ArrowUpward, "Up to the folder above", { go(parentOf(path)) }, enabled = path != "/")
                ToolbarButton(WonderIcons.UploadFile, "Send files here", { upload.launch(arrayOf("*/*")) }, enabled = on)
                ToolbarButton(WonderIcons.CreateNewFolder, "New folder", { newFolder = true }, enabled = on)
                ToolbarButton(WonderIcons.Close, "Close Files", onBack)
            }
        },
        menu = if (choosing) listOfNotNull(
            if (chosen.size == 1) WonderMenuItem("Rename", WonderIcons.DriveFileRenameOutline) { renaming = chosen[0] } else null,
            WonderMenuItem("Compress to ZIP", WonderIcons.FolderZip) { zipping = chosen.map { child(it) } },
            if (chosen.all { !it.dir && isArchive(it.name) }) WonderMenuItem("Unpack here", WonderIcons.Unarchive) { job("Unpacking ${count(chosen.size)}…", "Unpacked", "unzip", chosen.map { child(it) }, path) } else null,
            if (chosen.none { it.dir }) WonderMenuItem("Save to this phone", WonderIcons.Download) {
                val list = chosen; selected = emptySet(); toast("Saving ${count(list.size)} to Downloads")
                // Not tied to this screen: it goes on when you leave.
                Thread { list.forEach { e -> Transfers.downloadToDownloads(context, fp, child(e), e.name) } }.start()
            } else null,
            if (chosen.none { it.dir }) WonderMenuItem("Share", WonderIcons.Share) { shareAll(chosen); selected = emptySet() } else null,
            if (chosen.size == 1 && !chosen[0].dir) WonderMenuItem("Open with…", WonderIcons.OpenInNew) { open(chosen[0], false, choose = true); selected = emptySet() } else null,
            if (chosen.size == 1 && chosen[0].dir) WonderMenuItem("Edit in Scribble, kept in sync", WonderIcons.Notes) { openAsVault(child(chosen[0])); selected = emptySet() } else null,
            WonderMenuItem(if (chosen.size == 1) "Copy path" else "Copy paths", WonderIcons.ContentPaste) {
                context.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("Path", chosen.joinToString("\n") { child(it) }))
                selected = emptySet(); toast("Copied")
            },
            WonderMenuItem("Properties", WonderIcons.Info) { about = chosen },
        ) else listOfNotNull(
            WonderMenuItem("Sort by…", WonderIcons.Sort) { sorting = true },
            WonderMenuItem("Select all", WonderIcons.SelectAll) { selected = shown.orEmpty().map { it.name }.toSet() },
            WonderMenuItem(if (showHidden) "Hide hidden files" else "Show hidden files", WonderIcons.Visibility) { showHidden = !showHidden },
            if (path != home && path != "/" && on) WonderMenuItem("Edit folder in Scribble", WonderIcons.Notes) { openAsVault(path) } else null,
            WonderMenuItem("Refresh", WonderIcons.Refresh) { reload++ },
        ),
    ) {
        Column(Modifier.fillMaxSize()) {
            // Places
            Row(Modifier.fillMaxWidth().scrollRow().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Chip("Home", path == home, { go(home) }, WonderIcons.Home)
                if (link.computer.sharedDir.isNotBlank()) Chip("Ripple folder", path == link.computer.sharedDir, { go(link.computer.sharedDir) }, WonderIcons.FolderOpen)
                link.sessions.value.map { it.cwd }.filter { it.isNotBlank() && it != home }.distinct().take(5).forEach { d ->
                    Chip(d.substringAfterLast('/'), path == d, { go(d) }, WonderIcons.Code)
                }
                Chip("/", path == "/", { go("/") }, WonderIcons.Storage)
            }
            // Where you are, one tap per folder: jump straight back up to any of them.
            PathBar(path, home) { go(it) }
            // Only where there are notes: over a folder of pictures it was just in the way (the menu has it for any folder).
            if (path != home && path != "/" && on && busy == null && !choosing && carried == null && shown.orEmpty().any { !it.dir && it.name.endsWith(".md", true) }) WButton("Edit this folder in Scribble", { openAsVault(path) },
                Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 6.dp), icon = WonderIcons.Notes, kind = ButtonKind.Primary)
            busy?.let { LoadingStatus(it, Modifier.fillMaxWidth(), progress = busyProgress, detail = busyDetail, compact = true) }
            if (busy != null && canStop) WButton(if (stop) "Stopping…" else "Stop", { stop = true }, Modifier.padding(horizontal = 12.dp).padding(bottom = 6.dp), enabled = !stop)
            val list = shown
            Box(Modifier.weight(1f).fillMaxWidth()) { when {
                state !is LinkState.Connected -> LoadingPane((state as? LinkState.Connecting)?.step ?: (state as? LinkState.Offline)?.message ?: "Connecting to ${link.computer.name}…")
                list == null -> LoadingPane("Reading ${path.replaceFirst(home, "~")}…")
                error != null -> EmptyState("Can't open this folder", error!!, icon = WonderIcons.Error)
                else -> {
                    if (list.isEmpty()) EmptyState("Empty folder", "Send files here with the upload button.", icon = WonderIcons.FolderOpen)
                    LazyColumn(state = listState, contentPadding = PaddingValues(12.dp)) {
                        itemsIndexed(list, key = { _, e -> e.name }) { i, e ->
                            val sel = e.name in selected
                            fun flip() { selected = if (sel) selected - e.name else selected + e.name }
                            ListRow(
                                e.name,
                                Modifier.panelItem(i, list.size),
                                subtitle = if (e.dir) DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(e.mtime)) else "${Notifier.human(e.size)} · ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(e.mtime))}",
                                icon = iconFor(e), tint = if (e.dir) androidx.compose.ui.graphics.Color(0xFF3D8BFD) else androidx.compose.ui.graphics.Color(0xFF6B7078),
                                chevron = e.dir && !choosing, selected = sel,
                                trailing = if (choosing) ({ androidx.compose.material3.Checkbox(sel, { flip() }) }) else null,
                                onLongClick = { flip() },
                                onClick = { if (choosing) flip() else if (e.dir) go(child(e)) else open(e, share = false) },
                            )
                        }
                    }
                }
            } }
            carried?.let { (what, move) -> if (!choosing) {
                val p = wonderPalette(); val shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp)
                Row(Modifier.padding(12.dp).fillMaxWidth().clip(shape).background(p.panel).border(1.dp, p.panelBorder, shape).padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text(if (what.size == 1) what[0].substringAfterLast('/') else count(what.size), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    WButton("Cancel", { carried = null }, kind = ButtonKind.Plain)
                    WButton(if (move) "Move here" else "Copy here", { if (busy == null) { carried = null; job(if (move) "Moving…" else "Copying…", if (move) "Moved" else "Copied", if (move) "mv" else "cp", what, path) } }, kind = ButtonKind.Primary, enabled = on && busy == null)
                }
            } }
        }
    }
    renaming?.let { e ->
        InputDialog("Rename", "Name", e.name, "Rename", { renaming = null }) { n ->
            renaming = null; selected = emptySet()
            work("Renaming…") { withContext(Dispatchers.IO) { link.request(JSONObject().put("op", "mv").put("path", child(e)).put("to", path.trimEnd('/') + "/" + n)) }; reload++ }
        }
    }
    if (deleting.isNotEmpty()) ConfirmDialog(if (deleting.size == 1) "Delete ${deleting[0].name}?" else "Delete ${deleting.size} items?",
        (if (deleting.any { it.dir }) "Folders are deleted with everything in them. " else "") + "This is on ${link.computer.name}, which has no recycle bin for it, so it can't be undone.", "Delete", {
            val paths = deleting.map { child(it) }; deleting = emptyList()
            job("Deleting ${count(paths.size)}…", "Deleted", "rm", paths, null)
        }, { deleting = emptyList() }, danger = true)
    zipping?.let { what -> InputDialog("Compress to ZIP", "Name", (if (what.size == 1) what[0].substringAfterLast('/').let { n -> n.substringBeforeLast('.').ifEmpty { n } } else path.substringAfterLast('/').ifBlank { "Files" }) + ".zip", "Compress", { zipping = null }) { n ->
        zipping = null
        job("Compressing ${count(what.size)}…", "Compressed", "zip", what, path.trimEnd('/') + "/" + n.replace('/', '-').let { if (it.endsWith(".zip", true)) it else "$it.zip" })
    } }
    if (sorting) WonderDialog(onDismissRequest = { sorting = false }, title = { Text("Sort by") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            fun set(by: FileSort, down: Boolean) { sort = by to down; Store.setFileSort(context, by, down) }
            Segmented(FileSort.entries.map { it.label }, sort.first.ordinal) { set(FileSort.entries[it], sort.second) }
            Segmented(listOf("Ascending", "Descending"), if (sort.second) 1 else 0) { set(sort.first, it == 1) }
        }
    }, confirmButton = { WButton("Done", { sorting = false }, kind = ButtonKind.Primary) })
    about?.let { list -> AboutFiles(link, path, list) { about = null } }
    if (newFolder) InputDialog("New folder", "Name", "", "Create", { newFolder = false }) { n ->
        newFolder = false
        work("Creating $n…") { withContext(Dispatchers.IO) { link.request(JSONObject().put("op", "mkdir").put("path", path.trimEnd('/') + "/" + n)) }; reload++ }
    }
}

/** A link other apps can read on demand, as if the file were on this phone. */
private fun liveUri(fp: String, path: String, e: RemoteEntry): Uri = Uri.parse("content://dev.wonderdesk.ripple.link").buildUpon().appendPath("file").appendPath(fp).appendQueryParameter("path", path)
    .appendQueryParameter("name", e.name).appendQueryParameter("v", "${e.size}-${e.mtime}").build()

private fun mediaType(name: String) = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())?.takeIf { it.startsWith("image/") || it.startsWith("video/") }

private fun isArchive(name: String) = name.lowercase().let { n -> listOf(".zip", ".jar", ".tar", ".tar.gz", ".tgz", ".tar.xz", ".tar.zst", ".tar.bz2", ".7z", ".rar").any { n.endsWith(it) } }

@Composable
private fun AboutFiles(link: Link, dir: String, list: List<RemoteEntry>, onDismiss: () -> Unit) {
    val p = wonderPalette()
    var size by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(list) { size = withContext(Dispatchers.IO) { runCatching { list.sumOf { e -> if (e.dir) link.request(JSONObject().put("op", "du").put("path", dir.trimEnd('/') + "/" + e.name)).optLong("size") else e.size } }.getOrDefault(-1L) } }
    WonderDialog(onDismissRequest = onDismiss, title = { Text(if (list.size == 1) list[0].name else "${list.size} items") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val line: @Composable (String, String) -> Unit = { k, v -> Row { Text(k, Modifier.width(90.dp), color = p.secondaryText); Text(v) } }
            line("Size", size?.let { if (it < 0) "Couldn't be measured" else Notifier.human(it) } ?: "Measuring…")
            line("Where", dir)
            if (list.size == 1) { line("Kind", if (list[0].dir) "Folder" else list[0].name.substringAfterLast('.', "").uppercase().ifBlank { "File" }); line("Changed", DateFormat.getDateTimeInstance(DateFormat.LONG, DateFormat.SHORT).format(Date(list[0].mtime))) }
        }
    }, confirmButton = { WButton("Done", onDismiss, kind = ButtonKind.Primary) })
}

/** "~ › Projects › site": each folder in the path is a button. The last one (where you are) is highlighted. */
@Composable
private fun PathBar(path: String, home: String, onGo: (String) -> Unit) {
    val p = wonderPalette()
    val underHome = home.length > 1 && (path == home || path.startsWith(home.trimEnd('/') + "/"))
    val parts = ArrayList<Pair<String, String>>()   // label to full path
    if (underHome) {
        parts += "~" to home
        path.removePrefix(home.trimEnd('/')).trim('/').split('/').filter { it.isNotEmpty() }.fold(home.trimEnd('/')) { acc, n -> (acc + "/" + n).also { parts += n to it } }
    } else {
        parts += "/" to "/"
        path.trim('/').split('/').filter { it.isNotEmpty() }.fold("") { acc, n -> ("$acc/$n").also { parts += n to it } }
    }
    val scroll = rememberScrollState()
    LaunchedEffect(path) { scroll.animateScrollTo(scroll.maxValue) }
    Row(Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 12.dp).padding(bottom = 6.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        parts.forEachIndexed { i, (label, full) ->
            val last = i == parts.lastIndex
            Text(label, Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                .background(if (last) p.accent.copy(alpha = .16f) else androidx.compose.ui.graphics.Color.Transparent)
                .clickable(enabled = !last) { onGo(full) }.padding(horizontal = 8.dp, vertical = 5.dp),
                color = if (last) p.accent else p.text, style = MaterialTheme.typography.labelLarge,
                fontWeight = if (last) androidx.compose.ui.text.font.FontWeight.SemiBold else null, maxLines = 1)
            if (!last) Icon(WonderIcons.ChevronRight, null, Modifier.size(16.dp), tint = p.secondaryText)
        }
    }
}

@Composable
private fun BackHandlerCompat(enabled: Boolean, onBack: () -> Unit) = androidx.activity.compose.BackHandler(enabled, onBack)

fun iconFor(e: RemoteEntry) = when {
    e.dir -> WonderIcons.Folder
    else -> when (e.name.substringAfterLast('.', "").lowercase()) {
        "png", "jpg", "jpeg", "gif", "webp", "svg", "bmp", "heic" -> WonderIcons.Image
        "mp4", "mkv", "webm", "mov", "avi" -> WonderIcons.Movie
        "mp3", "flac", "ogg", "wav", "m4a", "opus" -> WonderIcons.MusicNote
        "pdf" -> WonderIcons.PictureAsPdf
        "zip", "tar", "gz", "xz", "7z", "rar", "zst", "bz2" -> WonderIcons.FolderZip
        "apk" -> WonderIcons.Android
        "kt", "rs", "py", "js", "ts", "c", "h", "cpp", "java", "sh", "go", "rb", "kts", "toml", "json", "yml", "yaml", "xml", "html", "css" -> WonderIcons.Code
        "md", "txt", "log" -> WonderIcons.Description
        else -> WonderIcons.InsertDriveFile
    }
}
