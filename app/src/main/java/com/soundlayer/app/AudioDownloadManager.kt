package com.soundlayer.app

import android.content.Context
import android.content.Intent
import android.app.Application
import android.os.SystemClock
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

internal class AudioDownloadManager private constructor(private val context: Application) {
    private val library = AudioLibrary.get(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val transfer = AudioDownloadTransfer(context, library)
    private val workers = mutableMapOf<String, Job>()
    private val awaitingPermission = mutableListOf<LibrarySource>()
    private val mutablePermissionRequested = MutableStateFlow(false)
    val permissionRequested = mutablePermissionRequested.asStateFlow()
    private val mutableWorking = MutableStateFlow(false)
    val working = mutableWorking.asStateFlow()
    private val mutableMessages = MutableSharedFlow<Int>(extraBufferCapacity = 8)
    val messages = mutableMessages.asSharedFlow()
    val state = library.state
    private var active = false
    private val recovery = scope.launch {
        withContext(Dispatchers.IO) {
            library.recover()
            migrate()
        }
        if (library.storage.needsPermission(null) && state.value.downloads.any { it.available && it.reference == null }) {
            mutablePermissionRequested.value = true
        }
    }

    private fun migrate() {
        val failures = library.migrateDownloads(transfer::materialize)
        if (failures > 0) feedback(R.string.download_migration_failed)
    }

    fun permissionReturned(granted: Boolean) {
        mutablePermissionRequested.value = false
        val sources = awaitingPermission.toList()
        awaitingPermission.clear()
        if (!granted) {
            feedback(R.string.download_permission)
            return
        }
        scope.launch {
            recovery.join()
            withContext(Dispatchers.IO) { migrate() }
            sources.forEach(::enqueue)
            restore()
        }
    }

    fun restore() {
        scope.launch {
            recovery.join()
            withContext(Dispatchers.IO) { library.reconcileDownloads() }
            if (state.value.tasks.any { it.phase == DownloadPhase.Queued }) startService()
        }
    }

    fun enqueue(source: LibrarySource) {
        scope.launch {
            recovery.join()
            withContext(Dispatchers.IO) { library.reconcileDownloads() }
            val destination = library.storage.tree.value
            val existing = state.value.task(source)
            when {
                state.value.download(source) != null -> feedback(R.string.downloaded)
                existing == null && library.storage.needsPermission(destination) -> {
                    awaitingPermission.add(source)
                    mutablePermissionRequested.value = true
                }
                existing == null -> {
                    try {
                        library.updateTask(source.key, durable = true) { AudioDownload(source, destination = destination) }
                        feedback(R.string.download_added)
                        startService()
                    } catch (_: IOException) {
                        feedback(R.string.download_storage)
                    }
                }
                existing.phase in setOf(DownloadPhase.Paused, DownloadPhase.Failed) -> {
                    resume(existing.source.key)
                }
                else -> feedback(existing.phase.label)
            }
        }
    }

    suspend fun resolveDownload(input: String): SourceResolution {
        val start = SystemClock.elapsedRealtime()
        val result = NetworkSourceController.create(context).resolve(input)
        if (BuildConfig.DEBUG) Log.d("SoundLayerDownload", "${result.stream?.cacheKey?.take(12)} " +
            "inputResolveMs=${SystemClock.elapsedRealtime() - start} error=${result.error}")
        return result
    }

    fun pause(key: String) {
        library.updateTask(key) { task ->
            task?.takeIf { it.phase == DownloadPhase.Running || it.phase == DownloadPhase.Queued }
                ?.copy(phase = DownloadPhase.Paused, speed = 0) ?: task
        }
        workers[key]?.cancel()
    }

    fun resume(key: String) {
        val task = state.value.tasks.firstOrNull { it.source.key == key } ?: return
        if (library.storage.needsPermission(task.destination)) {
            awaitingPermission.add(task.source)
            mutablePermissionRequested.value = true
            return
        }
        library.updateTask(key) { task ->
            task?.takeIf { it.phase == DownloadPhase.Paused || it.phase == DownloadPhase.Failed }
                ?.copy(phase = DownloadPhase.Queued, speed = 0, problem = null) ?: task
        }
        if (state.value.tasks.any { it.phase == DownloadPhase.Queued }) startService()
    }

    fun cancel(key: String) {
        library.updateTask(key) { it?.copy(phase = DownloadPhase.Cancelling, speed = 0) }
        workers[key]?.cancel()
        if (key !in workers) cleanCancelled(key)
    }

    private fun cleanCancelled(key: String) {
        if (state.value.tasks.none { it.source.key == key && it.phase == DownloadPhase.Cancelling }) return
        scope.launch {
            val removed = withContext(Dispatchers.IO) {
                val part = library.partial(key)
                !part.exists() || part.deleteRecursively()
            }
            library.updateTask(key) { task ->
                if (removed) null else task?.copy(phase = DownloadPhase.Failed, problem = DownloadProblem.Storage)
            }
            feedback(if (removed) R.string.download_cancelled else R.string.download_storage)
        }
    }

    fun serviceStarted() {
        active = true
        scope.launch { recovery.join(); schedule() }
    }

    fun serviceStopped(timedOut: Boolean = false) {
        active = false
        state.value.tasks.filter { it.phase == DownloadPhase.Running || it.phase == DownloadPhase.Queued }
            .forEach { task ->
                library.updateTask(task.source.key) { current ->
                    current?.copy(phase = if (timedOut) DownloadPhase.Failed else DownloadPhase.Queued,
                        speed = 0, problem = if (timedOut) DownloadProblem.Background else null)
                }
            }
        workers.values.forEach(Job::cancel)
    }

    private fun startService() {
        if (active) {
            schedule()
            return
        }
        try {
            ContextCompat.startForegroundService(context, Intent(context, AudioDownloadService::class.java))
        } catch (_: IllegalStateException) {
            serviceStopped(timedOut = true)
            feedback(R.string.download_background_unavailable)
        }
    }

    private fun schedule() {
        if (!active) return
        state.value.tasks.filter { it.phase == DownloadPhase.Queued && it.source.key !in workers }
            .take((MAX_TRANSFERS - workers.size).coerceAtLeast(0))
            .forEach { task ->
                val key = task.source.key
                val running = task.copy(phase = DownloadPhase.Running)
                library.updateTask(key) { running }
                mutableWorking.value = true
                workers[key] = scope.launch {
                    try {
                        val finished = transfer.run(running)
                        if (finished) {
                            val audio = state.value.download(task.source)
                            feedback(if (audio?.adaptive == true) R.string.download_in_app_only else R.string.download_complete)
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        val (problem, bytes) = withContext(Dispatchers.IO) {
                            transfer.problem(error) to storedBytes(library.partial(key))
                        }
                        library.updateTask(key) {
                            if (it?.phase != DownloadPhase.Running) it else it.copy(
                                phase = DownloadPhase.Failed, speed = 0, problem = problem, bytes = bytes,
                            )
                        }
                        if (state.value.task(task.source)?.phase == DownloadPhase.Failed) {
                            feedback(problem.label)
                        }
                    } finally {
                        withContext(NonCancellable) {
                            withContext(Dispatchers.IO) {
                                library.updateTask(key) {
                                    if (it?.phase == DownloadPhase.Paused || it?.phase == DownloadPhase.Queued) {
                                        it.copy(bytes = storedBytes(library.partial(key)), speed = 0)
                                    } else it
                                }
                            }
                            workers.remove(key)
                            cleanCancelled(key)
                            schedule()
                            mutableWorking.value = workers.isNotEmpty()
                        }
                    }
                }
            }
    }

    fun feedback(@StringRes message: Int) {
        mutableMessages.tryEmit(message)
    }

    companion object {
        private const val MAX_TRANSFERS = 2
        private var instance: AudioDownloadManager? = null

        @Synchronized
        fun get(context: Context): AudioDownloadManager = instance
            ?: AudioDownloadManager(context.applicationContext as Application)
            .also { instance = it }
    }
}
