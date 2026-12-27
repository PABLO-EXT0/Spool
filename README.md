# Spool

Local-first personal video library for desktop and Android. Move thousands of videos off your phone onto your PC or external drives, and browse and stream them privately over your home Wi-Fi or a direct nearby connection — with zero cloud relays, accounts, telemetry, or AI features.

## Design Goals

- **Completely local**: All metadata, thumbnails, credentials, and streams stay on your local network. `spoold` refuses to bind to public WAN addresses.
- **Direct quality first**: Streams the original file over HTTP Range (`206 Partial Content`) with smooth seeking and resume. When Android cannot decode a container or audio codec natively, `spoold` performs a lightweight zero-video-quality-loss remux (`-c:v copy`).
- **Safe storage**: Disconnected external drives stay indexed as *temporarily unavailable* without deleting records, thumbnails, favorites, or resume positions. Phone-to-PC archive verifies byte counts and SHA-256 checksums and never deletes originals automatically.
- **Isolated background daemon**: `spoold` runs as a lightweight `systemd --user` service (Linux) or background task (Windows). The Tauri desktop dashboard never needs to stay open.

## Workspace Layout

| Crate / Folder | Purpose |
|---|---|
| `crates/spool-core` | Shared domain types, API/IPC DTOs, XDG path helpers, error types |
| `crates/spool-index` | SQLite WAL library index, multi-drive presence tracking, incremental scanner, `ffprobe` metadata, bounded WebP thumbnailer, `notify` watcher |
| `crates/spool-auth` | Persistent Ed25519 identity, self-signed TLS 1.3 cert & fingerprint, one-time QR + 6-digit SAS pairing, device registry & revocation |
| `crates/spool-media` | Canonicalized folder-jail resolver, RFC 9110 Range streaming, lightweight `ffmpeg` remux pipe, active stream tracker |
| `crates/spool-net` | Private-LAN IP enforcement, interface discovery, mDNS (`_spool._tcp.local.`), Direct Wi-Fi capability probe |
| `crates/spool-daemon` | `spoold` background service (TLS HTTPS API + local IPC socket + `systemd --user` management) |
| `src-tauri` | Thin Tauri 2 desktop shell communicating strictly with `spoold` over IPC |
| `ui` | Cinema Sheet desktop dashboard (plain HTML, CSS, JS) |
| `tools/gen-fixtures.sh` | Synthetic `ffmpeg` fixture generator for disposable test libraries |
| `docs` | Architecture, protocol, security model, and release engineering docs |

## Development

Prerequisites: Rust (`cargo`), `ffmpeg` + `ffprobe`, Node 22+, and Linux Tauri prerequisites (`webkit2gtk-4.1`, `gtk+-3.0`).

```bash
# Generate disposable synthetic test fixtures
./tools/gen-fixtures.sh /tmp/spool-fixtures --count 12

# Run checks and tests
cargo fmt --all --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace

# Check UI JS syntax
node --check ui/app.js
```

## Privacy & Security

- Zero accounts, zero telemetry, zero public WAN listeners, zero cloud relays.
- Every media request is authenticated by a per-device bearer token over pinned TLS 1.3 and checked against a canonicalized folder jail.
- Never commit personal media, local databases, thumbnails, or signing keys. See [docs/SECURITY.md](docs/SECURITY.md) and [docs/RELEASE.md](docs/RELEASE.md).

## License

GPL-3.0-only — see [LICENSE](LICENSE).
