package com.soundlayer.app

import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.StreamKey
import androidx.media3.datasource.DefaultHttpDataSource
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
import java.io.IOException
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
) {
    private val cache = AudioCacheManager.get(context)
    private val library = AudioLibrary.get(context)
    private val resolvedInProcess = Collections.synchronizedMap(object : LinkedHashMap<String, NetworkStream>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, NetworkStream>?) = size > 32
    })

    suspend fun resolve(input: String, preferredKey: String? = null, forDownload: Boolean = false,
        fresh: Boolean = false): SourceResolution {
        val original = parseHttpsUri(input) ?: return SourceResolution(error = R.string.network_invalid_link)
        val platformLink = VideoPlatform.fromHost(original.normalizedHost())?.let { PlatformLink(original, it) }
        val offline = !cache.hasNetwork
        val alias = originalAudioLink(input) ?: input
        val earlyCache = if (fresh) null else withContext(Dispatchers.IO) {
            val key = preferredKey ?: cache.keyFor(original)
            val downloaded = if (forDownload) null else library.downloaded(original, key)
            downloaded ?: cache.cachedProvider(original, allowPartial = offline, preferredKey = key)
                ?: resolvedInProcess[alias]?.takeIf { !offline && (key == null || it.cacheKey == key) }
        }
        val result = if (earlyCache == null) resolveOriginal(original) else null
        val stream = earlyCache ?: when (result) {
            is MediaSourceResolution.Ready -> NetworkStream(original, result.source)
            else -> if (fresh) null else withContext(Dispatchers.IO) {
                cache.cachedProvider(original, offline, preferredKey)
            }
        }
        if (stream != null) {
            if (!stream.cachedOnly && !stream.localFile) {
                cache.remember(original, stream.source)
                if (stream.canRefresh) resolvedInProcess[alias] = stream
            }
            return SourceResolution(stream = stream)
        }
        val error = (result as? MediaSourceResolution.Unavailable)?.reason?.message ?: R.string.network_invalid_link
        return SourceResolution(fallback = platformLink, error = error)
    }

    suspend fun refresh(stream: NetworkStream): NetworkStream? {
        if (!stream.canRefresh) return null
        val result = resolveOriginal(stream.original) as? MediaSourceResolution.Ready ?: return null
        cache.remember(stream.original, result.source)
        return NetworkStream(stream.original, result.source).also {
            originalAudioLink(stream.original.toString())?.let { alias -> resolvedInProcess[alias] = it }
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
