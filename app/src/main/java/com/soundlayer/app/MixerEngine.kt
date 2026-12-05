
package com.soundlayer.app

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.StringRes
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@androidx.annotation.OptIn(UnstableApi::class)
internal class MixerEngine(private val context: Context, private val sources: NetworkSourceController) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val audioManager = checkNotNull(context.getSystemService(AudioManager::class.java))
    private val attributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()
    private val store = MixerSourceStore(context)
    private val library = AudioLibrary.get(context)
    private val cache = AudioCacheManager.get(context)
    private val initial = store.load()
    private val mutableState = MutableStateFlow(MixerState(initial.map { TrackState(it) }))
    val state = mutableState.asStateFlow()
    private var nextId = (initial.maxOfOrNull { it.id } ?: -1L) + 1
    private val localPlayers = mutableMapOf<Long, ExoPlayer>()
    private val networkPlayers = mutableMapOf<Long, NetworkAudioPlayer>()
    private val observers = mutableMapOf<Long, Job>()
    private val resolutions = mutableMapOf<Long, Job>()
    private val pendingImports = mutableSetOf<Long>()
    private val announceImports = mutableSetOf<Long>()
    private var focusRequest: AudioFocusRequest? = null

    fun addDocument(name: String, uri: Uri) {
        add(TrackConfig(nextId++, name, TrackSource.Document(uri), 0.25f))
    }

    fun addNetwork(link: String, preferredKey: String? = null, notify: Boolean = false) {
        val id = nextId++
        add(TrackConfig(id, context.getString(R.string.network_audio), TrackSource.Network(link, preferredKey), 0.55f))
        pendingImports.add(id)
        if (notify) announceImports.add(id)
        resolve(id, link, preferredKey)
    }

    fun addFromHistory(source: LibrarySource) = addNetwork(source.link, source.key, notify = true)

    fun addDownloaded(audio: DownloadedAudio): Boolean {
        val stream = library.stream(audio) ?: return false
        val source = audio.source
        val id = nextId++
        add(TrackConfig(id, source.name, TrackSource.Network(source.link, source.key), 0.55f))
        pendingImports.add(id)
        val player = newNetworkPlayer()
        player.load(stream)
        attachNetwork(id, player)
        return true
    }

    fun downloadSource(track: TrackState): LibrarySource? {
        val source = track.config.source as? TrackSource.Network ?: return null
        val stream = networkPlayers[track.id]?.stream
        val link = stream?.link?.takeUnless { it.shortLink } ?: sources.knownLink(source.link)
        val key = stream?.cacheKey ?: source.preferredKey
            ?: link?.inputUrl?.let { cache.keyFor(it.toUri()) } ?: return null
        return LibrarySource(key, source.link, track.config.defaultName,
            track.network?.metadata?.artist?.toString() ?: stream?.source?.artist, track.network?.durationMs ?: 0,
            link?.takeIf { it.platform != null && !it.shortLink }?.sourceId)
    }

    fun downloadTrack(id: Long) {
        val current = track(id) ?: return
        val network = current.config.source as? TrackSource.Network ?: return
        val downloads = AudioDownloadManager.get(context)
        downloadSource(current)?.let { downloads.enqueue(it); return }
        scope.launch {
            val result = sources.resolve(network.link, network.preferredKey)
            val stream = result.stream
            if (stream == null) {
                downloads.feedback(result.error ?: R.string.network_invalid_link)
                return@launch
            }
            downloads.enqueue(LibrarySource(stream.cacheKey, network.link,
                stream.source.title ?: current.config.defaultName, stream.source.artist,
                sourceId = stream.link?.takeIf { it.platform != null && !it.shortLink }?.sourceId))
        }
    }

    fun deleteDownloaded(audio: DownloadedAudio): Int {
        val source = audio.source
        val inUse = state.value.tracks.any { track ->
            val channel = track.config.source as? TrackSource.Network ?: return@any false
            val stream = networkPlayers[track.id]?.stream
            stream?.let { it.localFile && it.cacheKey == source.key } == true ||
                channel.preferredKey == source.key ||
                (track.resolving && sources.knownLink(channel.link)?.sourceId?.let { id ->
                    id == source.sourceId || id == sources.knownLink(source.link)?.sourceId
                } == true)
        }
        return when {
            inUse -> R.string.download_in_use
            library.deleteDownload(source.key) -> R.string.download_deleted
            else -> R.string.download_delete_error
        }
    }

    private fun add(config: TrackConfig) {
        mutableState.value = state.value.copy(tracks = state.value.tracks + TrackState(config))
        persist()
    }

    fun setVolume(id: Long, volume: Float) {
        changeConfig(id) { it.copy(volume = volume.coerceIn(0f, 1f)) }
        applyGain(id)
    }

    fun toggleMute(id: Long) {
        changeConfig(id) { it.copy(muted = !it.muted) }
        applyGain(id)
    }

    private fun applyGain(id: Long) {
        val gain = track(id)?.config?.gain ?: return
        localPlayers[id]?.volume = gain
        networkPlayers[id]?.setVolume(gain)
    }

    fun moveTrack(id: Long, targetId: Long) {
        val tracks = state.value.tracks.toMutableList()
        val from = tracks.indexOfFirst { it.id == id }
        val target = tracks.indexOfFirst { it.id == targetId }
        if (from < 0 || target < 0 || from == target) return
        tracks.add(target, tracks.removeAt(from))
        mutableState.value = state.value.copy(tracks = tracks)
    }

    fun persist() = store.save(state.value.tracks.map { it.config })

    fun removeTrack(id: Long) {
        val removed = track(id)?.config?.source ?: return
        resolutions.remove(id)?.cancel()
        pendingImports.remove(id)
        announceImports.remove(id)
        mutableState.value = state.value.copy(tracks = state.value.tracks.filterNot { it.id == id })
        observers.remove(id)?.cancel()
        networkPlayers.remove(id)?.release()
        releaseLocal(id)
        persist()
        if (removed is TrackSource.Document && state.value.tracks.none { it.config.source == removed }) {
            try {
                context.contentResolver.releasePersistableUriPermission(
                    removed.uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (_: SecurityException) {
                // Some providers grant only temporary access.
            }
        }
        abandonFocusIfIdle()
    }

    fun togglePlayback(id: Long) {
        if (track(id)?.wantsPlayback == true) pause(id) else play(id)
    }

    fun toggleAll() {
        if (state.value.wantsPlayback) pauseAll()
        else state.value.tracks.forEach { play(it.id) }
    }

    suspend fun saveSettings(id: Long, name: String, link: String?): Int? {
        val config = track(id)?.config ?: return null
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) return R.string.source_name_required
        val previousLink = (config.source as? TrackSource.Network)?.link
        if (previousLink == null || previousLink == link) {
            if (trimmedName != config.name) changeConfig(id) { it.copy(customName = trimmedName) }
            return null
        }
        val editedLink = link.orEmpty()
        val currentPlayer = networkPlayers[id]
        val currentStream = currentPlayer?.stream?.takeIf { currentPlayer.state.value.error == null }
        val result = sources.resolve(editedLink, reuse = currentStream)
        val stream = result.stream ?: return result.error ?: R.string.network_invalid_link
        if (currentPlayer != null && currentStream != null && networkPlayers[id] === currentPlayer &&
            stream.cacheKey == currentStream.cacheKey
        ) {
            currentPlayer.updateLink(stream)
            changeConfig(id) { it.copy(source = TrackSource.Network(editedLink, stream.cacheKey), customName = trimmedName) }
            if (!currentPlayer.state.value.preparing && !currentPlayer.state.value.buffering) {
                track(id)?.let(::downloadSource)?.let(library::recordImport)
            } else pendingImports.add(id)
            return null
        }

        // Keep the current channel live until the replacement has decoded an audio track.
        val candidate = newNetworkPlayer()
        var adopted = false
        try {
            candidate.load(stream)
            val ready = withTimeoutOrNull(30_000) {
                candidate.state.first { it.error != null || (it.hasStream && !it.preparing && !it.buffering) }
            } ?: return R.string.network_timeout
            ready.error?.let {
                sources.discardFailedStream(stream)
                return it
            }
            val latest = track(id) ?: return null
            val updated = latest.config.copy(
                source = TrackSource.Network(editedLink, stream.cacheKey), customName = trimmedName,
                defaultName = stream.source.title?.takeIf { it.isNotBlank() } ?: latest.config.defaultName,
            )
            resolutions.remove(id)?.cancel()
            update(id) { it.copy(config = updated, resolving = false, fallback = null, error = null) }
            pendingImports.add(id)
            attachNetwork(id, candidate)
            adopted = true
            persist()
            return null
        } finally {
            if (!adopted) candidate.release()
        }
    }

    fun seek(id: Long, positionMs: Long) {
        networkPlayers[id]?.seek(positionMs)
    }

    fun position(id: Long): Long = networkPlayers[id]?.positionMs ?: 0L

    fun bufferedPosition(id: Long): Long = networkPlayers[id]?.bufferedPositionMs ?: 0L

    fun pauseAll() {
        state.value.tracks.forEach { pause(it.id, reconcile = false) }
        abandonFocusIfIdle()
    }

    fun reportForegroundError() {
        pauseAll()
        mutableState.value = state.value.copy(message = R.string.network_foreground_error)
    }

    private fun play(id: Long) {
        val track = track(id) ?: return
        if (track.wantsPlayback || !track.canPlay || !requestFocus()) return
        update(id) { it.copy(wantsPlayback = true) }
        val source = track.config.source
        if (source is TrackSource.Network) {
            val player = networkPlayers[id]
            if (player != null) {
                player.play()
                publishNetwork(id, player.state.value)
            } else if (!track.resolving) {
                resolve(id, source.link, source.preferredKey)
            }
        } else {
            val player = localPlayers[id] ?: createLocal(track.config)
            player.play()
        }
    }

    private fun pause(id: Long, reconcile: Boolean = true) {
        update(id) { it.copy(wantsPlayback = false, isPlaying = false) }
        localPlayers[id]?.pause()
        networkPlayers[id]?.pause()
        if (reconcile) abandonFocusIfIdle()
    }

    private fun resolve(id: Long, link: String, preferredKey: String?) {
        update(id) { it.copy(resolving = true, error = null, fallback = null) }
        resolutions[id] = scope.launch {
            val result = sources.resolve(link, preferredKey)
            resolutions.remove(id)
            val stream = result.stream
            if (stream == null) {
                update(id) { it.copy(resolving = false, wantsPlayback = false, error = result.error,
                    fallback = result.fallback) }
                abandonFocusIfIdle()
                if (announceImports.remove(id)) AudioDownloadManager.get(context)
                    .feedback(result.error ?: R.string.network_invalid_link)
                return@launch
            }
            (stream.source.title?.takeIf { it.isNotBlank() } ?: cache.titleFor(stream.cacheKey))?.let { title ->
                changeConfig(id) { it.copy(defaultName = title) }
            }
            val player = newNetworkPlayer()
            player.load(stream)
            attachNetwork(id, player)
        }
    }

    private fun newNetworkPlayer() = NetworkAudioPlayer(context, attributes, ::pauseAll).apply {
        refreshSource = sources::refresh
    }

    private fun attachNetwork(id: Long, player: NetworkAudioPlayer) {
        val track = checkNotNull(track(id))
        observers.remove(id)?.cancel()
        networkPlayers.put(id, player)?.release()
        player.setVolume(track.config.gain)
        if (track.wantsPlayback) player.play()
        publishNetwork(id, player.state.value)
        observers[id] = scope.launch {
            player.state.collect { if (networkPlayers[id] === player) publishNetwork(id, it) }
        }
    }

    private fun publishNetwork(id: Long, audio: NetworkAudioState) {
        val current = track(id) ?: return
        val title = audio.metadata.title?.toString()?.takeIf { it.isNotBlank() }
        val config = if (title != null && current.config.defaultName == context.getString(R.string.network_audio)) {
            current.config.copy(defaultName = title)
        } else current.config
        update(id) {
            it.copy(
                config = config, network = audio, wantsPlayback = audio.wantsPlayback, isPlaying = audio.isPlaying,
                resolving = false, loading = audio.preparing || (audio.wantsPlayback && audio.buffering),
                error = audio.error,
            )
        }
        if (config != current.config) persist()
        if (audio.error == null && audio.hasStream && !audio.preparing && !audio.buffering && id in pendingImports) {
            val source = track(id)?.let(::downloadSource)
            if (source != null) {
                pendingImports.remove(id)
                library.recordImport(source)
                if (announceImports.remove(id)) AudioDownloadManager.get(context)
                    .feedback(R.string.download_added_to_mixer)
            }
        }
        if (audio.error != null && announceImports.remove(id)) {
            AudioDownloadManager.get(context).feedback(audio.error)
        }
        if (audio.error != null) networkPlayers[id]?.stream?.let(sources::discardFailedStream)
        abandonFocusIfIdle()
    }

    private fun createLocal(config: TrackConfig): ExoPlayer {
        val uri = when (val source = config.source) {
            is TrackSource.Sample -> "android.resource://${context.packageName}/${source.resourceId}".toUri()
            is TrackSource.Document -> source.uri
            is TrackSource.Network -> error("Network channels have their own player")
        }
        val id = config.id
        val player = ExoPlayer.Builder(context)
            .setAudioAttributes(attributes, false)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        localPlayers[id] = player
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (localPlayers[id] !== player) return
                if (player.playbackState == Player.STATE_READY && !player.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)) {
                    failLocal(id, R.string.track_undecodable)
                    return
                }
                update(id) { it.copy(wantsPlayback = player.playWhenReady && player.playbackState != Player.STATE_ENDED,
                    isPlaying = player.isPlaying, loading = player.playbackState == Player.STATE_BUFFERING) }
                abandonFocusIfIdle()
            }

            override fun onPlayerError(error: PlaybackException) {
                if (localPlayers[id] !== player) return
                val message = when (error.errorCode) {
                    PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
                    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                    PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> R.string.track_unreadable
                    else -> R.string.track_undecodable
                }
                failLocal(id, message)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY) pauseAll()
            }
        })
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        player.repeatMode = Player.REPEAT_MODE_ONE
        player.volume = config.gain
        player.setMediaItem(MediaItem.fromUri(uri))
        player.playWhenReady = true
        player.prepare()
        return player
    }

    private fun failLocal(id: Long, @StringRes error: Int) {
        update(id) { it.copy(error = error, wantsPlayback = false, isPlaying = false, loading = false) }
        releaseLocal(id)
        abandonFocusIfIdle()
    }

    private fun releaseLocal(id: Long) {
        val player = localPlayers.remove(id) ?: return
        player.pause()
        // The error listener may still be dispatching.
        mainHandler.post { player.release() }
    }

    private fun requestFocus(): Boolean {
        if (focusRequest != null) return true
        lateinit var request: AudioFocusRequest
        request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                .build())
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

    private fun abandonFocusIfIdle() {
        if (state.value.wantsPlayback) return
        focusRequest?.let(audioManager::abandonAudioFocusRequest)
        focusRequest = null
    }

    fun release() {
        pauseAll()
        scope.cancel()
        networkPlayers.values.forEach { it.release() }
        networkPlayers.clear()
        localPlayers.keys.toList().forEach(::releaseLocal)
    }

    private fun track(id: Long) = state.value.tracks.firstOrNull { it.id == id }

    private inline fun changeConfig(id: Long, change: (TrackConfig) -> TrackConfig) {
        update(id) { it.copy(config = change(it.config)) }
        persist()
    }

    private inline fun update(id: Long, change: (TrackState) -> TrackState) {
        val current = state.value
        mutableState.value = current.copy(tracks = current.tracks.map { if (it.id == id) change(it) else it })
    }
}
