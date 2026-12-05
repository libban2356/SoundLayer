package com.soundlayer.app

import android.content.Context
import androidx.core.content.edit
import com.soundlayer.resolver.BilibiliVideoAliases
import com.soundlayer.resolver.NormalizedSource
import com.soundlayer.resolver.UrlNormalizer
import com.soundlayer.resolver.VideoPlatform

/** Stores confirmed link aliases without persisting stream URLs or changing byte representation keys. */
internal class SourceLinkIndex(context: Context, private val now: () -> Long = System::currentTimeMillis) {
    private val preferences = context.getSharedPreferences("network_source_links", Context.MODE_PRIVATE)

    fun canonical(source: NormalizedSource): NormalizedSource {
        if (source.platform != VideoPlatform.Bilibili || source.shortLink) return source
        val av = avId(source) ?: return source
        val bv = preferences.getString("video/$av", null) ?: return source
        return withVideo(source, bv) ?: source
    }

    fun confirmed(source: NormalizedSource, aliases: BilibiliVideoAliases?): NormalizedSource {
        if (source.platform != VideoPlatform.Bilibili || aliases == null || source.shortLink) return source
        val bv = withVideo(source, aliases.bv) ?: return source
        val av = aliases.av?.let { "av$it" } ?: avId(source)
        if (source.sourceId != bv.sourceId && (av == null || avId(source) != av)) return source
        if (bv.sourceId.substringBefore('?').substringAfterLast(":p").toIntOrNull() != aliases.page) return source
        if (av != null) preferences.edit { putString("video/$av", aliases.bv) }
        return bv
    }

    private fun avId(source: NormalizedSource): String? =
        source.sourceId.substringAfter("bilibili:").substringBefore(':').takeIf { it.startsWith("av") }

    private fun withVideo(source: NormalizedSource, id: String): NormalizedSource? {
        val suffix = source.normalizedUrl.substringAfter('?', "").let { if (it.isEmpty()) "" else "?$it" }
        return UrlNormalizer.parse("https://www.bilibili.com/video/$id$suffix")
            ?.copy(originalUrl = source.originalUrl, inputUrl = source.inputUrl)
    }

    fun shortTarget(source: NormalizedSource, allowExpired: Boolean = false): NormalizedSource? {
        val stamp = preferences.getLong("time/" + source.normalizedUrl, 0L)
        if (!allowExpired && now() - stamp !in 0 until SHORT_ALIAS_TTL_MS) return null
        val target = preferences.getString("short/" + source.normalizedUrl, null)?.let(UrlNormalizer::parse)
            ?.takeIf { !it.shortLink && it.platform == VideoPlatform.Bilibili } ?: return null
        return canonical(target.copy(originalUrl = source.originalUrl, inputUrl = source.inputUrl))
    }

    fun rememberShort(source: NormalizedSource, target: NormalizedSource) {
        preferences.edit {
            putString("short/" + source.normalizedUrl, target.normalizedUrl)
            putLong("time/" + source.normalizedUrl, now())
        }
    }

    companion object {
        private const val SHORT_ALIAS_TTL_MS = 7 * 24 * 60 * 60 * 1_000L
    }
}
