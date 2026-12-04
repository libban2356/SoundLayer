package com.soundlayer.app

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MixerViewModel(application: Application) : AndroidViewModel(application) {
    private val resolver = application.contentResolver
    private val engine = MixerEngine(application)
    val state = engine.state
    private var resumeAfterPicker = false
    private var pickerResultPending = false

    init {
        engine.addTrack(application.getString(R.string.rain), TrackSource.Sample(R.raw.rain))
        engine.addTrack(application.getString(R.string.brown_noise), TrackSource.Sample(R.raw.brown_noise))
    }

    fun play() = engine.play()

    fun pause() = engine.pause()

    fun setVolume(id: Long, volume: Float) = engine.setVolume(id, volume)

    fun removeTrack(id: Long) = engine.removeTrack(id)

    fun openingPicker() {
        resumeAfterPicker = state.value.wantsPlayback
        pickerResultPending = false
        engine.pause()
    }

    fun pickerReturned(uri: Uri?) {
        pickerResultPending = true
        if (uri == null || uri.scheme != "content") return
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Providers can grant temporary access only. Playback will report a read error if it expires.
        }
        viewModelScope.launch {
            val name = withContext(Dispatchers.IO) { displayName(uri) }
            engine.addTrack(name ?: getApplication<Application>().getString(R.string.local_audio), TrackSource.Document(uri))
        }
    }

    fun resumeAfterPickerIfReady() {
        if (!pickerResultPending) return
        pickerResultPending = false
        val shouldResume = resumeAfterPicker
        resumeAfterPicker = false
        if (shouldResume) engine.play()
    }

    private fun displayName(uri: Uri): String? {
        return try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) cursor.getString(index)?.takeIf { it.isNotBlank() } else null
            }
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    override fun onCleared() = engine.release()
}
