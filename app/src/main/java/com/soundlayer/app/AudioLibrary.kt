@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.soundlayer.app

import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.media3.common.StreamKey
import com.soundlayer.resolver.ResolvedMediaSource
import com.soundlayer.resolver.NormalizedSource
import com.soundlayer.resolver.UrlNormalizer
import com.soundlayer.resolver.parseHttpsUri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive

internal data class LibrarySource(
    val key: String,
    val link: String,
    val name: String,
    val artist: String? = null,
    val durationMs: Long = 0,
    val sourceId: String? = null,
)

private fun LibrarySource.videoId(): String? = sourceId ?: UrlNormalizer.parse(link)
    ?.takeIf { it.platform != null && !it.shortLink }?.sourceId

internal data class DownloadedAudio(
    val source: LibrarySource,
    val bytes: Long,
    val modified: Long,
    val adaptive: Boolean = false,
    val streamKeys: List<StreamKey> = emptyList(),
    val reference: String? = null,
    val format: DownloadFormat? = null,
    val available: Boolean = true,
)

internal data class ImportRecord(val source: LibrarySource, val importedAt: Long)

internal enum class DownloadPhase(@StringRes val label: Int) {
    Queued(R.string.download_queued),
    Running(R.string.download_running),
    Paused(R.string.download_paused),
    Failed(R.string.download_failed),
    Cancelling(R.string.download_cancelling),
}

internal enum class DownloadProblem(@StringRes val label: Int) {
    Connection(R.string.download_connection),
    Timeout(R.string.download_timeout),
    RateLimited(R.string.network_rate_limited),
    Unavailable(R.string.network_source_unavailable),
    Expired(R.string.network_link_expired),
    Server(R.string.download_server),
    Storage(R.string.download_storage),
    Permission(R.string.download_permission),
    Space(R.string.download_space),
    InvalidAudio(R.string.download_invalid),
    Segmented(R.string.download_segmented),
    Changed(R.string.download_changed),
    Background(R.string.download_background_unavailable),
    Transfer(R.string.download_transfer_error),
}

internal data class AudioDownload(
    val source: LibrarySource,
    val phase: DownloadPhase = DownloadPhase.Queued,
    val bytes: Long = 0,
    val total: Long? = null,
    val speed: Long = 0,
    val problem: DownloadProblem? = null,
    val validator: String? = null,
    val bypassCache: Boolean = false,
    val destination: String? = null,
)

internal data class AudioLibraryState(
    val downloads: List<DownloadedAudio> = emptyList(),
    val tasks: List<AudioDownload> = emptyList(),
    val history: List<ImportRecord> = emptyList(),
) {
    val bytes get() = downloads.filter { it.available }.sumOf { it.bytes }

    fun download(source: LibrarySource) = downloads.firstOrNull { it.available && it.source.matches(source) }
    fun task(source: LibrarySource) = tasks.firstOrNull { it.source.key == source.key }
        ?: tasks.firstOrNull { it.source.matches(source) }
}

private fun LibrarySource.matches(other: LibrarySource): Boolean =
    key == other.key || videoId()?.let { it == other.videoId() } == true ||
        UrlNormalizer.parse(link)?.sourceId?.let { it == UrlNormalizer.parse(other.link)?.sourceId } == true

internal fun originalAudioLink(link: String): String? =
    parseHttpsUri(link)?.buildUpon()?.fragment(null)?.build()?.toString()

internal class AudioLibrary(context: Context) {
    private val preferences = context.getSharedPreferences("audio_library", Context.MODE_PRIVATE)
    val storage = DownloadStorage(context)
    internal val directory = File(context.noBackupFilesDir, "downloaded_audio")
    private val mutableState = MutableStateFlow(read())
    val state = mutableState.asStateFlow()

    fun file(key: String) = File(directory, "$key.audio")
    fun partial(key: String) = File(directory, "$key.part")

    fun exportFormat(audio: DownloadedAudio): DownloadFormat {
        if (!valid(audio)) {
            markMissing(audio)
            throw java.io.FileNotFoundException()
        }
        return audio.format ?: if (audio.adaptive) throw DownloadTransferException(DownloadProblem.Segmented)
            else downloadFormat(file(audio.source.key))
    }

    fun export(audio: DownloadedAudio?, destination: Uri) {
        if (audio == null) {
            storage.delete(destination.toString())
            throw java.io.FileNotFoundException()
        }
        val original = audio.reference?.toUri() ?: Uri.fromFile(file(audio.source.key))
        storage.export(original, destination, audio.bytes)
    }

    fun stream(
        audio: DownloadedAudio,
        original: Uri = UrlNormalizer.parse(audio.source.link)?.inputUrl?.toUri() ?: audio.source.link.toUri(),
    ): NetworkStream? {
        val source = audio.source
        val file = file(source.key)
        if (!valid(audio)) {
            markMissing(audio)
            return null
        }
        val link = UrlNormalizer.parse(source.link)
        val uri = if (audio.adaptive) (link?.normalizedUrl ?: source.link).toUri()
            else audio.reference?.toUri() ?: Uri.fromFile(file)
        return NetworkStream(original, ResolvedMediaSource(uri, source.name, source.artist),
            source.key, localFile = true, adaptiveFile = file.takeIf { audio.adaptive }, streamKeys = audio.streamKeys,
            link = link)
    }

    @Synchronized
    fun downloaded(original: Uri, key: String?): NetworkStream? {
        val state = state.value
        val link = originalAudioLink(original.toString())
        val record = state.downloads.firstOrNull {
            if (key != null) it.source.key == key else link != null && originalAudioLink(it.source.link) == link
        } ?: return null
        return stream(record, original)
    }

    @Synchronized
    fun downloaded(original: Uri, link: NormalizedSource, keys: Set<String>): NetworkStream? {
        val matches = state.value.downloads.filter {
            it.source.key in keys || it.source.videoId() == link.sourceId
        }.filter(::valid)
        return matches.singleOrNull()?.let { stream(it, original) }
    }

    @Synchronized
    fun recordImport(source: LibrarySource) {
        val state = state.value
        val id = source.videoId()
        fun matches(record: ImportRecord) = record.source.key == source.key ||
            (id != null && record.source.videoId() == id)
        val previous = state.history.firstOrNull(::matches)?.source
        val updated = source.copy(
            artist = source.artist ?: previous?.artist,
            durationMs = source.durationMs.takeIf { it > 0 } ?: previous?.durationMs ?: 0,
            sourceId = source.sourceId ?: previous?.sourceId,
        )
        save(state.copy(history = listOf(ImportRecord(updated, System.currentTimeMillis())) +
            state.history.filterNot(::matches)))
    }

    @Synchronized
    fun deleteHistory(key: String? = null) {
        val state = state.value
        save(state.copy(history = state.history.filter { key != null && it.source.key != key }))
    }

    @Synchronized
    fun updateTask(key: String, durable: Boolean = false, change: (AudioDownload?) -> AudioDownload?) {
        val state = state.value
        val current = state.tasks.firstOrNull { it.source.key == key }
        val next = change(current)
        if (next == current) return
        val tasks = when {
            next == null -> state.tasks.filterNot { it.source.key == key }
            current == null -> state.tasks + next
            else -> state.tasks.map { if (it.source.key == key) next else it }
        }
        save(state.copy(tasks = tasks), durable)
    }

    fun publish(task: AudioDownload, source: LibrarySource, staging: File, format: DownloadFormat,
        coroutine: CoroutineContext): Boolean {
        val key = task.source.key
        coroutine.ensureActive()
        val reference = try {
            storage.publish(key, staging, source.name, format, task.destination)
        } catch (error: IOException) {
            throw DownloadTransferException(
                if (storageError(error) == R.string.download_space) DownloadProblem.Space else DownloadProblem.Storage,
            )
        }
        val audio = DownloadedAudio(source, staging.length(), 0, reference = reference, format = format)
        var saved = false
        try {
            coroutine.ensureActive()
            saved = finish(key, audio)
            if (saved) staging.delete()
            return saved
        } finally {
            if (saved) storage.committed(key) else storage.abandon(key, reference)
        }
    }

    @Synchronized
    private fun finish(taskKey: String, audio: DownloadedAudio): Boolean {
        val state = state.value
        if (state.tasks.none { it.source.key == taskKey && it.phase == DownloadPhase.Running }) return false
        save(state.copy(downloads = listOf(audio) + state.downloads.filterNot {
            it.source.key == audio.source.key || (!it.available && it.source.matches(audio.source))
        },
            tasks = state.tasks.filterNot { it.source.key == taskKey }), durable = true)
        return true
    }

    @Synchronized
    fun completeLegacy(taskKey: String, source: LibrarySource, bytes: Long, streamKeys: List<StreamKey> = emptyList()): Boolean {
        val state = state.value
        if (state.tasks.none { it.source.key == taskKey && it.phase == DownloadPhase.Running }) return false
        val destination = file(source.key)
        val staging = partial(taskKey)
        val previous = state.downloads.firstOrNull { it.source.key == source.key }
        if (previous != null && valid(previous)) throw IOException("Audio is already downloaded")
        if (destination.exists() && !destination.deleteRecursively()) throw IOException("Cannot remove invalid audio file")
        if (!staging.renameTo(destination)) throw IOException("Cannot commit audio file")
        val audio = DownloadedAudio(source, bytes, destination.lastModified(), destination.isDirectory, streamKeys)
        try {
            save(state.copy(downloads = listOf(audio) + state.downloads.filterNot { it.source.key == source.key }, tasks =
                state.tasks.filterNot { it.source.key == taskKey }), durable = true)
        } catch (error: IOException) {
            destination.renameTo(staging)
            throw error
        }
        return true
    }

    @Synchronized
    fun deleteDownload(key: String): Boolean {
        val audio = state.value.downloads.firstOrNull { it.source.key == key } ?: return true
        val reference = audio.reference
        if (reference != null) {
            if (!storage.delete(reference) && !storage.missing(reference)) return false
        } else {
            val file = file(key)
            if (file.exists() && !file.deleteRecursively()) return false
        }
        invalidate(key)
        return true
    }

    @Synchronized
    private fun invalidate(key: String) {
        val state = state.value
        if (state.downloads.any { it.source.key == key }) {
            save(state.copy(downloads = state.downloads.filterNot { it.source.key == key }))
        }
    }

    @Synchronized
    private fun markMissing(audio: DownloadedAudio) {
        val current = state.value
        if (audio.available && audio in current.downloads) {
            mutableState.value = current.copy(downloads = current.downloads.map {
                if (it == audio) it.copy(available = false) else it
            })
        }
    }

    @Synchronized
    fun recover() {
        val state = state.value
        storage.recover(state.downloads)
        val downloads = state.downloads.map { it.copy(available = valid(it)) }
        val tasks = state.tasks.mapNotNull { task ->
            val key = task.source.key
            val staging = partial(key)
            if (task.phase == DownloadPhase.Cancelling) {
                if (staging.exists() && !staging.deleteRecursively()) return@mapNotNull task
                return@mapNotNull null
            }
            val orphan = file(key)
            if (downloads.none { it.source.key == key } && !staging.exists() && orphan.exists()) {
                orphan.renameTo(staging)
            }
            task.copy(bytes = storedBytes(staging), speed = 0,
                phase = if (task.phase == DownloadPhase.Running) DownloadPhase.Queued else task.phase)
        }
        val keep = downloads.filter { it.reference == null }.map { file(it.source.key).name }.toSet() +
            tasks.map { partial(it.source.key).name }
        directory.listFiles()?.filter { it.name !in keep }?.forEach { it.deleteRecursively() }
        save(state.copy(downloads = downloads, tasks = tasks))
    }

    @Synchronized
    fun reconcileDownloads() {
        val state = state.value
        val downloads = state.downloads.map { it.copy(available = valid(it)) }
        if (downloads != state.downloads) mutableState.value = state.copy(downloads = downloads)
    }

    fun migrateDownloads(materialize: (DownloadedAudio, File) -> File? = { _, _ -> null }): Int {
        var failures = 0
        if (storage.needsPermission(null)) return failures
        state.value.downloads.filter { it.reference == null && valid(it) }.forEach { audio ->
            val oldFile = file(audio.source.key)
            val staged = if (audio.adaptive) partial(audio.source.key).resolveSibling("${audio.source.key}.migration")
                else oldFile
            try {
                val input = if (audio.adaptive) materialize(audio, staged) ?: throw IOException() else oldFile
                val format = downloadFormat(input)
                val reference = storage.publish(audio.source.key, input, audio.source.name, format, null)
                var saved = false
                try {
                    saved = replaceMigrated(audio, reference, format, input.length())
                } finally {
                    if (saved) {
                        storage.committed(audio.source.key)
                        // A playback session may still have the original URI. Recovery removes this copy on next launch.
                    } else storage.abandon(audio.source.key, reference)
                }
            } catch (_: Exception) {
                failures++
            } finally {
                if (audio.adaptive) staged.delete()
            }
        }
        return failures
    }

    @Synchronized
    private fun replaceMigrated(audio: DownloadedAudio, reference: String, format: DownloadFormat, bytes: Long): Boolean {
        val current = state.value
        if (audio !in current.downloads) return false
        save(current.copy(downloads = current.downloads.map {
            if (it == audio) it.copy(reference = reference, bytes = bytes, format = format, adaptive = false,
                streamKeys = emptyList()) else it
        }), durable = true)
        return true
    }

    private fun valid(audio: DownloadedAudio): Boolean {
        audio.reference?.let { return audio.bytes > 0 && storage.available(it, audio.bytes) }
        val file = file(audio.source.key)
        if (audio.adaptive) return file.isDirectory && audio.bytes > 0 && storedBytes(file) == audio.bytes &&
            File(file, "cached_content_index.exi").isFile
        return file.isFile && audio.bytes > 0 && file.length() == audio.bytes && file.lastModified() == audio.modified
    }

    private fun save(state: AudioLibraryState, durable: Boolean = false) {
        val downloads = JSONArray(state.downloads.map { audio ->
            audio.source.encode().put("bytes", audio.bytes).put("modified", audio.modified)
                .put("adaptive", audio.adaptive)
                .put("reference", audio.reference).put("format", audio.format?.name)
                .put("streamKeys", JSONArray(audio.streamKeys.map {
                    JSONArray(listOf(it.periodIndex, it.groupIndex, it.streamIndex))
                }))
        })
        val tasks = JSONArray(state.tasks.map { task ->
            task.source.encode().put("phase", task.phase.name).put("bytes", task.bytes)
                .put("total", task.total).put("problem", task.problem?.name).put("validator", task.validator)
                .put("bypassCache", task.bypassCache)
                .put("destination", task.destination)
        })
        val history = JSONArray(state.history.map { it.source.encode().put("imported", it.importedAt) })
        val editor = preferences.edit()
            .putString("downloads", downloads.toString())
            .putString("tasks", tasks.toString())
            .putString("history", history.toString())
        if (durable) {
            if (!editor.commit()) throw IOException("Cannot persist audio library")
        } else editor.apply()
        mutableState.value = state
    }

    private fun read(): AudioLibraryState {
        fun <T> entries(name: String, decode: (JSONObject, LibrarySource) -> T?): List<T> {
            val data = runCatching { JSONArray(preferences.getString(name, "[]")) }.getOrNull() ?: return emptyList()
            return (0 until data.length()).mapNotNull { index ->
                val entry = data.optJSONObject(index) ?: return@mapNotNull null
                val key = entry.optString("key")
                val link = entry.optString("link")
                if (!key.matches(Regex("[0-9a-f]{64}")) ||
                    (originalAudioLink(link) == null && UrlNormalizer.parse(link) == null)
                ) return@mapNotNull null
                decode(entry, LibrarySource(key, link, entry.optString("name"),
                    entry.optString("artist").ifBlank { null }, entry.optLong("duration"),
                    entry.optString("sourceId").ifBlank { null }))
            }
        }
        return AudioLibraryState(
            downloads = entries("downloads") { entry, source ->
                val keys = entry.optJSONArray("streamKeys")?.let { array ->
                    (0 until array.length()).mapNotNull { array.optJSONArray(it) }.map {
                        StreamKey(it.optInt(0), it.optInt(1), it.optInt(2))
                    }
                }.orEmpty()
                DownloadedAudio(source, entry.optLong("bytes"), entry.optLong("modified"), entry.optBoolean("adaptive"), keys,
                    entry.optString("reference").ifBlank { null },
                    DownloadFormat.entries.firstOrNull { it.name == entry.optString("format") })
            },
            tasks = entries("tasks") { entry, source ->
                val phase = DownloadPhase.entries.firstOrNull { it.name == entry.optString("phase") }
                    ?: return@entries null
                AudioDownload(source, phase, entry.optLong("bytes"), entry.optLong("total").takeIf { it > 0 },
                    problem = DownloadProblem.entries.firstOrNull { it.name == entry.optString("problem") },
                    validator = entry.optString("validator").ifBlank { null }, bypassCache = entry.optBoolean("bypassCache"),
                    destination = entry.optString("destination").ifBlank { null })
            },
            history = entries("history") { entry, source -> ImportRecord(source, entry.optLong("imported")) }
                .sortedByDescending(ImportRecord::importedAt)
                .distinctBy { it.source.videoId() ?: it.source.key },
        )
    }

    private fun LibrarySource.encode() = JSONObject().put("key", key).put("link", link).put("name", name)
        .put("artist", artist).put("duration", durationMs).put("sourceId", sourceId)

    companion object {
        private var instance: AudioLibrary? = null

        @Synchronized
        fun get(context: Context): AudioLibrary = instance ?: AudioLibrary(context.applicationContext)
            .also { instance = it }
    }
}

internal fun storedBytes(file: File): Long =
    if (file.isDirectory) file.walkTopDown().filter { it.isFile && it.extension == "exo" }.sumOf(File::length)
    else file.length()
