package com.soundlayer.app

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.StringRes
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface TrackSource {
    data class Sample(val resourceId: Int) : TrackSource
    data class Document(val uri: Uri) : TrackSource
}

data class TrackState(
    val id: Long,
    val name: String,
    val source: TrackSource,
    val volume: Float,
    val isReady: Boolean = false,
    @StringRes val error: Int? = null,
)

data class MixerState(
    val tracks: List<TrackState> = emptyList(),
    val wantsPlayback: Boolean = false,
    @StringRes val message: Int? = null,
) {
    val canPlay: Boolean get() = tracks.any { it.error == null }
}

@androidx.annotation.OptIn(UnstableApi::class)
class MixerEngine(private val context: Context) {
    private val mainLooper = Looper.getMainLooper()
    private val mainHandler = Handler(mainLooper)
    private val audioManager = checkNotNull(context.getSystemService(AudioManager::class.java))
    private val attributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()
    private val players = mutableMapOf<Long, ExoPlayer>()
    private val mutableState = MutableStateFlow(MixerState())
    val state = mutableState.asStateFlow()
    private var nextId = 0L
    private var focusRequest: AudioFocusRequest? = null
    private var foreground = true
    val network = NetworkAudioPlayer(
        context, attributes, ::networkStopped, ::pauseAll,
    )

    fun addTrack(name: String, source: TrackSource) {
        val track = TrackState(nextId++, name, source, volume = 0.25f)
        val uri = when (source) {
            is TrackSource.Sample -> Uri.parse("android.resource://${context.packageName}/${source.resourceId}")
            is TrackSource.Document -> source.uri
        }
        val player = ExoPlayer.Builder(context)
            .setLooper(mainLooper)
            .setAudioAttributes(attributes, false)
            .setHandleAudioBecomingNoisy(true)
            .build()
        players[track.id] = player
        mutableState.value = state.value.copy(tracks = state.value.tracks + track)
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (players[track.id] !== player || playbackState != Player.STATE_READY) return
                if (player.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)) {
                    updateTrack(track.id) { it.copy(isReady = true) }
                } else {
                    failTrack(track.id, R.string.track_undecodable)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (players[track.id] !== player) return
                val message = when (error.errorCode) {
                    PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
                    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                    PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> R.string.track_unreadable
                    else -> R.string.track_undecodable
                }
                failTrack(track.id, message)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY) {
                    pauseAll()
                }
            }
        })
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        player.repeatMode = Player.REPEAT_MODE_ONE
        player.volume = track.volume
        player.setMediaItem(MediaItem.fromUri(uri))
        player.playWhenReady = state.value.wantsPlayback
        player.prepare()
    }

    fun setVolume(id: Long, volume: Float) {
        val player = players[id] ?: return
        val gain = volume.coerceIn(0f, 1f)
        player.volume = gain
        updateTrack(id) { it.copy(volume = gain) }
    }

    fun removeTrack(id: Long) {
        detachPlayer(id)
        mutableState.value = state.value.copy(tracks = state.value.tracks.filterNot { it.id == id })
        if (players.isEmpty()) pause()
    }

    fun play() {
        if (players.isEmpty() || state.value.wantsPlayback) return
        if (!requestFocus()) return
        mutableState.value = state.value.copy(wantsPlayback = true, message = null)
        players.values.forEach { it.play() }
    }

    fun playNetwork() {
        val source = network.state.value
        if (!source.hasStream || source.preparing || source.error != null || !requestFocus()) return
        network.play()
    }

    fun setForeground(visible: Boolean) {
        foreground = visible
        if (!visible && !network.state.value.wantsPlayback) pause()
    }

    private fun requestFocus(): Boolean {
        if (focusRequest != null) return true
        lateinit var request: AudioFocusRequest
        request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ change ->
                if (focusRequest === request && change < 0) pauseAll()
            }, mainHandler)
            .build()
        if (audioManager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            mutableState.value = state.value.copy(message = R.string.focus_unavailable)
            return false
        }
        focusRequest = request
        mutableState.value = state.value.copy(message = null)
        return true
    }

    fun pause() {
        mutableState.value = state.value.copy(wantsPlayback = false)
        players.values.forEach { it.pause() }
        abandonFocusIfIdle()
    }

    fun pauseAll() {
        network.pause()
        pause()
    }

    private fun networkStopped() {
        if (!foreground) pause() else abandonFocusIfIdle()
    }

    private fun abandonFocusIfIdle() {
        if (state.value.wantsPlayback || network.state.value.wantsPlayback) return
        val request = focusRequest
        focusRequest = null
        if (request != null) audioManager.abandonAudioFocusRequest(request)
    }

    fun release() {
        pauseAll()
        network.release()
        players.keys.toList().forEach(::detachPlayer)
    }

    private fun failTrack(id: Long, @StringRes error: Int) {
        detachPlayer(id)
        updateTrack(id) { it.copy(isReady = false, error = error) }
        if (players.isEmpty()) pause()
    }

    private fun detachPlayer(id: Long) {
        val player = players.remove(id) ?: return
        player.playWhenReady = false
        // A listener may be dispatching when the player fails. Release after it returns.
        mainHandler.post { player.release() }
    }

    private inline fun updateTrack(id: Long, update: (TrackState) -> TrackState) {
        mutableState.value = state.value.copy(
            tracks = state.value.tracks.map { if (it.id == id) update(it) else it }
        )
    }
}
