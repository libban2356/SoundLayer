package com.soundlayer.app

import com.soundlayer.resolver.ShortLinkResolver
import com.soundlayer.resolver.ShortLinkResolver.RedirectResponse
import com.soundlayer.resolver.UrlNormalizer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class UrlNormalizerTest {
    @Test
    fun youtubeVariantsShareOneVideoAndPreserveSeparateStartTime() {
        val expected = "https://www.youtube.com/watch?v=$youtube"
        val cases = listOf(
            expected + "&feature=share&app=desktop&utm_campaign=x&list=playlist" to null,
            "YouTube 分享\nhttps://youtu.be/$youtube?si=token&t=120。" to 120_000L,
            "m.youtube.com/watch?v=$youtube&start=22" to 22_000L,
            "https://www.youtube.com/shorts/$youtube" to null,
            "https://www.youtube.com/live/$youtube" to null,
            "https://www.youtube.com/embed/$youtube?t=1h2m3s" to 3_723_000L,
            "https://music.youtube.com/watch?v=$youtube#t=15s" to 15_000L,
        )
        cases.forEach { (input, start) ->
            val result = requireNotNull(UrlNormalizer.parse(input))
            assertEquals(input, result.originalUrl)
            assertEquals(expected, result.normalizedUrl)
            assertEquals("youtube:$youtube", result.sourceId)
            assertEquals(start, result.startMs)
        }
        assertNotEquals(UrlNormalizer.parse(expected)?.sourceId,
            UrlNormalizer.parse("https://youtu.be/$otherVideo")?.sourceId)
    }

    @Test
    fun bilibiliPreservesVideoCasePartsAndUnknownQuery() {
        val standard = "https://www.bilibili.com/video/$bv"
        listOf(bv, standard, "m.bilibili.com/video/$bv?p=1&share_medium=app",
            "【分享】\u00a0http://www.bilibili.com/video/$bv?spm_id_from=a&vd_source=b&buvid=c。").forEach {
            val link = requireNotNull(UrlNormalizer.parse(it))
            assertEquals("bilibili:$bv:p1", link.sourceId)
            assertEquals(standard, link.normalizedUrl)
        }
        val second = UrlNormalizer.parse("$standard?p=2&vd_source=example&future=%2f")
        assertEquals("$standard?p=2&future=%2f", second?.normalizedUrl)
        assertNotEquals(UrlNormalizer.parse(standard)?.sourceId, second?.sourceId)
        assertNotEquals(second?.sourceId, UrlNormalizer.parse("$standard?p=3&future=%2f")?.sourceId)
        assertEquals(UrlNormalizer.parse("av123")?.sourceId,
            UrlNormalizer.parse("https://www.bilibili.com/video/AV000123")?.sourceId)
        assertNotEquals(UrlNormalizer.parse("av123")?.sourceId, UrlNormalizer.parse(bv)?.sourceId)
    }

    @Test
    fun rejectsAmbiguousOrInvalidInputAndPreservesDirectSignatures() {
        listOf(
            "https://youtu.be/not-an-id",
            "https://www.youtube.com/playlist?list=example",
            "https://www.youtube.com/watch?v=$youtube&v=$otherVideo",
            "https://www.bilibili.com/video/BVshort",
            "https://www.bilibili.com/video/$bv?p=0",
            "https://www.bilibili.com/video/$bv?p=-1",
            "https://www.bilibili.com/video/$bv?p=foo",
            "https://www.bilibili.com/video/$bv?p=1&p=2",
            "https://www.bilibili.com/video/$bv?p=99999999999",
            "file:///audio.mp3", "ftp://media.example/audio.mp3", "http://media.example/audio.mp3",
            "https://youtu.be/$youtube\nhttps://youtu.be/$otherVideo",
            "https://b23.tv@media.example/path",
        ).forEach { assertNull(it, UrlNormalizer.parse(it)) }
        val direct = "https://media.example/Case.mp3?x=1&signature=a%2fb%2B&x=2"
        assertEquals(direct, UrlNormalizer.parse(direct)?.normalizedUrl)
        assertNotEquals(UrlNormalizer.parse(direct)?.sourceId,
            UrlNormalizer.parse(direct.replace("x=1", "x=3"))?.sourceId)
        val lookalike = requireNotNull(UrlNormalizer.parse("https://b23.tv.example/short"))
        assertNull(lookalike.platform)
        assertEquals(false, lookalike.shortLink)
    }

    @Test
    fun shortRedirectUsesActualDomainAndPreservesPart() = runBlocking {
        val requested = mutableListOf<String>()
        val resolver = ShortLinkResolver { url ->
            requested += url.toString()
            when (url.host) {
                "bili2233.cn" -> RedirectResponse(302, "https://b23.tv/other")
                else -> RedirectResponse(307, "https://www.bilibili.com/video/$bv?p=3&share_source=copy")
            }
        }
        val input = "【短链】bili2233.cn/sample?p=2\u00a0"
        val link = requireNotNull(UrlNormalizer.parse(input))
        val result = resolver.resolve(link)
        assertEquals(listOf("https://bili2233.cn/sample?p=2", "https://b23.tv/other"), requested)
        assertEquals("https://www.bilibili.com/video/$bv?p=2", result?.normalizedUrl)
        assertEquals(input, result?.originalUrl)
        val oldDomain = requireNotNull(UrlNormalizer.parse("https://b23.tv/other"))
        assertEquals("bilibili:$bv:p3", resolver.resolve(oldDomain)?.sourceId)
    }

    @Test
    fun redirectsAreBoundedAndOnlySupportedDestinationsAreFollowed() = runBlocking {
        val link = requireNotNull(UrlNormalizer.parse("https://b23.tv/sample"))
        for (target in listOf("file:///data", "http://b23.tv/other", "https://b23.tv.example/other",
            "https://127.0.0.1/other", "https://m.bilibili.com:8443/video/$bv", "https://b23.tv@host.example/a",
            "https://www.bilibili.com/unsupported")
        ) {
            var requests = 0
            assertNull(ShortLinkResolver { requests++; RedirectResponse(302, target) }.resolve(link))
            assertEquals(target, 1, requests)
        }
        var requests = 0
        assertNull(ShortLinkResolver { requests++; RedirectResponse(302, "/sample") }.resolve(link))
        assertEquals(1, requests)
        requests = 0
        assertNull(ShortLinkResolver { RedirectResponse(302, "/next${++requests}") }.resolve(link))
        assertEquals(5, requests)
        assertNull(ShortLinkResolver { RedirectResponse(404, null) }.resolve(link))
        assertNull(ShortLinkResolver { RedirectResponse(302, null) }.resolve(link))
    }

    @Test
    fun networkErrorsAreAvailableToExistingErrorHandling() {
        val link = requireNotNull(UrlNormalizer.parse("https://b23.tv/sample"))
        assertThrows(SocketTimeoutException::class.java) {
            runBlocking { ShortLinkResolver { throw SocketTimeoutException() }.resolve(link) }
        }
        assertThrows(UnknownHostException::class.java) {
            runBlocking { ShortLinkResolver { throw UnknownHostException() }.resolve(link) }
        }
        assertNotNull(UrlNormalizer.parse("https://youtu.be/$youtube"))
    }

    private companion object {
        const val bv = "BV1AbCdEfGhJ"
        const val youtube = "Example_123"
        const val otherVideo = "Example_124"
    }
}
