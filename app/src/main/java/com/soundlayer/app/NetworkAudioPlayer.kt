package com.soundlayer.app

import android.content.Context
import androidx.annotation.StringRes
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import com.soundlayer.resolver.MediaAttribution
import com.soundlayer.resolver.ResolvedMediaSource
import com.soundlayer.resolver.mediaUserAgent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NetworkAudioState(
    val hasStream: Boolean = false,
    val metadata: MediaMetadata = MediaMetadata.EMPTY,
    val attribution: MediaAttribution? = null,
    val preparing: Boolean = false,
    val wantsPlayback: Boolean = false,
    val isPlaying: Boolean = false,
    val buffering: Boolean = false,
    val seekable: Boolean = false,
    val durationMs: Long = 0,
    val volume: Float = 0.55f,
    @StringRes val error: Int? = null,
    @StringRes val playbackMessage: Int? = null,
)

@androidx.annotation.OptIn(UnstableApi::class)
class NetworkAudioPlayer(
    context: Context,
    attributes: AudioAttributes,
    private val onPlaybackStopped: () -> Unit,
    private val onBecomingNoisy: () -> Unit,
) {
    private val mutableState = MutableStateFlow(NetworkAudioState())
    val state = mutableState.asStateFlow()
    private val player = ExoPlayer.Builder(context)
        .setAudioAttributes(attributes, false)
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .build()
    private var source: ResolvedMediaSource? = null
    private var awaitingReady = false
    private var resumePositionMs = 0L

    val positionMs: Long get() = player.currentPosition.coerceAtLeast(0)

    init {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = publish()

            override fun onPlayerError(error: PlaybackException) {
                if (source == null) return
                resumePositionMs = positionMs
                val response = generateSequence<Throwable>(error) { it.cause }
                    .filterIsInstance<InvalidResponseCodeException>().firstOrNull()?.responseCode
                val message = when {
                    response in expiredStatusCodes -> R.string.network_link_expired
                    response == 429 -> R.string.network_rate_limited
                    error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                        R.string.network_timeout
                    error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                        response != null -> R.string.network_connection_error
                    else -> R.string.network_unsupported
                }
                awaitingReady = false
                mutableState.value = state.value.copy(error = message)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY) {
                    onBecomingNoisy()
                }
            }
        })
    }

    fun load(resolved: ResolvedMediaSource, sameOriginal: Boolean) {
        val position = if (sameOriginal && state.value.error != null) resumePositionMs else 0L
        clear()
        source = resolved
        awaitingReady = true
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(resolved.requestHeaders["user-agent"] ?: mediaUserAgent)
            .setConnectTimeoutMs(8_000)
            .setReadTimeoutMs(8_000)
            .setDefaultRequestProperties(resolved.requestHeaders)
        val item = MediaItem.Builder().setUri(resolved.uri)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(resolved.title).setArtist(resolved.artist).build())
            .build()
        val mediaSource = ProgressiveMediaSource.Factory(http)
            .setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy(2) {
                override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorInfo): Long {
                    val status = (loadErrorInfo.exception as? InvalidResponseCodeException)?.responseCode
                    return if (status in expiredStatusCodes || status == 429) C.TIME_UNSET
                    else super.getRetryDelayMsFor(loadErrorInfo)
                }
            })
            .createMediaSource(item)
        player.setMediaSource(mediaSource, position)
        player.prepare()
        publish()
    }

    fun play() {
        mutableState.value = state.value.copy(playbackMessage = null)
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
        player.play()
        publish()
    }

    fun pause() {
        player.pause()
        publish()
    }

    fun seek(positionMs: Long) {
        if (state.value.seekable) player.seekTo(positionMs.coerceIn(0, state.value.durationMs))
    }

    fun setVolume(volume: Float) {
        val gain = volume.coerceIn(0f, 1f)
        player.volume = gain
        mutableState.value = state.value.copy(volume = gain)
    }

    fun reportForegroundError() {
        mutableState.value = state.value.copy(playbackMessage = R.string.network_foreground_error)
    }

    fun clear() {
        source = null
        awaitingReady = false
        resumePositionMs = 0L
        player.pause()
        player.clearMediaItems()
        mutableState.value = NetworkAudioState(volume = state.value.volume)
        onPlaybackStopped()
    }

    fun release() = player.release()

    private fun publish() {
        val resolved = source ?: return
        val current = state.value
        if (player.playbackState == Player.STATE_READY && awaitingReady) {
            awaitingReady = false
            if (!player.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)) {
                player.stop()
                mutableState.value = current.copy(preparing = false, error = R.string.network_unsupported)
                return
            }
        }
        val duration = player.duration.coerceAtLeast(0)
        val wantsPlayback = player.playWhenReady && player.playerError == null &&
            player.playbackState != Player.STATE_ENDED
        mutableState.value = current.copy(
            hasStream = true,
            metadata = player.mediaMetadata,
            attribution = resolved.attribution,
            preparing = awaitingReady,
            wantsPlayback = wantsPlayback,
            isPlaying = player.isPlaying,
            buffering = player.playbackState == Player.STATE_BUFFERING,
            seekable = player.isCurrentMediaItemSeekable && duration > 0,
            durationMs = duration,
        )
        if (current.wantsPlayback && !wantsPlayback) onPlaybackStopped()
    }

    private companion object {
        val expiredStatusCodes = setOf(401, 403, 404, 410)
    }
}
