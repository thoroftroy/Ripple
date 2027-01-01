package dev.wonderdesk.ripple

/**
 * The end of what Claude or OpenCode wrote, from the text on its terminal's screen: without the box you type in, the lines around it, the status under
 * it and what it draws while it is thinking.
 */
fun lastSaid(screen: String): List<String> {
    val lines = screen.lines().map { it.trimEnd() }
    // OpenCode's box: rows that start with ┃, closed by one that starts with ╹. What you wrote is drawn the same way, so that is left out too.
    val foot = lines.indexOfLast { it.trimStart().startsWith("╹") }
    if (foot >= 0) {
        val said = lines.take(foot).map { it.trim() }.filter { !it.startsWith("┃") }.dropWhile { it.isEmpty() || it.endsWith("+") }
            .filter { l -> !(l.contains(" · ") && l.last() == 's' && l.length < 90 && l.substringAfterLast(" · ").first().isDigit()) }
        return said.fold(ArrayList<String>()) { a, l -> if (l.isNotEmpty() || a.lastOrNull()?.isNotEmpty() == true) a += l; a }.dropLastWhile { it.isEmpty() }
    }
    fun rule(l: String) = l.count { it == '─' || it == '━' } >= 5
    // The box is the last pair of rules with the prompt between them. A question has no such box: then everything counts.
    val bottom = lines.indexOfLast(::rule); val top = if (bottom > 0) lines.subList(0, bottom).indexOfLast(::rule) else -1
    val box = top >= 0 && bottom - top <= 12 && lines.subList(top + 1, bottom).any { it.trimStart().startsWith("❯") || it.trimStart().startsWith(">") }
    val body = if (box) lines.subList(0, top) else lines
    val out = ArrayList<String>()
    for (l in body) {
        val t = l.trim().trim('│', '┃', '╭', '╮', '╰', '╯').trim()
        if (t.isEmpty()) { if (out.isNotEmpty() && out.last().isNotEmpty()) out += ""; continue }
        if (rule(t) || NOISE.any { it in t.lowercase() }) continue
        out += t.removePrefix("●").removePrefix("⏺").trim()
    }
    while (out.lastOrNull()?.isEmpty() == true) out.removeAt(out.lastIndex)
    return out
}
private val NOISE = listOf("esc to interrupt", "shift+tab to cycle", "? for shortcuts", "ctrl+o to expand", "ctrl+r to expand")
