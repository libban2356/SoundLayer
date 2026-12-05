package com.soundlayer.app

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun NetworkAudioCard(
    sources: NetworkSourceController,
    network: NetworkAudioPlayer,
    onPlay: () -> Unit,
    onSeek: (Long) -> Unit,
    onOpenLink: (Uri) -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by network.state.collectAsStateWithLifecycle()
    val selection by sources.selection.collectAsStateWithLifecycle()
    var expanded by rememberSaveable { mutableStateOf(false) }
    val input by sources.draft.collectAsStateWithLifecycle()
    val focus = LocalFocusManager.current
    val submit = {
        focus.clearFocus()
        sources.resolve()
    }
    Surface(modifier, shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.network_title), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { expanded = !expanded }) {
                    Text(stringResource(if (expanded) R.string.network_hide_input else R.string.network_add))
                }
            }
            if (expanded) {
                OutlinedTextField(
                    value = input,
                    onValueChange = sources::editDraft,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.network_url)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { if (input.isNotBlank()) submit() }),
                )
                Button(onClick = submit, enabled = input.isNotBlank()) { Text(stringResource(R.string.network_resolve)) }
            }
            if (selection.resolving) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(stringResource(R.string.network_resolving), style = MaterialTheme.typography.bodySmall)
            }
            selection.error?.let { ErrorText(stringResource(it)) }
            state.playbackMessage?.let { ErrorText(stringResource(it)) }
            selection.fallback?.let { link ->
                Text(stringResource(R.string.network_platform_open, link.platform.label), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { onOpenLink(link.original) }) {
                    Text(stringResource(R.string.network_open_link))
                }
            }
            if (state.hasStream) {
                StreamControls(state, network, onPlay, onSeek, onOpenLink, onRemove = {
                    sources.clear()
                    network.clear()
                })
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun StreamControls(
    state: NetworkAudioState,
    network: NetworkAudioPlayer,
    onPlay: () -> Unit,
    onSeek: (Long) -> Unit,
    onOpenLink: (Uri) -> Unit,
    onRemove: () -> Unit,
) {
    val artwork by embeddedArtwork(state.metadata.artworkData)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        artwork?.let {
            Image(it, null, Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop)
        }
        Column(Modifier.weight(1f)) {
            Text(state.metadata.title?.toString()?.takeIf { it.isNotBlank() } ?: stringResource(R.string.network_audio),
                style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            (state.metadata.artist ?: state.metadata.albumArtist)?.let {
                Text(it.toString(), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        TextButton(onClick = onRemove) { Text(stringResource(R.string.remove_track)) }
    }
    state.attribution?.let { attribution ->
        TextButton(onClick = { onOpenLink(attribution.page) }) {
            Text(stringResource(R.string.network_attribution, attribution.license))
        }
    }
    state.error?.let { ErrorText(stringResource(it)) }
    if (state.waitingForNetwork) {
        Text(stringResource(R.string.network_waiting), style = MaterialTheme.typography.bodySmall)
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var position by remember { mutableLongStateOf(network.positionMs) }
    var buffered by remember { mutableLongStateOf(network.bufferedPositionMs) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(lifecycle, network) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                position = network.positionMs
                buffered = network.bufferedPositionMs
                delay(250)
            }
        }
    }
    if (state.durationMs > 0) {
        val displayed = dragging?.let { (it * state.durationMs).toLong() } ?: position
        val label = stringResource(R.string.network_progress)
        val bufferedLabel = stringResource(R.string.cache_buffered, timestamp(buffered.coerceAtMost(state.durationMs)))
        val played = (position.toFloat() / state.durationMs).coerceIn(0f, 1f)
        val loaded = (buffered.toFloat() / state.durationMs).coerceIn(played, 1f)
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val colors = MaterialTheme.colorScheme
        Slider(
            value = (dragging ?: (position.toFloat() / state.durationMs)).coerceIn(0f, 1f),
            onValueChange = { dragging = it },
            onValueChangeFinished = {
                dragging?.let {
                    position = (state.durationMs * it).toLong()
                    onSeek(position)
                }
                dragging = null
            },
            enabled = state.seekable,
            modifier = Modifier.semantics {
                contentDescription = label
                stateDescription = bufferedLabel
            },
            track = {
                Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                    fun line(fraction: Float, color: androidx.compose.ui.graphics.Color) {
                        if (fraction == 0f) return
                        val start = if (rtl) size.width else 0f
                        val end = if (rtl) size.width * (1f - fraction) else size.width * fraction
                        drawLine(color, Offset(start, center.y), Offset(end, center.y), size.height, StrokeCap.Round)
                    }
                    line(1f, colors.outlineVariant)
                    line(loaded, colors.secondaryContainer.copy(alpha = 0.95f).let {
                        androidx.compose.ui.graphics.lerp(it, colors.primary, 0.48f)
                    })
                    line(played, colors.primary)
                }
            },
        )
        Text("${timestamp(displayed.coerceAtMost(state.durationMs))} / ${timestamp(state.durationMs)}",
            style = MaterialTheme.typography.labelMedium)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val action = stringResource(if (state.wantsPlayback) R.string.network_pause else R.string.network_play)
        Button(
            onClick = { if (state.wantsPlayback) network.pause() else onPlay() },
            enabled = !state.preparing || state.wantsPlayback,
            modifier = Modifier.semantics { contentDescription = action },
        ) {
            Text(stringResource(if (state.wantsPlayback) R.string.pause_mix else R.string.play_mix),
                Modifier.clearAndSetSemantics {})
        }
        Column(Modifier.weight(1f).padding(start = 16.dp)) {
            val label = stringResource(R.string.network_volume)
            Text("$label  ${stringResource(R.string.volume_percent, (state.volume * 100).roundToInt())}",
                style = MaterialTheme.typography.labelMedium)
            Slider(
                value = state.volume,
                onValueChange = network::setVolume,
                modifier = Modifier.semantics { contentDescription = label },
            )
        }
    }
    if (state.preparing || (state.wantsPlayback && state.buffering)) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(stringResource(R.string.track_loading), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun embeddedArtwork(data: ByteArray?) = produceState<ImageBitmap?>(null, data) {
    value = data?.takeIf { it.size <= 2_000_000 }?.let { bytes ->
        withContext(Dispatchers.Default) {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            if (options.outWidth <= 0 || options.outHeight <= 0) return@withContext null
            options.inSampleSize = (maxOf(options.outHeight, options.outWidth) / 192).coerceAtLeast(1)
            options.inJustDecodeBounds = false
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
        }
    }
}

private fun timestamp(ms: Long): String {
    val seconds = ms / 1_000
    val hours = seconds / 3_600
    return if (hours > 0) String.format(Locale.ROOT, "%d:%02d:%02d", hours, seconds / 60 % 60, seconds % 60)
    else String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
}
