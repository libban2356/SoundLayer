package com.soundlayer.resolver

import java.net.URI
import java.net.URLDecoder
import java.util.Locale

data class NormalizedSource(
    val originalUrl: String,
    val inputUrl: String,
    val normalizedUrl: String,
    val sourceId: String,
    val platform: VideoPlatform? = null,
    val startMs: Long? = null,
    val shortLink: Boolean = false,
)

object UrlNormalizer {
    private val youtubeHosts = setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be")
    internal val biliShortHosts = setOf("b23.tv", "bili2233.cn")
    internal val biliVideoHosts = setOf("bilibili.com", "www.bilibili.com", "m.bilibili.com")
    private val officialHosts = youtubeHosts + biliShortHosts + biliVideoHosts
    private val bareHosts = officialHosts.joinToString("|") { Regex.escape(it) }
    private val urlInText = Regex(
        """(?i)(?<![a-z0-9._@:/-])(?:[a-z][a-z0-9+.-]*://|(?:$bareHosts)/)[^\s\p{Z}\u200B\uFEFF<>"“”‘’【】《》，。！？；、]+""",
    )
    private val youtubeId = Regex("[A-Za-z0-9_-]{11}")
    internal val bvId = Regex("BV[A-Za-z0-9]{10}")
    private val avId = Regex("(?i:av)([0-9]+)")
    private val shortPath = Regex("/[A-Za-z0-9]+/?")
    private val clockTime = Regex("(?:(\\d+)h)?(?:(\\d+)m)?(?:(\\d+)s)?")
    private val pathVideo = Regex("/(?:shorts|live|embed)/([^/]+)")
    private val absoluteUrl = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")
    private val trailingPunctuation = setOf('.', ',', '!', ';', ':')
    private val bilibiliTracking = setOf(
        "spm_id_from", "spmid", "from_spmid", "vd_source", "share_source", "share_medium", "share_plat",
        "share_session_id", "share_tag", "share_from", "timestamp", "buvid", "plat_id", "unique_k",
        "mid", "up_id", "is_story_h5",
    )

    fun parse(input: String): NormalizedSource? {
        val text = input.trim { it.isWhitespace() || it == '\u200B' || it == '\uFEFF' }
        if (bilibiliId(text) != null) return parseUrl("https://www.bilibili.com/video/$text", input)
        val matches = urlInText.findAll(text).map { it.value }.distinct().take(2).toList()
        val token = matches.singleOrNull() ?: return null
        parseUrl(text, input)?.takeIf { token == text || it.platform == null }?.let { return it }
        return parseUrl(stripPunctuation(token), input)
    }

    internal fun applyShortLinkPage(short: NormalizedSource, target: NormalizedSource): NormalizedSource? {
        val shortUri = safeUri(short.normalizedUrl) ?: return null
        val page = query(shortUri)["p"]?.let { part(mapOf("p" to it)) ?: return null }
        val selected = if (page == null) target else {
            val uri = safeUri(target.normalizedUrl) ?: return null
            val extra = cleanBilibiliQuery(uri, keepPage = false)
            val suffix = if (extra.isEmpty()) "" else "&" + extra.substring(1)
            parse(target.normalizedUrl.substringBefore('?') + "?p=" + page + suffix) ?: return null
        }
        return selected.copy(originalUrl = short.originalUrl, inputUrl = short.inputUrl)
    }

    private fun parseUrl(text: String, original: String): NormalizedSource? {
        val explicitScheme = absoluteUrl.containsMatchIn(text)
        val withScheme = if (explicitScheme) text else "https://$text"
        val uri = safeUri(withScheme) ?: return null
        val host = uri.host.lowercase(Locale.ROOT).trimEnd('.')
        val https = uri.scheme.equals("https", ignoreCase = true)
        if (host !in officialHosts) {
            if (!https || !explicitScheme || VideoPlatform.fromHost(host) != null) return null
            val url = text.replaceRange(0, uri.scheme.length, "https")
            return NormalizedSource(original, url, url, "direct:${url.substringBefore('#')}")
        }
        if ((!https && !uri.scheme.equals("http", ignoreCase = true)) ||
            (uri.port != -1 && uri.port != if (https) 443 else 80)
        ) return null
        return when (host) {
            in youtubeHosts -> youtube(uri, host, original, withScheme)
            in biliVideoHosts -> bilibili(uri, original, withScheme)
            else -> {
                if (!shortPath.matches(uri.rawPath) || part(query(uri)) == null) return null
                val query = cleanBilibiliQuery(uri, keepPage = true)
                val url = "https://$host${uri.rawPath.trimEnd('/')}$query"
                NormalizedSource(original, withScheme, url, "short:$url", VideoPlatform.Bilibili, shortLink = true)
            }
        }
    }

    private fun youtube(uri: URI, host: String, original: String, input: String): NormalizedSource? {
        val path = uri.path.removeSuffix("/")
        val query = query(uri)
        val id = when {
            host == "youtu.be" -> path.removePrefix("/")
            path == "/watch" -> query["v"]?.distinct()?.singleOrNull()
            else -> pathVideo.matchEntire(path)?.groupValues?.get(1)
        }?.takeIf(youtubeId::matches) ?: return null
        val time = sequenceOf(query["t"]?.singleOrNull(), query["start"]?.singleOrNull(),
            uri.fragment?.takeIf { it.startsWith("t=") }?.substring(2)).mapNotNull(::timeMs).firstOrNull()
        return NormalizedSource(original, input, "https://www.youtube.com/watch?v=$id", "youtube:$id",
            VideoPlatform.YouTube, time)
    }

    private fun bilibili(uri: URI, original: String, input: String): NormalizedSource? {
        val path = uri.path.removeSuffix("/")
        val id = path.removePrefix("/video/").takeIf { path.startsWith("/video/") }
            ?.let(::bilibiliId) ?: return null
        val page = part(query(uri)) ?: return null
        val extra = cleanBilibiliQuery(uri, keepPage = false)
        val query = when {
            page == 1 -> extra
            extra.isEmpty() -> "?p=$page"
            else -> "?p=$page&${extra.substring(1)}"
        }
        return NormalizedSource(original, input, "https://www.bilibili.com/video/$id$query",
            "bilibili:$id:p$page$extra", VideoPlatform.Bilibili)
    }

    private fun bilibiliId(id: String): String? =
        if (bvId.matches(id)) id
        else avId.matchEntire(id)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0 }?.let { "av$it" }

    private fun part(query: Map<String, List<String>>): Int? {
        val values = query["p"] ?: return 1
        return values.map { it.toIntOrNull()?.takeIf { page -> page > 0 } }.distinct().singleOrNull()
    }

    private fun cleanBilibiliQuery(uri: URI, keepPage: Boolean): String =
        fields(uri).filter { field ->
            val name = decode(field.substringBefore('='))
            (keepPage || name != "p") && name !in bilibiliTracking && !name.startsWith("utm_")
        }.joinToString("&").let { if (it.isEmpty()) "" else "?$it" }

    private fun fields(uri: URI) = uri.rawQuery.orEmpty().split('&').filter(String::isNotEmpty)

    private fun query(uri: URI) = fields(uri).groupBy(
        { decode(it.substringBefore('=')) }, { decode(it.substringAfter('=', "")) },
    )

    private fun decode(text: String): String = URLDecoder.decode(text, "UTF-8")

    private fun timeMs(text: String?): Long? {
        if (text.isNullOrEmpty()) return null
        val maxSeconds = Long.MAX_VALUE / 1_000
        text.toLongOrNull()?.let { return it.takeIf { it in 0..maxSeconds }?.times(1_000) }
        val parts = clockTime.matchEntire(text)?.groupValues ?: return null
        var seconds = 0L
        for ((index, unit) in listOf(3_600, 60, 1).withIndex()) {
            val field = parts[index + 1].ifEmpty { "0" }.toLongOrNull() ?: return null
            if (field > (maxSeconds - seconds) / unit) return null
            seconds += field * unit
        }
        return seconds * 1_000
    }

    private fun stripPunctuation(value: String): String {
        var url = value
        while (url.isNotEmpty()) {
            val last = url.last()
            val open = when (last) { ')' -> '('; ']' -> '['; '}' -> '{'; else -> null }
            if (last !in trailingPunctuation &&
                (open == null || url.count { it == last } <= url.count { it == open })
            ) break
            url = url.dropLast(1)
        }
        return url
    }
}

internal fun safeUri(text: String): URI? = runCatching { URI(text) }.getOrNull()
    ?.takeIf { !it.host.isNullOrEmpty() && it.rawUserInfo == null && (it.port == -1 || it.port in 1..65535) }
