
package com.soundlayer.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt

@Composable
internal fun MixerScreen(
    state: MixerState,
    engine: MixerEngine,
    onOpenMenu: () -> Unit,
    onAddLocal: () -> Unit,
    onOpenLink: (android.net.Uri) -> Unit,
    library: AudioLibraryState,
    downloads: AudioDownloadManager,
    openTask: (String) -> Unit,
) {
    val list = rememberLazyListState()
    val reorder = remember(list, engine) { MixerReorderState(list, engine::moveTrack, engine::persist) }
    val edge = with(LocalDensity.current) { 72.dp.toPx() }
    LaunchedEffect(reorder, reorder.draggedId, edge) {
        if (reorder.draggedId != null) reorder.autoScroll(edge)
    }
    DisposableEffect(reorder) { onDispose { reorder.finish() } }
    var menu by remember { mutableStateOf<Long?>(null) }
    var adding by remember { mutableStateOf(false) }
    var addNetwork by rememberSaveable { mutableStateOf(false) }
    var pickDownload by rememberSaveable { mutableStateOf(false) }
    var settings by rememberSaveable { mutableStateOf<Long?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val message = state.message?.let { stringResource(it) }
    LaunchedEffect(message) {
        if (message != null) snackbar.showSnackbar(message)
    }

    Scaffold(contentWindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)) { insets ->
        Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
            Box(Modifier.widthIn(max = 640.dp).fillMaxSize()) {
                Column(Modifier.fillMaxSize()) {
                    MixerHeader(onOpenMenu)
                    LazyColumn(
                        state = list,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 156.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (state.tracks.isEmpty()) {
                            item {
                                Text(stringResource(R.string.empty_mixer), Modifier.padding(16.dp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        itemsIndexed(state.tracks, key = { _, track -> track.id }) { index, track ->
                            val dragging = reorder.draggedId == track.id
                            val cardModifier = if (dragging) Modifier.zIndex(1f).graphicsLayer {
                                translationY = reorder.translation
                                scaleX = 1.015f
                            } else Modifier.animateItem()
                            TrackCard(
                                track = track, engine = engine, modifier = cardModifier,
                                dragging = dragging, menuOpen = menu == track.id,
                                onMenu = { menu = if (menu == track.id) null else track.id },
                                onCloseMenu = { if (menu == track.id) menu = null },
                                onSettings = { menu = null; settings = track.id },
                                onDelete = { menu = null; engine.removeTrack(track.id) },
                                onOpenLink = onOpenLink,
                                downloadMenu = { close ->
                                    val source = engine.downloadSource(track)
                                    if (source != null) {
                                        DownloadMenuItem(source, library, downloads, openTask, close)
                                    } else {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.download_audio)) },
                                            leadingIcon = { Icon(painterResource(R.drawable.ic_download), null) },
                                            enabled = !track.resolving,
                                            onClick = { close(); engine.downloadTrack(track.id) },
                                        )
                                    }
                                },
                                previousId = state.tracks.getOrNull(index - 1)?.id,
                                nextId = state.tracks.getOrNull(index + 1)?.id,
                                reorder = reorder,
                            )
                        }
                    }
                }
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = 144.dp))
                Column(
                    Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 16.dp),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val pause = state.wantsPlayback
                    val action = stringResource(if (pause) R.string.mix_pause_all else R.string.mix_play_all)
                    val icon = if (pause) R.drawable.ic_pause else R.drawable.ic_play
                    if (state.tracks.any { it.canPlay }) {
                        FloatingActionButton(onClick = engine::toggleAll, shape = CircleShape) {
                            Icon(painterResource(icon), action)
                        }
                    } else {
                        Surface(onClick = {}, enabled = false, shape = CircleShape, modifier = Modifier.size(56.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)) {
                            Box(contentAlignment = Alignment.Center) { Icon(painterResource(icon), action) }
                        }
                    }
                    Box {
                        FloatingActionButton(onClick = { adding = !adding }, shape = CircleShape) {
                            Icon(painterResource(R.drawable.ic_add), stringResource(R.string.add_source))
                        }
                        DropdownMenu(expanded = adding, onDismissRequest = { adding = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.add_local_source)) },
                                leadingIcon = { Icon(painterResource(R.drawable.ic_file), null) },
                                onClick = { adding = false; onAddLocal() },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.add_network_source)) },
                                leadingIcon = { Icon(painterResource(R.drawable.ic_link), null) },
                                onClick = { adding = false; addNetwork = true },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.downloaded_audio)) },
                                leadingIcon = { Icon(painterResource(R.drawable.ic_download), null) },
                                onClick = { adding = false; pickDownload = true },
                            )
                        }
                    }
                }
            }
        }
    }

    if (addNetwork) AddNetworkDialog(onDismiss = { addNetwork = false }) {
        engine.addNetwork(it)
        addNetwork = false
    }
    if (pickDownload) DownloadPicker(library.downloads, engine, downloads) { pickDownload = false }
    state.tracks.firstOrNull { it.id == settings }?.let { track ->
        key(track.id) {
            TrackSettingsDialog(track.config, onDismiss = { settings = null }) { name, link ->
                engine.saveSettings(track.id, name, link)
            }
        }
    }
}

@Composable
internal fun MixerHeader(
    onOpenMenu: () -> Unit,
    title: Int = R.string.mixer_title,
    back: Boolean = false,
    action: @Composable (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        IconButton(onClick = onOpenMenu) {
            Icon(painterResource(if (back) R.drawable.ic_back else R.drawable.ic_menu),
                stringResource(if (back) R.string.navigate_back else R.string.open_menu))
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
                stringResource(title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
        action?.invoke()
    }
}


@Composable
private fun TrackCard(
    track: TrackState,
    engine: MixerEngine,
    modifier: Modifier,
    dragging: Boolean,
    menuOpen: Boolean,
    onMenu: () -> Unit,
    onCloseMenu: () -> Unit,
    onSettings: () -> Unit,
    onDelete: () -> Unit,
    onOpenLink: (android.net.Uri) -> Unit,
    downloadMenu: @Composable (() -> Unit) -> Unit,
    previousId: Long?,
    nextId: Long?,
    reorder: MixerReorderState,
) {
    val config = track.config
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        shadowElevation = if (dragging) 8.dp else 0.dp,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                DragHandle(config, previousId, nextId, reorder)
                Column(Modifier.weight(1f).padding(start = 4.dp)) {
                    Text(stringResource(config.source.typeLabel), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(config.name, style = MaterialTheme.typography.titleMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Box {
                    IconButton(onClick = onMenu) {
                        val label = stringResource(R.string.source_more, config.name)
                        Dots(columns = 1, rows = 2, modifier = Modifier.semantics { contentDescription = label })
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = onCloseMenu) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.settings)) },
                            leadingIcon = { Icon(painterResource(R.drawable.ic_settings), null) },
                            onClick = onSettings,
                        )
                        if (menuOpen && config.source is TrackSource.Network) downloadMenu(onCloseMenu)
                        HorizontalDivider()
                        val error = MaterialTheme.colorScheme.error
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.source_delete), color = error) },
                            leadingIcon = { Icon(painterResource(R.drawable.ic_delete), null, tint = error) },
                            onClick = onDelete,
                        )
                    }
                }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                track.error?.let { ErrorText(stringResource(it)) }
                track.fallback?.let {
                    Text(stringResource(R.string.network_platform_open, it.platform.label),
                        style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { onOpenLink(it.original) }) {
                        Text(stringResource(R.string.network_open_link))
                    }
                }
                track.network?.let { audio ->
                    NetworkDetails(track.id, audio, engine, onOpenLink)
                }
                if (track.loading || track.resolving) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
                    val label = when {
                        track.resolving -> R.string.network_resolving
                        track.network?.waitingForNetwork == true -> R.string.network_waiting
                        else -> R.string.track_loading
                    }
                    Text(stringResource(label), style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { engine.togglePlayback(track.id) }, enabled = track.canPlay) {
                    val action = if (track.wantsPlayback) R.string.source_pause else R.string.source_play
                    Icon(painterResource(if (track.wantsPlayback) R.drawable.ic_pause else R.drawable.ic_play),
                        stringResource(action, config.name))
                }
                val label = stringResource(R.string.track_volume, config.name)
                Slider(
                    value = config.volume,
                    onValueChange = { engine.setVolume(track.id, it) },
                    modifier = Modifier.weight(1f).semantics { contentDescription = label },
                    colors = if (config.muted) SliderDefaults.colors(
                        thumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        activeTrackColor = MaterialTheme.colorScheme.outline,
                    ) else SliderDefaults.colors(),
                )
                Text(stringResource(R.string.volume_percent, (config.volume * 100).roundToInt()),
                    Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                IconButton(onClick = { engine.toggleMute(track.id) }) {
                    val action = if (config.muted) R.string.source_unmute else R.string.source_mute
                    Icon(painterResource(if (config.muted) R.drawable.ic_mute else R.drawable.ic_volume),
                        stringResource(action, config.name))
                }
            }
        }
    }
}

@Composable
private fun DragHandle(config: TrackConfig, previousId: Long?, nextId: Long?, reorder: MixerReorderState) {
    val label = stringResource(R.string.source_drag, config.name)
    val up = stringResource(R.string.source_move_up)
    val down = stringResource(R.string.source_move_down)
    Box(
        Modifier.size(48.dp).semantics {
            contentDescription = label
            customActions = buildList {
                previousId?.let { add(CustomAccessibilityAction(up) { reorder.moveAndSave(config.id, it); true }) }
                nextId?.let { add(CustomAccessibilityAction(down) { reorder.moveAndSave(config.id, it); true }) }
            }
        }.pointerInput(config.id, reorder) {
            detectDragGesturesAfterLongPress(
                onDragStart = { reorder.start(config.id) },
                onDrag = { change, delta -> change.consume(); reorder.dragBy(delta.y) },
                onDragEnd = reorder::finish,
                onDragCancel = reorder::finish,
            )
        },
        contentAlignment = Alignment.Center,
    ) { Dots(columns = 2, rows = 3) }
}

@Composable
private fun Dots(columns: Int, rows: Int, modifier: Modifier = Modifier) {
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(modifier.size(24.dp)) {
        val gap = 5.dp.toPx()
        repeat(columns) { column ->
            repeat(rows) { row ->
                drawCircle(tint, 1.65.dp.toPx(), Offset(
                    center.x + (column - (columns - 1) / 2f) * gap,
                    center.y + (row - (rows - 1) / 2f) * gap,
                ))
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
