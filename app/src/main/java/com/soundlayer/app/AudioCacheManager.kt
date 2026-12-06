package com.soundlayer.app

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.StatFs
import android.util.Log
import androidx.core.content.edit
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSink
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.SimpleCache
import com.soundlayer.resolver.MediaAttribution
import com.soundlayer.resolver.ResolvedMediaSource
import com.soundlayer.resolver.UrlNormalizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

internal data class AudioCacheSettings(
    val enabled: Boolean = true,
    val limit: Long? = DEFAULT_CACHE_LIMIT,
    val wifiOnly: Boolean = false,
)

internal const val MIB = 1024L * 1024
internal const val GIB = 1024 * MIB
internal const val DEFAULT_CACHE_LIMIT = 200 * MIB
internal val CACHE_LIMITS = listOf(50, 100, 200, 500, 1024, 2048, 5120).map { it * MIB }
internal const val CACHE_DISK_RESERVE = 256 * MIB
private const val TAG = "SoundLayerCache"

internal fun customCacheLimit(input: String, unit: Long): Long? {
    val digits = input.trim()
    if (!digits.all(Char::isDigit)) return null
    val amount = digits.toLongOrNull() ?: return null
    return if (amount in 1..Long.MAX_VALUE / unit) amount * unit else null
}

internal data class AudioCacheUsage(val bytes: Long, val protected: Boolean, val entries: List<AudioCacheEntry>)
internal data class AudioCacheRemoval(val removedBytes: Long, val deferred: Boolean)

internal fun audioCacheKey(source: ResolvedMediaSource): String {
    val identity = source.cacheIdentity
    return if (identity != null) digest(listOf("provider-v1", identity.provider) + identity.components)
    else digest(listOf("url-v1", source.uri.withoutFragment()))
}

private fun Uri.withoutFragment() = buildUpon().fragment(null).build().toString()

private fun digest(components: List<String>): String {
    val input = components.joinToString("") { "${it.length}:$it" }
    return MessageDigest.getInstance("SHA-256").digest(input.toByteArray()).joinToString("") { "%02x".format(it) }
}

internal data class AudioCacheEntry(
    val key: String,
    val title: String?,
    val bytes: Long,
    val complete: Boolean,
)

internal class CachedRepresentationChanged : IOException("Upstream audio no longer matches the cached resource")
private const val CONTENT_ETAG = "soundlayer.etag"

internal fun strongEtag(value: String?): String? =
    value?.takeIf { it.length >= 2 && it.startsWith('"') && it.endsWith('"') }

/** Owns the on-disk cache for the lifetime of the app process. Initialize and inspect it on I/O threads. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class AudioCacheManager(
    private val context: Application,
    private val usableSpace: (File) -> Long = { StatFs(it.path).availableBytes },
) {
    private val preferences = context.getSharedPreferences("audio_cache_settings", Context.MODE_PRIVATE)
    private val catalog = context.getSharedPreferences("audio_cache_catalog", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableSettings = MutableStateFlow(AudioCacheSettings(
        preferences.getBoolean("enabled", true),
        if (preferences.getBoolean("unlimited", false)) null
        else preferences.getLong("limit", DEFAULT_CACHE_LIMIT).takeIf { it > 0 } ?: DEFAULT_CACHE_LIMIT,
        preferences.getBoolean("wifi", false),
    ))
    val settings = mutableSettings.asStateFlow()
    private val mutableDiskRevision = MutableStateFlow(0L)
    val diskRevision = mutableDiskRevision.asStateFlow()
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val hasNetwork: Boolean get() = connectivity.activeNetwork != null
    @Volatile private var wifi = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }

        override fun onLost(network: Network) {
            wifi = false
        }
    }

    init {
        connectivity.registerDefaultNetworkCallback(networkCallback)
    }

    // Created in a loader thread (or a settings I/O operation), never on the player's UI looper.
    private val storageHolder = lazy { createStorage() }
    private val storage by storageHolder

    private fun createStorage(): Storage? {
        var cache: SimpleCache? = null
        val database = StandaloneDatabaseProvider(context)
        try {
            val directory = File(context.noBackupFilesDir, "streaming_audio")
            val evictor = AdjustableLru(settings.value.limit) { mutableDiskRevision.value += 1 }
            cache = SimpleCache(directory, evictor, database)
            cache.checkInitialization()
            synchronized(cache) { evictor.resize(cache, settings.value.limit) }
            return Storage(cache, evictor, database, { usableSpace(context.noBackupFilesDir) }) {
                mutableDiskRevision.value += 1
            }
        } catch (error: Exception) {
            Log.w(TAG, "Cannot open audio cache", error)
            cache?.release()
            database.close()
            return null
        }
    }

    /** Release an isolated cache owner once all its data sources have been closed. */
    suspend fun close() = withContext(Dispatchers.IO) {
        connectivity.unregisterNetworkCallback(networkCallback)
        scope.coroutineContext[Job]?.cancelAndJoin()
        if (storageHolder.isInitialized()) storage?.let {
            it.disk.release()
            it.database.close()
        }
    }

    @Synchronized
    fun update(transform: (AudioCacheSettings) -> AudioCacheSettings) = update(transform(settings.value))

    @Synchronized
    fun update(settings: AudioCacheSettings) {
        require(settings.limit == null || settings.limit > 0)
        val resize = settings.limit != this.settings.value.limit
        preferences.edit {
            putBoolean("enabled", settings.enabled)
            putBoolean("unlimited", settings.limit == null)
            settings.limit?.let { putLong("limit", it) }
            putBoolean("wifi", settings.wifiOnly)
        }
        mutableSettings.value = settings
        if (resize) scope.launch {
            try {
                applyLimit()
            } catch (error: Exception) {
                Log.w(TAG, "Cannot resize audio cache", error)
            }
        }
    }

    suspend fun applyLimit() = withContext(Dispatchers.IO) {
        storage?.let { synchronized(it.disk) { it.evictor.resize(it.disk, settings.value.limit) } }
    }

    fun allowExtraBuffer() = !settings.value.wifiOnly || wifi

    suspend fun entries(): List<AudioCacheEntry> = usage(includeEntries = true).entries

    suspend fun usage(includeEntries: Boolean = false): AudioCacheUsage = withContext(Dispatchers.IO) {
        val current = storage ?: throw IOException("Audio cache unavailable")
        val disk = current.disk
        synchronized(disk) {
            val entries = if (includeEntries) disk.keys.groupBy { it.substringBefore('/') }
                .mapNotNull { (key, resources) ->
                    val bytes = resources.sumOf { disk.getCachedBytes(it, 0, C.LENGTH_UNSET.toLong()) }
                    if (bytes == 0L) null else AudioCacheEntry(
                        key, descriptor(key)?.optString("title")?.ifEmpty { null },
                        bytes, resources.size == 1 && resources.single() == key && complete(disk, key),
                    )
                }.sortedByDescending { it.bytes } else emptyList()
            AudioCacheUsage(disk.cacheSpace, current.hasProtectedFragments, entries)
        }
    }

    suspend fun remove(key: String? = null): AudioCacheRemoval = withContext(Dispatchers.IO) {
        storage?.remove(key) ?: throw IOException("Audio cache unavailable")
        // Keep source labels and aliases. A still-open player can cache new bytes after the clear.
    }

    suspend fun hasBytes(key: String): Boolean = withContext(Dispatchers.IO) {
        val disk = storage?.disk ?: return@withContext false
        disk.keys.any { it.substringBefore('/') == key && disk.getCachedSpans(it).isNotEmpty() }
    }

    @Synchronized
    fun remember(
        original: Uri,
        source: ResolvedMediaSource,
        sourceId: String? = null,
        key: String = audioCacheKey(source),
    ) {
        val title = source.title ?: source.uri.lastPathSegment?.takeIf {
            source.uri.encodedQuery == null && it.substringAfterLast('.', "").lowercase() in
                setOf("mp3", "m4a", "aac", "flac", "ogg", "opus", "wav", "webm", "m3u8", "mpd")
        } ?: source.uri.host?.let { "$it · ${key.take(8)}" }
        val record = JSONObject().put("title", title).put("artist", source.artist)
            .put("license", source.attribution?.license).put("original", original.toString())
            .put("accessed", System.currentTimeMillis())
            .put("segmented", source.uri.lastPathSegment?.substringAfterLast('.')?.lowercase() in setOf("m3u8", "mpd"))
        catalog.edit {
            putString("entry/$key", record.toString())
            putString(alias(original), key)
        }
        rememberSourceKey(sourceId, key)
    }

    @Synchronized
    fun rememberSourceKey(sourceId: String?, key: String) {
        if (sourceId == null || sourceId.startsWith("direct:") || sourceId.startsWith("short:")) return
        val index = sourceAlias(sourceId)
        val keys = catalog.getStringSet(index, emptySet()).orEmpty()
        if (key !in keys) catalog.edit { putStringSet(index, keys + key) }
    }

    @Synchronized
    fun sourceKeys(sourceId: String): Set<String> {
        if (!catalog.getBoolean("source-index-v1", false)) {
            val aliases = catalog.all.asSequence().mapNotNull { (entry, raw) ->
                if (!entry.startsWith("entry/") || raw !is String) return@mapNotNull null
                val url = runCatching { JSONObject(raw).optString("original") }.getOrNull() ?: return@mapNotNull null
                val link = UrlNormalizer.parse(url) ?: return@mapNotNull null
                if (link.platform == null || link.shortLink) return@mapNotNull null
                sourceAlias(link.sourceId) to entry.removePrefix("entry/")
            }.groupBy({ it.first }, { it.second })
            catalog.edit {
                aliases.forEach { (alias, keys) ->
                    putStringSet(alias, catalog.getStringSet(alias, emptySet()).orEmpty() + keys)
                }
                putBoolean("source-index-v1", true)
            }
        }
        return catalog.getStringSet(sourceAlias(sourceId), emptySet()).orEmpty().toSet()
    }

    private fun sourceAlias(sourceId: String) = "source/" + digest(listOf(sourceId))

    /** Reopen a provider asset by its original page, without persisting its temporary stream URL. */
    fun keyFor(original: Uri): String? = catalog.getString(alias(original), null)
        ?: audioCacheKey(ResolvedMediaSource(original)).takeIf { descriptor(it) != null }

    fun rememberLink(original: Uri, key: String) {
        if (catalog.getString(alias(original), null) != key) catalog.edit { putString(alias(original), key) }
    }

    fun titleFor(key: String): String? = descriptor(key)?.optString("title")?.ifBlank { null }

    fun cachedProvider(original: Uri, allowPartial: Boolean, preferredKey: String? = null): NetworkStream? {
        val key = preferredKey ?: keyFor(original) ?: return null
        val disk = storage?.disk ?: return null
        val record = descriptor(key) ?: return null
        if (record.optBoolean("segmented")) return null
        if (allowPartial) {
            if (disk.getCachedBytes(key, 0, C.LENGTH_UNSET.toLong()) == 0L) return null
        } else if (!complete(disk, key)) return null
        catalog.edit { putString("entry/$key", record.put("accessed", System.currentTimeMillis()).toString()) }
        val source = ResolvedMediaSource(
            uri = original,
            title = record.optString("title").ifEmpty { null },
            artist = record.optString("artist").ifEmpty { null },
            attribution = record.optString("license").takeIf { it.isNotEmpty() }
                ?.let { MediaAttribution(original, it) },
        )
        return NetworkStream(original, source, key, cachedOnly = true)
    }

    private fun alias(original: Uri) = "original/${digest(listOf(original.withoutFragment()))}"

    private fun descriptor(key: String): JSONObject? =
        catalog.getString("entry/$key", null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun complete(disk: SimpleCache, key: String): Boolean {
        val length = ContentMetadata.getContentLength(disk.getContentMetadata(key))
        return length > 0 && disk.isCached(key, 0, length)
    }

    fun contentLength(key: String): Long? = storage?.disk?.let {
        ContentMetadata.getContentLength(it.getContentMetadata(key)).takeIf { length -> length > 0 }
    }

    fun etagFor(key: String): String? = storage?.disk?.getContentMetadata(key)?.get(CONTENT_ETAG, null as String?)

    fun hasCompleteAudio(key: String): Boolean = storage?.disk?.let { complete(it, key) } == true

    fun downloadSource(key: String, upstream: DataSource.Factory?, segmented: Boolean = false): DataSource {
        val current = storage
        if (current == null && upstream != null) return upstream.createDataSource()
        return CachePlaybackDataSource(current, key, segmented, upstream, readOnlyDownload = true)
    }

    fun <T> protectDownload(key: String, transfer: () -> T): T {
        val current = storage ?: return transfer()
        synchronized(current.disk) { current.evictor.retainGroup(key) }
        try {
            return transfer()
        } finally {
            synchronized(current.disk) { current.evictor.releaseGroup(current.disk, key) }
        }
    }

    fun manifestSource(key: String, http: DataSource.Factory, preferCache: Boolean = false): DataSource {
        val network = http.createDataSource()
        return object : DataSource {
            private val listeners = mutableListOf<TransferListener>()
            private var active: DataSource? = null

            private fun cached(spec: DataSpec): DataSource? {
                val disk = storage ?: return null
                val manifestKey = segmentKey("$key/manifest", spec.uri)
                if (!complete(disk.disk, manifestKey)) return null
                return disk.readingSource(cacheKey = { manifestKey })
                    .also { source -> listeners.forEach(source::addTransferListener) }
            }

            override fun open(dataSpec: DataSpec): Long {
                val initial = if (hasNetwork && !preferCache) network else cached(dataSpec) ?: network
                active = initial
                return try {
                    initial.open(dataSpec)
                } catch (error: DataSourceException) {
                    if (initial != network || error.reason !in setOf(
                            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                        )
                    ) throw error
                    // A VPN or captive network may be active when the origin is unreachable.
                    val local = cached(dataSpec) ?: throw error
                    runCatching { initial.close() }
                    active = local
                    local.open(dataSpec)
                }
            }

            override fun addTransferListener(transferListener: TransferListener) {
                if (transferListener in listeners) return
                listeners.add(transferListener)
                network.addTransferListener(transferListener)
                active?.takeUnless { it == network }?.addTransferListener(transferListener)
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int) =
                checkNotNull(active).read(buffer, offset, length)

            override fun getUri() = active?.uri
            override fun getResponseHeaders() = active?.responseHeaders.orEmpty()
            override fun close() {
                val source = active
                active = null
                source?.close()
            }
        }
    }

    fun storeManifest(key: String, uri: Uri, bytes: ByteArray) {
        if (!settings.value.enabled || !hasNetwork) return
        val disk = storage ?: return
        val group = "$key/manifest"
        val manifestKey = segmentKey(group, uri)
        try {
            synchronized(disk.disk) {
                if (disk.isProtected(manifestKey) || !disk.canStartFile(bytes.size.toLong())) return
                disk.disk.removeResource(manifestKey)
                val source = CacheDataSource.Factory().setCache(disk.cache)
                    .setCacheKeyFactory { manifestKey }
                    .setUpstreamDataSourceFactory { ByteArrayDataSource(bytes) }
                    .createDataSource()
                CacheWriter(source, DataSpec(uri), null, null).cache()
            }
        } catch (error: IOException) {
            Log.w(TAG, "Cannot cache media manifest (${error.javaClass.simpleName})")
        }
    }

    private fun segmentKey(key: String, uri: Uri) = "$key/${digest(listOf(uri.withoutFragment()))}"

    fun factory(key: String, segmented: Boolean, upstream: DataSource.Factory?): DataSource.Factory =
        DataSource.Factory {
            val cache = storage
            if (cache == null && upstream != null) upstream.createDataSource()
            else CachePlaybackDataSource(cache, key, segmented, upstream)
        }

    private inner class CachePlaybackDataSource(
        private val storage: Storage?,
        private val key: String,
        private val segmented: Boolean,
        private val upstream: DataSource.Factory?,
        private val readOnlyDownload: Boolean = false,
    ) : DataSource {
        private val listeners = mutableListOf<TransferListener>()
        private fun create(write: Boolean) = storage?.let {
            it.readingSource(
                cacheKey = { spec -> if (segmented) segmentKey(key, spec.uri) else key },
                upstream = upstream?.let { upstreamFactory ->
                    DataSource.Factory {
                        val http = upstreamFactory.createDataSource()
                        if (segmented || http !is DefaultHttpDataSource) http
                        else checkHttpRepresentation(http, it.disk, key)
                    }
                },
                flags = CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR or
                    if (write && segmented) CacheDataSource.FLAG_BLOCK_ON_CACHE else 0,
                sink = if (write) DataSink.Factory { streamingSink(it.cache) } else null,
            )
        }

        private fun streamingSink(cache: Cache): DataSink {
            val sink = CacheDataSink.Factory().setCache(cache)
                .setFragmentSize(MIB).setBufferSize(0).createDataSink()
            return object : DataSink {
                private var writing = false

                override fun open(dataSpec: DataSpec) {
                    writing = settings.value.enabled
                    if (writing) writeSafely { sink.open(dataSpec) }
                }

                override fun write(buffer: ByteArray, offset: Int, length: Int) {
                    if (!writing) return
                    if (settings.value.enabled) writeSafely { sink.write(buffer, offset, length) } else close()
                }

                override fun close() {
                    if (!writing) return
                    writing = false
                    writeSafely { sink.close() }
                }

                private inline fun writeSafely(operation: () -> Unit) {
                    try {
                        operation()
                    } catch (error: IOException) {
                        writing = false
                        try {
                            sink.close()
                        } catch (_: IOException) {
                            // The reader still needs the upstream bytes if a write fails.
                        }
                        Log.w(TAG, "Cannot write audio cache (${error.javaClass.simpleName})")
                    }
                }
            }
        }
        private val dataSource by lazy { create(write = true) }
        private val readOnly by lazy { create(write = false) }
        private val attached = mutableSetOf<DataSource>()
        private var active: DataSource? = null

        override fun addTransferListener(transferListener: TransferListener) {
            if (transferListener in listeners) return
            listeners.add(transferListener)
            attached.forEach { it.addTransferListener(transferListener) }
        }

        override fun open(dataSpec: DataSpec): Long {
            val next = (if (settings.value.enabled && upstream != null && !readOnlyDownload) dataSource else readOnly)
                ?: throw IOException("Audio cache unavailable")
            if (attached.add(next)) listeners.forEach(next::addTransferListener)
            active = next
            return next.open(dataSpec.buildUpon()
                .setFlags(dataSpec.flags or DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                .build())
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int) = checkNotNull(active).read(buffer, offset, length)
        override fun getUri() = active?.uri
        override fun getResponseHeaders() = active?.responseHeaders.orEmpty()
        override fun close() {
            val source = active
            active = null
            source?.close()
        }
    }

    private fun checkHttpRepresentation(http: DefaultHttpDataSource, disk: SimpleCache, key: String): DataSource =
        object : DataSource by http {
            private fun verify(headers: Map<String, List<String>>, status: Int) {
                fun header(name: String) = headers.entries.firstOrNull { it.key.equals(name, true) }?.value?.firstOrNull()
                val total = header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                    ?: if (status == 200 && header("Content-Encoding").let { it == null || it.equals("identity", true) }) {
                        header("Content-Length")?.toLongOrNull()
                    } else null
                val length = total?.takeIf { it >= 0 }
                val tag = strongEtag(header("ETag"))
                synchronized(disk) {
                    val current = disk.getContentMetadata(key)
                    val cachedLength = ContentMetadata.getContentLength(current)
                    val cachedTag = current.get(CONTENT_ETAG, null as String?)
                    if ((length != null && cachedLength >= 0 && length != cachedLength) ||
                        (tag != null && cachedTag != null && tag != cachedTag)) {
                        throw CachedRepresentationChanged()
                    }
                    if (status != 416 && settings.value.enabled &&
                        ((length != null && cachedLength < 0) || (tag != null && cachedTag == null))) {
                        // A bounded Range response can reveal the whole length before the tail is cached.
                        val metadata = ContentMetadataMutations()
                        if (length != null) ContentMetadataMutations.setContentLength(metadata, length)
                        if (tag != null) metadata.set(CONTENT_ETAG, tag)
                        try {
                            disk.applyContentMetadataMutations(key, metadata)
                        } catch (error: Cache.CacheException) {
                            Log.w(TAG, "Cannot record audio length (${error.javaClass.simpleName})")
                        }
                    }
                }
            }

            override fun open(dataSpec: DataSpec): Long {
                val length = try {
                    http.open(dataSpec)
                } catch (error: InvalidResponseCodeException) {
                    if (error.responseCode == 416) verify(error.headerFields, error.responseCode)
                    throw error
                }
                verify(http.responseHeaders, http.responseCode)
                return length
            }
        }

    private class Storage(
        val disk: SimpleCache,
        val evictor: AdjustableLru,
        val database: StandaloneDatabaseProvider,
        private val usableSpace: () -> Long,
        private val changed: () -> Unit,
    ) {
        private data class Pending(
            val key: String,
            val position: Long,
            val target: File,
            val reservedBytes: Long,
            var discarded: Boolean = false,
        )

        private val pendingFiles = mutableMapOf<File, Pending>()
        val hasProtectedFragments get() = pendingFiles.isNotEmpty() || evictor.hasReaders || evictor.hasDownloads

        fun isProtected(key: String) = pendingFiles.values.any { it.key == key } || evictor.hasReader(key)

        fun canStartFile(length: Long): Boolean {
            val reserved = pendingFiles.values.sumOf { it.reservedBytes }
            return usableSpace() - CACHE_DISK_RESERVE - reserved >= length
        }

        val cache: Cache = object : Cache by disk {
            override fun startFile(key: String, position: Long, length: Long): File = synchronized(disk) {
                val reserved = if (length == C.LENGTH_UNSET.toLong()) MIB else length
                if (!canStartFile(reserved)) throw Cache.CacheException("Insufficient space for audio cache")
                val target = disk.startFile(key, position, length)
                File(target.path + ".part").also {
                    pendingFiles[it] = Pending(key, position, target, reserved)
                    changed()
                }
            }

            override fun commitFile(file: File, length: Long) {
                synchronized(disk) {
                    val pending = pendingFiles.remove(file) ?: return
                    changed()
                    if (pending.discarded || length == 0L || file.length() != length) {
                        file.delete()
                        return
                    }
                    if (!file.renameTo(pending.target)) {
                        file.delete()
                        throw Cache.CacheException("Cannot commit audio cache fragment")
                    }
                    try {
                        disk.commitFile(pending.target, length)
                    } catch (error: Cache.CacheException) {
                        if (disk.getCachedSpans(pending.key).none { it.file == pending.target }) {
                            pending.target.delete()
                        }
                        throw error
                    }
                }
            }

            override fun releaseHoleSpan(holeSpan: CacheSpan) = synchronized(disk) {
                val removed = pendingFiles.entries.removeAll { (file, pending) ->
                    val sameHole = pending.key == holeSpan.key && pending.position >= holeSpan.position &&
                        (holeSpan.isOpenEnded || pending.position - holeSpan.position < holeSpan.length)
                    if (sameHole) file.delete()
                    sameHole
                }
                disk.releaseHoleSpan(holeSpan)
                if (removed) changed()
            }

            override fun applyContentMetadataMutations(key: String, mutations: ContentMetadataMutations) {
                // Redirects may contain credentials and must never be written into the cache index.
                ContentMetadataMutations.setRedirectedUri(mutations, null)
                disk.applyContentMetadataMutations(key, mutations)
            }
        }

        fun readingSource(
            cacheKey: (DataSpec) -> String,
            upstream: DataSource.Factory? = null,
            flags: Int = 0,
            sink: DataSink.Factory? = null,
        ): DataSource {
            val lease = ReadLease()
            val source = CacheDataSource.Factory().setCache(lease).setCacheReadDataSourceFactory {
                val reader = FileDataSource()
                object : DataSource by reader {
                    override fun close() {
                        try {
                            reader.close()
                        } finally {
                            lease.releaseSelection()
                        }
                    }
                }
            }.setCacheKeyFactory { cacheKey(it) }
                .setUpstreamDataSourceFactory(upstream)
                .setCacheWriteDataSinkFactory(sink)
                .setFlags(flags)
                .createDataSource()
            return object : DataSource by source {
                override fun close() {
                    try {
                        source.close()
                    } finally {
                        // Also releases a selection if closing the previous upstream failed.
                        lease.releaseSelection()
                    }
                }
            }
        }

        /** SimpleCache locks holes. Pin the selected file while still under the same cache monitor. */
        private inner class ReadLease : Cache by cache {
            private var selected: CacheSpan? = null

            override fun startReadWrite(key: String, position: Long, length: Long): CacheSpan =
                synchronized(disk) { disk.startReadWrite(key, position, length).also(::select) }

            override fun startReadWriteNonBlocking(key: String, position: Long, length: Long): CacheSpan? =
                synchronized(disk) { disk.startReadWriteNonBlocking(key, position, length)?.also(::select) }

            private fun select(span: CacheSpan) {
                if (span.isCached) {
                    check(selected == null)
                    selected = span
                    evictor.pin(span)
                }
            }

            fun releaseSelection() = synchronized(disk) {
                selected?.let { evictor.unpin(disk, it) }
                selected = null
            }
        }

        fun remove(group: String?): AudioCacheRemoval = synchronized(disk) {
            fun matches(key: String) = group == null || key.substringBefore('/') == group
            var deferred = false
            pendingFiles.values.filter { matches(it.key) }.forEach {
                // Keep its open file intact and suppress only this fragment's eventual commit.
                it.discarded = true
                deferred = true
            }
            var released = 0L
            disk.keys.filter(::matches).forEach { key ->
                disk.getCachedSpans(key).forEach { span ->
                    if (evictor.deferIfPinned(span)) {
                        deferred = true
                    } else {
                        val file = checkNotNull(span.file)
                        val bytes = file.length()
                        disk.removeSpan(span)
                        if (!file.exists()) released += bytes
                    }
                }
            }
            AudioCacheRemoval(released, deferred)
        }
    }

    /** All callbacks, limits and read leases share SimpleCache's monitor. */
    private class AdjustableLru(private var limit: Long?, private val changed: () -> Unit) : CacheEvictor {
        private data class Fragment(val key: String, val position: Long)

        private val order = sortedSetOf(compareBy(CacheSpan::lastTouchTimestamp, CacheSpan::key, CacheSpan::position))
        private val readers = mutableMapOf<Fragment, Int>()
        private val deferred = mutableSetOf<Fragment>()
        private val downloadGroups = mutableMapOf<String, Int>()
        private var initialized = false
        val hasReaders get() = readers.isNotEmpty()
        val hasDownloads get() = downloadGroups.isNotEmpty()
        fun hasReader(key: String) = readers.keys.any { it.key == key }
        fun groupRetained(key: String) = key.substringBefore('/') in downloadGroups

        fun retainGroup(key: String) {
            downloadGroups[key] = (downloadGroups[key] ?: 0) + 1
            changed()
        }

        fun releaseGroup(cache: SimpleCache, key: String) {
            val remaining = downloadGroups.getValue(key) - 1
            if (remaining == 0) downloadGroups.remove(key) else downloadGroups[key] = remaining
            if (remaining == 0) {
                deferred.filter { it.key.substringBefore('/') == key && it !in readers }.forEach { fragment ->
                    cache.getCachedSpans(fragment.key).firstOrNull { it.position == fragment.position }
                        ?.let(cache::removeSpan)
                }
            }
            trim(cache)
            changed()
        }

        private fun CacheSpan.fragment() = Fragment(key, position)

        fun pin(span: CacheSpan) {
            val fragment = span.fragment()
            val first = !hasReaders
            readers[fragment] = (readers[fragment] ?: 0) + 1
            if (first) changed()
        }

        fun unpin(cache: SimpleCache, span: CacheSpan) {
            val fragment = span.fragment()
            val count = readers.getValue(fragment)
            if (count > 1) {
                readers[fragment] = count - 1
                return
            }
            readers.remove(fragment)
            if (!groupRetained(span.key) && deferred.remove(fragment)) {
                cache.getCachedSpans(span.key).firstOrNull { it.position == span.position }?.let(cache::removeSpan)
            }
            trim(cache)
            if (!hasReaders) changed()
        }

        fun deferIfPinned(span: CacheSpan): Boolean {
            val fragment = span.fragment()
            if (fragment !in readers && !groupRetained(span.key)) return false
            deferred.add(fragment)
            return true
        }

        fun resize(cache: SimpleCache, newLimit: Long?) {
            limit = newLimit
            trim(cache)
        }

        private fun trim(cache: Cache, incoming: Long = 0L) {
            val maximum = limit ?: return
            val target = (maximum - incoming.coerceAtLeast(0)).coerceAtLeast(0)
            var space = cache.cacheSpace
            if (space <= target) return
            // Deleting a span updates the sorted set via onSpanRemoved.
            val candidates = order.asSequence().filter { it.fragment() !in readers && !groupRetained(it.key) }.iterator()
            val victims = mutableListOf<CacheSpan>()
            while (space > target && candidates.hasNext()) {
                val span = candidates.next()
                victims.add(span)
                space -= span.length
            }
            victims.forEach(cache::removeSpan)
        }

        override fun requiresCacheSpanTouches() = true
        override fun onCacheInitialized() { initialized = true }
        override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) = trim(cache, length)
        override fun onSpanAdded(cache: Cache, span: CacheSpan) {
            order.add(span)
            if (initialized) trim(cache)
            changed()
        }

        override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
            order.remove(span)
            deferred.remove(span.fragment())
            changed()
        }

        override fun onSpanTouched(cache: Cache, old: CacheSpan, updated: CacheSpan) {
            order.remove(old)
            order.add(updated)
        }
    }

    companion object {
        @Volatile private var instance: AudioCacheManager? = null

        fun get(context: Context): AudioCacheManager = instance ?: synchronized(this) {
            instance ?: AudioCacheManager(context.applicationContext as Application).also { instance = it }
        }
    }
}
