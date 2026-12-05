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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged

class MixerPlaybackService : Service() {
    internal lateinit var engine: MixerEngine
        private set
    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var session: MediaSession
    private lateinit var notifications: NotificationManager
    private lateinit var openMixer: PendingIntent
    private var foreground = false

    inner class LocalBinder : Binder() {
        val service: MixerPlaybackService get() = this@MixerPlaybackService
    }

    override fun onCreate() {
        super.onCreate()
        val sources = NetworkSourceController(
            this, listOf(YtDlpResolver(this), WikimediaCommonsResolver, HttpsAudioSourceResolver),
        )
        engine = MixerEngine(this, sources)
        notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(
            CHANNEL_ID, getString(R.string.mixer_title), NotificationManager.IMPORTANCE_LOW,
        ))
        openMixer = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        session = MediaSession(this, "SoundLayer").apply {
            setSessionActivity(openMixer)
            setCallback(object : MediaSession.Callback() {
                override fun onPause() = engine.pauseAll()
                override fun onStop() = engine.pauseAll()
                override fun onSeekTo(pos: Long) = seekNetwork(pos)
            })
        }
        scope.launch {
            engine.state.map { it.notificationTrack?.let(::mediaControls) }
                .distinctUntilChanged().collect(::updateControls)
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAUSE) engine.pauseAll()
        if (!engine.state.value.wantsPlayback) stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun seekNetwork(positionMs: Long) {
        engine.state.value.notificationTrack?.let { track -> engine.seek(track.id, positionMs) }
        updateControls(engine.state.value.notificationTrack?.let(::mediaControls))
    }

    private fun mediaControls(track: TrackState) = MediaControls(
        track.id, track.config.name, track.network?.metadata?.artist?.toString(),
        track.network?.durationMs ?: 0L, track.network?.seekable == true, track.isPlaying,
    )

    // Android exempts notifications linked to a valid media session token.
    @SuppressLint("NotificationPermission")
    private fun updateControls(track: MediaControls?) {
        if (track == null) {
            session.isActive = false
            if (foreground) {
                session.setPlaybackState(PlaybackState.Builder()
                    .setState(PlaybackState.STATE_STOPPED, 0L, 0f)
                    .build())
                foreground = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return
        }

        val title = track.title
        val artist = track.artist
        session.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, track.durationMs)
            .build())
        val actions = PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP or
            (if (track.seekable) PlaybackState.ACTION_SEEK_TO else 0L)
        session.setPlaybackState(PlaybackState.Builder()
            .setActions(actions)
            .setState(
                if (track.isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_BUFFERING,
                engine.position(track.id), if (track.isPlaying) 1f else 0f,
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
                engine.reportForegroundError()
                stopSelf()
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        session.release()
        engine.release()
        super.onDestroy()
    }

    private data class MediaControls(
        val id: Long,
        val title: String,
        val artist: String?,
        val durationMs: Long,
        val seekable: Boolean,
        val isPlaying: Boolean,
    )

    private companion object {
        const val CHANNEL_ID = "network_playback"
        const val NOTIFICATION_ID = 1
        const val ACTION_PAUSE = "com.soundlayer.app.PAUSE_NETWORK"
    }
}
