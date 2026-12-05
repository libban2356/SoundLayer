package com.soundlayer.app

import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import androidx.core.content.edit
import com.soundlayer.resolver.MediaSourceResolution
import com.soundlayer.resolver.MediaSourceResolution.Reason
import com.soundlayer.resolver.MediaSourceResolver
import com.soundlayer.resolver.ResolvedMediaSource
import com.soundlayer.resolver.VideoPlatform
import com.soundlayer.resolver.normalizedHost
import com.soundlayer.resolver.parseHttpsUri
import com.soundlayer.resolver.publicPlaybackHeaders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.Locale

internal data class SourceSelection(
    val resolving: Boolean = false,
    val fallback: PlatformLink? = null,
    @StringRes val error: Int? = null,
)

internal data class PlatformLink(val original: Uri, val platform: VideoPlatform)

internal class NetworkSourceController(
    context: Context,
    private val resolvers: List<MediaSourceResolver>,
    private val onResolved: (ResolvedMediaSource, Boolean) -> Unit,
) {
    private val preferences = context.getSharedPreferences("network_audio", Context.MODE_PRIVATE)
    private val mutableDraft = MutableStateFlow(preferences.getString("source_url", null)
        ?: preferences.getString("video_url", "").orEmpty())
    val draft = mutableDraft.asStateFlow()
    private val mutableSelection = MutableStateFlow(SourceSelection())
    val selection = mutableSelection.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var resolveJob: Job? = null
    private var loadedOriginal: Uri? = null

    fun editDraft(input: String) {
        mutableDraft.value = input
    }

    fun resolve() {
        resolveJob?.cancel()
        val original = parseHttpsUri(draft.value)
        if (original == null) {
            mutableSelection.value = SourceSelection(error = R.string.network_invalid_link)
            return
        }
        val platformLink = VideoPlatform.fromHost(original.normalizedHost())?.let { PlatformLink(original, it) }
        mutableSelection.value = SourceSelection(resolving = true)
        resolveJob = scope.launch {
            val result = withTimeoutOrNull(if (platformLink == null) 15_000 else 45_000) {
                withContext(Dispatchers.IO) { findSource(original) }
            } ?: MediaSourceResolution.Unavailable(Reason.Timeout)
            when (result) {
                is MediaSourceResolution.Ready -> {
                    if (platformLink != null || result.source.attribution != null) rememberOriginal(original)
                    onResolved(result.source, loadedOriginal == original)
                    loadedOriginal = original
                    mutableSelection.value = SourceSelection()
                }
                is MediaSourceResolution.Unavailable -> {
                    mutableSelection.value = SourceSelection(fallback = platformLink, error = result.reason.message)
                }
                MediaSourceResolution.Unhandled -> {
                    if (platformLink != null) rememberOriginal(original)
                    val error = if (platformLink == null) R.string.network_invalid_link else null
                    mutableSelection.value = SourceSelection(fallback = platformLink, error = error)
                }
            }
        }
    }

    fun clear() {
        resolveJob?.cancel()
        loadedOriginal = null
        mutableSelection.value = SourceSelection()
    }

    fun release() = scope.cancel()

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

    private fun rememberOriginal(original: Uri) {
        preferences.edit {
            putString("source_url", original.toString())
            remove("video_url")
        }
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
}
