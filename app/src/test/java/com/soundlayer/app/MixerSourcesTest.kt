
package com.soundlayer.app

import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MixerSourcesTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun migratesLegacyLinkOnceAndRetainsAnEmptyMixer() {
        val legacy = context.getSharedPreferences("network_audio", Context.MODE_PRIVATE)
        val link = "https://example.org/audio.wav"
        legacy.edit { putString("video_url", link) }

        val store = MixerSourceStore(context)
        val initial = store.load()
        assertEquals(TrackSource.Sample.entries, initial.take(2).map { it.source })
        assertEquals(TrackSource.Network(link), initial.last().source)
        assertEquals(initial.size, initial.map { it.id }.distinct().size)

        store.save(emptyList())
        assertTrue(MixerSourceStore(context).load().isEmpty())
    }

    @Test
    fun preservesOrderNamesSourcesMuteAndVolumeWithoutPersistingPlayback() {
        val network = TrackConfig(21, "Original", TrackSource.Network("https://example.org/a.ogg?file=one"),
            0.65f, muted = true, customName = "Reading")
        val sample = TrackConfig(3, "Rain", TrackSource.Sample.RAIN, 0.3f, customName = "Gentle rain")
        val local = TrackConfig(7, "Original.wav", TrackSource.Document(Uri.parse("content://example.org/audio")),
            0.4f, customName = "Local recording")
        val original = listOf(network, sample, local)
        MixerSourceStore(context).save(original)

        val restored = MixerSourceStore(context).load()
        assertEquals(original, restored)
        assertEquals(0f, restored.first().gain)
        assertEquals(0.65f, restored.first().copy(muted = false).gain)
        val idle = MixerState(restored.map { TrackState(it) })
        assertFalse(idle.wantsPlayback)
        assertNull(idle.notificationTrack)
    }

    @Test
    fun pendingIntentCountsForGlobalPlayAndMediaTrackDoesNotFollowSortOrder() {
        val local = TrackState(TrackConfig(0, "Rain", TrackSource.Sample.RAIN, 0.3f), wantsPlayback = true)
        val network = TrackState(
            TrackConfig(1, "Online", TrackSource.Network("https://example.org/audio.wav"), 0.4f),
            wantsPlayback = true, resolving = true,
        )

        val pending = MixerState(listOf(local.copy(wantsPlayback = false), network))
        assertTrue(pending.wantsPlayback)
        assertEquals(network.id, pending.notificationTrack?.id)
        assertEquals(network, MixerState(listOf(local, network)).notificationTrack)
        assertEquals(network, MixerState(listOf(network, local)).notificationTrack)
        assertEquals(local, MixerState(listOf(local, network.copy(wantsPlayback = false))).notificationTrack)
    }

    @Test
    fun themeDefaultsToSystemAndPersistsIndependently() {
        val mixer = MixerSourceStore(context)
        val original = mixer.load()
        assertEquals(AppTheme.SYSTEM, ThemePreferences(context).mode)
        ThemePreferences(context).mode = AppTheme.DARK
        assertEquals(AppTheme.DARK, ThemePreferences(context).mode)
        ThemePreferences(context).mode = AppTheme.LIGHT
        assertEquals(AppTheme.LIGHT, ThemePreferences(context).mode)
        assertEquals(original, mixer.load())
    }
}
