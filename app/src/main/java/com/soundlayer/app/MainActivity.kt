package com.soundlayer.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    private val mixer by lazy { ViewModelProvider(this)[MixerViewModel::class.java] }
    private val selectAudio = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        mixer.pickerReturned(if (result.resultCode == RESULT_OK) result.data?.data else null)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) mixer.resumeAfterPickerIfReady()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        volumeControlStream = AudioManager.STREAM_MUSIC
        setContent {
            val playback by mixer.service.collectAsStateWithLifecycle()
            SoundLayerNavigation(
                cache = AudioCacheManager.get(applicationContext),
                openLink = { openPlatformLink(it.toUri()) },
            ) { openMenu ->
                playback?.let { service ->
                    val engine = service.engine
                    val state by engine.state.collectAsStateWithLifecycle()
                    MixerScreen(
                        state = state,
                        onOpenMenu = openMenu,
                        networkContent = {
                            NetworkAudioCard(
                                sources = service.sources,
                                network = engine.network,
                                onOpenLink = ::openPlatformLink,
                                onPlay = engine::playNetwork,
                                onSeek = service::seekNetwork,
                                modifier = it,
                            )
                        },
                        onAdd = ::openAudioPicker,
                        onPlayPause = { if (state.wantsPlayback) engine.pause() else engine.play() },
                        onVolumeChange = engine::setVolume,
                        onRemove = engine::removeTrack,
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        mixer.setForeground(true)
    }

    override fun onPostResume() {
        super.onPostResume()
        mixer.resumeAfterPickerIfReady()
    }

    override fun onStop() {
        if (!isChangingConfigurations) mixer.setForeground(false)
        super.onStop()
    }

    private fun openPlatformLink(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.network_no_link_handler, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openAudioPicker() {
        mixer.openingPicker()
        try {
            selectAudio.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "audio/*"
                putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            })
        } catch (_: ActivityNotFoundException) {
            mixer.pickerReturned(null)
            mixer.resumeAfterPickerIfReady()
            Toast.makeText(this, R.string.picker_unavailable, Toast.LENGTH_SHORT).show()
        }
    }
}
