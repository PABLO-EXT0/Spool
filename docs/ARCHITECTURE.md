# Spool Architecture

Spool is a local-first personal video library designed to run entirely on a user's LAN or a direct nearby Wi-Fi link with zero cloud relays, accounts, telemetry, or AI services.

## High-Level Topology

```mermaid
flowchart LR
  subgraph Desktop["Desktop Host (Linux / Windows)"]
    UI["Cinema Sheet UI\n(ui/)"]
    Shell["Thin Tauri 2 Shell\n(src-tauri/)"]
    Daemon["spoold Daemon\n(crates/spool-daemon)"]
    DB[("SQLite WAL\nlibrary.db")]
    Thumbs[("WebP Cache\nthumbs/*.webp")]
    Roots[("Media Roots\nInternal / External Drives")]
    FF["ffmpeg / ffprobe\n(Bounded Workers)"]

    UI --> Shell
    Shell <-->|"Local IPC\n(Unix socket / localhost port)"| Daemon
    Daemon <--> DB
    Daemon <--> Thumbs
    Daemon <--> Roots
    Daemon --> FF
  end

  subgraph Android["Android Client (Kotlin / Compose / Media3)"]
    App["Spool Android App"]
    Room[("Room + FTS Index")]
    Cache[("Offline Video & Coil WebP Cache")]
    App <--> Room
    App <--> Cache
  end

  App <-->|"mDNS _spool._tcp.local.\nTLS 1.3 HTTPS :7433"| Daemon
```

## Process Separation: `spoold` vs. `src-tauri`

- **`spoold` (`crates/spool-daemon`)** owns all persistent state, networking, scanning, thumbnailing, TLS 1.3 serving, and device authentication. On Linux it runs as a `systemd --user` service (`packaging/systemd/spool-daemon.service`); on Windows it runs as a background task.
- **`src-tauri` + `ui/`** form a thin desktop dashboard that communicates strictly with `spoold` over the local IPC channel. Closing or restarting the desktop window never interrupts active indexing, thumbnailing, or phone streaming.

### Workspace Crates

| Crate | Responsibility |
|---|---|
| `crates/spool-core` | Shared domain types, API/IPC DTOs, protocol constants, path resolution (`SpoolPaths`), error types |
| `crates/spool-index` | SQLite WAL library index, multi-root volume identity, incremental scanner, `ffprobe` metadata, bounded WebP thumbnailer, `notify` filesystem watcher |
| `crates/spool-auth` | Persistent Ed25519 host identity, self-signed TLS 1.3 certificate & SHA-256 fingerprint, one-time QR + 6-digit SAS pairing, device registry & revocation |
| `crates/spool-media` | Canonicalized folder-jail resolver, RFC 9110 Range streaming (`206`/`416`), lightweight `ffmpeg` lossless remux pipe, active stream tracker |
| `crates/spool-net` | Private-LAN bind validation (rejects public WAN), interface discovery, mDNS (`_spool._tcp.local.`), Direct Wi-Fi capability & safety probe |
| `crates/spool-daemon` | `spoold` binary combining the HTTPS v1 API, local IPC server, drive monitor, and `systemd --user` integration |

## Filesystem Layout & Overrides

`SpoolPaths::from_env()` resolves platform directories via `ProjectDirs::from("dev", "pablo-ext0", "spool")` and honors explicit overrides for isolated tests and portable runs:

| Override | Purpose | Default subpath |
|---|---|---|
| `SPOOL_DATA_DIR` | Persistent state | `library.db`, `identity.json` |
| `SPOOL_CACHE_DIR` | Disposable caches | `thumbs/{video_id}.webp` |
| `SPOOL_IPC_PATH` | Control IPC endpoint | `$XDG_RUNTIME_DIR/spool/spoold.sock` (Unix, falls back to `data_dir/spoold.sock`) or `data_dir/spoold-ipc.port` (Windows) |

## Storage & Multi-Root Volume Identity

Spool stores its catalog in **SQLite with WAL mode** (`library.db`) for concurrent reads during active scans and HTTP Range streaming.

Each configured directory is tracked as a `MediaRoot`:
- `id`: stable root identifier.
- `path`: configured root path on disk.
- `label`: user-facing display name.
- `volume_id`: optional filesystem/volume identifier used to recognize the same drive across remounts.
- `online`: `true` when the root and its volume are currently mounted and accessible; `false` when unplugged or unavailable.

### Safe Disconnect Preservation

When an external drive is unplugged:
1. `MediaRoot.online` transitions to `false`.
2. Videos belonging to that root transition to `VideoAvailability::RootOffline` (distinct from `VideoAvailability::Available` and `VideoAvailability::Missing`).
3. Database records, cached WebP thumbnails, `favorite` flags, `resume_ms` positions, and `last_played_at` timestamps are **preserved** without deletion.
4. When the drive is reconnected, the root returns to `online = true` and records become `Available` again.

## Scanning & Bounded Thumbnail Pipeline

1. **Incremental scan**: Walks registered online roots, tracks `file_size` and `mtime_secs`, and avoids re-probing unchanged files. A `notify` watcher keeps the catalog fresh between full rescans.
2. **Metadata probing (`ffprobe`)**: Extracts `duration_ms`, `width`, `height`, `container`, `video_codec`, and `audio_codec`, setting `needs_remux` when Android cannot natively decode the container or audio codec.
3. **Bounded WebP thumbnailer (`ffmpeg`)**: Runs with bounded concurrency so scanning thousands of videos stays responsive and does not starve streaming or desktop interaction. Output is written to `{thumbs_dir}/{video_id}.webp` and tracked via `thumb_ready`.
4. **Active stream tracking**: `ActiveStream` records track `stream_id`, `device_id`, `device_name`, `video_id`, `video_title`, `mode` (`"direct"` or `"remux"`), `started_at`, and `bytes_sent` for visibility in the dashboard.

## Cinema Sheet Desktop UI

The dashboard (`ui/`) is implemented in plain HTML, CSS, and JavaScript using the **Cinema Sheet** visual direction:
- Ground: `#101216`
- Cards: `#181b22`
- Hairlines: `#262a34`
- Primary ink: `#f3f1ec`
- Secondary ink: `#989da8`
- Single accent (gold): `#eab34a`

It surfaces daemon status (`DaemonStatus`), media roots and online/offline state, pairing QR/SAS sessions (`PairingSessionInfo`), paired devices with one-click revocation, active streams, Direct Wi-Fi safety status (`DirectWifiStatus`), and recent daemon logs (`LogEntry`).

## Android Offline Cache & Room FTS Model

The Android client (Kotlin, Jetpack Compose, AndroidX Media3, Coil) maintains a local mirror synchronized incrementally from `/v1/sync`:
- **Room + FTS**: Stores synced `MediaRoot` and `VideoRecord` metadata alongside a full-text search table for instant offline browsing, folder grouping, favorites, and resume state even when the host PC is unreachable.
- **Coil WebP Cache**: Caches thumbnails fetched from `/v1/videos/:id/thumb` locally for smooth scrolling across libraries of 3,000+ items.
- **Configurable Offline Video Cache**: Stores downloaded copies of videos within a user-configured byte budget using LRU eviction while protecting pinned videos from automatic removal.
- **Playback**: Uses Media3 directly against `/v1/videos/:id/stream` (HTTP Range `206`) whenever possible, falling back to `/v1/videos/:id/remux` (`-c:v copy`) when `needs_remux` is true.
- **Multi-PC Pairing**: Supports pairing with multiple desktop hosts independently, using pinned TLS 1.3 fingerprints and mDNS (`_spool._tcp.local.`) for automatic LAN discovery and reconnect.
