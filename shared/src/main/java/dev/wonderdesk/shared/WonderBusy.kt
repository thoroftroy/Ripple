package dev.wonderdesk.shared

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import java.util.concurrent.atomic.AtomicInteger

/**
 * Keeps a job you started (a backup, an extraction) running while you use other apps. Android freezes an app
 * soon after it leaves the screen unless it shows a notification like this one.
 *
 * An app that uses it declares in its manifest:
 * `<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />`,
 * `<uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />` and
 * `<service android:name="dev.wonderdesk.shared.WonderBusyService" android:exported="false" android:foregroundServiceType="dataSync" />`.
 * Without those, [run] simply does the work in place.
 */
object WonderBusy {
    private val holders = AtomicInteger(0)
    @Volatile internal var title = ""
    @Volatile internal var detail = ""
    @Volatile internal var done = 0
    @Volatile internal var total = 0

    /** Runs [work] (call it off the main thread) with the notification up; [work] reports progress through [update]. */
    inline fun <T> run(c: Context, title: String, work: () -> T): T {
        begin(c, title)
        try { return work() } finally { end(c) }
    }

    fun begin(c: Context, title: String) {
        this.title = title; detail = ""; done = 0; total = 0
        // startService, not startForegroundService: the latter crashes the app if the main thread is too busy to
        // promote the service within a few seconds. This is called right after a tap, while the app is on screen,
        // so a plain start is allowed; if Android refuses, the work simply runs without the notification.
        if (holders.incrementAndGet() == 1 || WonderBusyService.running.not())
            runCatching { c.startService(Intent(c, WonderBusyService::class.java)) }
        else WonderBusyService.refresh(c)
    }

    /** Progress for the notification; cheap to call often (it redraws at most twice a second). */
    fun update(c: Context, detail: String, done: Int = 0, total: Int = 0) {
        this.detail = detail; this.done = done; this.total = total
        WonderBusyService.refresh(c)
    }

    fun end(c: Context) {
        if (holders.decrementAndGet() <= 0) { holders.set(0); runCatching { c.stopService(Intent(c, WonderBusyService::class.java)) } }
    }
}

class WonderBusyService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = build(this)
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(ID, n)
            running = true
        }.onFailure { stopSelf() }
        return START_NOT_STICKY
    }
    override fun onDestroy() { running = false; super.onDestroy() }
    /** Android 15 caps this kind of work at six hours a day; stop cleanly rather than be killed. */
    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }

    companion object {
        private const val CHANNEL = "wonder-busy"
        private const val ID = 0xB051
        @Volatile var running = false
        @Volatile private var lastDraw = 0L

        fun refresh(c: Context) {
            if (!running) return
            val now = System.currentTimeMillis(); if (now - lastDraw < 500 && WonderBusy.done < WonderBusy.total) return
            lastDraw = now
            runCatching { c.getSystemService(NotificationManager::class.java).notify(ID, build(c)) }
        }

        private fun build(c: Context): Notification {
            val nm = c.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null)
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Work in progress", NotificationManager.IMPORTANCE_LOW).apply { description = "Shows while a job you started keeps running"; setSound(null, null) })
            val open = c.packageManager.getLaunchIntentForPackage(c.packageName)?.let {
                PendingIntent.getActivity(c, 0, it.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
            return Notification.Builder(c, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(WonderBusy.title.ifEmpty { "Working" })
                .setContentText(WonderBusy.detail.ifEmpty { "Keeps going while you use other apps" })
                .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .apply { if (open != null) setContentIntent(open); if (WonderBusy.total > 0) setProgress(WonderBusy.total, WonderBusy.done, false) else setProgress(0, 0, true) }
                .build()
        }
    }
}
