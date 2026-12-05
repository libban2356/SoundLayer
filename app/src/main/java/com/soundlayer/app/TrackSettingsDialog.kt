
package com.soundlayer.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.soundlayer.resolver.UrlNormalizer
import kotlinx.coroutines.launch

@Composable
internal fun TrackSettingsDialog(
    config: TrackConfig,
    onDismiss: () -> Unit,
    onSave: suspend (String, String?) -> Int?,
) {
    val source = config.source
    var name by rememberSaveable { mutableStateOf(config.name) }
    var link by rememberSaveable { mutableStateOf((source as? TrackSource.Network)?.link.orEmpty()) }
    var error by rememberSaveable { mutableStateOf<Int?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val invalidName = error == R.string.source_name_required
    SourceDialog(
        title = R.string.source_settings,
        type = source.typeLabel,
        icon = R.drawable.ic_settings,
        confirm = R.string.source_save,
        onDismiss = onDismiss,
        saving = saving,
        onConfirm = {
            when {
                name.isBlank() -> error = R.string.source_name_required
                source is TrackSource.Network && link != source.link && UrlNormalizer.parse(link) == null ->
                    error = R.string.network_invalid_link
                else -> {
                    saving = true
                    error = null
                    scope.launch {
                        try {
                            error = onSave(name, link.takeIf { source is TrackSource.Network })
                            if (error == null) onDismiss()
                        } finally {
                            saving = false
                        }
                    }
                }
            }
        },
    ) {
        OutlinedTextField(name, { name = it; error = null }, Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.source_name)) },
            singleLine = true, enabled = !saving, isError = invalidName,
            supportingText = if (invalidName) ({ Text(stringResource(R.string.source_name_required)) }) else null)
        if (source is TrackSource.Network) {
            UrlField(link, { link = it; error = null }, enabled = !saving, error = error?.takeUnless { invalidName })
        }
    }
}

@Composable
internal fun AddNetworkDialog(onDismiss: () -> Unit, onAdd: (String) -> Unit) {
    var link by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf<Int?>(null) }
    SourceDialog(
        title = R.string.add_network_source,
        icon = R.drawable.ic_link,
        confirm = R.string.network_resolve,
        onDismiss = onDismiss,
        onConfirm = { if (UrlNormalizer.parse(link) == null) error = R.string.network_invalid_link else onAdd(link) },
    ) {
        UrlField(link, { link = it; error = null }, error = error)
    }
}

@Composable
internal fun DirectDownloadDialog(manager: AudioDownloadManager, onDismiss: () -> Unit) {
    var link by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf<Int?>(null) }
    var resolving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val fallbackName = stringResource(R.string.download_audio)
    SourceDialog(R.string.download_audio, R.drawable.ic_download, R.string.downloads, onDismiss,
        saving = resolving, confirmEnabled = link.isNotBlank(),
        onConfirm = {
            resolving = true
            scope.launch {
                try {
                    val result = manager.resolveDownload(link)
                    val stream = result.stream
                    if (stream == null) {
                        error = result.error ?: R.string.network_invalid_link
                    } else {
                        manager.enqueue(LibrarySource(stream.cacheKey, link.trim(),
                            stream.source.title ?: stream.original.lastPathSegment ?: fallbackName, stream.source.artist,
                            sourceId = stream.link?.takeUnless { it.shortLink }?.sourceId))
                        onDismiss()
                    }
                } finally {
                    resolving = false
                }
            }
        },
    ) {
        UrlField(link, { link = it; error = null }, enabled = !resolving, error = error)
    }
}

@Composable
private fun UrlField(link: String, onChange: (String) -> Unit, enabled: Boolean = true, error: Int?) {
    OutlinedTextField(link, onChange, Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.source_link)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        minLines = 2, maxLines = 4, enabled = enabled, isError = error != null,
        supportingText = { Text(stringResource(error ?: R.string.network_url)) })
}

@Composable
private fun SourceDialog(
    title: Int,
    icon: Int,
    confirm: Int,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    type: Int? = null,
    saving: Boolean = false,
    confirmEnabled: Boolean = true,
    fields: @Composable () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(decorFitsSystemWindows = false)) {
        Box(Modifier.imePadding().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
            Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(
                        Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(painterResource(icon), null, tint = MaterialTheme.colorScheme.primary)
                        Text(stringResource(title), style = MaterialTheme.typography.headlineSmall)
                        type?.let {
                            Text(stringResource(it), style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        fields()
                        if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    val focus = LocalFocusManager.current
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                        TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_cancel)) }
                        Button(enabled = !saving && confirmEnabled, onClick = { focus.clearFocus(); onConfirm() }) {
                            Text(stringResource(confirm))
                        }
                    }
                }
            }
        }
    }
}
