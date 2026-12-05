package com.soundlayer.app

import android.os.StatFs
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.dash.offline.DashDownloader
import androidx.media3.exoplayer.hls.offline.HlsDownloader
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.media3.exoplayer.offline.Downloader
import androidx.media3.exoplayer.upstream.ParsingLoadable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlin.coroutines.coroutineContext
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

@androidx.annotation.OptIn(UnstableApi::class)
internal class AdaptiveAudioDownload(private val cache: AudioCacheManager, private val library: AudioLibrary) {
    suspend fun run(task: AudioDownload, stream: NetworkStream, type: Int,
        verify: suspend (NetworkStream) -> Boolean): Boolean {
        val key = task.source.key
        val staging = library.partial(key)
        val (selection, bytes) = coroutineScope {
            val active = AtomicReference<Downloader>()
            val transfer = async {
                runInterruptible {
                    if (staging.isFile && !staging.delete()) throw DownloadTransferException(DownloadProblem.Storage)
                    cache.protectDownload(key) {
                        download(task, stream, type, staging) { downloader ->
                            active.set(downloader)
                            coroutineContext.ensureActive()
                        }
                    }
                }
            }
            try {
                transfer.await()
            } finally {
                if (!transfer.isCompleted || transfer.isCancelled) active.get()?.cancel()
            }
        }
        val offline = stream.copy(localFile = true, adaptiveFile = staging, streamKeys = selection.keys)
        if (!verify(offline)) {
            staging.deleteRecursively()
            throw DownloadTransferException(DownloadProblem.InvalidAudio)
        }
        val duration = selection.duration.takeIf { it > 0 } ?: task.source.durationMs
        val source = task.source.copy(durationMs = duration)
        val assembled = staging.resolveSibling("$key.assembled")
        try {
            val format = try {
                assembleAdaptive(offline, assembled)
                downloadFormat(assembled)
            } catch (_: IOException) {
                null
            }
            if (format != null && verify(offline.copy(
                    source = offline.source.copy(uri = android.net.Uri.fromFile(assembled)),
                    adaptiveFile = null, streamKeys = emptyList(),
                ))) {
                val published = library.publish(task, source, assembled, format, coroutineContext)
                if (published) staging.deleteRecursively()
                return published
            }
            // Preserve offline playback for segmented streams without a compatible standalone container.
            coroutineContext.ensureActive()
            return library.completeLegacy(key, source, bytes, selection.keys)
        } finally {
            assembled.delete()
        }
    }

    private fun download(
        task: AudioDownload,
        stream: NetworkStream,
        type: Int,
        staging: File,
        register: (Downloader) -> Unit,
    ): Pair<Selection, Long> {
        val key = task.source.key
        val disk = openAdaptiveCache(staging)
        val selection: Selection
        val bytes: Long
        try {
            disk.checkInitialization()
            val http = stream.httpFactory()
            val sharedMedia = DataSource.Factory { cache.downloadSource(key, http, segmented = true) }
            val sharedManifest = DataSource.Factory { cache.manifestSource(key, http, preferCache = true) }
            val data = CacheDataSource.Factory().setCache(disk).setUpstreamDataSourceFactory {
                object : DataSource {
                    private var active: DataSource? = null
                    private val listeners = mutableListOf<TransferListener>()

                    override fun open(dataSpec: DataSpec): Long {
                        if (dataSpec.uri.scheme != "https") throw DownloadTransferException(DownloadProblem.Segmented)
                        if (StatFs(staging.path).availableBytes < DOWNLOAD_SPACE_RESERVE) {
                            throw DownloadTransferException(DownloadProblem.Storage)
                        }
                        val factory = if (dataSpec.isFlagSet(DataSpec.FLAG_ALLOW_GZIP)) sharedManifest else sharedMedia
                        val source = factory.createDataSource()
                        active = source
                        listeners.forEach(source::addTransferListener)
                        return source.open(dataSpec)
                    }

                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        if (StatFs(staging.path).availableBytes < DOWNLOAD_SPACE_RESERVE) {
                            throw DownloadTransferException(DownloadProblem.Storage)
                        }
                        return checkNotNull(active).read(buffer, offset, length)
                    }

                    override fun addTransferListener(listener: TransferListener) { listeners += listener }
                    override fun getUri() = active?.uri
                    override fun getResponseHeaders() = active?.responseHeaders.orEmpty()
                    override fun close() { active?.close(); active = null }
                }
            }
            val uri = stream.source.uri
            val manifest = DataSpec.Builder().setUri(uri).setFlags(DataSpec.FLAG_ALLOW_GZIP).build()
            val item = MediaItem.Builder().setUri(uri)
            val downloader: Downloader
            if (type == C.CONTENT_TYPE_HLS) {
                val parser = HlsPlaylistParser()
                val playlist = ParsingLoadable.load(data.createDataSource(), parser, manifest, C.DATA_TYPE_MANIFEST)
                val keys: List<StreamKey>
                val media: HlsMediaPlaylist
                when (playlist) {
                    is HlsMediaPlaylist -> {
                        keys = emptyList()
                        media = playlist
                    }
                    is HlsMultivariantPlaylist -> {
                        requireSupported(playlist.sessionKeyDrmInitData.isEmpty())
                        val audio = playlist.audios.indexOfFirst { it.url != null }
                        val variant = playlist.variants.indexOfFirst {
                            !Util.getCodecsOfType(it.format.codecs, C.TRACK_TYPE_AUDIO).isNullOrEmpty() &&
                                Util.getCodecsOfType(it.format.codecs, C.TRACK_TYPE_VIDEO).isNullOrEmpty()
                        }
                        val child = if (audio >= 0) {
                            keys = listOf(StreamKey(HlsMultivariantPlaylist.GROUP_INDEX_AUDIO, audio))
                            checkNotNull(playlist.audios[audio].url)
                        } else {
                            requireSupported(variant >= 0)
                            keys = listOf(StreamKey(HlsMultivariantPlaylist.GROUP_INDEX_VARIANT, variant))
                            playlist.variants[variant].url
                        }
                        media = ParsingLoadable.load(data.createDataSource(), HlsPlaylistParser(playlist, null),
                            manifest.buildUpon().setUri(child).build(), C.DATA_TYPE_MANIFEST) as? HlsMediaPlaylist
                            ?: throw DownloadTransferException(DownloadProblem.Segmented)
                    }
                    else -> throw DownloadTransferException(DownloadProblem.Segmented)
                }
                requireSupported(media.hasEndTag && media.segments.isNotEmpty() && media.protectionSchemes == null &&
                    media.segments.all { it.fullSegmentEncryptionKeyUri == null && it.drmInitData == null &&
                        !it.hasGapTag && it.initializationSegment?.fullSegmentEncryptionKeyUri == null })
                selection = Selection(keys, media.durationUs / 1000)
                downloader = HlsDownloader(item.setStreamKeys(keys).build(), data)
            } else {
                requireSupported(type == C.CONTENT_TYPE_DASH)
                val parsed = ParsingLoadable.load(data.createDataSource(), DashManifestParser(), manifest,
                    C.DATA_TYPE_MANIFEST)
                requireSupported(!parsed.dynamic && parsed.periodCount > 0)
                val keys = (0 until parsed.periodCount).map { index ->
                    val period = parsed.getPeriod(index)
                    val group = period.adaptationSets.indexOfFirst { set ->
                        set.type == C.TRACK_TYPE_AUDIO && set.representations.any { representation ->
                            val format = representation.format
                            format.drmInitData == null && MimeTypes.isAudio(format.sampleMimeType)
                        }
                    }
                    requireSupported(group >= 0)
                    val track = period.adaptationSets[group].representations.indexOfFirst {
                        it.format.drmInitData == null && MimeTypes.isAudio(it.format.sampleMimeType)
                    }
                    StreamKey(index, group, track)
                }
                selection = Selection(keys, parsed.durationMs)
                downloader = DashDownloader(item.setStreamKeys(keys).build(), data)
            }
            register(downloader)
            var previousTime = SystemClock.elapsedRealtime()
            var previousBytes = task.bytes
            downloader.download { total, downloaded, _ ->
                val now = SystemClock.elapsedRealtime()
                if (now - previousTime >= 750) {
                    library.updateTask(key) {
                        if (it?.phase == DownloadPhase.Running) it.copy(
                            bytes = downloaded,
                            total = total.takeIf { size -> size > 0 },
                            speed = (downloaded - previousBytes).coerceAtLeast(0) * 1000 / (now - previousTime),
                        ) else it
                    }
                    previousTime = now
                    previousBytes = downloaded
                }
            }
            bytes = disk.cacheSpace
            if (bytes <= 0) throw IOException("No media was downloaded")
        } finally {
            disk.release()
        }
        return selection to bytes
    }

    private fun requireSupported(condition: Boolean) {
        if (!condition) throw DownloadTransferException(DownloadProblem.Segmented)
    }

    private data class Selection(val keys: List<StreamKey>, val duration: Long)
}

// The disk index travels with the downloaded directory when it is committed.
@androidx.annotation.OptIn(UnstableApi::class)
@Suppress("DEPRECATION")
private fun openAdaptiveCache(directory: File): SimpleCache = SimpleCache(directory, NoOpCacheEvictor())

@androidx.annotation.OptIn(UnstableApi::class)
internal object AdaptiveAudioPlayback {
    private data class Disk(val cache: SimpleCache, var readers: Int)
    private val disks = mutableMapOf<File, Disk>()

    @Synchronized
    private fun open(directory: File): SimpleCache = disks.getOrPut(directory) {
        Disk(openAdaptiveCache(directory), 0)
    }.apply { readers++ }.cache

    @Synchronized
    private fun close(directory: File) {
        val disk = disks.getValue(directory)
        disk.readers--
        if (disk.readers == 0) {
            disks.remove(directory)
            disk.cache.release()
        }
    }

    fun factory(directory: File): DataSource.Factory = DataSource.Factory {
        object : DataSource {
            private var active: DataSource? = null
            private val listeners = mutableListOf<TransferListener>()
            override fun open(dataSpec: DataSpec): Long {
                val cache = AdaptiveAudioPlayback.open(directory)
                val source = CacheDataSource.Factory().setCache(cache).createDataSource()
                active = source
                listeners.forEach(source::addTransferListener)
                return source.open(dataSpec)
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int) =
                checkNotNull(active).read(buffer, offset, length)
            override fun getUri() = active?.uri
            override fun getResponseHeaders() = active?.responseHeaders.orEmpty()
            override fun addTransferListener(listener: TransferListener) { listeners += listener }
            override fun close() {
                val source = active ?: return
                active = null
                try { source.close() } finally { AdaptiveAudioPlayback.close(directory) }
            }
        }
    }
}
