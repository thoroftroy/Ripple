package dev.wonderdesk.ripple

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import dev.wonderdesk.ripple.net.Native
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

/**
 * Machine-readable link for Wonderdesk apps (Wayfinder network shares). Unlike the
 * DocumentsProvider which Android only lets system pickers touch, this plain provider is
 * guarded by a signature permission, so our own apps can list and browse paired computers
 * automatically, with no picker scavenger hunt. Only apps signed with our key get in;
 * everyone else uses the system picker flow.
 */
class LinkProvider : ContentProvider() {
    companion object {
        const val AUTHORITY = "dev.wonderdesk.ripple.link"
        const val PERMISSION = "dev.wonderdesk.ripple.ACCESS_LINK"
        @Volatile private var lastUse = 0L
        /** True while another Wonderdesk app is working with a computer through Ripple (Scribble asks every few seconds with a note open). */
        fun inUse() = System.currentTimeMillis() - lastUse < 60_000
        private const val COMPUTERS = 1
        private const val LS = 2
        private const val FILE = 3
        private val MATCHER = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(AUTHORITY, "computers", COMPUTERS)
            addURI(AUTHORITY, "computers/*/ls", LS)
            addURI(AUTHORITY, "file/*", FILE)
        }
        private val io by lazy { HandlerThread("ripple-link").apply { start() }.let { Handler(it.looper) } }
    }

    override fun onCreate() = true

    private fun ready() { Ripple.init(context!!) }
    private fun fp(uri: Uri) = uri.pathSegments.getOrNull(1) ?: throw FileNotFoundException("no computer")

    /** Phone side paths must stay absolute. An old build once trimmed the leading
     *  slash, which turned /home/user/file into home/user/file. The daemon reads
     *  that as relative and answers that it does not exist. */
    private fun absPath(p: String): String = when {
        p.isEmpty() -> p
        p.startsWith("/") || p.startsWith("~") -> p
        else -> "/$p"
    }

    private fun handle(fp: String): Long = try {
        Transfers.handle(context!!, fp, 20_000)
    } catch (e: Exception) {
        throw FileNotFoundException(e.message)
    }

    private fun request(fp: String, req: JSONObject): JSONObject {
        val h = handle(fp)
        return try {
            JSONObject(Native.request(h, req.toString()))
        } catch (e: RuntimeException) {
            throw FileNotFoundException(e.message)
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
        ready()
        return when (MATCHER.match(uri)) {
            COMPUTERS -> {
                val c = MatrixCursor(projection ?: arrayOf("fp", "name", "summary", "home", "shared"))
                Store.computers(context!!).forEach { comp ->
                    val vals = mapOf<String, Any?>(
                        "fp" to comp.fp,
                        "name" to comp.name.ifBlank { "Computer" },
                        "summary" to "Ripple · ${comp.user.ifBlank { "computer" }}",
                        "home" to comp.home,
                        "shared" to comp.sharedDir,
                    )
                    c.newRow().let { r -> c.columnNames.forEach { r.add(vals[it]) } }
                }
                c
            }
            LS -> {
                val f = fp(uri)
                val raw = uri.getQueryParameter("path").orEmpty()
                val path = absPath(raw)
                val r = request(f, JSONObject().put("op", "ls").put("path", path))
                r.optString("error").takeIf { it.isNotEmpty() }?.let { throw FileNotFoundException(it) }
                val a = r.optJSONArray("entries")
                val c = MatrixCursor(projection ?: arrayOf("name", "dir", "size", "mtime", "hidden", "path"))
                if (a != null) for (i in 0 until a.length()) {
                    val e = a.getJSONObject(i)
                    val vals = mapOf<String, Any?>(
                        "name" to e.optString("name"),
                        "dir" to if (e.optBoolean("dir")) 1 else 0,
                        "size" to e.optLong("size"),
                        "mtime" to e.optLong("mtime"),
                        "hidden" to if (e.optBoolean("hidden")) 1 else 0,
                        "path" to ("/" + (path.trimEnd('/') + "/" + e.optString("name")).trim('/')),
                    )
                    c.newRow().let { row -> c.columnNames.forEach { row.add(vals[it]) } }
                }
                c
            }
            FILE -> {
                // Name and size, so a viewer that asks "what is this file?" gets an answer.
                val f = fp(uri)
                val path = absPath(uri.getQueryParameter("path") ?: throw FileNotFoundException("no path"))
                val mine = Outbox.pending(context!!, f, path)
                val st = if (mine != null) JSONObject().put("size", mine.length()) else request(f, JSONObject().put("op", "stat").put("path", path)).optJSONObject("entry")
                val c = MatrixCursor(projection ?: arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE))
                val vals = mapOf<String, Any?>(android.provider.OpenableColumns.DISPLAY_NAME to (uri.getQueryParameter("name")?.takeIf { it.isNotBlank() } ?: path.substringAfterLast('/')), android.provider.OpenableColumns.SIZE to (st?.optLong("size") ?: 0L))
                c.newRow().let { r -> c.columnNames.forEach { r.add(vals[it]) } }
                c
            }
            else -> throw FileNotFoundException(uri.toString())
        }
    }

    override fun getType(uri: Uri): String? = null

    /** Streams a remote file out ("r"), or collects an upload and pushes it on close ("w"). */
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        ready()
        if (uri.pathSegments.firstOrNull() != "file") throw FileNotFoundException(uri.toString())
        val f = fp(uri)
        val path = absPath(uri.getQueryParameter("path") ?: throw FileNotFoundException("no path"))
        val ctx = context!!
        // What was written here and isn't on the computer yet is the newest version there is.
        if (mode == "r") Outbox.pending(ctx, f, path)?.let { if (uri.getQueryParameter("thumb") == null) return ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) else throw FileNotFoundException("No preview yet") }
        // A small preview made by the computer (a few kilobytes instead of the whole picture): ?thumb=<longest side in pixels>.
        // A computer that hasn't been updated yet doesn't know the request, so this throws and the caller falls back to the full file.
        val thumb = uri.getQueryParameter("thumb")?.toIntOrNull()
        if (thumb != null && mode == "r") {
            val r = request(f, JSONObject().put("op", "thumb").put("path", path).put("size", thumb))
            r.optString("error").takeIf { it.isNotEmpty() }?.let { throw FileNotFoundException(it) }
            val bytes = android.util.Base64.decode(r.optString("jpeg"), android.util.Base64.DEFAULT)
            if (bytes.isEmpty()) throw FileNotFoundException("No preview")
            val pipe = ParcelFileDescriptor.createPipe()
            Thread {
                try { ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(bytes) } } catch (_: Exception) { runCatching { pipe[1].close() } }
            }.start()
            return pipe[0]
        }
        if (mode == "r") {
            val st = request(f, JSONObject().put("op", "stat").put("path", path))
            st.optString("error").takeIf { it.isNotEmpty() }?.let { throw FileNotFoundException(it) }
            if (st.optJSONObject("entry")?.optBoolean("dir") == true) throw FileNotFoundException("That's a folder")
            // Big files are read on demand through a seekable file, so a video starts at once and can jump around
            // without the whole file arriving first.
            val size = st.optJSONObject("entry")?.optLong("size") ?: 0L
            Outbox.reading(f, path, st.optJSONObject("entry")?.optLong("mtime") ?: 0L, size)
            val h = handle(f)
            if (size > 6L * 1024 * 1024 && android.os.Build.VERSION.SDK_INT >= 26) {
                val sm = ctx.getSystemService(android.os.storage.StorageManager::class.java)
                val reader = HandlerThread("ripple-link-read").apply { start() }
                return try { sm.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, RemoteFile(ctx, f, path, size) { reader.quitSafely() }, Handler(reader.looper)) }
                catch (e: Exception) { reader.quitSafely(); throw FileNotFoundException(e.message) }
            }
            // Stream through a pipe so the reader sees bytes from the start and can
            // report progress with ETA. Wayfinder copies this into its own cache file
            // before opening a viewer, so seeking still works on the final copy.
            // A stat check above already throws the real reason for missing paths.
            val pipe = ParcelFileDescriptor.createPipe()
            val readEnd = pipe[0]
            val writeEnd = pipe[1]
            Thread({
                try {
                    Native.download(h, writeEnd.fd, path) { }
                } catch (_: Exception) {
                } finally {
                    runCatching { writeEnd.close() }
                }
            }, "ripple-file-stream").apply { isDaemon = true; start() }
            return readEnd
        }
        return Outbox.write(ctx, f, path, mode, io) { tmp ->
            val h = handle(f)
            // A file that isn't there yet starts empty; any other trouble must not pass for an empty file.
            if (!request(f, JSONObject().put("op", "stat").put("path", path)).has("entry")) tmp.createNewFile()
            else ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_WRITE_ONLY).use { Native.download(h, it.fd, path) { } }
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        ready()
        // Android checks this when an app opens the provider; checked again here because call() has no check of its own.
        if (android.os.Binder.getCallingUid() != android.os.Process.myUid() && context!!.checkCallingPermission(PERMISSION) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw SecurityException("Only Wonderdesk apps can use this")
        lastUse = System.currentTimeMillis()
        if (method.startsWith("note_")) return try { notes(method, extras ?: Bundle()) } catch (e: Exception) { Bundle().apply { putString("error", e.message ?: "Something went wrong") } }
        if (method.startsWith("folder")) return try { folders(method, extras ?: Bundle()) } catch (e: Exception) { Bundle().apply { putString("error", e.message ?: "Something went wrong") } }
        return when (method) {
            // How a file on a computer is doing, for the app that has it open: is what was written there yet?
            "file_status" -> Bundle().apply { Outbox.status(context!!, Uri.parse(extras?.getString("uri") ?: return null))?.let { (s, t, n) -> putString("state", s); putString("text", t); putString("computer", n) } }
            "file_send" -> { Outbox.place(Uri.parse(extras?.getString("uri") ?: return null))?.let { Ripple.link(it.first)?.retrySoon(); Outbox.flush(context!!, it.first) }; Bundle() }
            // Files and folders by name under a folder. An older computer doesn't know this and says so in "error".
            "find" -> {
                val f = extras?.getString("fp") ?: return null
                val r = try { request(f, JSONObject().put("op", "find").put("path", absPath(extras.getString("path") ?: return null)).put("query", extras.getString("query") ?: "")) }
                    catch (e: Exception) { return Bundle().apply { putString("error", e.message ?: "Couldn't reach the computer") } }
                Bundle().apply { r.optString("error").takeIf { it.isNotEmpty() }?.let { putString("error", it) }; putString("entries", r.optJSONArray("entries")?.toString() ?: "[]"); putBoolean("more", r.optBoolean("more")) }
            }
            "mkdir" -> {
                val f = extras?.getString("fp") ?: return null
                val path = absPath(extras.getString("path") ?: return null)
                val r = request(f, JSONObject().put("op", "mkdir").put("path", path))
                r.optString("error").takeIf { it.isNotEmpty() }?.let { throw FileNotFoundException(it) }
                Bundle().apply { putString("path", path) }
            }
            "rm" -> {
                val f = extras?.getString("fp") ?: return null
                val path = absPath(extras.getString("path") ?: return null)
                Outbox.removed(context!!, f, path)
                val r = request(f, JSONObject().put("op", "rm").put("path", path))
                r.optString("error").takeIf { it.isNotEmpty() }?.let { throw FileNotFoundException(it) }
                Bundle()
            }
            "mv" -> {
                val f = extras?.getString("fp") ?: return null
                val path = absPath(extras.getString("path") ?: return null)
                val to = absPath(extras.getString("to") ?: return null)
                if (Outbox.pending(context!!, f, path) != null) Outbox.flushAndWait(context!!, f, 30)
                val r = request(f, JSONObject().put("op", "mv").put("path", path).put("to", to))
                r.optString("error").takeIf { it.isNotEmpty() }?.let { throw FileNotFoundException(it) }
                Bundle().apply { putString("path", to) }
            }
            // Many at once, whole folders too: started here, then asked about until it is finished.
            "file_job", "file_job_state" -> {
                val f = extras?.getString("fp") ?: return null
                val o = if (method == "file_job") FileJobs.startRequest(context!!, f, extras.getString("kind")!!, extras.getStringArrayList("paths")!!.map { absPath(it) }, extras.getString("to")?.let { absPath(it) })
                    else JSONObject().put("op", "file_job_state").put("job", extras.getInt("job")).put("stop", extras.getBoolean("stop"))
                Bundle().apply { putString("reply", try { request(f, o).toString() } catch (e: Exception) { JSONObject().put("error", e.message ?: "Couldn't reach the computer").toString() }) }
            }
            "stat" -> {
                val f = extras?.getString("fp") ?: return null
                val path = absPath(extras.getString("path") ?: return null)
                val r = request(f, JSONObject().put("op", "stat").put("path", path))
                r.optString("error").takeIf { it.isNotEmpty() }?.let { throw FileNotFoundException(it) }
                val e = r.optJSONObject("entry")
                Bundle().apply {
                    putString("name", e?.optString("name") ?: path.substringAfterLast('/'))
                    putBoolean("dir", e?.optBoolean("dir") == true)
                    putLong("size", e?.optLong("size") ?: 0L)
                    putLong("mtime", e?.optLong("mtime") ?: 0L)
                }
            }
            else -> null
        }
    }

    /** Single notes shared with a computer, for Scribble: how a note is doing, send it now, or follow it to a new name. */
    private fun notes(method: String, x: Bundle): Bundle {
        val c = context!!; val path = x.getString("path")!!
        when (method) {
            "note_status" -> NoteLinks.status(c, path)?.let { (text, held) -> return Bundle().apply { putString("text", text); putBoolean("waiting", held) } }
            "note_sync" -> NoteLinks.send(c, path)
            "note_moved" -> NoteLinks.moved(c, path, x.getString("to")!!)
            else -> throw RuntimeException("unknown request $method")
        }
        return Bundle()
    }

    /** Folders kept on the phone, for Scribble: list, find, open, sync, stop, and update an older computer. A failure comes back as "error". */
    private fun folders(method: String, x: Bundle): Bundle {
        val c = context!!
        fun describe(f: SyncedFolder): JSONObject {
            val s = FolderSync.status(c, f); val comp = Store.computer(c, f.fp)
            return JSONObject().put("id", f.id).put("fp", f.fp).put("computer", comp?.name ?: "Computer").put("name", f.name).put("remote", f.remote.replaceFirst(comp?.home?.ifBlank { null } ?: "\u0000", "~"))
                .put("local", f.local).put("status", s.text).put("busy", s.busy).put("ok", s.ok).put("old", s.oldComputer)
        }
        return when (method) {
            "folders" -> Bundle().apply {
                putString("folders", org.json.JSONArray(FolderSync.all(c).map { describe(it) }).toString())
                putBoolean("allowed", FolderSync.allowed())
            }
            "folder_find" -> {
                val r = request(x.getString("fp")!!, JSONObject().put("op", "find_dirs").put("path", "").put("query", x.getString("query")))
                r.optString("error").takeIf { it.isNotEmpty() }?.let { throw RuntimeException(it) }
                Bundle().apply { putString("dirs", r.getJSONArray("dirs").toString()) }
            }
            "folder_open" -> {
                val f = FolderSync.add(c, x.getString("fp")!!, absPath(x.getString("path")!!))
                Bundle().apply { putString("local", f.local); putString("id", f.id) }
            }
            // Waits for the sync, which also keeps this app awake until it is done.
            "folder_sync" -> {
                val f = FolderSync.holding(c, x.getString("path")!!) ?: throw RuntimeException("That folder isn't kept in sync")
                NoteJob.schedule(c)   // sends it later by itself if the computer can't be reached now
                FolderSync.sync(c, f); FolderSync.follow(c, f)
                Bundle()
            }
            "folder_stop" -> { FolderSync.remove(c, x.getString("id")!!); Bundle() }
            "folder_update_computer" -> { FolderSync.updateComputer(c, x.getString("fp")!!); Bundle() }
            else -> throw RuntimeException("unknown request $method")
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = 0
}
