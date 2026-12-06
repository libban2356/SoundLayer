package com.soundlayer.resolver

import android.net.Uri
import java.net.URI
import java.util.Locale

/** A provider adapter. Called on an I/O dispatcher, in registration order. */
fun interface MediaSourceResolver {
    suspend fun resolve(original: Uri): MediaSourceResolution
}

sealed interface MediaSourceResolution {
    data object Unhandled : MediaSourceResolution
    data class Ready(val source: ResolvedMediaSource) : MediaSourceResolution
    data class Unavailable(val reason: Reason) : MediaSourceResolution

    enum class Reason { Connection, Timeout, RateLimited, NoAudio, Runtime, Unavailable }
}

/** A selected HTTPS audio stream. Headers must contain no credentials or signed URLs. */
data class ResolvedMediaSource(
    val uri: Uri,
    val title: String? = null,
    val artist: String? = null,
    val requestHeaders: Map<String, String> = emptyMap(),
    val attribution: MediaAttribution? = null,
    val cacheIdentity: MediaCacheIdentity? = null,
    val videoAliases: BilibiliVideoAliases? = null,
    val downloadChunkBytes: Long? = null,
    val downloadContentLength: Long? = null,
)

data class BilibiliVideoAliases(val bv: String, val av: Long?, val page: Int)

/** Stable components of the selected byte representation, in provider-defined order. */
data class MediaCacheIdentity(val provider: String, val components: List<String>)

data class MediaAttribution(val page: Uri, val license: String)

const val mediaUserAgent = "SoundLayer/0.1 (https://github.com/libban2356/SoundLayer)"

val publicPlaybackHeaders: Set<String> = setOf("accept", "accept-language", "origin", "referer", "user-agent")

fun parseHttpsUri(input: String): Uri? {
    val url = runCatching { URI(input.trim()) }.getOrNull() ?: return null
    if (!url.scheme.equals("https", ignoreCase = true) || url.host.isNullOrEmpty() || url.userInfo != null ||
        (url.port != -1 && url.port !in 1..65535)
    ) return null
    return Uri.parse(url.toASCIIString()).normalizeScheme()
}

enum class VideoPlatform(val label: String) {
    YouTube("YouTube"), Bilibili("Bilibili");

    companion object {
        fun fromHost(host: String): VideoPlatform? = when {
            host == "youtu.be" || host.isDomain("youtube.com") -> YouTube
            host in UrlNormalizer.biliShortHosts || host.isDomain("bilibili.com") -> Bilibili
            else -> null
        }
    }
}

fun Uri.normalizedHost() = host.orEmpty().lowercase(Locale.ROOT).trimEnd('.')

private fun String.isDomain(domain: String) = this == domain || endsWith(".$domain")

object HttpsAudioSourceResolver : MediaSourceResolver {
    override suspend fun resolve(original: Uri): MediaSourceResolution {
        val host = original.normalizedHost()
        if (VideoPlatform.fromHost(host) != null) return MediaSourceResolution.Unhandled
        if (host.isDomain("googlevideo.com") || host.isDomain("bilivideo.com") ||
            host.isDomain("bilivideo.cn") || host.isDomain("akamaized.net") && host.startsWith("upos-")
        ) return MediaSourceResolution.Unavailable(MediaSourceResolution.Reason.Unavailable)
        return MediaSourceResolution.Ready(ResolvedMediaSource(original))
    }
}
