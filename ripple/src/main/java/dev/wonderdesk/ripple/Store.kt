package dev.wonderdesk.ripple

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** A paired computer, kept as the JSON the core understands (addresses, identity, doorbell). */
data class Computer(val json: JSONObject) {
    val fp: String get() = json.optString("fp")
    val name: String get() = json.optString("name", "Computer")
    val home: String get() = json.optString("home")
    val user: String get() = json.optString("user")
    val sharedDir: String get() = json.optString("shared_dir")
    val hasDoorbell: Boolean get() = json.optJSONObject("doorbell") != null
    val macs: List<String> get() = json.optJSONArray("macs")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
    val addresses: List<String> get() = json.optJSONArray("addrs")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
}

data class QuickCommand(val label: String, val command: String, val folder: String)

object Store {
    private fun prefs(c: Context) = c.getSharedPreferences("ripple", Context.MODE_PRIVATE)

    fun computers(c: Context): List<Computer> {
        val raw = prefs(c).getString("computers", "[]") ?: "[]"
        return runCatching { JSONArray(raw).let { a -> (0 until a.length()).map { Computer(a.getJSONObject(it)) } } }.getOrDefault(emptyList())
    }

    fun saveComputer(c: Context, computer: Computer) {
        val list = computers(c).filter { it.fp != computer.fp }.toMutableList()
        val old = computers(c).indexOfFirst { it.fp == computer.fp }
        if (old >= 0) list.add(old.coerceAtMost(list.size), computer) else list.add(computer)
        prefs(c).edit().putString("computers", JSONArray(list.map { it.json }).toString()).apply()
    }

    fun removeComputer(c: Context, fp: String) {
        prefs(c).edit().putString("computers", JSONArray(computers(c).filter { it.fp != fp }.map { it.json }).toString()).apply()
    }

    fun computer(c: Context, fp: String) = computers(c).firstOrNull { it.fp == fp }

    // ---- settings
    fun fontSize(c: Context) = prefs(c).getInt("font_size", 13)
    fun setFontSize(c: Context, v: Int) = prefs(c).edit().putInt("font_size", v.coerceIn(6, 40)).apply()
    fun bellVibrate(c: Context) = prefs(c).getBoolean("bell_vibrate", true)
    fun setBellVibrate(c: Context, v: Boolean) = prefs(c).edit().putBoolean("bell_vibrate", v).apply()
    fun cursorStyle(c: Context) = prefs(c).getInt("cursor_style", 0)
    fun setCursorStyle(c: Context, v: Int) = prefs(c).edit().putInt("cursor_style", v).apply()
    fun scrollback(c: Context) = prefs(c).getInt("scrollback", 5000)
    fun setScrollback(c: Context, v: Int) = prefs(c).edit().putInt("scrollback", v.coerceIn(500, 50000)).apply()
    fun scheme(c: Context) = prefs(c).getString("scheme", "auto") ?: "auto"
    fun setScheme(c: Context, v: String) = prefs(c).edit().putString("scheme", v).apply()
    fun stayConnected(c: Context) = prefs(c).getBoolean("stay_connected", true)
    fun setStayConnected(c: Context, v: Boolean) = prefs(c).edit().putBoolean("stay_connected", v).apply()
    fun keepScreenOn(c: Context) = prefs(c).getBoolean("keep_screen_on", true)
    fun setKeepScreenOn(c: Context, v: Boolean) = prefs(c).edit().putBoolean("keep_screen_on", v).apply()
    fun vibrateKeys(c: Context) = prefs(c).getBoolean("vibrate_keys", true)
    fun setVibrateKeys(c: Context, v: Boolean) = prefs(c).edit().putBoolean("vibrate_keys", v).apply()
    /** Keyboard suggestions and autocorrect in the terminal. Off by default: a "fixed" command runs the wrong thing. */
    fun keyboardSuggestions(c: Context) = prefs(c).getBoolean("keyboard_suggestions", false)
    fun setKeyboardSuggestions(c: Context, v: Boolean) = prefs(c).edit().putBoolean("keyboard_suggestions", v).apply()
    /** Autocorrect switches on by itself inside full screen apps (chats), stays off at the shell. */
    fun autoSuggestions(c: Context) = prefs(c).getBoolean("auto_suggestions", true)
    fun setAutoSuggestions(c: Context, v: Boolean) = prefs(c).edit().putBoolean("auto_suggestions", v).apply()
    fun extraKeys(c: Context) = prefs(c).getBoolean("extra_keys", true)
    fun setExtraKeys(c: Context, v: Boolean) = prefs(c).edit().putBoolean("extra_keys", v).apply()
    /** What the Monitor's "Keep it going" says, and how often at most. */
    fun keepWords(c: Context): String? = prefs(c).getString("keep_words", null)?.takeIf { it.isNotBlank() }
    fun keepTimes(c: Context) = prefs(c).getInt("keep_times", 20)
    fun setKeep(c: Context, words: String, times: Int) = prefs(c).edit().putString("keep_words", words.trim()).putInt("keep_times", times).apply()
    fun desktopHelpSeen(c: Context) = prefs(c).getBoolean("desktop_help_seen_2", false)
    fun setDesktopHelpSeen(c: Context) = prefs(c).edit().putBoolean("desktop_help_seen_2", true).apply()
    /** trackpad, stick or touch. Before there was a joystick this was only trackpad or not. */
    fun desktopMode(c: Context): String = prefs(c).getString("desktop_mode", null) ?: if (prefs(c).getBoolean("desktop_trackpad", true)) "trackpad" else "touch"
    fun setDesktopMode(c: Context, v: String) = prefs(c).edit().putString("desktop_mode", v).apply()
    fun desktopSpeed(c: Context) = prefs(c).getFloat("desktop_speed", 1f)
    fun setDesktopSpeed(c: Context, v: Float) = prefs(c).edit().putFloat("desktop_speed", v).apply()
    fun clipSync(c: Context) = prefs(c).getBoolean("clip_sync", true)
    fun setClipSync(c: Context, v: Boolean) = prefs(c).edit().putBoolean("clip_sync", v).apply()
    fun showFiles(c: Context) = prefs(c).getBoolean("show_files", true)
    fun setShowFiles(c: Context, v: Boolean) = prefs(c).edit().putBoolean("show_files", v).apply()
    /** When this phone last put a computer to sleep, and when a computer was last reachable. Used to say why it is offline. */
    fun sleptAt(c: Context, fp: String) = gone(c, fp)?.takeIf { it.why == "sleep" }?.at ?: 0L
    fun setSleptAt(c: Context, fp: String, t: Long) = setGone(c, fp, if (t > 0) Gone("sleep", t, true) else null)
    fun setPoweredOffAt(c: Context, fp: String, t: Long) = setGone(c, fp, if (t > 0) Gone("shutdown", t, true) else null)
    /** Why and when a computer went away, as far as is known: [why] is "sleep", "shutdown" or "restart"; [byPhone] when this phone asked for it. */
    data class Gone(val why: String, val at: Long, val byPhone: Boolean)
    fun gone(c: Context, fp: String): Gone? = prefs(c).getString("gone_$fp", null)?.split('|')?.let { p -> Gone(p[0], p.getOrNull(1)?.toLongOrNull() ?: return null, p.getOrNull(2) == "phone") }
    fun setGone(c: Context, fp: String, g: Gone?) {
        val old = gone(c, fp)
        // The computer says it is going right after this phone asked it to: it is still this phone's doing.
        val mine = g != null && (g.byPhone || (old != null && old.byPhone && old.why == g.why && Math.abs(g.at - old.at) < 5 * 60_000L))
        prefs(c).edit().apply { if (g == null) remove("gone_$fp") else putString("gone_$fp", "${g.why}|${g.at}|${if (mine) "phone" else ""}") }.apply()
    }
    /** Sessions ended here that the computer hasn't been told about yet: number to when it was made (0: not known). */
    fun endings(c: Context, fp: String): Map<Int, Long> = prefs(c).getString("endings_$fp", "").orEmpty().split(',').mapNotNull { e -> e.split(':').let { (it[0].toIntOrNull() ?: return@mapNotNull null) to (it.getOrNull(1)?.toLongOrNull() ?: 0L) } }.toMap()
    fun setEndings(c: Context, fp: String, m: Map<Int, Long>) = prefs(c).edit().putString("endings_$fp", m.entries.joinToString(",") { "${it.key}:${it.value}" }).apply()
    fun seenAt(c: Context, fp: String) = prefs(c).getLong("seen_$fp", 0L)
    fun setSeenAt(c: Context, fp: String, t: Long) = prefs(c).edit().putLong("seen_$fp", t).apply()
    /** Which computer and folder the Launcher's quick Ripple note goes to. Empty: the first computer, its Notes folder. */
    fun quickFp(c: Context): String? = prefs(c).getString("quick_fp", null)
    fun quickRemote(c: Context): String = prefs(c).getString("quick_remote", "").orEmpty()
    fun showPower(c: Context) = prefs(c).getBoolean("show_power", true)
    fun setShowPower(c: Context, v: Boolean) = prefs(c).edit().putBoolean("show_power", v).apply()
    fun showSessionTabs(c: Context) = prefs(c).getBoolean("show_tabs", true)
    fun setShowSessionTabs(c: Context, v: Boolean) = prefs(c).edit().putBoolean("show_tabs", v).apply()
    fun showUsage(c: Context) = prefs(c).getBoolean("show_usage", true)
    fun fileSort(c: Context) = prefs(c).let { p -> (runCatching { FileSort.valueOf(p.getString("file_sort", "Name")!!) }.getOrDefault(FileSort.Name)) to p.getBoolean("file_sort_down", false) }
    fun setFileSort(c: Context, by: FileSort, down: Boolean) = prefs(c).edit().putString("file_sort", by.name).putBoolean("file_sort_down", down).apply()
    fun setShowUsage(c: Context, v: Boolean) = prefs(c).edit().putBoolean("show_usage", v).apply()
    fun alerts(c: Context) = prefs(c).getBoolean("alerts", true)
    fun setAlerts(c: Context, v: Boolean) = prefs(c).edit().putBoolean("alerts", v).apply()
    fun lastComputer(c: Context) = prefs(c).getString("last_computer", null)
    fun setLastComputer(c: Context, fp: String?) = prefs(c).edit().putString("last_computer", fp).apply()
    /** The tab last on screen for each computer, so reopening Ripple resumes it instead of jumping to another. */
    fun lastSession(c: Context, fp: String) = prefs(c).getInt("last_session_$fp", -1)
    fun setLastSession(c: Context, fp: String, id: Int) = prefs(c).edit().putInt("last_session_$fp", id).apply()

    fun quickCommands(c: Context): List<QuickCommand> {
        val raw = prefs(c).getString("quick", "[]") ?: "[]"
        return runCatching {
            JSONArray(raw).let { a -> (0 until a.length()).map { a.getJSONObject(it).let { o -> QuickCommand(o.optString("label"), o.optString("command"), o.optString("folder")) } } }
        }.getOrDefault(emptyList())
    }

    fun saveQuickCommands(c: Context, list: List<QuickCommand>) {
        prefs(c).edit().putString("quick", JSONArray(list.map { JSONObject().put("label", it.label).put("command", it.command).put("folder", it.folder) }).toString()).apply()
    }

    /** Folders recently used for new sessions, newest first. */
    fun recentFolders(c: Context, fp: String): List<String> =
        prefs(c).getString("folders_$fp", "")!!.split('\n').filter { it.isNotBlank() }

    fun rememberFolder(c: Context, fp: String, folder: String) {
        if (folder.isBlank()) return
        val list = (listOf(folder) + recentFolders(c, fp).filter { it != folder }).take(8)
        prefs(c).edit().putString("folders_$fp", list.joinToString("\n")).apply()
    }
}
