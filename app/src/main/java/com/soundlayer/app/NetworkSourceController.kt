package com.soundlayer.app

import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.StreamKey
import androidx.media3.datasource.DefaultHttpDataSource
import com.soundlayer.resolver.NormalizedSource
import com.soundlayer.resolver.ShortLinkResolver
import com.soundlayer.resolver.UrlNormalizer
import com.soundlayer.resolver.MediaSourceResolution
import com.soundlayer.resolver.MediaSourceResolution.Reason
import com.soundlayer.resolver.MediaSourceResolver
import com.soundlayer.resolver.ResolvedMediaSource
import com.soundlayer.resolver.VideoPlatform
import com.soundlayer.resolver.normalizedHost
import com.soundlayer.resolver.mediaUserAgent
import com.soundlayer.resolver.parseHttpsUri
import com.soundlayer.resolver.publicPlaybackHeaders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.Collections

internal data class SourceResolution(
    val stream: NetworkStream? = null,
    val fallback: PlatformLink? = null,
    @StringRes val error: Int? = null,
)

internal data class PlatformLink(val original: Uri, val platform: VideoPlatform)

@androidx.annotation.OptIn(UnstableApi::class)
internal data class NetworkStream(
    val original: Uri,
    val source: ResolvedMediaSource,
    val cacheKey: String = audioCacheKey(source),
    val cachedOnly: Boolean = false,
    val localFile: Boolean = false,
    val adaptiveFile: java.io.File? = null,
    val streamKeys: List<StreamKey> = emptyList(),
    val link: NormalizedSource? = null,
) {
    val canRefresh: Boolean
        get() = !localFile && (cachedOnly || VideoPlatform.fromHost(original.normalizedHost()) != null ||
            source.attribution != null)
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun NetworkStream.httpFactory(): DefaultHttpDataSource.Factory = DefaultHttpDataSource.Factory()
    .setUserAgent(source.requestHeaders["user-agent"] ?: mediaUserAgent)
    .setDefaultRequestProperties(source.requestHeaders)
    .setConnectTimeoutMs(8_000)
    .setReadTimeoutMs(8_000)

internal class NetworkSourceController(
    context: Context,
    private val resolvers: List<MediaSourceResolver>,
    private val shortLinks: ShortLinkResolver = ShortLinkResolver(),
    private val cache: AudioCacheManager = AudioCacheManager.get(context),
    private val library: AudioLibrary = AudioLibrary.get(context),
) {
    private val links = SourceLinkIndex(context)
    private val resolutionLocks = Array(32) { Mutex() }
    private val shortLinkLocks = Array(16) { Mutex() }
    private val resolvedInProcess = Collections.synchronizedMap(object : LinkedHashMap<String, NetworkStream>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, NetworkStream>?) = size > 32
    })

    fun knownLink(input: String): NormalizedSource? = UrlNormalizer.parse(input)?.let { source ->
        if (source.shortLink) links.shortTarget(source, allowExpired = !cache.hasNetwork) ?: source
        else links.canonical(source)
    }

    suspend fun resolve(
        input: String,
        preferredKey: String? = null,
        forDownload: Boolean = false,
        fresh: Boolean = false,
        reuse: NetworkStream? = null,
    ): SourceResolution {
        val parsed = UrlNormalizer.parse(input) ?: return SourceResolution(error = R.string.network_invalid_link)
        val original = parsed.inputUrl.toUri()
        val fallback = parsed.platform?.let { PlatformLink(parsed.normalizedUrl.toUri(), it) }
        val offline = !cache.hasNetwork
        val normalized = if (parsed.shortLink) {
            if (!fresh && links.shortTarget(parsed, allowExpired = offline) == null) {
                val legacy = withContext(Dispatchers.IO) {
                    // The previous version indexed exact short URLs without storing their redirect target.
                    val key = preferredKey ?: cache.keyFor(original)
                    localStream(original, key, forDownload, allowPartial = offline && !forDownload)
                }
                if (legacy != null && (offline || preferredKey != null)) {
                    return SourceResolution(stream = legacy.copy(link = parsed))
                }
            }
            try {
                shortLinkLocks[(parsed.sourceId.hashCode() and Int.MAX_VALUE) % shortLinkLocks.size].withLock {
                    links.shortTarget(parsed, allowExpired = offline) ?: shortLinks.resolve(parsed)?.also {
                        links.rememberShort(parsed, it)
                    }
                } ?: return SourceResolution(fallback = fallback, error = Reason.Unavailable.message)
            } catch (_: SocketTimeoutException) {
                return SourceResolution(fallback = fallback, error = Reason.Timeout.message)
            } catch (_: IOException) {
                return SourceResolution(fallback = fallback, error = Reason.Connection.message)
            }
        } else parsed
        return resolutionLocks[(normalized.sourceId.hashCode() and Int.MAX_VALUE) % resolutionLocks.size].withLock {
            resolveNormalized(links.canonical(normalized), original, preferredKey, forDownload, fresh, reuse)
        }
    }

    private suspend fun resolveNormalized(
        link: NormalizedSource,
        original: Uri,
        preferredKey: String?,
        forDownload: Boolean,
        fresh: Boolean,
        reuse: NetworkStream?,
    ): SourceResolution {
        val uri = parseHttpsUri(link.normalizedUrl) ?: return SourceResolution(error = R.string.network_invalid_link)
        val offline = !cache.hasNetwork
        val earlyCache = if (fresh) null else withContext(Dispatchers.IO) {
            val knownKeys = if (link.platform == null) emptySet() else cache.sourceKeys(link.sourceId)
            val key = preferredKey ?: cache.keyFor(original)?.takeIf {
                UrlNormalizer.parse(link.originalUrl)?.shortLink != true || it in knownKeys
            }
            val current = resolvedInProcess[link.sourceId]?.takeIf { !offline && (key == null || it.cacheKey == key) }
            val preferred = key ?: current?.cacheKey
            reuse?.takeIf { old ->
                val previous = old.link?.let {
                    if (it.shortLink) knownLink(it.originalUrl) else links.canonical(it)
                }
                previous?.sourceId == link.sourceId
            }
                ?: localStream(original, preferred, forDownload, allowPartial = offline && !forDownload)
                ?: if (preferred == null) {
                    (if (forDownload) null else library.downloaded(original, link, knownKeys))
                        ?: knownKeys.mapNotNull {
                            cache.cachedProvider(original, allowPartial = offline && !forDownload, preferredKey = it)
                        }.singleOrNull()
                        ?: current
                } else current
        }
        val result = if (earlyCache == null) resolveOriginal(uri) else null
        val confirmed = links.confirmed(link, (result as? MediaSourceResolution.Ready)?.source?.videoAliases)
        val stream = earlyCache ?: when (result) {
            is MediaSourceResolution.Ready -> withContext(Dispatchers.IO) {
                val source = result.source
                val key = representationKey(source, confirmed, preferredKey)
                (if (forDownload) null else library.downloaded(original, key)) ?: NetworkStream(original, source, key)
            }
            else -> if (fresh) null else withContext(Dispatchers.IO) {
                val key = preferredKey ?: cache.keyFor(original)?.takeIf {
                    UrlNormalizer.parse(link.originalUrl)?.shortLink != true || it in cache.sourceKeys(link.sourceId)
                }
                if (key != null) cache.cachedProvider(original, offline && !forDownload, key) else null
            }
        }
        if (stream != null) {
            val selected = stream.copy(original = original, link = confirmed)
            withContext(Dispatchers.IO) {
                if (result is MediaSourceResolution.Ready) {
                    cache.remember(uri, result.source, confirmed.sourceId, selected.cacheKey)
                }
                cache.rememberLink(original, selected.cacheKey)
                cache.rememberSourceKey(confirmed.sourceId, selected.cacheKey)
            }
            if (!selected.cachedOnly && !selected.localFile && selected.canRefresh) {
                resolvedInProcess[confirmed.sourceId] = selected
                if (confirmed.sourceId != link.sourceId) resolvedInProcess[link.sourceId] = selected
            }
            return SourceResolution(stream = selected)
        }
        val error = (result as? MediaSourceResolution.Unavailable)?.reason?.message ?: R.string.network_invalid_link
        return SourceResolution(fallback = link.platform?.let { PlatformLink(uri, it) }, error = error)
    }

    private fun localStream(original: Uri, key: String?, forDownload: Boolean, allowPartial: Boolean): NetworkStream? {
        val downloaded = if (forDownload) null else library.downloaded(original, key)
        return downloaded ?: key?.let { cache.cachedProvider(original, allowPartial, it) }
    }

    private suspend fun representationKey(source: ResolvedMediaSource, link: NormalizedSource, preferred: String?): String {
        val key = audioCacheKey(source)
        val aliases = source.videoAliases ?: return key
        val identity = source.cacheIdentity ?: return key
        if (identity.provider != VideoPlatform.Bilibili.name || aliases.page != 1) return key
        val alternateId = when (identity.components.firstOrNull()) {
            aliases.bv -> aliases.bv + "_p1"
            aliases.bv + "_p1" -> aliases.bv
            else -> return key
        }
        // The old extractor's p=1 spelling can differ while every byte-level identity field matches.
        val alternate = audioCacheKey(source.copy(cacheIdentity =
            identity.copy(components = listOf(alternateId) + identity.components.drop(1))))
        if (preferred != null) return if (preferred == alternate) alternate else key
        val state = library.state.value
        if (state.tasks.any { it.source.key == key } || state.downloads.any { it.source.key == key }) return key
        return if (state.tasks.any { it.source.key == alternate } ||
            state.downloads.any { it.source.key == alternate } ||
            alternate in cache.sourceKeys(link.sourceId) && cache.hasBytes(alternate)
        ) alternate else key
    }

    suspend fun refresh(stream: NetworkStream): NetworkStream? {
        if (!stream.canRefresh) return null
        return resolve(stream.link?.originalUrl ?: stream.original.toString(), stream.cacheKey,
            fresh = true, forDownload = true).stream
    }

    fun discardFailedStream(stream: NetworkStream) {
        synchronized(resolvedInProcess) {
            resolvedInProcess.entries.removeAll {
                it.value.cacheKey == stream.cacheKey && it.value.source.uri == stream.source.uri
            }
        }
    }

    private suspend fun resolveOriginal(original: Uri): MediaSourceResolution {
        val platform = VideoPlatform.fromHost(original.normalizedHost())
        return withTimeoutOrNull(if (platform == null) 15_000 else 45_000) {
            withContext(Dispatchers.IO) { findSource(original) }
        } ?: MediaSourceResolution.Unavailable(Reason.Timeout)
    }

    private suspend fun findSource(original: Uri): MediaSourceResolution {
        for (resolver in resolvers) {
            val result = try {
                resolver.resolve(original)
            } catch (_: IOException) {
                return MediaSourceResolution.Unavailable(Reason.Connection)
            }
            if (result is MediaSourceResolution.Ready) {
                val stream = parseHttpsUri(result.source.uri.toString())
                val attribution = result.source.attribution
                val validAttribution = attribution == null || parseHttpsUri(attribution.page.toString()) != null
                val validHeaders = result.source.requestHeaders.all { (name, value) ->
                    name.lowercase(Locale.ROOT) in publicPlaybackHeaders && value.none { it.isISOControl() }
                }
                if (stream == null || !validAttribution || !validHeaders) {
                    return MediaSourceResolution.Unavailable(Reason.Unavailable)
                }
                return MediaSourceResolution.Ready(result.source.copy(uri = stream))
            }
            if (result != MediaSourceResolution.Unhandled) return result
        }
        return MediaSourceResolution.Unhandled
    }

    private val Reason.message: Int
        get() = when (this) {
            Reason.Connection -> R.string.network_resolver_connection
            Reason.Timeout -> R.string.network_resolver_timeout
            Reason.RateLimited -> R.string.network_rate_limited
            Reason.NoAudio -> R.string.network_no_audio_file
            Reason.Runtime -> R.string.network_resolver_runtime
            Reason.Unavailable -> R.string.network_source_unavailable
        }

    companion object {
        private var instance: NetworkSourceController? = null

        @Synchronized
        fun create(context: Context): NetworkSourceController = instance ?: NetworkSourceController(
            context.applicationContext, listOf(
                com.soundlayer.resolver.YtDlpResolver(context.applicationContext),
                WikimediaCommonsResolver,
                com.soundlayer.resolver.HttpsAudioSourceResolver,
            ),
        ).also { instance = it }
    }
}
