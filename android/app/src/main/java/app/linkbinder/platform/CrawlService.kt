package app.linkbinder.platform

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
import app.linkbinder.MainActivity
import app.linkbinder.MainViewModel
import app.linkbinder.R

/**
 * Keeps a long crawl alive while the app is in the background or the screen is off, with a progress notification
 * ("Page 18/60 · Cancel"). The work itself runs in [MainViewModel]'s app-wide scope; this only holds the process.
 */
class CrawlService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            MainViewModel.instance?.cancel()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_PAUSE) {
            MainViewModel.instance?.togglePause()
            return START_NOT_STICKY
        }
        val n = build(this, intent?.getStringExtra(EXTRA_TEXT) ?: "Starting…", -1, false)
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(ID, n)
        } catch (e: Exception) {
            stopSelf()   // not allowed right now (e.g. started from the background); the run continues regardless
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "crawl"
        private const val ID = 7
        private const val EXTRA_TEXT = "text"
        private const val ACTION_CANCEL = "app.linkbinder.CANCEL"
        private const val ACTION_PAUSE = "app.linkbinder.PAUSE"

        private fun channel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null)
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Building", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Progress while LinkBinder reads pages and builds a file"
                    setShowBadge(false)
                })
        }

        private fun build(context: Context, text: String, percent: Int, paused: Boolean): Notification {
            channel(context)
            val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
            val cancel = PendingIntent.getService(context, 1, Intent(context, CrawlService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE)
            val pause = PendingIntent.getService(context, 2, Intent(context, CrawlService::class.java).setAction(ACTION_PAUSE),
                PendingIntent.FLAG_IMMUTABLE)
            return Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle("LinkBinder")
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setContentIntent(open)
                .setProgress(100, percent.coerceAtLeast(0), percent < 0)
                .addAction(Notification.Action.Builder(null, if (paused) "Resume" else "Pause", pause).build())
                .addAction(Notification.Action.Builder(null, "Cancel", cancel).build())
                .build()
        }

        fun start(context: Context) {
            try { context.startForegroundService(Intent(context, CrawlService::class.java).putExtra(EXTRA_TEXT, "Starting…")) }
            catch (e: Exception) { }
        }

        fun update(context: Context, text: String, percent: Int, paused: Boolean = false) {
            try { context.getSystemService(NotificationManager::class.java).notify(ID, build(context, text, percent, paused)) }
            catch (e: SecurityException) { }   // notifications not allowed: the run still works
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CrawlService::class.java))
            context.getSystemService(NotificationManager::class.java).cancel(ID)
        }
    }
}
