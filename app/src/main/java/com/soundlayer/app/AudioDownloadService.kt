package com.soundlayer.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class AudioDownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val manager by lazy { AudioDownloadManager.get(this) }
    private var wakeLock: PowerManager.WakeLock? = null
    private var idleObserver: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(
            CHANNEL, getString(R.string.download_list), NotificationManager.IMPORTANCE_LOW,
        ))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val open = PendingIntent.getActivity(this, 1,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(getString(R.string.download_running))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        try {
            startForeground(NOTIFICATION, notification)
        } catch (_: IllegalStateException) {
            manager.serviceStopped(timedOut = true)
            manager.feedback(R.string.download_background_unavailable)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:audioDownload")
                .apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
        }
        manager.serviceStarted()
        idleObserver?.cancel()
        idleObserver = scope.launch {
            combine(manager.state, manager.working) { state, working ->
                working || state.tasks.any { it.phase == DownloadPhase.Queued || it.phase == DownloadPhase.Running }
            }.collect { busy ->
                if (!busy && stopSelfResult(startId)) {
                    manager.serviceStopped()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        manager.serviceStopped(timedOut = true)
        stopSelf()
    }

    override fun onDestroy() {
        manager.serviceStopped()
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "audio_download"
        private const val NOTIFICATION = 41
    }
}
