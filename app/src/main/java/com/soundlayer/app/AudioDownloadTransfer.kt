package com.soundlayer.app

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.StatFs
import android.os.SystemClock
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
import com.soundlayer.resolver.ResolvedMediaSource
import com.soundlayer.resolver.UrlNormalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.coroutines.CoroutineContext

@androidx.annotation.OptIn(UnstableApi::class)
internal class AudioDownloadTransfer(private val context: Context, private val library: AudioLibrary) {
    private val cache = AudioCacheManager.get(context)
    private val resolver = NetworkSourceController.create(context)
    private val adaptive = AdaptiveAudioDownload(cache, library)

    fun materialize(audio: DownloadedAudio, destination: File): File {
        val uri = (UrlNormalizer.parse(audio.source.link)?.normalizedUrl ?: audio.source.link).toUri()
        val stream = NetworkStream(uri, ResolvedMediaSource(uri), audio.source.key, localFile = true,
            adaptiveFile = library.file(audio.source.key), streamKeys = audio.streamKeys)
        assembleAdaptive(stream, destination)
        inspectAudio(destination)
        return destination
    }

    suspend fun run(task: AudioDownload): Boolean = withContext(Dispatchers.IO) {
        val source = task.source
        val cached = resolver.resolve(source.link, source.key, forDownload = true, fresh = task.bypassCache).stream
            ?: throw DownloadTransferException(if (cache.hasNetwork) DownloadProblem.Transfer else DownloadProblem.Connection)
        try {
            transfer(task, cached, coroutineContext)
        } catch (error: IOException) {
            if (error is DownloadTransferException || error is CachedRepresentationChanged) throw error
            val status = generateSequence(error as Throwable) { it.cause }
                .filterIsInstance<InvalidResponseCodeException>().firstOrNull()?.responseCode
            val canRefresh = status in setOf(401, 403, 404, 410, 416) || cached.cachedOnly
            if (!canRefresh || !cache.hasNetwork) throw error
            val fresh = resolver.resolve(source.link, source.key, forDownload = true, fresh = true).stream ?: throw error
            val latest = library.state.value.task(source) ?: task
            transfer(latest, fresh, coroutineContext)
        }
    }

    private suspend fun transfer(task: AudioDownload, stream: NetworkStream, coroutine: CoroutineContext): Boolean {
        val key = task.source.key
        if (stream.cacheKey != key) throw DownloadTransferException(DownloadProblem.Changed)
        if (!library.directory.isDirectory && !library.directory.mkdirs()) throw DownloadTransferException(DownloadProblem.Storage)
        val type = Util.inferContentType(stream.source.uri)
        if (!stream.cachedOnly && type != C.CONTENT_TYPE_OTHER) return adaptive.run(task, stream, type, ::verifyOffline)
        return cache.protectDownload(key) {
            val staging = library.partial(key)
            try {
                copy(task, stream, staging, coroutine, useCache = !task.bypassCache)
            } catch (error: IOException) {
                if (error !is CachedRepresentationChanged && error !is RestartTransfer) throw error
                if (stream.cachedOnly) throw RestartTransfer()
                if (staging.exists() && !staging.delete()) throw DownloadTransferException(DownloadProblem.Storage)
                library.updateTask(key) {
                    it?.copy(bytes = 0, total = null, validator = null, bypassCache = true)
                }
                copy(task.copy(bytes = 0, total = null, validator = null), stream, staging, coroutine, useCache = false)
            }
            coroutine.ensureActive()
            val metadata = inspectAudio(staging)
            val source = task.source.copy(
                artist = task.source.artist ?: metadata.artist,
                durationMs = metadata.duration.takeIf { it > 0 } ?: task.source.durationMs,
            )
            library.publish(task, source, staging, downloadFormat(staging), coroutine)
        }
    }

    private suspend fun verifyOffline(stream: NetworkStream): Boolean = withContext(Dispatchers.Main) {
        val probe = NetworkAudioPlayer(context, AudioAttributes.DEFAULT) {}
        try {
            probe.load(stream)
            val ready = withTimeoutOrNull(20_000) {
                probe.state.first { it.error != null || (it.hasStream && !it.preparing && !it.buffering) }
            }
            ready != null && ready.error == null
        } finally {
            probe.release()
        }
    }

    private fun copy(
        task: AudioDownload,
        stream: NetworkStream,
        staging: File,
        coroutine: CoroutineContext,
        useCache: Boolean,
    ) {
        val key = task.source.key
        val cachedLength = if (useCache) cache.contentLength(key) else null
        var total = task.total ?: cachedLength
        var bytes = staging.length()
        val cachedTag = if (useCache) cache.etagFor(key) else null
        var validator = task.validator ?: cachedTag
        val providerVersioned = stream.source.cacheIdentity != null
        if (bytes > 0 && (bytes > (total ?: Long.MAX_VALUE) ||
                (validator == null && !providerVersioned && !stream.cachedOnly && bytes != cachedLength))) {
            bytes = 0
            total = cachedLength
            validator = cachedTag
        }
        val http = stream.httpFactory()
        if (BuildConfig.DEBUG) http.setTransferListener(RequestLog(key.take(12)))
        val observed = DataSource.Factory {
            val source = http.createDataSource()
            object : DataSource by source {
                override fun open(dataSpec: DataSpec): Long {
                    val opened = source.open(dataSpec)
                    fun header(name: String) = source.responseHeaders.entries
                        .firstOrNull { it.key.equals(name, true) }?.value?.firstOrNull()
                    val tag = strongEtag(header("ETag"))
                    if (validator != null && tag != validator) throw RestartTransfer()
                    if (tag != null) validator = tag
                    val range = header("Content-Range")
                    if (source.responseCode == 206 &&
                        range?.substringAfter("bytes ", "")?.substringBefore('-')?.toLongOrNull() != dataSpec.position) {
                        throw RestartTransfer()
                    }
                    val remoteSize = range?.substringAfterLast('/')?.toLongOrNull()
                        ?: if (source.responseCode == 200 &&
                            header("Content-Encoding").let { it == null || it.equals("identity", true) }) {
                            header("Content-Length")?.toLongOrNull()
                        } else null
                    if (remoteSize != null) {
                        if (total != null && total != remoteSize) throw RestartTransfer()
                        total = remoteSize
                    }
                    return opened
                }
            }
        }
        val upstream = observed.takeUnless { stream.cachedOnly }
        val data = if (useCache) cache.downloadSource(key, upstream) else checkNotNull(upstream).createDataSource()

        fun progress(speed: Long) {
            library.updateTask(key) { current ->
                if (current?.phase == DownloadPhase.Running) {
                    current.copy(bytes = bytes, total = total, speed = speed, validator = validator, bypassCache = !useCache)
                } else current
            }
        }

        RandomAccessFile(staging, "rw").use { output ->
            output.setLength(bytes)
            output.seek(bytes)
            if (total != null && bytes == total && bytes > 0) {
                output.fd.sync()
                return
            }
            val buffer = ByteArray(64 * 1024)
            var lastTime = SystemClock.elapsedRealtime()
            var lastBytes = bytes
            try {
                val opened = data.open(DataSpec.Builder().setUri(stream.source.uri).setPosition(bytes).build())
                if (total == null && opened > 0) total = bytes + opened
                progress(0)
                while (true) {
                    coroutine.ensureActive()
                    val read = data.read(buffer, 0, buffer.size)
                    if (read == C.RESULT_END_OF_INPUT) break
                    if (StatFs(library.directory.path).availableBytes < DOWNLOAD_SPACE_RESERVE + read) {
                        throw DownloadTransferException(DownloadProblem.Storage)
                    }
                    output.write(buffer, 0, read)
                    bytes += read
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastTime >= 750) {
                        progress((bytes - lastBytes) * 1000 / (now - lastTime))
                        lastTime = now
                        lastBytes = bytes
                    }
                }
                if (bytes == 0L || (total != null && bytes != total)) throw IOException("Incomplete audio")
                output.fd.sync()
            } finally {
                try {
                    data.close()
                } finally {
                    progress(0)
                }
            }
        }
    }

    private fun inspectAudio(staging: File): AudioMetadata {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(staging.absolutePath)
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                if (format.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") != true) continue
                extractor.selectTrack(index)
                if (extractor.sampleTime < 0) break
                val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    format.getLong(MediaFormat.KEY_DURATION) / 1000
                } else 0
                val artist = format.getString("artist")
                return AudioMetadata(duration, artist)
            }
            throw DownloadTransferException(DownloadProblem.InvalidAudio)
        } catch (_: IOException) {
            throw DownloadTransferException(DownloadProblem.InvalidAudio)
        } catch (_: RuntimeException) {
            throw DownloadTransferException(DownloadProblem.InvalidAudio)
        } finally {
            extractor.release()
        }
    }

    fun problem(error: Exception): DownloadProblem = when {
        error is DownloadTransferException -> error.problem
        error is SecurityException -> DownloadProblem.Permission
        storageError(error) == R.string.download_space -> DownloadProblem.Space
        error is RestartTransfer || error is CachedRepresentationChanged -> DownloadProblem.Changed
        !cache.hasNetwork -> DownloadProblem.Connection
        library.directory.exists() && StatFs(library.directory.path).availableBytes < DOWNLOAD_SPACE_RESERVE ->
            DownloadProblem.Storage
        else -> DownloadProblem.Transfer
    }

    private data class AudioMetadata(val duration: Long, val artist: String?)
    private class RestartTransfer : IOException()

}

internal const val DOWNLOAD_SPACE_RESERVE = 16L * 1024 * 1024
internal class DownloadTransferException(val problem: DownloadProblem) : IOException()
