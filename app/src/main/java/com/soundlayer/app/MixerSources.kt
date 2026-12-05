
package com.soundlayer.app

import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import androidx.core.content.edit
import androidx.core.net.toUri
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal sealed interface TrackSource {
    val typeLabel: Int

    enum class Sample(val resourceId: Int, val title: Int) : TrackSource {
        RAIN(R.raw.rain, R.string.rain),
        BROWN_NOISE(R.raw.brown_noise, R.string.brown_noise);

        override val typeLabel get() = R.string.built_in
    }

    data class Document(val uri: Uri) : TrackSource {
        override val typeLabel get() = R.string.local_audio
    }

    data class Network(val link: String, val preferredKey: String? = null) : TrackSource {
        override val typeLabel get() = R.string.network_title
    }
}

internal data class TrackConfig(
    val id: Long,
    val defaultName: String,
    val source: TrackSource,
    val volume: Float,
    val muted: Boolean = false,
    val customName: String? = null,
) {
    val name get() = customName ?: defaultName
    val gain get() = if (muted) 0f else volume
}

internal data class TrackState(
    val config: TrackConfig,
    val wantsPlayback: Boolean = false,
    val isPlaying: Boolean = false,
    val loading: Boolean = false,
    val resolving: Boolean = false,
    val network: NetworkAudioState? = null,
    val fallback: PlatformLink? = null,
    @StringRes val error: Int? = null,
) {
    val id get() = config.id
    val canPlay get() = config.source is TrackSource.Network || error == null
}

internal data class MixerState(
    val tracks: List<TrackState> = emptyList(),
    @StringRes val message: Int? = null,
) {
    val wantsPlayback get() = tracks.any { it.wantsPlayback }
    val notificationTrack get() = tracks.filter { it.wantsPlayback }
        .minWithOrNull(compareBy<TrackState> { it.config.source !is TrackSource.Network }.thenBy { it.id })
}

internal class MixerSourceStore(private val context: Context) {
    private val preferences = context.getSharedPreferences("mixer_sources", Context.MODE_PRIVATE)

    fun load(): List<TrackConfig> {
        val saved = preferences.getString("tracks", null)
        if (saved != null) {
            val entries = try { JSONArray(saved) } catch (_: JSONException) { null }
            if (entries != null) {
                return (0 until entries.length()).mapNotNull { index ->
                    entries.optJSONObject(index)?.let(::decode)
                }.distinctBy { it.id }
            }
        }
        val initial = TrackSource.Sample.entries.mapIndexed { index, sample ->
            TrackConfig(index.toLong(), context.getString(sample.title), sample, 0.25f)
        }
        val legacy = context.getSharedPreferences("network_audio", Context.MODE_PRIVATE)
        val link = legacy.getString("source_url", null) ?: legacy.getString("video_url", null)
        val migrated = if (link.isNullOrBlank()) initial else initial + TrackConfig(
            initial.size.toLong(), context.getString(R.string.network_audio), TrackSource.Network(link), 0.55f,
        )
        save(migrated)
        return migrated
    }

    fun save(tracks: List<TrackConfig>) {
        val entries = JSONArray()
        tracks.forEach { config ->
            val (type, location) = when (val source = config.source) {
                is TrackSource.Sample -> "sample" to source.name
                is TrackSource.Document -> "document" to source.uri.toString()
                is TrackSource.Network -> "network" to source.link
            }
            entries.put(JSONObject()
                .put("id", config.id)
                .put("type", type)
                .put("location", location)
                .put("sourceKey", (config.source as? TrackSource.Network)?.preferredKey)
                .put("name", config.defaultName)
                .put("customName", config.customName)
                .put("volume", config.volume.toDouble())
                .put("muted", config.muted))
        }
        preferences.edit { putString("tracks", entries.toString()) }
    }

    private fun decode(entry: JSONObject): TrackConfig? {
        val location = entry.optString("location")
        val source = when (entry.optString("type")) {
            "sample" -> TrackSource.Sample.entries.firstOrNull { it.name == location }
            "document" -> location.toUri().takeIf { it.scheme == "content" }?.let(TrackSource::Document)
            "network" -> location.takeIf { it.isNotBlank() }?.let {
                TrackSource.Network(it, entry.optString("sourceKey").ifBlank { null })
            }
            else -> null
        } ?: return null
        val id = entry.optLong("id", -1L).takeIf { it >= 0 } ?: return null
        return TrackConfig(id, entry.optString("name").ifBlank { context.getString(source.typeLabel) }, source,
            entry.optDouble("volume", 0.25).toFloat().coerceIn(0f, 1f), entry.optBoolean("muted"),
            entry.optString("customName").takeIf { it.isNotBlank() })
    }
}
