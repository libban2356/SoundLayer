package com.soundlayer.app

import android.content.Context
import android.util.Log
import androidx.annotation.StringRes
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.DefaultDashChunkSource
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.hls.HlsDataSourceFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import androidx.media3.exoplayer.upstream.ParsingLoadable
import com.soundlayer.resolver.MediaAttribution
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.SequenceInputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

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
    val waitingForNetwork: Boolean = false,
    @StringRes val error: Int? = null,
)

@androidx.annotation.OptIn(UnstableApi::class)
internal class NetworkAudioPlayer(
    context: Context,
    attributes: AudioAttributes,
    private val onBecomingNoisy: () -> Unit,
) {
    private val mutableState = MutableStateFlow(NetworkAudioState())
    val state = mutableState.asStateFlow()
    private val cache = AudioCacheManager.get(context)
    private val localSource = DefaultDataSource.Factory(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val player = ExoPlayer.Builder(context)
        .setLoadControl(object : DefaultLoadControl(
            DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
            55_000,
            60_000,
            1_500,
            3_000,
            12 * 1024 * 1024,
            DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS,
            DEFAULT_BACK_BUFFER_DURATION_MS,
            DEFAULT_RETAIN_BACK_BUFFER_FROM_KEYFRAME,
        ) {
            override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
                if (parameters.bufferedDurationUs >= 15_000_000 &&
                    (!parameters.playWhenReady || !cache.allowExtraBuffer())
                ) return false
                return super.shouldContinueLoading(parameters)
            }
        })
        .setAudioAttributes(attributes, false)
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .build()
    private var source: NetworkStream? = null
    val stream get() = source
    private var awaitingReady = false
    private var resumePositionMs = 0L
    private var recovery: Job? = null
    private var recovering = false
    private var lastRefreshPositionMs: Long? = null
    private var lastUnexpectedEndPositionMs: Long? = null
    private var bypassCache = false
    private var repairAttempted = false
    internal var refreshSource: suspend (NetworkStream) -> NetworkStream? = { null }

    val positionMs: Long get() = player.currentPosition.coerceAtLeast(0)
    val bufferedPositionMs: Long get() = if (recovering) positionMs else player.bufferedPosition.coerceAtLeast(0)

    init {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = publish()

            override fun onPlayerError(error: PlaybackException) {
                val stream = source ?: return
                if (stream.localFile) {
                    awaitingReady = false
                    mutableState.value = state.value.copy(error = R.string.download_missing, waitingForNetwork = false)
                    return
                }
                resumePositionMs = positionMs
                val response = error.causes().filterIsInstance<InvalidResponseCodeException>()
                    .firstOrNull()?.responseCode
                val connectionError = error.errorCode in networkErrors
                val refresh = stream.canRefresh && (stream.cachedOnly || response in expiredStatusCodes || response == 416)
                val cacheError = error.causes().any { it is Cache.CacheException } ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
                val changed = error.causes().any { it is CachedRepresentationChanged }
                val malformed = error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                    error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                if ((changed || malformed) && !repairAttempted && !stream.cachedOnly && cache.hasNetwork) {
                    repairAttempted = true
                    recover(stream, repairCache = true)
                    return
                }
                if (refresh && lastRefreshPositionMs?.let { resumePositionMs - it < 30_000 } != true) {
                    recover(stream, refresh = true)
                    return
                }
                if (cacheError && !bypassCache && !stream.cachedOnly && cache.hasNetwork) {
                    bypassCache = true
                    recover(stream)
                    return
                }
                if (player.playWhenReady && error.causes().any { it is EOFException } &&
                    lastUnexpectedEndPositionMs?.let { abs(resumePositionMs - it) < 30_000 } != true
                ) {
                    // A connection failure can interrupt an MP4 atom mid-read. Retry with fresh extractor state.
                    lastUnexpectedEndPositionMs = resumePositionMs
                    recover(stream, waitForConnection = true)
                    return
                }
                if (connectionError && player.playWhenReady) {
                    recover(stream, waitForConnection = true)
                    return
                }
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
                mutableState.value = state.value.copy(error = message, waitingForNetwork = false)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY) {
                    onBecomingNoisy()
                }
            }
        })
    }

    fun load(stream: NetworkStream) = prepare(stream, stream.link?.startMs ?: 0L)

    fun updateLink(stream: NetworkStream) {
        source = source?.copy(original = stream.original, link = stream.link)
    }

    private fun prepare(stream: NetworkStream, position: Long) {
        source = stream
        awaitingReady = true
        val resolved = stream.source
        val http = stream.httpFactory()
        if (BuildConfig.DEBUG) http.setTransferListener(RequestLog(stream.cacheKey.take(12)))
        val upstream = http.takeUnless { stream.cachedOnly }
        val type = if (stream.cachedOnly || (stream.localFile && stream.adaptiveFile == null)) {
            C.CONTENT_TYPE_OTHER
        } else Util.inferContentType(resolved.uri)
        val offline = stream.adaptiveFile?.let(AdaptiveAudioPlayback::factory)
        val offlineHlsRendition = stream.streamKeys.singleOrNull()?.takeIf {
            offline != null && type == C.CONTENT_TYPE_HLS && it.groupIndex == HlsMultivariantPlaylist.GROUP_INDEX_AUDIO
        }?.streamIndex
        val item = MediaItem.Builder().setUri(resolved.uri)
            .setStreamKeys(if (offlineHlsRendition == null) stream.streamKeys else emptyList())
            .setMediaMetadata(MediaMetadata.Builder().setTitle(resolved.title).setArtist(resolved.artist).build())
            .build()
        val policy = object : DefaultLoadErrorHandlingPolicy(2) {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorInfo): Long {
                if (loadErrorInfo.exception.causes().any { it is CachedRepresentationChanged }) return C.TIME_UNSET
                val status = loadErrorInfo.exception.causes()
                    .filterIsInstance<InvalidResponseCodeException>().firstOrNull()?.responseCode
                return if (status in expiredStatusCodes || status == 416 || status == 429) C.TIME_UNSET
                else super.getRetryDelayMsFor(loadErrorInfo)
            }
        }
        val data = when {
            offline != null -> offline
            stream.localFile -> localSource
            bypassCache -> http
            else -> cache.factory(stream.cacheKey, type in setOf(C.CONTENT_TYPE_HLS, C.CONTENT_TYPE_DASH), upstream)
        }
        val useCache = !bypassCache && offline == null
        val manifest = offline ?: DataSource.Factory {
            if (useCache) cache.manifestSource(stream.cacheKey, http) else http.createDataSource()
        }
        val mediaSource = when (type) {
            C.CONTENT_TYPE_HLS -> HlsMediaSource.Factory(HlsDataSourceFactory { dataType ->
                when (dataType) {
                    C.DATA_TYPE_MEDIA -> data.createDataSource()
                    C.DATA_TYPE_MANIFEST -> manifest.createDataSource()
                    else -> offline?.createDataSource() ?: http.createDataSource()
                }
            }).setPlaylistParserFactory(hlsPlaylistParsers(stream.cacheKey.takeIf { useCache }, offlineHlsRendition))
                .setLoadErrorHandlingPolicy(policy).createMediaSource(item)
            C.CONTENT_TYPE_DASH -> DashMediaSource.Factory(DefaultDashChunkSource.Factory(data), manifest)
                .setManifestParser(cacheManifest(stream.cacheKey.takeIf { useCache }, DashManifestParser()) { !it.dynamic })
                .setLoadErrorHandlingPolicy(policy).createMediaSource(item)
            else -> ProgressiveMediaSource.Factory(data).setContinueLoadingCheckIntervalBytes(64 * 1024)
                .setLoadErrorHandlingPolicy(policy)
                .createMediaSource(item)
        }
        mutableState.value = state.value.copy(error = null, waitingForNetwork = false)
        player.setMediaSource(mediaSource, position)
        player.prepare()
        publish()
    }

    private fun hlsPlaylistParsers(key: String?, offlineRendition: Int?): HlsPlaylistParserFactory =
        object : HlsPlaylistParserFactory {
            private val delegate = DefaultHlsPlaylistParserFactory()

            private fun cachePlaylist(parser: ParsingLoadable.Parser<HlsPlaylist>) = cacheManifest(key, parser) {
                it is HlsMultivariantPlaylist || (it is HlsMediaPlaylist && it.hasEndTag)
            }

            override fun createPlaylistParser(): ParsingLoadable.Parser<HlsPlaylist> {
                val parser = cachePlaylist(delegate.createPlaylistParser())
                if (offlineRendition == null) return parser
                return ParsingLoadable.Parser { uri, input ->
                    val playlist = parser.parse(uri, input)
                    if (playlist is HlsMultivariantPlaylist) offlineHlsPlaylist(playlist, offlineRendition) else playlist
                }
            }

            override fun createPlaylistParser(
                multivariantPlaylist: HlsMultivariantPlaylist,
                previousMediaPlaylist: HlsMediaPlaylist?,
            ) = cachePlaylist(delegate.createPlaylistParser(multivariantPlaylist, previousMediaPlaylist))
        }

    private fun <T> cacheManifest(
        key: String?,
        parser: ParsingLoadable.Parser<T>,
        canCache: (T) -> Boolean,
    ): ParsingLoadable.Parser<T> = ParsingLoadable.Parser { uri, input ->
        if (key == null || !cache.settings.value.enabled) return@Parser parser.parse(uri, input)
        val copy = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        val limit = 512 * 1024
        while (copy.size() < limit) {
            val count = input.read(buffer, 0, minOf(buffer.size, limit - copy.size()))
            if (count < 0) break
            copy.write(buffer, 0, count)
        }
        val bytes = copy.toByteArray()
        if (bytes.size == limit) {
            parser.parse(uri, SequenceInputStream(ByteArrayInputStream(bytes), input))
        } else {
            parser.parse(uri, ByteArrayInputStream(bytes)).also { parsed ->
                if (canCache(parsed)) cache.storeManifest(key, uri, bytes)
            }
        }
    }

    fun play() {
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
        if ((player.playerError != null || state.value.error != null) && !recovering) {
            lastRefreshPositionMs = null
            lastUnexpectedEndPositionMs = null
            repairAttempted = false
            awaitingReady = true
            mutableState.value = state.value.copy(error = null)
            player.prepare()
        }
        player.play()
        publish()
    }

    fun pause() {
        val wasRecovering = recovering
        cancelRecovery()
        player.pause()
        if (wasRecovering) {
            awaitingReady = false
            mutableState.value = state.value.copy(preparing = false, waitingForNetwork = false)
        }
        publish()
    }

    fun seek(positionMs: Long) {
        if (!state.value.seekable) return
        resumePositionMs = positionMs.coerceIn(0, state.value.durationMs)
        player.seekTo(resumePositionMs)
        if (player.playerError != null) {
            cancelRecovery()
            lastRefreshPositionMs = null
            lastUnexpectedEndPositionMs = null
            mutableState.value = state.value.copy(error = null, waitingForNetwork = false)
            player.prepare()
        }
    }

    fun setVolume(gain: Float) {
        player.volume = gain
    }

    fun release() {
        scope.cancel()
        source = null
        player.release()
    }

    private fun cancelRecovery() {
        recovery?.cancel()
        recovery = null
        recovering = false
    }

    private fun recover(
        stream: NetworkStream,
        refresh: Boolean = false,
        waitForConnection: Boolean = false,
        repairCache: Boolean = false,
    ) {
        if (recovering) return
        recovering = true
        if (refresh) lastRefreshPositionMs = resumePositionMs
        val resume = player.playWhenReady
        if (refresh || waitForConnection) {
            mutableState.value = state.value.copy(waitingForNetwork = true, error = null)
        }
        recovery = scope.launch {
            if (waitForConnection) delay(2_000)
            // A paused preparation reports the miss so it can be retried with the play button.
            while (!cache.hasNetwork && resume) delay(1_000)
            val next = try {
                when {
                    refresh -> {
                        var resolved = if (cache.hasNetwork) refreshSource(stream) else null
                        if (resolved == null && resume && !cache.hasNetwork) {
                            while (!cache.hasNetwork) delay(1_000)
                            resolved = refreshSource(stream)
                        }
                        resolved
                    }
                    repairCache -> {
                        if (cache.hasBytes(stream.cacheKey)) {
                            // Other tracks may still read this resource. Retry this channel upstream.
                            bypassCache = true
                            stream
                        } else null
                    }
                    else -> stream
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("SoundLayerCache", "Audio source recovery failed (${error.javaClass.simpleName})")
                null
            }
            recovering = false
            recovery = null
            if (next == null) {
                awaitingReady = false
                mutableState.value = state.value.copy(
                    waitingForNetwork = false,
                    error = when {
                        repairCache -> R.string.network_unsupported
                        cache.hasNetwork -> R.string.network_link_expired
                        else -> R.string.network_offline_gap
                    },
                )
                publish()
                return@launch
            }
            if (next.cacheKey != stream.cacheKey) bypassCache = false
            prepare(next, resumePositionMs)
        }
        publish()
    }

    private fun publish() {
        val resolved = source?.source ?: return
        val current = state.value
        if (player.playbackState == Player.STATE_READY && awaitingReady) {
            awaitingReady = false
            if (!player.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)) {
                player.pause()
                player.stop()
                mutableState.value = current.copy(preparing = false, wantsPlayback = false,
                    isPlaying = false, buffering = false, error = R.string.network_unsupported)
                return
            }
        }
        val duration = player.duration.coerceAtLeast(0)
        val wantsPlayback = player.playWhenReady && (current.error == null || recovering) &&
            (player.playerError == null || recovering) &&
            player.playbackState != Player.STATE_ENDED
        mutableState.value = current.copy(
            hasStream = true,
            metadata = player.mediaMetadata,
            attribution = resolved.attribution,
            preparing = awaitingReady,
            wantsPlayback = wantsPlayback,
            isPlaying = player.isPlaying,
            buffering = player.playbackState == Player.STATE_BUFFERING || recovering,
            seekable = player.isCurrentMediaItemSeekable && duration > 0,
            durationMs = duration,
        )
    }

    private companion object {
        val expiredStatusCodes = setOf(401, 403, 404, 410)
        val networkErrors = setOf(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        )
    }
}

private fun Throwable.causes(): Sequence<Throwable> = generateSequence(this) { it.cause }

@androidx.annotation.OptIn(UnstableApi::class)
internal fun offlineHlsPlaylist(playlist: HlsMultivariantPlaylist, rendition: Int): HlsMultivariantPlaylist {
    val audio = playlist.audios.getOrNull(rendition)
    val uri = audio?.url ?: throw java.io.IOException("Offline HLS audio rendition is missing")
    // Media3 starts HLS playback from a variant. Keep the selected audio playlist and parent variables.
    val variant = HlsMultivariantPlaylist.Variant(uri, audio.format, null, null, null, null)
    return HlsMultivariantPlaylist(playlist.baseUri, playlist.tags, listOf(variant), emptyList(), emptyList(),
        emptyList(), emptyList(), null, emptyList(), playlist.hasIndependentSegments, playlist.variableDefinitions,
        emptyList())
}

/** Debug-only request counters. Never log media URLs, request headers or tokens. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class RequestLog(private val key: String) : TransferListener {
    private val bytes = ConcurrentHashMap<DataSource, Long>()

    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        Log.d("SoundLayerCache", "HTTP open $key position=${dataSpec.position} length=${dataSpec.length}")
    }

    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        bytes[source] = 0
        val status = (source as? DefaultHttpDataSource)?.responseCode
        Log.d("SoundLayerCache", "HTTP response $key status=$status position=${dataSpec.position}")
    }

    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
        bytes.computeIfPresent(source) { _, count -> count + bytesTransferred }
    }

    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        Log.d("SoundLayerCache", "HTTP end $key position=${dataSpec.position} received=${bytes.remove(source)}")
    }
}
