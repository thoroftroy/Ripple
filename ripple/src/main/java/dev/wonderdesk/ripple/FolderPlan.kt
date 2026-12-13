package dev.wonderdesk.ripple

/** A version of a file: when it was changed and how big it is. */
data class Stamp(val time: Long, val size: Long)
/** The versions on the phone and on the computer that were last known to hold the same text. */
data class Pairing(val phone: Stamp, val computer: Stamp)

sealed class Step {
    data class Download(val rel: String) : Step()
    data class Upload(val rel: String) : Step()
    /** Changed on both sides, or on both without ever having been compared. */
    data class Both(val rel: String) : Step()
    data class DeleteHere(val rel: String) : Step()
    data class DeleteThere(val rel: String) : Step()
    data class Forget(val rel: String) : Step()
    data class MakeDirHere(val rel: String) : Step()
    data class MakeDirThere(val rel: String) : Step()
    data class RemoveDirHere(val rel: String) : Step()
    data class RemoveDirThere(val rel: String) : Step()
}

/**
 * Works out what to do so a folder is the same on the phone and the computer. [baseFiles] and [baseDirs] are what both sides had after
 * the last sync, which is how "new here" is told from "deleted there". An edit always beats a delete, so nothing written is lost.
 * [skip] lists paths (with everything under them) that are left alone.
 */
fun planFolder(
    phone: Map<String, Stamp>, computer: Map<String, Stamp>, baseFiles: Map<String, Pairing>,
    phoneDirs: Set<String>, computerDirs: Set<String>, baseDirs: Set<String>, skip: Set<String> = emptySet(),
): List<Step> {
    fun left(rel: String): Boolean {
        if (skip.isEmpty()) return false
        var p = rel
        while (true) { if (p in skip) return true; val i = p.lastIndexOf('/'); if (i < 0) return false; p = p.substring(0, i) }
    }
    val down = ArrayList<Step>(); val up = ArrayList<Step>(); val both = ArrayList<Step>()
    val delHere = ArrayList<Step>(); val delThere = ArrayList<Step>(); val forget = ArrayList<Step>()
    val staysThere = HashSet<String>(); val staysHere = HashSet<String>()   // folders that still hold a file afterwards
    fun keep(set: HashSet<String>, rel: String) { var p = rel.substringBeforeLast('/', ""); while (p.isNotEmpty() && set.add(p)) p = p.substringBeforeLast('/', "") }
    for (rel in (phone.keys + computer.keys + baseFiles.keys).sorted()) {
        if (left(rel)) { if (rel in computer || baseFiles.containsKey(rel)) keep(staysThere, rel); continue }
        val h = phone[rel]; val t = computer[rel]; val b = baseFiles[rel]
        val hNew = h != null && h != b?.phone
        val tNew = t != null && t != b?.computer
        when {
            h == null && t == null -> forget += Step.Forget(rel)
            h != null && t != null -> when { hNew && tNew -> both += Step.Both(rel); hNew -> up += Step.Upload(rel); tNew -> down += Step.Download(rel) }
            h != null -> if (hNew) up += Step.Upload(rel) else delHere += Step.DeleteHere(rel)
            else -> if (tNew) down += Step.Download(rel) else delThere += Step.DeleteThere(rel)
        }
        if (!(h != null && t == null && !hNew) && !(h == null && t != null && !tNew) && (h != null || t != null)) { keep(staysHere, rel); keep(staysThere, rel) }
    }
    val makeHere = ArrayList<Step>(); val makeThere = ArrayList<Step>(); val rmHere = ArrayList<Step>(); val rmThere = ArrayList<Step>()
    for (d in (phoneDirs + computerDirs).sorted()) {
        if (left(d)) continue
        val h = d in phoneDirs; val t = d in computerDirs
        if (h && !t) { if (d in baseDirs && d !in staysHere) rmHere += Step.RemoveDirHere(d) else makeThere += Step.MakeDirThere(d) }
        if (t && !h) { if (d in baseDirs && d !in staysThere) rmThere += Step.RemoveDirThere(d) else makeHere += Step.MakeDirHere(d) }
    }
    // Deletes on the phone go first (its storage ignores capitals, so a rename from "notes" to "Notes" needs the old one gone);
    // deletes on the computer go last, after everything new has arrived there. Inner folders are removed before outer ones.
    return forget + delHere + makeHere + makeThere + down + up + both + delThere + rmHere.reversed() + rmThere.reversed()
}
