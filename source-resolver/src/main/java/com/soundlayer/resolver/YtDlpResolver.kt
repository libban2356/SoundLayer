package com.soundlayer.resolver

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import com.soundlayer.resolver.MediaSourceResolution.Reason
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.runInterruptible
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID

class YtDlpResolver(context: Context) : MediaSourceResolver {
    private val appContext = context.applicationContext

    override suspend fun resolve(original: Uri): MediaSourceResolution {
        val platform = VideoPlatform.fromHost(original.normalizedHost()) ?: return MediaSourceResolution.Unhandled
        val link = UrlNormalizer.parse(original.toString())
        if (link?.platform != platform || link.shortLink) return MediaSourceResolution.Unavailable(Reason.Unavailable)

        return runInterruptible {
            try {
                initializeRuntime(appContext)
            } catch (_: YoutubeDLException) {
                return@runInterruptible MediaSourceResolution.Unavailable(Reason.Runtime)
            } catch (_: IOException) {
                return@runInterruptible MediaSourceResolution.Unavailable(Reason.Runtime)
            }
            val request = YoutubeDLRequest(original.toString())
                .addOption("--ignore-config")
                .addOption("--no-playlist")
                .addOption("--playlist-items", "1")
                .addOption("--skip-download")
                .addOption("--socket-timeout", "8")
                .addOption("--retries", "0")
                .addOption("--extractor-retries", "0")
                .addOption("--format", "bestaudio[protocol=https][ext=m4a]/bestaudio[protocol=https][ext=webm]")
                .addOption("--dump-single-json")
            try {
                val response = YoutubeDL.execute(request, UUID.randomUUID().toString(), redirectErrorStream = false)
                readSource(JSONObject(response.out), platform)
            } catch (error: YoutubeDLException) {
                val message = error.message.orEmpty().lowercase(Locale.ROOT)
                val reason = when {
                    message.contains("cannot run program") -> Reason.Runtime
                    message.contains("http error 429") -> Reason.RateLimited
                    message.contains("timed out") -> Reason.Timeout
                    message.contains("connection refused") || message.contains("name or service not known") ||
                        message.contains("unable to download webpage") && !message.contains("http error") -> Reason.Connection
                    message.contains("requested format is not available") -> Reason.NoAudio
                    else -> Reason.Unavailable
                }
                MediaSourceResolution.Unavailable(reason)
            } catch (_: JSONException) {
                MediaSourceResolution.Unavailable(Reason.Unavailable)
            }
        }
    }

    private fun readSource(info: JSONObject, platform: VideoPlatform): MediaSourceResolution {
        val uri = parseHttpsUri(info.text("url").orEmpty())
        if (uri == null || info.optString("protocol") != "https" || info.optString("vcodec") != "none" ||
            info.text("acodec") in setOf(null, "none") || info.optBoolean("has_drm") ||
            info.optBoolean("is_live") || info.optString("live_status") in setOf("is_live", "is_upcoming", "post_live") ||
            info.has("entries")
        ) return MediaSourceResolution.Unavailable(Reason.NoAudio)

        val headers = info.optJSONObject("http_headers")
        val requestHeaders = buildMap {
            headers?.keys()?.forEach { name ->
                val key = name.lowercase(Locale.ROOT)
                val value = headers.text(name) ?: return@forEach
                if (key in publicPlaybackHeaders && value.none { it.isISOControl() }) {
                    put(key, value)
                }
            }
        }
        return MediaSourceResolution.Ready(ResolvedMediaSource(
            uri = uri,
            title = info.text("title"),
            artist = info.text("artist") ?: info.text("uploader") ?: info.text("channel"),
            requestHeaders = requestHeaders,
            cacheIdentity = cacheIdentity(info, uri, platform),
            videoAliases = if (platform == VideoPlatform.Bilibili) bilibiliAliases(info) else null,
            downloadChunkBytes = info.optJSONObject("downloader_options")?.optLong("http_chunk_size")
                ?.takeIf { platform == VideoPlatform.YouTube && it in 1L..(10L shl 20) },
            downloadContentLength = (uri.getQueryParameter("clen")?.toLongOrNull() ?: info.optLong("filesize"))
                .takeIf { it > 0 },
        ))
    }

    private fun bilibiliAliases(info: JSONObject): BilibiliVideoAliases? {
        val id = info.text("id") ?: return null
        val bv = id.substringBefore('_').takeIf(UrlNormalizer.bvId::matches) ?: return null
        val page = if (id == bv) 1 else id.removePrefix(bv + "_p").toIntOrNull() ?: return null
        val archive = info.optJSONArray("_old_archive_ids")
        val av = (0 until (archive?.length() ?: 0)).firstNotNullOfOrNull { index ->
            val value = archive?.optString(index)?.takeIf {
                it.startsWith("bilibili ") && it.endsWith("_part" + page)
            } ?: return@firstNotNullOfOrNull null
            value.removePrefix("bilibili ").substringBefore('_').toLongOrNull()?.takeIf { it > 0 }
        }
        return BilibiliVideoAliases(bv, av, page)
    }

    private fun cacheIdentity(info: JSONObject, uri: Uri, platform: VideoPlatform): MediaCacheIdentity? {
        val id = info.text("id") ?: return null
        val format = info.text("format_id") ?: return null
        val representation = listOf("ext", "acodec", "abr", "asr", "audio_channels", "language")
            .map { info.optString(it) }
        val version = when (platform) {
            VideoPlatform.YouTube -> listOf(
                uri.getQueryParameter("lmt").orEmpty(),
                (uri.getQueryParameter("clen") ?: info.optString("filesize")),
                uri.getQueryParameter("xtags").orEmpty(),
            )
            VideoPlatform.Bilibili -> listOf(
                uri.lastPathSegment.orEmpty(), // DASH audio filename contains the CID and representation.
                info.optString("filesize"),
            )
        }
        return MediaCacheIdentity(platform.name, listOf(id, format) + representation + version)
    }

    private fun JSONObject.text(key: String): String? = (opt(key) as? String)?.takeIf { it.isNotBlank() }

    private companion object {
        private const val payloadVersion = "2026.11.23"
        private var initialized = false

        @Synchronized
        fun initializeRuntime(context: Context) {
            if (initialized) return
            // The wrapper only extracts its raw resource when the executable is missing.
            val target = File(context.noBackupFilesDir, "youtubedl-android/yt-dlp/yt-dlp")
            val state = context.getSharedPreferences("yt_dlp_runtime", Context.MODE_PRIVATE)
            if (state.getString("payload", null) != payloadVersion || !target.isFile) {
                val file = AtomicFile(target)
                val output = file.startWrite()
                try {
                    context.resources.openRawResource(R.raw.ytdlp).use { it.copyTo(output) }
                    file.finishWrite(output)
                } catch (error: IOException) {
                    file.failWrite(output)
                    throw error
                }
                state.edit().putString("payload", payloadVersion).apply()
            }
            YoutubeDL.init(context)
            initialized = true
        }
    }
}
