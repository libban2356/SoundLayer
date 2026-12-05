package com.soundlayer.app

import android.content.ClipData
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

@Composable
internal fun DownloadsPage(
    state: AudioLibraryState,
    engine: MixerEngine?,
    manager: AudioDownloadManager,
    openMenu: () -> Unit,
    exportAudio: (DownloadedAudio) -> Unit,
    openTasks: () -> Unit,
) {
    var pendingDelete by rememberSaveable { mutableStateOf<String?>(null) }
    var showDownload by rememberSaveable { mutableStateOf(false) }
    LibraryPage(R.string.downloads, openMenu, action = {
        IconButton(onClick = { showDownload = true }) {
            Icon(painterResource(R.drawable.ic_download), stringResource(R.string.download_audio))
        }
    }) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.downloaded), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.downloaded_summary, state.downloads.size, storageSize(state.bytes)),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        HorizontalDivider()
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state.downloads.isEmpty()) item { EmptyLibrary(R.drawable.ic_download, R.string.download_empty) }
            items(state.downloads, key = { it.source.key }) { audio ->
                SourceLibraryCard(
                    source = audio.source, icon = R.drawable.ic_library_audio, manager = manager,
                    add = engine?.takeIf { audio.available }?.let { mixer -> { addOffline(mixer, manager, audio) } },
                    details = {
                        val duration = if (audio.source.durationMs > 0) {
                            timestamp(audio.source.durationMs)
                        } else stringResource(R.string.download_no_duration)
                        Detail(stringResource(R.string.download_details, duration, storageSize(audio.bytes)))
                        if (!audio.available) ErrorText(stringResource(R.string.download_missing))
                        else if (audio.adaptive) Detail(stringResource(R.string.download_in_app_only))
                    },
                    menuItems = { close ->
                        DropdownMenuItem(text = { Text(stringResource(R.string.download_export)) },
                            enabled = audio.available, onClick = { close(); exportAudio(audio) })
                        if (!audio.available) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.download_retry)) },
                                onClick = { close(); manager.enqueue(audio.source) })
                        }
                        DropdownMenuItem(text = { Text(stringResource(R.string.download_delete)) },
                            onClick = { close(); pendingDelete = audio.source.key })
                    },
                )
            }
        }
        HorizontalDivider()
        Surface(onClick = openTasks, modifier = Modifier.padding(16.dp).fillMaxWidth(),
            shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(painterResource(R.drawable.ic_download), null)
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.download_list), style = MaterialTheme.typography.titleMedium)
                    Detail(stringResource(R.string.download_task_count, state.tasks.size))
                }
                Icon(painterResource(R.drawable.ic_forward), null)
            }
        }
    }
    if (showDownload) DirectDownloadDialog(manager) { showDownload = false }
    state.downloads.firstOrNull { it.source.key == pendingDelete }?.let { audio ->
        ConfirmLibraryAction(
            R.string.download_delete, stringResource(R.string.download_delete_confirm, audio.source.name),
            dismiss = { pendingDelete = null },
            confirm = {
                pendingDelete = null
                engine?.let { manager.feedback(it.deleteDownloaded(audio)) }
            },
        )
    }
}

@Composable
internal fun DownloadTasksPage(
    state: AudioLibraryState,
    manager: AudioDownloadManager,
    focusedTask: String?,
    onBack: () -> Unit,
) {
    var pendingCancel by rememberSaveable { mutableStateOf<String?>(null) }
    val tasks = state.tasks.sortedBy { it.source.key != focusedTask }
    val list = rememberLazyListState()
    LaunchedEffect(focusedTask) { if (focusedTask != null) list.scrollToItem(0) }
    LibraryPage(R.string.download_list, onBack, back = true) {
        if (tasks.isEmpty()) {
            EmptyLibrary(R.drawable.ic_download, R.string.download_tasks_empty, R.string.download_tasks_note)
        } else {
            Text(stringResource(R.string.download_task_count, tasks.size), Modifier.padding(horizontal = 16.dp))
            LazyColumn(
                state = list,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(tasks, key = { it.source.key }) { task ->
                    TaskCard(task, manager) { pendingCancel = task.source.key }
                }
            }
            Text(stringResource(R.string.download_tasks_note), Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodySmall)
        }
    }
    pendingCancel?.takeIf { key -> tasks.any { it.source.key == key } }?.let { key ->
        ConfirmLibraryAction(R.string.download_cancel, stringResource(R.string.download_cancel_confirm),
            dismiss = { pendingCancel = null }, confirm = { pendingCancel = null; manager.cancel(key) })
    }
}

@Composable
private fun TaskCard(task: AudioDownload, manager: AudioDownloadManager, cancel: () -> Unit) {
    ColumnCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(painterResource(R.drawable.ic_library_audio), null)
            Column(Modifier.weight(1f)) {
                Text(task.source.name, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium)
                Detail(stringResource(task.phase.label))
            }
            IconButton(onClick = cancel, enabled = task.phase != DownloadPhase.Cancelling) {
                Icon(painterResource(R.drawable.ic_cancel_download), stringResource(R.string.download_cancel))
            }
        }
        val fraction = task.total?.let { (task.bytes.toDouble() / it).coerceIn(0.0, 1.0).toFloat() }
        if (fraction != null) {
            LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        } else if (task.phase == DownloadPhase.Running) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val bytes = storageSize(task.bytes)
            Detail(task.total?.let { stringResource(R.string.download_progress_bytes, bytes, storageSize(it)) } ?: bytes)
            fraction?.let { Detail(stringResource(R.string.volume_percent, (it * 100).roundToInt())) }
        }
        task.problem?.let { ErrorText(stringResource(it.label)) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            if (task.phase == DownloadPhase.Running) {
                Detail(stringResource(R.string.download_speed, storageSize(task.speed)))
            }
            when (task.phase) {
                DownloadPhase.Running, DownloadPhase.Queued -> IconButton(onClick = { manager.pause(task.source.key) }) {
                    Icon(painterResource(R.drawable.ic_pause), stringResource(R.string.download_pause))
                }
                DownloadPhase.Paused -> TextButton(onClick = { manager.resume(task.source.key) }) {
                    Text(stringResource(R.string.download_resume))
                }
                DownloadPhase.Failed -> TextButton(onClick = { manager.resume(task.source.key) }) {
                    Text(stringResource(R.string.download_retry))
                }
                DownloadPhase.Cancelling -> Unit
            }
        }
    }
}

@Composable
internal fun HistoryPage(
    state: AudioLibraryState,
    cache: AudioCacheManager,
    library: AudioLibrary,
    manager: AudioDownloadManager,
    engine: MixerEngine?,
    openMenu: () -> Unit,
    openTask: (String) -> Unit,
) {
    var clear by rememberSaveable { mutableStateOf(false) }
    val revision by cache.diskRevision.collectAsStateWithLifecycle()
    val cached by produceState(emptyMap<String, AudioCacheEntry>(), cache, revision, state.history.isEmpty()) {
        if (state.history.isNotEmpty()) {
            value = try { cache.entries().associateBy(AudioCacheEntry::key) } catch (_: IOException) { emptyMap() }
        }
    }
    LibraryPage(R.string.history, openMenu, action = {
        IconButton(onClick = { clear = true }, enabled = state.history.isNotEmpty()) {
            Icon(painterResource(R.drawable.ic_delete), stringResource(R.string.history_clear))
        }
    }) {
        Text(stringResource(R.string.history_count, state.history.size), Modifier.padding(horizontal = 16.dp))
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state.history.isEmpty()) item { EmptyLibrary(R.drawable.ic_history, R.string.history_empty) }
            items(state.history, key = { it.source.key }) { record ->
                val source = record.source
                val time = remember(record.importedAt) { DateFormat.getDateTimeInstance(
                    DateFormat.SHORT, DateFormat.SHORT,
                ).format(Date(record.importedAt)) }
                SourceLibraryCard(source, R.drawable.ic_history, manager,
                    add = engine?.let { mixer -> { mixer.addFromHistory(source) } },
                    details = {
                        Detail(source.link, maxLines = 1)
                        Detail(time)
                        val label = downloadStatus(state, source) ?: cached[source.key]?.let {
                            if (it.complete) R.string.history_cache_complete else R.string.history_cache_partial
                        }
                        label?.let { Detail(stringResource(it)) }
                    },
                    menuItems = { close ->
                        DownloadMenuItem(source, state, manager, openTask, close)
                        HorizontalDivider()
                        DropdownMenuItem(text = { Text(stringResource(R.string.history_delete)) },
                            onClick = { close(); library.deleteHistory(source.key) })
                    },
                )
            }
        }
    }
    if (clear) {
        ConfirmLibraryAction(R.string.history_clear, stringResource(R.string.history_clear_confirm),
            dismiss = { clear = false }, confirm = { clear = false; library.deleteHistory() })
    }
}

@Composable
internal fun DownloadMenuItem(
    source: LibrarySource,
    state: AudioLibraryState,
    manager: AudioDownloadManager,
    openTask: (String) -> Unit,
    close: () -> Unit,
) {
    val task = state.task(source)
    val isDownloaded = state.download(source) != null
    val label = when (task?.phase) {
        DownloadPhase.Paused -> R.string.download_resume
        DownloadPhase.Failed -> R.string.download_retry
        else -> downloadStatus(state, source) ?: R.string.download_audio
    }
    DropdownMenuItem(
        text = { Text(stringResource(label)) },
        leadingIcon = { Icon(painterResource(R.drawable.ic_download), null) },
        enabled = !isDownloaded && task?.phase != DownloadPhase.Cancelling,
        onClick = {
            close()
            if (task?.phase in setOf(DownloadPhase.Running, DownloadPhase.Queued)) openTask(source.key)
            else manager.enqueue(source)
        },
    )
}

private fun downloadStatus(state: AudioLibraryState, source: LibrarySource): Int? =
    if (state.download(source) != null) R.string.downloaded else state.task(source)?.phase?.label

@Composable
private fun SourceLibraryCard(
    source: LibrarySource, icon: Int, manager: AudioDownloadManager, add: (() -> Unit)?,
    details: @Composable () -> Unit, menuItems: @Composable (() -> Unit) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    var linkDialog by rememberSaveable { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    ColumnCard {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(icon), null)
            Column(Modifier.weight(1f)) {
                Text(source.name, style = MaterialTheme.typography.titleMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                source.artist?.let { Detail(it, maxLines = 2) }
            }
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(painterResource(R.drawable.ic_library_more), stringResource(R.string.library_more))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.original_link)) },
                        onClick = { menu = false; linkDialog = true })
                    DropdownMenuItem(text = { Text(stringResource(R.string.copy_original_link)) }, onClick = {
                        menu = false
                        scope.launch {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(source.name, source.link)))
                            manager.feedback(R.string.link_copied)
                        }
                    })
                    menuItems { menu = false }
                }
            }
        }
        details()
        TextButton(onClick = { add?.invoke() }, enabled = add != null, modifier = Modifier.align(Alignment.End)) {
            Icon(painterResource(R.drawable.ic_add), null, Modifier.padding(end = 4.dp))
            Text(stringResource(R.string.download_add_to_mixer))
        }
    }
    if (linkDialog) {
        AlertDialog(
            onDismissRequest = { linkDialog = false },
            title = { Text(stringResource(R.string.original_link)) },
            text = { SelectionContainer { Text(source.link, Modifier.verticalScroll(rememberScrollState())) } },
            confirmButton = {
                TextButton(onClick = { linkDialog = false }) { Text(stringResource(R.string.library_close)) }
            },
        )
    }
}

@Composable
internal fun DownloadPicker(
    downloads: List<DownloadedAudio>, engine: MixerEngine, manager: AudioDownloadManager, dismiss: () -> Unit,
) {
    AlertDialog(onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.downloaded_audio)) },
        text = {
            if (downloads.isEmpty()) Text(stringResource(R.string.download_empty))
            else LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(downloads, key = { it.source.key }) { audio ->
                    TextButton(onClick = { if (addOffline(engine, manager, audio)) dismiss() }, enabled = audio.available,
                        modifier = Modifier.fillMaxWidth()) {
                        Text(audio.source.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.library_close)) } },
    )
}

private fun addOffline(engine: MixerEngine, manager: AudioDownloadManager, audio: DownloadedAudio): Boolean {
    val added = engine.addDownloaded(audio)
    manager.feedback(if (added) R.string.download_added_to_mixer else R.string.download_missing)
    return added
}

@Composable
private fun LibraryPage(
    title: Int, leading: () -> Unit, back: Boolean = false, action: @Composable (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Scaffold(contentWindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)) { insets ->
        Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 640.dp).fillMaxSize()) {
                MixerHeader(leading, title, back, action)
                content()
            }
        }
    }
}

@Composable
private fun ColumnCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
    }
}

@Composable
private fun EmptyLibrary(icon: Int, label: Int, hint: Int? = null) {
    Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(painterResource(icon), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(label), style = MaterialTheme.typography.titleMedium)
        hint?.let { Detail(stringResource(it)) }
    }
}

@Composable
private fun Detail(text: String, maxLines: Int = Int.MAX_VALUE) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun ConfirmLibraryAction(title: Int, description: String, dismiss: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss,
        title = { Text(stringResource(title)) }, text = { Text(description) },
        confirmButton = { Button(onClick = confirm) { Text(stringResource(R.string.library_confirm)) } },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.settings_cancel)) } },
    )
}

@Composable
internal fun storageSize(bytes: Long): String = Formatter.formatShortFileSize(LocalContext.current, bytes)
