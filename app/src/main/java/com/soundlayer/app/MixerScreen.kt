package com.soundlayer.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

internal val MixerColors = darkColorScheme(
    background = Color(0xFF131615),
    onBackground = Color(0xFFF1F5F1),
    surface = Color(0xFF131615),
    onSurface = Color(0xFFF1F5F1),
    surfaceContainer = Color(0xFF202623),
    onSurfaceVariant = Color(0xFFBAC9C0),
    primary = Color(0xFFB5F1D0),
    onPrimary = Color(0xFF0D3021),
    secondaryContainer = Color(0xFF33483E),
    onSecondaryContainer = Color(0xFFD6E8DD),
    outline = Color(0xFF869990),
    outlineVariant = Color(0xFF36433C),
    error = Color(0xFFFFB4AB),
)

@Composable
internal fun MixerScreen(
    state: MixerState,
    onOpenMenu: () -> Unit,
    networkContent: @Composable (Modifier) -> Unit,
    onAdd: () -> Unit,
    onPlayPause: () -> Unit,
    onVolumeChange: (Long, Float) -> Unit,
    onRemove: (Long) -> Unit,
) {
    Scaffold(contentWindowInsets = WindowInsets.safeDrawing) { insets ->
        Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
            Column(
                modifier = Modifier.widthIn(max = 640.dp).fillMaxSize()
                    .imePadding().padding(horizontal = 20.dp),
            ) {
                MixerHeader(onOpenMenu)
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    item(key = "network") { networkContent(Modifier.fillMaxWidth()) }
                    if (state.tracks.isEmpty()) {
                        item {
                            Text(
                                stringResource(R.string.empty_mixer),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    items(state.tracks, key = { it.id }) { track ->
                        TrackCard(
                            track,
                            onVolumeChange = { onVolumeChange(track.id, it) },
                            onRemove = { onRemove(track.id) },
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(
                    modifier = Modifier.padding(top = 10.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    state.message?.let { ErrorText(stringResource(it)) }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(onClick = onAdd, modifier = Modifier.weight(1.5f).heightIn(min = 48.dp)) {
                            Text(stringResource(R.string.add_track))
                        }
                        Button(
                            onClick = onPlayPause,
                            enabled = state.canPlay,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            val label = if (state.wantsPlayback) R.string.pause_mix else R.string.play_mix
                            Text(stringResource(label))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MixerHeader(onOpenMenu: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        IconButton(onClick = onOpenMenu) {
            Icon(painterResource(R.drawable.ic_menu), stringResource(R.string.open_menu))
        }
        Image(
            painter = painterResource(R.drawable.ic_soundlayer),
            contentDescription = null,
            modifier = Modifier.size(42.dp).clip(RoundedCornerShape(12.dp)),
        )
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.app_name),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                stringResource(R.string.mixer_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun TrackCard(
    track: TrackState,
    onVolumeChange: (Float) -> Unit,
    onRemove: () -> Unit,
) {
    val removeLabel = stringResource(R.string.remove_track_named, track.name)
    val volumeLabel = stringResource(R.string.track_volume, track.name)
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = 16.dp, top = 8.dp, end = 12.dp, bottom = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    val source = if (track.source is TrackSource.Sample) R.string.built_in else R.string.local_audio
                    Text(
                        stringResource(source),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        track.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TextButton(
                    onClick = onRemove,
                    modifier = Modifier.semantics { contentDescription = removeLabel },
                ) {
                    Text(stringResource(R.string.remove_track), Modifier.clearAndSetSemantics {})
                }
            }
            if (track.error != null) {
                ErrorText(stringResource(track.error), Modifier.padding(vertical = 8.dp))
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Slider(
                        value = track.volume,
                        onValueChange = onVolumeChange,
                        modifier = Modifier.weight(1f).semantics { contentDescription = volumeLabel },
                    )
                    Box(
                        modifier = Modifier.widthIn(min = 48.dp),
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        Text(
                            stringResource(R.string.volume_percent, (track.volume * 100).roundToInt()),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                if (!track.isReady) {
                    Text(
                        stringResource(R.string.track_loading),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ErrorText(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
    )
}
