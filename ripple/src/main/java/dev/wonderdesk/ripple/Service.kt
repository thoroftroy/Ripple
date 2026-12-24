package dev.wonderdesk.ripple

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.json.JSONObject

object Notifier {
    const val CH_ALERTS = "alerts"
    const val CH_FILES = "files"
    const val CH_LINK = "link"
    private var nextId = 2000

    fun channels(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_ALERTS, "Session alerts", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "A session rang the bell, sent a message, or went quiet after working"
        })
        nm.createNotificationChannel(NotificationChannel(CH_FILES, "Files", NotificationManager.IMPORTANCE_DEFAULT).apply { description = "Files sent between this phone and your computers" })
        nm.createNotificationChannel(NotificationChannel(CH_LINK, "Staying connected", NotificationManager.IMPORTANCE_MIN).apply { description = "Shown while Ripple keeps a connection open in the background" })
    }

    private const val CH_LOST = "lost"
    private fun lostId(link: Link) = 5000 + (link.computer.fp.hashCode() and 0xfff)

    /** A working connection dropped and couldn't be got back while Ripple was closed: say so, and why. */
    fun lost(c: Context, link: Link) {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH_LOST) == null)
            nm.createNotificationChannel(NotificationChannel(CH_LOST, "Lost connection", NotificationManager.IMPORTANCE_DEFAULT).apply { description = "A computer that was connected dropped off, and why" })
        val (title, detail) = Presence.explain(link.computer, link.lastError, link.lostAt)
        val open = PendingIntent.getActivity(c, lostId(link), Intent(c, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("computer", link.computer.fp),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        runCatching { nm.notify(lostId(link), Notification.Builder(c, CH_LOST).setSmallIcon(R.drawable.ic_stat_ripple).setContentTitle(title).setContentText(detail)
            .setStyle(Notification.BigTextStyle().bigText("$detail")).setContentIntent(open).setAutoCancel(true).build()) }
    }
    fun clearLost(c: Context, link: Link) { runCatching { c.getSystemService(NotificationManager::class.java).cancel(lostId(link)) } }

    fun openSession(c: Context, fp: String, session: Int): PendingIntent {
        val i = Intent(c, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("computer", fp).putExtra("session", session)
        return PendingIntent.getActivity(c, fp.hashCode() * 31 + session, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    fun onEvent(link: Link, ev: JSONObject) {
        val c = Ripple.app
        when (ev.optString("event")) {
            "attention" -> {
                if (!Store.alerts(c)) return
                val sid = ev.optInt("session")
                // Don't buzz for the session that's on screen right now.
                if (MainActivity.visibleSession == link.computer.fp to sid) return
                val text = ev.optString("text").ifBlank { "Rang the bell" }
                val title = "${ev.optString("name").ifBlank { "Session" }} · ${link.computer.name}"
                post(c, (link.computer.fp + sid).hashCode(), Notification.Builder(c, CH_ALERTS)
                    .setSmallIcon(R.drawable.ic_stat_ripple).setContentTitle(title).setContentText(text)
                    .setStyle(Notification.BigTextStyle().bigText(text))
                    .setContentIntent(openSession(c, link.computer.fp, sid)).setAutoCancel(true).setCategory(Notification.CATEGORY_MESSAGE).build())
                runCatching { RippleAssist.alert(c, link.computer.fp, sid, title, text, openSession(c, link.computer.fp, sid)) }
            }
            "file_offer" -> {
                val name = ev.optString("name")
                val save = Intent(c, ActionReceiver::class.java).setAction(ActionReceiver.SAVE)
                    .putExtra("computer", link.computer.fp).putExtra("path", ev.optString("path")).putExtra("name", name)
                val id = nextId++
                save.putExtra("notification", id)
                val pi = PendingIntent.getBroadcast(c, id, save, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                post(c, id, Notification.Builder(c, CH_FILES).setSmallIcon(R.drawable.ic_stat_ripple)
                    .setContentTitle("${link.computer.name} sent $name").setContentText("${human(ev.optLong("size"))} · tap Save to keep it in Downloads")
                    .addAction(Notification.Action.Builder(null, "Save", pi).build()).setContentIntent(pi).setAutoCancel(true).build())
                runCatching { RippleAssist.fileOffer(c, id, "${link.computer.name} sent $name", "${human(ev.optLong("size"))} · tap Save to keep it in Downloads", pi) }
            }
        }
    }

    fun post(c: Context, id: Int, n: Notification) {
        runCatching { c.getSystemService(NotificationManager::class.java).notify(id, n) }
    }

    fun human(b: Long): String = when {
        b < 1024 -> "$b B"
        b < 1024 * 1024 -> "%.1f KB".format(b / 1024.0)
        b < 1024L * 1024 * 1024 -> "%.1f MB".format(b / 1048576.0)
        else -> "%.2f GB".format(b / 1073741824.0)
    }
}

/** Keeps connections alive while Ripple is in the background so sessions can alert you. */
class RippleService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    /** Shows the "connected" notification. Android gives a few seconds after startForegroundService to do this, no matter what else happens. */
    private fun goForeground(title: String) {
        val n = note(title)
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(1, n)
    }

    private fun note(title: String, fp: String? = null): Notification {
        val stop = PendingIntent.getService(this, 1, Intent(this, RippleService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).apply { if (fp != null) putExtra("computer", fp) }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, Notifier.CH_LINK).setSmallIcon(R.drawable.ic_stat_ripple)
            .setContentTitle(title).setOnlyAlertOnce(true).setContentText("Sessions can alert you while Ripple is closed")
            .setContentIntent(open).addAction(Notification.Action.Builder(null, "Disconnect", stop).build()).setOngoing(true).build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Promote to a foreground service first, before anything that could be slow or fail, so Android never kills the app
        // for "did not call startForeground in time". That includes the stop request, which must also start with it.
        Notifier.channels(this)
        goForeground("Ripple is running")
        starting = false
        runCatching { Ripple.init(this) }
        // Ripple was reopened before Android got round to starting this: stop now that it is safe to.
        if (stopWanted) { stopWanted = false; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY }
        if (intent?.action == "stop") {
            titles?.cancel()
            runCatching { Ripple.active().forEach { it.stop() } }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        // Android stopped Ripple to free memory and has now started this again by itself: there is no connection yet, so make one.
        if (intent == null && Ripple.active().isEmpty()) runCatching { Store.lastComputer(this)?.let { fp -> if (System.currentTimeMillis() - Store.seenAt(this, fp) < 24 * 3600_000L) Ripple.link(fp)?.start() } }
        showStates()
        watchScreen()
        startNoteSync()
        return START_STICKY
    }

    private var titles: kotlinx.coroutines.Job? = null
    /** The notification says what is true now: it used to say "Connected" even while the computer couldn't be reached. */
    private fun showStates() {
        if (titles?.isActive == true) return
        // Asks again which computers there are whenever that changes. The list used to be fixed when the notification first appeared, so
        // it could go on naming a computer you had left, and a computer it was still trying to reach wasn't named next to a connected one.
        titles = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            Ripple.changes.collectLatest {
                val links = Ripple.active()
                // Nothing left to stay connected to: no notification, and no battery spent.
                if (links.isEmpty()) { kotlinx.coroutines.delay(1500); if (Ripple.active().isEmpty()) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }; return@collectLatest }
                combine(links.map { it.state }) { now ->
                    val (on, off) = links.indices.partition { now[it] is LinkState.Connected }.let { (a, b) -> a.map { links[it] } to b.map { links[it] } }
                    val away = off.filter { l -> Store.gone(this@RippleService, l.computer.fp) != null }; val trying = off - away.toSet()
                    val title = listOfNotNull(
                        on.takeIf { it.isNotEmpty() }?.joinToString(prefix = "Connected to ") { it.computer.name },
                        trying.takeIf { it.isNotEmpty() }?.joinToString(prefix = if (on.isEmpty()) "Looking for " else "looking for ") { it.computer.name },
                        away.takeIf { it.isNotEmpty() }?.joinToString { "${it.computer.name}: ${Presence.short(it.computer).replaceFirstChar(Char::lowercase)}" },
                    ).joinToString(", ")
                    title to (on.ifEmpty { off }).first().computer.fp
                }.distinctUntilChanged().collect { (t, fp) -> runCatching { getSystemService(NotificationManager::class.java).notify(1, note(t, fp)) } }
            }
        }
    }

    private var noteSync: Thread? = null
    /** While Ripple stays connected, notepads shared with Scribble are copied to and from the computer every half minute. */
    private fun startNoteSync() {
        if (noteSync?.isAlive == true) return
        noteSync = Thread {
            while (!Thread.currentThread().isInterrupted) {
                // Paused while the screen is off; it catches up within half a minute of the screen coming on.
                runCatching { if (screenOn() && NoteLinks.all(this).isNotEmpty()) NoteLinks.syncAll(this) }
                runCatching { if (screenOn()) FolderSync.catchUp(this) }
                try { Thread.sleep(30_000) } catch (_: InterruptedException) { return@Thread }
            }
        }.also { it.isDaemon = true; it.start() }
    }

    private var screen: BroadcastReceiver? = null
    /** Screen on: retry unreachable computers now, so the floating button's card is right by the time you look. */
    private fun watchScreen() {
        if (screen != null) return
        val r = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { Ripple.retryWaiting(); RippleAssist.refresh(); Thread { runCatching { FolderSync.catchUp(c) } }.start() } }
        runCatching { registerReceiver(r, android.content.IntentFilter(Intent.ACTION_SCREEN_ON)) }
        screen = r
    }

    override fun onDestroy() {
        screen?.let { runCatching { unregisterReceiver(it) } }
        noteSync?.interrupt(); titles?.cancel()
        super.onDestroy()
    }

    companion object {
        @Volatile private var starting = false
        @Volatile private var stopWanted = false
        fun start(c: Context) {
            if (!Store.stayConnected(c)) return
            stopWanted = false
            runCatching { c.startForegroundService(Intent(c, RippleService::class.java)); starting = true }
        }
        /** Stopping a service that was asked to start but has not called startForeground yet makes Android crash the app
         *  ("did not then call startForeground"), which happened when Ripple was closed and reopened quickly. */
        fun stop(c: Context) {
            if (starting) stopWanted = true else c.stopService(Intent(c, RippleService::class.java))
        }
    }
}

/** Notification buttons. */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Ripple.init(context)
        when (intent.action) {
            SAVE -> {
                val fp = intent.getStringExtra("computer") ?: return
                val path = intent.getStringExtra("path") ?: return
                val name = intent.getStringExtra("name") ?: path.substringAfterLast('/')
                val pending = goAsync()
                Thread {
                    try { Transfers.downloadToDownloads(context, fp, path, name) } finally { pending.finish() }
                }.start()
                context.getSystemService(NotificationManager::class.java).cancel(intent.getIntExtra("notification", 0))
            }
        }
    }
    companion object { const val SAVE = "dev.wonderdesk.ripple.SAVE" }
}
