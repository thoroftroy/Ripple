package dev.wonderdesk.ripple

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import dev.wonderdesk.ripple.net.Native
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Files other apps saved to a computer, kept on this phone until the computer really has them. They used to be sent once, in the
 * background, after the app had been told all was well: with the computer out of reach at that moment the edit was gone, without a word.
 * Until an entry is sent, reading the file gives back what was written here, so leaving a document and opening it again never shows old text.
 */
object Outbox {
    /** What the file on the computer was when it was read here: replacing it is only safe while it is still that. */
    private val bases = ConcurrentHashMap<String, Pair<Long, Long>>()
    /** When each file last arrived on its computer, and why the last try failed. */
    private val sent = ConcurrentHashMap<String, Long>()
    private val errors = ConcurrentHashMap<String, String>()
    @Volatile private var sending: String? = null
    /** Files an app has open for writing now. */
    private val writing = ConcurrentHashMap<String, Int>()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "ripple-outbox").apply { isDaemon = true } }
    private val lock = Object()

    private fun dir(c: Context) = File(c.filesDir, "outbox").apply { mkdirs() }
    private fun key(fp: String, path: String) = MessageDigest.getInstance("SHA-256").digest("$fp|$path".toByteArray()).take(12).joinToString("") { "%02x".format(it) }
    private fun data(c: Context, k: String) = File(dir(c), "$k.data")
    private fun info(c: Context, k: String) = File(dir(c), "$k.json")
    private fun entry(c: Context, k: String): JSONObject? = runCatching { JSONObject(info(c, k).readText()) }.getOrNull()?.takeIf { data(c, k).exists() }

    /** Remembers which version of a file is being read. */
    fun reading(fp: String, path: String, mtime: Long, size: Long) { bases[key(fp, path)] = mtime to size }

    /** The text or bytes written here that the computer doesn't have yet. */
    fun pending(c: Context, fp: String, path: String): File? {
        val k = key(fp, path)
        // Closing a file is noticed a moment later: someone reading it back straight away must get the new version.
        val until = System.currentTimeMillis() + 3000
        while ((writing[k] ?: 0) > 0 && System.currentTimeMillis() < until) Thread.sleep(15)
        return synchronized(lock) { if (entry(c, k) != null) data(c, k) else null }
    }

    fun begin(fp: String, path: String) { writing.merge(key(fp, path), 1, Int::plus) }
    fun abandon(fp: String, path: String) { writing.computeIfPresent(key(fp, path)) { _, n -> if (n <= 1) null else n - 1 } }

    /** Takes over [tmp], which an app has just finished writing, and sends it. */
    fun add(c: Context, fp: String, path: String, tmp: File) {
        val k = key(fp, path)
        synchronized(lock) {
            val old = entry(c, k)
            val base = bases[k]
            val e = JSONObject().put("fp", fp).put("path", path).put("at", System.currentTimeMillis())
            // Several saves in a row still replace the version that was read at first.
            if (old != null) { if (old.has("mtime")) e.put("mtime", old.getLong("mtime")).put("size", old.getLong("size")) }
            else if (base != null) e.put("mtime", base.first).put("size", base.second)
            if (!tmp.renameTo(data(c, k))) { tmp.copyTo(data(c, k), overwrite = true); tmp.delete() }
            val part = File(dir(c), "$k.part"); part.writeText(e.toString()); part.renameTo(info(c, k))
        }
        abandon(fp, path)
        changed(c)
        NoteJob.schedule(c)   // also when Ripple is closed before it could be sent
        flush(c, fp)
    }

    fun computers(c: Context): List<String> = dir(c).listFiles().orEmpty().filter { it.name.endsWith(".json") }.mapNotNull { runCatching { JSONObject(it.readText()).getString("fp") }.getOrNull() }.distinct()
    fun count(c: Context, fp: String): Int = dir(c).listFiles().orEmpty().count { f -> f.name.endsWith(".json") && runCatching { JSONObject(f.readText()).getString("fp") == fp }.getOrDefault(false) }

    /** Sends what is waiting for [fp], in the background. */
    fun flush(c: Context, fp: String) { worker.execute { flushNow(c, fp) } }

    /** The same, waiting for it (up to [secs]). */
    fun flushAndWait(c: Context, fp: String, secs: Long) { runCatching { worker.submit { flushNow(c, fp) }.get(secs, java.util.concurrent.TimeUnit.SECONDS) } }

    private fun flushNow(c: Context, fp: String) {
        dir(c).listFiles().orEmpty().filter { it.name.endsWith(".json") }.sortedBy { it.lastModified() }.forEach { f ->
            val k = f.name.removeSuffix(".json")
            val e = synchronized(lock) { entry(c, k) } ?: return@forEach
            if (e.getString("fp") != fp) return@forEach
            sending = k; changed(c)
            val r = runCatching { send(c, k, e) }
            sending = null
            r.onSuccess { errors.remove(k) }.onFailure { errors[k] = it.message ?: "It couldn't be sent" }
            changed(c)
        }
    }

    private fun send(c: Context, k: String, e: JSONObject) {
        val fp = e.getString("fp"); val path = e.getString("path"); val stamp = e.getLong("at")
        val h = Transfers.handle(c, fp, 25_000)
        // A copy that can't change under the upload while the app saves again.
        val copy = File(dir(c), "$k.sending")
        synchronized(lock) { data(c, k).copyTo(copy, overwrite = true) }
        try {
            if (e.has("mtime")) {
                val now = JSONObject(Native.request(h, JSONObject().put("op", "stat").put("path", path).toString())).optJSONObject("entry")
                val differs = now != null && (now.optLong("mtime") != e.getLong("mtime") || now.optLong("size") != e.getLong("size"))
                // Changed on the computer in the meantime: that version stays beside this one, under a name that says what it is.
                if (differs && !same(h, path, copy)) {
                    val name = path.substringAfterLast('/'); val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
                    val aside = path.substringBeforeLast('/') + "/" + name.take(dot) + " (other version " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm.ss")) + ")" + name.drop(dot)
                    JSONObject(Native.request(h, JSONObject().put("op", "mv").put("path", path).put("to", aside).toString())).optString("error").takeIf { it.isNotEmpty() }?.let { throw RuntimeException(it) }
                }
            }
            val r = ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY).use { JSONObject(Native.upload(h, it.fd, JSONObject().put("op", "put").put("path", path).put("overwrite", true).put("quiet", true).toString(), null)) }
            r.optString("error").takeIf { it.isNotEmpty() }?.let { throw RuntimeException(it) }
            val base = (r.optLong("mtime_ms") / 1000 * 1000) to r.optLong("size", copy.length())
            bases[k] = base
            synchronized(lock) {
                val now = entry(c, k)
                // Saved again while this was on its way: that one goes next, on top of what was just sent.
                if (now != null && now.getLong("at") != stamp) info(c, k).writeText(now.put("mtime", base.first).put("size", base.second).toString())
                else { info(c, k).delete(); data(c, k).delete() }
            }
            sent[k] = System.currentTimeMillis()
        } finally { copy.delete() }
    }

    /** Whether the computer's file already holds exactly these bytes. Only small files are compared. */
    private fun same(h: Long, path: String, f: File): Boolean {
        if (f.length() > 4L * 1024 * 1024) return false
        val t = File(f.path + ".theirs")
        return try {
            ParcelFileDescriptor.open(t, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_WRITE_ONLY).use { Native.download(h, it.fd, path, null) }
            t.length() == f.length() && t.readBytes().contentEquals(f.readBytes())
        } catch (_: Exception) { false } finally { t.delete() }
    }

    fun removed(c: Context, fp: String, path: String) { val k = key(fp, path); synchronized(lock) { info(c, k).delete(); data(c, k).delete() }; bases.remove(k); changed(c) }

    /** The computer and path behind a link to one of its files, from either of Ripple's file providers. */
    fun place(uri: Uri): Pair<String, String>? = runCatching {
        if (uri.authority == LinkProvider.AUTHORITY) uri.pathSegments[1] to uri.getQueryParameter("path")!!.let { if (it.startsWith("/") || it.startsWith("~")) it else "/$it" }
        else android.provider.DocumentsContract.getDocumentId(uri).let { it.substringBefore('|') to it.substringAfter('|') }
    }.getOrNull()

    /** state ("sent", "sending", "waiting" or "same" when nothing was written), what to say about it, and the computer's name. */
    fun status(c: Context, uri: Uri): Triple<String, String, String>? {
        val (fp, path) = place(uri) ?: return null
        val name = Store.computer(c, fp)?.name ?: return null
        val k = key(fp, path)
        val waiting = (writing[k] ?: 0) > 0 || synchronized(lock) { entry(c, k) } != null
        return when {
            sending == k -> Triple("sending", "Sending to $name", name)
            waiting -> {
                val why = if (Presence.phoneOffline()) "this phone is offline" else errors[k]?.let { if ((Ripple.link(fp)?.handle ?: 0L) == 0L) "$name can't be reached" else it }
                Triple("waiting", if (why == null) "Saved on this phone, sending to $name" else "Saved on this phone. Goes to $name when it can: $why", name)
            }
            sent.containsKey(k) -> Triple("sent", "Saved on $name at " + android.text.format.DateFormat.getTimeFormat(c).format(java.util.Date(sent[k]!!)), name)
            else -> Triple("same", "On $name", name)
        }
    }

    private fun changed(c: Context) { runCatching { c.contentResolver.notifyChange(FolderSync.STATUS, null) } }

    /** A file descriptor to write to; what is written goes out when the app closes it. [start] fills it first, for apps that change a part. */
    fun write(c: Context, fp: String, path: String, mode: String, io: android.os.Handler, start: (File) -> Unit): ParcelFileDescriptor {
        val tmp = File(File(c.filesDir, "outbox-writing").apply { mkdirs() }, "${System.nanoTime()}")
        if (mode.contains('t') || !(mode.contains('r') || mode.contains('a'))) tmp.createNewFile()
        // Without the old contents a partial write would replace the whole file by a piece of it.
        else try { pending(c, fp, path)?.copyTo(tmp, overwrite = true) ?: start(tmp) } catch (e: Exception) { tmp.delete(); throw FileNotFoundException(e.message) }
        begin(fp, path)
        return try {
            ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.parseMode(mode), io) { err ->
                // The app writing it stopped half way: a half file must not replace a whole one.
                if (err == null) runCatching { add(c, fp, path, tmp) }.onFailure { abandon(fp, path) } else { tmp.delete(); abandon(fp, path) }
            }
        } catch (e: Exception) { abandon(fp, path); tmp.delete(); throw e }
    }
}
