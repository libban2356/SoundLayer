package com.soundlayer.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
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
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        volumeControlStream = AudioManager.STREAM_MUSIC
        setContent {
            val state by mixer.state.collectAsStateWithLifecycle()
            MixerScreen(
                state = state,
                onAdd = ::openAudioPicker,
                onPlayPause = { if (state.wantsPlayback) mixer.pause() else mixer.play() },
                onVolumeChange = mixer::setVolume,
                onRemove = mixer::removeTrack,
            )
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        mixer.resumeAfterPickerIfReady()
    }

    override fun onStop() {
        if (!isChangingConfigurations) mixer.pause()
        super.onStop()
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
