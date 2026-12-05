# Playback and cache

## Kotlin boundaries

- Store source identity, display name, volume and mute. Keep elapsed position, buffering and errors in runtime state. Track playing, pending play and pause separately where actions can race with preparation.
- Keep resolvers behind an interface returning structured sources and failures. Let the player own buffering and seeks. Make source changes transactional where practical. Prepare a candidate channel and commit it once decodable. Cancel or release a failed candidate and leave the former channel available.
- Use one coordinator for process-wide focus and media controls. Each track owns its gain and loop policy. Detach listeners or ignore stale callbacks when replacing or releasing a player. Persist imported document URI permissions and test that access survives process restart.
- Choose Kotlin extension and delegation mechanisms with runtime interop in mind. A build can pass even when a Java interface default method is missing from a delegating wrapper. For Media3 load control, prefer a supported implementation or subclass and add a player-construction regression test when changing the boundary.

## Stream recovery

- Start by separating a source resolution failure, a server response, a cache hit, and a decoder failure. A 200 response can mean a server ignored Range. Verify which byte offsets the request and data source actually used.
- For temporary URLs, refresh only on relevant failures and bound retry attempts. Reuse the cache across refreshed transport URLs only when representation identity and version still match. Treat clean EOF, bad HTTP ranges and interrupted MP4 parsing as distinct cases.
- For interrupted containers, check cached bytes against a controlled source before assuming corruption. If bytes match but recovery fails inside the decoder, try rebuilding media/decoder state at the saved position, then test progress and isolation from other tracks. Preserve cancellation so replacing a source cannot revive stale requests.

## On-disk caching

- Keep one cache owner per directory. Give progressive sources stable representation keys and segmented sources the required segment and byte-range identity. Give user-facing settings a single capacity policy when tracks share storage.
- Synchronize LRU, fragment writes, read leases and deletion. Defer eviction of files currently in use. Measure actual released space and recheck caps once leases close. Model low storage with an injectable availability value and a controlled fixture before attempting device-level pressure tests.
- Cover Range responses, ignored Range, incomplete or stale fragments, concurrent readers/writers, eviction, and offline gaps with controlled tests. Prefer a local HTTP fixture with deterministic bytes. Test platform-specific parsing on a device only where the runtime or actual service matters.
- Keep disk footprint separate from buffered duration. A progress bar can show time currently ready to play while the disk contains disjoint byte ranges. For offline claims, include container indexes plus the selected manifests, initialization ranges and media segments.
