package dev.wonderdesk.ripple

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** How far a job on the computer is. */
data class JobStep(val done: Long, val total: Long, val now: String) { val part get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null }

/**
 * Copying, moving, deleting, zipping and unpacking many things at once, whole folders too. The computer does the work and the phone only
 * asks how it is going, so a connection that drops for a moment changes nothing.
 */
object FileJobs {
    class Stopped : Exception("Stopped")

    fun startRequest(c: Context, fp: String, kind: String, paths: List<String>, to: String?): JSONObject {
        // What was written to these files here but isn't on the computer yet belongs with them.
        for (p in paths) if (kind == "rm") Outbox.removed(c, fp, p) else if (Outbox.pending(c, fp, p) != null) Outbox.flushAndWait(c, fp, 30)
        return JSONObject().put("op", "file_job").put("kind", kind).put("paths", JSONArray(paths)).apply { if (to != null) put("to", to) }
    }

    /** Runs one and waits for it. Answers with what was made. [stop] is asked now and then. */
    suspend fun run(c: Context, link: Link, kind: String, paths: List<String>, to: String?, stop: () -> Boolean, step: (JobStep) -> Unit): List<String> = withContext(Dispatchers.IO) {
        val fp = link.computer.fp
        val started = runCatching { link.request(startRequest(c, fp, kind, paths, to)).also { o -> o.optString("error").takeIf { it.isNotEmpty() }?.let { throw RuntimeException(it) } } }
        started.exceptionOrNull()?.let { e ->
            if (e.message?.startsWith("unknown request") != true) throw e
            return@withContext oneByOne(link, kind, paths, to, e)
        }
        val id = started.getOrThrow().getInt("job"); var missed = 0
        while (true) {
            val o = try { link.request(JSONObject().put("op", "file_job_state").put("job", id).put("stop", stop())) } catch (e: Exception) { if (++missed > 40) throw e; delay(1500); continue }
            o.optString("error").takeIf { it.isNotEmpty() }?.let { throw RuntimeException(it) }
            missed = 0
            step(JobStep(o.optLong("done"), o.optLong("total"), o.optString("now")))
            if (o.optBoolean("finished")) {
                if (o.optBoolean("stopped")) throw Stopped()
                if (o.has("failed")) throw RuntimeException(o.optString("failed"))
                return@withContext o.optJSONArray("made")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
            }
            delay(350)
        }
        @Suppress("UNREACHABLE_CODE") emptyList()
    }

    /** An older Ripple on the computer can move and delete, one thing at a time. */
    private fun oneByOne(link: Link, kind: String, paths: List<String>, to: String?, why: Throwable): List<String> {
        if (kind != "mv" && kind != "rm") throw why
        return paths.mapNotNull { p ->
            val target = to?.let { it.trimEnd('/') + "/" + p.trimEnd('/').substringAfterLast('/') }
            if (target == p) return@mapNotNull null
            val o = link.request(JSONObject().put("op", kind).put("path", p).apply { if (target != null) put("to", target) })
            o.optString("error").takeIf { it.isNotEmpty() }?.let { throw RuntimeException(it) }
            target
        }
    }
}

enum class FileSort(val label: String) { Name("Name"), Date("Date"), Size("Size"), Type("Type") }

/** Folders always first; the names decide between equals. */
fun List<RemoteEntry>.arranged(by: FileSort, down: Boolean): List<RemoteEntry> {
    val names = compareBy(String.CASE_INSENSITIVE_ORDER) { e: RemoteEntry -> e.name }
    val order: Comparator<RemoteEntry> = when (by) {
        FileSort.Name -> names
        FileSort.Date -> compareBy { it.mtime }
        FileSort.Size -> compareBy { it.size }
        FileSort.Type -> compareBy { it.name.substringAfterLast('.', "").lowercase() }
    }
    return sortedWith(compareByDescending<RemoteEntry> { it.dir }.then(if (down) order.reversed() else order).then(names))
}
