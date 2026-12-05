package com.soundlayer.resolver

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

class ShortLinkResolver(
    private val request: (URI) -> RedirectResponse = ::requestRedirect,
) {
    data class RedirectResponse(val status: Int, val location: String?)

    suspend fun resolve(link: NormalizedSource): NormalizedSource? = try {
        withTimeout(15_000) {
            runInterruptible(Dispatchers.IO) { follow(link) }
        }
    } catch (_: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw SocketTimeoutException()
    }

    private fun follow(link: NormalizedSource): NormalizedSource? {
        if (!link.shortLink) return link
        var current = link
        val visited = mutableSetOf<String>()
        repeat(5) {
            val uri = safeUri(current.normalizedUrl) ?: return null
            if (uri.scheme != "https" || uri.host !in UrlNormalizer.biliShortHosts ||
                !visited.add(current.normalizedUrl)
            ) return null
            val response = request(uri)
            if (response.status !in redirectStatuses) return null
            val location = response.location?.trim()?.takeIf(String::isNotEmpty) ?: return null
            val target = runCatching {
                if (location.startsWith('?')) URI(uri.toString().substringBefore('?') + location)
                else uri.resolve(location)
            }.getOrNull() ?: return null
            val destination = safeUri(target.toString()) ?: return null
            if (destination.scheme?.lowercase(Locale.ROOT) != "https" || destination.port !in setOf(-1, 443) ||
                destination.host.lowercase(Locale.ROOT) !in UrlNormalizer.biliShortHosts + UrlNormalizer.biliVideoHosts
            ) return null
            current = UrlNormalizer.parse(destination.toString()) ?: return null
            if (!current.shortLink) return UrlNormalizer.applyShortLinkPage(link, current)
        }
        return null
    }

    private companion object {
        val redirectStatuses = setOf(301, 302, 303, 307, 308)
    }
}

private fun requestRedirect(uri: URI): ShortLinkResolver.RedirectResponse {
    val connection = uri.toURL().openConnection() as HttpsURLConnection
    return try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 4_000
        connection.readTimeout = 4_000
        connection.setRequestProperty("User-Agent", mediaUserAgent)
        ShortLinkResolver.RedirectResponse(connection.responseCode, connection.getHeaderField("Location"))
    } finally {
        connection.disconnect()
    }
}
