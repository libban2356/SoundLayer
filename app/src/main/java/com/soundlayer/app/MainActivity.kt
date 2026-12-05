package com.soundlayer.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.core.net.toUri
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    private val library by lazy { AudioLibrary.get(this) }
    private val downloads by lazy { AudioDownloadManager.get(this) }
    private val mixer by lazy { ViewModelProvider(this)[MixerViewModel::class.java] }
    private val selectAudio = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        mixer.pickerReturned(if (result.resultCode == RESULT_OK) result.data?.data else null)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        volumeControlStream = AudioManager.STREAM_MUSIC
        setContent {
            val preferences = remember { ThemePreferences(applicationContext) }
            var theme by remember { mutableStateOf(preferences.mode) }
            val dark = theme.useDarkColors()
            val playback by mixer.service.collectAsStateWithLifecycle()
            SideEffect {
                val transparent = android.graphics.Color.TRANSPARENT
                val style = if (dark) SystemBarStyle.dark(transparent)
                    else SystemBarStyle.light(transparent, android.graphics.Color.BLACK)
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            SoundLayerTheme(dark) {
                SoundLayerNavigation(
                    cache = AudioCacheManager.get(applicationContext),
                    library = library,
                    manager = downloads,
                    engine = playback?.engine,
                    theme = theme,
                    onThemeChanged = { theme = it; preferences.mode = it },
                    openLink = { openPlatformLink(it.toUri()) },
                ) { audio, openMenu, openTask ->
                    playback?.let { service ->
                        val state by service.engine.state.collectAsStateWithLifecycle()
                        MixerScreen(state, service.engine, openMenu, ::openAudioPicker, ::openPlatformLink,
                            audio, downloads, openTask)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        downloads.restore()
    }

    private fun openPlatformLink(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.network_no_link_handler, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openAudioPicker() {
        try {
            selectAudio.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "audio/*"
                putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            })
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.picker_unavailable, Toast.LENGTH_SHORT).show()
        }
    }
}
