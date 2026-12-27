# Spool — Implementation Plan

**UI Direction**: **A · Cinema Sheet** (`#101216` ground, `#181b22` cards, `#262a34` hairlines, `#f3f1ec` ink, `#989da8` secondary ink, single gold accent `#eab34a`).
**License**: `GPL-3.0-only`
**Repository**: `https://github.com/PABLO-EXT0/Spool` (public)
**Targets**: CachyOS/Hyprland (Linux) & Vivo Android first, plus Windows in CI/packaging.

## Release Gate & Signing Identity
- [x] Protected GitHub environment `release` (required reviewer `PABLO-EXT0`, `can_admins_bypass: false`, branch policy `main` only)
- [x] Locked `update feed` ruleset on `refs/heads/feed` (`creation`, `update`, `deletion`, `non_fast_forward`, DeployKey bypass)
- [x] Independent Ed25519 Tauri updater keypair (`TAURI_SIGNING_PRIVATE_KEY` + password in `release` env)
- [x] Independent Android RSA-4096 PKCS12 keystore (`ANDROID_KEYSTORE_BASE64`, passwords, alias `spool-release` in `release` env)
- [x] Dedicated `FEED_DEPLOY_KEY` registered as read-write deploy key and stored in `release` env
- [x] Signing keys backed up to `MYUSB/signing-keys-2026-12-26/spool/`

## Phases

### Phase 1 — Foundation, Name, Architecture & UI Concept
- [x] Product interview & locked-in decisions (`Spool`, videos-only v1, Cinema Sheet, direct stream + lossless remux fallback, multi-PC pairing, daemon-only desktop dashboard)
- [x] Interactive UI concept mockup validated
- [x] Create public repository `PABLO-EXT0/Spool`, release gate, signing keys & USB backup
- [x] Workspace skeleton (`Cargo.toml`, `crates/spool-core`, `LICENSE`, `.gitignore`, `README.md`, `tools/gen-fixtures.sh`)

### Phase 2 — Desktop Service (`spoold`) & Cinema Sheet Dashboard
- [x] `docs/ARCHITECTURE.md`, `docs/PROTOCOL.md`, `docs/SECURITY.md`, `docs/RELEASE.md` (`docs-architect`)
- [x] `crates/spool-index` — SQLite WAL, volume identity & disconnect preservation, incremental scanner, `ffprobe` metadata, bounded WebP thumbnailer, `notify` watcher (`index-builder`)
- [x] `crates/spool-auth` — Ed25519 identity, self-signed TLS 1.3 cert & fingerprint, one-time QR + 6-digit SAS pairing, device registry & instant revocation (`auth-builder`)
- [x] `crates/spool-media` — Canonical folder-jail resolver, RFC 9110 Range `206`/`416` streamer, lightweight `ffmpeg` remux pipe, active stream tracker (`media-builder`)
- [x] `crates/spool-net` — Private-LAN IP validator (blocks public WAN), interface discovery, mDNS `_spool._tcp.local.`, Direct Wi-Fi capability & safety probe (`net-builder`)
- [x] `ui/` — Cinema Sheet desktop dashboard HTML/CSS/JS (`ui-builder`)
- [x] `crates/spool-daemon` + `packaging/systemd/spool-daemon.service` — `spoold` binary, TLS HTTPS API, Unix socket IPC, drive monitor, `systemd --user` installer, full integration tests (`daemon-builder`)
- [x] `src-tauri/` — Thin Tauri 2 desktop shell connecting to `spoold` over IPC only (`tauri-builder`)
- [x] Phase 2 independent verification (`cargo fmt`, `clippy -D warnings`, 54/54 workspace tests, `node --check ui/app.js`, `spoold` + Tauri builds, and live detached-daemon E2E with drive unplug/replug, Range `206`, remux `ftyp`, unauth/revoke `401`)

### Phase 3 — Android Gallery, Streaming, Seek/Resume & Recovery
- [x] Native Kotlin / Jetpack Compose / AndroidX Media3 app (`android-link`, Room FTS4, Coil WebP cache, multi-PC pairing, LAN auto-discovery & reconnect)
- [x] `android-link` unit tests (25/25 passed), `:app:assembleDebug` (63 MB), and `:app:assembleRelease` (6.9 MB shrunk) built cleanly

### Phase 4 — Offline Cache, Archive Workflow & Direct Wi-Fi Mode
- [x] Configurable cache budget (2–64 GB) with LRU eviction strictly protecting pinned videos (`OfflineCacheManager`)
- [x] Phone-to-PC archive/import workflow with streaming byte count + SHA-256 verification, non-clobbering target names, `.spool-staging` cleanup, and backup prompt before `MediaStore.createDeleteRequest`
- [x] Router-free Direct Wi-Fi AP controller (`spool-net` NetworkManager `spool-direct-ap`, `ipv4.never-default yes`, explicit consent gate when Wi-Fi is active) + Android `WifiNetworkSpecifier`

### Phase 5 — Verification
- [x] Full Rust workspace verification (`cargo fmt`, `clippy -D warnings`, 59/59 tests, `node --check ui/app.js`)
- [x] Disposable library scale benchmark (1,632 synthetic videos indexed within 120s window with sequential `ffprobe`: 892 KB SQLite DB, 9 MB daemon RSS, 111 ms TLS `/v1/sync`)
- [x] Android emulator (`emulator-5586`) install, launch, zero-crash check, and visual preview
- [ ] Physical CachyOS/Hyprland + Vivo Android phone real-device pass (WAN disconnected, mobile data off, physical external USB drive unplug/replug) — pending user connecting Vivo phone

### Phase 6 — Packaging, Signed Updates & Release Prep
- [x] `.github/workflows/ci.yml` (Linux, Windows, Android, release-scripts) and `.github/workflows/release.yml` (protected `release` environment, pinned APK cert SHA-256, Ed25519 updater signatures, locked `feed` branch)
- [x] `.github/scripts/*` verified via `bash .github/scripts/test-release-scripts.sh` (`Release scripts OK`)
- [x] `scripts/build-linux.sh`, `docs/INSTALL.md`, and `docs/TROUBLESHOOTING.md`
- [x] First signed release publication (`spool-v0.1.0`)
- [ ] `0.2.0` fixes (QR SVG XML header sanitization + Copy Pairing Link fallback, AppImage persistent `spoold` binary install, physical LAN interface priority)
- [ ] `0.2.1` fixes (Android `EPERM` socket binding when a VPN is active: `FallbackSocketFactory` + `TRANSPORT_VPN` detection + Wi-Fi/`PrivateLanGuard` preserved)
- [ ] `0.3.0` fixes (CGNAT/Tailscale VPN interface support in `spool-net` + short-lived per-video stream tickets for `stream`/`remux` playback)
