---
name: android-audio-release
description: Maintain, diagnose, or archive Kotlin Android audio apps with Media3 playback, disk caching, and ADB verification. Use for player lifecycle, stream recovery, Gradle failures, device regression checks, and Android release baselines.
---

# Android audio development and release

1. Read the repository instructions, release baseline, and latest development-log index. Inspect Git status and the affected module boundaries. Select the smallest build and device checks that can disprove the intended change. For an archive, distinguish current build evidence from compatible results already recorded for the same code and variants.
2. Keep persistent track configuration separate from playback state and UI drafts. Use stable track IDs across list reordering and UI recreation. Give a service or other lifecycle owner responsibility for players, focus and cancellation. Keep temporary stream URLs and credentials out of persisted track state unless the product explicitly requires them.
3. Have playback, buffering and disk cache report separate facts. Test cache identity and eviction independently of the player clock. Check failure and cancellation paths before expanding device coverage. Read [playback and cache](references/playback-and-cache.md) when working on audio, recovery or data sources.
4. Use the repository's Gradle Wrapper, compatible JDK and configured SDK. Run the relevant assemble, lint and test tasks together. Record completed executions and up-to-date results separately. Read [build, device and release](references/build-device-release.md) when diagnosing build failures, interpreting device evidence or preparing a tag.
5. For a release baseline, verify the staged paths, package/version identity, installer signature and checksum. Match the certificate for an in-place upgrade. Keep local keys, logs and device evidence out of Git. Tag the reviewed source and preserve the artifact-to-commit mapping. Push or publish only within the user's authorization.

Reuse the narrowest trustworthy evidence. A compilation result establishes compilation. A screenshot establishes displayed state. Active audio outputs plus advancing position establish playback activity. Audible quality and device-wide compatibility require their own evidence. Retest a known failure path or a changed boundary before repeating a whole acceptance sweep.

For the source repository's concrete classes, limits, and conventions, read [SoundLayer mapping](references/soundlayer.md).
