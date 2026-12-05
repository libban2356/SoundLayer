# SoundLayer mapping

These are SoundLayer v0.1.0 conventions. Other projects can use different variants, storage sizes or service policies.

| Area | SoundLayer location or rule |
| --- | --- |
| UI and state | `MixerScreen`, `MixerReorderState`, `TrackSettingsDialog`, `SoundLayerTheme` and the persistent store in `MixerSources.kt` |
| Playback ownership | `MixerPlaybackService` owns `MixerEngine`. Independent local and network channels share audio focus. The system media action pauses the mix. |
| Source resolution | `:source-resolver` wraps yt-dlp, with Commons and HTTPS routing in the app. A bundled Python zipapp, EJS and QuickJS have to be treated as a compatible set. Diagnose a parser error separately from a CDN or decoder error. |
| Cache | `AudioCacheManager` shares Media3 SimpleCache. The default cap is 200 MB. Ordinary links use the full address except the fragment, while recognized providers and Commons use representation-aware keys. |
| Test isolation | `com.soundlayer.app.test` is the Debug variant. `com.soundlayer.app` is the daily-use Release package. `AGENTS.md` sets the local ADB and logging rules. |
| Baseline checks | Use the build and installation sections in `README.md` and the task-specific evidence in the local `dev_logs/INDEX.md`. `AudioCacheTest` and `MixerSourcesTest` cover cache behavior, model persistence and migration. |

When triaging a playback regression, distinguish the resolver, transport/cache and player first. In prior testing, signed CDN errors required checking runtime compatibility and HTTP handling. That validation did not isolate the contribution of each change. An interrupted container read recovered from the saved position after rebuilding extractor state. Cache deletion and parser recovery remained separate concerns.

Keep debugger, emulator and ADB settings out of product configuration. Review binary build materials and notices for the bundled resolver runtime before creating a public distribution artifact.
