
package com.soundlayer.app

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.edit

internal enum class AppTheme(val label: Int, val icon: Int) {
    SYSTEM(R.string.theme_system, R.drawable.ic_device),
    LIGHT(R.string.theme_light, R.drawable.ic_sun),
    DARK(R.string.theme_dark, R.drawable.ic_moon);
}

internal class ThemePreferences(context: Context) {
    private val preferences = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
    var mode: AppTheme
        get() = AppTheme.entries.firstOrNull { it.name == preferences.getString("theme", null) } ?: AppTheme.SYSTEM
        set(value) = preferences.edit { putString("theme", value.name) }
}

private val LightMixerColors = lightColorScheme(
    primary = Color(0xFF286647),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFC8ECDD),
    onPrimaryContainer = Color(0xFF103C2A),
    secondaryContainer = Color(0xFFCFE8D8),
    surface = Color(0xFFF7FAF7),
    background = Color(0xFFF7FAF7),
    onBackground = Color(0xFF18221C),
    onSurface = Color(0xFF18221C),
    onSurfaceVariant = Color(0xFF46574D),
    outline = Color(0xFF687A70),
    outlineVariant = Color(0xFFBACAC0),
    onSecondaryContainer = Color(0xFF153727),
    surfaceContainerLow = Color(0xFFEFF5F0),
    surfaceContainerHigh = Color(0xFFE1ECE4),
    surfaceContainerHighest = Color(0xFFD9E6DD),
    inverseSurface = Color(0xFF28372F),
    inverseOnSurface = Color(0xFFE8F2EB),
    inversePrimary = Color(0xFFB5F1D0),
    surfaceContainer = Color(0xFFE9F0EB),
)

private val DarkMixerColors = darkColorScheme(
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
    surfaceContainerLow = Color(0xFF191E1B),
    surfaceContainerHigh = Color(0xFF29322D),
    surfaceContainerHighest = Color(0xFF333E37),
    primaryContainer = Color(0xFF214A36),
    onPrimaryContainer = Color(0xFFC5F6D9),
    inverseSurface = Color(0xFFDDE6DF),
    inverseOnSurface = Color(0xFF26332B),
    inversePrimary = Color(0xFF286647),
    error = Color(0xFFFFB4AB),
)

@Composable
internal fun AppTheme.useDarkColors(): Boolean = when (this) {
    AppTheme.SYSTEM -> isSystemInDarkTheme()
    AppTheme.LIGHT -> false
    AppTheme.DARK -> true
}

@Composable
internal fun SoundLayerTheme(dark: Boolean, content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (dark) DarkMixerColors else LightMixerColors, content = content)
}

@Composable
internal fun ThemeSetting(theme: AppTheme, onThemeChanged: (AppTheme) -> Unit) {
    var showDialog by rememberSaveable { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text(stringResource(R.string.app_theme)) },
        supportingContent = { Text(stringResource(theme.label)) },
        modifier = Modifier.clickable(role = Role.Button) { showDialog = true },
    )
    if (showDialog) {
        AlertDialog(
            onDismissRequest = { showDialog = false },
            title = { Text(stringResource(R.string.app_theme)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                    listOf(AppTheme.LIGHT, AppTheme.DARK, AppTheme.SYSTEM).forEach { mode ->
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .selectable(selected = theme == mode, role = Role.RadioButton) {
                                    onThemeChanged(mode)
                                    showDialog = false
                                },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            RadioButton(selected = theme == mode, onClick = null)
                            Icon(painterResource(mode.icon), null)
                            Text(stringResource(mode.label))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDialog = false }) { Text(stringResource(R.string.settings_cancel)) }
            },
        )
    }
}
