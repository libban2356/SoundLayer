package com.soundlayer.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import com.soundlayer.resolver.BilibiliVideoAliases
import com.soundlayer.resolver.MediaCacheIdentity
import com.soundlayer.resolver.MediaSourceResolution
import com.soundlayer.resolver.MediaSourceResolver
import com.soundlayer.resolver.ResolvedMediaSource
import com.soundlayer.resolver.ShortLinkResolver
import com.soundlayer.resolver.UrlNormalizer
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SourceLinkIntegrationTest {
    private val context = RuntimeEnvironment.getApplication()
    private val cache = AudioCacheManager(context) { Long.MAX_VALUE }
    private val library = AudioLibrary(context)
    private val bv = "BV1AbCdEfGhJ"
    private val page = "https://www.bilibili.com/video/$bv"

    @After
    fun close(): Unit = runBlocking { cache.close() }

    @Test
    fun shortAliasesPersistAndUseDownloadedBytesOfflineAcrossFormats() = runBlocking {
        val redirects = AtomicInteger()
        val resolutions = AtomicInteger()
        val resolver = MediaSourceResolver {
            resolutions.incrementAndGet()
            MediaSourceResolution.Ready(biliSource(1))
        }
        val short = ShortLinkResolver {
            redirects.incrementAndGet()
            ShortLinkResolver.RedirectResponse(302, "$page?p=1&vd_source=share")
        }
        val controller = NetworkSourceController(context, listOf(resolver), short, cache, library)
        val newUrl = "https://bili2233.cn/new"
        val oldUrl = "https://b23.tv/old"
        val first = requireNotNull(controller.resolve(newUrl).stream)
        val previousFormat = requireNotNull(controller.resolve(oldUrl).stream)
        val edited = requireNotNull(controller.resolve("av123", reuse = first).stream)
        assertEquals(first.cacheKey, previousFormat.cacheKey)
        assertEquals(first.cacheKey, edited.cacheKey)
        assertEquals(first.link?.sourceId, edited.link?.sourceId)
        assertEquals("bilibili:$bv:p2", controller.knownLink("https://www.bilibili.com/video/av123?p=2")?.sourceId)
        assertEquals(2, redirects.get())
        assertEquals(1, resolutions.get())

        val record = LibrarySource(first.cacheKey, newUrl, "Audio", sourceId = first.link?.sourceId)
        library.recordImport(record)
        library.recordImport(record.copy(link = oldUrl))
        library.updateTask(record.key) { AudioDownload(record, phase = DownloadPhase.Running) }
        library.directory.mkdirs()
        library.partial(record.key).writeBytes(byteArrayOf(1, 2, 3))
        assertTrue(library.completeLegacy(record.key, record.copy(link = "分享\n$newUrl"), 3))
        val reopened = AudioLibrary(context).also { it.recover() }
        assertNull(reopened.downloaded(Uri.parse("http://www.bilibili.com/video/BV1OtherVid0"), null))
        shadowOf(context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
            .setActiveNetworkInfo(null)
        val restarted = NetworkSourceController(context, listOf(resolver), short, cache, reopened)
        for (link in listOf(newUrl, oldUrl, "$page?p=1", "av123")) {
            val stream = requireNotNull(restarted.resolve(link).stream)
            assertTrue(stream.localFile)
            assertEquals(record.key, stream.cacheKey)
            assertEquals(listOf<Byte>(1, 2, 3), java.io.File(stream.source.uri.path!!).readBytes().toList())
        }
        assertEquals(2, redirects.get())
        assertEquals(1, resolutions.get())
        assertEquals(oldUrl, reopened.state.value.history.single().source.link)
    }

    @Test
    fun concurrentEquivalentLinksResolveOnceAndPartsKeepDifferentKeys() = runBlocking {
        val resolutions = AtomicInteger()
        val resolver = MediaSourceResolver { link ->
            resolutions.incrementAndGet()
            MediaSourceResolution.Ready(biliSource(link.getQueryParameter("p")?.toInt() ?: 1))
        }
        val controller = NetworkSourceController(context, listOf(resolver), cache = cache, library = library)
        val first = async { controller.resolve("$page?vd_source=x") }
        val same = async { controller.resolve("https://m.bilibili.com/video/$bv?p=1") }
        val firstStream = requireNotNull(first.await().stream)
        val sameStream = requireNotNull(same.await().stream)
        assertEquals(firstStream.cacheKey, sameStream.cacheKey)
        assertEquals(1, resolutions.get())
        val partTwo = requireNotNull(controller.resolve("$page?p=2", reuse = firstStream).stream)
        assertNotEquals(firstStream.cacheKey, partTwo.cacheKey)
        assertEquals(2, resolutions.get())
        for (stream in listOf(firstStream, sameStream, partTwo)) {
            library.recordImport(LibrarySource(stream.cacheKey, stream.link!!.originalUrl, "Audio",
                sourceId = stream.link.sourceId))
        }
        assertEquals(2, library.state.value.history.size)
    }

    @Test
    fun expirationAndUnconfirmedVideoAliasesRemainDistinct() {
        var now = 1_000_000L
        val short = requireNotNull(UrlNormalizer.parse("https://b23.tv/sample"))
        val full = requireNotNull(UrlNormalizer.parse(page))
        val index = SourceLinkIndex(context) { now }
        assertNull(index.shortTarget(short))
        index.rememberShort(short, full)
        assertEquals(full.sourceId, index.shortTarget(short)?.sourceId)
        now += 8 * 24 * 60 * 60 * 1_000L
        assertNull(index.shortTarget(short))
        assertEquals(full.sourceId, index.shortTarget(short, allowExpired = true)?.sourceId)
        val av = requireNotNull(UrlNormalizer.parse("av123"))
        assertEquals(av.sourceId, index.confirmed(av, BilibiliVideoAliases(bv, 456, 1)).sourceId)
        assertEquals(av.sourceId, index.canonical(av).sourceId)
    }

    @Test
    fun legacyFirstPartDownloadCanRefreshOnlyIfRepresentationMatches() = runBlocking {
        val current = biliSource(1)
        val identity = requireNotNull(current.cacheIdentity)
        val legacy = current.copy(cacheIdentity =
            identity.copy(components = listOf(bv + "_p1") + identity.components.drop(1)))
        val key = audioCacheKey(legacy)
        val url = "$page?p=1"
        val record = LibrarySource(key, url, "Audio")
        library.updateTask(key) { AudioDownload(record, DownloadPhase.Running) }
        val reopened = AudioLibrary(context).also { it.recover() }
        assertEquals(DownloadPhase.Queued, reopened.state.value.task(record)?.phase)
        val matching = NetworkSourceController(context,
            listOf(MediaSourceResolver { MediaSourceResolution.Ready(current) }), cache = cache, library = reopened)
        assertEquals(key, matching.resolve(url, key, forDownload = true, fresh = true).stream?.cacheKey)

        val changed = current.copy(cacheIdentity = identity.copy(components = listOf(bv, "new-representation")))
        val changedController = NetworkSourceController(context,
            listOf(MediaSourceResolver { MediaSourceResolution.Ready(changed) }), cache = cache, library = reopened)
        assertNotEquals(key, changedController.resolve(url, key, forDownload = true, fresh = true).stream?.cacheKey)
    }

    @Test
    fun anEquivalentLinkCanResolveAgainAfterTheSharedStreamFails() = runBlocking {
        val requests = AtomicInteger()
        val resolver = MediaSourceResolver {
            val stream = biliSource(1).copy(uri = Uri.parse("https://media.example/audio/" + requests.incrementAndGet()))
            MediaSourceResolution.Ready(stream)
        }
        val controller = NetworkSourceController(context, listOf(resolver), cache = cache, library = library)
        val first = requireNotNull(controller.resolve(page).stream)
        controller.discardFailedStream(first)
        val replacement = requireNotNull(controller.resolve("av123").stream)
        assertEquals(2, requests.get())
        assertEquals(first.cacheKey, replacement.cacheKey)
        assertNotEquals(first.source.uri, replacement.source.uri)
    }

    private fun biliSource(part: Int) = ResolvedMediaSource(
        Uri.parse("https://media.example/part-$part.m4a"),
        cacheIdentity = MediaCacheIdentity("Bilibili", listOf(if (part == 1) bv else bv + "_p" + part, "audio-$part")),
        videoAliases = BilibiliVideoAliases(bv, 123, part),
    )
}
