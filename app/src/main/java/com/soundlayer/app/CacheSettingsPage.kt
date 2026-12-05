package com.soundlayer.app

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsScaffold(title: Int, onBack: () -> Unit, content: @Composable (Modifier) -> Unit) {
    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_back), stringResource(R.string.navigate_back))
                    }
                },
            )
        },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
            content(Modifier.widthIn(max = 640.dp).fillMaxSize())
        }
    }
}

@Composable
internal fun SettingsColumn(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
internal fun SettingsLink(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(label, color = if (enabled) MaterialTheme.colorScheme.onSurface
            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)) },
        modifier = Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick),
    )
}

@Composable
internal fun CacheSettingsPage(
    cache: AudioCacheManager,
    downloadedBytes: Long,
    storage: DownloadStorage,
    manager: AudioDownloadManager,
    theme: AppTheme,
    onThemeChanged: (AppTheme) -> Unit,
    onBack: () -> Unit,
    onEntries: () -> Unit,
    onAbout: () -> Unit,
) {
    val settings by cache.settings.collectAsStateWithLifecycle()
    val state = rememberCacheOperations(cache)
    var showLimits by rememberSaveable { mutableStateOf(false) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    SettingsScaffold(R.string.settings, onBack) { modifier ->
        SettingsColumn(modifier) {
            GroupTitle(R.string.appearance)
            ThemeSetting(theme, onThemeChanged)
            HorizontalDivider()
            GroupTitle(R.string.audio_cache)
            CacheSwitch(stringResource(R.string.cache_automatic), settings.enabled) { enabled ->
                cache.update { it.copy(enabled = enabled) }
            }
            state.usage?.let { usage ->
                val limit = settings.limit
                val used = capacityLabel(usage.bytes)
                Text(stringResource(R.string.cache_used, used, capacityLabel(limit)))
                if (limit != null) {
                    LinearProgressIndicator(
                        progress = { (usage.bytes.toDouble() / limit).coerceIn(0.0, 1.0).toFloat() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (usage.bytes > limit) Text(stringResource(R.string.cache_over_limit))
                }
            }
            SettingsLink(stringResource(R.string.cache_limit, capacityLabel(settings.limit)), !state.busy) {
                showLimits = true
            }
            SettingsLink(stringResource(R.string.cache_entries), !state.busy, onEntries)
            HorizontalDivider()
            Text(stringResource(R.string.download_storage_summary, storageSize(downloadedBytes)))
            Text(stringResource(R.string.download_cache_excluded), style = MaterialTheme.typography.bodySmall)
            DownloadDirectorySetting(storage, manager)
            SettingsLink(
                stringResource(R.string.cache_clear),
                !state.busy && state.usage?.let { it.bytes > 0 || it.protected } == true,
            ) { confirmClear = true }
            CacheOperationStatus(state)

            HorizontalDivider()
            GroupTitle(R.string.settings_network)
            CacheSwitch(stringResource(R.string.cache_wifi), settings.wifiOnly) { wifiOnly ->
                cache.update { it.copy(wifiOnly = wifiOnly) }
            }

            HorizontalDivider()
            GroupTitle(R.string.settings_other)
            SettingsLink(stringResource(R.string.about), onClick = onAbout)
        }
    }

    if (showLimits) {
        CacheLimitDialog(settings.limit, onDismiss = { showLimits = false }) { limit ->
            cache.update { it.copy(limit = limit) }
            showLimits = false
        }
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.cache_clear)) },
            text = { Text(stringResource(R.string.cache_clear_confirm, capacityLabel(state.usage?.bytes ?: 0L))) },
            confirmButton = {
                Button(enabled = !state.busy, onClick = {
                    confirmClear = false
                    state.remove(null)
                }) { Text(stringResource(R.string.cache_clear_confirm_action)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.settings_cancel)) }
            },
        )
    }
}

@Composable
private fun DownloadDirectorySetting(storage: DownloadStorage, manager: AudioDownloadManager) {
    val tree by storage.tree.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var changing by remember { mutableStateOf(false) }
    val label by produceState(DEFAULT_DOWNLOAD_PATH, tree) {
        value = withContext(Dispatchers.IO) { storage.folderLabel(tree) }
    }
    val setDirectory: (Uri?) -> Unit = { uri ->
        changing = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { storage.setTree(uri) }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                manager.feedback(storageError(error))
            } finally {
                changing = false
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) setDirectory(uri)
    }
    GroupTitle(R.string.download_directory)
    Text(label)
    Text(stringResource(R.string.download_directory_note), style = MaterialTheme.typography.bodySmall)
    SettingsLink(stringResource(R.string.download_choose_directory), enabled = !changing) {
        try {
            picker.launch(tree?.let(Uri::parse))
        } catch (_: ActivityNotFoundException) {
            manager.feedback(R.string.picker_unavailable)
        }
    }
    if (tree != null) {
        SettingsLink(stringResource(R.string.download_reset_directory), enabled = !changing) { setDirectory(null) }
    }
}

@Composable
internal fun CacheEntriesPage(cache: AudioCacheManager, onBack: () -> Unit) {
    val state = rememberCacheOperations(cache, includeEntries = true)
    SettingsScaffold(R.string.cache_entries, onBack) { modifier ->
        LazyColumn(modifier.padding(horizontal = 20.dp)) {
            item {
                CacheOperationStatus(state)
                if (state.usage?.entries?.isEmpty() == true) Text(stringResource(R.string.cache_empty))
            }
            items(state.usage?.entries.orEmpty(), key = { it.key }) { entry ->
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(entry.title ?: stringResource(R.string.cache_unknown_source, entry.key.take(8)), maxLines = 2)
                        Text(
                            stringResource(if (entry.complete) R.string.cache_complete else R.string.cache_partial,
                                capacityLabel(entry.bytes)),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    TextButton(onClick = { state.remove(entry.key) }, enabled = !state.busy) {
                        Text(stringResource(R.string.cache_delete))
                    }
                }
                HorizontalDivider()
            }
        }
    }
}

private class CacheOperations(val remove: (String?) -> Unit) {
    var usage by mutableStateOf<AudioCacheUsage?>(null)
    var result by mutableStateOf<AudioCacheRemoval?>(null)
    var busy by mutableStateOf(false)
    var operationFailed by mutableStateOf(false)
    var usageFailed by mutableStateOf(false)
}

@Composable
private fun rememberCacheOperations(cache: AudioCacheManager, includeEntries: Boolean = false): CacheOperations {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state = remember(cache) {
        lateinit var operations: CacheOperations
        operations = CacheOperations { key ->
            if (!operations.busy) {
                operations.busy = true
                operations.operationFailed = false
                operations.result = null
                scope.launch {
                    try {
                        operations.result = cache.remove(key)
                        operations.usage = cache.usage(includeEntries)
                        operations.usageFailed = false
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        operations.operationFailed = true
                    } finally {
                        operations.busy = false
                    }
                }
            }
        }
        operations
    }

    LaunchedEffect(cache, lifecycle, state) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            cache.diskRevision.collect {
                try {
                    state.usage = cache.usage(includeEntries)
                    state.usageFailed = false
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    state.usageFailed = true
                }
                delay(250) // Coalesce bursts of fragment commits and evictions.
            }
        }
    }
    return state
}

@Composable
private fun CacheOperationStatus(state: CacheOperations) {
    when {
        state.busy -> Text(stringResource(R.string.cache_cleaning))
        state.operationFailed || state.usageFailed -> ErrorText(stringResource(R.string.cache_operation_failed))
        else -> state.result?.let { result ->
            Text(
                stringResource(
                    if (result.deferred) R.string.cache_removed_deferred else R.string.cache_removed,
                    capacityLabel(result.removedBytes),
                ),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

private enum class LimitChoice { Preset, Custom, Unlimited }

@Composable
private fun CacheLimitDialog(limit: Long?, onDismiss: () -> Unit, onApply: (Long?) -> Unit) {
    var choice by rememberSaveable {
        mutableStateOf(when (limit) {
            null -> LimitChoice.Unlimited
            in CACHE_LIMITS -> LimitChoice.Preset
            else -> LimitChoice.Custom
        })
    }
    var preset by rememberSaveable { mutableStateOf(limit?.takeIf { it in CACHE_LIMITS } ?: DEFAULT_CACHE_LIMIT) }
    val custom = limit?.takeUnless { it in CACHE_LIMITS }
    var inGb by rememberSaveable { mutableStateOf(custom != null && custom % GIB == 0L) }
    var input by rememberSaveable {
        mutableStateOf(custom?.let { if (it % MIB == 0L) (it / if (inGb) GIB else MIB).toString() else "" }.orEmpty())
    }
    val parsed = customCacheLimit(input, if (inGb) GIB else MIB)
    val invalid = input.isNotEmpty() && parsed == null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.cache_limit_title)) },
        text = {
            Column(Modifier.imePadding().verticalScroll(rememberScrollState()).selectableGroup()) {
                CACHE_LIMITS.forEach { value ->
                    LimitOption(
                        capacityLabel(value),
                        choice == LimitChoice.Preset && value == preset,
                    ) {
                        preset = value
                        choice = LimitChoice.Preset
                    }
                }
                LimitOption(
                    stringResource(R.string.cache_custom),
                    choice == LimitChoice.Custom,
                ) { choice = LimitChoice.Custom }
                if (choice == LimitChoice.Custom) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        label = { Text(stringResource(R.string.cache_custom_amount)) },
                        supportingText = {
                            if (invalid) Text(stringResource(R.string.cache_custom_invalid))
                        },
                        isError = invalid,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(!inGb, { inGb = false }, { Text(stringResource(R.string.cache_unit_mb)) })
                        FilterChip(inGb, { inGb = true }, { Text(stringResource(R.string.cache_unit_gb)) })
                    }
                }
                LimitOption(
                    stringResource(R.string.cache_unlimited),
                    choice == LimitChoice.Unlimited,
                ) { choice = LimitChoice.Unlimited }
            }
        },
        confirmButton = {
            Button(
                enabled = choice != LimitChoice.Custom || parsed != null,
                onClick = {
                    onApply(when (choice) {
                        LimitChoice.Preset -> preset
                        LimitChoice.Custom -> checkNotNull(parsed)
                        LimitChoice.Unlimited -> null
                    })
                },
            ) { Text(stringResource(R.string.settings_done)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_cancel)) } },
    )
}

@Composable
private fun LimitOption(label: String, selected: Boolean, select: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .selectable(selected, onClick = select, role = Role.RadioButton),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(selected, onClick = null)
        Text(label)
    }
}

@Composable
private fun GroupTitle(label: Int) {
    Text(stringResource(label), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun CacheSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, modifier = Modifier.semantics {
            contentDescription = label
        })
    }
}

@Composable
private fun capacityLabel(bytes: Long?): String {
    if (bytes == null) return stringResource(R.string.cache_unlimited)
    val (unit, label) = when {
        bytes >= GIB -> GIB to R.string.cache_unit_gb
        bytes >= MIB -> MIB to R.string.cache_unit_mb
        else -> 1024L to R.string.cache_unit_kb
    }
    val formatted = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 3 }
        .format(bytes.toDouble() / unit)
    return stringResource(R.string.cache_capacity_unit, formatted, stringResource(label))
}
