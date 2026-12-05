package com.soundlayer.app

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.IBinder
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MixerViewModel(application: Application) : AndroidViewModel(application) {
    private val resolver = application.contentResolver
    private val mutableService = MutableStateFlow<MixerPlaybackService?>(null)
    val service = mutableService.asStateFlow()
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val service = (binder as MixerPlaybackService.LocalBinder).service
            mutableService.value = service
        }

        override fun onServiceDisconnected(name: ComponentName) {
            mutableService.value = null
        }
    }
    private val bound = application.bindService(
        Intent(application, MixerPlaybackService::class.java), connection, Context.BIND_AUTO_CREATE,
    )

    fun pickerReturned(uri: Uri?) {
        if (uri == null || uri.scheme != "content") return
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Providers can grant temporary access only. Playback will report a read error if it expires.
        }
        viewModelScope.launch {
            val name = withContext(Dispatchers.IO) { displayName(uri) }
            service.value?.engine?.addDocument(
                name ?: getApplication<Application>().getString(R.string.local_audio), uri,
            )
        }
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

    override fun onCleared() {
        if (bound) getApplication<Application>().unbindService(connection)
    }
}
