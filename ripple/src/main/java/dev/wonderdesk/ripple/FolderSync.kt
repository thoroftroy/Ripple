package dev.wonderdesk.ripple

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import dev.wonderdesk.ripple.net.Native
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** A folder on a computer with a live copy on this phone, opened in Scribble like an Obsidian vault. */
data class SyncedFolder(val id: String, val fp: String, val remote: String, val local: String) {
    val name: String get() = remote.trimEnd('/').substringAfterLast('/').ifBlank { "Computer" }
    fun toJson() = JSONObject().put("id", id).put("fp", fp).put("remote", remote).put("local", local)
}

/**
 * Keeps folders the same on both sides. While connected, the computer says the moment something in a folder changes, and Scribble
 * says the moment a note is saved. Away from the computer the phone's copy keeps working and catches up on the next connection.
 * Deleted files go to the computer's Trash, or to ".trash" in Ripple Folders on the phone for 30 days.
 */
object FolderSync {
    data class Status(val text: String, val busy: Boolean = false, val ok: Boolean = false, val oldComputer: Boolean = false)

    val CHANGED: Uri = Uri.parse("content://${LinkProvider.AUTHORITY}/folders/changed")
    val STATUS: Uri = Uri.parse("content://${LinkProvider.AUTHORITY}/folders/status")
    private const val MAX_FILE = 25L * 1024 * 1024
    private val status = ConcurrentHashMap<String, Status>()
    private val locks = ConcurrentHashMap<String, Any>()
    private val watching = ConcurrentHashMap<String, Long>()
    private val waiting: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun prefs(c: Context) = c.getSharedPreferences("folders", Context.MODE_PRIVATE)
    private fun home() = File(Environment.getExternalStorageDirectory(), "Documents/Ripple Folders")
    private fun lock(id: String) = locks.getOrPut(id) { Any() }
    private fun baseFile(c: Context, id: String) = File(File(c.filesDir, "folders").apply { mkdirs() }, "$id.json")

    @Synchronized fun all(c: Context): List<SyncedFolder> = runCatching {
        val a = JSONArray(prefs(c).getString("list", "[]"))
        (0 until a.length()).map { i -> a.getJSONObject(i).let { SyncedFolder(it.getString("id"), it.getString("fp"), it.getString("remote"), it.getString("local")) } }
    }.getOrDefault(emptyList())
    @Synchronized private fun save(c: Context, l: List<SyncedFolder>) = prefs(c).edit().putString("list", JSONArray(l.map { it.toJson() }).toString()).apply()

    fun allowed() = Environment.isExternalStorageManager()

    /** Starts keeping [remote] on this phone (or returns it if it already is). Call [sync] next. */
    @Synchronized fun add(c: Context, fp: String, remote: String): SyncedFolder {
        val path = remote.trimEnd('/').ifBlank { "/" }
        all(c).firstOrNull { it.fp == fp && it.remote == path }?.let { return it }
        val name = path.substringAfterLast('/').ifBlank { "Computer" }
        val taken = all(c).map { it.local.lowercase() }.toSet()
        // A folder left by an earlier sync is reused only if it is empty; otherwise its old files would be sent to the computer.
        var dir = File(home(), name); var i = 2
        while (dir.path.lowercase() in taken || !dir.list().isNullOrEmpty()) dir = File(home(), "$name ${i++}")
        return SyncedFolder(java.util.UUID.randomUUID().toString(), fp, path, dir.path).also { save(c, all(c) + it) }
    }

    /** Stops syncing. The files stay on both sides. */
    fun remove(c: Context, id: String) {
        save(c, all(c).filter { it.id != id })
        watching.remove(id)?.let { runCatching { Native.closeStream(it) } }
        status.remove(id)
        synchronized(lock(id)) { baseFile(c, id).delete() }
        c.contentResolver.notifyChange(STATUS, null)
    }

    fun status(c: Context, f: SyncedFolder): Status {
        val name = Store.computer(c, f.fp)?.name ?: "the computer"
        val s = status[f.id]
        if (s != null && (s.busy || s.oldComputer)) return s
        if (Ripple.link(f.fp)?.handle ?: 0L == 0L) return Status(if (Presence.phoneOffline()) "This phone is offline. Edits are saved here and go to $name once you're back online"
            else "$name can't be reached right now. Edits are saved here and sent as soon as it can be")
        return s ?: Status("Waiting to sync")
    }

    private fun say(c: Context, f: SyncedFolder, s: Status) {
        if (status.put(f.id, s) != s) c.contentResolver.notifyChange(STATUS, null)
    }

    /** The folder on this phone that holds [path], if it is one of ours. */
    fun holding(c: Context, path: String) = all(c).firstOrNull { path == it.local || path.startsWith(it.local + "/") }

    /** Opens the phone's copy in Scribble as its vault. */
    fun openInScribble(c: Context, f: SyncedFolder): Boolean {
        val i = c.packageManager.getLaunchIntentForPackage("dev.wonderdesk.scribble") ?: return false
        i.putExtra("vault", f.local).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return runCatching { c.startActivity(i) }.isSuccess
    }

    // ---- while connected

    /** Called each time a computer connects: catch up, then follow its changes. */
    fun connected(c: Context, fp: String) = all(c).filter { it.fp == fp }.forEach { follow(c, it) }

    fun follow(c: Context, f: SyncedFolder) {
        val h = Ripple.link(f.fp)?.handle ?: 0L
        if (h == 0L) return
        synchronized(watching) { if (watching.containsKey(f.id)) return; watching[f.id] = 0L }
        Thread({
            var s = 0L
            try {
                // Watch first, then catch up, so a change in between is not missed.
                s = Native.open(h, JSONObject().put("op", "sync_watch").put("path", f.remote).toString())
                watching[f.id] = s
                Native.streamReply(s)
                var tries = 0
                while (runCatching { sync(c, f) }.isFailure && tries++ < 3) Thread.sleep(3000)
                while (true) {
                    Native.read(s) ?: break
                    // With the screen off, remember it and catch up when the screen comes on.
                    if (screenOn()) runCatching { sync(c, f) } else waiting += f.id
                }
            } catch (e: Exception) {
                if (old(e)) say(c, f, tooOld(c, f)) else if (!gone(c, f)) say(c, f, Status(e.message ?: "Couldn't watch the folder"))
            } finally {
                watching.remove(f.id)
                if (s != 0L) runCatching { Native.closeStream(s) }
                c.contentResolver.notifyChange(STATUS, null)
            }
        }, "ripple-folder").apply { isDaemon = true; start() }
    }

    /** Every half minute with the screen on: changes that arrived while it was off, and files edited here by other apps. */
    fun catchUp(c: Context) = all(c).forEach { f ->
        val link = Ripple.link(f.fp)
        if (link == null || link.handle == 0L) return@forEach
        follow(c, f)
        if (waiting.contains(f.id) || runCatching { localChanged(c, f) }.getOrDefault(false)) runCatching { sync(c, f) }
    }

    /** Computers with folder edits on this phone that they don't have yet. */
    fun waitingComputers(c: Context) = all(c).filter { f -> f.id in waiting || runCatching { localChanged(c, f) }.getOrDefault(false) }.map { it.fp }

    private fun old(e: Exception) = e.message?.contains("unknown request") == true
    private fun gone(c: Context, f: SyncedFolder) = all(c).none { it.id == f.id }
    private fun tooOld(c: Context, f: SyncedFolder) = Status("Ripple on ${Store.computer(c, f.fp)?.name ?: "the computer"} needs an update first", oldComputer = true)

    /**
     * Updates Ripple on the computer and restarts its service, from a terminal session there. Open terminals are restored afterwards,
     * but programs running in them stop, so this is only done when asked for.
     */
    fun updateComputer(c: Context, fp: String) {
        Transfers.handle(c, fp, 20_000)
        // Runs apart from the session, which ends at once: a session still open at the restart would be restored and run its command
        // again. It also restarts only when the running service's program has been replaced ("deleted" in /proc). "$$" is systemd's way to write "$".
        val d = "\$\$"
        val script = "sleep 8; PATH=${d}HOME/.local/bin:${d}PATH; ripple update; " +
            "readlink /proc/${d}(systemctl --user show -p MainPID --value ripple.service)/exe | grep -q deleted && systemctl --user restart ripple.service"
        val r = Ripple.link(fp)!!.request(JSONObject().put("op", "new").put("name", "Updating Ripple").put("cols", 80).put("rows", 24)
            .put("command", "systemd-run --user --collect --unit=ripple-update sh -c '$script'"))
        r.optString("error").takeIf { it.isNotEmpty() }?.let { throw RuntimeException(it) }
        all(c).filter { it.fp == fp }.forEach { status.remove(it.id) }
    }

    // ---- the sync itself

    private class Base(val files: HashMap<String, Pairing>, var dirs: Set<String>)

    private fun loadBase(c: Context, id: String): Base = runCatching {
        val o = JSONObject(baseFile(c, id).readText()); val fs = o.getJSONObject("files"); val ds = o.getJSONArray("dirs")
        val m = HashMap<String, Pairing>()
        fs.keys().forEach { k -> val a = fs.getJSONArray(k); m[k] = Pairing(Stamp(a.getLong(0), a.getLong(1)), Stamp(a.getLong(2), a.getLong(3))) }
        Base(m, (0 until ds.length()).map { ds.getString(it) }.toSet())
    }.getOrElse { Base(HashMap(), emptySet()) }

    private fun saveBase(c: Context, id: String, b: Base) {
        val fs = JSONObject(); b.files.forEach { (k, p) -> fs.put(k, JSONArray(listOf(p.phone.time, p.phone.size, p.computer.time, p.computer.size))) }
        val f = baseFile(c, id); val t = File(f.path + ".new")
        t.writeText(JSONObject().put("files", fs).put("dirs", JSONArray(b.dirs.toList())).toString()); t.renameTo(f)
    }

    private class Local(val files: HashMap<String, Stamp> = HashMap(), val dirs: HashSet<String> = HashSet(), val skip: HashSet<String> = HashSet())

    /** The same names the computer leaves out: hidden files and half-written ones. */
    private fun ignored(n: String) = n.startsWith(".") || n.endsWith(".tmp") || n.endsWith(".ripple-part") || n.endsWith(".scribble-tmp") || n.endsWith("~")

    private fun scan(root: File): Local {
        val out = Local()
        fun walk(d: File, rel: String) {
            // Unreadable is not the same as empty: never mistake it for "everything was deleted".
            val kids = d.listFiles() ?: throw RuntimeException("Can't read ${d.name} on this phone. Check that Ripple has all files access")
            for (f in kids) {
                if (ignored(f.name)) continue
                val p = if (rel.isEmpty()) f.name else "$rel/${f.name}"
                if (f.isDirectory) { out.dirs += p; walk(f, p) }
                else if (f.length() > MAX_FILE) out.skip += p
                else out.files[p] = stamp(f)
            }
        }
        walk(root, "")
        return out
    }

    private fun stamp(f: File) = Stamp(f.lastModified(), f.length())

    private fun localChanged(c: Context, f: SyncedFolder): Boolean {
        if (!allowed() || !File(f.local).isDirectory) return false
        val l = scan(File(f.local)); val b = loadBase(c, f.id)
        return l.files.any { (k, s) -> b.files[k]?.phone != s } || b.files.keys.any { it !in l.files && it !in l.skip } || l.dirs.any { it !in b.dirs }
    }

    /** Brings both sides together. Blocking; throws with a message for people when it can't. Returns true if files on the phone changed. */
    fun sync(c: Context, f: SyncedFolder): Boolean = synchronized(lock(f.id)) {
        if (gone(c, f)) return false
        try {
            if (!allowed()) throw RuntimeException("Ripple needs all files access to keep this folder on the phone")
            waiting -= f.id
            var changed = false; var round = 0
            do { val (here, again) = pass(c, f); changed = changed || here; round++ } while (again && round < 4)
            say(c, f, Status("In sync with ${Store.computer(c, f.fp)?.name ?: "the computer"}", ok = true))
            changed
        } catch (e: Exception) {
            waiting += f.id
            say(c, f, if (old(e)) tooOld(c, f) else Status(e.message ?: "Couldn't sync"))
            throw e
        }
    }

    private fun ask(link: Link, o: JSONObject): JSONObject {
        val r = link.request(o)
        r.optString("error").takeIf { it.isNotEmpty() }?.let { throw RuntimeException(it) }
        return r
    }

    private fun pass(c: Context, f: SyncedFolder): Pair<Boolean, Boolean> {
        val h = Transfers.handle(c, f.fp, 20_000)
        val link = Ripple.link(f.fp)!!
        val root = File(f.local)
        val base = loadBase(c, f.id)
        val r = ask(link, JSONObject().put("op", "sync_tree").put("path", f.remote))
        val there = HashMap<String, Stamp>()
        r.getJSONArray("files").let { a -> for (i in 0 until a.length()) a.getJSONArray(i).let { there[it.getString(0)] = Stamp(it.getLong(1), it.getLong(2)) } }
        fun strings(k: String) = r.getJSONArray(k).let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
        val thereDirs = strings("dirs")
        if (!root.isDirectory) { base.files.clear(); base.dirs = emptySet() }   // the copy was removed from the phone: fetch it again
        if (!root.isDirectory && !root.mkdirs()) throw RuntimeException("Couldn't make ${root.name} on this phone")
        val here = scan(root)
        // A whole side that is suddenly empty is far more likely cleared storage or a disk that isn't there than a wish to delete everything.
        if (base.files.size > 3 && here.files.isEmpty()) { base.files.clear(); base.dirs = emptySet() }
        if (base.files.size > 3 && there.isEmpty()) throw RuntimeException("The folder on ${link.computer.name} is empty now. The copy on this phone was kept and nothing was deleted")

        val steps = planFolder(here.files, there, base.files, here.dirs, thereDirs, base.dirs, strings("skip") + here.skip)
        val work = steps.count { it is Step.Download || it is Step.Upload || it is Step.Both }
        var done = 0; var changed = false; var again = false
        val failed = HashSet<String>()
        fun at(rel: String) = File(root, rel)
        fun far(rel: String) = f.remote.trimEnd('/') + "/" + rel
        fun fetch(rel: String, to: File) {
            to.parentFile?.mkdirs()
            val got = ParcelFileDescriptor.open(to, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_WRITE_ONLY).use { Native.download(h, it.fd, far(rel), null) }
            if (got != there[rel]!!.size) { to.delete(); again = true; throw Moved() }   // being written right now: look again
        }
        try {
            for (s in steps) try {
                if (s is Step.Download || s is Step.Upload || s is Step.Both) { done++; if (work > 2) say(c, f, Status("Copying $done of $work files", busy = true)) }
                when (s) {
                    is Step.Forget -> base.files.remove(s.rel)
                    is Step.MakeDirHere -> { at(s.rel).mkdirs(); changed = true }
                    is Step.MakeDirThere -> ask(link, JSONObject().put("op", "mkdir").put("path", far(s.rel)))
                    is Step.Download -> {
                        val to = at(s.rel); val part = File(to.parentFile, ".${to.name}.ripple-part")
                        fetch(s.rel, part)
                        // Edited here while it was arriving: leave it, the next round sorts it out.
                        val now = if (to.exists()) stamp(to) else null
                        if (now != here.files[s.rel]) { part.delete(); again = true; throw Moved() }
                        if (!part.renameTo(to)) { part.delete(); throw RuntimeException("Couldn't save ${to.name} on this phone") }
                        base.files[s.rel] = Pairing(stamp(to), there[s.rel]!!); changed = true
                    }
                    is Step.Upload -> {
                        val from = at(s.rel); val mine = stamp(from)
                        val req = JSONObject().put("op", "put").put("path", far(s.rel)).put("overwrite", true).put("quiet", true)
                        there[s.rel]?.let { req.put("if_mtime", it.time).put("if_size", it.size) } ?: req.put("if_absent", true)
                        val saved = JSONObject(ParcelFileDescriptor.open(from, ParcelFileDescriptor.MODE_READ_ONLY).use { Native.upload(h, it.fd, req.toString(), null) })
                        base.files[s.rel] = Pairing(mine, Stamp(saved.getLong("mtime_ms"), saved.getLong("size")))
                    }
                    is Step.Both -> {
                        val mine = at(s.rel); val was = stamp(mine)
                        val theirs = File(c.cacheDir, "folder-${f.id}"); fetch(s.rel, theirs)
                        if (theirs.readBytes().contentEquals(mine.readBytes())) base.files[s.rel] = Pairing(was, there[s.rel]!!)
                        else {
                            // Keep both: the phone's keeps the name, the computer's lands beside it.
                            val tag = "from ${link.computer.name.replace(Regex("[\\\\/:*?\"<>|]"), " ")} " + java.text.SimpleDateFormat("yyyy-MM-dd HH.mm.ss", java.util.Locale.US).format(java.util.Date())
                            val ext = mine.extension.let { if (it.isEmpty()) "" else ".$it" }
                            theirs.copyTo(File(mine.parentFile, "${mine.nameWithoutExtension} ($tag)$ext"), overwrite = true)
                            base.files[s.rel] = Pairing(Stamp(0, -1), there[s.rel]!!)
                            changed = true; again = true
                        }
                        theirs.delete()
                    }
                    is Step.DeleteHere -> {
                        val x = at(s.rel)
                        if (stamp(x) != here.files[s.rel]) { again = true; throw Moved() }
                        val bin = File(home(), ".trash/${root.name}").apply { mkdirs() }
                        val kept = File(bin, "${System.currentTimeMillis()}-${x.name}")
                        if (!x.renameTo(kept)) throw RuntimeException("Couldn't remove ${x.name} on this phone")
                        kept.setLastModified(System.currentTimeMillis())
                        base.files.remove(s.rel); changed = true
                    }
                    is Step.DeleteThere -> {
                        val t = there[s.rel]!!
                        ask(link, JSONObject().put("op", "sync_rm").put("path", far(s.rel)).put("if_mtime", t.time).put("if_size", t.size))
                        base.files.remove(s.rel)
                    }
                    is Step.RemoveDirHere -> { if (at(s.rel).delete()) changed = true else failed += s.rel }
                    is Step.RemoveDirThere -> runCatching { ask(link, JSONObject().put("op", "sync_rm").put("path", far(s.rel)).put("dir", true)) }
                        .onFailure { at(s.rel).mkdirs(); changed = true }   // something the phone doesn't see is in there: keep the folder
                }
            } catch (_: Moved) {
            } catch (e: RuntimeException) {
                // Changed on the computer between looking and writing: look again instead of overwriting it.
                if (e.message?.contains("changed: ") == true) again = true else throw e
            }
        } finally {
            base.dirs = (scan(root).dirs intersect (thereDirs + steps.filterIsInstance<Step.MakeDirThere>().map { it.rel } + steps.filterIsInstance<Step.Upload>().flatMap { parents(it.rel) })) + failed
            saveBase(c, f.id, base)
            if (changed) c.contentResolver.notifyChange(CHANGED, null)
        }
        File(home(), ".trash").walkBottomUp().filter { it.isFile && it.lastModified() < System.currentTimeMillis() - 30L * 86_400_000 }.forEach { it.delete() }
        return changed to again
    }

    private fun parents(rel: String) = generateSequence(rel.substringBeforeLast('/', "")) { it.substringBeforeLast('/', "") }.takeWhile { it.isNotEmpty() }.toList()
    private class Moved : Exception()
}
