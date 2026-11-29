# ADR 0001: Whole-Server Metadata Prefetch for Offline Android Auto Navigation

- **Status:** Accepted
- **Date:** 2026-11-29
- **Deciders:** Project owner, agent
- **Scope:** DSub2000 custom fork

## Context

Android Auto browsing (`SessionLibrary`) must be fast and usable in a car, where
connectivity is poor or absent. Current behavior makes navigation network-dependent:

1. Album list nodes (`ty-*`) call `getAlbumList(..., refresh=true)` — forced network.
   `CachedMusicService.getAlbumList` serializes results but is network-first with an
   IOException-only fallback, so flaky (not dead) network still stalls navigation.
2. Library/artist nodes (`library`, `mf-*`) call `getIndexes(..., refresh=true)` — forced
   network; the existing disk `.ser` cache is bypassed.
3. Artist/album/folder levels use stale-while-revalidate from disk `.ser` files, but only
   for items previously browsed on the device.
4. Search (`search3`) is network-only.

Per-item metadata `.ser` files (kryo, in the internal cache dir) already exist as the
persistence layer; they are written by `CachedMusicService` on every successful fetch.

The existing "Sync library" toggle (`LibrarySyncAdapter`) was evaluated and rejected as
a solution: it downloads and pins **all audio files** (unbounded storage; pinned files are
exempt from `CacheCleaner`). It stays in the fork, disabled by default.

## Decision

1. **Metadata-only sync adapter** (`MetadataSyncAdapter`, authority
   `<applicationId>.metadata.provider`) reusing `SubsonicSyncAdapter` (Wi-Fi gating,
   battery guard, per-server loop). Per sync run it:
   - refreshes the artist/index level (`getIndexes(..., refresh=true)`, 1 call);
   - walks artists → albums (tag browsing) or directories recursively (folder browsing),
     fetching with `refresh=true` through `CachedMusicService`, which persists each
     response as the standard `.ser` files;
   - skips items whose `.ser` file is younger than 24 h (`METADATA_FRESH_MS`) — periodic
     syncs then cost ~1 call per new/stale item, not the whole tree; interruptions resume
     on the next run because missing `.ser` files are always fetched;
   - rebuilds a local SQLite search index (`MetadataIndexDatabase`) **from the `.ser`
     store only** — the index build is a pure offline operation and stays consistent with
     whatever the walk completed.
2. **Browse tree reads cache first:** `SessionLibrary` passes `refresh=false` for `ty-*`
   and `library`/`mf-*`; `CachedMusicService.getAlbumList` (offset 0) and `getIndexes`
   gain stale-while-revalidate behavior matching `getMusicDirectory` (serve cached
   immediately, refresh from network in background, update `.ser`).
3. **Offline search:** `MetadataIndexDatabase` (SQLite, tables `artists`, `albums`,
   `songs`; songs carry the full `Entry` Java-serialized blob so playback metadata
   round-trips). `SessionLibrary.search` queries the local index first when it holds
   data for the active server, and falls back to network `search3` when the index is
   empty or unreadable.
4. **Scheduling:** new `syncMetadata` toggle (default on) reuses the shared
   `syncInterval` setting and existing sync guards; wired in
   `SubsonicFragmentActivity.createAccount` like the other authorities.

## Consequences

### Positive
- Whole browse tree (indexes, artists, albums) available offline and instantly in Auto.
- Storage cost is metadata-only: ~2–5 KB per album (a 5,000-album library ≈ 10–25 MB
  of `.ser`) plus the search index (~0.3–1 KB per song), in the internal cache dir —
  outside the audio cache quota.
- Reuses the proven sync framework (scheduling, gating, resume) and the existing
  `.ser` cache as the single source of truth.

### Negative / accepted trade-offs
- New albums under existing artists can take up to 24 h to appear under their artist
  node (freshness window). New artists appear within one sync interval.
- Playlists and podcast nodes in Auto still need the network (explicitly out of scope
  per owner decision).
- Local search reflects the last sync, not live server content; matching is normalized
  substring match, not server ranking.
- The `.ser` store remains unbounded (pre-existing issue, tracked separately); metadata
  volume is small relative to audio.
- SQLite is written from the `:sync` process and read from the main process; brief
  lock contention is handled by falling back to network search.

### Neutral
- `getIndexes` and `getAlbumList(offset 0)` become stale-while-revalidate for all
  callers (main UI included) — consistent with `getMusicDirectory`'s established
  behavior; UI updates flow through the existing `progressListener.updateCache` path.

## Alternatives considered

- **Use "Sync library" (pin all audio):** rejected — storage-unbounded, slow, and
  solves offline playback rather than navigation.
- **Serialize the whole library into one aggregate `.ser`:** rejected — duplicate
  representation of the per-item cache, memory-heavy to load with `largeHeap` limits,
  and loses the existing stale-while-revalidate machinery.
- **Full SQLite metadata store replacing `.ser` files:** rejected for now — larger
  migration; the `.ser` layer is already complete and battle-tested.
- **WorkManager instead of sync framework:** rejected — the sync framework already
  provides scheduling, constraints, and account integration in this app.
