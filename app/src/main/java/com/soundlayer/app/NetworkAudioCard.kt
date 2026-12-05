package com.soundlayer.app

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale


@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun NetworkDetails(
    id: Long,
    state: NetworkAudioState,
    engine: MixerEngine,
    onOpenLink: (Uri) -> Unit,
) {
    val artwork by embeddedArtwork(state.metadata.artworkData)
    val artist = state.metadata.artist ?: state.metadata.albumArtist
    if (artwork != null || artist != null) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            artwork?.let {
                Image(it, null, Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop)
            }
            artist?.let {
                Text(it.toString(), style = MaterialTheme.typography.bodySmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    state.attribution?.let { attribution ->
        TextButton(onClick = { onOpenLink(attribution.page) }) {
            Text(stringResource(R.string.network_attribution, attribution.license))
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var position by remember { mutableLongStateOf(engine.position(id)) }
    var buffered by remember { mutableLongStateOf(engine.bufferedPosition(id)) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(lifecycle, engine, id) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                position = engine.position(id)
                buffered = engine.bufferedPosition(id)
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
                    engine.seek(id, position)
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

internal fun timestamp(ms: Long): String {
    val seconds = ms / 1_000
    val hours = seconds / 3_600
    return if (hours > 0) String.format(Locale.ROOT, "%d:%02d:%02d", hours, seconds / 60 % 60, seconds % 60)
    else String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
}
