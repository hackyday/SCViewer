package com.scviewer.fire.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.scviewer.fire.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Tiene vivi i download quando l'app non è in primo piano.
 *
 * Non fa il lavoro: [DownloadManager] possiede coda e file. Il service
 * espone solo la foreground notification (progress) e si ferma da solo
 * quando non c'è più nulla di attivo.
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observing = false

    override fun onCreate() {
        super.onCreate()
        DownloadManager.init(applicationContext)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundSafe(buildNotification(emptyList()))
        DownloadManager.resume()
        if (observing) return START_NOT_STICKY
        observing = true
        scope.launch {
            DownloadManager.state.collectLatest { entries ->
                if (entries.none { it.isActive }) {
                    stopForegroundAndSelf()
                    return@collectLatest
                }
                val nm = getSystemService(NotificationManager::class.java)
                runCatching { nm.notify(NOTIF_ID, buildNotification(entries)) }
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundSafe(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= 29)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        runCatching {
            ServiceCompat.startForeground(this, NOTIF_ID, notification, type)
        }
    }

    private fun stopForegroundAndSelf() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL,
            getString(R.string.download_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.download_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(entries: List<DownloadEntry>): Notification {
        val active = entries.firstOrNull { it.isActive }
        val title = active?.displayName() ?: getString(R.string.download_notif_title)
        val text = when {
            active == null -> getString(R.string.download_notif_idle)
            else -> getString(
                R.string.download_notif_progress,
                active.progress,
                active.segmentsDone,
                active.segmentsTotal
            )
        }
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_sctv_logo)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(active != null)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (active != null) {
            builder.setProgress(100, active.progress.coerceIn(0, 100), false)
        }
        return builder.build()
    }

    companion object {
        private const val CHANNEL = "sctv_downloads"
        private const val NOTIF_ID = 43
        private const val ACTION_START = "com.scviewer.fire.download.START"
        private const val ACTION_STOP = "com.scviewer.fire.download.STOP"

        fun start(context: Context) {
            val intent = Intent(context, DownloadService::class.java).setAction(ACTION_START)
            runCatching {
                if (Build.VERSION.SDK_INT >= 26)
                    context.startForegroundService(intent)
                else context.startService(intent)
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, DownloadService::class.java).setAction(ACTION_STOP)
                )
            }
        }
    }
}
