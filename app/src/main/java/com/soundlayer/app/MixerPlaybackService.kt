package com.soundlayer.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.soundlayer.resolver.HttpsAudioSourceResolver
import com.soundlayer.resolver.YtDlpResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MixerPlaybackService : Service() {
    lateinit var engine: MixerEngine
        private set
    internal lateinit var sources: NetworkSourceController
        private set
    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var session: MediaSession
    private lateinit var notifications: NotificationManager
    private lateinit var openMixer: PendingIntent
    private var foreground = false

    inner class LocalBinder : Binder() {
        val service: MixerPlaybackService get() = this@MixerPlaybackService
    }

    override fun onCreate() {
        super.onCreate()
        engine = MixerEngine(this)
        sources = NetworkSourceController(
            this, listOf(YtDlpResolver(this), WikimediaCommonsResolver, HttpsAudioSourceResolver), engine.network::load,
        )
        engine.network.refreshSource = sources::refresh
        engine.addTrack(getString(R.string.rain), TrackSource.Sample(R.raw.rain))
        engine.addTrack(getString(R.string.brown_noise), TrackSource.Sample(R.raw.brown_noise))
        notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(
            CHANNEL_ID, getString(R.string.network_title), NotificationManager.IMPORTANCE_LOW,
        ))
        openMixer = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        session = MediaSession(this, "SoundLayer").apply {
            setSessionActivity(openMixer)
            setCallback(object : MediaSession.Callback() {
                override fun onPause() = engine.network.pause()
                override fun onStop() = engine.pauseAll()
                override fun onSeekTo(pos: Long) = seekNetwork(pos)
            })
        }
        scope.launch { engine.network.state.collect { updateControls() } }
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAUSE) engine.network.pause()
        if (!engine.network.state.value.wantsPlayback) stopSelf(startId)
        return START_NOT_STICKY
    }

    fun seekNetwork(positionMs: Long) {
        engine.network.seek(positionMs)
        updateControls()
    }

    // Android exempts notifications linked to a valid media session token.
    @SuppressLint("NotificationPermission")
    private fun updateControls() {
        val state = engine.network.state.value
        if (!state.wantsPlayback) {
            session.isActive = false
            if (foreground) {
                session.setPlaybackState(PlaybackState.Builder()
                    .setState(PlaybackState.STATE_STOPPED, engine.network.positionMs, 0f)
                    .build())
                foreground = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return
        }

        val title = state.metadata.title?.toString() ?: getString(R.string.network_title)
        val artist = state.metadata.artist?.toString()
        session.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, state.durationMs)
            .build())
        val actions = PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP or
            (if (state.seekable) PlaybackState.ACTION_SEEK_TO else 0L)
        session.setPlaybackState(PlaybackState.Builder()
            .setActions(actions)
            .setState(
                if (state.buffering) PlaybackState.STATE_BUFFERING else PlaybackState.STATE_PLAYING,
                engine.network.positionMs, if (state.isPlaying) 1f else 0f,
            )
            .build())
        session.isActive = true

        val pause = PendingIntent.getService(
            this, 0, Intent(this, MixerPlaybackService::class.java).setAction(ACTION_PAUSE),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(artist)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openMixer)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_media_pause),
                getString(R.string.pause_mix), pause,
            ).build())
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0))
            .build()
        if (foreground) {
            notifications.notify(NOTIFICATION_ID, notification)
        } else {
            try {
                startService(Intent(this, MixerPlaybackService::class.java))
                val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                } else 0
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
                foreground = true
            } catch (_: IllegalStateException) {
                engine.pauseAll()
                engine.network.reportForegroundError()
                stopSelf()
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        sources.release()
        session.release()
        engine.release()
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL_ID = "network_playback"
        const val NOTIFICATION_ID = 1
        const val ACTION_PAUSE = "com.soundlayer.app.PAUSE_NETWORK"
    }
}
