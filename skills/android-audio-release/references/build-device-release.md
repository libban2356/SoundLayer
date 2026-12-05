# Build, device verification and release

## Build and failure isolation

- Confirm Wrapper, JDK and SDK versions and the matching app variants before treating a Gradle failure as a source defect. Check the first actionable failure. A daemon loopback error points to local process communication. A missing SDK package or dependency is a different failure. Use the permitted local connection or already-populated caches before reinstalling the toolchain or changing dependencies.
- Investigate compile errors, Lint, unit tests and artifact installation separately. A resource annotation on a Kotlin suspend return can be checked by Lint against the lowered JVM return type. Inspect the report before changing the API contract. Avoid baseline changes that obscure a new failure.
- Reuse build outputs confirmed by Gradle up-to-date checks. Read task summaries and structured test reports before full logs. Use the app's supported installation variant. Sign and verify the assembled file before using its checksum.

## ADB and UI

- On a daily-use device, keep debugging in a variant with its own application ID and a distinguishable label. Verify the target device, package and variant before install, force-stop or data operations. If an upgrade reports a signature mismatch, check signing provenance. Avoid clearing or uninstalling the daily package as a recovery step.
- Preserve the original device settings before changing screen timeout, system appearance or other state. Restore them after the check, using a cleanup block. Restore the normal stay-on policy before testing screen-off playback.
- Start with a scoped UI hierarchy for stable states. First check the foreground window and keyboard state when a tap seems ineffective. For a rapidly updating timeline, obtain coordinates from a stable layout and use a targeted screenshot or a media-session and playback check. Repeating a full idle-dependent UI dump will not resolve an animation-driven idle timeout.
- A screenshot can confirm theme, insets, keyboard avoidance, menus and control placement. Compare the same view in each relevant layout or mode. Derive a gesture target from a fresh layout. Confirm persistence or playback progress using observable state after the gesture.
- Check system media session activity, playback progress and active output counts as distinct signals. The media-button target can still name a recently stopped session. Filter device logs by app or relevant component and record only the relevant time window. Verify separately when listening quality is a requirement.

## Archiving

- Review worktree, current commit, existing tags and staged diff. Keep artifact, credentials, local settings and raw device evidence out of the commit. Preserve unrelated user changes and history. Use an annotated tag pointing to the confirmed archive commit.
- Set the public version label and a version code compatible with upgrade history. Inspect the actual APK manifest and signing certificate. Record the checksum of the signed artifact and its source revision. A development-signed package can verify and install locally without being the public distribution artifact.
- Confirm corresponding source, applicable notices, and signing policy before public distribution. Exact reproducibility may require the build environment, dependencies and signer in addition to the source tag.
- Keep a short log index and date-stamped entries with evidence, attempts and resulting decisions. Distinguish passed, failed, pending, and prior evidence carried forward. Save device-specific outputs in permitted local storage. On resumption, read the index and relevant entry before re-running commands or retrieving large logs.
