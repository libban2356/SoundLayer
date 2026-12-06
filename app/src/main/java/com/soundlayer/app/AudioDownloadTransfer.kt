package com.soundlayer.app

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource.HttpDataSourceException
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
import com.soundlayer.resolver.ResolvedMediaSource
import com.soundlayer.resolver.UrlNormalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import java.security.cert.CertPathValidatorException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import javax.net.ssl.SSLPeerUnverifiedException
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
        val started = SystemClock.elapsedRealtime()
        val metrics = Metrics(source.key.take(12), started)
        var stream: NetworkStream? = null
        var refresh = false
        var refreshed = false
        var retries = 0
        var finished = false
        try {
            while (true) {
                coroutineContext.ensureActive()
                val current = library.state.value.tasks.firstOrNull { it.source.key == source.key } ?: return@withContext false
                if (current.phase != DownloadPhase.Running) return@withContext false
                try {
                    val resolved = stream ?: resolve(current, refresh, metrics).also { stream = it }
                    val expired = resolved.source.uri.getQueryParameter("expire")?.toLongOrNull()
                        ?: resolved.source.uri.getQueryParameter("deadline")?.toLongOrNull()
                    if (!refreshed && resolved.canRefresh && !resolved.cachedOnly &&
                        expired != null && expired in 1..(System.currentTimeMillis() / 1000)) {
                        refreshed = true
                        refresh = true
                        resolver.discardFailedStream(resolved)
                        stream = null
                        continue
                    }
                    return@withContext transfer(current, resolved, coroutineContext, metrics).also { finished = it }
                } catch (error: IOException) {
                    val response = error.httpResponse()
                    val status = response?.responseCode
                    val failedStream = stream
                    val cacheFailure = failedStream?.cachedOnly == true &&
                        (error !is DownloadTransferException || error.problem == DownloadProblem.InvalidAudio)
                    if (!refreshed && failedStream != null && failedStream.canRefresh &&
                        (status in expiredStatuses || cacheFailure)) {
                        refreshed = true
                        refresh = true
                        resolver.discardFailedStream(failedStream)
                        stream = null
                        if (failedStream.cachedOnly) {
                            val part = library.partial(source.key)
                            if (part.exists() && !part.delete()) throw DownloadTransferException(DownloadProblem.Storage)
                            library.updateTask(source.key) {
                                if (it?.phase == DownloadPhase.Running) {
                                    it.copy(bytes = 0, total = null, validator = null, bypassCache = true)
                                } else it
                            }
                        }
                        metrics.log("refresh status=$status")
                        continue
                    }
                    val retryAfter = response.retryAfterMillis()
                    if (BuildConfig.DEBUG) {
                        val reason = error.causes().filterIsInstance<HttpDataSourceException>().firstOrNull()?.reason
                        metrics.log("attempt-error type=${error.javaClass.simpleName} " +
                            "cause=${error.causes().last().javaClass.simpleName} reason=$reason status=$status bytes=" +
                            library.partial(source.key).takeIf { it.isFile }?.length())
                    }
                    if (!error.isTransient() || retries == 4 || retryAfter > 30_000) throw error
                    val wait = maxOf(1_000L shl retries, retryAfter)
                    retries++
                    library.updateTask(source.key) { if (it?.phase == DownloadPhase.Running) it.copy(speed = 0) else it }
                    metrics.log("retry=$retries delayMs=$wait")
                    delay(wait)
                    if (!cache.hasNetwork) {
                        withTimeoutOrNull(30_000) { while (!cache.hasNetwork) delay(1_000) }
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            false
        } finally {
            metrics.complete(finished, retries)
        }
    }

    private suspend fun resolve(task: AudioDownload, fresh: Boolean, metrics: Metrics): NetworkStream {
        val start = SystemClock.elapsedRealtime()
        val result = resolver.resolve(task.source.link, task.source.key, forDownload = true, fresh = fresh)
        metrics.log("resolveMs=${SystemClock.elapsedRealtime() - start} available=${result.stream != null} fresh=$fresh")
        return result.stream ?: throw DownloadTransferException(when (result.error) {
            R.string.network_resolver_timeout -> DownloadProblem.Timeout
            R.string.network_rate_limited -> DownloadProblem.RateLimited
            R.string.network_no_audio_file -> DownloadProblem.InvalidAudio
            R.string.network_resolver_connection -> DownloadProblem.Connection
            else -> if (cache.hasNetwork) DownloadProblem.Unavailable else DownloadProblem.Connection
        })
    }

    private suspend fun transfer(task: AudioDownload, stream: NetworkStream, coroutine: CoroutineContext,
        metrics: Metrics): Boolean {
        val key = task.source.key
        if (stream.cacheKey != key) throw DownloadTransferException(DownloadProblem.Changed)
        if (!library.directory.isDirectory && !library.directory.mkdirs()) throw DownloadTransferException(DownloadProblem.Storage)
        val type = Util.inferContentType(stream.source.uri)
        if (!stream.cachedOnly && type != C.CONTENT_TYPE_OTHER) return adaptive.run(task, stream, type, ::verifyOffline)
        return cache.protectDownload(key) {
            val staging = library.partial(key)
            try {
                copy(task, stream, staging, coroutine, useCache = !task.bypassCache || stream.cachedOnly,
                    chunkBytes = stream.source.downloadChunkBytes, metrics)
            } catch (error: IOException) {
                if (error !is CachedRepresentationChanged && error !is RestartTransfer) throw error
                if (stream.cachedOnly) throw error
                library.updateTask(key) {
                    if (it?.phase == DownloadPhase.Running) {
                        it.copy(bytes = 0, total = null, validator = null, bypassCache = true)
                    } else it
                }
                coroutine.ensureActive()
                if (staging.exists() && !staging.delete()) throw DownloadTransferException(DownloadProblem.Storage)
                metrics.log("restart")
                copy(task.copy(bytes = 0, total = null, validator = null), stream, staging, coroutine, useCache = false,
                    chunkBytes = stream.source.downloadChunkBytes.takeUnless { error is RangeIgnored }, metrics)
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
        chunkBytes: Long?,
        metrics: Metrics,
    ) {
        val key = task.source.key
        val cachedTag = if (useCache) strongEtag(cache.etagFor(key)) else null
        val providerVersioned = stream.source.cacheIdentity != null
        val completeCache = useCache && cache.hasCompleteAudio(key)
        val readCache = useCache && (completeCache || cachedTag != null || providerVersioned)
        if (stream.cachedOnly && !completeCache) throw RestartTransfer()
        val cachedLength = if (readCache) cache.contentLength(key) else null
        val expectedLength = stream.source.downloadContentLength
        var total = task.total ?: expectedLength ?: cachedLength
        var bytes = staging.length()
        val stagedTag = strongEtag(task.validator)
        var validator = stagedTag ?: cachedTag
        if (expectedLength != null && total != expectedLength ||
            readCache && (cachedLength != null && total != cachedLength ||
                cachedTag != null && validator != cachedTag)) throw RestartTransfer()
        val resumable = if (stream.cachedOnly) stagedTag != null && stagedTag == cachedTag
            else stagedTag != null || providerVersioned && task.total != null
        if (bytes > 0 && (!resumable || bytes > (total ?: Long.MAX_VALUE))) {
            bytes = 0
            total = expectedLength ?: cachedLength
            validator = cachedTag
        }
        val http = stream.httpFactory()
        val observed = DataSource.Factory {
            val source = http.createDataSource()
            object : DataSource by source {
                override fun open(dataSpec: DataSpec): Long {
                    val position = dataSpec.position
                    val length = dataSpec.length.takeIf { it > 0 }
                    val ranged = position > 0 || length != null
                    val headers = dataSpec.httpRequestHeaders.toMutableMap()
                    if (ranged) {
                        val end = length?.let { (position + it - 1).toString() }.orEmpty()
                        headers["Range"] = "bytes=$position-$end"
                        if (position > 0) validator?.let { headers["If-Range"] = it }
                    }
                    // Media3 would otherwise skip the prefix of a 200 response before open() returns.
                    val request = dataSpec.buildUpon().setPosition(0).setLength(C.LENGTH_UNSET.toLong())
                        .setHttpRequestHeaders(headers).build()
                    val requestStarted = SystemClock.elapsedRealtime()
                    metrics.log("request position=$position length=$length")
                    val opened = source.open(request)
                    val status = source.responseCode
                    metrics.log("response status=$status waitMs=${SystemClock.elapsedRealtime() - requestStarted}")
                    fun header(name: String) = source.responseHeaders.entries
                        .firstOrNull { it.key.equals(name, true) }?.value?.firstOrNull()
                    if (status == 200 && ranged) throw RangeIgnored()
                    if (status != 200 && status != 206 ||
                        header("Content-Encoding")?.equals("identity", ignoreCase = true) == false) {
                        throw RestartTransfer()
                    }
                    val tag = strongEtag(header("ETag"))
                    if (validator != null && tag != validator) throw RestartTransfer()
                    val headerLength = header("Content-Length")?.toLongOrNull()?.takeIf { it >= 0 }
                    val range = if (status == 206) {
                        DownloadRange.parse(header("Content-Range"), position, length, headerLength) ?: throw RestartTransfer()
                    } else null
                    val remoteSize = range?.total ?: headerLength
                    if (remoteSize != null) {
                        if (total != null && total != remoteSize) throw RestartTransfer()
                        total = remoteSize
                    }
                    if (tag != null) validator = tag
                    return range?.length ?: opened
                }
            }
        }
        val upstream = observed.takeUnless { stream.cachedOnly }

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
            val buffer = ByteArray(64 * 1024)
            val disk = StatFs(library.directory.path)
            var nextSpaceCheck = bytes
            var lastTime = SystemClock.elapsedRealtime()
            var lastBytes = bytes
            try {
                while (total == null || bytes < checkNotNull(total)) {
                    coroutine.ensureActive()
                    val data = if (readCache) cache.downloadSource(key, upstream) else checkNotNull(upstream).createDataSource()
                    val length = chunkBytes?.takeUnless { stream.cachedOnly }?.let { chunk ->
                        total?.let { minOf(chunk, it - bytes) } ?: chunk
                    }
                    val position = bytes
                    try {
                        val spec = DataSpec.Builder().setUri(stream.source.uri).setPosition(position)
                            .setLength(length ?: C.LENGTH_UNSET.toLong()).build()
                        val opened = data.open(spec)
                        if (total == null && length == null && opened > 0) total = position + opened
                        val end = if (length == null) total else minOf(position + length, total ?: Long.MAX_VALUE)
                        progress(0)
                        while (end == null || bytes < end) {
                            coroutine.ensureActive()
                            if (bytes >= nextSpaceCheck) {
                                disk.restat(library.directory.path)
                                val budget = disk.availableBytes - DOWNLOAD_SPACE_RESERVE
                                if (budget <= 0) throw DownloadTransferException(DownloadProblem.Space)
                                nextSpaceCheck = bytes + minOf(budget, 1024 * 1024L)
                            }
                            val capacity = minOf(buffer.size.toLong(), (end ?: Long.MAX_VALUE) - bytes,
                                nextSpaceCheck - bytes).toInt()
                            val read = data.read(buffer, 0, capacity)
                            if (read == C.RESULT_END_OF_INPUT) break
                            output.write(buffer, 0, read)
                            bytes += read
                            metrics.received(read)
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastTime >= 750) {
                                progress((bytes - lastBytes) * 1000 / (now - lastTime))
                                lastTime = now
                                lastBytes = bytes
                            }
                        }
                        if (bytes == position || end != null && bytes != end) throw IncompleteTransfer()
                        if (length == null && end != null && data.read(buffer, 0, 1) != C.RESULT_END_OF_INPUT) {
                            throw RestartTransfer()
                        }
                    } finally {
                        data.close()
                    }
                    if (length == null) break
                }
                if (bytes == 0L || (total != null && bytes != total)) throw IncompleteTransfer()
                output.fd.sync()
            } finally {
                progress(0)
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
        error.httpResponse()?.responseCode == 429 -> DownloadProblem.RateLimited
        error.httpResponse()?.responseCode in setOf(404, 410) -> DownloadProblem.Unavailable
        error.httpResponse()?.responseCode in setOf(401, 403) -> DownloadProblem.Expired
        error.httpResponse()?.responseCode == 416 -> DownloadProblem.Changed
        error.httpResponse()?.responseCode in transientStatuses -> DownloadProblem.Server
        error.causes().any { it is SocketTimeoutException ||
            it is HttpDataSourceException && it.reason == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT } ->
            DownloadProblem.Timeout
        !cache.hasNetwork -> DownloadProblem.Connection
        error.isTransient() -> DownloadProblem.Connection
        library.directory.exists() && StatFs(library.directory.path).availableBytes < DOWNLOAD_SPACE_RESERVE ->
            DownloadProblem.Storage
        else -> DownloadProblem.Transfer
    }

    private data class AudioMetadata(val duration: Long, val artist: String?)
    private open class RestartTransfer : IOException()
    private class RangeIgnored : RestartTransfer()
    private class IncompleteTransfer : IOException("Incomplete audio")

    private fun Throwable.isTransient(): Boolean {
        if (this is DownloadTransferException) return problem == DownloadProblem.Connection || problem == DownloadProblem.Timeout
        val status = httpResponse()?.responseCode
        if (status != null) return status in transientStatuses
        if (causes().any { it is CertificateException || it is CertPathValidatorException || it is SSLPeerUnverifiedException }) {
            return false
        }
        return causes().any {
            it is IncompleteTransfer || it is HttpDataSourceException && it.reason !in nonRetryableHttpErrors
        }
    }

    private fun Throwable.causes() = generateSequence(this) { it.cause }

    private fun Throwable.httpResponse() = causes().filterIsInstance<InvalidResponseCodeException>().firstOrNull()

    private fun InvalidResponseCodeException?.retryAfterMillis(): Long {
        val value = this?.headerFields?.entries?.firstOrNull { it.key.equals("Retry-After", true) }
            ?.value?.firstOrNull()?.trim() ?: return 0
        value.toLongOrNull()?.let { return it.coerceIn(0, Long.MAX_VALUE / 1000) * 1000 }
        return try {
            (ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() -
                System.currentTimeMillis()).coerceAtLeast(0)
        } catch (_: DateTimeParseException) {
            0
        }
    }

    private class Metrics(private val key: String, private val started: Long) {
        private var firstByte = 0L
        private var lastByte = 0L
        private var windowStarted = 0L
        private var windowBytes = 0L
        private var bytes = 0L
        private var peak = 0L

        fun log(message: String) {
            if (BuildConfig.DEBUG) Log.d("SoundLayerDownload", "$key $message")
        }

        fun received(count: Int) {
            if (!BuildConfig.DEBUG) return
            lastByte = SystemClock.elapsedRealtime()
            if (firstByte == 0L) {
                firstByte = lastByte
                windowStarted = lastByte
                log("firstByteMs=${firstByte - started}")
            }
            bytes += count
            windowBytes += count
            if (lastByte - windowStarted >= 250) {
                peak = maxOf(peak, windowBytes * 1000 / (lastByte - windowStarted))
                windowStarted = lastByte
                windowBytes = 0
            }
        }

        fun complete(finished: Boolean, retries: Int) {
            val elapsed = lastByte - firstByte
            val average = if (elapsed > 0) bytes * 1000 / elapsed else 0
            log("finished=$finished bytes=$bytes transferMs=$elapsed avgBps=$average peakBps=$peak " +
                "workMs=${SystemClock.elapsedRealtime() - started} retries=$retries")
        }
    }

    private companion object {
        val expiredStatuses = setOf(401, 403, 404, 410, 416)
        val transientStatuses = setOf(408, 500, 502, 503, 504)
        val nonRetryableHttpErrors = setOf(
            PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
            PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
        )
    }
}

internal const val DOWNLOAD_SPACE_RESERVE = 16L * 1024 * 1024
internal class DownloadTransferException(val problem: DownloadProblem) : IOException()
