package com.soundlayer.app

import android.net.Uri
import com.soundlayer.resolver.ResolvedMediaSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AudioLibraryTest {
    private val context = RuntimeEnvironment.getApplication()
    private val library = AudioLibrary(context)
    private fun source(part: Int) = "https://media.example/audio.wav?part=$part".let { url ->
        LibrarySource(audioCacheKey(ResolvedMediaSource(Uri.parse(url))), url, "Audio $part", "Example", 4000)
    }

    @Test
    fun completionAndDeleteKeepHistoryIndependentAcrossRestart() {
        val input = source(1)
        library.recordImport(input)
        library.updateTask(input.key) { AudioDownload(input, DownloadPhase.Running) }
        assertTrue(library.directory.mkdirs())
        library.partial(input.key).writeBytes(ByteArray(42))
        assertTrue(library.complete(input.key, input, 42))
        val reopened = AudioLibrary(context)
        reopened.recover()
        assertTrue(reopened.state.value.tasks.isEmpty())
        assertEquals(42L, reopened.state.value.bytes)
        assertTrue(reopened.downloaded(Uri.parse(input.link), input.key)?.localFile == true)
        assertTrue(reopened.deleteDownload(input.key))
        assertEquals(0L, reopened.state.value.bytes)
        assertEquals(input, reopened.state.value.history.single().source)
    }

    @Test
    fun cancelledOrTruncatedFilesCannotBeOpenedAndActiveTaskRecovers() {
        val cancelled = source(1)
        val active = source(2)
        val broken = source(3)
        assertTrue(library.directory.mkdirs())
        listOf(cancelled, active, broken).forEach { item ->
            library.partial(item.key).writeBytes(ByteArray(42))
            library.updateTask(item.key) { AudioDownload(item, DownloadPhase.Running) }
        }
        library.updateTask(cancelled.key) { it?.copy(phase = DownloadPhase.Cancelling) }
        assertFalse(library.complete(cancelled.key, cancelled, 42))
        assertTrue(library.complete(broken.key, broken, 42))
        library.file(broken.key).writeBytes(ByteArray(2))
        val reopened = AudioLibrary(context)
        reopened.recover()
        assertFalse(reopened.partial(cancelled.key).exists())
        assertNull(reopened.downloaded(Uri.parse(broken.link), broken.key))
        val resumed = reopened.state.value.tasks.single()
        assertEquals(active, resumed.source)
        assertEquals(DownloadPhase.Queued, resumed.phase)
        assertEquals(42L, resumed.bytes)
    }

    @Test
    fun historyDeduplicatesTheRepresentationAndRetainsSeparateParts() {
        val first = source(1)
        val second = source(2)
        library.recordImport(first)
        library.recordImport(second)
        library.recordImport(first.copy(name = "Updated"))
        assertEquals(listOf(first.key, second.key), library.state.value.history.map { it.source.key })
        assertEquals("Updated", library.state.value.history.first().source.name)
        assertTrue(library.directory.mkdirs())
        library.updateTask(first.key) { AudioDownload(first, DownloadPhase.Running) }
        library.partial(first.key).writeBytes(ByteArray(16))
        assertTrue(library.complete(first.key, first, 16))
        library.deleteHistory()
        assertTrue(library.state.value.history.isEmpty())
        assertNotNull(library.downloaded(Uri.parse(first.link), first.key))
        assertNull(library.downloaded(Uri.parse(second.link), second.key))
    }
}
