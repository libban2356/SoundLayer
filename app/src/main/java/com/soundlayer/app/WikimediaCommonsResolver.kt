package com.soundlayer.app

import android.net.Uri
import android.text.Html
import androidx.core.net.toUri
import com.soundlayer.resolver.MediaAttribution
import com.soundlayer.resolver.MediaCacheIdentity
import com.soundlayer.resolver.MediaSourceResolution
import com.soundlayer.resolver.MediaSourceResolution.Reason
import com.soundlayer.resolver.MediaSourceResolver
import com.soundlayer.resolver.ResolvedMediaSource
import com.soundlayer.resolver.mediaUserAgent
import com.soundlayer.resolver.normalizedHost
import com.soundlayer.resolver.parseHttpsUri

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/** Resolves free audio published on Commons through MediaWiki's file metadata API. */
internal object WikimediaCommonsResolver : MediaSourceResolver {
    override suspend fun resolve(original: Uri): MediaSourceResolution {
        if (original.normalizedHost() != "commons.wikimedia.org") return MediaSourceResolution.Unhandled
        val title = original.path?.removePrefix("/wiki/")?.replace('_', ' ')
        if (title == null || !title.startsWith("File:", ignoreCase = true)) {
            return MediaSourceResolution.Unavailable(Reason.NoAudio)
        }
        val request = "https://commons.wikimedia.org/w/api.php".toUri().buildUpon()
            .appendQueryParameter("action", "query")
            .appendQueryParameter("format", "json")
            .appendQueryParameter("formatversion", "2")
            .appendQueryParameter("redirects", "1")
            .appendQueryParameter("titles", title)
            .appendQueryParameter("prop", "imageinfo")
            .appendQueryParameter("iiprop", "url|mediatype|extmetadata|sha1")
            .appendQueryParameter("iiextmetadatafilter", "ObjectName|Artist|LicenseShortName")
            .build()
        val connection = URL(request.toString()).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", mediaUserAgent)
            connection.setRequestProperty("Accept", "application/json")
            when (connection.responseCode) {
                HttpURLConnection.HTTP_OK -> Unit
                429 -> return MediaSourceResolution.Unavailable(Reason.RateLimited)
                in 500..599 -> return MediaSourceResolution.Unavailable(Reason.Connection)
                else -> return MediaSourceResolution.Unavailable(Reason.Unavailable)
            }
            val document = connection.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
            if (document.has("error")) return MediaSourceResolution.Unavailable(Reason.Unavailable)
            val page = document.optJSONObject("query")?.optJSONArray("pages")?.optJSONObject(0)
            val file = page?.optJSONArray("imageinfo")?.optJSONObject(0)
            if (file?.optString("mediatype") != "AUDIO") return MediaSourceResolution.Unavailable(Reason.NoAudio)
            val stream = parseHttpsUri(file.optString("url"))?.takeIf { it.normalizedHost() == "upload.wikimedia.org" }
                ?: return MediaSourceResolution.Unavailable(Reason.Unavailable)
            val metadata = file.optJSONObject("extmetadata")
            val license = metadata.text("LicenseShortName") ?: return MediaSourceResolution.Unavailable(Reason.Unavailable)
            return MediaSourceResolution.Ready(ResolvedMediaSource(
                uri = stream,
                title = metadata.text("ObjectName") ?: page.optString("title").substringAfter(':').substringBeforeLast('.'),
                artist = metadata.text("Artist"),
                attribution = MediaAttribution(original, license),
                cacheIdentity = file.optString("sha1").takeIf { it.isNotBlank() }?.let {
                    MediaCacheIdentity("commons", listOf(stream.toString(), it))
                },
            ))
        } catch (_: SocketTimeoutException) {
            return MediaSourceResolution.Unavailable(Reason.Timeout)
        } catch (_: IOException) {
            return MediaSourceResolution.Unavailable(Reason.Connection)
        } catch (_: JSONException) {
            return MediaSourceResolution.Unavailable(Reason.Unavailable)
        } finally {
            connection.disconnect()
        }
    }

    private fun JSONObject?.text(key: String): String? {
        val value = this?.optJSONObject(key)?.optString("value").orEmpty()
        return Html.fromHtml(value, Html.FROM_HTML_MODE_COMPACT).toString().trim().takeIf { it.isNotEmpty() }
    }
}
