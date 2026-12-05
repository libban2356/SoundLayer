package com.soundlayer.app

import android.net.Uri
import android.net.ConnectivityManager
import android.content.Context
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import com.soundlayer.resolver.MediaCacheIdentity
import com.soundlayer.resolver.ResolvedMediaSource
import com.soundlayer.resolver.MediaSourceResolver
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(UnstableApi::class)
class AudioCacheTest {
    private fun newCache() = AudioCacheManager(RuntimeEnvironment.getApplication()) { Long.MAX_VALUE }

    private var cache = newCache()
    private val firstUrl = Uri.parse("https://media.example/audio?signature=one")
    private val newUrl = Uri.parse("https://media.example/audio?signature=two")
    private val page = Uri.parse("https://www.youtube.com/watch?v=test-media")
    private val identity = MediaCacheIdentity("YouTube", listOf("test-media", "140", "aac", "v1"))
    private val original = ResolvedMediaSource(firstUrl, title = "Test audio", cacheIdentity = identity)
    private val key = audioCacheKey(original)

    @Test
    fun offlineHlsRenditionProvidesAnAudioVariantAndPreservesParentVariables() {
        val uri = Uri.parse("https://media.example/show/master.m3u8")
        val text = """
            #EXTM3U
            #EXT-X-DEFINE:NAME="part",VALUE="edition"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Main",DEFAULT=YES,URI="audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=300000,CODECS="avc1.4d401e,mp4a.40.2",AUDIO="aud"
            video.m3u8
        """.trimIndent()
        val original = HlsPlaylistParser().parse(uri, text.byteInputStream()) as HlsMultivariantPlaylist
        val offline = offlineHlsPlaylist(original, 0)
        assertEquals(listOf(Uri.parse("https://media.example/show/audio.m3u8")), offline.mediaPlaylistUrls)
        assertEquals(offline.mediaPlaylistUrls.single(), offline.variants.single().url)
        assertEquals("edition", offline.variableDefinitions["part"])
    }

    @Test
    fun downloadReadsOnlyHolesAndDoesNotAddStreamingBytes() = runBlocking {
        val bytes = ByteArray(600_000) { (it % 71).toByte() }
        val upstream = RecordingUpstream(bytes)
        val playback = cache.factory(key, false, upstream)
        read(playback, firstUrl, 0, 100_000)
        read(playback, firstUrl, 350_000, 50_000)
        upstream.requests.clear()
        val copy = read({ cache.downloadSource(key, upstream) }, firstUrl, 0)
        assertArrayEquals(bytes, copy)
        assertEquals(listOf(100_000L to 250_000L, 400_000L to C.LENGTH_UNSET.toLong()),
            upstream.requests.map { it.position to it.length })
        assertEquals(150_000L, cache.entries().single().bytes)
    }

    @Test
    fun downloadLeaseKeepsAllCachedDataUntilTransferFinishes() = runBlocking {
        val bytes = ByteArray(160_000) { (it % 61).toByte() }
        val upstream = RecordingUpstream(bytes)
        read(cache.factory(key, false, upstream), firstUrl, 0)
        upstream.requests.clear()
        cache.protectDownload(key) {
            val removed = runBlocking { cache.remove() }
            assertEquals(0L, removed.removedBytes)
            assertTrue(removed.deferred)
            assertArrayEquals(bytes, read({ cache.downloadSource(key, null) }, firstUrl, 0))
            assertTrue(runBlocking { cache.usage().protected })
        }
        assertTrue(upstream.requests.isEmpty())
        assertEquals(0L, cache.usage().bytes)
    }

    @Test
    fun directAudioIndexRestoresCompleteEntryAndReflectsClear() = runBlocking {
        val direct = Uri.parse("https://media.example/sample.wav?edition=one")
        val input = ResolvedMediaSource(direct, title = "Direct audio", artist = "Example")
        val directKey = audioCacheKey(input)
        val bytes = ByteArray(130_000)
        cache.remember(direct, input)
        read(cache.factory(directKey, false, RecordingUpstream(bytes)), direct, 0)
        cache.close()
        cache = newCache()
        assertEquals(directKey, cache.keyFor(direct))
        assertEquals("Example", cache.cachedProvider(direct, false)?.source?.artist)
        assertArrayEquals(bytes, read({ cache.downloadSource(directKey, null) }, direct, 0))
        cache.remove(directKey)
        assertNull(cache.cachedProvider(direct, false))
    }

    @Test
    fun legacyCatalogMakesEquivalentYouTubeLinksReadTheSameBytesAfterRestart() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val legacy = Uri.parse("https://youtu.be/Example_123?si=old")
        val target = "https://music.youtube.com/watch?v=Example_123&t=12"
        val bytes = ByteArray(180_000) { (it % 31).toByte() }
        val upstream = RecordingUpstream(bytes)
        cache.remember(legacy, original)
        read(cache.factory(key, false, upstream), firstUrl, 0)
        cache.close()
        cache = newCache()
        upstream.requests.clear()
        val resolver = MediaSourceResolver { error("Complete cache should prevent provider resolution") }
        repeat(2) {
            val controller = NetworkSourceController(context, listOf(resolver), cache = cache, library = AudioLibrary(context))
            val stream = requireNotNull(controller.resolve(target).stream)
            assertEquals(key, stream.cacheKey)
            assertEquals(12_000L, stream.link?.startMs)
            assertTrue(stream.cachedOnly)
            assertArrayEquals(bytes, read({ cache.downloadSource(stream.cacheKey, null) }, stream.original, 0))
        }
        assertTrue(upstream.requests.isEmpty())
    }

    @Before
    fun clearPreviousTestData(): Unit = runBlocking {
        cache.remove()
    }

    @After
    fun releaseCache(): Unit = runBlocking {
        cache.close()
    }

    @Test
    fun defaultAndPresetsUseBinaryUnitsAndCustomCapacityRejectsInvalidInput() {
        assertEquals(200 * MIB, cache.settings.value.limit)
        assertEquals(listOf(50L, 100L, 200L, 500L, 1024L, 2048L, 5120L), CACHE_LIMITS.map { it / MIB })
        assertEquals(75 * MIB, customCacheLimit("75", MIB))
        assertEquals(3 * GIB, customCacheLimit("3", GIB))
        listOf("", " ", "0", "-1", "+1", "1.5", "1MB", Long.MAX_VALUE.toString()).forEach {
            assertNull(customCacheLimit(it, GIB))
        }
        val maximum = Long.MAX_VALUE / GIB
        assertEquals(maximum * GIB, customCacheLimit(maximum.toString(), GIB))
        assertNull(customCacheLimit((maximum + 1).toString(), GIB))
    }

    @Test
    fun legacyLimitsAndUnlimitedPersistAcrossRecreatedOwners() = runBlocking {
        val application = RuntimeEnvironment.getApplication()
        val preferences = application.getSharedPreferences("audio_cache_settings", Context.MODE_PRIVATE)
        val previousLimits = listOf(256 * MIB, GIB, 10 * GIB)
        for (limit in previousLimits) {
            cache.close()
            assertTrue(preferences.edit().clear().putLong("limit", limit).commit())
            cache = newCache()
            assertEquals(limit, cache.settings.value.limit)
        }
        cache.update { it.copy(limit = null, enabled = false, wifiOnly = true) }
        cache.close()
        cache = newCache()
        assertEquals(AudioCacheSettings(enabled = false, limit = null, wifiOnly = true), cache.settings.value)
        cache.update { it.copy(limit = 75 * MIB) }
        cache.close()
        cache = newCache()
        assertEquals(AudioCacheSettings(enabled = false, limit = 75 * MIB, wifiOnly = true), cache.settings.value)
        cache.close()
        assertTrue(preferences.edit().clear().putLong("limit", -1).commit())
        cache = newCache()
        assertEquals(DEFAULT_CACHE_LIMIT, cache.settings.value.limit)
    }

    @Test
    fun loweringLimitKeepsOpenFragmentUntilItsLastReaderCloses() = runBlocking {
        val bytes = ByteArray(200_000) { (it % 127).toByte() }
        val factory = cache.factory(key, false, RecordingUpstream(bytes))
        read(factory, firstUrl, 0)
        val a = factory.createDataSource()
        val b = factory.createDataSource()
        try {
            a.open(DataSpec(firstUrl))
            b.open(DataSpec(firstUrl))
            cache.update { it.copy(limit = 100_000) }
            cache.applyLimit()
            assertEquals(bytes.size.toLong(), cache.usage().bytes)
            a.close()
            assertEquals(bytes.size.toLong(), cache.usage().bytes)
            val buffer = ByteArray(2000)
            assertEquals(buffer.size, b.read(buffer, 0, buffer.size))
            assertArrayEquals(bytes.copyOf(buffer.size), buffer)
        } finally {
            a.close()
            b.close()
        }
        assertEquals(0L, cache.usage().bytes)
    }

    @Test
    fun clearReportsDeletedBytesAndDefersOnlyTheFragmentsPresentWhenRequested() = runBlocking {
        val bytes = ByteArray(200_000)
        val upstream = RecordingUpstream(bytes)
        val pinned = cache.factory(key, false, upstream)
        val other = cache.factory("other", false, upstream)
        read(pinned, firstUrl, 0)
        read(other, newUrl, 0)
        val reader = pinned.createDataSource()
        try {
            reader.open(DataSpec(firstUrl))
            val result = cache.remove()
            assertEquals(AudioCacheRemoval(bytes.size.toLong(), deferred = true), result)
            assertEquals(listOf(key), cache.entries().map { it.key })
            read(other, newUrl, 0)
            assertEquals(bytes.size * 2L, cache.usage().bytes)
            assertEquals(10, reader.read(ByteArray(10), 0, 10))
        } finally {
            reader.close()
        }
        assertEquals(listOf("other"), cache.entries().map { it.key })
        cache.close()
        cache = newCache()
        assertEquals(bytes.size.toLong(), cache.usage().bytes)
        assertEquals(listOf("other"), cache.entries().map { it.key })
    }

    @Test
    fun unlimitedCacheContinuesStreamingAtLowSpaceAndResumesWritingOnANewRequest() = runBlocking {
        val free = AtomicLong(CACHE_DISK_RESERVE + 4 * MIB)
        cache.close()
        cache = AudioCacheManager(RuntimeEnvironment.getApplication()) { free.get() }
        cache.update { it.copy(limit = null) }
        val bytes = ByteArray(200_000) { (it % 19).toByte() }
        val upstream = RecordingUpstream(bytes)
        val existing = cache.factory(key, false, upstream)
        val new = cache.factory("new", false, upstream)
        read(existing, firstUrl, 0)
        free.set(CACHE_DISK_RESERVE)
        assertArrayEquals(bytes, read(existing, firstUrl, 0))
        assertArrayEquals(bytes, read(new, newUrl, 0))
        assertEquals(listOf(key), cache.entries().map { it.key })
        assertEquals(2, upstream.requests.size)
        free.set(CACHE_DISK_RESERVE + 4 * MIB)
        assertArrayEquals(bytes, read(new, newUrl, 0))
        assertEquals(bytes.size * 2L, cache.usage().bytes)
    }

    @Test
    fun longWriteStaysBoundedDuringConcurrentClearAndResize() = runBlocking {
        val fragment = MIB.toInt()
        cache.update { it.copy(limit = 3 * MIB) }
        val bytes = ByteArray(8 * fragment) { (it % 127).toByte() }
        val upstream = RecordingUpstream(bytes)
        val writer = cache.factory(key, false, upstream).createDataSource()
        val other = cache.factory("other", false, upstream)
        val buffer = ByteArray(fragment)
        writer.open(DataSpec(firstUrl))
        try {
            repeat(3) { assertEquals(fragment, writer.read(buffer, 0, fragment)) }
            val clear = async { cache.remove(key) }
            val resize = async {
                cache.update { it.copy(limit = 2 * MIB) }
                cache.applyLimit()
            }
            val otherWrite = async { read(other, newUrl, 0, length = MIB) }
            clear.await()
            resize.await()
            assertArrayEquals(bytes.copyOf(fragment), otherWrite.await())
            for (part in 3 until 8) {
                assertEquals(fragment, writer.read(buffer, 0, fragment))
                assertArrayEquals(bytes.copyOfRange(part * fragment, (part + 1) * fragment), buffer)
                assertTrue(cache.usage().bytes <= 2 * MIB)
            }
        } finally {
            writer.close()
        }
        assertTrue(cache.usage().bytes in 1..2 * MIB)
        assertEquals(cache.entries().sumOf { it.bytes }, cache.usage().bytes)
    }

    @Test
    fun signatureRotationKeepsSameRepresentationButVersionChangesKey() {
        assertEquals(key, audioCacheKey(original.copy(uri = newUrl)))
        assertNotEquals(key, audioCacheKey(original.copy(
            cacheIdentity = identity.copy(components = identity.components.dropLast(1) + "v2"),
        )))
        assertNotEquals(audioCacheKey(ResolvedMediaSource(firstUrl)), audioCacheKey(ResolvedMediaSource(newUrl)))
    }

    @Test
    fun playerInitializesWithTheNetworkLoadControl() {
        NetworkAudioPlayer(RuntimeEnvironment.getApplication(), AudioAttributes.DEFAULT, {}).release()
    }

    @Test
    fun sparseRangesReuseCachedBytesAndFillOnlyTheGapAfterUrlRotation() = runBlocking {
        val bytes = ByteArray(400_000) { (it % 239).toByte() }
        val upstream = RecordingUpstream(bytes)
        val data = cache.factory(key, false, upstream)
        assertArrayEquals(bytes.copyOfRange(0, 40_000), read(data, firstUrl, 0, count = 40_000))
        assertArrayEquals(bytes.copyOfRange(140_000, 180_000), read(data, firstUrl, 140_000, 40_000))
        assertEquals(listOf(0L, 140_000L), upstream.requests.map { it.position })
        assertFalse(cache.entries().single { it.key == key }.complete)

        val rotatedData = cache.factory(audioCacheKey(original.copy(uri = newUrl)), false, upstream)
        assertArrayEquals(bytes.copyOfRange(0, 180_000), read(rotatedData, newUrl, 0, 180_000))
        assertEquals(listOf(0L, 140_000L, 40_000L), upstream.requests.map { it.position })
        assertEquals(100_000L, upstream.requests.last().length)
        assertEquals(newUrl, upstream.requests.last().uri)
    }

    @Test
    fun fullProgressiveAssetReopensWithoutAStreamUrlOrUpstream() = runBlocking {
        val bytes = ByteArray(256_000) { (it % 127).toByte() }
        val upstream = RecordingUpstream(bytes)
        read(cache.factory(key, false, upstream), firstUrl, 0)
        cache.remember(page, original)
        cache.close()
        cache = newCache()
        val stored = checkNotNull(cache.cachedProvider(page, allowPartial = false))
        assertTrue(stored.cachedOnly)
        assertEquals(page, stored.source.uri)
        assertTrue(cache.entries().single { it.key == key }.complete)
        assertArrayEquals(bytes, read(cache.factory(stored.cacheKey, false, null), page, 0))
        assertEquals(1, upstream.requests.size)
    }

    @Test
    fun deletingDuringAnOpenWriteDiscardsTheInFlightFragment() = runBlocking {
        val upstream = RecordingUpstream(ByteArray(240_000))
        val data = cache.factory(key, false, upstream).createDataSource()
        data.open(DataSpec(firstUrl))
        try {
            val buffer = ByteArray(80_000)
            assertEquals(buffer.size, data.read(buffer, 0, buffer.size))
            cache.remove(key)
            assertEquals(buffer.size, data.read(buffer, 0, buffer.size))
        } finally {
            data.close()
        }
        assertFalse(cache.entries().any { it.key == key })
    }

    @Test
    fun concurrentReadersReuseCommittedFragmentsWhileTheWriterIsOpen() = runBlocking {
        val bytes = ByteArray(2_200_000) { (it % 127).toByte() }
        val upstream = RecordingUpstream(bytes)
        val factory = cache.factory(key, false, upstream)
        val writer = factory.createDataSource()
        try {
            writer.open(DataSpec(firstUrl))
            val buffer = ByteArray(100_000)
            repeat(12) { assertEquals(buffer.size, writer.read(buffer, 0, buffer.size)) }
            assertArrayEquals(bytes.copyOfRange(20_000, 25_000), read(factory, firstUrl, 20_000, 5_000))
            assertEquals(listOf(0L), upstream.requests.map { it.position })
        } finally {
            writer.close()
        }
    }

    @Test
    fun aTruncatedFragmentIsFetchedAgain() = runBlocking {
        val bytes = ByteArray(20_000) { (it % 251).toByte() }
        val upstream = RecordingUpstream(bytes)
        val factory = cache.factory(key, false, upstream)
        read(factory, firstUrl, 0)
        val directory = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "streaming_audio")
        val span = directory.walkTopDown().single { it.extension == "exo" }
        RandomAccessFile(span, "rw").use { it.setLength(500) }
        assertArrayEquals(bytes, read(factory, firstUrl, 0))
        assertEquals(listOf(0L, 0L), upstream.requests.map { it.position })
    }

    @Test
    fun disablingWritesStillReadsExistingDataAndSkipsNewWrites() = runBlocking {
        val previous = cache.settings.value
        val upstream = RecordingUpstream(ByteArray(240_000))
        val data = cache.factory(key, false, upstream)
        read(data, firstUrl, 0, count = 40_000)
        cache.update(previous.copy(enabled = false))
        try {
            read(data, firstUrl, 0, 40_000)
            read(data, firstUrl, 140_000, 40_000)
            assertEquals(listOf(0L, 140_000L), upstream.requests.map { it.position })
            assertEquals(40_000L, cache.entries().single { it.key == key }.bytes)
        } finally {
            cache.update(previous)
        }
    }

    @Test
    fun httpRangesAreBoundedToTheHoleAndServersReturning200StillSeek() = runBlocking {
        val bytes = ByteArray(10_000) { (it % 233).toByte() }
        val requests = CopyOnWriteArrayList<String>()
        val etag = AtomicReference("\"original\"")
        val server = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
        val listener = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: SocketException) {
                    break
                }
                socket.use {
                    val input = it.getInputStream().bufferedReader(Charsets.US_ASCII)
                    val request = input.readLine()
                    val range = generateSequence(input::readLine).takeWhile(String::isNotEmpty)
                        .firstOrNull { line -> line.startsWith("Range:", ignoreCase = true) }
                        ?.substringAfter(':')?.trim()
                    requests += range.orEmpty()
                    val useRange = request.startsWith("GET /range ") && range != null
                    val bounds = range?.removePrefix("bytes=")?.split('-')
                    val start = if (useRange) checkNotNull(bounds).first().toInt() else 0
                    val end = if (useRange) bounds?.last()?.toIntOrNull() ?: bytes.lastIndex else bytes.lastIndex
                    val size = end - start + 1
                    val headers = buildString {
                        append(if (useRange) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                        if (useRange) append("Content-Range: bytes $start-$end/${bytes.size}\r\n")
                        append("ETag: ${etag.get()}\r\n")
                        append("Content-Length: $size\r\nConnection: close\r\n\r\n")
                    }
                    val output = it.getOutputStream().buffered()
                    output.write(headers.toByteArray(Charsets.US_ASCII))
                    output.write(bytes, start, size)
                    output.flush()
                }
            }
        }
        try {
            val address = "http://127.0.0.1:${server.localPort}"
            val ranged = cache.factory(key, false, DefaultHttpDataSource.Factory())
            val rangeUri = Uri.parse("$address/range")
            read(ranged, rangeUri, 0, count = 1_000)
            read(ranged, rangeUri, 3_000, length = 1_000)
            assertArrayEquals(bytes.copyOfRange(0, 4_000), read(ranged, rangeUri, 0, 4_000))
            assertEquals(listOf("", "bytes=3000-3999", "bytes=1000-2999"), requests.toList())

            val nonRanged = cache.factory("no-range", false, DefaultHttpDataSource.Factory())
            val nonRangeUri = Uri.parse("$address/no-range")
            repeat(2) {
                assertArrayEquals(bytes.copyOfRange(4_000, 5_000), read(nonRanged, nonRangeUri, 4_000, 1_000))
            }
            assertEquals("bytes=4000-4999", requests.last())
            assertEquals(4, requests.size)

            etag.set("\"replacement\"")
            val changed = runCatching { read(ranged, rangeUri, 4_000, 1_000) }.exceptionOrNull()
            assertTrue(generateSequence(changed) { it.cause }.any { it is CachedRepresentationChanged })
            assertEquals("\"original\"", cache.etagFor(key))
        } finally {
            server.close()
            listener.join(2_000)
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun offlineManifestPrefersDiskAndSharesTheAudioEntry() = runBlocking {
        val connectivity = RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java)
        val shadow = shadowOf(connectivity)
        val originalNetworkInfo = connectivity.activeNetworkInfo
        val uri = Uri.parse("https://media.example/audio.m3u8")
        val manifest = "#EXTM3U\n#EXT-X-ENDLIST\n".toByteArray()
        val online = RecordingUpstream(byteArrayOf(42))
        cache.storeManifest(key, uri, manifest)
        assertArrayEquals(byteArrayOf(42), read({ cache.manifestSource(key, online) }, uri, 0))
        val disconnected = DataSource.Factory {
            object : DataSource by ByteArrayDataSource(byteArrayOf(42)) {
                override fun open(dataSpec: DataSpec): Long =
                    throw DataSourceException(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
            }
        }
        assertArrayEquals(manifest, read({ cache.manifestSource(key, disconnected) }, uri, 0))
        shadow.setActiveNetworkInfo(null)
        try {
            assertArrayEquals(manifest, read({ cache.manifestSource(key, online) }, uri, 0))
            assertEquals(1, online.requests.size)
            assertEquals(manifest.size.toLong(), cache.entries().single { it.key == key }.bytes)
            cache.remove(key)
            assertTrue(cache.entries().none { it.key == key })
        } finally {
            shadow.setActiveNetworkInfo(originalNetworkInfo)
        }
    }

    @Test
    fun resizingEvictsLeastRecentlyUsedDataWhileExistingFactoriesKeepWorking() = runBlocking {
        val previous = cache.settings.value
        val upstream = RecordingUpstream(ByteArray(200_000))
        val old = cache.factory(key, false, upstream)
        val recent = cache.factory("second-audio", false, upstream)
        read(old, firstUrl, 0)
        ShadowSystemClock.advanceBy(Duration.ofMillis(10))
        read(recent, newUrl, 0)
        ShadowSystemClock.advanceBy(Duration.ofMillis(10))
        read(old, firstUrl, 0)
        cache.update(previous.copy(limit = 300_000))
        try {
            cache.applyLimit()
            assertTrue(cache.entries().any { it.key == key })
            assertFalse(cache.entries().any { it.key == "second-audio" })
            read(old, firstUrl, 0)
            assertEquals(2, upstream.requests.size)
            read(recent, newUrl, 0)
            assertEquals(listOf("second-audio"), cache.entries().map { it.key })
            assertTrue(cache.entries().sumOf { it.bytes } <= 300_000)
        } finally {
            cache.update(previous)
            cache.applyLimit()
        }
    }

    private fun read(
        factory: DataSource.Factory,
        uri: Uri,
        position: Long,
        length: Long = C.LENGTH_UNSET.toLong(),
        count: Int = Int.MAX_VALUE,
    ): ByteArray {
        val source = factory.createDataSource()
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        try {
            source.open(DataSpec.Builder().setUri(uri).setPosition(position).setLength(length).build())
            while (output.size() < count) {
                val read = source.read(buffer, 0, minOf(buffer.size, count - output.size()))
                if (read == C.RESULT_END_OF_INPUT) break
                output.write(buffer, 0, read)
            }
            return output.toByteArray()
        } finally {
            source.close()
        }
    }

    private class RecordingUpstream(private val bytes: ByteArray) : DataSource.Factory {
        val requests = mutableListOf<DataSpec>()
        override fun createDataSource(): DataSource {
            val byteSource = ByteArrayDataSource(bytes)
            return object : DataSource by byteSource {
                override fun open(dataSpec: DataSpec): Long {
                    requests += dataSpec
                    if (dataSpec.position >= bytes.size) throw IOException("Range outside fixture")
                    return byteSource.open(dataSpec)
                }
            }
        }
    }
}
